package ai.antigem.theme

import android.content.SharedPreferences

/** Visual color treatment for segmented sliding selector pills and labels. */
enum class SlidingSelectorColorStyle {
    /** Elevated pill with theme primary accent typography on the active option. */
    ACCENT_TINT,
    /** Solid theme primary accent pill with high-contrast foreground text. */
    ACCENT_FILL,
    /** Neutral elevated white/charcoal pill with monochrome typography. */
    NEUTRAL
}

internal fun readSlidingSelectorColorStyle(prefs: SharedPreferences): SlidingSelectorColorStyle {
    return when (prefs.getString("sliding_selector_color_style", null)) {
        SlidingSelectorColorStyle.NEUTRAL.name -> SlidingSelectorColorStyle.NEUTRAL
        SlidingSelectorColorStyle.ACCENT_FILL.name -> SlidingSelectorColorStyle.ACCENT_FILL
        SlidingSelectorColorStyle.ACCENT_TINT.name -> SlidingSelectorColorStyle.ACCENT_TINT
        else -> SlidingSelectorColorStyle.ACCENT_TINT
    }
}
