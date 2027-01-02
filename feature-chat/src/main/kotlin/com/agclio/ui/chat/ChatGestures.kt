package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.components.BrandLogoSizes
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import com.agclio.domain.model.Conversation
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.ui.designsystem.DsPullTriggerPhysics
import com.agclio.ui.designsystem.DsPullTriggerAxis
import com.agclio.ui.designsystem.DsLiquidPullCapsule
import com.agclio.theme.Ios27Motion
import com.agclio.theme.ThemeManager
import com.agclio.ui.designsystem.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.exp
import kotlin.math.roundToInt

/** The opening long press can slide-select; subsequent gestures use normal list scrolling. */
@Composable
internal fun RecentConversationPopup(
    conversations: List<Conversation>,
    currentId: String?,
    visitedIds: List<String>,
    onSelect: (String) -> Unit,
    trigger: @Composable (open: () -> Unit, modifier: Modifier) -> Unit
) {
    val latestConversations by rememberUpdatedState(conversations)
    val latestVisitedIds by rememberUpdatedState(visitedIds)
    // Only opening the menu or confirming a pick needs the ranked list.
    val latestRecent by remember {
        derivedStateOf {
            val available = latestConversations.filterNot { it.archived }
            val byId = available.associateBy { it.id }
            (latestVisitedIds.mapNotNull(byId::get) + available.sortedByDescending { it.updatedAt })
                .distinctBy { it.id }.take(20)
        }
    }
    val latestSelect by rememberUpdatedState(onSelect)
    val fluidTrigger = rememberDsFluidPopupTrigger()
    val slide = rememberDsPopupCarryState()
    val capture = Modifier.dsFluidPopupTrigger(fluidTrigger, enabled = com.agclio.theme.isJellyPopupMotionEnabled())
    var displayed by remember { mutableStateOf(emptyList<Conversation>()) }
    var expanded by remember { mutableStateOf(false) }
    var pointerHeld by remember { mutableStateOf(false) }
    var sliding by remember { mutableStateOf(false) }
    var finger by remember { mutableStateOf<Offset?>(null) }
    var triggerCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var viewportCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val rowHeight = AgclioDesign.sizes.touchTarget * maxOf(1f, density.fontScale / 1.4f)
    val rowPx = with(density) { rowHeight.roundToPx().toFloat() }
    val latestRowPx by rememberUpdatedState(rowPx)
    val haptic = LocalHapticFeedback.current

    fun indexAt(point: Offset?): Int? {
        val bounds = viewportCoordinates?.gestureScreenBounds() ?: return null
        return recentRowAt(fluidTrigger.mapCarriedTouch(point), bounds, scroll.value, latestRowPx, displayed.size)
    }

    fun dismiss() {
        expanded = false
        sliding = false
        finger = null
    }

    fun choose(id: String) {
        dismiss()
        if (latestRecent.any { it.id == id }) latestSelect(id)
    }

    val hovered = if (sliding) indexAt(finger) else null
    LaunchedEffect(sliding, hovered) {
        if (sliding && hovered != null) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }
    LaunchedEffect(expanded) {
        if (expanded) scroll.scrollTo(0)
    }
    GestureMenuAutoScroll(
        active = sliding,
        scroll = scroll,
        finger = { fluidTrigger.mapCarriedTouch(finger) },
        viewport = { viewportCoordinates?.gestureScreenBounds() }
    )

    Box(
        Modifier.onGloballyPositioned { triggerCoordinates = it }.pointerInput(Unit) {
            // The existing shared button retains tap, long-press timing and accessibility.
            // Observe its original pointer, taking ownership only after the menu opens and moves.
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                pointerHeld = true
                val origin = down.position
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (expanded && event.changes.any { it.id != down.id && it.pressed }) {
                            dismiss()
                            break
                        }
                        if (expanded && (sliding || (change.position - origin).getDistance() > viewConfiguration.touchSlop)) {
                            sliding = true
                            finger = triggerCoordinates?.takeIf { it.isAttached }?.localToScreen(change.position)
                            finger?.let(slide::previewDrag)
                            change.consume()
                        }
                        if (!change.pressed) {
                            if (expanded && sliding) {
                                val id = indexAt(finger)?.let { displayed.getOrNull(it)?.id }
                                if (id != null) choose(id) else dismiss()
                            }
                            break
                        }
                    }
                } finally {
                    slide.clearPreview()
                    if (sliding) dismiss()
                    pointerHeld = false
                    sliding = false
                    finger = null
                }
            }
        }
    ) {
        trigger({
            displayed = latestRecent
            viewportCoordinates = null
            expanded = true
        }, capture)
        DsAnchoredPopup(
            expanded = expanded,
            onDismissRequest = { if (!pointerHeld) dismiss() },
            maxMenuWidth = configuration.screenWidthDp.dp * 0.86f,
            focusable = !pointerHeld,
            scrollContent = false,
            fluidTrigger = fluidTrigger,
            carryState = slide,
            slideScrollState = scroll,
        ) {
            Text(
                stringResource(R.string.agclio_gesture_recent),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm)
            )
            if (displayed.isEmpty()) {
                Text(stringResource(R.string.agclio_gesture_no_recent),
                    modifier = Modifier.padding(AgclioDesign.spacing.md),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                val currentIndex = displayed.indexOfFirst { it.id == currentId }
                val highlightIndex = if (sliding) hovered ?: -1 else currentIndex
                Box(
                    Modifier.fillMaxWidth()
                        .heightIn(max = (configuration.screenHeightDp.dp * 0.60f - 40.dp).coerceAtLeast(rowHeight))
                        .onGloballyPositioned { viewportCoordinates = it }
                ) {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(scroll, enabled = !sliding)
                            .dsGestureMenuHighlight(highlightIndex, rowHeight)
                    ) {
                        displayed.forEachIndexed { index, conversation ->
                            key(conversation.id) {
                                Box(Modifier.fillMaxWidth().height(rowHeight), contentAlignment = Alignment.Center) {
                                    DsGestureMenuActionItem(
                                        title = conversationDisplayTitle(conversation),
                                        highlighted = sliding && index == hovered,
                                        current = conversation.id == currentId,
                                        leadingIcon = {
                                            AgentBrandLogo(conversation.agent, size = BrandLogoSizes.Title)
                                        },
                                        leadingIconSize = BrandLogoSizes.Title,
                                        trailingIcon = {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                                            ) {
                                                if (conversation.isRunning || conversation.notFullyIdle) {
                                                    DsActivityIndicator(
                                                        modifier = Modifier.size(12.dp),
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        strokeWidth = 1.5.dp
                                                    )
                                                }
                                                Box(Modifier.size(AgclioDesign.iconSizes.md), contentAlignment = Alignment.Center) {
                                                    DsAnimatedSelectionCheck(conversation.id == currentId)
                                                }
                                            }
                                        },
                                        onClick = { choose(conversation.id) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun GestureMenuAutoScroll(
    active: Boolean,
    scroll: ScrollState,
    finger: () -> Offset?,
    viewport: () -> Rect?,
    onScrolled: () -> Unit = {}
) {
    val density = LocalDensity.current
    val latestFinger by rememberUpdatedState(finger)
    val latestViewport by rememberUpdatedState(viewport)
    val latestOnScrolled by rememberUpdatedState(onScrolled)
    LaunchedEffect(active, scroll, density) {
        if (!active) return@LaunchedEffect
        val edge = with(density) { 32.dp.toPx() }
        while (true) {
            val point = latestFinger()
            val bounds = latestViewport()
            if (point != null && bounds != null && bounds.contains(point)) {
                val inset = minOf(edge, bounds.height / 3f)
                val speed = when {
                    point.y < bounds.top + inset -> -(bounds.top + inset - point.y) / inset
                    point.y > bounds.bottom - inset -> (point.y - bounds.bottom + inset) / inset
                    else -> 0f
                }
                if (speed != 0f && scroll.scrollBy(speed * edge / 3f) != 0f) latestOnScrolled()
            }
            delay(16)
        }
    }
}

internal fun LayoutCoordinates.gestureScreenBounds(): Rect? {
    if (!isAttached) return null
    val topLeft = localToScreen(Offset.Zero)
    val bottomRight = localToScreen(Offset(size.width.toFloat(), size.height.toFloat()))
    if (!topLeft.x.isFinite() || !topLeft.y.isFinite() ||
        !bottomRight.x.isFinite() || !bottomRight.y.isFinite()) return null
    return Rect(topLeft, bottomRight).takeIf { it.width > 0f && it.height > 0f }
}

internal fun recentRowAt(point: Offset?, viewport: Rect, scrollPx: Int, rowPx: Float, count: Int): Int? {
    if (point == null || !viewport.contains(point) || rowPx <= 0f || count == 0) return null
    return ((point.y - viewport.top + scrollPx) / rowPx).toInt().takeIf { it in 0 until count }
}

private data class MessageAnchor(val key: String, val index: Int, val rawText: String)

internal fun messageAnchorPreview(rawText: String): String {
    val limit = 180
    val first = rawText.indexOfFirst { !it.isWhitespace() }
    if (first < 0) return ""
    val last = rawText.indexOfLast { !it.isWhitespace() }
    return buildString(minOf(limit, last - first + 1)) {
        var inWhitespace = false
        for (index in first..last) {
            val ch = rawText[index]
            // Keep Regex("\\s+") semantics: only ASCII whitespace is collapsed inside the preview.
            val whitespace = ch == ' ' || ch in '\t'..'\r'
            if (!whitespace || !inWhitespace) append(if (whitespace) ' ' else ch)
            if (length == limit) break
            inWhitespace = whitespace
        }
    }
}

@Composable
private fun MessageAnchor.previewText(): String = remember(rawText) { messageAnchorPreview(rawText) }

@Composable
internal fun MessageAnchorScrubber(
    feedItems: List<ChatFeedItem>,
    listState: LazyListState,
    onJump: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val anchors = remember(feedItems) {
        feedItems.mapIndexedNotNull { index, item ->
            (item as? ChatFeedItem.User)?.takeUnless { it.message.isSupplement }?.let {
                MessageAnchor(item.key, index, item.message.content)
            }
        }
    }
    if (anchors.size < 3) return
    var visible by remember(listState) { mutableStateOf(false) }
    var dragging by remember(listState) { mutableStateOf(false) }
    var dragPosition by remember(listState) { mutableFloatStateOf(0f) }
    var lastTickFeedback by remember(listState) { mutableLongStateOf(0L) }
    var dragAnchors by remember(listState) { mutableStateOf(emptyList<MessageAnchor>()) }
    var panelOpen by remember(listState) { mutableStateOf(false) }
    var panelIndex by remember(listState) { mutableIntStateOf(0) }
    var interaction by remember(listState) { mutableIntStateOf(0) }
    val latestAnchors by rememberUpdatedState(anchors)
    val latestJump by rememberUpdatedState(onJump)
    val displayedAnchors = dragAnchors.takeIf { dragging && it.isNotEmpty() } ?: anchors
    val current by remember(anchors, listState) {
        computedStateOf {
            // Anchor indexes are unique and ordered by the feed; a miss selects the preceding anchor.
            val match = anchors.binarySearchBy(listState.firstVisibleItemIndex) { it.index }
            if (match >= 0) match else (-match - 2).coerceAtLeast(0)
        }
    }
    val scrollPosition by remember(anchors, listState) {
        derivedStateOf {
            val first = listState.firstVisibleItemIndex
            val lower = current
            val upper = anchors.getOrNull(lower + 1)
            if (upper == null || first < anchors.first().index) lower.toFloat()
            else {
                val itemSize = listState.layoutInfo.visibleItemsInfo
                    .firstOrNull { it.index == first }?.size ?: 0
                val fraction = (listState.firstVisibleItemScrollOffset.toFloat() /
                    itemSize.coerceAtLeast(1)).coerceIn(0f, 1f)
                lower + ((first - anchors[lower].index + fraction) /
                    (upper.index - anchors[lower].index).coerceAtLeast(1)).coerceIn(0f, 1f)
            }
        }
    }
    LaunchedEffect(listState, dragging, panelOpen, interaction) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collectLatest { scrolling ->
                if (scrolling || dragging || panelOpen) visible = true
                else {
                    delay(1600)
                    visible = false
                }
            }
    }
    val haptic = LocalHapticFeedback.current
    val description = stringResource(R.string.agclio_gesture_timeline)
    val next = stringResource(R.string.agclio_gesture_next_prompt)
    val previous = stringResource(R.string.agclio_gesture_previous_prompt)
    val direction = LocalLayoutDirection.current
    val color = MaterialTheme.colorScheme.onSurface
    val reduced = AgclioDesign.reducedMotion
    val railActive = visible || dragging || panelOpen
    val expansion by animateFloatAsState(
        if (railActive) 1f else 0f,
        animationSpec = AppMotion.popoverReveal(railActive, reduced),
        label = "message_anchor_expansion"
    )
    val preview = remember(listState) { MutableTransitionState(false) }
    LaunchedEffect(preview, dragging, panelOpen) {
        preview.targetState = dragging && !panelOpen
    }
    // Release jumps immediately. Retain the exact prompt only until the visual exit is done.
    if (!dragging && preview.isIdle && !preview.currentState && dragAnchors.isNotEmpty()) {
        SideEffect { if (!dragging) dragAnchors = emptyList() }
    }
    val openPanel: (Int) -> Unit = { index ->
        panelIndex = index.coerceIn(latestAnchors.indices)
        panelOpen = true
        visible = true
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
    }
    val latestOpenPanel by rememberUpdatedState(openPanel)
    val screenWidth = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp
    var previewHeightPx by remember(listState) { mutableIntStateOf(0) }
    BoxWithConstraints(
        modifier = modifier.padding(end = 2.dp).fillMaxHeight(),
        contentAlignment = Alignment.CenterEnd
    ) {
        // Scrubbing uses a stable physical travel range, even for a short conversation.
        // The number of prompts determines only the tick positions, not the rail length.
        val railHeight = minOf(maxHeight * 0.66f, 460.dp)
            .coerceAtMost((maxHeight - 64.dp).coerceAtLeast(1.dp))
            .coerceAtLeast(1.dp)
        val railWidth = AgclioDesign.sizes.touchTarget
        val travel = (railHeight - 40.dp).coerceAtLeast(1.dp)
        val panelWidth = (screenWidth * .88f).coerceAtMost(348.dp)
        val panelHeight = (maxHeight * .68f).coerceAtLeast(64.dp)
        val panelSelection = panelIndex.coerceIn(anchors.indices)
        val panelListHeight = (panelHeight - 52.dp).coerceAtLeast(48.dp)
        val panelY = (20.dp + travel * (panelSelection.toFloat() / anchors.lastIndex.coerceAtLeast(1)) -
            panelHeight / 2).coerceIn(0.dp, (railHeight - panelHeight).coerceAtLeast(0.dp))
        val previewWidth = minOf(320.dp, screenWidth * .80f, (maxWidth - railWidth - 12.dp).coerceAtLeast(1.dp))
        val latestTravel by rememberUpdatedState(travel)
        Box(Modifier.height(railHeight).width(railWidth)) {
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
                // During ordinary scrolling only the drawing needs the fractional offset.
                val position = if (dragging) dragPosition.coerceIn(0f, displayedAnchors.lastIndex.toFloat()) else scrollPosition
                val ltr = direction == androidx.compose.ui.unit.LayoutDirection.Ltr
                val edge = if (ltr) size.width - 4.dp.toPx() else 4.dp.toPx()
                val inset = 20.dp.toPx()
                val span = (size.height - 2 * inset).coerceAtLeast(1f)
                val last = displayedAnchors.lastIndex.coerceAtLeast(1)
                fun yAt(index: Float) = inset + span * index / last
                fun tick(index: Float, width: Float, height: Float, alpha: Float) {
                    val w = width.dp.toPx()
                    val h = height.dp.toPx()
                    val left = if (ltr) edge - w else edge
                    drawRoundRect(color.copy(alpha = alpha), Offset(left, yAt(index) - h / 2),
                        Size(w, h), CornerRadius(h / 2))
                }
                // Keep the hit rail fixed. Each mark grows in from its own logical end edge;
                // only the drawing contracts toward the current position, never the index mapping.
                val t = expansion.coerceIn(0f, 1f)
                if (t > 0f) {
                    // Uniformly sample dense histories; shape neighboring marks from continuous distance.
                    val intervals = (span / 14.dp.toPx()).toInt().coerceIn(1, last)
                    val spacing = last.toFloat() / intervals
                    for (slot in 0..intervals) {
                        val index = (slot * spacing).roundToInt().toFloat()
                        val distance = (index - position) / spacing
                        val influence = exp(-distance * distance / (2f * 1.05f * 1.05f))
                        val drawnIndex = index + (position - index) * (1f - t) * 0.18f
                        tick(drawnIndex, 3.5f + (3.5f + 15f * influence) * t, 2.5f + 2f * influence * t,
                            (.22f + .72f * influence) * t)
                    }
                }
                if (t < 1f) {
                    tick(position, 3.5f, 28f - 24.5f * t, .52f * (1f - t))
                }
            }
            // Cover the full scrubber rail so vertical drag or long-press works anywhere on the track,
            // while still ignoring plain taps.
            Box(Modifier.fillMaxSize().then(accessible)
                .pointerInput(listState) {
                    fun indexAt(y: Float): Int {
                        val fraction = ((y - 20.dp.toPx()) /
                            latestTravel.toPx().coerceAtLeast(1f)).coerceIn(0f, 1f)
                        return (fraction * latestAnchors.lastIndex.coerceAtLeast(0)).roundToInt()
                    }
                    detectTapGestures(
                        onLongPress = { latestOpenPanel(indexAt(it.y)) }
                    )
                }
                .pointerInput(listState) {
                    detectVerticalDragGestures(
                        onDragStart = { offset ->
                            dragAnchors = latestAnchors
                            val fraction = ((offset.y - 20.dp.toPx()) /
                                latestTravel.toPx().coerceAtLeast(1f)).coerceIn(0f, 1f)
                            dragPosition = fraction * dragAnchors.lastIndex.coerceAtLeast(0)
                            dragging = dragAnchors.isNotEmpty()
                            lastTickFeedback = android.os.SystemClock.uptimeMillis()
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        },
                        onVerticalDrag = { change, delta ->
                            change.consume()
                            val previous = dragPosition.roundToInt()
                            val last = dragAnchors.lastIndex.coerceAtLeast(0)
                            dragPosition = (dragPosition + delta / latestTravel.toPx().coerceAtLeast(1f) * last)
                                .coerceIn(0f, last.toFloat())
                            val now = android.os.SystemClock.uptimeMillis()
                            if (previous != dragPosition.roundToInt() && now - lastTickFeedback >= 70L) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                lastTickFeedback = now
                            }
                        },
                        onDragEnd = {
                            if (dragging) dragAnchors.getOrNull(dragPosition.roundToInt())?.let { latestJump(it.key) }
                            dragging = false
                            interaction++
                        },
                        onDragCancel = { dragging = false }
                    )
                })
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
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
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
                                    Text(anchor.previewText().ifBlank { description },
                                        style = MaterialTheme.typography.bodyMedium,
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
        val previewAnchors = dragAnchors
        if (previewAnchors.isNotEmpty()) {
            val last = previewAnchors.lastIndex.coerceAtLeast(1)
            val selected by remember(listState, previewAnchors.size) {
                derivedStateOf { dragPosition.roundToInt().coerceIn(previewAnchors.indices) }
            }
            val viewportHeight = maxHeight
            val pivot = TransformOrigin(if (direction == androidx.compose.ui.unit.LayoutDirection.Ltr) 1f else 0f, 0f)
            val motionStyle = ThemeManager.popupMotionStyle
            val enterSpec = AppMotion.Transitions.popoverAlpha(open = true, style = motionStyle, reducedMotion = reduced)
            val exitSpec = AppMotion.Transitions.popoverAlpha(open = false, style = motionStyle, reducedMotion = reduced)
            AnimatedVisibility(
                visibleState = preview,
                modifier = Modifier.align(Alignment.TopEnd)
                    .offset {
                        // Read the finger position during placement. Never tween or chase its Y.
                        val fraction = (dragPosition / last).coerceIn(0f, 1f)
                        val thumbY = 20.dp + travel * fraction
                        val preferredTop = (viewportHeight - railHeight) / 2 + thumbY - 38.dp
                        val edge = 4.dp.toPx()
                        val cardHeight = previewHeightPx.takeIf { it > 0 }?.toFloat() ?: 76.dp.toPx()
                        val maxTop = (viewportHeight.toPx() - cardHeight - edge).coerceAtLeast(edge)
                        IntOffset(0, preferredTop.toPx().coerceIn(edge, maxTop).roundToInt())
                    }
                    .padding(end = railWidth + 4.dp),
                enter = if (reduced) EnterTransition.None else fadeIn(enterSpec) +
                    scaleIn(enterSpec, initialScale = AppMotion.Transitions.popoverClosedScale(ThemeManager.popupMotionStyle), transformOrigin = pivot),
                exit = if (reduced) ExitTransition.None else fadeOut(exitSpec) +
                    scaleOut(exitSpec, targetScale = AppMotion.Transitions.popoverClosedScale(ThemeManager.popupMotionStyle), transformOrigin = pivot),
            ) {
                DsFloatingPopover(
                    modifier = Modifier.width(previewWidth).onSizeChanged { previewHeightPx = it.height },
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 13.dp),
                    cornerRadius = 22.dp,
                    backdrop = false,
                    opaque = true,
                    animateSizeChanges = true,
                    elasticPress = false
                ) {
                    Text(stringResource(R.string.agclio_gesture_prompt_number, selected + 1, previewAnchors.size),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    Text(previewAnchors[selected].previewText().ifBlank { description },
                        maxLines = 3, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/** A horizontal swipe on simple prose only; code, media, tools and tables keep their own gestures. */
@Composable
internal fun SwipeQuoteContent(
    text: String,
    onQuote: (String) -> Unit,
    onSwipeQuote: (String) -> Unit = onQuote,
    content: @Composable () -> Unit,
) {
    val latestText by rememberUpdatedState(text)
    val latestQuote by rememberUpdatedState(onQuote)
    val latestSwipeQuote by rememberUpdatedState(onSwipeQuote)
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val reduced = AgclioDesign.reducedMotion
    val label = stringResource(R.string.agclio_gesture_quote)
    val thresholdPx = with(density) { 76.dp.toPx() }
    val overpullLimitPx = with(density) { 34.dp.toPx() }
    val scope = rememberCoroutineScope()
    val latestReduced by rememberUpdatedState(reduced)
    val offsetAnim = remember { androidx.compose.animation.core.Animatable(0f) }
    var held by remember { mutableStateOf(false) }
    var armed by remember { mutableStateOf(false) }
    val showReplyBadge by remember { computedStateOf { offsetAnim.value > 1.5f } }
    Box(Modifier.fillMaxWidth().semantics {
        customActions = listOf(CustomAccessibilityAction(label) { latestQuote(latestText); true })
    }) {
        val maxContentNudgePx = with(density) { 72.dp.toPx() }
        val maxOverpullNudgePx = with(density) { 14.dp.toPx() }
        val badgeStartOffsetPx = with(density) { (-10).dp.toPx() }
        val badgeEndOffsetPx = with(density) { 6.dp.toPx() }
        if (showReplyBadge) {
            val currentOffset = offsetAnim.value
            val progress = DsPullTriggerPhysics.progress(currentOffset, thresholdPx)
            val overpull = DsPullTriggerPhysics.overpullFraction(currentOffset, thresholdPx, overpullLimitPx)
            val badgeAlpha = ((progress - 0.08f) / 0.48f).coerceIn(0f, 1f)
            DsLiquidPullCapsule(
                progress = progress,
                overpull = overpull,
                armed = armed || (held && currentOffset >= thresholdPx),
                icon = DsRoundedIcons.Reply,
                axis = DsPullTriggerAxis.Horizontal,
                capsuleCrossSize = 34.dp,
                capsuleMaxLength = 48.dp,
                retractedSize = 36.dp,
                unarmedCircleSize = 30.dp,
                iconSize = 16.dp,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .graphicsLayer {
                        alpha = badgeAlpha
                        translationX = badgeStartOffsetPx + (badgeEndOffsetPx - badgeStartOffsetPx) * progress
                    },
            )
        }
        Box(Modifier.fillMaxWidth().graphicsLayer {
            val currentOffset = offsetAnim.value
            if (currentOffset > 0f) {
                val progress = DsPullTriggerPhysics.progress(currentOffset, thresholdPx)
                val overpull = DsPullTriggerPhysics.overpullFraction(currentOffset, thresholdPx, overpullLimitPx)
                translationX = progress * maxContentNudgePx + overpull * maxOverpullNudgePx
            } else {
                translationX = 0f
            }
        }
            .pointerInput(thresholdPx, overpullLimitPx) {
                val leftEdgeExclusion = 32.dp.toPx()
                val maxRawDrag = thresholdPx + overpullLimitPx * 3.5f
                var animJob: kotlinx.coroutines.Job? = null
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (down.position.x < leftEdgeExclusion) return@awaitEachGesture
                    var overSlop = 0f
                    val dragChange = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                        if (over > 0f) {
                            change.consume()
                            overSlop = over
                        }
                    } ?: return@awaitEachGesture
                    if (overSlop <= 0f) return@awaitEachGesture
                    animJob?.cancel()
                    held = true
                    try {
                        var rawDrag = overSlop.coerceIn(0f, maxRawDrag)
                        val initialDrag = DsPullTriggerPhysics.rubberBandDrag(rawDrag, thresholdPx, overpullLimitPx)
                        animJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                            offsetAnim.snapTo(initialDrag)
                        }
                        armed = rawDrag >= thresholdPx
                        if (armed) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                        val completed = horizontalDrag(dragChange.id) { change ->
                            val amount = change.positionChange().x
                            if (amount > 0f || rawDrag > 0f) {
                                change.consume()
                                val wasArmed = armed
                                rawDrag = (rawDrag + amount).coerceIn(0f, maxRawDrag)
                                val nextDrag = DsPullTriggerPhysics.rubberBandDrag(rawDrag, thresholdPx, overpullLimitPx)
                                animJob?.cancel()
                                animJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                    offsetAnim.snapTo(nextDrag)
                                }
                                val nowArmed = rawDrag >= thresholdPx
                                if (!wasArmed && nowArmed) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                                armed = nowArmed
                            }
                        }
                        if (completed && armed) latestSwipeQuote(latestText)
                    } finally {
                        held = false
                        armed = false
                        animJob?.cancel()
                        animJob = scope.launch {
                            if (latestReduced) offsetAnim.snapTo(0f)
                            else offsetAnim.animateTo(0f, Ios27Motion.pullTriggerReturnSpring(false))
                        }
                    }
                }
            }) { content() }
    }
}
