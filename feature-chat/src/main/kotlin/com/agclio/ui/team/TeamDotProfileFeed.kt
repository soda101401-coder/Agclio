package com.agclio.ui.team

import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.core.resources.R
import com.agclio.data.local.TeamControlNode
import com.agclio.data.local.TeamControlNodeStatus
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.nativeModelDisplayName
import com.agclio.domain.model.isOpaqueNativeModelLabel
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.designsystem.DsAction
import com.agclio.ui.designsystem.DsActionGroup
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.dsGroupedCanvasColor
import com.agclio.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import com.agclio.ui.components.rememberBouncyOverscrollEffect
import com.agclio.ui.components.bounceWhenNotScrollable
import com.agclio.ui.designsystem.dsOpacityPressFeedback

private enum class DotWorkFilter { ALL, RUNNING, DONE }

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ColumnScope.DotProfileFeedPage(
    state: TeamDotUiState,
    active: Boolean,
    onClose: () -> Unit,
    onOpenPersona: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBrowser: (() -> Unit)? = null,
    hasActiveBrowser: Boolean = false,
    onCancelNode: (TeamControlNode) -> Unit,
    onDismissNode: (TeamControlNode) -> Unit,
    onResolveApproval: (String, Boolean) -> Unit,
    onHoldMailbox: () -> Unit,
    onResumeMailbox: () -> Unit,
    onFlushWakeups: () -> Unit,
    onResetRoot: () -> Unit,
) {
    // The enclosing room/page SaveableStateProvider owns both the filter
    // and the LazyListState. Returning from Persona/Settings restores them.
    var workFilter by rememberSaveable { mutableStateOf(DotWorkFilter.ALL) }
    val runningNodes = state.waitingApprovalNodes + state.activeNodes
    val doneNodes = state.interruptedNodes + state.completedNodes
    val allNodes = runningNodes + doneNodes
    val visibleNodes = when (workFilter) {
        DotWorkFilter.ALL -> allNodes
        DotWorkFilter.RUNNING -> runningNodes
        DotWorkFilter.DONE -> doneNodes
    }

    val profileTitle = if (state.mode == TeamDotMode.GROUP_CHAT) {
        stringResource(R.string.team_dot_group_title_count, state.groupMembers.size)
    } else {
        state.dotNickname.trim().ifBlank { state.coordinatorDisplayName.ifBlank { "Dot" } }
    }
    val profileSubtitle = if (state.mode == TeamDotMode.GROUP_CHAT) {
        stringResource(R.string.team_dot_profile_group_subtitle)
    } else {
        "${providerDisplayName(state.coordinatorAgent)} · ${state.coordinatorDisplayName}"
    }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val reducedMotion = AgclioDesign.reducedMotion
    val canvasColor = dsGroupedCanvasColor()

    var headerHeightDp by rememberSaveable { mutableStateOf(0f) }
    val fallbackCollapsePx = with(density) { 148.dp.toPx() }
    val headerLiftPx = with(density) { 18.dp.toPx() }
    val maxOverscrollPx = with(density) { 24.dp.toPx() }

    // Use the existing design-system rubber band rather than layering another
    // per-pointer coroutine/spring over it. The measured shared pull drives
    // the hero deformation and settles on release, cancel or disposal.
    val bounce = rememberBouncyOverscrollEffect()
    val canScroll by remember(listState) {
        derivedStateOf { listState.canScrollForward || listState.canScrollBackward }
    }
    LaunchedEffect(canScroll, active, bounce) {
        if (!active || !canScroll && !bounce.isUserPulling) bounce.settle()
    }
    val collapseProgress by remember(listState, density, fallbackCollapsePx) {
        derivedStateOf {
            dotProfileCollapseProgress(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset,
                with(density) { headerHeightDp.dp.toPx() }, fallbackCollapsePx)
        }
    }
    val headerInteractive by remember { derivedStateOf { collapseProgress < 0.72f } }
    val isTopBarScrolled by remember(listState) {
        derivedStateOf {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 4
        }
    }
    val canTapScrollTop by remember {
        derivedStateOf { collapseProgress > 0.55f }
    }

    val quickActions = buildList {
        if (state.heldMailboxCount > 0) {
            add(
                DsAction(
                    label = stringResource(R.string.team_dot_activity_resume_all, state.heldMailboxCount),
                    onClick = { if (active) onResumeMailbox() },
                    kind = DsButtonKind.PRIMARY,
                    leadingIcon = DsRoundedIcons.Play,
                ),
            )
        } else if (state.activeNodes.isNotEmpty()) {
            add(
                DsAction(
                    label = stringResource(R.string.team_dot_activity_hold_all),
                    onClick = { if (active) onHoldMailbox() },
                    kind = DsButtonKind.SECONDARY,
                    leadingIcon = DsRoundedIcons.Pause,
                ),
            )
        }
        if (state.pendingWakeupBatchCount > 0) {
            add(
                DsAction(
                    label = stringResource(R.string.team_dot_activity_flush_wakeups),
                    onClick = { if (active) onFlushWakeups() },
                    kind = DsButtonKind.SECONDARY,
                    leadingIcon = DsRoundedIcons.Refresh,
                ),
            )
        }
        if (doneNodes.isNotEmpty()) {
            add(
                DsAction(
                    label = stringResource(R.string.team_dot_activity_clear_root),
                    onClick = { if (active) onResetRoot() },
                    kind = DsButtonKind.OUTLINE,
                ),
            )
        }
    }

    DsTopBar(
        title = "Dot",
        navigationIcon = DsRoundedIcons.Back,
        navigationDescription = stringResource(R.string.team_dot_back_cd),
        onNavigateBack = { if (active) onClose() },
        scrolled = isTopBarScrolled,
        centerContent = {
            DotProfileTopBarTitle(
                defaultTitle = "Dot",
                collapsedTitle = profileTitle,
                collapsedSubtitle = profileSubtitle,
                collapseProgressProvider = { collapseProgress },
                reducedMotion = reducedMotion,
                scrollToTopEnabled = active && canTapScrollTop,
                onScrollToTop = {
                    if (active) scope.launch {
                        if (reducedMotion) listState.scrollToItem(0) else listState.animateScrollToItem(0)
                    }
                },
            )
        },
        actions = {
            if (onOpenBrowser != null) {
                Box {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Globe,
                        contentDescription = stringResource(R.string.team_dot_view_browser),
                        onClick = { if (active) onOpenBrowser() },
                    )
                    if (hasActiveBrowser) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 8.dp, end = 8.dp)
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary),
                        )
                    }
                }
            }
            DsTopBarIconButton(
                icon = DsRoundedIcons.Settings,
                contentDescription = stringResource(R.string.team_dot_profile_settings_cd),
                onClick = { if (active) onOpenSettings() },
            )
        },
    )

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .bounceWhenNotScrollable(active && !canScroll, bounce),
        userScrollEnabled = active && canScroll,
        overscrollEffect = bounce,
        contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg),
    ) {
        // Strictly center-axis hero: avatar + edit badge + name + plain subtitle (no background box)
        item(key = "profile_header") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (headerInteractive) Modifier else Modifier.clearAndSetSemantics { hideFromAccessibility() })
                    .onSizeChanged { size ->
                        if (size.height > 0) headerHeightDp = with(density) { size.height.toDp().value }
                    }
                    .graphicsLayer {
                        val progress = collapseProgress
                        val pullRubber = if (reducedMotion) {
                            0f
                        } else {
                            dotProfileRubberBand(bounce.offsetY.coerceAtLeast(0f), maxOverscrollPx)
                        }
                        translationY = when {
                            pullRubber > 0.2f -> pullRubber * 0.45f
                            reducedMotion -> 0f
                            else -> -progress * headerLiftPx
                        }
                        alpha = 1f - dotProfileSmoothstep(0.18f, 0.72f, progress)
                    }
                    .padding(
                        horizontal = AgclioDesign.spacing.screenHorizontal,
                        vertical = AgclioDesign.spacing.sm,
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.graphicsLayer {
                        val scale = if (reducedMotion) {
                            1f
                        } else {
                            val pullRubber = dotProfileRubberBand(bounce.offsetY.coerceAtLeast(0f), maxOverscrollPx)
                            if (pullRubber > 0.2f) {
                                1f + (pullRubber / maxOverscrollPx).coerceIn(0f, 1f) * 0.065f
                            } else {
                                dotProfileLerp(1f, 0.74f, dotProfileSmoothstep(0f, 0.75f, collapseProgress))
                            }
                        }
                        scaleX = scale
                        scaleY = scale
                    },
                ) {
                    TeamDotAvatarBadge(
                        avatarText = state.dotAvatarEmoji,
                        agentKind = state.coordinatorAgent,
                        size = 68.dp,
                        modifier = Modifier.clickable(enabled = active && headerInteractive, onClick = onOpenPersona),
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .offset(x = 6.dp, y = 4.dp),
                    ) {
                        if (headerInteractive) {
                            DsCircleIconButton(
                                icon = DsRoundedIcons.Edit,
                                contentDescription = stringResource(R.string.team_dot_profile_edit_persona_cd),
                                onClick = { if (active) onOpenPersona() },
                                size = 28.dp,
                                iconSize = 14.dp,
                            )
                        } else {
                            Spacer(Modifier.size(28.dp))
                        }
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = profileTitle,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = profileSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable(enabled = active && headerInteractive, onClick = onOpenModels),
                )
            }
        }

        // Sticky filter selector docking cleanly beneath DsTopBar on scroll
        stickyHeader(key = "work_filter") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(canvasColor),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = AgclioDesign.spacing.screenHorizontal,
                            vertical = AgclioDesign.spacing.xs,
                        ),
                ) {
                    DsAdaptiveSlidingSelector(
                        options = listOf(
                            DsSegmentOption(DotWorkFilter.ALL, stringResource(R.string.team_dot_profile_filter_all, allNodes.size)),
                            DsSegmentOption(DotWorkFilter.RUNNING, stringResource(R.string.team_dot_profile_filter_running, runningNodes.size)),
                            DsSegmentOption(DotWorkFilter.DONE, stringResource(R.string.team_dot_profile_filter_done, doneNodes.size)),
                        ),
                        selected = workFilter,
                        onSelect = { filter ->
                            if (active && workFilter != filter) {
                                // Preserve the hero offset while expanded. Once
                                // docked, stay at the same sticky filter anchor
                                // when changing to a shorter/different feed.
                                dotProfileFilterAnchor(listState.firstVisibleItemIndex)?.let { listState.requestScrollToItem(it) }
                                workFilter = filter
                            }
                        },
                        size = DsSlidingSelectorSize.Compact,
                    )
                }
                DsHairlineDivider(
                    modifier = Modifier.graphicsLayer {
                        alpha = dotProfileSmoothstep(0.76f, 1f, collapseProgress)
                    },
                )
            }
        }

        if (state.interruptedNodes.isNotEmpty() || state.recoveryStats.hasRecovery) {
            item(key = "recovery_banner") {
                val count = state.interruptedNodes.size.coerceAtLeast(state.recoveryStats.recoveredNodes)
                Box(
                    modifier = Modifier.padding(
                        start = AgclioDesign.spacing.screenHorizontal,
                        end = AgclioDesign.spacing.screenHorizontal,
                        top = AgclioDesign.spacing.sm,
                    ),
                ) {
                    DsHintBanner(
                        text = stringResource(R.string.team_dot_activity_recovery_banner, count),
                        icon = DsRoundedIcons.Warning,
                        tone = DsStatusTone.WARNING,
                    )
                }
            }
        }

        if (quickActions.isNotEmpty()) {
            item(key = "quick_actions") {
                Box(
                    modifier = Modifier.padding(
                        start = AgclioDesign.spacing.screenHorizontal,
                        end = AgclioDesign.spacing.screenHorizontal,
                        top = AgclioDesign.spacing.sm,
                    ),
                ) {
                    DsActionGroup(
                        actions = quickActions,
                        size = DsButtonSize.COMPACT,
                    )
                }
            }
        }

        if (visibleNodes.isEmpty()) {
            item(key = "work_empty") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = AgclioDesign.spacing.screenHorizontal,
                            vertical = AgclioDesign.spacing.lg,
                        ),
                ) {
                    DsEmptyState(
                        icon = DsRoundedIcons.History,
                        title = stringResource(R.string.team_dot_profile_work_empty),
                    )
                }
            }
        } else {
            itemsIndexed(
                items = visibleNodes,
                key = { _, node -> "work_node:${node.sessionId}" },
            ) { idx, node ->
                val needsApproval = node.status == TeamControlNodeStatus.WAITING_APPROVAL
                DotWorkFeedRow(
                    node = node,
                    fallbackAgent = state.coordinatorAgent,
                    canceling = node.sessionId in state.cancelingNodeIds,
                    showDivider = idx < visibleNodes.lastIndex,
                    onCancel = if (node.status.isActive) {
                        {
                            if (active) {
                                if (needsApproval) onResolveApproval(node.sessionId, false)
                                else onCancelNode(node)
                            }
                        }
                    } else null,
                    onApprove = if (needsApproval) ({ if (active) onResolveApproval(node.sessionId, true) }) else null,
                    onDismiss = if (node.isInterrupted) ({ if (active) onDismissNode(node) }) else null,
                )
            }
        }
    }
}

