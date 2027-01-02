package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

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

