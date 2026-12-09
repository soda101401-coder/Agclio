package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.*
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.exp
import kotlin.math.roundToInt

/** The opening long press can slide-select; subsequent gestures use normal list scrolling. */
@Composable
internal fun RecentConversationPopup(
    conversations: List<Conversation>,
    currentId: String?,
    visitedIds: List<String>,
    onSelect: (String) -> Unit,
    trigger: @Composable (open: () -> Unit) -> Unit
) {
    val recent = remember(conversations, visitedIds) {
        val available = conversations.filterNot { it.archived }
        val byId = available.associateBy { it.id }
        (visitedIds.mapNotNull(byId::get) + available.sortedByDescending { it.updatedAt })
            .distinctBy { it.id }.take(20)
    }
    val latestRecent by rememberUpdatedState(recent)
    val latestSelect by rememberUpdatedState(onSelect)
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
    val rowHeight = AntiGemDesign.sizes.touchTarget * maxOf(1f, density.fontScale / 1.4f)
    val rowPx = with(density) { rowHeight.roundToPx().toFloat() }
    val latestRowPx by rememberUpdatedState(rowPx)
    val haptic = LocalHapticFeedback.current

    fun indexAt(point: Offset?): Int? {
        val bounds = viewportCoordinates?.gestureScreenBounds() ?: return null
        return recentRowAt(point, bounds, scroll.value, latestRowPx, displayed.size)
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
        finger = { finger },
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
                    if (sliding) dismiss()
                    pointerHeld = false
                    sliding = false
                    finger = null
                }
            }
        }
    ) {
        trigger {
            displayed = latestRecent
            viewportCoordinates = null
            expanded = true
        }
        DsAnchoredPopup(
            expanded = expanded,
            onDismissRequest = { if (!pointerHeld) dismiss() },
            maxMenuWidth = configuration.screenWidthDp.dp * 0.86f,
            focusable = !pointerHeld,
            scrollContent = false
        ) {
            Text(
                stringResource(R.string.agclio_gesture_recent),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.sm)
            )
            if (displayed.isEmpty()) {
                Text(stringResource(R.string.agclio_gesture_no_recent),
                    modifier = Modifier.padding(AntiGemDesign.spacing.md),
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
                            .gestureMenuHighlight(highlightIndex, rowHeight)
                    ) {
                        displayed.forEach { conversation ->
                            key(conversation.id) {
                                Box(Modifier.fillMaxWidth().height(rowHeight), contentAlignment = Alignment.Center) {
                                    DsActionItem(
                                        text = {
                                            Text(conversation.title, style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        },
                                        leadingIcon = {
                                            AgentBrandLogo(conversation.agent, size = BrandLogoSizes.Title)
                                        },
                                        leadingIconSize = BrandLogoSizes.Title,
                                        trailingIcon = {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)
                                            ) {
                                                if (conversation.isRunning || conversation.notFullyIdle) {
                                                    DsActivityIndicator(
                                                        modifier = Modifier.size(12.dp),
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        strokeWidth = 1.5.dp
                                                    )
                                                }
                                                if (conversation.id == currentId) {
                                                    Icon(DsRoundedIcons.Check, null,
                                                        modifier = Modifier.size(AntiGemDesign.iconSizes.xs),
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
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

/** One sliding selection surface, shared by the history and model press-and-drag menus. */
@Composable
internal fun Modifier.gestureMenuHighlight(index: Int, rowHeight: Dp): Modifier {
    if (index < 0) return this
    val fill = dsSoftSelectedFill()
    val radius = AntiGemDesign.radii.md
    val highlightY by animateDpAsState(
        targetValue = rowHeight * index,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AntiGemDesign.reducedMotion),
        label = "gesture_menu_highlight"
    )
    return drawBehind {
        drawRoundRect(
            color = fill,
            topLeft = Offset(0f, highlightY.toPx()),
            size = Size(size.width, rowHeight.toPx()),
            cornerRadius = CornerRadius(radius.toPx())
        )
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
            (item as? ChatFeedItem.User)?.takeUnless { it.message.isSupplement }?.let {
                MessageAnchor(item.key, index, item.message.content.trim().replace(Regex("\\s+"), " ").take(180))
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
        derivedStateOf { anchors.indexOfLast { it.index <= listState.firstVisibleItemIndex }.coerceAtLeast(0) }
    }
    val scrollPosition by remember(anchors, listState) {
        derivedStateOf {
            val first = listState.firstVisibleItemIndex
            val lower = anchors.indexOfLast { it.index <= first }.coerceAtLeast(0)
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
    LaunchedEffect(listState.isScrollInProgress, dragging, panelOpen, interaction) {
        if (listState.isScrollInProgress || dragging || panelOpen) visible = true
        else {
            delay(2400)
            visible = false
        }
    }
    val haptic = LocalHapticFeedback.current
    val description = stringResource(R.string.agclio_gesture_timeline)
    val next = stringResource(R.string.agclio_gesture_next_prompt)
    val previous = stringResource(R.string.agclio_gesture_previous_prompt)
    val direction = LocalLayoutDirection.current
    val safeEnd = WindowInsets.systemGestures.asPaddingValues().calculateEndPadding(direction)
    val position = if (dragging) dragPosition.coerceIn(0f, displayedAnchors.lastIndex.toFloat()) else scrollPosition
    val selected = if (dragging) position.roundToInt().coerceIn(displayedAnchors.indices) else current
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
    val density = LocalDensity.current
    var previewHeightPx by remember(listState) { mutableIntStateOf(0) }
    BoxWithConstraints(
        modifier = modifier.padding(end = maxOf(6.dp, safeEnd)).fillMaxHeight(),
        contentAlignment = Alignment.CenterEnd
    ) {
        // Scrubbing uses a stable physical travel range, even for a short conversation.
        // The number of prompts determines only the tick positions, not the rail length.
        val railHeight = minOf(maxHeight * 0.62f, 420.dp)
            .coerceAtMost((maxHeight - 64.dp).coerceAtLeast(1.dp))
            .coerceAtLeast(1.dp)
        val railWidth = AntiGemDesign.sizes.touchTarget
        val travel = (railHeight - 40.dp).coerceAtLeast(1.dp)
        val thumbY = 20.dp + travel * (position / displayedAnchors.lastIndex.coerceAtLeast(1))
        val panelWidth = (screenWidth * .76f).coerceAtMost(280.dp)
        val panelHeight = (maxHeight * .60f).coerceAtLeast(64.dp)
        val panelSelection = panelIndex.coerceIn(anchors.indices)
        val panelListHeight = (panelHeight - 48.dp).coerceAtLeast(48.dp)
        val panelY = (20.dp + travel * (panelSelection.toFloat() / anchors.lastIndex.coerceAtLeast(1)) -
            panelHeight / 2).coerceIn(0.dp, (railHeight - panelHeight).coerceAtLeast(0.dp))
        val previewWidth = minOf(280.dp, screenWidth * .74f, (maxWidth - railWidth - 12.dp).coerceAtLeast(1.dp))
        val idleHitHeight = minOf(64.dp, railHeight)
        val hitTop = if (railActive) 0.dp else (thumbY - idleHitHeight / 2).coerceIn(0.dp, (railHeight - idleHitHeight).coerceAtLeast(0.dp))
        val hitHeight = if (railActive) railHeight else idleHitHeight
        val latestHitTop by rememberUpdatedState(hitTop)
        val latestTravel by rememberUpdatedState(travel)
        val latestRailActive by rememberUpdatedState(railActive)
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
                if (tickAlpha > 0f) {
                    // Uniformly sample dense histories; shape neighboring marks from continuous distance.
                    val intervals = (span / 14.dp.toPx()).toInt().coerceIn(1, last)
                    val spacing = last.toFloat() / intervals
                    for (slot in 0..intervals) {
                        val index = (slot * spacing).roundToInt().toFloat()
                        val distance = (index - position) / spacing
                        val influence = exp(-distance * distance / (2f * 1.05f * 1.05f))
                        tick(index, 6f + 14f * influence, 2f + 2f * influence,
                            (.20f + .70f * influence) * tickAlpha)
                    }
                }
                if (tickAlpha < 1f) {
                    tick(position, 3f, 24f, .48f * (1f - tickAlpha))
                }
            }
            // Keep a single pointer target when the idle thumb expands into the active rail.
            Box(Modifier.offset(y = hitTop).fillMaxWidth().height(hitHeight).then(accessible)
                .pointerInput(listState) {
                    fun indexAt(y: Float): Int {
                        val fraction = ((y + latestHitTop.toPx() - 20.dp.toPx()) /
                            latestTravel.toPx().coerceAtLeast(1f)).coerceIn(0f, 1f)
                        return (fraction * latestAnchors.lastIndex.coerceAtLeast(0)).roundToInt()
                    }
                    detectTapGestures(
                        onTap = {
                            if (!latestRailActive) visible = true
                            else latestAnchors.getOrNull(indexAt(it.y))?.let { anchor -> latestJump(anchor.key) }
                            interaction++
                        },
                        onLongPress = { latestOpenPanel(indexAt(it.y)) }
                    )
                }
                .pointerInput(listState) {
                    detectVerticalDragGestures(
                        onDragStart = { offset ->
                            dragAnchors = latestAnchors
                            val fraction = ((offset.y + latestHitTop.toPx() - 20.dp.toPx()) /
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
                            dragAnchors = emptyList()
                            interaction++
                        },
                        onDragCancel = { dragging = false; dragAnchors = emptyList() }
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
            val centerOffset = with(density) {
                val halfHeight = maxHeight.toPx() / 2
                val cardHalf = (previewHeightPx.takeIf { it > 0 }?.toFloat() ?: 76.dp.toPx()) / 2
                val limit = (halfHeight - cardHalf - 4.dp.toPx()).coerceAtLeast(0f)
                (thumbY.toPx() - railHeight.toPx() / 2).coerceIn(-limit, limit).roundToInt()
            }
            DsFloatingPopover(
                modifier = Modifier.align(Alignment.CenterEnd)
                    .offset { IntOffset(0, centerOffset) }
                    .padding(end = railWidth + 4.dp)
                    .width(previewWidth)
                    .onSizeChanged { previewHeightPx = it.height }
                    .animateContentSize(
                        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
                        alignment = Alignment.Center
                    ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                cornerRadius = 20.dp,
                backdrop = true
            ) {
                Text(stringResource(R.string.agclio_gesture_prompt_number, selected + 1, displayedAnchors.size),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Crossfade(
                    targetState = displayedAnchors[selected].text.ifBlank { description },
                    animationSpec = AppMotion.standardTween(AppMotion.Durations.MICRO, reduced),
                    label = "message_anchor_preview"
                ) { summary ->
                    Text(summary, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium)
                }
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
