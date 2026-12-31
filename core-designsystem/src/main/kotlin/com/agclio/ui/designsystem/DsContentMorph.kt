package com.agclio.ui.designsystem

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import kotlinx.coroutines.delay
import kotlin.math.hypot

/** Transition preset for [DsMorphingContent] and [DsSegmentedContent]. */
enum class DsMorphSwapStyle {
    /** Default horizontal slide + fade morph ([AppMotion.Transitions.morphSwap]). */
    SLIDE_MORPH,
    /** Center-focused scale (`0.92f -> 1f`) + short upward float ([AppMotion.Transitions.scaleMorphSwap]). */
    SCALE_MORPH,
}

/** Outgoing visuals remain until the exit ends, but no longer receive user actions. */
@Composable
internal fun DsMorphContentInteraction(active: Boolean, content: @Composable () -> Unit) {
    Box(
        modifier = if (active) Modifier else Modifier
            .focusProperties { canFocus = false }
            .semantics { hideFromAccessibility() }
            .onPreviewKeyEvent { true }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            },
    ) { content() }
}

/** Only the bounded leading grid chunk participates; later cells are static. */
internal fun radialGridDelay(index: Int, columns: Int, totalCount: Int): Int? {
    val count = totalCount.coerceAtMost(16)
    if (columns <= 0 || index !in 0 until count) return null
    val actualColumns = columns.coerceAtMost(count)
    val rows = (count + actualColumns - 1) / actualColumns
    val row = index / actualColumns
    val col = index % actualColumns
    val dist = hypot((row - (rows - 1) / 2.0), (col - (actualColumns - 1) / 2.0))
    return (dist * AppMotion.Durations.RADIAL_RING_STEP_MS).toInt()
        .coerceIn(0, AppMotion.Durations.RADIAL_MAX_STAGGER_MS)
}

/** Center-outward entrance; only an initial, bounded chunk animates. */
fun Modifier.dsRadialGridEnter(
    index: Int,
    columns: Int,
    totalCount: Int,
    waveKey: Any? = Unit,
    enabled: Boolean = true,
): Modifier = composed {
    val reducedMotion = AgclioDesign.reducedMotion
    val delayMs = radialGridDelay(index, columns, totalCount)
    if (!enabled || reducedMotion || delayMs == null) return@composed this
    val progress = remember(waveKey) { Animatable(0f) }
    LaunchedEffect(waveKey) {
        if (delayMs > 0) delay(delayMs.toLong())
        progress.animateTo(1f, animationSpec = AppMotion.Springs.radialCellReveal())
    }
    this.graphicsLayer {
        val p = progress.value.coerceIn(0f, 1f)
        alpha = (p * 1.45f).coerceIn(0f, 1f)
        val scale = 0.62f + 0.38f * p
        scaleX = scale
        scaleY = scale
    }
}
