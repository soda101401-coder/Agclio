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
import android.util.Log

private val LIVE_UPDATE_NEWLINE_REGEX = Regex("[\\r\\n]+")

/**
 * Approved single-run live card design: 654 x 164 reference units.
 * Horizontal slots: 29 + 106 + 30 + 348 + 22 + 90 + 29.
 * Uses a transparent root so HyperOS 4 SystemUI's native liquid-glass container shines through.
 * Left slot renders two-tone living semantic icons while active and crisp static semantic glyphs
 * on attention/terminal states; right slot stacks the harmonized motion wave (or compact status
 * tag when paused/finished) symmetrically above the tabular chronometer.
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
        val singleLine = text.replace(LIVE_UPDATE_NEWLINE_REGEX, " ")
        return TextUtils.ellipsize(singleLine, paint, width.coerceAtLeast(1f), TextUtils.TruncateAt.END).toString()
    }

    enum class FocusMode { NOT_XIAOMI, DENIED, UNAVAILABLE, STANDARD, CUSTOM }

    data class FocusPresentation(
        val mode: FocusMode,
        val night: Boolean,
        val animatorsEnabled: Boolean,
        val cardWidthDp: Float,
        val fontScale: Float,
        val usedShizukuBypass: Boolean = false
    ) {
        val allowed get() = mode == FocusMode.STANDARD || mode == FocusMode.CUSTOM
    }

    fun focusPresentation(shizukuBypassAvailable: Boolean = false): FocusPresentation {
        val config = resources.configuration
        val xiaomi = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
            Build.BRAND.equals("Redmi", ignoreCase = true)
        var usedShizukuBypass = false
        val mode = if (!xiaomi) FocusMode.NOT_XIAOMI else {
            val allowed = runCatching {
                context.contentResolver.call(
                    Uri.parse("content://miui.statusbar.notification.public"),
                    "canShowFocus", null, Bundle().apply { putString("package", context.packageName) }
                )?.getBoolean("canShowFocus", false)
            }.getOrNull()
            when (allowed) {
                null -> FocusMode.UNAVAILABLE
                false -> if (shizukuBypassAvailable) {
                    usedShizukuBypass = true
                    if (config.fontScale > 1.35f) FocusMode.STANDARD else FocusMode.CUSTOM
                } else {
                    FocusMode.DENIED
                }
                true -> if (config.fontScale > 1.35f) FocusMode.STANDARD else FocusMode.CUSTOM
            }
        }
        return FocusPresentation(
            mode,
            config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES,
            mode == FocusMode.CUSTOM && ValueAnimator.areAnimatorsEnabled(),
            cardWidthDp, config.fontScale, usedShizukuBypass
        )
    }

    /**
     * Attach the standard payload first. A local DIY construction failure leaves
     * the standard focus template intact and permits retry on the next state event.
     * SystemUI still decides whether it accepts either payload.
     */
    fun addFocusExtras(
        notification: Notification,
        presentation: FocusPresentation,
        title: String,
        detail: String,
        chip: String,
        iconRes: Int,
        accent: Int,
        lightAccent: Int,
        appleStyle: Boolean,
        startedAt: Long,
        animate: Boolean,
        firstPost: Boolean,
        openIntent: PendingIntent?,
        statusTag: String? = null,
        statusTagColor: Int = accent,
        frozenChronometer: Boolean = false
    ): Boolean {
        if (!presentation.allowed) return true

        val now = System.currentTimeMillis()
        val params = AgentLiveUpdateFocusParams.create(
            if (presentation.mode == FocusMode.CUSTOM) fitText(title) else title,
            if (presentation.mode == FocusMode.CUSTOM) fitText(detail) else detail,
            chip, startedAt, now, firstPost, frozenChronometer = frozenChronometer
        )
        val lightGlyph = statusGlyph(iconRes, lightAccent)
        val darkGlyph = statusGlyph(iconRes, accent)
        notification.extras.putAll(Bundle().apply {
            putString(AgentLiveUpdateFocusParams.STANDARD_KEY, params.standard)
            putString("miui.focus.ticker", title)
            putBundle("miui.focus.pics", Bundle().apply {
                putParcelable(AgentLiveUpdateFocusParams.LIGHT_PIC, Icon.createWithBitmap(lightGlyph))
                putParcelable(AgentLiveUpdateFocusParams.DARK_PIC, Icon.createWithBitmap(darkGlyph))
            })
        })
        if (presentation.mode != FocusMode.CUSTOM) return true

        return runCatching {
            val moving = animate && presentation.animatorsEnabled
            val card = view(
                title = title,
                detail = detail,
                iconRes = iconRes,
                glyph = darkGlyph,
                accent = accent,
                appleStyle = appleStyle,
                startedAt = startedAt,
                moving = moving,
                openIntent = openIntent,
                statusTag = statusTag,
                statusTagColor = statusTagColor,
                frozenChronometer = frozenChronometer
            )
            notification.extras.putAll(Bundle().apply {
                putString(AgentLiveUpdateFocusParams.CUSTOM_KEY, params.custom)
                putParcelable("miui.focus.rv", card)
                putParcelable("miui.focus.rvNight", card)
                putParcelable("miui.focus.rv.island.expand", card)
            })
            true
        }.onFailure { Log.w("AgentLiveUpdate", "Focus DIY construction failed; standard payload retained", it) }
            .getOrDefault(false)
    }

    private fun livingIconAnimViewId(iconRes: Int): Int? = when (iconRes) {
        R.drawable.ic_live_update_working -> R.id.live_ratio_icon_anim_cmd
        R.drawable.ic_live_update_thinking -> R.id.live_ratio_icon_anim_thinking
        R.drawable.ic_live_update_editing -> R.id.live_ratio_icon_anim_editing
        R.drawable.ic_live_update_search -> R.id.live_ratio_icon_anim_search
        else -> null
    }

    private fun view(
        title: String,
        detail: String,
        iconRes: Int,
        glyph: Bitmap,
        accent: Int,
        appleStyle: Boolean,
        startedAt: Long,
        moving: Boolean,
        openIntent: PendingIntent?,
        statusTag: String?,
        statusTagColor: Int,
        frozenChronometer: Boolean
    ): RemoteViews {
        val unit = cardWidthDp / 654f
        val apple = AppleChatPalette.colors(dark = true).takeIf { appleStyle }
        val foreground = apple?.activity?.toInt() ?: Color.WHITE
        val secondary = apple?.secondary?.toInt() ?: 0xB8FFFFFF.toInt()
        val waveTint = if (appleStyle) secondary else accent
        val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        val activeAnimIconId = if (moving) livingIconAnimViewId(iconRes) else null
        val allAnimIconIds = listOf(
            R.id.live_ratio_icon_anim_cmd,
            R.id.live_ratio_icon_anim_thinking,
            R.id.live_ratio_icon_anim_editing,
            R.id.live_ratio_icon_anim_search
        )
        val showStatusTag = !moving && !statusTag.isNullOrBlank()

        return RemoteViews(context.packageName, R.layout.agent_live_update_ratio).apply {
            // Transparent root lets HyperOS 4's native frosted liquid-glass shell & specular rim shine through.
            setInt(R.id.live_ratio_root, "setBackgroundColor", Color.TRANSPARENT)
            setViewLayoutHeight(R.id.live_ratio_root, 164 * unit, TypedValue.COMPLEX_UNIT_DIP)
            setViewLayoutHeight(R.id.live_ratio_text_gap, 22 * unit, TypedValue.COMPLEX_UNIT_DIP)
            setViewLayoutHeight(R.id.live_ratio_wave_box, 42 * unit, TypedValue.COMPLEX_UNIT_DIP)
            setViewLayoutHeight(R.id.live_ratio_motion_gap, 12 * unit, TypedValue.COMPLEX_UNIT_DIP)
            for (id in listOf(R.id.live_ratio_title, R.id.live_ratio_model, R.id.live_ratio_clock)) {
                setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, 30 * unit)
                setViewLayoutHeight(id, 36 * unit, TypedValue.COMPLEX_UNIT_DIP)
            }
            setTextViewTextSize(R.id.live_ratio_status_tag, TypedValue.COMPLEX_UNIT_SP, 23 * unit)
            setTextViewText(R.id.live_ratio_title, fitText(title))
            setTextViewText(R.id.live_ratio_model, fitText(detail))
            setTextColor(R.id.live_ratio_title, foreground)
            setTextColor(R.id.live_ratio_model, secondary)
            setTextColor(R.id.live_ratio_clock, foreground)

            // Left slot: living two-tone animated icon when active, static semantic glyph otherwise.
            setImageViewBitmap(R.id.live_ratio_icon, glyph)
            setViewVisibility(R.id.live_ratio_icon, if (activeAnimIconId == null) View.VISIBLE else View.GONE)
            for (animId in allAnimIconIds) {
                setViewVisibility(animId, if (animId == activeAnimIconId) View.VISIBLE else View.GONE)
            }

            // Right top slot: harmonized motion wave while active, compact status tag when paused/finished.
            setColorStateList(R.id.live_ratio_wave, "setIndeterminateTintList", ColorStateList.valueOf(waveTint))
            setInt(R.id.live_ratio_wave_static, "setColorFilter", waveTint)
            setViewVisibility(R.id.live_ratio_wave, if (moving) View.VISIBLE else View.GONE)
            setViewVisibility(
                R.id.live_ratio_wave_static,
                if (!moving && !showStatusTag) View.VISIBLE else View.GONE
            )
            if (showStatusTag) {
                setTextViewText(R.id.live_ratio_status_tag, statusTag)
                setTextColor(R.id.live_ratio_status_tag, statusTagColor)
                setViewVisibility(R.id.live_ratio_status_tag, View.VISIBLE)
            } else {
                setViewVisibility(R.id.live_ratio_status_tag, View.GONE)
            }

            setChronometer(
                R.id.live_ratio_clock,
                SystemClock.elapsedRealtime() - elapsed,
                null,
                !frozenChronometer
            )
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

    /** Crisp rounded-square status badge for native Live Updates (avoids MediaStyle gradient cards). */
    fun brandLargeIcon(iconRes: Int, accent: Int): Bitmap {
        val size = 128
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF1A1E29.toInt()
        }
        val radius = size * 0.26f
        canvas.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), radius, radius, bgPaint)
        val glyph = statusGlyph(iconRes, accent)
        try {
            val inset = size * 0.14f
            canvas.drawBitmap(
                glyph,
                null,
                RectF(inset, inset, size - inset, size - inset),
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            )
        } finally {
            glyph.recycle()
        }
        return bitmap
    }
}
