package ai.antigem.ui.settings

import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalProviderWakeCoordinator
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.ProviderFocusLeaseStore
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.RustBridgeControlStore
import ai.antigem.domain.model.AgentKind
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext

/**
 * Holds a focus lease while a provider's settings or management page is open,
 * and asynchronously wakes the CLI if it was idle-reaped so login, quota,
 * plugins, and MCP controls work immediately without returning to chat.
 */
@Composable
internal fun ProviderFocusLeaseEffect(
    token: String,
    providerWire: String?,
    agentKind: AgentKind? = null,
    runtimeId: String? = null,
) {
    val context = LocalContext.current
    val effectiveRuntimeId = runtimeId ?: RuntimeEnvironments.current(context).id

    DisposableEffect(token, providerWire, effectiveRuntimeId) {
        if (providerWire != null && !AuthPreferences.isRemoteEndpoint()) {
            ProviderFocusLeaseStore.acquire(
                token = token,
                provider = providerWire,
                runtimeId = effectiveRuntimeId,
                reason = "settings",
            )
        } else {
            ProviderFocusLeaseStore.release(token)
        }
        onDispose {
            ProviderFocusLeaseStore.release(token)
        }
    }

    LaunchedEffect(token, agentKind, effectiveRuntimeId) {
        if (agentKind == null || agentKind == AgentKind.CLAUDE || AuthPreferences.isRemoteEndpoint()) {
            return@LaunchedEffect
        }
        if (LocalServerManager.rustHostStatus.value !is LocalServerStatus.Running) {
            return@LaunchedEffect
        }
        val wire = ProviderFocusLeaseStore.providerWireId(agentKind)
        if (RustBridgeControlStore.runtimeSlots.value[wire]?.isWarm == true) {
            return@LaunchedEffect
        }
        runCatching {
            LocalProviderWakeCoordinator.ensureReady(
                context = context,
                provider = wire,
                profile = AgentPersistentStorage.activeProfile(context),
                runtimeId = effectiveRuntimeId,
            )
        }
    }
}
