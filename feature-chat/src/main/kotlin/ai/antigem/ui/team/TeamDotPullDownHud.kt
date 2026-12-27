package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.chat.HudPull
import ai.antigem.ui.chat.TopBarPullDownHudScaffold
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsStatusPill
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import ai.antigem.ui.designsystem.DsPresetChip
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
                    inGroup && state.groupRunning -> "讨论中"
                    inGroup -> "${members.size} 位成员"
                    state.coordinatorRunning || state.coordinatorTyping -> "回复中"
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
                            // Mode quick-switch row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                            ) {
                                DsPresetChip(
                                    label = "Dot · 单聊",
                                    selected = !inGroup,
                                    enabled = inputEnabled,
                                    onClick = {
                                        dismiss()
                                        if (inGroup) onSwitchMode(TeamDotMode.COORDINATOR)
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                DsPresetChip(
                                    label = "群聊 · ${members.size + 1}",
                                    selected = inGroup,
                                    enabled = inputEnabled,
                                    onClick = {
                                        dismiss()
                                        if (!inGroup) onSwitchMode(TeamDotMode.GROUP_CHAT)
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }

                            if (inGroup) {
                                val routingText = when (state.groupRoutingPolicy) {
                                    GroupRoutingPolicy.AUTONOMOUS -> "智能发言"
                                    GroupRoutingPolicy.ROUND_ROBIN -> "轮流发言"
                                    GroupRoutingPolicy.AUTO_RELAY -> "自动接力"
                                    GroupRoutingPolicy.MENTION_ONLY -> "仅 @ 触发"
                                }
                                val readingCount = state.groupReadingMemberIds.size
                                val subtitle = if (readingCount > 0) {
                                    "$routingText · $readingCount 位正在看消息"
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
                                                isReading || status == GroupReadStatus.READING -> "${member.displayName} · 正在看"
                                                status == GroupReadStatus.SPEAKING -> "${member.displayName} · 发言中"
                                                status == GroupReadStatus.PASSED -> "${member.displayName} · 已读"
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
                                    DotWorkProfile.PURE_CHAT -> "纯聊模式"
                                    DotWorkProfile.WORK -> "工作协同模式"
                                }
                                val activeCount = state.activeNodes.size
                                val modelLabel = state.coordinatorModelId.ifBlank { state.coordinatorDisplayName }
                                Text(
                                    text = if (activeCount > 0) {
                                        "$profileLabel · $modelLabel · $activeCount 个进行中任务"
                                    } else {
                                        "$profileLabel · $modelLabel"
                                    },
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            DsHairlineDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.24f),
                            )
                            DsButton(
                                text = if (inGroup) "群聊详情" else "Dot 控制台",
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
