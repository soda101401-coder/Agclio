package ai.antigem.data.agent

import android.animation.ValueAnimator
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import ai.antigem.core.resources.R
import ai.antigem.core.resources.AppleChatPalette
import org.json.JSONObject

/**
 * Approved single-run live card design: 654 x 164 reference units.
 * Horizontal slots: 29 + 106 + 30 + 348 + 22 + 90 + 29.
 * Status glyph: visible outline fits 80 x 80 within the 106 x 106 slot, without a badge.
 * Android promoted layouts are OEM-owned; the width budget is conservative on that path.
 * Optional focus extras never replace the promoted notification or bypass system permission.
 */
internal class AgentLiveUpdateLayout(private val context: Context) {
    private val resources = context.resources
    private val cardWidthPx = resources.displayMetrics.widthPixels * (654f / 706f)
    private val cardWidthDp = cardWidthPx / resources.displayMetrics.density
    private val textPx = cardWidthPx * (30f / 654f) * resources.configuration.fontScale.coerceAtLeast(1f)
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = textPx }
    private val textWidth = cardWidthPx * (348f / 654f)

    // The native template also inserts the elapsed time beside the title.
    fun fitTitle(text: String): String = fit(text, textWidth - cardWidthPx * (90f / 654f), bold = true)
    fun fitText(text: String): String = fit(text, textWidth, bold = false)

    private fun fit(text: String, width: Float, bold: Boolean): String {
        paint.typeface = if (bold) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
        val singleLine = text.replace(Regex("[\\r\\n]+"), " ")
        return TextUtils.ellipsize(singleLine, paint, width.coerceAtLeast(1f), TextUtils.TruncateAt.END).toString()
    }

    fun addFocusExtras(
        notification: Notification,
        title: String,
        detail: String,
        iconRes: Int,
        accent: Int,
        lightAccent: Int,
        appleStyle: Boolean,
        startedAt: Long,
        animate: Boolean,
        openIntent: PendingIntent?
    ) {
        if (!Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) &&
            !Build.BRAND.equals("Redmi", ignoreCase = true)) return
        // Do not assume the OEM's proprietary renderer is available merely from the ROM version.
        val allowed = context.contentResolver.call(
            Uri.parse("content://miui.statusbar.notification.public"),
            "canShowFocus", null, Bundle().apply { putString("package", context.packageName) }
        )?.getBoolean("canShowFocus", false) == true
        if (!allowed || resources.configuration.fontScale > 1.15f) return

        val picKey = "miui.focus.pic_ticker"
        val light = view(title, detail, iconRes, lightAccent, appleStyle, startedAt, animate, false, openIntent)
        val dark = view(title, detail, iconRes, accent, appleStyle, startedAt, animate, true, openIntent)
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        val params = JSONObject()
            .put("ticker", title)
            .put("tickerPic", picKey)
            .put("enableFloat", true)
            .put("updatable", true)
            .put("isShowNotification", true)
            .put("islandFirstFloat", true)
            .put("param_island", JSONObject().put("islandProperty", 1))
        // Optional focus DIY transport; SystemUI can ignore it and render the native notification.
        notification.extras.putAll(Bundle().apply {
            putString("miui.focus.param.custom", params.toString())
            putString("miui.focus.ticker", title)
            putBundle("miui.focus.pics", Bundle().apply {
                putParcelable(picKey, Icon.createWithResource(context, iconRes))
            })
            putParcelable("miui.focus.rv", light)
            putParcelable("miui.focus.rvNight", dark)
            putParcelable("miui.focus.rv.island.expand", if (night) dark else light)
        })
    }

    private fun view(
        title: String, detail: String, iconRes: Int, accent: Int, appleStyle: Boolean, startedAt: Long,
        animate: Boolean, dark: Boolean, openIntent: PendingIntent?
    ): RemoteViews {
        val unit = cardWidthDp / 654f
        val moving = animate && ValueAnimator.areAnimatorsEnabled()
        val apple = AppleChatPalette.colors(dark).takeIf { appleStyle }
        val foreground = apple?.activity?.toInt() ?: if (dark) Color.WHITE else 0xFF202124.toInt()
        val secondary = apple?.secondary?.toInt() ?: if (dark) 0xFFD0D0D0.toInt() else 0xFF45464A.toInt()
        val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        return RemoteViews(context.packageName, R.layout.agent_live_update_ratio).apply {
            setViewLayoutHeight(R.id.live_ratio_root, 164 * unit, TypedValue.COMPLEX_UNIT_DIP)
            setViewLayoutHeight(R.id.live_ratio_text_gap, 22 * unit, TypedValue.COMPLEX_UNIT_DIP)
            setViewLayoutHeight(R.id.live_ratio_wave_box, 42 * unit, TypedValue.COMPLEX_UNIT_DIP)
            setViewLayoutHeight(R.id.live_ratio_motion_gap, 12 * unit, TypedValue.COMPLEX_UNIT_DIP)
            for (id in listOf(R.id.live_ratio_title, R.id.live_ratio_model, R.id.live_ratio_clock)) {
                setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, 30 * unit)
                setViewLayoutHeight(id, 36 * unit, TypedValue.COMPLEX_UNIT_DIP)
            }
            setTextViewText(R.id.live_ratio_title, fitText(title))
            setTextViewText(R.id.live_ratio_model, fitText(detail))
            setTextColor(R.id.live_ratio_title, foreground)
            setTextColor(R.id.live_ratio_model, secondary)
            setTextColor(R.id.live_ratio_clock, foreground)
            setImageViewBitmap(R.id.live_ratio_icon, statusGlyph(iconRes, accent))
            if (appleStyle) {
                setColorStateList(R.id.live_ratio_wave, "setIndeterminateTintList", ColorStateList.valueOf(secondary))
                setInt(R.id.live_ratio_wave_static, "setColorFilter", secondary)
            }
            setViewVisibility(R.id.live_ratio_wave, if (moving) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.live_ratio_wave_static, if (moving) View.GONE else View.VISIBLE)
            setChronometer(R.id.live_ratio_clock, SystemClock.elapsedRealtime() - elapsed, null, true)
            openIntent?.let { setOnClickPendingIntent(R.id.live_ratio_root, it) }
        }
    }

    private fun statusGlyph(iconRes: Int, color: Int): Bitmap {
        val size = 128
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val drawable = context.getDrawable(iconRes)?.mutate() ?: return bitmap

        // The public small-icon vectors include safe-zone padding. Measure their
        // actual painted pixels before fitting the bare glyph into the 80/106 slot.
        val sourceSize = size * 2
        val source = Bitmap.createBitmap(sourceSize, sourceSize, Bitmap.Config.ARGB_8888)
        try {
            drawable.setTint(color)
            drawable.setBounds(0, 0, sourceSize, sourceSize)
            drawable.draw(Canvas(source))
            val pixels = IntArray(sourceSize * sourceSize)
            source.getPixels(pixels, 0, sourceSize, 0, 0, sourceSize, sourceSize)
            var left = sourceSize
            var top = sourceSize
            var right = 0
            var bottom = 0
            for (y in 0 until sourceSize) for (x in 0 until sourceSize) {
                if (pixels[y * sourceSize + x] ushr 24 == 0) continue
                left = minOf(left, x)
                top = minOf(top, y)
                right = maxOf(right, x + 1)
                bottom = maxOf(bottom, y + 1)
            }
            if (left >= right || top >= bottom) return bitmap

            val bounds = Rect(left, top, right, bottom)
            val scale = size * (80f / 106f) / maxOf(bounds.width(), bounds.height())
            val width = bounds.width() * scale
            val height = bounds.height() * scale
            val destination = RectF(
                (size - width) / 2f, (size - height) / 2f,
                (size + width) / 2f, (size + height) / 2f
            )
            Canvas(bitmap).drawBitmap(source, bounds, destination,
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            return bitmap
        } finally {
            source.recycle()
        }
    }
}
