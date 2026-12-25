package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.session.RustBridgeControlStore
import ai.antigem.data.local.LocalServerManager
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import ai.antigem.data.preferences.AndroidHostMode
import ai.antigem.data.preferences.AndroidHostModePreferences
import ai.antigem.data.automation.LocalAutomationPermissions
import ai.antigem.domain.AppRuntimeStrategy
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun AppRuntimeStrategySettings() {
    val context = LocalContext.current
    val hostPreference = remember(context) { AndroidHostModePreferences.mode(context) }
    val hostMode by hostPreference.collectAsStateWithLifecycle()
    val onDemand = hostMode == AndroidHostMode.ON_DEMAND
    SettingsSection(footer = stringResource(if (onDemand)
        R.string.settings_android_host_mode_on_demand_summary else R.string.settings_android_host_mode_continuous_summary)) {
        DsSettingsGroup(count = if (onDemand) 2 else 1) { index ->
            if (index == 0) {
                DsOptionRow(
                    title = stringResource(R.string.settings_android_host_mode),
                    options = listOf(
                        DsSegmentOption(AndroidHostMode.CONTINUOUS, stringResource(R.string.settings_android_host_mode_continuous)),
                        DsSegmentOption(AndroidHostMode.ON_DEMAND, stringResource(R.string.settings_android_host_mode_on_demand)),
                    ),
                    selected = hostMode,
                    onSelect = { AndroidHostModePreferences.setMode(context, it) },
                )
            } else {
                DsSettingsRow(
                    title = stringResource(R.string.settings_android_host_autostart),
                    showChevron = true,
                    onClick = { LocalAutomationPermissions.openAutoStartSettings(context) },
                )
            }
        }
    }
    val policy by RustBridgeControlStore.lifecyclePolicy.collectAsStateWithLifecycle()
    val selected=AppRuntimeStrategy.entries.firstOrNull{it.name.equals(policy.strategy,ignoreCase=true)}
        ?: if(policy.mode==ai.antigem.data.session.RuntimeLifecycleMode.KEEP_WARM)AppRuntimeStrategy.FAST else AppRuntimeStrategy.BALANCED
    val scope=rememberCoroutineScope();var updating by remember{mutableStateOf(false)}
    LaunchedEffect(context){RustBridgeControlStore.refreshLifecycle()}
    val detail = stringResource(
        when (selected) {
            AppRuntimeStrategy.MEMORY -> R.string.settings_app_runtime_strategy_memory_summary
            AppRuntimeStrategy.BALANCED -> R.string.settings_app_runtime_strategy_balanced_summary
            AppRuntimeStrategy.FAST -> R.string.settings_app_runtime_strategy_fast_summary
        }
    )
    val protected = stringResource(R.string.settings_app_runtime_strategy_protected)
    val idleReapNote = if (policy.idleReapSecs > 0L) {
        stringResource(R.string.settings_runtime_idle_reap_label, policy.idleReapSecs.toInt())
    } else null
    val updateFailedText = stringResource(R.string.settings_runtime_mode_update_failed)
    val footerText = listOfNotNull(detail, idleReapNote, protected).joinToString("\n\n")
    SettingsSection(footer = footerText) {
        DsSettingsGroup(count = 1) {
            DsOptionRow(
                title = stringResource(R.string.settings_app_runtime_strategy),
                options = listOf(
                    AppRuntimeStrategy.MEMORY to stringResource(R.string.settings_app_runtime_strategy_memory),
                    AppRuntimeStrategy.BALANCED to stringResource(R.string.settings_app_runtime_strategy_balanced),
                    AppRuntimeStrategy.FAST to stringResource(R.string.settings_app_runtime_strategy_fast),
                ).map { (v, l) -> DsSegmentOption(v, l) },
                selected = selected,
                enabled = !updating,
                onSelect = { chosen -> scope.launch {
                    updating=true
                    try {
                        LocalServerManager.prepareLocalChatHost(context)
                        RustBridgeControlStore.updateLifecyclePolicy(strategy=chosen.name.lowercase(java.util.Locale.ROOT))
                            .onFailure { err ->
                                ai.antigem.ui.components.AppToastHelper.showToast(
                                    err.message ?: updateFailedText,
                                    ai.antigem.ui.components.ChatToastType.ERROR,
                                )
                            }
                    }
                    finally { updating=false }
                } },
            )
        }
    }
}