@Composable
private fun DotProfileTopBarTitle(
    defaultTitle: String,
    collapsedTitle: String,
    collapsedSubtitle: String,
    collapseProgressProvider: () -> Float,
    reducedMotion: Boolean,
    scrollToTopEnabled: Boolean,
    onScrollToTop: () -> Unit,
) {
    val density = LocalDensity.current
    val shiftPx = with(density) { 8.dp.toPx() }
    val interactionSource = remember { MutableInteractionSource() }
    val showCollapsedSemantics by remember(collapseProgressProvider) { derivedStateOf { collapseProgressProvider() >= 0.65f } }
    Box(
        modifier = Modifier
            .dsOpacityPressFeedback(enabled = scrollToTopEnabled)
            .clickable(
                enabled = scrollToTopEnabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onScrollToTop,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = defaultTitle,
            style = AgclioDesign.typography.pageTitle,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .then(if (showCollapsedSemantics) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier)
                .graphicsLayer {
                val swap = dotProfileSmoothstep(0.42f, 0.88f, collapseProgressProvider())
                alpha = 1f - swap
                translationY = if (reducedMotion) 0f else -swap * shiftPx
            },
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .then(if (!showCollapsedSemantics) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier)
                .graphicsLayer {
                val swap = dotProfileSmoothstep(0.42f, 0.88f, collapseProgressProvider())
                alpha = swap
                translationY = if (reducedMotion) 0f else (1f - swap) * shiftPx
            },
        ) {
            Text(
                text = collapsedTitle,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            if (collapsedSubtitle.isNotBlank()) {
                Text(
                    text = collapsedSubtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

internal fun dotProfileCollapseProgress(firstIndex: Int, offsetPx: Int, measuredPx: Float, fallbackPx: Float): Float =
    if (firstIndex > 0) 1f else (offsetPx / (if (measuredPx > 1f) measuredPx else fallbackPx).coerceAtLeast(1f)).coerceIn(0f, 1f)

/** The first item is the hero, the second is always the sticky filter. */
internal fun dotProfileFilterAnchor(firstIndex: Int): Int? = 1.takeIf { firstIndex > 0 }

internal fun dotProfileSmoothstep(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

private fun dotProfileLerp(start: Float, stop: Float, fraction: Float): Float =
    start + (stop - start) * fraction

internal fun dotProfileRubberBand(x: Float, max: Float): Float {
    if (x == 0f || max <= 0f) return 0f
    return sign(x) * (max * (1f - exp(-abs(x) / max)))
}

@Composable
private fun DotWorkFeedRow(
    node: TeamControlNode,
    fallbackAgent: AgentKind,
    canceling: Boolean,
    showDivider: Boolean,
    onCancel: (() -> Unit)?,
    onApprove: (() -> Unit)?,
    onDismiss: (() -> Unit)?,
) {
    val kind = parseAgentKindOrDefault(node.agentKind, fallbackAgent)
    val modelLabel = if (node.modelId.isBlank()) null else {
        nativeModelDisplayName(node.modelId, kind)
            ?: stringResource(R.string.chat_local_team_mention_model_unsynced)
    }
    val title = node.title.takeUnless { isOpaqueNativeModelLabel(it) }.orEmpty()
        .ifBlank { modelLabel ?: agentDisplayName(kind) }
    val summary = node.lastSummary.ifBlank {
        node.error?.takeIf { it.isNotBlank() }
            ?: listOfNotNull(providerDisplayName(kind), modelLabel).joinToString(" · ")
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    DsStatusPill(
                        label = nodeStatusLabel(node.status),
                        tone = nodeStatusTone(node.status),
                        lifecycleDot = node.status.isActive,
                    )
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (onApprove != null || onCancel != null || onDismiss != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onApprove != null) {
                            DsIconButton(
                                icon = DsRoundedIcons.Check,
                                label = stringResource(R.string.team_dot_approval_approve),
                                onClick = onApprove,
                            )
                        }
                        if (onCancel != null) {
                            DsIconButton(
                                icon = DsRoundedIcons.Stop,
                                label = stringResource(R.string.team_dot_dispatch_stop_cd),
                                onClick = onCancel,
                                loading = canceling,
                            )
                        }
                        if (onDismiss != null) {
                            DsIconButton(
                                icon = DsRoundedIcons.Close,
                                label = stringResource(R.string.team_dot_dismiss_node_cd),
                                onClick = onDismiss,
                            )
                        }
                    }
                }
            }
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .background(dsGroupedCardColor()),
                contentAlignment = Alignment.Center,
            ) {
                AgentBrandLogo(
                    agent = kind,
                    size = 22.dp,
                )
            }
        }
        if (showDivider) {
            DsHairlineDivider(
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
            )
        }
    }
}
