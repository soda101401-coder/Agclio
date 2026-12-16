package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.RootChrootCompanion
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

@Composable
internal fun RootCompanionSettings(cardBg: Color) {
    val context = LocalContext.current
    var available by remember(context) { mutableStateOf(RootChrootCompanion.setupAvailable(context)) }
    if (!available) return
    DsSectionHeader(stringResource(R.string.root_companion_section))
    DsSettingsGroup(1, containerColor = cardBg) {
        DsSettingsRow(
            title = stringResource(R.string.root_companion_open_setup),
            subtitle = stringResource(R.string.root_companion_open_description),
            icon = DsRoundedIcons.Terminal,
            onClick = { if (!RootChrootCompanion.openSetupFromSettings(context)) available = false },
        )
    }
}
