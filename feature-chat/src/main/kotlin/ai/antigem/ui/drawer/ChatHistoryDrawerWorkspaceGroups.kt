package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsObjectItemMotion
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

internal fun LazyListScope.chatHistoryWorkspaceGroupsSection(
    grouped: Map<String, List<Conversation>>,
    openGroups: Set<String>,
    searching: Boolean,
    showArchived: Boolean,
    selectedRootId: String?,
    groupLabels: Map<String, String>,
    duplicateLabels: Set<String>,
    subagentsByParent: Map<String, List<Conversation>>,
    visibleExpandedParents: Set<String>,
    onToggleGroupOpen: (String, Boolean) -> Unit,
    onShowWorkspaceDetails: (Triple<String, String, String?>) -> Unit,
    onArchiveWorkspace: ((List<String>, Boolean, String) -> Unit)?,
    onOpenWorkspaceHistory: (String, String) -> Unit,
    card: Color,
    colors: ColorScheme,
    historyRow: @Composable (VisibleChatTreeItem) -> Unit
) {
    grouped.forEach { (groupName, chats) ->
        val isOpenGroup = searching || groupName in openGroups
        val displayChats = historyPreviewChats(chats, selectedRootId, searching)
        val hasMore = !searching && displayChats.size < chats.size
        val label = groupLabels.getValue(groupName)
        val description = historyWorkspaceDescription(groupName, chats.first())
        val disambiguation = if (label in duplicateLabels) {
            if (description.length > 28) description.take(13) + "…" + description.takeLast(13)
            else description
        } else null
        val archivableIds = chats.filter { !it.readOnly }.map { it.id }

        val groupTree =
            buildVisibleChatTree(displayChats, subagentsByParent, visibleExpandedParents)
        item(key = "hdr_$groupName") {
            WorkspaceGroupHeader(
                groupName = groupName,
                label = label,
                description = description,
                disambiguation = disambiguation,
                chatCount = chats.size,
                archivableIds = archivableIds,
                isOpenGroup = isOpenGroup,
                searching = searching,
                showArchived = showArchived,
                onToggleGroupOpen = { onToggleGroupOpen(groupName, isOpenGroup) },
                onShowWorkspaceDetails = onShowWorkspaceDetails,
                onArchiveWorkspace = onArchiveWorkspace,
                card = card,
                colors = colors,
                groupTree = groupTree,
                hasMore = hasMore,
                onOpenWorkspaceHistory = onOpenWorkspaceHistory,
                historyRow = historyRow
            )
        }
    }
}

