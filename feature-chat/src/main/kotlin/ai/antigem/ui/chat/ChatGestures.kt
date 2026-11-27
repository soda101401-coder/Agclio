package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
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
    val latestAnchors by rememberUpdatedState(anchors)
    val displayedAnchors = dragAnchors.takeIf { dragging && it.isNotEmpty() } ?: anchors
    val current by remember(anchors, listState) {
        derivedStateOf { anchors.indexOfLast { it.index <= listState.firstVisibleItemIndex }.coerceAtLeast(0) }
    }
    LaunchedEffect(listState.isScrollInProgress, dragging) {
        if (listState.isScrollInProgress || dragging) visible = true
        else {
            delay(2300)
            visible = false
        }
    }
    val latestJump by rememberUpdatedState(onJump)
    val haptic = LocalHapticFeedback.current
    val description = stringResource(R.string.agclio_gesture_timeline)
    val next = stringResource(R.string.agclio_gesture_next_prompt)
    val previous = stringResource(R.string.agclio_gesture_previous_prompt)
    val direction = LocalLayoutDirection.current
    val safeEnd = WindowInsets.systemGestures.asPaddingValues().calculateEndPadding(direction)
    val selected = if (dragging) picked.coerceIn(displayedAnchors.indices) else current
    val color = MaterialTheme.colorScheme.onSurface
    AnimatedVisibility(visible || dragging, modifier = modifier.padding(end = maxOf(10.dp, safeEnd)),
        enter = AppMotion.Transitions.selectionEnter(AntiGemDesign.reducedMotion),
        exit = AppMotion.Transitions.selectionExit(AntiGemDesign.reducedMotion)) {
        Box(Modifier.fillMaxHeight().padding(vertical = 65.dp), contentAlignment = Alignment.CenterEnd) {
            if (dragging) {
                DsFloatingPopover(modifier = Modifier.padding(end = 38.dp).widthIn(max = 216.dp), contentPadding = PaddingValues(12.dp)) {
                    Text(stringResource(R.string.agclio_gesture_prompt_number, selected + 1, displayedAnchors.size),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(displayedAnchors[selected].text.ifBlank { description }, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            Canvas(
                Modifier.width(28.dp).fillMaxHeight()
                    .semantics {
                        contentDescription = description
                        customActions = listOf(
                            CustomAccessibilityAction(previous) {
                                if (current > 0) { latestJump(anchors[current - 1].key); true } else false
                            },
                            CustomAccessibilityAction(next) {
                                if (current < anchors.lastIndex) { latestJump(anchors[current + 1].key); true } else false
                            }
                        )
                    }
                    .pointerInput(listState) {
                        fun indexAt(y: Float): Int {
                            val inset = 12.dp.toPx()
                            val travel = (size.height - 2 * inset).coerceAtLeast(1f)
                            return (((y - inset) / travel).coerceIn(0f, 1f) * dragAnchors.lastIndex.coerceAtLeast(0)).roundToInt()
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
                                val index = indexAt(change.position.y)
                                if (index != picked) picked = index
                            },
                            onDragEnd = {
                                if (dragging) dragAnchors.getOrNull(picked)?.let { latestJump(it.key) }
                                dragging = false
                                dragAnchors = emptyList()
                            },
                            onDragCancel = { dragging = false; dragAnchors = emptyList() }
                        )
                    }
            ) {
                val x = size.width / 2
                val inset = 12.dp.toPx()
                val travel = (size.height - 2 * inset).coerceAtLeast(1f)
                drawLine(color.copy(alpha = .18f), Offset(x, inset), Offset(x, inset + travel), strokeWidth = 2.dp.toPx())
                // Bound marker count on very long transcripts.
                val stride = ((displayedAnchors.size + 39) / 40).coerceAtLeast(1)
                for (i in displayedAnchors.indices step stride) {
                    drawCircle(color.copy(alpha = .30f), radius = 1.5.dp.toPx(),
                        center = Offset(x, inset + travel * i / displayedAnchors.lastIndex.coerceAtLeast(1)))
                }
                val y = inset + travel * selected / displayedAnchors.lastIndex.coerceAtLeast(1)
                val w = if (dragging) 7.dp.toPx() else 4.dp.toPx()
                val ht = 24.dp.toPx()
                drawRoundRect(color.copy(alpha = if (dragging) .95f else .65f),
                    topLeft = Offset(x - w / 2, y - ht / 2), size = Size(w, ht), cornerRadius = CornerRadius(w / 2))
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
            Icon(Icons.AutoMirrored.Filled.Reply, contentDescription = null,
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
