package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.os.Build
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.json.JSONObject

/** LocalServerManager serializes preview ownership with Go and runtime changes. */
internal object RustAgyHubRuntime {
    class Plan(
        val runtime: RuntimeEnvironmentIdentity,
        val argv: List<String>,
        val cwd: File,
        val env: Map<String, String>,
        val port: Int,
        val digest: String,
        val framedToken: String,
        val guest: Guest? = null,
        val imageArgIndex: Int = 0,
        val componentVersion: String? = null,
    ) {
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
    ) {
        @Volatile var lsVersion: String? = null
            private set
        fun selectionMatches(context: Context): Boolean {
            val uri = runCatching { java.net.URI(AuthPreferences.currentHubUrl) }.getOrNull()
            return !AuthPreferences.isRemoteEndpoint() &&
                uri?.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost") &&
                uri.port == plan.port &&
                AuthPreferences.currentFramedHeader == AuthPreferences.buildFramedHeader(plan.framedToken) &&
                RuntimeEnvironments.current(context).identity == plan.runtime &&
                ai.antigem.domain.model.AgentKind.AGY in ai.antigem.data.agent.AgentPreferences.enabledSync(context)
        }

        /** Never populate the legacy/global CSRF cache from a preview. */
        fun verifyRpc(): LocalServerManager.AgyHubRpcBinding? {
            if (AuthPreferences.isRemoteEndpoint() ||
                AuthPreferences.currentFramedHeader != AuthPreferences.buildFramedHeader(plan.framedToken)) return null
            val before = status()
            if (before.optString("phase") != "starting" || before.optInt("port") != plan.port) return null
            val observation = probe()
            val candidate = observation.optString("csrfCandidate").takeIf { it.isNotBlank() && it != "null" } ?: return null
            val auth = RuntimeBridgeHooks.verifyAgyHubRpc("http://127.0.0.1:"+plan.port,
                AuthPreferences.buildFramedHeader(plan.framedToken), candidate) ?: return null
            val after = probe()
            if (after.optString("csrfCandidate") != candidate ||
                status().optString("phase") != "starting" ||
                AuthPreferences.isRemoteEndpoint() ||
                AuthPreferences.currentFramedHeader != AuthPreferences.buildFramedHeader(plan.framedToken)) return null
            lsVersion = observation.optString("lsVersion").takeIf {
                !observation.isNull("lsVersion") && it.isNotBlank() &&
                    after.optString("lsVersion") == it
            }
            return LocalServerManager.AgyHubRpcBinding(session.generation, generation,
                plan.port, AuthPreferences.buildFramedHeader(plan.framedToken), candidate, auth.loggedIn, auth.accountIdentity)
        }

        fun status(): JSONObject = session.agyHubStatus().also {
            check(it.optLong("generation", -1L) == generation) { "Hub binding changed" }
            plan.guest?.observe(it)
        }
        fun probe(): JSONObject = session.agyHubRequest("probe", generation)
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
        is RuntimeEnvironment.IndependentLinux -> "${runtime.homePath}/.local/bin/agy"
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

    /** Resolve and fingerprint after Go stops (its shutdown can unpatch the binary). */
    fun plan(context: Context, runtime: RuntimeEnvironment, name: String, port: Int): Plan {
        require(port in 1..65535)
        if (runtime is RuntimeEnvironment.IndependentLinux) return linuxPlan(context, runtime, name, port)
        val source = executable(runtime, name)
        val home = File(runtime.homePath).canonicalFile
        val defaults = TermuxProcessEnvironment.variables(context) + runtime.processEnvironmentDefaults()
        val env = defaults + mapOf(
            "HOME" to home.absolutePath, "USERPROFILE" to home.absolutePath,
            "PATH" to listOf(File(home, ".gemini/bin").absolutePath,
                File(home, ".local/bin").absolutePath, defaults["PATH"].orEmpty()).joinToString(":"),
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
        if (TermuxProcessEnvironment.isGlibcExecutable(source)) {
            check(LocalEnvironmentManager.ensureGlibcEnvironment(context)) {
                "Termux glibc runtime is unavailable"
            }
        }
        val loader = TermuxProcessEnvironment.glibcStdioPlan(context, source, args.drop(1))
        val launchEnv = env.toMutableMap().also { loader?.sanitize(it) }
        val digest = fingerprint(source)
        val token = AuthPreferences.getInstance(context).getSecurityTokenSync()
        val lease = LinuxEnvironmentLease.useTermux(context)
        try {
            val ownership = Guest(context.applicationContext, null, source, "termux", lease)
            return Plan(runtime.identity, loader?.argv ?: args, home, launchEnv, port, digest,
                token, ownership, imageArgIndex = if (loader == null) 0 else 3,
                componentVersion = SharedTools.portableAgyBinary(context)?.takeIf { it == source }?.parentFile?.name)
        } catch (failure: Exception) {
            lease.close()
            throw failure
        }
    }

    private fun fingerprint(source: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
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
        val lease = LinuxEnvironmentLease.use(context, runtime.distro)
        try {
            val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile
            val managedVersion = SharedTools.configuredCliVersion(context, "agy")
            val managedSource = runtime.prepareManagedAgy() ?: runtime.resolveManagedCli("agy")
            check(managedVersion == null || managedSource != null) { "Selected AGY component unavailable in guest" }
            val guestSource = managedSource ?: runtime.resolveExecutable(name.ifBlank { "agy" }, runtime.homePath)
            check(guestSource.startsWith("/"))
            val source = File(root, guestSource.removePrefix("/")).canonicalFile
            check(source.toPath().startsWith(root.toPath()) && source.isFile && source.canExecute())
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
            val guest = Guest(context.applicationContext, runtime.distro, source, executor, lease)
            return Plan(runtime.identity, hostArgv, File(launch.cwd), launch.environment.associate {
                it.substringBefore('=') to it.substringAfter('=')
            }, port, fingerprint(source), AuthPreferences.getInstance(context).getSecurityTokenSync(), guest,
                componentVersion = managedVersion.takeIf { managedSource != null })
        } catch (failure: Exception) {
            lease.close()
            throw failure
        }
    }

    fun portAvailable(port: Int): Boolean = try {
        ServerSocket().use {
            it.reuseAddress = false
            it.bind(InetSocketAddress("127.0.0.1", port))
        }
        true
    } catch (_: java.io.IOException) { false }

    fun bind(session: RustLocalBridge.Session, plan: Plan, beforeRequest: () -> Unit = {}): Binding {
        try {
            plan.guest?.arm()
            beforeRequest()
            return Binding(session, session.bindAgyHub(plan), plan)
        } catch (failure: Exception) {
            plan.abandon()
            throw failure
        }
    }
}
