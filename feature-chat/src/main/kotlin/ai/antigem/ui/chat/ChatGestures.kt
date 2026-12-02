package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** Reuses the same anchored surface as the other chat menus. No overlay or service. */
@Composable
internal fun RecentConversationPopup(
    expanded: Boolean,
    onDismiss: () -> Unit,
    conversations: List<Conversation>,
    currentId: String?,
    visitedIds: List<String>,
    onSelect: (String) -> Unit
) {
    val recent = remember(conversations, currentId, visitedIds) {
        val available = conversations.filterNot { it.archived }
        val byId = available.associateBy { it.id }
        (visitedIds.mapNotNull(byId::get) + available.sortedByDescending { it.updatedAt }).distinctBy { it.id }.take(7)
    }
    DsAnchoredPopup(expanded = expanded, onDismissRequest = onDismiss, maxMenuWidth = 300.dp) {
        Text(stringResource(R.string.agclio_gesture_recent), style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
        if (recent.isEmpty()) Text(stringResource(R.string.agclio_gesture_no_recent),
            modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        recent.forEach { conversation ->
            DsActionItem(
                text = {
                    Column {
                        Text(conversation.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val status = if (conversation.isRunning || conversation.notFullyIdle)
                            stringResource(R.string.agclio_gesture_running) else ""
                        Text(listOf(conversation.agent.name, status).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                selected = conversation.id == currentId,
                onClick = { onSelect(conversation.id) }
            )
        }
    }
}

private data class MessageAnchor(val key: String, val index: Int, val text: String)

@Composable
internal fun MessageAnchorScrubber(
    feedItems: List<ChatFeedItem>,
    listState: LazyListState,
    onJump: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val anchors = remember(feedItems) {
        feedItems.mapIndexedNotNull { index, item ->
            (item as? ChatFeedItem.User)?.let {
                MessageAnchor(item.key, index, item.message.content.trim().replace(Regex("\\s+"), " ").take(180))
            }
        }
    }
    if (anchors.size < 3) return
    var visible by remember(listState) { mutableStateOf(false) }
    var dragging by remember(listState) { mutableStateOf(false) }
    var picked by remember(listState) { mutableIntStateOf(0) }
    var dragAnchors by remember(listState) { mutableStateOf(emptyList<MessageAnchor>()) }
    var panelOpen by remember(listState) { mutableStateOf(false) }
    var panelIndex by remember(listState) { mutableIntStateOf(0) }
    var interaction by remember(listState) { mutableIntStateOf(0) }
    val latestAnchors by rememberUpdatedState(anchors)
    val latestJump by rememberUpdatedState(onJump)
    val displayedAnchors = dragAnchors.takeIf { dragging && it.isNotEmpty() } ?: anchors
    val current by remember(anchors, listState) {
        derivedStateOf { anchors.indexOfLast { it.index <= listState.firstVisibleItemIndex }.coerceAtLeast(0) }
    }
    LaunchedEffect(listState.isScrollInProgress, dragging, panelOpen, interaction) {
        if (listState.isScrollInProgress || dragging || panelOpen) visible = true
        else {
            delay(2300)
            visible = false
        }
    }
    val haptic = LocalHapticFeedback.current
    val description = stringResource(R.string.agclio_gesture_timeline)
    val next = stringResource(R.string.agclio_gesture_next_prompt)
    val previous = stringResource(R.string.agclio_gesture_previous_prompt)
    val direction = LocalLayoutDirection.current
    val safeEnd = WindowInsets.systemGestures.asPaddingValues().calculateEndPadding(direction)
    val selected = if (dragging) picked.coerceIn(displayedAnchors.indices) else current
    val color = MaterialTheme.colorScheme.onSurface
    val reduced = AntiGemDesign.reducedMotion
    val railActive = visible || dragging || panelOpen
    val tickAlpha by animateFloatAsState(
        if (railActive) 1f else 0f,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
        label = "message_anchor_ticks"
    )
    val openPanel: (Int) -> Unit = { index ->
        panelIndex = index.coerceIn(latestAnchors.indices)
        panelOpen = true
        visible = true
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
    }
    val latestOpenPanel by rememberUpdatedState(openPanel)
    val screenWidth = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp
    BoxWithConstraints(
        modifier = modifier.padding(end = maxOf(6.dp, safeEnd)).fillMaxHeight(),
        contentAlignment = Alignment.CenterEnd
    ) {
        val railHeight = (maxHeight - 64.dp).coerceAtLeast(1.dp)
        val travel = (railHeight - 40.dp).coerceAtLeast(1.dp)
        val thumbY = 20.dp + travel * (selected.toFloat() / displayedAnchors.lastIndex.coerceAtLeast(1))
        val panelWidth = (screenWidth * .64f).coerceAtMost(280.dp)
        val panelHeight = (maxHeight * .60f).coerceAtLeast(64.dp)
        val panelSelection = panelIndex.coerceIn(anchors.indices)
        val panelListHeight = (panelHeight - 48.dp).coerceAtLeast(48.dp)
        val panelY = (20.dp + travel * (panelSelection.toFloat() / anchors.lastIndex.coerceAtLeast(1)) -
            panelHeight / 2).coerceIn(0.dp, (railHeight - panelHeight).coerceAtLeast(0.dp))
        Box(Modifier.height(railHeight).width(32.dp)) {
            val accessible = Modifier.semantics {
                contentDescription = description
                customActions = listOf(
                    CustomAccessibilityAction(description) { latestOpenPanel(current); true },
                    CustomAccessibilityAction(previous) {
                        if (current > 0) { latestJump(anchors[current - 1].key); true } else false
                    },
                    CustomAccessibilityAction(next) {
                        if (current < anchors.lastIndex) { latestJump(anchors[current + 1].key); true } else false
                    }
                )
            }
            Canvas(Modifier.fillMaxSize()) {
                val x = size.width - 4.dp.toPx()
                val sign = if (direction == androidx.compose.ui.unit.LayoutDirection.Ltr) 1f else -1f
                val edge = if (sign > 0) x else size.width - x
                val inset = 20.dp.toPx()
                val span = (size.height - 2 * inset).coerceAtLeast(1f)
                fun yAt(index: Int) = inset + span * index / displayedAnchors.lastIndex.coerceAtLeast(1)
                fun tick(index: Int, width: Float, height: Float, alpha: Float) {
                    val left = if (sign > 0) edge - width else edge
                    drawRoundRect(color.copy(alpha = alpha), Offset(left, yAt(index) - height / 2),
                        Size(width, height), CornerRadius(height / 2))
                }
                if (tickAlpha > 0f) {
                    val capacity = (span / 14.dp.toPx()).toInt().coerceAtLeast(1)
                    val stride = ((displayedAnchors.lastIndex + capacity - 1) / capacity).coerceAtLeast(1)
                    for (i in displayedAnchors.indices step stride) {
                        if (i != selected) tick(i, 8.dp.toPx(), 2.dp.toPx(), .28f * tickAlpha)
                    }
                    if (displayedAnchors.lastIndex % stride != 0 && displayedAnchors.lastIndex != selected)
                        tick(displayedAnchors.lastIndex, 8.dp.toPx(), 2.dp.toPx(), .28f * tickAlpha)
                }
                val w = (3.dp.toPx() + 13.dp.toPx() * tickAlpha)
                val ht = (24.dp.toPx() - 20.dp.toPx() * tickAlpha)
                tick(selected, w, ht, .48f + .32f * tickAlpha)
            }
            if (railActive) {
                Box(Modifier.fillMaxSize().then(accessible)
                    .pointerInput(listState) {
                        fun indexAt(y: Float): Int {
                            val inset = 20.dp.toPx()
                            val span = (size.height - 2 * inset).coerceAtLeast(1f)
                            return (((y - inset) / span).coerceIn(0f, 1f) *
                                latestAnchors.lastIndex.coerceAtLeast(0)).roundToInt()
                        }
                        detectTapGestures(
                            onTap = { latestAnchors.getOrNull(indexAt(it.y))?.let { anchor -> latestJump(anchor.key) }; interaction++ },
                            onLongPress = { latestOpenPanel(indexAt(it.y)) }
                        )
                    }
                    .pointerInput(listState) {
                        fun indexAt(y: Float): Int {
                            val inset = 20.dp.toPx()
                            val span = (size.height - 2 * inset).coerceAtLeast(1f)
                            return (((y - inset) / span).coerceIn(0f, 1f) *
                                dragAnchors.lastIndex.coerceAtLeast(0)).roundToInt()
                        }
                        detectVerticalDragGestures(
                            onDragStart = { offset ->
                                dragAnchors = latestAnchors
                                picked = indexAt(offset.y)
                                dragging = dragAnchors.isNotEmpty()
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            },
                            onVerticalDrag = { change, _ ->
                                change.consume()
                                picked = indexAt(change.position.y)
                            },
                            onDragEnd = {
                                if (dragging) dragAnchors.getOrNull(picked)?.let { latestJump(it.key) }
                                dragging = false
                                dragAnchors = emptyList()
                                interaction++
                            },
                            onDragCancel = { dragging = false; dragAnchors = emptyList() }
                        )
                    })
            } else {
                Box(Modifier.offset(y = (thumbY - 22.dp).coerceIn(0.dp, (railHeight - 44.dp).coerceAtLeast(0.dp)))
                    .fillMaxWidth().height(44.dp).then(accessible)
                    .pointerInput(listState) {
                        detectTapGestures(
                            onTap = { visible = true; interaction++ },
                            onLongPress = { latestOpenPanel(listState.firstVisibleItemIndex.let { first ->
                                latestAnchors.indexOfLast { it.index <= first }.coerceAtLeast(0)
                            }) }
                        )
                    })
            }
            // Anchor the shared popover beside the selected tick, inside the timeline bounds.
            Box(Modifier.align(Alignment.TopStart).offset(y = panelY).size(1.dp)) {
                DsAnchoredPopup(
                    expanded = panelOpen,
                    onDismissRequest = { panelOpen = false },
                    maxMenuWidth = panelWidth,
                    scrollContent = false
                ) {
                    Text(
                        stringResource(R.string.agclio_gesture_prompt_number, panelSelection + 1, anchors.size),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                    val panelState = rememberLazyListState()
                    LaunchedEffect(panelOpen) {
                        if (panelOpen) {
                            val halfRows = (panelListHeight.value / 48f / 2f).toInt()
                            panelState.scrollToItem((panelSelection - halfRows).coerceAtLeast(0))
                        }
                    }
                    LazyColumn(
                        state = panelState,
                        modifier = Modifier.width(panelWidth).heightIn(max = panelListHeight),
                        contentPadding = PaddingValues(horizontal = 4.dp)
                    ) {
                        itemsIndexed(anchors, key = { _, anchor -> anchor.key }) { index, anchor ->
                            DsActionItem(
                                text = {
                                    Text(anchor.text.ifBlank { description },
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                },
                                leadingIcon = {
                                    Text((index + 1).toString(), style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                },
                                selected = index == panelSelection,
                                trailingIcon = {
                                    if (index == panelSelection) Box(Modifier.size(6.dp)
                                        .background(color, CircleShape))
                                },
                                onClick = { latestJump(anchor.key); panelOpen = false }
                            )
                        }
                    }
                }
            }
        }
        if (dragging && !panelOpen) {
            DsFloatingPopover(
                modifier = Modifier.padding(end = 38.dp).widthIn(max = 216.dp),
                contentPadding = PaddingValues(12.dp)
            ) {
                Text(stringResource(R.string.agclio_gesture_prompt_number, selected + 1, displayedAnchors.size),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(displayedAnchors[selected].text.ifBlank { description }, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** A horizontal swipe on simple prose only; code, media, tools and tables keep their own gestures. */
@Composable
internal fun SwipeQuoteContent(text: String, onQuote: (String) -> Unit, content: @Composable () -> Unit) {
    val latestText by rememberUpdatedState(text)
    val latestQuote by rememberUpdatedState(onQuote)
    val haptic = LocalHapticFeedback.current
    val reduced = AntiGemDesign.reducedMotion
    val label = stringResource(R.string.agclio_gesture_quote)
    var drag by remember { mutableFloatStateOf(0f) }
    var held by remember { mutableStateOf(false) }
    val offset by animateFloatAsState(drag,
        animationSpec = if (held || reduced) snap() else AppMotion.Springs.snappy(), label = "quote_return")
    Box(Modifier.fillMaxWidth().semantics {
        customActions = listOf(CustomAccessibilityAction(label) { latestQuote(latestText); true })
    }) {
        if (offset > 1f) {
            Icon(DsRoundedIcons.Reply, contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterStart).size(20.dp))
        }
        Box(Modifier.fillMaxWidth().graphicsLayer { translationX = offset }
            .pointerInput(Unit) {
                val threshold = 64.dp.toPx()
                val cap = 84.dp.toPx()
                detectHorizontalDragGestures(
                    onDragStart = { held = true; drag = 0f },
                    onHorizontalDrag = { change, amount ->
                        change.consume()
                        val before = drag
                        drag = (drag + amount).coerceIn(0f, cap)
                        if (before < threshold && drag >= threshold)
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    },
                    onDragEnd = {
                        if (drag >= threshold) latestQuote(latestText)
                        held = false; drag = 0f
                    },
                    onDragCancel = { held = false; drag = 0f }
                )
            }) { content() }
    }
}
