package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.chat.HudPull
import com.agclio.ui.chat.TopBarPullDownHudScaffold
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsStatusPill
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import com.agclio.ui.designsystem.DsPresetChip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TeamDotPullDownHudOverlay(
    pull: HudPull,
    state: TeamDotUiState,
    members: List<GroupMemberConfig>,
    onSwitchMode: (TeamDotMode) -> Unit,
    onSelectRoom: ((String) -> Unit)? = null,
    onOpenSettings: () -> Unit,
    onNudgeMember: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val spacing = AgclioDesign.spacing
    val inGroup = state.mode == TeamDotMode.GROUP_CHAT
    val groupHeaderLabel = if (state.groupName.isNotBlank()) {
        "${state.groupName} · ${members.size + 1}"
    } else {
        stringResource(R.string.team_dot_group_title_count, members.size + 1)
    }
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl

    TopBarPullDownHudScaffold(
        pull = pull,
        modifier = modifier,
        header = {
            Row(
                Modifier.fillMaxWidth().heightIn(min = AgclioDesign.sizes.primaryPillHeight),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                Box(Modifier.weight(1f)) {
                    Row(
                        Modifier.graphicsLayer {
                            val headerProgress = (pull.progress * 2.15f).coerceIn(0f, 1f)
                            val remaining = 1f - headerProgress
                            val dx = ((pull.panel.width - size.width) / 2f - spacing.lg.toPx()).coerceAtLeast(0f)
                            translationX = (if (rtl) -dx else dx) * remaining
                        },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TeamDotHeaderIdentity(
                            isGroup = inGroup,
                            coordinatorAgent = state.coordinatorAgent,
                            groupAvatarEmoji = state.groupAvatarEmoji,
                            members = members,
                            groupLabel = groupHeaderLabel,
                            wrapCoordinatorInCircle = false,
                        )
                    }
                }
                val statusLabel = when {
                    inGroup && state.groupRunning -> stringResource(R.string.team_dot_hud_status_discussing)
                    inGroup -> stringResource(R.string.team_dot_hud_status_members_count, members.size)
                    state.coordinatorRunning || state.coordinatorTyping -> stringResource(R.string.team_dot_hud_status_replying)
                    else -> state.coordinatorModelId.ifBlank { state.coordinatorDisplayName }
                }
                val statusDot = when {
                    inGroup && state.groupRunning -> AppColors.success
                    !inGroup && (state.coordinatorRunning || state.coordinatorTyping) -> AppColors.success
                    else -> MaterialTheme.colorScheme.primary
                }
                Box(
                    Modifier.widthIn(max = 148.dp).graphicsLayer {
                        alpha = ((pull.progress - 0.16f) / 0.50f).coerceIn(0f, 1f)
                    },
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    DsStatusPill(label = statusLabel, dotColor = statusDot)
                }
            }
        },
    ) { dismiss, inputEnabled ->
                            // Room quick-switch row (multi-room chips when >2 rooms exist)
                            if (state.rooms.size > 2 && onSelectRoom != null) {
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    state.rooms.forEach { room ->
                                        DsPresetChip(
                                            label = roomDisplayTitle(room),
                                            selected = room.id == state.activeThreadId,
                                            enabled = inputEnabled,
                                            onClick = {
                                                dismiss()
                                                onSelectRoom(room.id)
                                            },
                                        )
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                                ) {
                                    DsPresetChip(
                                        label = stringResource(R.string.team_dot_hud_mode_direct),
                                        selected = !inGroup,
                                        enabled = inputEnabled,
                                        onClick = {
                                            dismiss()
                                            if (inGroup) onSwitchMode(TeamDotMode.COORDINATOR)
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                    DsPresetChip(
                                        label = stringResource(R.string.team_dot_hud_mode_group, members.size + 1),
                                        selected = inGroup,
                                        enabled = inputEnabled,
                                        onClick = {
                                            dismiss()
                                            if (!inGroup) onSwitchMode(TeamDotMode.GROUP_CHAT)
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }

                            if (inGroup) {
                                val routingText = when (state.groupRoutingPolicy) {
                                    GroupRoutingPolicy.AUTONOMOUS -> stringResource(R.string.team_dot_routing_autonomous)
                                    GroupRoutingPolicy.ROUND_ROBIN -> stringResource(R.string.team_dot_routing_round_robin)
                                    GroupRoutingPolicy.AUTO_RELAY -> stringResource(R.string.team_dot_routing_auto_relay)
                                    GroupRoutingPolicy.MENTION_ONLY -> stringResource(R.string.team_dot_routing_mention_only)
                                }
                                val readingCount = state.groupReadingMemberIds.size
                                val subtitle = if (readingCount > 0) {
                                    stringResource(R.string.team_dot_hud_reading_members, routingText, readingCount)
                                } else {
                                    routingText
                                }
                                Text(
                                    text = subtitle,
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (members.isNotEmpty()) {
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        val latestReceipts = state.groupReceipts.values.lastOrNull().orEmpty()
                                        members.forEach { member ->
                                            val isReading = member.memberId in state.groupReadingMemberIds
                                            val status = latestReceipts[member.memberId]
                                            val chipText = when {
                                                isReading || status == GroupReadStatus.READING -> stringResource(R.string.team_dot_hud_chip_reading, member.displayName)
                                                status == GroupReadStatus.SPEAKING -> stringResource(R.string.team_dot_hud_chip_speaking, member.displayName)
                                                status == GroupReadStatus.PASSED -> stringResource(R.string.team_dot_hud_chip_passed, member.displayName)
                                                else -> member.displayName
                                            }
                                            DsPresetChip(
                                                label = chipText,
                                                selected = isReading || status == GroupReadStatus.SPEAKING,
                                                enabled = inputEnabled && onNudgeMember != null,
                                                onClick = {
                                                    dismiss()
                                                    onNudgeMember?.invoke(member.memberId)
                                                },
                                            )
                                        }
                                    }
                                }
                            } else {
                                val profileLabel = when (state.dotWorkProfile) {
                                    DotWorkProfile.PURE_CHAT -> stringResource(R.string.team_dot_profile_pure_chat)
                                    DotWorkProfile.WORK -> stringResource(R.string.team_dot_profile_work)
                                }
                                val activeCount = state.activeNodes.size
                                val modelLabel = state.coordinatorModelId.ifBlank { state.coordinatorDisplayName }
                                Text(
                                    text = if (activeCount > 0) {
                                        stringResource(R.string.team_dot_hud_active_tasks, profileLabel, modelLabel, activeCount)
                                    } else {
                                        "$profileLabel · $modelLabel"
                                    },
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            DsHairlineDivider()
                            DsButton(
                                text = stringResource(if (inGroup) R.string.team_dot_hud_group_details else R.string.team_dot_hud_dot_console),
                                inputEnabled = inputEnabled,
                                size = DsButtonSize.COMPACT,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    dismiss()
                                    onOpenSettings()
                                },
                            )
    }
}
