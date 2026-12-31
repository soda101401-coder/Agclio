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
) {
    private val main = Handler(Looper.getMainLooper())
    private var held: ActiveTouch? = null
    private var lastGestureId: Long = 0L
    private val cancelEpoch = AtomicLong(0L)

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

        fun release(done: (Boolean) -> Unit) {
            clear()
            // Continue only the original pointer; never retry a failed release as a new tap.
            dispatchStroke(stroke.continueStroke(pointPath(x, y), 0, 1, false), done)
        }
    }

    fun screenBounds(): Rect =
        svc.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
            ?: Rect(0, 0, 1080, 2400)

    fun hasActiveTouch(): Boolean = held != null

    fun cancel(gestureId: Long? = null) {
        if (gestureId == null) {
            cancelEpoch.incrementAndGet()
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { cancelOnMain(gestureId) }
            return
        }
        cancelOnMain(gestureId)
    }

    private fun cancelOnMain(gestureId: Long?) {
        if (gestureId != null) {
            if (gestureId < lastGestureId) return
            lastGestureId = gestureId
        }
        val touch = held ?: return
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
        done: (GestureOutcome) -> Unit,
    ) {
        runOnMain {
            val epoch = cancelEpoch.get()
            val bounds = screenBounds()
            if (held != null || !bounds.contains(x.toInt(), y.toInt())) {
                done(GestureOutcome.REJECTED)
                return@runOnMain
            }
            overlay?.showPointer(x, y, pulse = true)
            dispatchStroke(StrokeDescription(pointPath(x, y), 0, if (longPress) 600L else 45L)) { ok ->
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

    suspend fun tapAwait(x: Float, y: Float, longPress: Boolean = false): GestureOutcome =
        suspendCancellableCoroutine { cont ->
            tapWithOutcome(x, y, longPress) { outcome ->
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

    fun dragPhase(
        gestureId: Long,
        phase: String,
        x: Float,
        y: Float,
        done: (Boolean) -> Unit,
    ) {
        runOnMain {
            if (phase == "cancel") {
                cancel(gestureId.takeIf { it > 0L })
                done(true)
                return@runOnMain
            }
            val bounds = screenBounds()
            if (!bounds.contains(x.toInt(), y.toInt())) {
                done(false)
                return@runOnMain
            }
            val touch = held
            if (touch != null && (touch.pending || touch.cancelled || gestureId != touch.id ||
                    gestureId <= 0L || (phase != "move" && phase != "up"))
            ) {
                done(false)
                return@runOnMain
            }
            if (phase == "down" && gestureId <= lastGestureId) {
                done(false)
                return@runOnMain
            }
            overlay?.showPointer(x, y, pulse = phase == "down")
            when (phase) {
                "down" -> {
                    lastGestureId = gestureId
                    val next = ActiveTouch(gestureId, x, y)
                    held = next
                    main.postDelayed(next.expiry, holdLimitMs)
                    next.send(done)
                }
                "move" -> {
                    if (touch == null) {
                        done(false)
                        return@runOnMain
                    }
                    // Android rejects zero-length continuation strokes; keep the existing pointer.
                    if (x == touch.x && y == touch.y) {
                        done(true)
                        return@runOnMain
                    }
                    val path = pointPath(touch.x, touch.y).apply { lineTo(x, y) }
                    touch.stroke = touch.stroke.continueStroke(path, 0, 32, true)
                    touch.x = x
                    touch.y = y
                    touch.send(done)
                }
                "up" -> {
                    if (touch != null) {
                        if (x != touch.x || y != touch.y) {
                            touch.x = x
                            touch.y = y
                        }
                        touch.release(done)
                    } else {
                        done(false)
                    }
                }
                else -> done(false)
            }
        }
    }

    private fun dispatchStroke(stroke: StrokeDescription, done: (Boolean) -> Unit) {
        val gesture = GestureDescription.Builder().setDisplayId(android.view.Display.DEFAULT_DISPLAY).addStroke(stroke).build()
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
        const val DEFAULT_HOLD_LIMIT_MS = 12_000L
    }
}
