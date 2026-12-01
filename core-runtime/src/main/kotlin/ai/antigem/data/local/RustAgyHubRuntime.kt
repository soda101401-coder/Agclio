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

/** LocalServerManager serializes preview ownership with Go and runtime changes. */
internal object RustAgyHubRuntime {

    class Plan(
        val environment: RuntimeEnvironment,
        val argv: List<String>,
        val cwd: File,
        val env: Map<String, String>,
        val port: Int,
        val framedToken: String,
        val guest: Guest? = null,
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

        fun abandon() { guest?.close() }
    }

    /** Existing Linux execution ticket survives a lost HTTP reply or app
     * process. It is never deleted on the basis of port availability. */
    class Guest(
        private val context: Context,
        val distro: LinuxTerminalRuntime?,
        val source: File,
        private val executor: String,
        private val lease: LinuxEnvironmentLease.Use,
    ) {
        val executionId = RustTerminalRuntime.newId()
        private var completed = false

        fun arm() {
            RustTerminalRuntime.createStdioRecord(context, executionId, lease.supervisorUseLock())
            lease.arm("stdio", executionId, executor)
        }

        fun observe(status: JSONObject) {
            if (completed) return
            val phase = status.optString("phase")
            if (phase == "failed") {
                close()
                return
            }
            if (phase !in setOf("stopped", "exited")) return
            val code = if (phase == "stopped") 143 else status.getInt("exitCode")
            val confirmed = LinuxEnvironmentLease.confirmed(context, executionId, code, true)
            lease.complete(confirmed)
            completed = true
            check(confirmed) { "Hub runtime cleanup not attested" }
        }

        fun close() {
            if (completed) return
            lease.close()
            completed = true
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

        /** Never populate the legacy/global CSRF cache from a preview.
         * Uses a single Rust probe (which reuses verified native discovery and
         * O(depth) parent-PID ownership) followed by one framed-header RPC check. */
        fun verifyRpc(includeAccountIdentity: Boolean = true, observation: JSONObject? = null): LocalServerManager.AgyHubRpcBinding? {
            val expectedHeader = AuthPreferences.buildFramedHeader(plan.framedToken)
            if (AuthPreferences.isRemoteEndpoint() ||
                AuthPreferences.currentFramedHeader != expectedHeader) return null
            val observed = observation ?: probe()
            val phase = observed.optString("phase")
            val observedPort = observed.optInt("port", plan.port)
            if ((phase.isNotEmpty() && phase != "starting") || observedPort != plan.port) return null
            val candidate = observed.optString("csrfCandidate").takeIf { it.isNotBlank() && it != "null" } ?: return null
            val auth = RuntimeBridgeHooks.verifyAgyHubRpc("http://127.0.0.1:" + plan.port,
                expectedHeader, candidate, includeAccountIdentity) ?: return null
            if (!session.isAlive || AuthPreferences.isRemoteEndpoint() ||
                AuthPreferences.currentFramedHeader != expectedHeader) return null
            observed.optString("lsVersion").takeIf {
                !observed.isNull("lsVersion") && it.isNotBlank()
            }?.let { lsVersion = it }
            return LocalServerManager.AgyHubRpcBinding(session.generation, generation,
                plan.port, expectedHeader, candidate, auth.loggedIn, auth.accountIdentity, plan.runtime.id)
        }

        fun status(): JSONObject = session.agyHubStatus().also {
            check(it.optLong("generation", -1L) == generation) { "Hub binding changed" }
            plan.guest?.observe(it)
        }
        fun probe(): JSONObject = session.agyHubRequest("probe", generation).also { plan.guest?.observe(it) }
        fun stop() = session.agyHubRequest("stop", generation).also {
            plan.guest?.observe(it)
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
        is RuntimeEnvironment.IndependentLinux -> RuntimeEnvironments.resolveManagedCli(runtime, "agy") ?: "agy"
        else -> error("Unsupported Rust Hub execution environment")
    }

    fun executable(runtime: RuntimeEnvironment, name: String): File {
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
        return source
    }

    /** Resolve the CLI in the selected environment. Rust prepares the Hub image. */
    fun plan(context: Context, runtime: RuntimeEnvironment, name: String, port: Int): Plan {
        require(port in 1..65535)
        if (runtime is RuntimeEnvironment.IndependentLinux) return linuxPlan(context, runtime, name, port)
        check(runtime is RuntimeEnvironment.Termux && runtime.isInstalled)
        val lease = LinuxEnvironmentLease.useTermux(context)
        try {
            val resolveStart = SystemClock.elapsedRealtime()
            val source = executable(runtime, name)
            val home = File(runtime.homePath).canonicalFile
            val defaults = TermuxProcessEnvironment.variables(context) + runtime.processEnvironmentDefaults()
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
            val loader = TermuxProcessEnvironment.glibcStdioPlan(context, source, args.drop(1))
            // AGY uses its own Go resolver; even an Android-targeted build may
            // fall back to localhost:53. Hub has a custom image launch and must
            // share the same runtime networking contract as ACP and stdio.
            val launchEnv = (TermuxProcessEnvironment.networkEnvironment(context, env,
                needsLinuxResolver = true) + env).toMutableMap().also { loader?.sanitize(it) }
            val cliResolveMs = SystemClock.elapsedRealtime() - resolveStart
            val token = AuthPreferences.getInstance(context).getSecurityTokenSync()
            val ownership = Guest(context.applicationContext, null, source, "termux", lease)
            return Plan(
                environment = runtime,
                argv = loader?.argv ?: args,
                cwd = home,
                env = launchEnv,
                port = port,
                framedToken = token,
                guest = ownership,
                imageArgIndex = if (loader == null) 0 else 3,
                componentVersion = SharedTools.versionForResolvedCli(runtime, "agy", source.absolutePath),
                cliPath = source.absolutePath,
                executor = if (loader != null) "termux-glibc" else "termux",
                cliResolveMs = cliResolveMs,
            )
        } catch (failure: Exception) {
            lease.close()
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
        val lease = LinuxEnvironmentLease.use(context, runtime.distro)
        try {
            val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile
            val installedSource = runtime.resolveManagedCli("agy")
            val guestSource = installedSource ?: try {
                runtime.resolveExecutable(name.ifBlank { "agy" }, runtime.homePath)
            } catch (_: RuntimeExecutableNotFound) {
                throw java.io.IOException("当前环境（${runtime.distro.title}）未安装 AGY CLI，请在「设置 → 公共组件」中从软件仓库导入。")
            }
            check(guestSource.startsWith("/"))
            val source = File(root, guestSource.removePrefix("/")).canonicalFile
            check(source.toPath().startsWith(root.toPath()) && source.isFile && source.canExecute()) {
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
            check(hostArgv.count { it == guestImage } == 1) { "Guest executor plan does not contain Hub image" }
            val executor = checkNotNull(runtime.executorSelection().executor).id
            val cliResolveMs = SystemClock.elapsedRealtime() - resolveStart
            val guest = Guest(context.applicationContext, runtime.distro, source, executor, lease)
            return Plan(
                environment = runtime,
                argv = hostArgv,
                cwd = File(launch.cwd),
                env = launch.environment.associate { it.substringBefore('=') to it.substringAfter('=') },
                port = port,
                framedToken = AuthPreferences.getInstance(context).getSecurityTokenSync(),
                guest = guest,
                componentVersion = SharedTools.versionForResolvedCli(runtime, "agy", guestSource),
                cliPath = guestSource,
                executor = executor,
                cliResolveMs = cliResolveMs,
            )
        } catch (failure: Exception) {
            lease.close()
            throw failure
        }
    }

    fun selectPort(preferred: Int): Int {
        if (portAvailable(preferred)) return preferred
        return ServerSocket().use {
            it.bind(InetSocketAddress("127.0.0.1", 0))
            it.localPort
        }
    }

    fun portAvailable(port: Int): Boolean = try {
        ServerSocket().use {
            it.reuseAddress = false
            it.bind(InetSocketAddress("127.0.0.1", port))
        }
        true
    } catch (_: java.io.IOException) { false }

    fun bind(session: RustLocalBridge.Session, plan: Plan, expectedDigest: String = "", beforeRequest: () -> Unit = {}): Binding {
        try {
            plan.guest?.arm()
            beforeRequest()
            val result = session.bindAgyHub(plan, expectedDigest)
            return Binding(session, result.generation, plan, result)
        } catch (failure: Exception) {
            plan.abandon()
            throw failure
        }
    }
}
