package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun TeamDotModeSelector(mode: TeamDotMode, onSetMode: (TeamDotMode) -> Unit) {
    DsSectionHeader(title = stringResource(R.string.team_dot_mode_section))
    DsAdaptiveSlidingSelector(
        options = listOf(
            DsSegmentOption(TeamDotMode.COORDINATOR, stringResource(R.string.team_dot_mode_coordinator)),
            DsSegmentOption(TeamDotMode.GROUP_CHAT, stringResource(R.string.team_dot_mode_group)),
        ),
        selected = mode,
        onSelect = onSetMode,
    )
}

