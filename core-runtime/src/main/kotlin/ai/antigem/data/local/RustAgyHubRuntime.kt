package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.json.JSONObject

/** Launch AGY Hub in the selected runtime using the Rust host. */
internal object RustAgyHubRuntime {

    class Plan(
        val environment: RuntimeEnvironment,
        val argv: List<String>,
        val cwd: File,
        val env: Map<String, String>,
        val port: Int,
        val framedToken: String,
        val ticket: RuntimeEnvironments.SupervisedTicket,
        val guestSource: File? = null,
        val imageArgIndex: Int = 0,
        val componentVersion: String? = null,
        val cliPath: String = "",
        val executor: String = "",
        val cliResolveMs: Long = 0L,
    ) {
        val runtime: RuntimeEnvironmentIdentity get() = environment.identity
        val runtimeLabel: String get() = when (val rt = environment) {
            is RuntimeEnvironment.Termux -> "Termux"
            is RuntimeEnvironment.IndependentLinux -> "${rt.distro.title} (${executor.ifBlank { "linux" }})"
            is RuntimeEnvironment.Ubuntu -> "Ubuntu Chroot"
            is RuntimeEnvironment.Native -> "Android Native"
        }

        fun abandon() = ticket.close()

        fun finishFromRecord() = ticket.finishFromRecord()

        fun observe(status: JSONObject) {
            when (status.optString("phase")) {
                "failed" -> ticket.close()
                "stopped" -> ticket.finish(143)
                "exited" -> ticket.finish(status.getInt("exitCode"))
            }
        }
    }

