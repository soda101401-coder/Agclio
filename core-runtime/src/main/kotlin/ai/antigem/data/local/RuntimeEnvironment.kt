package ai.antigem.data.local

import ai.antigem.data.local.chroot.ChrootExitBehavior
import ai.antigem.data.local.chroot.ChrootInstall
import ai.antigem.data.local.chroot.ChrootManager
import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.os.Build
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

interface RuntimeStdioProcess {
    val process: Process
    fun terminateTree()
}

enum class RuntimeEnvironmentType { TERMUX, UBUNTU_CHROOT }

data class RuntimeEnvironmentIdentity(val id: String, val type: RuntimeEnvironmentType)

enum class RuntimeLibc { BIONIC, GLIBC }

data class RuntimeCapabilities(
    val abi: String?,
    val libc: RuntimeLibc,
    val packageManager: String?,
    val requiresRootForLaunch: Boolean,
    val canOpenHostFiles: Boolean,
    val supportsPty: Boolean,
    val supportsStdio: Boolean
)

/** A resolved phone environment. A caller can retain this binding for the life of a session. */
sealed class RuntimeEnvironment {
    abstract val identity: RuntimeEnvironmentIdentity
    val id: String get() = identity.id
    abstract val isInstalled: Boolean
    abstract val homePath: String
    abstract val temporaryPath: String
    abstract val projectsPath: String
    abstract val capabilities: RuntimeCapabilities
    val supportsStdio: Boolean get() = capabilities.supportsStdio
    open val offersExitPolicy: Boolean get() = false
    open val stopsOnAppExit: Boolean get() = false
    open fun setStopOnNextExit(stop: Boolean) = Unit
    internal open fun onAppExit() = Unit

    /** Returns a host-accessible File when the app itself can open paths in this environment. */
    open fun hostFile(path: String): File? = null

    fun isRegularFile(path: String): Boolean = hostFile(path)?.isFile == true

    /** Compatibility defaults for process launchers that persist environment overrides. */
    open fun processEnvironmentDefaults(): Map<String, String> = emptyMap()

    open fun resolveExecutable(
        name: String,
        workingDir: String,
        overrides: Map<String, String> = emptyMap()
    ): String = unsupported()

    open fun startStdioProcess(
        argv: List<String>,
        workingDir: String,
        overrides: Map<String, String> = emptyMap(),
        redirectErrorStream: Boolean = false
    ): RuntimeExecutionHandle = unsupported()

    open suspend fun executeCommand(
        command: String,
        timeoutSeconds: Long = 60,
        workingDir: String? = null,
        customEnv: Map<String, String>? = null,
        onOutputLine: ((String) -> Unit)? = null
    ): LocalCommandResult = unsupported()

    open suspend fun executeCommandLive(
        command: String,
        onOutput: (String) -> Unit = {}
    ): LocalCommandResult = unsupported()

    open suspend fun executeScriptLive(
        scriptName: String,
        args: List<String> = emptyList(),
        onLogLine: (String) -> Unit
    ): LocalCommandResult = unsupported()

    open suspend fun health(): RuntimeEnvironmentHealth =
        if (isInstalled) RuntimeEnvironmentHealth.Available else RuntimeEnvironmentHealth.Missing

    private fun unsupported(): Nothing =
        throw UnsupportedOperationException("Operation is unavailable in runtime $id")

    internal class Termux(val context: Context) : RuntimeEnvironment() {
        override val identity = RuntimeEnvironmentIdentity("app:termux", RuntimeEnvironmentType.TERMUX)
        override val isInstalled get() = LocalEnvironmentManager.isTermuxInstalled(context)
        override val homePath get() = LocalEnvironmentManager.getHomeDir(context).absolutePath
        override val temporaryPath get() = LocalEnvironmentManager.getTmpDir(context).absolutePath
        override val projectsPath get() = LocalEnvironmentManager.getProjectsDir(context).absolutePath
        override val capabilities: RuntimeCapabilities
            get() {
                val bin = LocalEnvironmentManager.getBinDir(context)
                val installed = isInstalled
                return RuntimeCapabilities(
                    abi = Build.SUPPORTED_ABIS.firstOrNull(),
                    libc = RuntimeLibc.BIONIC,
                    packageManager = "pkg".takeIf { File(bin, it).canExecute() },
                    requiresRootForLaunch = false,
                    canOpenHostFiles = true,
                    supportsPty = installed,
                    supportsStdio = installed && if (TermuxStdioBackends.rustSelected(context)) {
                        TermuxStdioBackends.rustPackaged(context)
                    } else {
                        File(bin, "bash").canExecute() && File("/system/bin/setsid").canExecute()
                    }
                )
            }

        override fun hostFile(path: String): File = File(path)

        override fun processEnvironmentDefaults(): Map<String, String> = buildMap {
            val loader = File(LocalEnvironmentManager.getLibDir(context), "libtermux-exec.so")
            if (loader.isFile) put("LD_PRELOAD", loader.absolutePath)
            put("PATH", TermuxProcessEnvironment.variables(context).getValue("PATH"))
        }

