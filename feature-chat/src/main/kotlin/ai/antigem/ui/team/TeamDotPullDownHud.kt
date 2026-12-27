package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalDarkWorkspaceUi
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.rememberPopupMotionStyle
import ai.antigem.ui.chat.HudPull
import ai.antigem.ui.chat.topBarPullDownHud
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.dsExpandedSurfaceColor
import ai.antigem.ui.designsystem.dsReadableFloatingBackground
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.draw.drawBehind
import ai.antigem.ui.designsystem.dsReportButtonAnchor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.layout.width
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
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
    DisposableEffect(pull) { onDispose { pull.dispose() } }
    if (!pull.mounted) return

    val scope = rememberCoroutineScope()
    val reduced = AgclioDesign.reducedMotion
    val dark = isAppInDarkTheme()
    val motionStyle = rememberPopupMotionStyle()
    val dismiss = remember(pull, reduced, scope, motionStyle) {
        { pull.finish(scope, open = false, reduced = reduced, motionStyle = motionStyle) }
    }
    BackHandler(onBack = dismiss)

    val spacing = AgclioDesign.spacing
    val corner = AgclioDesign.radii.popover
    val base = dsElevatedFloatingSurfaceColor()
    val fixedDark = LocalDarkWorkspaceUi.current
    val surfaceColor = if (fixedDark) {
        base.copy(alpha = 1f)
    } else {
        dsExpandedSurfaceColor(base = base, isDark = dark)
    }
    val inGroup = state.mode == TeamDotMode.GROUP_CHAT
    val groupHeaderLabel = if (state.groupName.isNotBlank()) {
        "${state.groupName} · ${members.size + 1}"
    } else {
        stringResource(R.string.team_dot_group_title_count, members.size + 1)
    }
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    val inputEnabled = pull.interactive

    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(
            Modifier.fillMaxSize()
                .drawBehind {
                    val a = AppMotion.Sheet.scrimAlpha(pull.progress, dark)
                    if (a > 0f) drawRect(Color.Black.copy(alpha = a))
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = inputEnabled,
                    onClick = dismiss,
                )
        )
        Box(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = spacing.screenHorizontal, vertical = spacing.listItemGap)
                .widthIn(max = 388.dp)
                .fillMaxWidth()
                .dsReportButtonAnchor { pull.panel = it }
        ) {
            val panelShape = RoundedCornerShape(corner)
            val scroll = rememberScrollState()
            val input = if (inputEnabled) Modifier else Modifier.clearAndSetSemantics {}
            val hudBase = if (ai.antigem.ui.designsystem.dsMaterialHasBackdrop()) {
                ai.antigem.ui.designsystem.dsGroupedCardColor()
            } else {
                surfaceColor
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .topBarPullDownHud(enabled = true, pull = pull, fromPanel = true)
                    .graphicsLayer {
                        pull.applyFluidContainerMorph(this, corner.toPx(), reduced)
                    }
                    .dsReadableFloatingBackground(shape = panelShape, base = hudBase, isDark = dark || fixedDark),
                shape = panelShape,
                color = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shadowElevation = 0.dp,
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = spacing.lg)) {
                    // Pinned header row gliding smoothly from center capsule -> start alignment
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

                    // Decoupled content body with parallax reveal and optical exit blur
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .graphicsLayer {
                                pull.applyFluidContentMotion(this, reduced)
                            }
                    ) {
                        DsHairlineDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.30f),
                        )
                        Column(
                            input.weight(1f, fill = false).fillMaxWidth()
                                .verticalScroll(scroll, enabled = scroll.maxValue > 0)
                                .padding(top = spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(spacing.md),
                        ) {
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
                        Box(
                            Modifier.align(Alignment.CenterHorizontally)
                                .padding(vertical = spacing.sm)
                                .size(32.dp, 4.dp)
                                .background(
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled),
                                    CircleShape,
                                )
                        )
                    }
                }
            }
        }
    }
}
