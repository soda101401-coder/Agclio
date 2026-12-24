package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RuntimeEnvironmentHealth
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.ui.components.LinuxDistroBrandLogo
import ai.antigem.ui.components.toVisualStatus
import ai.antigem.ui.designsystem.DsStatusHeroCard
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

@Composable
internal fun ServersRuntimeStatusCard(
    activeLocalDistro: LinuxTerminalRuntime?,
    installedDistros: List<LinuxTerminalRuntime>,
    remote: Boolean,
    tunnel: Boolean,
    rustHostStatus: LocalServerStatus,
    liveBridge: Boolean,
    liveHub: Boolean,
    runtimePage: RuntimePage?,
    executorRefreshTick: Long,
    authPrefs: AuthPreferences,
    cardBg: Color,
) {
    val context = LocalContext.current
    var localHealth by remember(activeLocalDistro, installedDistros, remote, executorRefreshTick) {
        mutableStateOf<RuntimeEnvironmentHealth?>(null)
    }
    LaunchedEffect(activeLocalDistro, installedDistros, remote, executorRefreshTick) {
        localHealth = if (!remote && activeLocalDistro != null) {
            RuntimeEnvironments.independentLinux(context, activeLocalDistro).health()
        } else null
    }
    val localForwards by RemoteServerManager.localForwards.collectAsStateWithLifecycle()
    val configuredForwardsCount = remember(context, runtimePage) { authPrefs.getPortForwardsSync().size }
    val activeForwardsCount = localForwards.values.count { it.opened }
    val hostVisual = rustHostStatus.toVisualStatus()
    val heroTitle = when {
        !remote -> activeLocalDistro?.title ?: stringResource(R.string.linux_independent_title)
        tunnel -> stringResource(R.string.agclio_ui_runtime_tunnel)
        else -> stringResource(R.string.agclio_ui_runtime_server)
    }
    val heroSubtitle = if (!remote) {
        when (val health = localHealth) {
            RuntimeEnvironmentHealth.Available -> stringResource(R.string.status_card_runtime_health_available)
            RuntimeEnvironmentHealth.Missing -> stringResource(R.string.status_card_runtime_health_missing)
            is RuntimeEnvironmentHealth.Unavailable -> health.reason
            null -> null
        }
    } else {
        when {
            activeForwardsCount > 0 -> stringResource(R.string.status_card_runtime_forwards_active, activeForwardsCount)
            configuredForwardsCount > 0 -> stringResource(R.string.forward_rules, configuredForwardsCount)
            else -> null
        }
    }
    val heroStatusLabel = if (!remote) {
        stringResource(hostVisual.labelRes)
    } else {
        stringResource(if (liveHub && liveBridge) R.string.servers_settings_screen_connection_online else R.string.servers_settings_screen_connection_incomplete)
    }
    val heroTone = if (!remote) {
        when (localHealth) {
            RuntimeEnvironmentHealth.Missing, is RuntimeEnvironmentHealth.Unavailable -> DsStatusTone.WARNING
            else -> hostVisual.tone
        }
    } else {
        if (liveHub && liveBridge) DsStatusTone.SUCCESS else DsStatusTone.WARNING
    }
    DsStatusHeroCard(
        title = heroTitle,
        subtitle = heroSubtitle,
        statusLabel = heroStatusLabel,
        tone = heroTone,
        lifecycleDot = if (!remote) liveBridge else (liveHub && liveBridge),
        leading = if (!remote && activeLocalDistro != null) {
            { LinuxDistroBrandLogo(activeLocalDistro.name) }
        } else null,
        containerColor = cardBg
    )
}
