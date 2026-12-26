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
    return when (prefs.getString("glass_material_style", null)) {
        GlassMaterialStyle.LIQUID_GLASS.name -> GlassMaterialStyle.LIQUID_GLASS
        GlassMaterialStyle.FROSTED.name -> GlassMaterialStyle.FROSTED
        else -> GlassMaterialStyle.SOLID
    }
}
