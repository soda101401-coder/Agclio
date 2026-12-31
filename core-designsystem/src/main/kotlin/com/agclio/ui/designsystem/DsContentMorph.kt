package com.agclio.ui.designsystem

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.SideEffect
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

/** Screen-owned admission ledger, not persisted between overlays or rooms.
 * Mark a category when it is shown, not when an arbitrary cell finishes.
 */
@Stable
class DsRadialWaveTracker internal constructor(private val nowNanos: () -> Long = System::nanoTime) {
    private data class Wave(val started: Long, val cells: MutableSet<Int> = mutableSetOf())
    private val waves = mutableMapOf<Any?, Wave>()

    internal fun hasViewed(waveKey: Any?): Boolean = waveKey in waves

    internal fun markViewed(waveKey: Any?) {
        waves.getOrPut(waveKey) { Wave(nowNanos()) }
    }

    internal fun canAdmitCell(waveKey: Any?, index: Int): Boolean {
        val wave = waves[waveKey] ?: return true
        val elapsedMs = (nowNanos() - wave.started) / 1_000_000L
        return index !in wave.cells && elapsedMs <= AppMotion.Durations.RADIAL_MAX_STAGGER_MS + 260L
    }

    internal fun markCellViewed(waveKey: Any?, index: Int) {
        markViewed(waveKey)
        waves.getValue(waveKey).cells.add(index)
    }
}

@Composable
fun rememberDsRadialWaveTracker(): DsRadialWaveTracker = remember { DsRadialWaveTracker() }

/** A real nonempty category visit commits once; a cancelled/quickly left
 * animation does not grant a replay, and reduced motion also counts as seen.
 */
@Composable
fun rememberDsRadialWaveEnabled(
    tracker: DsRadialWaveTracker,
    waveKey: Any?,
    hasContent: Boolean,
): Boolean {
    val firstVisit = remember(tracker, waveKey, hasContent) { hasContent && !tracker.hasViewed(waveKey) }
    if (hasContent) SideEffect { tracker.markViewed(waveKey) }
    return firstVisit
}

/**
 * Center-outward entrance; only an initial, bounded chunk animates.
 *
 * Pass [tracker] (`rememberDsRadialWaveTracker()`) so switching back to an already-seen
 * category/tab on the same screen or scrolling back up never replays the wave.
 */
fun Modifier.dsRadialGridEnter(
    index: Int,
    columns: Int,
    totalCount: Int,
    waveKey: Any? = Unit,
    enabled: Boolean = true,
    tracker: DsRadialWaveTracker? = null,
): Modifier = composed {
    val reducedMotion = AgclioDesign.reducedMotion
    val delayMs = radialGridDelay(index, columns, totalCount)
    val admitted = remember(waveKey, tracker, index, enabled) {
        enabled && !reducedMotion && delayMs != null && tracker?.canAdmitCell(waveKey, index) != false
    }
    if (enabled && delayMs != null) SideEffect { tracker?.markCellViewed(waveKey, index) }
    if (!admitted || delayMs == null) return@composed this
    val progress = remember(waveKey) { Animatable(0f) }
    LaunchedEffect(waveKey, reducedMotion) {
        if (reducedMotion) {
            progress.snapTo(1f)
        } else if (progress.value < 1f) {
            if (delayMs > 0 && progress.value == 0f) delay(delayMs.toLong())
            progress.animateTo(1f, animationSpec = AppMotion.Springs.radialCellReveal())
        }
    }
    this.graphicsLayer {
        val p = progress.value.coerceIn(0f, 1f)
        alpha = (p * 1.45f).coerceIn(0f, 1f)
        val scale = 0.62f + 0.38f * p
        scaleX = scale
        scaleY = scale
    }
}
