package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsChoiceRow
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsGroup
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

