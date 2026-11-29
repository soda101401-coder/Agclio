package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Codex owns a runtime binding inside the shared Android Rust host, not the host process. */
object RustCodexRuntime {
    private val lock = Mutex()
    class Binding internal constructor(
        val session: RustLocalBridge.Session,
        val runtime: RuntimeEnvironment,
        val executable: String,
        val environment: Map<String, String>,
    )

    @Volatile private var active: Binding? = null
    @Volatile private var enabled = false

    fun configure(enabled: Boolean) {
        this.enabled = enabled
    }

    data class InstallJob(val kind: String, val running: Boolean, val exitCode: Int?, val log: String)

    private val installScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val installLock = Any()
    @Volatile private var installJob: InstallJob? = null

    fun managesLocal(context: Context): Boolean =
        enabled && !AuthPreferences.currentRemoteMode && RustLocalBridge.packaged(context)

    private fun selectedRuntime(context: Context): RuntimeEnvironment.Owned? {
        if (!managesLocal(context)) return null
        val runtime = RuntimeEnvironments.current(context) as? RuntimeEnvironment.Owned ?: return null
        return runtime.takeIf { it.isInstalled && it.supportsStdio }
    }

    fun canRun(context: Context): Boolean = selectedRuntime(context) != null

    fun runtimeForPaths(context: Context): RuntimeEnvironment? {
        if (!enabled || AuthPreferences.currentRemoteMode) return null
        return active?.takeIf { it.session.isAlive }?.runtime ?: selectedRuntime(context)
    }

    fun workingDirectory(context: Context, runtime: RuntimeEnvironment, requested: String?): String {
        if (requested.isNullOrBlank()) return runtime.homePath
        val path = java.io.File(requested)
        require(path.isAbsolute) { "Absolute Codex working directory required" }
        if (runtime !is RuntimeEnvironment.IndependentLinux) {
            require(path.isDirectory && path.canExecute()) { "Codex directory is unavailable: $requested" }
            return path.canonicalPath
        }
        val guestPath = RuntimeEnvironments.projectPathForRuntime(context, runtime, requested)
        val projectsMount = LinuxEnvironmentManager.GUEST_PROJECTS
        if (guestPath == projectsMount || guestPath.startsWith("$projectsMount/")) {
            val hostPath = RuntimeEnvironments.projectPathForRuntime(
                context, RuntimeEnvironments.appRuntime(context), guestPath
            )
            val hostProjects = LocalEnvironmentManager.getProjectsDir(context).canonicalFile
            val host = java.io.File(hostPath).canonicalFile
            require(host.toPath().startsWith(hostProjects.toPath()) && host.isDirectory && host.canExecute()) {
                "Codex project directory is unavailable: $requested"
            }
            return guestPath
        }
        val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile
        val hostSelection = path.canonicalFile
        val host = if (hostSelection.toPath().startsWith(root.toPath())) hostSelection
            else java.io.File(root, requested.removePrefix("/")).canonicalFile
        require(host.toPath().startsWith(root.toPath()) && host.isDirectory && host.canExecute()) {
            "Directory is not visible inside the selected Codex Linux environment: $requested"
        }
        return "/" + root.toPath().relativize(host.toPath()).toString()
    }

    fun installStatus(context: Context): InstallJob? = installJob.takeIf { managesLocal(context) }

    fun startInstall(context: Context, kind: String): InstallJob? {
        if (!canRun(context)) return null
        require(kind == "install" || kind == "update")
        val app = context.applicationContext
        return synchronized(installLock) {
            installJob?.takeIf { it.running }?.let { return@synchronized it }
            val initial = InstallJob(kind, true, null, "Checking official Codex releases")
            installJob = initial
            installScope.launch {
                installJob = try {
                    val version = SharedTools.installPortableCli(app, "codex", reuseInstalled = kind == "install") { log ->
                        installJob = initial.copy(log = log)
                    }
                    InstallJob(kind, false, 0, "Codex $version · restart Codex to use the selected release")
                } catch (failure: Exception) {
                    InstallJob(kind, false, 1, failure.message ?: "Codex installation failed")
                }
            }
            initial
        }
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        lock.withLock {
            val binding = active
            if (binding?.session?.isAlive == true) binding.session.stopCodex()
            active = null
            Unit
        }
    }

    suspend fun session(context: Context, restart: Boolean = false): RustLocalBridge.Session? =
        binding(context, restart)?.session

    suspend fun binding(context: Context, restart: Boolean = false): Binding? =
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (!managesLocal(context)) return@withLock null
                val runtime = selectedRuntime(context)
                active?.let { binding ->
                    if (runtime != null && binding.runtime.identity == runtime.identity &&
                        binding.session.isAlive && !restart && binding.session.codexRunning()) return@withLock binding
                    if (binding.session.isAlive) binding.session.stopCodex()
                    active = null
                }
                if (runtime == null) return@withLock null

                val defaults = runtime.processEnvironmentDefaults()
                val path = defaults["PATH"].orEmpty()
                val home = runtime.homePath
                val environment = mapOf("PATH" to "$path:$home/.local/bin:$home/.npm-global/bin")
                val nativeCodex = if (runtime is RuntimeEnvironment.Native) {
                    SharedTools.portableCodexBinary(context, RuntimeLibc.BIONIC)
                        ?: LegacyCodexComponent.activeBinary(context)
                } else null
                val executable = sequenceOf(nativeCodex?.absolutePath, "codex", "$home/.codex/packages/standalone/current/bin/codex")
                    .filterNotNull()
                    .firstNotNullOfOrNull { candidate ->
                        runCatching { runtime.resolveExecutable(candidate, home, environment) }.getOrNull()
                    } ?: return@withLock null
                val plan = runtime.plan(RuntimeLaunchRequest(
                    argv = listOf(executable, "app-server"), workingDirectory = home, environment = environment
                ))
                val codexHome = "$home/.codex"
                val hostCodexHome = when (runtime) {
                    is RuntimeEnvironment.IndependentLinux ->
                        java.io.File(LinuxEnvironmentManager.rootfs(context, runtime.distro), codexHome.removePrefix("/"))
                    is RuntimeEnvironment.Native -> java.io.File(codexHome)
                }
                val session = LocalServerManager.ensureRustHost(context)
                session.bindCodex(plan, executable, codexHome, hostCodexHome)
                Binding(session, runtime, executable, environment).also { active = it }
            }
        }
}