    class Binding(
        val session: RustLocalBridge.Session,
        val generation: Long,
        val plan: Plan,
        val bindMetrics: RustLocalBridge.AgyHubBindResult = RustLocalBridge.AgyHubBindResult(generation),
    ) {
        @Volatile var lsVersion: String? = null
            private set
        fun selectionMatches(context: Context): Boolean {
            return !AuthPreferences.isRemoteEndpoint() &&
                AuthPreferences.currentFramedHeader == AuthPreferences.buildFramedHeader(plan.framedToken) &&
                ai.antigem.domain.model.AgentKind.AGY in ai.antigem.data.agent.AgentPreferences.enabledSync(context)
        }

        /** Read the native RPC observation scoped to this Rust binding. */
        fun verifyRpc(includeAccountIdentity: Boolean = true, observation: JSONObject? = null): LocalServerManager.AgyHubRpcBinding? {
            val expectedHeader = AuthPreferences.buildFramedHeader(plan.framedToken)
            if (AuthPreferences.isRemoteEndpoint() ||
                AuthPreferences.currentFramedHeader != expectedHeader) return null
            val observed = observation ?: probe(includeAccountIdentity)
            val phase = observed.optString("phase")
            val observedPort = observed.optInt("port", plan.port)
            if ((phase.isNotEmpty() && phase != "starting") || observedPort != plan.port) return null
            val candidate = observed.optString("csrfCandidate").takeIf { it.isNotBlank() && it != "null" } ?: return null
            if (!observed.optBoolean("rpcReady")) return null
            if (!session.isAlive || AuthPreferences.isRemoteEndpoint() ||
                AuthPreferences.currentFramedHeader != expectedHeader) return null
            observed.optString("lsVersion").takeIf {
                !observed.isNull("lsVersion") && it.isNotBlank()
            }?.let { lsVersion = it }
            return LocalServerManager.AgyHubRpcBinding(session.generation, generation,
                plan.port, expectedHeader, candidate, observed.opt("loggedIn") as? Boolean,
                observed.opt("accountIdentity") as? String, plan.runtime.id)
        }

        fun status(): JSONObject = session.agyHubStatus(plan.runtime.id).also {
            check(it.optLong("generation", -1L) == generation) { "Hub binding changed" }
            plan.observe(it)
        }
        fun probe(includeAccountIdentity: Boolean): JSONObject =
            session.agyHubRequest(plan.runtime.id, "probe", generation, includeAccountIdentity).also { plan.observe(it) }
        fun watch(onObservation: (JSONObject) -> Unit, onClosed: (String?) -> Unit): okhttp3.WebSocket =
            RustLocalBridge.healthClient.newWebSocket(
                session.agyHubWatchRequest(plan.runtime.id, generation),
                object : okhttp3.WebSocketListener() {
                    override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                        val observation = runCatching { JSONObject(text) }.getOrNull() ?: return
                        if (observation.optLong("generation", -1L) == generation) {
                            plan.observe(observation)
                            onObservation(observation)
                        }
                    }
                    override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        onClosed(reason.ifBlank { null })
                    }
                    override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                        onClosed(reason.ifBlank { null })
                    }
                    override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
                        onClosed(t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)
                    }
                }
            )
        fun stop() = session.agyHubRequest(plan.runtime.id, "stop", generation).also {
            plan.observe(it)
            check(it.optString("phase") in setOf("stopped", "exited")) { "Hub stop not confirmed" }
        }
    }

    fun ownerDirectory(context: Context): File {
        val directory = File(context.filesDir.canonicalFile, "agy-hub-preview")
        if (!directory.exists()) {
            try {
                Files.createDirectory(directory.toPath(),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            } catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        check(directory.isDirectory && directory.canonicalFile == directory)
        return directory
    }

    // The CLI component belongs to the selected execution environment, not
    // to the legacy Go bridge executable or its installation status.
    fun cliName(context: Context, runtime: RuntimeEnvironment): String = when (runtime) {
        is RuntimeEnvironment.Termux -> AuthPreferences.getInstance(context).getAgyBinaryPathSync().trim()
            .ifBlank { AuthPreferences.DEFAULT_AGY_BINARY_PATH }.let { configured ->
                if (configured == AuthPreferences.DEFAULT_AGY_BINARY_PATH || configured == "agy")
                    RuntimeEnvironments.resolveManagedCli(runtime, "agy") ?: configured
                else configured
            }
        is RuntimeEnvironment.IndependentLinux -> "agy"
        else -> error("Unsupported Rust Hub execution environment")
    }

    private fun executableWithElf(runtime: RuntimeEnvironment, name: String): Pair<File, RuntimeElf> {
        check(runtime is RuntimeEnvironment.Termux && runtime.isInstalled) {
            "Hub preview requires the installed Termux runtime"
        }
        val configured = name.ifBlank { "agy" }
        val expanded = if (configured.startsWith("~/")) File(runtime.homePath, configured.removePrefix("~/")).path
            else configured
        val source = File(runtime.resolveExecutable(expanded, runtime.homePath)).canonicalFile
        val elf = RuntimeElf.read(source) ?: error("Rust Hub requires a direct ELF executable")
        check(elf.abi in Build.SUPPORTED_ABIS &&
            (elf.interpreter == null || elf.libc in setOf(RuntimeLibc.BIONIC, RuntimeLibc.GLIBC))) {
            "Rust Hub does not support this CLI loader"
        }
        return source to elf
    }

    fun executable(runtime: RuntimeEnvironment, name: String): File =
        executableWithElf(runtime, name).first

    /** Resolve the CLI in the selected environment. Rust prepares the Hub image. */
    fun plan(context: Context, runtime: RuntimeEnvironment, name: String, port: Int): Plan {
        require(port in 1..65535)
        if (runtime is RuntimeEnvironment.IndependentLinux) return linuxPlan(context, runtime, name, port)
        check(runtime is RuntimeEnvironment.Termux)
        val ticket = RuntimeEnvironments.acquireTicket(context, runtime)
        try {
            val resolveStart = SystemClock.elapsedRealtime()
            val (source, sourceElf) = executableWithElf(runtime, name)
            val home = File(runtime.homePath).canonicalFile
            val defaults = runtime.hubEnvironmentDefaults()
            val env = defaults + mapOf(
                "HOME" to home.absolutePath, "USERPROFILE" to home.absolutePath,
                "PATH" to defaults["PATH"].orEmpty(),
                "AGY_ENABLE_HUB" to "1", "ANTIGRAVITY_VSCODE_HOST" to "1",
                "ANTIGRAVITY_AUTH_SUCCESS_APP" to "vscode", "CI" to "1",
                "AGY_NO_UPDATE_PROMPT" to "1", "AGY_CLI_DISABLE_AUTO_UPDATE" to "true",
                "DEBIAN_FRONTEND" to "noninteractive",
            )
            val args = buildList {
                addAll(listOf(source.absolutePath, "--hub", "--hub-port=$port", "--app_data_dir=antigravity-cli"))
                val workspace = File(runtime.projectsPath)
                if (workspace.isDirectory) add("--add-dir="+workspace.canonicalPath)
                for (relative in listOf(".antigem/uploads", ".antigem/memory")) {
                    val directory = File(home, relative)
                    check(directory.canonicalFile.toPath().startsWith(home.toPath()))
                    check(directory.isDirectory || directory.mkdirs()) { "Cannot prepare Hub shared directory" }
                    add("--add-dir="+directory.canonicalPath)
                }
            }
            // Reuse the same validated glibc loader and syscall shim as ACP.
            // Only the AGY image argument is patched by the Rust host, never ld-linux.
            val loader = TermuxProcessEnvironment.glibcStdioPlan(context, source, args.drop(1), preReadElf = sourceElf)
            // AGY uses its own Go resolver; even an Android-targeted build may
            // fall back to localhost:53. Hub has a custom image launch and must
            // share the same runtime networking contract as ACP and stdio.
            val launchEnv = (TermuxProcessEnvironment.networkEnvironment(context, env,
                needsLinuxResolver = true) + env).toMutableMap().also { loader?.sanitize(it) }
            val cliResolveMs = SystemClock.elapsedRealtime() - resolveStart
            val token = AuthPreferences.getInstance(context).getSecurityTokenSync()
            return Plan(
                environment = runtime,
                argv = loader?.argv ?: args,
                cwd = home,
                env = launchEnv,
                port = port,
                framedToken = token,
                ticket = ticket,
                imageArgIndex = if (loader == null) 0 else 3,
                componentVersion = SharedTools.versionForResolvedCli(runtime, "agy", source.absolutePath),
                cliPath = source.absolutePath,
                executor = if (loader != null) "termux-glibc" else "termux",
                cliResolveMs = cliResolveMs,
            )
        } catch (failure: Exception) {
            ticket.close()
            throw failure
        }
    }

    private fun privateDirectory(root: File, relative: String): File {
        var directory = root
        for (segment in relative.split('/')) {
            directory = File(directory, segment)
            check(directory.canonicalFile == directory) { "Redirected Hub guest directory" }
            if (!directory.exists()) {
                Files.createDirectory(directory.toPath(),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            }
            check(directory.isDirectory && directory.canonicalFile == directory)
        }
        return directory
    }

    private fun linuxPlan(context: Context, runtime: RuntimeEnvironment.IndependentLinux,
                          name: String, port: Int): Plan {
        check(runtime.isInstalled && runtime.supportsStdio && runtime.distro.libc == RuntimeLibc.GLIBC)
        val resolveStart = SystemClock.elapsedRealtime()
        val ticket = RuntimeEnvironments.acquireTicket(context, runtime)
        try {
            val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile
            val installedSource = runtime.resolveManagedCli("agy")
            val guestSource = installedSource ?: try {
                runtime.resolveExecutable(name.ifBlank { "agy" }, runtime.homePath)
            } catch (_: RuntimeExecutableNotFound) {
                throw java.io.IOException("当前环境（${runtime.distro.title}）未安装 AGY CLI，请在「设置 → 公共组件」中从软件仓库导入。")
            }
            val source = LinuxRootfsIdentity.resolve(root, guestSource)
            check(source != null && source.isFile && source.canExecute()) {
                "当前环境（${runtime.distro.title}）未找到可执行的 AGY CLI：$guestSource"
            }
            val elf = RuntimeElf.read(source) ?: error("Linux Hub requires a direct guest ELF")
            check(elf.abi in Build.SUPPORTED_ABIS && (elf.interpreter == null || elf.libc == runtime.distro.libc))
            val home = runtime.homePath
            check(home == "/root") { "Unsupported Hub guest HOME" }
            privateDirectory(root, "root/.antigem/agy-hub-preview")
            privateDirectory(root, "root/.antigem/uploads")
            privateDirectory(root, "root/.antigem/memory")
            val env = runtime.processEnvironmentDefaults() + mapOf(
                "HOME" to home, "USERPROFILE" to home,
                "AGY_ENABLE_HUB" to "1", "ANTIGRAVITY_VSCODE_HOST" to "1",
                "ANTIGRAVITY_AUTH_SUCCESS_APP" to "vscode", "CI" to "1",
                "AGY_NO_UPDATE_PROMPT" to "1", "AGY_CLI_DISABLE_AUTO_UPDATE" to "true",
                "DEBIAN_FRONTEND" to "noninteractive"
            )
            val guestImage = "/root/.antigem/agy-hub-preview/agy-hub"
            val args = listOf(guestImage, "--hub", "--hub-port=$port", "--app_data_dir=antigravity-cli",
                "--add-dir="+runtime.projectsPath, "--add-dir=$home/.antigem/uploads",
                "--add-dir=$home/.antigem/memory")
            val launch = runtime.plan(RuntimeLaunchRequest(args, home, env))
            val hostArgv = listOf(launch.executable) + launch.args.drop(1)
            val executor = ticket.executor
            val cliResolveMs = SystemClock.elapsedRealtime() - resolveStart
            return Plan(
                environment = runtime,
                argv = hostArgv,
                cwd = File(launch.cwd),
                env = launch.environment.associate { it.substringBefore('=') to it.substringAfter('=') },
                port = port,
                framedToken = AuthPreferences.getInstance(context).getSecurityTokenSync(),
                ticket = ticket,
                guestSource = source,
                componentVersion = SharedTools.versionForResolvedCli(runtime, "agy", guestSource),
                cliPath = guestSource,
                executor = executor,
                cliResolveMs = cliResolveMs,
            )
        } catch (failure: Exception) {
            ticket.close()
            throw failure
        }
    }

    fun selectPort(preferred: Int, reserved: Set<Int> = emptySet()): Int {
        if (preferred > 0 && preferred !in reserved && portAvailable(preferred)) return preferred
        while (true) {
            val port = ServerSocket().use {
                it.bind(InetSocketAddress("127.0.0.1", 0))
                it.localPort
            }
            if (port !in reserved) return port
        }
    }

    fun portAvailable(port: Int): Boolean = try {
        ServerSocket().use {
            it.reuseAddress = false
            it.bind(InetSocketAddress("127.0.0.1", port))
        }
        true
    } catch (_: java.io.IOException) { false }

    fun recoverBinding(session: RustLocalBridge.Session, plan: Plan): Binding? =
        session.agyHubBinding(plan)?.let { Binding(session, it.generation, plan, it) }

    fun bind(session: RustLocalBridge.Session, plan: Plan, expectedDigest: String = "", beforeRequest: () -> Unit = {}): Binding {
        var requested = false
        try {
            plan.ticket.arm()
            beforeRequest()
            requested = true
            val result = try {
                session.bindAgyHub(plan, expectedDigest)
            } catch (failure: java.io.IOException) {
                if (!session.isAlive) throw failure
                // Replay the same execution record, never start another image.
                session.bindAgyHub(plan, expectedDigest)
            }
            return Binding(session, result.generation, plan, result)
        } catch (failure: Exception) {
            if (requested) plan.ticket.watchUntilReaped(session, "agy-hub-stdio-lease")
            else plan.abandon()
            throw failure
        }
    }
}
