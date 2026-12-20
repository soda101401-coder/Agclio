package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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

@Composable
internal fun TeamDotGroupSettings(
    state: TeamDotUiState,
    onToggleGroupMember: (TeamDotModelOption) -> Unit,
    onSetRoutingPolicy: (GroupRoutingPolicy) -> Unit,
    onSetMaxRelayRounds: (Int) -> Unit,
) {
    DsSectionHeader(title = stringResource(R.string.team_dot_group_members_section))
    val selectedMembers = state.groupMembers.associateBy { it.memberId }
    val options = (state.groupModelOptions + state.groupMembers.map {
        TeamDotModelOption(it.agentKind, it.modelId, it.displayName)
    }).distinctBy { it.groupMemberId }
    if (options.isNotEmpty()) {
        DsSettingsGroup(count = options.size) { index ->
            val option = options[index]
            val member = selectedMembers[option.groupMemberId]
            DsChoiceRow(
                title = option.displayName,
                subtitle = member?.let { "@${it.mentionHandle}" } ?: agentDisplayName(option.agentKind),
                selected = member != null,
                enabled = member != null || selectedMembers.size < TeamDotPreferences.MAX_GROUP_MEMBERS,
                onClick = { onToggleGroupMember(option) },
                leading = { AgentBrandLogo(agent = option.agentKind, size = 20.dp) },
            )
        }
    }
    DsSectionFooter(text = stringResource(R.string.team_dot_group_members_hint))
    DsSectionHeader(title = stringResource(R.string.team_dot_group_routing_section))
    DsAdaptiveSlidingSelector(
        options = listOf(
            DsSegmentOption(GroupRoutingPolicy.AUTONOMOUS, stringResource(R.string.team_dot_routing_autonomous)),
            DsSegmentOption(GroupRoutingPolicy.MENTION_ONLY, stringResource(R.string.team_dot_routing_mention)),
            DsSegmentOption(GroupRoutingPolicy.AUTO_RELAY, stringResource(R.string.team_dot_routing_auto_relay)),
            DsSegmentOption(GroupRoutingPolicy.ROUND_ROBIN, stringResource(R.string.team_dot_routing_round_robin)),
        ),
        selected = state.groupRoutingPolicy,
        onSelect = onSetRoutingPolicy,
    )
    DsExpandableContent(expanded = state.groupRoutingPolicy == GroupRoutingPolicy.AUTO_RELAY) {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
            DsSectionHeader(title = stringResource(R.string.team_dot_group_max_rounds_section))
            DsAdaptiveSlidingSelector(
                options = (3..5).map { DsSegmentOption(it, stringResource(R.string.team_dot_group_round_value, it)) },
                selected = state.maxRelayRounds,
                onSelect = onSetMaxRelayRounds,
            )
        }
    }
}
