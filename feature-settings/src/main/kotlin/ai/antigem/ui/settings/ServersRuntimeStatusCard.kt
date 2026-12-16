package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsMetricTileData
import ai.antigem.ui.designsystem.DsMetricTileRow
import ai.antigem.ui.designsystem.DsStatusHeroCard
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RuntimeEnvironmentHealth
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.ui.components.LinuxDistroBrandLogo
import ai.antigem.ui.components.toVisualStatus
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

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
    var localHealth by remember(activeLocalDistro, installedDistros, remote) {
        mutableStateOf<RuntimeEnvironmentHealth?>(null)
    }
    LaunchedEffect(activeLocalDistro, installedDistros, remote) {
        localHealth = if (!remote && activeLocalDistro != null) {
            RuntimeEnvironments.independentLinux(context, activeLocalDistro).health()
        } else null
    }
    val localForwards by RemoteServerManager.localForwards.collectAsState()
    val configuredForwardsCount = remember(context, runtimePage) { authPrefs.getPortForwardsSync().size }
    val activeForwardsCount = localForwards.values.count { it.opened }
    val activeExecutorLabel = if (!remote && activeLocalDistro != null && activeLocalDistro in installedDistros) {
        val pref = remember(context, activeLocalDistro, executorRefreshTick) {
            LinuxEnvironmentManager.executorPreference(context, activeLocalDistro)
        }
        linuxExecutorShortLabel(pref)
    } else null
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
            null -> stringResource(if (liveBridge) R.string.linux_guide_host_connected else R.string.linux_guide_host_disconnected)
        }
    } else {
        stringResource(if (liveHub && liveBridge) R.string.servers_settings_screen_connection_online else R.string.servers_settings_screen_connection_incomplete)
    }
    val heroStatusLabel = if (!remote) {
        stringResource(hostVisual.labelRes)
    } else {
        stringResource(if (liveBridge) R.string.servers_settings_screen_connection_online else R.string.servers_settings_screen_connection_incomplete)
    }
    val heroTone = if (!remote) {
        when (localHealth) {
            RuntimeEnvironmentHealth.Missing, is RuntimeEnvironmentHealth.Unavailable -> DsStatusTone.WARNING
            else -> hostVisual.tone
        }
    } else {
        if (liveHub && liveBridge) DsStatusTone.SUCCESS else DsStatusTone.WARNING
    }
    val runtimeMetrics = buildList {
        add(
            DsMetricTileData(
                label = stringResource(R.string.status_card_runtime_distro),
                value = heroTitle,
                caption = if (!remote) stringResource(R.string.status_card_runtime_installed_count, installedDistros.size) else null
            )
        )
        if (!remote) {
            add(
                DsMetricTileData(
                    label = stringResource(R.string.status_card_runtime_executor),
                    value = activeExecutorLabel ?: "—"
                )
            )
        } else {
            add(
                DsMetricTileData(
                    label = stringResource(R.string.status_card_runtime_hub),
                    value = stringResource(if (liveHub) R.string.servers_settings_screen_connection_online else R.string.servers_settings_screen_connection_incomplete),
                    tone = if (liveHub) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
                )
            )
        }
        add(
            DsMetricTileData(
                label = stringResource(R.string.status_card_runtime_host_bridge),
                value = stringResource(if (liveBridge) R.string.linux_guide_host_connected else R.string.linux_guide_host_disconnected),
                tone = if (liveBridge) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
            )
        )
        add(
            DsMetricTileData(
                label = stringResource(R.string.status_card_runtime_forwards),
                value = configuredForwardsCount.toString(),
                caption = if (remote && activeForwardsCount > 0) stringResource(R.string.status_card_runtime_forwards_active, activeForwardsCount) else null
            )
        )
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
    ) {
        DsMetricTileRow(items = runtimeMetrics)
    }
}
