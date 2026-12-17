package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AppRuntimeStrategyPreferences
import ai.antigem.domain.AppRuntimeStrategy
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsSubPage
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun AppRuntimeStrategySettings() {
    val context = LocalContext.current
    val preference = remember(context) { AppRuntimeStrategyPreferences.strategy(context) }
    val selected by preference.collectAsStateWithLifecycle()
    val detail = stringResource(
        when (selected) {
            AppRuntimeStrategy.MEMORY -> R.string.settings_app_runtime_strategy_memory_summary
            AppRuntimeStrategy.BALANCED -> R.string.settings_app_runtime_strategy_balanced_summary
            AppRuntimeStrategy.FAST -> R.string.settings_app_runtime_strategy_fast_summary
        }
    )
    val protected = stringResource(R.string.settings_app_runtime_strategy_protected)
    DsSettingsSubPage {
        SettingsSection(footer = "$detail\n\n$protected") {
            DsSettingsGroup(count = 1) {
                Box(Modifier.padding(AgclioDesign.spacing.md)) {
                    SettingsSegments(
                        options = listOf(
                            AppRuntimeStrategy.MEMORY to stringResource(R.string.settings_app_runtime_strategy_memory),
                            AppRuntimeStrategy.BALANCED to stringResource(R.string.settings_app_runtime_strategy_balanced),
                            AppRuntimeStrategy.FAST to stringResource(R.string.settings_app_runtime_strategy_fast),
                        ),
                        selected = selected,
                        onSelect = { AppRuntimeStrategyPreferences.setStrategy(context, it) },
                    )
                }
            }
        }
    }
}