/** Smooth C1-continuous rubber-band resistance past either horizontal swipe commit threshold. */
private fun applyWorkspaceSwipeDamping(rawDragPx: Float, thresholdPx: Float, maxExtraPx: Float): Float {
    if (rawDragPx == 0f) return 0f
    val sign = if (rawDragPx < 0f) -1f else 1f
    val absDrag = abs(rawDragPx)
    val dampedAbs = if (absDrag <= thresholdPx) {
        absDrag
    } else {
        val excess = absDrag - thresholdPx
        thresholdPx + (excess * maxExtraPx) / (excess + maxExtraPx)
    }
    return sign * dampedAbs
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LazyItemScope.WorkspaceGroupHeader(
    groupName: String,
    label: String,
    description: String,
    disambiguation: String?,
    chatCount: Int,
    archivableIds: List<String>,
    isOpenGroup: Boolean,
    searching: Boolean,
    showArchived: Boolean,
    onToggleGroupOpen: () -> Unit,
    onShowWorkspaceDetails: (Triple<String, String, String?>) -> Unit,
    onArchiveWorkspace: ((List<String>, Boolean, String) -> Unit)?,
    card: Color,
    colors: ColorScheme,
    groupTree: List<VisibleChatTreeItem>,
    hasMore: Boolean,
    onOpenWorkspaceHistory: (String, String) -> Unit,
    historyRow: @Composable (VisibleChatTreeItem) -> Unit
) {
    val archiveActionLabel = stringResource(
        if (showArchived) R.string.chat_history_drawer_unarchive_short
        else R.string.chat_history_drawer_archive_short
    )
    val openAllActionLabel = stringResource(R.string.chat_history_drawer_view_all_short)
    val name = when (groupName) {
        PINNED_GROUP -> stringResource(R.string.upgrade_201_chat_pinned)
        NO_WORKSPACE_GROUP -> stringResource(R.string.chat_history_drawer_no_workspace)
        else -> label
    }
    val localWorkspacePath = if (groupName.startsWith("path:")) {
        groupName.removePrefix("path:").takeIf { it.isNotBlank() }
    } else null
    val canSwipeArchive = !searching && onArchiveWorkspace != null && archivableIds.isNotEmpty()
    val canSwipeOpenHistory = !searching && chatCount > 0
    val canSwipeAny = canSwipeArchive || canSwipeOpenHistory
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val reducedMotion = AgclioDesign.reducedMotion
    val commitThresholdPx = with(density) { 78.dp.toPx() }
    val maxExtraDragPx = with(density) { 52.dp.toPx() }
    val systemEdgeGuardPx = with(density) { 24.dp.toPx() }
    var headerWidthPx by remember(showArchived, groupName) { mutableIntStateOf(0) }
    var rawDragPx by remember(showArchived, groupName) { mutableFloatStateOf(0f) }
    var isDragging by remember(showArchived, groupName) { mutableStateOf(false) }
    var dragDirection by remember(showArchived, groupName) { mutableIntStateOf(0) } // -1 archive, +1 open all
    var armed by remember(showArchived, groupName) { mutableStateOf(false) }
    var committed by remember(showArchived, groupName) { mutableStateOf(false) }
    val latestArchivableIds by rememberUpdatedState(archivableIds)
    val latestShowArchived by rememberUpdatedState(showArchived)
    val latestName by rememberUpdatedState(name)
    val latestOnArchiveWorkspace by rememberUpdatedState(onArchiveWorkspace)
    val latestOnOpenWorkspaceHistory by rememberUpdatedState(onOpenWorkspaceHistory)
    val latestCanSwipeArchive by rememberUpdatedState(canSwipeArchive)
    val latestCanSwipeOpenHistory by rememberUpdatedState(canSwipeOpenHistory)

    LaunchedEffect(canSwipeAny) {
        if (!canSwipeAny && !committed) {
            isDragging = false
            dragDirection = 0
            rawDragPx = 0f
            armed = false
        }
    }

    fun commitArchive() {
        val archive = latestOnArchiveWorkspace ?: return
        if (committed || !latestCanSwipeArchive) return
        committed = true
        archive(latestArchivableIds, !latestShowArchived, latestName)
    }

    LaunchedEffect(showArchived, groupName, committed) {
        if (!committed) return@LaunchedEffect
        // Reset the row if the operation leaves it on screen.
        delay(AppMotion.Durations.resolve(AppMotion.Durations.FAST, reducedMotion).toLong() + 450L)
        committed = false
        dragDirection = 0
        rawDragPx = 0f
        armed = false
    }

    val targetOffsetPx = when {
        committed -> -(headerWidthPx.takeIf { it > 0 }?.toFloat() ?: (commitThresholdPx * 3f))
        isDragging -> applyWorkspaceSwipeDamping(rawDragPx, commitThresholdPx, maxExtraDragPx)
        else -> 0f
    }
    val animatedOffsetPxState = animateFloatAsState(
        targetValue = targetOffsetPx,
        animationSpec = AppMotion.Springs.snappy(isDragging || reducedMotion),
        label = "ws_swipe_offset"
    )
    val showArchiveBackdrop by remember(showArchived, groupName) { computedStateOf { animatedOffsetPxState.value < -2f || committed } }
    val showOpenAllBackdrop by remember(showArchived, groupName) { computedStateOf { animatedOffsetPxState.value > 2f && !committed } }
    val commitAlphaState = animateFloatAsState(
        targetValue = if (committed) 0f else 1f,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "ws_archive_commit_alpha"
    )
    // Monochrome UI-standard swipe fills:
    // - Open all (primary forward) & Unarchive (restore): high-contrast primary / onPrimary
    // - Archive (reversible secondary): restrained graphite neutral distinct from pure ink primary
    val isDark = colors.background.luminance() < 0.5f
    val archiveBloomColor = if (showArchived) {
        colors.primary
    } else if (isDark) {
        lerp(colors.surfaceVariant, colors.onSurface, 0.18f)
    } else {
        lerp(colors.surfaceVariant, colors.onSurface, 0.68f)
    }
    val archiveArmedFgColor = if (showArchived) {
        colors.onPrimary
    } else if (isDark) {
        colors.onSurface
    } else {
        colors.surface
    }
    val openAllBloomColor = colors.primary
    val openAllArmedFgColor = colors.onPrimary

    val archiveArmed = (armed && dragDirection == -1) || committed
    val openAllArmed = armed && dragDirection == 1 && !committed
    val archiveBloomProgressState = animateFloatAsState(
        targetValue = if (archiveArmed) 1f else 0f,
        animationSpec = AppMotion.Springs.gentle(reducedMotion),
        label = "ws_archive_bloom"
    )
    val openAllBloomProgressState = animateFloatAsState(
        targetValue = if (openAllArmed) 1f else 0f,
        animationSpec = AppMotion.Springs.gentle(reducedMotion),
        label = "ws_open_all_bloom"
    )
    val archiveForegroundColor by animateColorAsState(
        targetValue = if (archiveArmed) archiveArmedFgColor else colors.onSurfaceVariant,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "ws_archive_fg"
    )
    val openAllForegroundColor by animateColorAsState(
        targetValue = if (openAllArmed) openAllArmedFgColor else colors.onSurfaceVariant,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "ws_open_all_fg"
    )
    val archiveIconScaleState = animateFloatAsState(
        targetValue = if (archiveArmed) 1.15f else 1f,
        animationSpec = AppMotion.Springs.chatPullBadge(reducedMotion),
        label = "ws_archive_icon_scale"
    )
    val archiveIconTiltState = animateFloatAsState(
        targetValue = if (archiveArmed) -8f else 0f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "ws_archive_icon_tilt"
    )
    val openAllIconScaleState = animateFloatAsState(
        targetValue = if (openAllArmed) 1.15f else 1f,
        animationSpec = AppMotion.Springs.chatPullBadge(reducedMotion),
        label = "ws_open_all_icon_scale"
    )
    val openAllIconShiftPxState = animateFloatAsState(
        targetValue = if (openAllArmed) with(density) { 3.dp.toPx() } else 0f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "ws_open_all_icon_shift"
    )
    val headerInteraction = remember { MutableInteractionSource() }
    WorkspaceCardDeck(
        chatCount = chatCount,
        isOpenGroup = isOpenGroup,
        card = card,
        colors = colors,
        headerInteraction = headerInteraction,
        modifier = dsObjectItemMotion()
            .fillMaxWidth()
            .padding(top = 6.dp)
            .graphicsLayer { alpha = commitAlphaState.value },
    ) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clipToBounds() // Keep both swipe blooms out of expanded history rows.
            .background(card)
            .onSizeChanged { headerWidthPx = it.width }
            .then(
                if (canSwipeAny) {
                    Modifier.semantics {
                        customActions = buildList {
                            if (canSwipeOpenHistory) {
                                add(
                                    CustomAccessibilityAction(openAllActionLabel) {
                                        if (!committed) {
                                            latestOnOpenWorkspaceHistory(groupName, latestName)
                                        }
                                        true
                                    }
                                )
                            }
                            if (canSwipeArchive) {
                                add(
                                    CustomAccessibilityAction(archiveActionLabel) {
                                        commitArchive()
                                        true
                                    }
                                )
                            }
                        }
                    }
                } else Modifier
            )
    ) {
        if (canSwipeArchive && showArchiveBackdrop) {
            val baseTrackColor = colors.surfaceVariant
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .drawBehind {
                        drawRect(baseTrackColor)
                        val bloom = archiveBloomProgressState.value
                        if (bloom > 0.005f) {
                            val anchorX = (size.width - 42.dp.toPx()).coerceAtLeast(size.width * 0.5f)
                            val anchor = Offset(anchorX, size.height * 0.5f)
                            val maxRadius = hypot(size.width, size.height)
                            drawCircle(
                                color = archiveBloomColor,
                                radius = maxRadius * bloom,
                                center = anchor
                            )
                        }
                    }
                    .padding(horizontal = AgclioDesign.spacing.lg),
                contentAlignment = Alignment.CenterEnd
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    modifier = Modifier.graphicsLayer {
                        val pullFraction = ((-animatedOffsetPxState.value) / commitThresholdPx).coerceIn(0f, 1f)
                        val baseScale = if (reducedMotion) 1f else 0.78f + 0.22f * pullFraction
                        val scale = baseScale * archiveIconScaleState.value
                        scaleX = scale
                        scaleY = scale
                        alpha = if (reducedMotion) 1f else (0.35f + 0.65f * pullFraction).coerceIn(0f, 1f)
                    }
                ) {
                    Icon(
                        imageVector = if (showArchived) DsRoundedIcons.Unarchive else DsRoundedIcons.Archive,
                        contentDescription = null,
                        tint = archiveForegroundColor,
                        modifier = Modifier
                            .size(AgclioDesign.iconSizes.lg)
                            .graphicsLayer {
                                rotationZ = if (reducedMotion) 0f else archiveIconTiltState.value
                            }
                    )
                    Text(
                        text = archiveActionLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = archiveForegroundColor,
                        maxLines = 1
                    )
                }
            }
        }
        if (canSwipeOpenHistory && showOpenAllBackdrop) {
            val baseTrackColor = colors.surfaceVariant
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .drawBehind {
                        drawRect(baseTrackColor)
                        val bloom = openAllBloomProgressState.value
                        if (bloom > 0.005f) {
                            val anchorX = 42.dp.toPx().coerceAtMost(size.width * 0.5f)
                            val anchor = Offset(anchorX, size.height * 0.5f)
                            val maxRadius = hypot(size.width, size.height)
                            drawCircle(
                                color = openAllBloomColor,
                                radius = maxRadius * bloom,
                                center = anchor
                            )
                        }
                    }
                    .padding(horizontal = AgclioDesign.spacing.lg),
                contentAlignment = Alignment.CenterStart
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    modifier = Modifier.graphicsLayer {
                        val pullFraction = (animatedOffsetPxState.value / commitThresholdPx).coerceIn(0f, 1f)
                        val baseScale = if (reducedMotion) 1f else 0.78f + 0.22f * pullFraction
                        val scale = baseScale * openAllIconScaleState.value
                        scaleX = scale
                        scaleY = scale
                        alpha = if (reducedMotion) 1f else (0.35f + 0.65f * pullFraction).coerceIn(0f, 1f)
                    }
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Forward,
                        contentDescription = null,
                        tint = openAllForegroundColor,
                        modifier = Modifier
                            .size(AgclioDesign.iconSizes.lg)
                            .graphicsLayer {
                                translationX = if (reducedMotion) 0f else openAllIconShiftPxState.value
                            }
                    )
                    Text(
                        text = openAllActionLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = openAllForegroundColor,
                        maxLines = 1
                    )
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(animatedOffsetPxState.value.roundToInt(), 0) }
                .background(card)
                .then(
                    if (canSwipeAny) {
                        Modifier.pointerInput(showArchived, groupName, commitThresholdPx, systemEdgeGuardPx) {
                            var startedInSystemEdge = false
                            try {
                                detectHorizontalDragGestures(
                                    onDragStart = { startOffset ->
                                        if (!committed) {
                                            startedInSystemEdge = startOffset.x < systemEdgeGuardPx
                                            isDragging = true
                                            dragDirection = 0
                                            rawDragPx = 0f
                                            armed = false
                                        }
                                    },
                                    onHorizontalDrag = { change, dragAmount ->
                                        if (committed) return@detectHorizontalDragGestures
                                        if (dragDirection == 0 && dragAmount != 0f) {
                                            dragDirection = when {
                                                dragAmount < 0f && latestCanSwipeArchive -> -1
                                                dragAmount > 0f && latestCanSwipeOpenHistory && !startedInSystemEdge -> 1
                                                else -> 0
                                            }
                                        }
                                        when (dragDirection) {
                                            -1 -> {
                                                change.consume()
                                                rawDragPx = (rawDragPx + dragAmount).coerceAtMost(0f)
                                                val nowArmed = -rawDragPx >= commitThresholdPx
                                                if (nowArmed != armed) {
                                                    armed = nowArmed
                                                    haptic.performHapticFeedback(
                                                        if (nowArmed) HapticFeedbackType.LongPress
                                                        else HapticFeedbackType.TextHandleMove
                                                    )
                                                }
                                            }
                                            1 -> {
                                                change.consume()
                                                rawDragPx = (rawDragPx + dragAmount).coerceAtLeast(0f)
                                                val nowArmed = rawDragPx >= commitThresholdPx
                                                if (nowArmed != armed) {
                                                    armed = nowArmed
                                                    haptic.performHapticFeedback(
                                                        if (nowArmed) HapticFeedbackType.LongPress
                                                        else HapticFeedbackType.TextHandleMove
                                                    )
                                                }
                                            }
                                        }
                                    },
                                    onDragEnd = {
                                        if (committed) return@detectHorizontalDragGestures
                                        val dir = dragDirection
                                        val wasArmed = armed
                                        isDragging = false
                                        if (dir == -1 && wasArmed) {
                                            commitArchive()
                                        }
                                        if (!committed) {
                                            rawDragPx = 0f
                                            armed = false
                                            dragDirection = 0
                                            if (dir == 1 && wasArmed) {
                                                latestOnOpenWorkspaceHistory(groupName, latestName)
                                            }
                                        }
                                    },
                                    onDragCancel = {
                                        if (!committed) {
                                            isDragging = false
                                            dragDirection = 0
                                            rawDragPx = 0f
                                            armed = false
                                        }
                                    }
                                )
                            } finally {
                                if (!committed) {
                                    isDragging = false
                                    dragDirection = 0
                                    rawDragPx = 0f
                                    armed = false
                                }
                            }
                        }
                    } else Modifier
                )
                .combinedClickable(
                    interactionSource = headerInteraction,
                    indication = LocalIndication.current,
                    enabled = !searching && !committed,
                    onClick = { onToggleGroupOpen() },
                    onLongClick = if (groupName != PINNED_GROUP && groupName != NO_WORKSPACE_GROUP) {
                        {
                            onShowWorkspaceDetails(Triple(name, description, localWorkspacePath))
                        }
                    } else null
                )
                .heightIn(min = 48.dp)
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xxs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Icon(
                imageVector = when (groupName) {
                    PINNED_GROUP -> DsRoundedIcons.Pin
                    NO_WORKSPACE_GROUP -> DsRoundedIcons.FolderOff
                    else -> if (isOpenGroup) DsRoundedIcons.FolderOpen else DsRoundedIcons.Folder
                },
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(AgclioDesign.iconSizes.lg)
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    name,
                    style = AgclioDesign.typography.rowTitle,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                DsRollingText(
                    text = stringResource(R.string.chat_history_drawer_conversation_count, chatCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant
                )
                if (disambiguation != null) {
                    Text(
                        disambiguation,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            val rotationState = AppMotion.disclosureRotation(isOpenGroup)
            val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            Icon(
                DsRoundedIcons.Right,
                stringResource(if (isOpenGroup) R.string.chat_history_drawer_collapse_group else R.string.chat_history_drawer_expand_group),
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(AgclioDesign.iconSizes.sm)
                    .graphicsLayer {
                        rotationZ = if (isRtl) -rotationState.value else rotationState.value
                    }
            )
        }
    }
    AnimatedVisibility(
        visible = isOpenGroup,
        enter = AppMotion.Transitions.expand(reducedMotion),
        exit = AppMotion.Transitions.collapse(reducedMotion),
    ) {
        val unfold = transition
        Column(modifier = Modifier.fillMaxWidth()) {
            DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.md))
            groupTree.forEachIndexed { idx, item ->
                key(item.conv.id) {
                    val last = !hasMore && idx == groupTree.lastIndex
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.sm)
                            .padding(top = if (idx == 0) 4.dp else 1.dp, bottom = if (last) 6.dp else 0.dp)
                            .workspaceDeckRowMotion(unfold, idx)
                    ) {
                        historyRow(item)
                    }
                }
            }
            if (hasMore) {
                val moreInteraction = remember { MutableInteractionSource() }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = moreInteraction,
                            indication = LocalIndication.current,
                            onClick = { onOpenWorkspaceHistory(groupName, name) }
                        )
                        .heightIn(min = 40.dp)
                        .padding(horizontal = AgclioDesign.spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.chat_history_drawer_view_all, chatCount),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        DsRoundedIcons.Forward, null,
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(AgclioDesign.iconSizes.sm)
                    )
                }
            }
        }
    }
    }
}

// Underdamped springs can overshoot both endpoints; Compose rejects negative radii.
internal fun boundedWorkspaceCardCorner(radius: Dp, maximum: Dp): Dp =
    radius.coerceIn(0.dp, maximum)
