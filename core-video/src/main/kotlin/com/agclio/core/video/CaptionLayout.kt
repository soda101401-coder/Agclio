package com.agclio.core.video

import android.graphics.Typeface
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class CaptionBackgroundStyle {
    @SerialName("none")
    NONE,

    @SerialName("gradient_fade")
    GRADIENT_FADE,

    @SerialName("per_line")
    PER_LINE,

    @SerialName("block")
    BLOCK,
}

@Serializable
data class CaptionBackground(
    val style: CaptionBackgroundStyle = CaptionBackgroundStyle.NONE,
    val color: String = "#000000",
    val alpha: Float = 0.72f,
    val roundRadius: Float = 0.25f,
    val padding: Float = 0.35f,
)

@Serializable
data class CaptionStyleConfig(
    val textColor: String = "#FFFFFF",
    val outline: Boolean = true,
    val outlineColor: String = "#0C0C0E",
    val outlineWidth: Float = 0.35f,
    val softFadeMs: Int = 120,
    val background: CaptionBackground? = null,
    val layout: CaptionLayout? = null,
    val wordHighlight: Boolean = false,
    val highlightColor: String = "#FFD166",
    val wordPop: Boolean = false,
)

@Serializable
enum class LayoutPreset {
    @SerialName("portrait") PORTRAIT,
    @SerialName("split") SPLIT,
    @SerialName("landscape") LANDSCAPE,
}

@Serializable
enum class TextFace(val nativeStyle: Int) {
    @SerialName("regular") REGULAR(Typeface.NORMAL),
    @SerialName("bold") BOLD(Typeface.BOLD),
    @SerialName("italic") ITALIC(Typeface.ITALIC),
    @SerialName("bold_italic") BOLD_ITALIC(Typeface.BOLD_ITALIC),
}

/** Coordinates from top left. Size is in pixels per 1080 pixels of the short edge. */
@Serializable
data class TextPlacement(val x: Float, val y: Float, val size: Float, val style: TextFace) {
    fun pixels(width: Int, height: Int) = size * minOf(width, height) / 1080f
    fun widthFraction(wide: Boolean) = minOf(if (wide) 0.7f else 0.8f, 2f * minOf(x, 1f - x))
}

@Serializable
data class CaptionLayout(
    val preset: LayoutPreset,
    val caption: TextPlacement,
    val title: TextPlacement,
    val showTitle: Boolean,
    val locked: Boolean,
) {
    val wide get() = preset == LayoutPreset.LANDSCAPE
    val aspect get() = if (wide) AspectRatio.LANDSCAPE_16X9 else AspectRatio.PORTRAIT_9X16

    companion object {
        fun initial(preset: LayoutPreset): CaptionLayout {
            val y = when (preset) {
                LayoutPreset.PORTRAIT -> 0.5f + 575f / 1920f
                LayoutPreset.SPLIT -> 0.5f
                LayoutPreset.LANDSCAPE -> 0.94f // bottom edge
            }
            return CaptionLayout(
                preset, TextPlacement(0.5f, y, 56f, TextFace.BOLD),
                TextPlacement(0.5f, 0.17f, 68f, TextFace.BOLD), true, false,
            )
        }
    }
}

@Serializable
data class TypographyTemplate(
    val style: CaptionStyleConfig,
    val fontId: String?,
    val applyFontToTitles: Boolean,
    val preset: CaptionPreset,
) {
    fun encode() = Json.encodeToString(serializer(), this)

    fun patch(version: Int) = EditPatch(
        expectedVersion = version,
        aspectRatio = style.layout?.aspect,
        captionPreset = preset,
        captionStyle = style,
        captionFontId = fontId,
        clearCaptionFontId = fontId == null,
        applyFontToTitles = applyFontToTitles,
    )

    companion object {
        fun decode(raw: String) = runCatching { Json.decodeFromString(serializer(), raw) }.getOrNull()
    }
}

/** Default speech placement is independent of creative title/overlay layout. */
fun EditPlan.spokenStyle(): CaptionStyleConfig {
    val style = captionStyle ?: if (captionPreset == CaptionPreset.BOLD_CARD) {
        CaptionStyleConfig(textColor = "#FFD166", background = CaptionBackground(style = CaptionBackgroundStyle.BLOCK))
    } else CaptionStyleConfig(outline = captionPreset == CaptionPreset.CLEAN)
    if (style.layout != null) return style
    val wide = aspectRatio == AspectRatio.LANDSCAPE_16X9 ||
        (aspectRatio == AspectRatio.ORIGINAL && probe.width > probe.height)
    return style.copy(layout = CaptionLayout.initial(if (wide) LayoutPreset.LANDSCAPE else LayoutPreset.PORTRAIT))
}
