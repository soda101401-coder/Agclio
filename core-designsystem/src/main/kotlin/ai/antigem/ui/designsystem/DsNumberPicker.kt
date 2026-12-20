package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastRoundToInt
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs

@Composable
fun DsNumberPicker(
    value: Int,
    range: IntRange,
    label: String,
    onValueChange: (Int) -> Unit,
    onScrollingChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    formatValue: (Int) -> String = Int::toString,
) {
    if (range.isEmpty()) return

    val itemCount = range.last - range.first + 1
    val lastIndex = itemCount - 1
    val safeValue = value.coerceIn(range)
    val selectedIndex = safeValue - range.first

    val currentValue by rememberUpdatedState(safeValue)
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnScrollingChange by rememberUpdatedState(onScrollingChange)

    val reducedMotion = AgclioDesign.reducedMotion
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val textStyle = AgclioDesign.typography.pageTitle
    val density = LocalDensity.current
    val itemHeight = maxOf(45.dp, with(density) { textStyle.lineHeight.toDp() } + AgclioDesign.spacing.md)
    val itemHeightPx = with(density) { itemHeight.toPx() }.coerceAtLeast(1f)

    val listState = rememberLazyListState(initialFirstVisibleItemIndex = selectedIndex)
    val flingBehavior = rememberSnapFlingBehavior(
        lazyListState = listState,
        snapPosition = SnapPosition.Center,
    )
    var hasFocus by remember { mutableStateOf(false) }

    val centeredIndex by remember(listState, lastIndex) {
        derivedStateOf { listState.closestCenterIndex(lastIndex) }
    }

    DisposableEffect(Unit) {
        onDispose { currentOnScrollingChange(false) }
    }

    LaunchedEffect(selectedIndex, range) {
        if (!listState.isScrollInProgress && listState.closestCenterIndex(lastIndex) != selectedIndex) {
            listState.scrollToItem(selectedIndex)
        }
    }

    LaunchedEffect(listState, range, haptics) {
        var lastHapticIndex = listState.closestCenterIndex(lastIndex)
        snapshotFlow { centeredIndex }
            .distinctUntilChanged()
            .collect { index ->
                if (listState.isScrollInProgress && index != lastHapticIndex) {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                lastHapticIndex = index
            }
    }

    LaunchedEffect(listState, range) {
        var wasScrolling = false
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                currentOnScrollingChange(scrolling)
                if (wasScrolling && !scrolling) {
                    val settledValue = range.first + listState.closestCenterIndex(lastIndex)
                    if (settledValue != currentValue) {
                        currentOnValueChange(settledValue)
                    }
                }
                wasScrolling = scrolling
            }
    }

    val selectValue: (Int) -> Boolean = { target ->
        val next = target.coerceIn(range)
        if (listState.isScrollInProgress || next == currentValue) {
            false
        } else {
            currentOnValueChange(next)
            scope.launch { listState.scrollToItem(next - range.first) }
            true
        }
    }

    val colors = MaterialTheme.colorScheme
    val resolvedTextStyle = textStyle.copy(
        fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Center,
    )

    LazyColumn(
        state = listState,
        flingBehavior = flingBehavior,
        contentPadding = PaddingValues(vertical = itemHeight),
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .fillMaxWidth()
            .height(itemHeight * 3)
            .semantics {
                contentDescription = label
                stateDescription = formatValue(safeValue)
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = safeValue.toFloat(),
                    range = range.first.toFloat()..range.last.toFloat(),
                    steps = (lastIndex - 1).coerceAtLeast(0),
                )
                setProgress { selectValue(it.fastRoundToInt()) }
            }
            .onFocusChanged { hasFocus = it.isFocused }
            .onKeyEvent { event ->
                val target = when (event.key) {
                    Key.DirectionUp, Key.NumPadDirectionUp -> safeValue - 1
                    Key.DirectionDown, Key.NumPadDirectionDown -> safeValue + 1
                    Key.MoveHome, Key.NumPadMoveHome -> range.first
                    Key.MoveEnd, Key.NumPadMoveEnd -> range.last
                    else -> return@onKeyEvent false
                }
                if (event.type == KeyEventType.KeyDown) selectValue(target)
                true
            }
            .focusable()
            .then(
                if (hasFocus) {
                    Modifier.border(
                        width = 2.dp,
                        color = dsKeyboardFocusBorder(),
                        shape = RoundedCornerShape(AgclioDesign.radii.sm),
                    )
                } else {
                    Modifier
                },
            ),
    ) {
        items(
            count = itemCount,
            key = { index -> range.first + index },
        ) { index ->
            val distanceFraction by remember(listState, index, itemHeightPx) {
                derivedStateOf { listState.distanceFromCenter(index, itemHeightPx) }
            }
            val interactionSource = remember { MutableInteractionSource() }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(itemHeight)
                    .clearAndSetSemantics { }
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                    ) {
                        scope.launch {
                            if (reducedMotion) {
                                listState.scrollToItem(index)
                                val tapped = range.first + index
                                if (tapped != currentValue) currentOnValueChange(tapped)
                            } else {
                                listState.animateScrollToItem(index)
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = formatValue(range.first + index),
                    maxLines = 1,
                    style = resolvedTextStyle,
                    color = { lerp(colors.onSurface, colors.onSurfaceVariant, distanceFraction) },
                    modifier = Modifier.graphicsLayer {
                        val f = distanceFraction
                        alpha = (1f - f) * (1f - f * 0.45f)
                        val scale = if (reducedMotion) 1f else 1f - 0.18f * f
                        scaleX = scale
                        scaleY = scale
                    },
                )
            }
        }
    }
}

private fun LazyListState.closestCenterIndex(lastIndex: Int): Int {
    val info = layoutInfo
    val visible = info.visibleItemsInfo
    if (visible.isEmpty()) return firstVisibleItemIndex.coerceIn(0, lastIndex)
    val viewportCenter = (info.viewportStartOffset + info.viewportEndOffset) / 2f
    return visible.minByOrNull { item ->
        abs((item.offset + item.size / 2f) - viewportCenter)
    }?.index?.coerceIn(0, lastIndex) ?: firstVisibleItemIndex.coerceIn(0, lastIndex)
}

private fun LazyListState.distanceFromCenter(index: Int, itemHeightPx: Float): Float {
    val info = layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return 1f
    val viewportCenter = (info.viewportStartOffset + info.viewportEndOffset) / 2f
    val itemCenter = item.offset + item.size / 2f
    return (abs(itemCenter - viewportCenter) / (itemHeightPx * 1.5f)).coerceIn(0f, 1f)
}
