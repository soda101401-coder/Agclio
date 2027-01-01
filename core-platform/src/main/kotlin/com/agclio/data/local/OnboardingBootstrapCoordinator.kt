package com.agclio.data.local

import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class OnboardingBootstrapStage {
    IDLE,
    LINUX,
    BASE_TOOLS,
    READY,
    FAILED,
}

data class OnboardingBootstrapState(
    val active: Boolean = false,
    val stage: OnboardingBootstrapStage = OnboardingBootstrapStage.IDLE,
    val percent: Int = 0,
    val message: String = "",
    val error: String? = null,
    val queuedClis: Set<String> = emptySet(),
)

/**
 * Application-scoped 3-stage onboarding provisioning pipeline:
 * 1. Apply executor & Linux mirror before extracting Linux rootfs (zero hardlink migration).
 * 2. Install mandatory Node.js / npm + optional Python 3.12 / pip into filesDir/components/
 *    and bind into the target Linux environment, then install native Git inside Linux.
 * 3. Automatically drain any CLIs queued during Step 3 once Linux + base tools are ready.
 *
 * Lives outside Activity/Compose lifecycles and requests AgclioService keepalive so switching
 * apps or locking the screen never interrupts downloads.
 */
object OnboardingBootstrapCoordinator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(OnboardingBootstrapState())
    val state: StateFlow<OnboardingBootstrapState> = _state.asStateFlow()

    @Volatile
    var onKeepAliveRequested: ((Context) -> Unit)? = null

    @Volatile private var activeJob: Job? = null
    @Volatile
    private var activeDistro: LinuxTerminalRuntime = LinuxTerminalRuntime.UBUNTU

    fun hasActiveDownloads(): Boolean {
        if (_state.value.active) return true
        if (LinuxEnvironmentManager.states.value.values.any { it.phase.busy }) return true
        if (SharedTools.states.value.values.any { it.running }) return true
        if (LocalCliJobs.hasActiveOperations()) return true
        if (DshLocalRuntime.status.value.phase == DshLocalRuntime.Phase.INSTALLING) return true
        return false
    }

    fun requestKeepAlive(context: Context) {
        runCatching { onKeepAliveRequested?.invoke(context.applicationContext) }
    }

    fun toggleQueuedCli(context: Context, cliId: String) {
        val current = _state.value
        val next = if (cliId in current.queuedClis) current.queuedClis - cliId else current.queuedClis + cliId
        _state.value = current.copy(queuedClis = next)
        if (cliId in next && current.stage == OnboardingBootstrapStage.READY) {
            scope.launch { drainQueuedClis(context.applicationContext) }
        }
    }

    @Synchronized
    fun start(
        context: Context,
        distro: LinuxTerminalRuntime = LinuxTerminalRuntime.UBUNTU,
        executor: LinuxExecutorPreference,
        imageSource: LinuxImageSourcePreference,
        includePython: Boolean,
        localArchiveUri: Uri? = null,
    ) {
        val app = context.applicationContext
        if (activeJob?.isActive == true) return
        activeDistro = distro
        // Persist target distro immediately so cold-start selection, MainActivity observer,
        // installCli(), and drainQueuedClis() all resolve the exact same Linux environment.
        AuthPreferences.getInstance(app)
            .saveEnvironmentTypeSync(RuntimeEnvironments.independentSelection(distro))
        requestKeepAlive(app)

        activeJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // Stage 1: Set executor & Linux mirror before rootfs creation to avoid hardlink migration.
                LinuxEnvironmentManager.setImageSourcePreference(app, imageSource)
                if (!LinuxEnvironmentManager.installed(app, distro)) {
                    runCatching { LinuxEnvironmentManager.setExecutorPreference(app, distro, executor) }
                    _state.value = _state.value.copy(
                        active = true,
                        stage = OnboardingBootstrapStage.LINUX,
                        percent = 4,
                        message = "",
                        error = null,
                    )
                    if (localArchiveUri != null) {
                        LinuxEnvironmentManager.importLocalArchive(app, distro, localArchiveUri)
                    } else {
                        LinuxEnvironmentManager.start(app, distro)
                    }
                    awaitLinuxReady(app, distro)
                }

                // Stage 2: Mandatory Node.js / npm + optional Python 3.12 / pip into filesDir/components/,
                // activated into the installed Linux environment, followed by native Git inside Linux.
                _state.value = _state.value.copy(
                    active = true,
                    stage = OnboardingBootstrapStage.BASE_TOOLS,
                    percent = 68,
                    message = SharedTool.NODE.title,
                    error = null,
                )
                ensurePortableTool(app, distro, SharedTool.NODE)

                if (includePython) {
                    _state.value = _state.value.copy(
                        percent = 80,
                        message = SharedTool.PYTHON.title,
                    )
                    ensurePortableTool(app, distro, SharedTool.PYTHON)
                }

                _state.value = _state.value.copy(
                    percent = 90,
                    message = SharedTool.GIT.title,
                )
                ensureNativeGit(app, distro)

                _state.value = _state.value.copy(
                    active = false,
                    stage = OnboardingBootstrapStage.READY,
                    percent = 100,
                    message = "",
                    error = null,
                )

                // Stage 3: Automatically start any CLIs queued during onboarding.
                drainQueuedClis(app)
            } catch (cancelled: CancellationException) {
                val owner = currentCoroutineContext()[Job]
                synchronized(OnboardingBootstrapCoordinator) {
                    if (activeJob === owner && _state.value.active) {
                        _state.value = _state.value.copy(active = false, stage = OnboardingBootstrapStage.IDLE,
                            percent = 0, message = "", error = null)
                    }
                }
                throw cancelled
            } catch (failure: Exception) {
                _state.value = _state.value.copy(
                    active = false,
                    stage = OnboardingBootstrapStage.FAILED,
                    error = failure.message ?: "Setup failed",
                )
            }
        }
        activeJob?.start()
    }

    private suspend fun awaitLinuxReady(app: Context, distro: LinuxTerminalRuntime) {
        while (true) {
            val status = LinuxEnvironmentManager.states.value[distro]
            val pct = ((status?.percent ?: 0).coerceIn(0, 100) * 64) / 100
            _state.value = _state.value.copy(
                percent = maxOf(_state.value.percent, pct),
                message = status?.detail.orEmpty(),
            )
            if (LinuxEnvironmentManager.installed(app, distro) && status?.phase?.busy != true) {
                return
            }
            if (status?.phase == LinuxInstallPhase.FAILED || status?.phase == LinuxInstallPhase.CANCELLED) {
                error(status.error ?: "Linux runtime installation failed")
            }
            delay(300)
        }
    }

    private suspend fun ensurePortableTool(
        app: Context,
        distro: LinuxTerminalRuntime,
        tool: SharedTool,
    ) {
        if (SharedTools.version(app, tool).isNullOrBlank()) {
            SharedTools.install(app, tool)
            withTimeoutOrNull(2_000) { SharedTools.states.first { it[tool]?.running == true } }
            SharedTools.states.first { it[tool]?.running != true }
            val finalState = SharedTools.states.value[tool]
            if (finalState?.failed == true) {
                error(finalState.message.ifBlank { "${tool.title} installation failed" })
            }
        }
        val version = SharedTools.version(app, tool)
        if (!version.isNullOrBlank()) {
            runCatching { SharedTools.activateEnvironmentTool(app, distro, tool, version) }
        }
    }

    private suspend fun ensureNativeGit(app: Context, distro: LinuxTerminalRuntime) {
        val runtime = RuntimeEnvironments.byId(app, "app:linux:${distro.container}")
            ?: RuntimeEnvironments.current(app)
        if (!SharedTools.canInstallNative(runtime, SharedTool.GIT)) return
        SharedTools.installNative(app, SharedTool.GIT, runtime = runtime)
        withTimeoutOrNull(2_000) { SharedTools.states.first { it[SharedTool.GIT]?.running == true } }
        SharedTools.states.first { it[SharedTool.GIT]?.running != true }
        val finalState = SharedTools.states.value[SharedTool.GIT]
        if (finalState?.failed == true) {
            error(finalState.message.ifBlank { "${SharedTool.GIT.title} installation failed" })
        }
    }

    fun installCli(context: Context, cliId: String) {
        val app = context.applicationContext
        requestKeepAlive(app)
        val origin = RuntimeEnvironments.byId(app, "app:linux:${activeDistro.container}")
            ?.takeIf { it.isInstalled }?.identity ?: return
        if (cliId == "dsh") {
            scope.launch { DshLocalRuntime.install(app, origin = origin) }
        } else if (LocalCliJobs.available(app)) {
            LocalCliJobs.start(app, cliId, "install", origin)
        }
    }

    private fun drainQueuedClis(app: Context) {
        val queued = _state.value.queuedClis
        if (queued.isEmpty()) return
        val runtime = RuntimeEnvironments.byId(app, "app:linux:${activeDistro.container}") ?: return
        if (!runtime.isInstalled) return
        _state.value = _state.value.copy(queuedClis = emptySet())
        queued.forEach { cliId -> installCli(app, cliId) }
    }
}