        override fun resolveExecutable(
            name: String, workingDir: String, overrides: Map<String, String>
        ): String = TermuxProcessEnvironment.resolveStdioExecutable(
            context, name, File(workingDir), overrides
        ).absolutePath

        override fun startStdioProcess(
            argv: List<String>, workingDir: String, overrides: Map<String, String>, redirectErrorStream: Boolean
        ): RuntimeExecutionHandle = TermuxProcessEnvironment.startStdioProcess(
            context, argv, File(workingDir), overrides, redirectErrorStream
        )

        override suspend fun executeCommand(
            command: String, timeoutSeconds: Long, workingDir: String?, customEnv: Map<String, String>?,
            onOutputLine: ((String) -> Unit)?
        ): LocalCommandResult = TermuxProcessEnvironment.executeCommand(
            command, context, workingDir, customEnv, timeoutSeconds, onOutputLine
        )

        override suspend fun executeScriptLive(
            scriptName: String, args: List<String>, onLogLine: (String) -> Unit
        ): LocalCommandResult = TermuxProcessEnvironment.executeScriptLive(context, scriptName, args, onLogLine)

        override suspend fun executeCommandLive(
            command: String, onOutput: (String) -> Unit
        ): LocalCommandResult = TermuxProcessEnvironment.executeCommandLive(context, command, onOutput)
    }

    internal class Ubuntu(val context: Context, val install: ChrootInstall?) : RuntimeEnvironment() {
        override val identity = RuntimeEnvironmentIdentity(
            "app:chroot:${install?.path.orEmpty()}", RuntimeEnvironmentType.UBUNTU_CHROOT
        )
        override val isInstalled get() = install != null
        override val homePath get() = "/home/${install?.user ?: AuthPreferences.getInstance(context).getChrootUsernameSync()}"
        override val temporaryPath = "/tmp"
        override val projectsPath get() = "$homePath/projects"
        override val capabilities = RuntimeCapabilities(
            abi = install?.arch,
            libc = RuntimeLibc.GLIBC,
            packageManager = "apt".takeIf { install != null },
            requiresRootForLaunch = true,
            canOpenHostFiles = false,
            supportsPty = install != null,
            // The controller cannot yet clean up a per-launch stdio process tree.
            supportsStdio = false
        )

        override val offersExitPolicy get() = install != null
        override val stopsOnAppExit get() = ChrootManager.exitBehavior(context) != ChrootExitBehavior.KEEP_RUNNING

        override fun setStopOnNextExit(stop: Boolean) {
            val configured = ChrootManager.exitBehavior(context)
            ChrootManager.exitOverride = when {
                !stop -> ChrootExitBehavior.KEEP_RUNNING
                configured != ChrootExitBehavior.KEEP_RUNNING -> configured
                else -> ChrootExitBehavior.STOP_ALL
            }
        }

        override fun onAppExit() = ChrootManager.onAppExit(context)

        override suspend fun health(): RuntimeEnvironmentHealth {
            val selected = install ?: return RuntimeEnvironmentHealth.Missing
            val status = ChrootManager.refreshStatus(context, selected)
            return status?.error?.let { RuntimeEnvironmentHealth.Unavailable(it) } ?: RuntimeEnvironmentHealth.Available
        }
    }
}

sealed interface RuntimeEnvironmentHealth {
    data object Missing : RuntimeEnvironmentHealth
    data object Available : RuntimeEnvironmentHealth
    data class Unavailable(val reason: String) : RuntimeEnvironmentHealth
}

object RuntimeEnvironments {
    fun initialize(context: Context) = ChrootManager.init(context.applicationContext)

    fun onAppExit(context: Context) {
        RuntimeExecutions.onAppExit()
        current(context).onAppExit()
    }

    /** Phone runtime for local Bridge and terminal sessions. Remote connections are independent. */
    fun current(context: Context): RuntimeEnvironment {
        val app = context.applicationContext
        return if (AuthPreferences.getInstance(app).isChrootModeSync()) {
            RuntimeEnvironment.Ubuntu(app, ChrootManager.activeInstall(app))
        } else {
            appRuntime(app)
        }
    }

    /** App-owned environment for sidecars and persisted files that remain associated with the app UID. */
    fun appRuntime(context: Context): RuntimeEnvironment = RuntimeEnvironment.Termux(context.applicationContext)

    fun observeCurrent(context: Context): Flow<RuntimeEnvironment> {
        val app = context.applicationContext
        ChrootManager.init(app)
        return combine(
            AuthPreferences.getInstance(app).observeChrootMode(),
            ChrootManager.installs,
            ChrootManager.activePath,
            LocalEnvironmentManager.installerState
        ) { chroot, installs, activePath, _ ->
            if (chroot) RuntimeEnvironment.Ubuntu(app, installs.firstOrNull { it.path == activePath })
            else appRuntime(app)
        }.flowOn(Dispatchers.IO)
    }

    fun observeInstalled(context: Context): Flow<Boolean> =
        observeCurrent(context).map { it.isInstalled }.distinctUntilChanged().flowOn(Dispatchers.IO)
}
