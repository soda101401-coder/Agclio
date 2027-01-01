package com.agclio.data.automation

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Non-blocking visual feedback overlay for Android Automation (MCP + live vision drivers).
 *
 * Uses [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] (no extra overlay permission
 * needed) with [View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS] so visual indicators
 * never pollute the accessibility tree. Animations never block gesture delivery.
 */
class AutomationOverlay(private val svc: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private val wm: WindowManager? get() = svc.getSystemService(WindowManager::class.java)
    private var view: OverlayCanvasView? = null
    private var attached = false

    private var guiding = false
    private val guideTimeout = Runnable { clearGuidance() }

    // ui-native: the accessibility overlay shares the existing touch-transparent pointer canvas.
    internal fun guide(action: String, points: IntArray, w: Int, h: Int, color: String, label: String): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val canvas = ensureAttached() ?: return false
        when (action) {
            "announce" -> canvas.showAnnouncement(label, DEFAULT_ANNOUNCE_MS)
            "pointer" -> canvas.movePointer(points[0].toFloat(), points[1].toFloat(), false, 110L)
            "label" -> canvas.addInk(points, w, h, color, 40f, label)
            else -> canvas.addInk(points, w, h, color, 6f, null)
        }
        guiding = true
        main.removeCallbacks(guideTimeout)
        main.postDelayed(guideTimeout, 8_000L)
        return true
    }

    internal fun clearGuidance(): Unit = runOnMain {
        if (!guiding) return@runOnMain
        guiding = false
        main.removeCallbacks(guideTimeout)
        view?.clearGuidance()
    }

    fun showPointer(x: Float, y: Float, pulse: Boolean = false, glideMs: Long = 110L) {
        runOnMain {
            val canvas = ensureAttached() ?: return@runOnMain
            canvas.movePointer(x, y, pulse, glideMs)
        }
    }

    fun announce(text: String, durationMs: Long = DEFAULT_ANNOUNCE_MS) {
        if (text.isBlank()) return
        runOnMain {
            val canvas = ensureAttached() ?: return@runOnMain
            canvas.showAnnouncement(text.trim(), durationMs)
        }
    }

    fun drawInk(
        xy: IntArray,
        pictureWidth: Int,
        pictureHeight: Int,
        colorName: String,
        size: Float,
        text: String? = null,
    ): Boolean {
        if (pictureWidth <= 0 || pictureHeight <= 0 || xy.size < 2 || xy.size % 2 != 0) return false
        runOnMain {
            val canvas = ensureAttached() ?: return@runOnMain
            canvas.addInk(xy, pictureWidth, pictureHeight, colorName, size, text)
        }
        return true
    }

    fun clearInk() {
        runOnMain { view?.clearInk() }
    }

    fun hidePointer() {
        runOnMain { view?.hidePointer() }
    }

    fun close() {
        runOnMain {
            clearGuidance()
            val current = view ?: return@runOnMain
            view = null
            if (attached) {
                attached = false
                runCatching { wm?.removeViewImmediate(current) }
            }
        }
    }

    private fun ensureAttached(): OverlayCanvasView? {
        view?.let { if (attached) return it }
        val manager = wm ?: return null
        val created = OverlayCanvasView(svc)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return runCatching {
            manager.addView(created, params)
            view = created
            attached = true
            created
        }.getOrNull()
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private class OverlayCanvasView(context: Context) : View(context) {
        private val d = resources.displayMetrics.density
        private val interpolator = DecelerateInterpolator()
        private val pointerFade = Runnable {
            pointerVisible = false
            invalidate()
        }
        private val bubbleFade = Runnable {
            announcement = null
            invalidate()
        }

        private var pointerVisible = false
        private var startX = 0f
        private var startY = 0f
        private var targetX = 0f
        private var targetY = 0f
        private var moveStartMs = 0L
        private var moveDurationMs = 1L

        private var pulseStartMs = 0L
        private var pulseX = 0f
        private var pulseY = 0f

        private var announcement: String? = null
        private val inkDrawables = mutableListOf<(Canvas) -> Unit>()

        private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0A84FF.toInt()
            style = Paint.Style.FILL
        }
        private val cursorStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * d
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0A84FF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * d
        }
        private val bubbleBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6141820.toInt()
            style = Paint.Style.FILL
        }
        private val bubbleBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x44FFFFFF
            style = Paint.Style.STROKE
            strokeWidth = 1f * d
        }
        private val bubbleText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13.5f * d
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        fun movePointer(x: Float, y: Float, pulse: Boolean, glideMs: Long) {
            val now = SystemClock.uptimeMillis()
            val (curX, curY) = currentPointer(now)
            startX = if (pointerVisible) curX else x
            startY = if (pointerVisible) curY else y
            targetX = x
            targetY = y
            moveStartMs = now
            moveDurationMs = glideMs.coerceAtLeast(1L)
            pointerVisible = true
            if (pulse) {
                pulseStartMs = now
                pulseX = x
                pulseY = y
            }
            removeCallbacks(pointerFade)
            postDelayed(pointerFade, POINTER_IDLE_HIDE_MS)
            invalidate()
        }

        fun hidePointer() {
            removeCallbacks(pointerFade)
            pointerVisible = false
            invalidate()
        }

        fun showAnnouncement(text: String, durationMs: Long) {
            announcement = text
            removeCallbacks(bubbleFade)
            postDelayed(bubbleFade, durationMs.coerceIn(1000L, 12_000L))
            invalidate()
        }

        fun clearGuidance() {
            removeCallbacks(bubbleFade)
            announcement = null
            hidePointer()
            clearInk()
        }

        fun clearInk() {
            if (inkDrawables.isEmpty()) return
            inkDrawables.clear()
            invalidate()
        }

        fun addInk(
            xy: IntArray,
            pictureWidth: Int,
            pictureHeight: Int,
            colorName: String,
            size: Float,
            text: String?,
        ) {
            val w = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            val h = height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
            val pixels = FloatArray(xy.size) { index ->
                val horizontal = index % 2 == 0
                val bound = if (horizontal) pictureWidth else pictureHeight
                xy[index].coerceIn(0, bound - 1).toFloat() / bound * (if (horizontal) w else h)
            }
            val tint = parseInkColor(colorName)
            val thickness = size.coerceIn(1f, 64f) * w / pictureWidth
            if (text.isNullOrBlank()) {
                val path = Path().apply {
                    moveTo(pixels[0], pixels[1])
                    for (i in 2 until pixels.size step 2) lineTo(pixels[i], pixels[i + 1])
                }
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                    style = Paint.Style.STROKE
                    color = tint
                    strokeWidth = thickness
                }
                val rim = Paint(paint).apply {
                    color = if (Color.luminance(tint) > 0.55f) 0x99000000.toInt() else 0xCAFFFFFF.toInt()
                    strokeWidth = thickness + 1.5f * d
                }
                inkDrawables += { canvas ->
                    if (pixels.size == 2) {
                        canvas.drawPoint(pixels[0], pixels[1], rim)
                        canvas.drawPoint(pixels[0], pixels[1], paint)
                    } else {
                        canvas.drawPath(path, rim)
                        canvas.drawPath(path, paint)
                    }
                }
            } else {
                val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = thickness.coerceIn(14f * d, 28f * d)
                    color = tint
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                }
                val padX = (10f * d).roundToInt()
                val padY = (6f * d).roundToInt()
                val maxW = (w - 4 * padX).coerceAtLeast(1)
                val wrap = ceil(Layout.getDesiredWidth(text, tp)).toInt().coerceIn(1, maxW)
                val layout = StaticLayout.Builder.obtain(text, 0, text.length, tp, wrap)
                    .setIncludePad(false)
                    .setMaxLines(6)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build()
                val boxW = wrap + 2 * padX
                val boxH = layout.height + 2 * padY
                val left = (pixels[0] - padX).coerceIn(padX.toFloat(), (w - boxW - padX).coerceAtLeast(padX).toFloat())
                val top = (pixels[1] - padY).coerceIn(44f * d, (h - boxH - padY).toFloat().coerceAtLeast(44f * d))
                val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = if (Color.luminance(tint) < 0.18f) 0xF2FFFFFF.toInt() else 0xDE141820.toInt()
                }
                inkDrawables += { canvas ->
                    val rect = RectF(left, top, left + boxW, top + boxH)
                    canvas.drawRoundRect(rect, 10f * d, 10f * d, bg)
                    canvas.save()
                    canvas.translate(left + padX, top + padY)
                    layout.draw(canvas)
                    canvas.restore()
                }
            }
            if (inkDrawables.size > MAX_INK_MARKS) {
                inkDrawables.removeAt(0)
            }
            invalidate()
        }

        private fun currentPointer(now: Long): Pair<Float, Float> {
            val t = ((now - moveStartMs).toFloat() / moveDurationMs).coerceIn(0f, 1f)
            val eased = interpolator.getInterpolation(t)
            return (startX + (targetX - startX) * eased) to (startY + (targetY - startY) * eased)
        }

        override fun onDraw(canvas: Canvas) {
            val now = SystemClock.uptimeMillis()
            var animating = false

            // 1. Ink annotations
            for (draw in inkDrawables) draw(canvas)

            // 2. Click ripple pulse
            val pulseAge = now - pulseStartMs
            if (pulseStartMs > 0L && pulseAge in 0L..RIPPLE_MS) {
                val p = pulseAge.toFloat() / RIPPLE_MS
                ripplePaint.alpha = ((1f - p) * 220f).roundToInt().coerceIn(0, 255)
                canvas.drawCircle(pulseX, pulseY, (8f + 26f * p) * d, ripplePaint)
                animating = true
            }

            // 3. Pointer cursor
            if (pointerVisible) {
                val (cx, cy) = currentPointer(now)
                if (now - moveStartMs < moveDurationMs) animating = true
                canvas.drawCircle(cx, cy, 8.5f * d, cursorFill)
                canvas.drawCircle(cx, cy, 8.5f * d, cursorStroke)
            }

            // 4. Floating announcement bubble (anchored near top-center to stay out of touch path)
            announcement?.let { msg ->
                val padX = (14f * d).roundToInt()
                val padY = (8f * d).roundToInt()
                val maxW = (width - (40f * d).roundToInt()).coerceAtLeast(1)
                val wrap = ceil(Layout.getDesiredWidth(msg, bubbleText)).toInt().coerceIn(1, maxW)
                val layout = StaticLayout.Builder.obtain(msg, 0, msg.length, bubbleText, wrap)
                    .setIncludePad(false)
                    .setMaxLines(3)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build()
                val boxW = wrap + 2 * padX
                val boxH = layout.height + 2 * padY
                val left = ((width - boxW) / 2f).coerceAtLeast(12f * d)
                val top = 52f * d
                val rect = RectF(left, top, left + boxW, top + boxH)
                canvas.drawRoundRect(rect, 14f * d, 14f * d, bubbleBg)
                canvas.drawRoundRect(rect, 14f * d, 14f * d, bubbleBorder)
                canvas.save()
                canvas.translate(left + padX, top + padY)
                layout.draw(canvas)
                canvas.restore()
            }

            if (animating) postInvalidateOnAnimation()
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(pointerFade)
            removeCallbacks(bubbleFade)
            super.onDetachedFromWindow()
        }
    }

    companion object {
        private const val POINTER_IDLE_HIDE_MS = 2_800L
        private const val RIPPLE_MS = 340L
        private const val DEFAULT_ANNOUNCE_MS = 4_200L
        private const val MAX_INK_MARKS = 48

        private fun parseInkColor(name: String): Int = when (name.lowercase()) {
            "red" -> 0xFFFF383C.toInt()
            "orange" -> 0xFFFF8D28.toInt()
            "yellow" -> 0xFFFFCC00.toInt()
            "green" -> 0xFF34C759.toInt()
            "cyan" -> 0xFF00C0E8.toInt()
            "blue", "accent" -> 0xFF0088FF.toInt()
            "purple" -> 0xFFCB30E0.toInt()
            "pink" -> 0xFFFF2D55.toInt()
            "white" -> Color.WHITE
            "black" -> Color.BLACK
            "gray", "grey" -> 0xFF8E8E93.toInt()
            else -> runCatching { Color.parseColor(name) or Color.BLACK }.getOrDefault(0xFF0088FF.toInt())
        }
    }
}
