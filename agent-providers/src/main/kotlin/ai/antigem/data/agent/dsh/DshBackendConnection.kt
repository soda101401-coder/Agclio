package ai.antigem.data.agent.dsh

import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import java.io.IOException
import kotlinx.coroutines.CancellationException

// Android host lifecycle and explicit Rust connection settings.

internal suspend fun DshBackendService.connectRemoteImpl(
    baseUrlOrLaunchUrl: String,
    hostHeader: String? = null,
    generation: DshConnectionTransitions.Generation = connectionTransitions.generation,
): Result<Unit> = connectionTransitions.connect(generation) {
    val native = nativeSettingsOwner
    val route = native.remoteRoute
        ?: return@connect Result.failure(IOException("DSH Rust provider gateway unavailable"))
    fun current() = connectionTransitions.isCurrent(generation)
    try {
        connectionTransitions.transition(generation) { _error.value = null }
            ?: return@connect Result.failure(DshLocalRuntime.ExplicitlyStopped())
        route.connectExplicit(baseUrlOrLaunchUrl, hostHeader, ::current) { publish ->
            connectionTransitions.transition(generation) {
                publish()
                true
            } == true
        }
        native.refresh(userInitiated = true, stillRequested = ::current, onFailure = { message ->
            if (current()) _error.value = message
        })
        Result.success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // Do not propagate a server error body or a user-supplied launch token to the UI/logs.
        val error = IOException("远程 DSH 连接失败，请检查地址和凭据")
        connectionTransitions.transition(generation) { _error.value = error.message }
        Result.failure(error)
    }
} ?: Result.failure(DshLocalRuntime.ExplicitlyStopped())

internal suspend fun DshBackendService.installLocalEngineImpl(): Result<String> {
    _error.value = null
    val forceUpdate = DshLocalRuntime.status.value.installed
    return DshLocalRuntime.install(context, forceUpdate = forceUpdate).onFailure { err ->
        _error.value = err.message ?: "安装 DSH 失败"
    }
}

internal suspend fun DshBackendService.probeLocalEngineImpl(): DshLocalRuntime.Status = DshLocalRuntime.probe(context)

internal fun DshBackendService.clearRemoteEndpointImpl() {
    preferences.setRemoteEndpoint("", "")
}

internal suspend fun DshBackendService.disconnectImpl(stopLocalEngine: Boolean = false) {
    DshChatBackend.activeInstance?.takeIf { it.service === this }?.localTeam?.onDisconnect()
    _schedules.value = emptyList()
    _accountAlert.value = null
    _accountNotifications.value = emptyList()
    _trajectory.value = DshTrajectorySnapshot()
    _runtimeSkills.value = emptyList()
    _pluginInstallRequestId.value = null
    accountManager.detach()
    runtimeFailures.clear()
    _backgroundJobs.value = emptyList()
    if (stopLocalEngine) {
        DshLocalRuntime.stopExplicitly(context)
    }
}


