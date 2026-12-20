package ai.antigem.theme

import android.content.SharedPreferences

enum class GlassMaterialStyle {
    SOLID,
    /** Subtle frosted backdrop with adjustable blur and tint. */
    FROSTED,
    /** Liquid glass refraction on floating surfaces. */
    LIQUID_GLASS
}

internal fun readGlassMaterialStyle(prefs: SharedPreferences): GlassMaterialStyle {
    val saved = prefs.getString("glass_material_style", null)
    val hasLegacyToggle = prefs.contains("frosted_glass")
    val style = when (saved) {
        GlassMaterialStyle.LIQUID_GLASS.name -> GlassMaterialStyle.LIQUID_GLASS
        GlassMaterialStyle.SOLID.name -> GlassMaterialStyle.SOLID
        else -> {
            // Previous releases wrote transparency 12 even for untouched defaults.
            val wasCustomized = saved == GlassMaterialStyle.FROSTED.name ||
                hasLegacyToggle || prefs.contains("glass_blur_radius") ||
                prefs.getInt("card_transparency", 12) != 12
            if (wasCustomized && prefs.getBoolean("frosted_glass", true)) {
                GlassMaterialStyle.FROSTED
            } else {
                GlassMaterialStyle.SOLID
            }
        }
    }
    if (hasLegacyToggle || saved != style.name) {
        prefs.edit()
            .putString("glass_material_style", style.name)
            .remove("frosted_glass")
            .apply()
    }
    return style
}
