package com.agclio.data.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

enum class GestureOutcome {
    COMPLETED,
    INTERRUPTED,
    REJECTED,
}

/**
 * Unified Android gesture engine supporting both single-shot actions (tap, long-press, swipe)
 * and multi-phase continuous [StrokeDescription] drags (`down` -> `move` -> `up` / `cancel`)
 * that keep one virtual finger down across separate asynchronous commands.
 *
 * Main thread only.
 */
class AutomationGestureEngine(
    private val svc: AccessibilityService,
    private val overlay: AutomationOverlay? = null,
    private val holdLimitMs: Long = DEFAULT_HOLD_LIMIT_MS,
    private val displayId: Int = android.view.Display.DEFAULT_DISPLAY,
    private val boundsProvider: (() -> Rect)? = null,
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var held: ActiveTouch? = null
    @Volatile private var lastGestureId: Long = 0L
    private val cancelEpoch = AtomicLong(0L)

    internal fun allocateGestureId(): Long = nextGestureIdCounter.updateAndGet { prev ->
        maxOf(prev, lastGestureId) + 1L
    }

    private inner class ActiveTouch(val id: Long, var x: Float, var y: Float) {
        var stroke: StrokeDescription = StrokeDescription(pointPath(x, y), 0, 16, true)
        var pending: Boolean = false
        var cancelled: Boolean = false
        val expiry = Runnable { if (held === this) cancel() }

        fun send(done: (Boolean) -> Unit) {
            pending = true
            dispatchStroke(stroke) { ok ->
                pending = false
                if (!ok) clear()
                if (cancelled && ok) release {}
                done(ok && !cancelled)
            }
        }

        fun clear() {
            main.removeCallbacks(expiry)
            if (held === this) held = null
        }

        fun release(toX: Float = x, toY: Float = y, done: (Boolean) -> Unit) {
            clear()
            // Continue only the original pointer from its last endpoint; never teleport or retry as a new tap.
            val moved = toX != x || toY != y
            val path = if (moved) pointPath(x, y).apply { lineTo(toX, toY) } else pointPath(x, y)
            val duration = if (moved) 32L else 1L
            x = toX
            y = toY
            dispatchStroke(stroke.continueStroke(path, 0, duration, false), done)
        }
    }

    fun screenBounds(): Rect =
        boundsProvider?.invoke()
            ?: svc.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
            ?: Rect(0, 0, 1080, 2400)

    fun hasActiveTouch(): Boolean = held != null

    fun cancel() {
        cancelEpoch.incrementAndGet()
        runOnMain { held?.let(::cancelTouch) }
    }

    private fun cancelTouch(touch: ActiveTouch) {
        if (touch.cancelled) return
        touch.cancelled = true
        main.removeCallbacks(touch.expiry)
        if (!touch.pending) touch.release {}
    }

    fun movePointer(x: Float, y: Float, done: (Boolean) -> Unit) {
        runOnMain {
            val bounds = screenBounds()
            if (!bounds.contains(x.toInt(), y.toInt())) {
                done(false)
                return@runOnMain
            }
            overlay?.showPointer(x, y, pulse = false)
            done(true)
        }
    }

    fun tap(x: Float, y: Float, longPress: Boolean = false, done: (Boolean) -> Unit) {
        tapWithOutcome(x, y, longPress) { outcome -> done(outcome == GestureOutcome.COMPLETED) }
    }

    private fun tapWithOutcome(
        x: Float,
        y: Float,
        longPress: Boolean = false,
        doubleTap: Boolean = false,
        done: (GestureOutcome) -> Unit,
    ) {
        runOnMain {
            val epoch = cancelEpoch.get()
            val bounds = screenBounds()
            if (held != null || (longPress && doubleTap) || !bounds.contains(x.toInt(), y.toInt())) {
                done(GestureOutcome.REJECTED)
                return@runOnMain
            }
            overlay?.showPointer(x, y, pulse = true)
            // Both taps belong to one gesture on one display, with no network round-trip in between.
            val second = if (doubleTap) StrokeDescription(pointPath(x, y), 145L, 45L) else null
            dispatchStroke(StrokeDescription(pointPath(x, y), 0, if (longPress) 600L else 45L), second) { ok ->
                done(
                    when {
                        cancelEpoch.get() != epoch -> GestureOutcome.INTERRUPTED
                        ok -> GestureOutcome.COMPLETED
                        else -> GestureOutcome.REJECTED
                    }
                )
            }
        }
    }

    suspend fun tapAwait(x: Float, y: Float, longPress: Boolean = false, doubleTap: Boolean = false): GestureOutcome =
        suspendCancellableCoroutine { cont ->
            tapWithOutcome(x, y, longPress, doubleTap) { outcome ->
                if (cont.isActive) cont.resume(outcome)
            }
        }

    fun swipe(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long = 200L,
        done: (Boolean) -> Unit,
    ) {
        swipeWithOutcome(fromX, fromY, toX, toY, durationMs) { outcome ->
            done(outcome == GestureOutcome.COMPLETED)
        }
    }

    private fun swipeWithOutcome(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long = 200L,
        done: (GestureOutcome) -> Unit,
    ) {
        runOnMain {
            val bounds = screenBounds()
            if (held != null || !bounds.contains(fromX.toInt(), fromY.toInt())) {
                done(GestureOutcome.REJECTED)
                return@runOnMain
            }
            val clampedToX = toX.coerceIn(0f, (bounds.width() - 1).coerceAtLeast(0).toFloat())
            val clampedToY = toY.coerceIn(0f, (bounds.height() - 1).coerceAtLeast(0).toFloat())
            val clampedDuration = durationMs.coerceIn(16L, 60_000L)
            val epoch = cancelEpoch.get()
            overlay?.showPointer(fromX, fromY, pulse = true)
            overlay?.showPointer(clampedToX, clampedToY, pulse = false, glideMs = clampedDuration)
            val path = pointPath(fromX, fromY).apply { lineTo(clampedToX, clampedToY) }
            dispatchStroke(StrokeDescription(path, 0, clampedDuration)) { ok ->
                done(
                    when {
                        cancelEpoch.get() != epoch -> GestureOutcome.INTERRUPTED
                        ok -> GestureOutcome.COMPLETED
                        else -> GestureOutcome.REJECTED
                    }
                )
            }
        }
    }

    suspend fun swipeAwait(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long = 200L,
    ): GestureOutcome = suspendCancellableCoroutine { cont ->
        swipeWithOutcome(fromX, fromY, toX, toY, durationMs) { outcome ->
            if (cont.isActive) cont.resume(outcome)
        }
    }

    private fun dragPhaseWithOutcome(
        gestureId: Long,
        phase: String,
        x: Float,
        y: Float,
        done: (GestureOutcome) -> Unit,
    ) {
        runOnMain {
            if (phase == "cancel") {
                val touch = held
                if (touch?.id != gestureId || touch.pending || touch.cancelled) {
                    done(GestureOutcome.REJECTED)
                } else {
                    val epoch = cancelEpoch.get()
                    touch.release { released ->
                        done(when {
                            cancelEpoch.get() != epoch -> GestureOutcome.INTERRUPTED
                            released -> GestureOutcome.COMPLETED
                            else -> GestureOutcome.REJECTED
                        })
                    }
                }
                return@runOnMain
            }
            val bounds = screenBounds()
            if (!bounds.contains(x.toInt(), y.toInt())) {
                done(GestureOutcome.REJECTED)
                return@runOnMain
            }
            val touch = held
            if (touch != null && (touch.pending || touch.cancelled || gestureId != touch.id ||
                    gestureId <= 0L || (phase != "move" && phase != "up"))
            ) {
                done(GestureOutcome.REJECTED)
                return@runOnMain
            }
            if (phase == "down" && (gestureId <= lastGestureId || gestureId > MAX_GESTURE_ID)) {
                done(GestureOutcome.REJECTED)
                return@runOnMain
            }
            val epoch = cancelEpoch.get()
            fun finish(ok: Boolean) {
                done(
                    when {
                        cancelEpoch.get() != epoch -> GestureOutcome.INTERRUPTED
                        ok -> GestureOutcome.COMPLETED
                        else -> GestureOutcome.REJECTED
                    }
                )
            }
            when (phase) {
                "down" -> {
                    lastGestureId = gestureId
                    nextGestureIdCounter.updateAndGet { prev -> maxOf(prev, gestureId) }
                    overlay?.showPointer(x, y, pulse = true)
                    val next = ActiveTouch(gestureId, x, y)
                    held = next
                    main.postDelayed(next.expiry, holdLimitMs)
                    next.send(::finish)
                }
                "move" -> {
                    if (touch == null) {
                        done(GestureOutcome.REJECTED)
                        return@runOnMain
                    }
                    overlay?.showPointer(x, y, pulse = false)
                    // Android rejects zero-length continuation strokes; keep the existing pointer.
                    if (x == touch.x && y == touch.y) {
                        done(GestureOutcome.COMPLETED)
                        return@runOnMain
                    }
                    val path = pointPath(touch.x, touch.y).apply { lineTo(x, y) }
                    touch.stroke = touch.stroke.continueStroke(path, 0, 32, true)
                    touch.x = x
                    touch.y = y
                    touch.send(::finish)
                }
                "up" -> {
                    if (touch != null) {
                        overlay?.showPointer(x, y, pulse = false)
                        touch.release(toX = x, toY = y, done = ::finish)
                    } else {
                        done(GestureOutcome.REJECTED)
                    }
                }
                else -> done(GestureOutcome.REJECTED)
            }
        }
    }

    suspend fun dragPhaseAwait(
        gestureId: Long,
        phase: String,
        x: Float,
        y: Float,
    ): GestureOutcome = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            runOnMain { held?.takeIf { it.id == gestureId }?.let(::cancelTouch) }
        }
        if (cont.isActive) dragPhaseWithOutcome(gestureId, phase, x, y) { outcome ->
            if (cont.isActive) cont.resume(outcome)
        }
    }

    private fun dispatchStroke(stroke: StrokeDescription, done: (Boolean) -> Unit) =
        dispatchStroke(stroke, null, done)

    private fun dispatchStroke(stroke: StrokeDescription, second: StrokeDescription?, done: (Boolean) -> Unit) {
        val builder = GestureDescription.Builder().setDisplayId(displayId).addStroke(stroke)
        if (second != null) builder.addStroke(second)
        val gesture = builder.build()
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(description: GestureDescription?) = done(true)
            override fun onCancelled(description: GestureDescription?) = done(false)
        }
        val accepted = try {
            svc.dispatchGesture(gesture, callback, main)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Gesture dispatch failed", e)
            false
        }
        if (!accepted) done(false)
    }

    private fun pointPath(x: Float, y: Float) = Path().apply { moveTo(x, y) }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    companion object {
        private const val TAG = "AutomationGestureEngine"
        private const val MAX_GESTURE_ID = 9_007_199_254_740_991L
        // Auto ids cannot alias an earlier gesture after switching displays or recreating the engine.
        private val nextGestureIdCounter = AtomicLong(0L)
        const val DEFAULT_HOLD_LIMIT_MS = 12_000L
    }
}
