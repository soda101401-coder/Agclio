// Copyright 2025, compose-miuix-ui contributors
// SPDX-License-Identifier: Apache-2.0
// Adapted from Miuix v0.9.4 NumberPicker: bounded wheel, Agclio tokens and native accessibility.

package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.spring
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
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
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnScrollingChange by rememberUpdatedState(onScrollingChange)
    val reducedMotion = AgclioDesign.reducedMotion
    val currentValue = value.coerceIn(range)
    val currentIndex = currentValue - range.first
    val lastIndex = range.last - range.first
    val updatedIndex by rememberUpdatedState(currentIndex)
    val haptics = LocalHapticFeedback.current
    val textStyle = AgclioDesign.typography.pageTitle
    val itemHeight = maxOf(45.dp, with(LocalDensity.current) { textStyle.lineHeight.toDp() } + AgclioDesign.spacing.md)

    // The upstream wheel tracks drag in item units, then decays and snaps to a whole item.
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val flingOffset = remember { Animatable(0f) }
    var isUserScrolling by remember { mutableStateOf(false) }
    var gestureGeneration by remember { mutableIntStateOf(0) }
    var itemHeightPx by remember { mutableIntStateOf(0) }
    var hasFocus by remember { mutableStateOf(false) }
    val totalOffset by remember { derivedStateOf { dragOffset + flingOffset.value } }
    val roundedOffset by remember { derivedStateOf { totalOffset.fastRoundToInt() } }

    DisposableEffect(Unit) {
        onDispose { if (isUserScrolling) currentOnScrollingChange(false) }
    }
    LaunchedEffect(range, haptics) {
        var lastHapticIndex = updatedIndex
        snapshotFlow { dsNumberPickerIndex(updatedIndex, totalOffset.fastRoundToInt(), lastIndex) }
            .collect { index ->
                if (index != lastHapticIndex) {
                    if (isUserScrolling) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    lastHapticIndex = index
                }
            }
    }
    val draggableState = rememberDraggableState { delta ->
        if (itemHeightPx > 0) {
            dragOffset = (dragOffset - delta / itemHeightPx)
                .coerceIn(-currentIndex.toFloat(), (lastIndex - currentIndex).toFloat())
        }
    }
    val choose: (Int) -> Boolean = { target ->
        val next = target.coerceIn(range)
        if (isUserScrolling || next == currentValue) false else {
            currentOnValueChange(next)
            true
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(itemHeight * 3)
            .clipToBounds()
            .semantics {
                contentDescription = label
                stateDescription = formatValue(currentValue)
                progressBarRangeInfo = ProgressBarRangeInfo(
                    currentValue.toFloat(),
                    range.first.toFloat()..range.last.toFloat(),
                    steps = (lastIndex - 1).coerceAtLeast(0),
                )
                setProgress { choose(it.fastRoundToInt()) }
            }
            .onFocusChanged { hasFocus = it.isFocused }
            .onKeyEvent { event ->
                val target = when (event.key) {
                    Key.DirectionUp, Key.NumPadDirectionUp -> currentValue - 1
                    Key.DirectionDown, Key.NumPadDirectionDown -> currentValue + 1
                    Key.MoveHome, Key.NumPadMoveHome -> range.first
                    Key.MoveEnd, Key.NumPadMoveEnd -> range.last
                    else -> return@onKeyEvent false
                }
                if (event.type == KeyEventType.KeyDown) choose(target)
                true
            }
            .focusable()
            .then(
                if (hasFocus) Modifier.border(
                    2.dp,
                    dsKeyboardFocusBorder(),
                    RoundedCornerShape(AgclioDesign.radii.sm),
                ) else Modifier,
            )
            .onSizeChanged { itemHeightPx = it.height / 3 }
            .draggable(
                orientation = Orientation.Vertical,
                state = draggableState,
                startDragImmediately = isUserScrolling,
                onDragStarted = {
                    gestureGeneration++
                    isUserScrolling = true
                    currentOnScrollingChange(true)
                    flingOffset.stop()
                    dragOffset += flingOffset.value
                    flingOffset.snapTo(0f)
                },
                onDragStopped = { velocity ->
                    val settlingGesture = gestureGeneration
                    if (itemHeightPx > 0) {
                        val currentDragOffset = dragOffset
                        dragOffset = 0f
                        flingOffset.snapTo(currentDragOffset)
                        if (!reducedMotion) {
                            flingOffset.updateBounds(-currentIndex.toFloat(), (lastIndex - currentIndex).toFloat())
                            flingOffset.animateDecay(-velocity / itemHeightPx, exponentialDecay(frictionMultiplier = 2f))
                            flingOffset.updateBounds(Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)
                            flingOffset.animateTo(
                                targetValue = flingOffset.value.fastRoundToInt().toFloat(),
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessMediumLow,
                                ),
                            )
                        }
                        val nextIndex = dsNumberPickerIndex(currentIndex, flingOffset.value.fastRoundToInt(), lastIndex)
                        flingOffset.snapTo(0f)
                        // A new drag may interrupt this settle callback while it is suspended.
                        if (settlingGesture != gestureGeneration) return@draggable
                        if (nextIndex != currentIndex) currentOnValueChange(range.first + nextIndex)
                    }
                    isUserScrolling = false
                    currentOnScrollingChange(false)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (itemHeightPx > 0) {
            val colors = MaterialTheme.colorScheme
            val roundedItemOffset = roundedOffset
            val resolvedTextStyle = textStyle.copy(fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            for (i in -2..2) {
                val itemIndex = currentIndex + i + roundedItemOffset
                if (itemIndex !in 0..lastIndex) continue
                fun distance() = i.toFloat() - (totalOffset - roundedItemOffset)
                fun normalizedDistance() = (abs(distance()) / 1.5f).coerceIn(0f, 1f)
                BasicText(
                    text = formatValue(range.first + itemIndex),
                    modifier = Modifier.clearAndSetSemantics { }.graphicsLayer {
                        val normalizedDistance = normalizedDistance()
                        alpha = (1f - normalizedDistance) * (1f - normalizedDistance * 0.5f)
                        val scale = if (reducedMotion) 1f else 1f - 0.2f * normalizedDistance
                        scaleX = scale
                        scaleY = scale
                        translationY = distance() * itemHeightPx
                    },
                    style = resolvedTextStyle,
                    color = { lerp(colors.onSurface, colors.onSurfaceVariant, normalizedDistance()) },
                    maxLines = 1,
                )
            }
        }
    }
}

internal fun dsNumberPickerIndex(currentIndex: Int, offset: Int, lastIndex: Int): Int =
    (currentIndex + offset).coerceIn(0, lastIndex)
