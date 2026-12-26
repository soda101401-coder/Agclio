package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AndroidHostMode
import ai.antigem.data.preferences.AndroidHostModePreferences
import ai.antigem.data.automation.LocalAutomationPermissions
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
}
