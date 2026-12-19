package ai.antigem.theme

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * The one place the app's look comes from. It holds the built-in and custom themes, which one is used in light mode
 * and which in dark mode, and the colors of the theme on screen right now ([colors], read by [AppColors] and the old
 * palette names in Color.kt, so every screen follows a theme change at once).
 *
 * Light / Dark / Auto is still the app's theme mode setting (Settings → Themes); this decides which light theme
 * and which dark theme those mean. Everything here is Compose snapshot state: reading it in the UI recomposes on change.
 */
enum class GlassMaterialStyle {
    /** Standard uniform frosted blur (lower GPU cost, default). */
    FROSTED,
    /** Haze 2.1 Liquid Glass refraction + progressive edge blur (opt-in for higher-end GPUs). */
    LIQUID_GLASS
}

enum class SlidingGlassStyle {
    /** Crisp flat-center optical prism loupe with tight bevel refraction and corner rainbow dispersion. */
    PRISM,
    /** Plump water-droplet bead with smooth dome refraction, velocity jelly stretch, wet highlight, and bottom caustic. */
    DROPLET
}

enum class CapsuleSelectorStyle {
    /** High-contrast solid monochrome indicator pill (ink black in light mode, crisp light in dark mode). */
    MONOCHROME,
    /** Subtle tonal track with a solid theme-matched selected pill, without internal elevation. */
    SOFT_MIST
}

enum class PopupMotionStyle {
    /** Original crisp spring without dual-axis jelly stretch or trigger button collapse rebound. */
    CRISP,
    /** Balanced Q-bounce: preserves anchor expand structure with subtle dual-axis jelly and button collapse rebound. */
    BOUNCY,
    /** Softer low-damping jelly: more pronounced dual-axis stretch and secondary button collapse bulge. */
    JELLY
}

/**
 * Scoped theme colors provided by [GeminiTheme] and [DarkWorkspaceTheme], defaulting to [ThemeManager.colors].
 * Ensures fixed-dark subtrees ([DarkWorkspaceTheme]) never leak light-mode colors.
 */
val LocalThemeColors = compositionLocalOf<ThemeColors> { ThemeManager.colors }

object ThemeManager {
    private var prefs: SharedPreferences? = null
    private var appContext: Context? = null
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** App-layer hook (e.g. terminal palette sync) invoked when theme colors are applied. */
    @Volatile
    var onThemeColorsApplied: ((ThemeColors) -> Unit)? = null

    var customThemes by mutableStateOf<List<AppTheme>>(emptyList())
        private set
    var lightId by mutableStateOf(BuiltInThemes.LIGHT_DEFAULT)
        private set
    var darkId by mutableStateOf(BuiltInThemes.DARK_DEFAULT)
        private set
    /** Whether the screen shows the dark side right now (synced by GeminiTheme in LaunchedEffect). */
    var isDark by mutableStateOf(false)
        private set
    /** Optimistic in-memory theme mode override so selector pill and root theme start on the same frame. */
    var optimisticThemeMode by mutableStateOf<String?>(null)
        private set

    var frostedGlassEnabled by mutableStateOf(true)
        private set
    var glassBlurRadius by mutableStateOf(12)
        private set
    var cardTransparency by mutableStateOf(12)
        private set
    var glassMaterialStyle by mutableStateOf(GlassMaterialStyle.FROSTED)
        private set
    var liquidGlassPlus by mutableStateOf(false)
        private set
    var slidingGlassStyle by mutableStateOf(SlidingGlassStyle.DROPLET)
        private set
    var slidingGlassRefraction by mutableStateOf(72)
        private set
    var slidingGlassDispersion by mutableStateOf(78)
        private set
    var slidingGlassJelly by mutableStateOf(75)
        private set
    var slidingGlassHighlight by mutableStateOf(82)
        private set
    var capsuleSelectorStyle by mutableStateOf(CapsuleSelectorStyle.MONOCHROME)
        private set
    var popupMotionStyle by mutableStateOf(PopupMotionStyle.BOUNCY)
        private set

    var pureBlackEnabled by mutableStateOf(false)
        private set
    var colorStyle by mutableStateOf(ThemeColorStyle.VIVID)
        private set
    var customAccentArgb by mutableStateOf<Long?>(null)
        private set
    var customAccentPresets by mutableStateOf<List<Long>>(DefaultAccentSeedPresets)
        private set
    var filledPrefixIcons by mutableStateOf(false)
        private set
    var themeCrossFadeEnabled by mutableStateOf(true)
        private set

    fun updateOptimisticThemeMode(mode: String?) {
        optimisticThemeMode = mode
    }

    fun updatePureBlackEnabled(enabled: Boolean) {
        if (pureBlackEnabled != enabled) {
            pureBlackEnabled = enabled
            cachedColors = null
            prefs?.edit()?.putBoolean("pure_black_enabled", enabled)?.apply()
        }
    }

    fun updateColorStyle(style: ThemeColorStyle) {
        if (colorStyle != style) {
            colorStyle = style
            cachedColors = null
            prefs?.edit()?.putString("color_style", style.name)?.apply()
        }
    }

    fun updateCustomAccentArgb(argb: Long?) {
        val normalized = argb?.let { it or 0xFF000000L }
        val exitMonochrome = normalized != null && colorStyle == ThemeColorStyle.MONOCHROME
        if (customAccentArgb != normalized || exitMonochrome) {
            customAccentArgb = normalized
            if (exitMonochrome) {
                colorStyle = ThemeColorStyle.VIVID
            }
            cachedColors = null
            prefs?.edit()?.apply {
                if (normalized == null) remove("custom_accent_argb")
                else putLong("custom_accent_argb", normalized)
                if (exitMonochrome) putString("color_style", ThemeColorStyle.VIVID.name)
            }?.apply()
        }
    }

    fun addCustomAccentPreset(argb: Long) {
        val normalized = argb or 0xFF000000L
        if (normalized in customAccentPresets) return
        val updated = customAccentPresets + normalized
        customAccentPresets = updated
        persistAccentPresets(updated)
    }

    fun removeCustomAccentPreset(argb: Long) {
        val normalized = argb or 0xFF000000L
        if (normalized !in customAccentPresets) return
        val updated = customAccentPresets.filterNot { it == normalized }
        customAccentPresets = updated
        persistAccentPresets(updated)
    }

    fun resetAccentColors() {
        customAccentArgb = null
        customAccentPresets = DefaultAccentSeedPresets
        colorStyle = ThemeColorStyle.VIVID
        cachedColors = null
        prefs?.edit()
            ?.remove("custom_accent_argb")
            ?.remove("custom_accent_presets")
            ?.putString("color_style", ThemeColorStyle.VIVID.name)
            ?.apply()
    }

    fun updateFilledPrefixIcons(enabled: Boolean) {
        if (filledPrefixIcons != enabled) {
            filledPrefixIcons = enabled
            prefs?.edit()?.putBoolean("filled_prefix_icons", enabled)?.apply()
        }
    }

    fun updateThemeCrossFadeEnabled(enabled: Boolean) {
        if (themeCrossFadeEnabled != enabled) {
            themeCrossFadeEnabled = enabled
            prefs?.edit()?.putBoolean("theme_cross_fade_enabled", enabled)?.apply()
        }
    }

    private fun persistAccentPresets(presets: List<Long>) {
        val arr = JSONArray().apply { presets.forEach { put(it) } }
        prefs?.edit()?.putString("custom_accent_presets", arr.toString())?.apply()
    }

    private fun parseAccentPresets(raw: String?): List<Long>? {
        if (raw.isNullOrBlank()) return null
        val arr = JSONArray(raw)
        val out = ArrayList<Long>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optLong(i, -1L)
            if (v != -1L) out.add(v or 0xFF000000L)
        }
        return out.takeIf { it.isNotEmpty() }
    }

    fun updateCapsuleSelectorStyle(style: CapsuleSelectorStyle) {
        if (capsuleSelectorStyle != style) {
            capsuleSelectorStyle = style
            prefs?.edit()?.putString("capsule_selector_style", style.name)?.apply()
        }
    }

    fun updatePopupMotionStyle(style: PopupMotionStyle) {
        if (popupMotionStyle != style) {
            popupMotionStyle = style
            prefs?.edit()?.putString("popup_motion_style", style.name)?.apply()
        }
    }

    fun updateGlassMaterialStyle(style: GlassMaterialStyle) {
        if (glassMaterialStyle != style) {
            glassMaterialStyle = style
            prefs?.edit()?.putString("glass_material_style", style.name)?.apply()
        }
        if (style == GlassMaterialStyle.LIQUID_GLASS && !frostedGlassEnabled) {
            selectFrostedGlass(true)
        }
    }

    fun updateLiquidGlassPlus(enabled: Boolean) {
        if (liquidGlassPlus != enabled) {
            liquidGlassPlus = enabled
            prefs?.edit()?.putBoolean("liquid_glass_plus", enabled)?.apply()
        }
    }

    fun updateSlidingGlassStyle(style: SlidingGlassStyle, applyPresetDefaults: Boolean = true) {
        val changed = slidingGlassStyle != style
        if (changed) {
            slidingGlassStyle = style
            prefs?.edit()?.putString("sliding_glass_style", style.name)?.apply()
        }
        if (changed && applyPresetDefaults) {
            resetSlidingGlassTuning(style)
        }
    }

    fun updateSlidingGlassRefraction(percent: Int, persist: Boolean = true) {
        val value = percent.coerceIn(0, 100)
        if (slidingGlassRefraction == value) return
        slidingGlassRefraction = value
        if (persist) prefs?.edit()?.putInt("sliding_glass_refraction", value)?.apply()
    }

    fun updateSlidingGlassDispersion(percent: Int, persist: Boolean = true) {
        val value = percent.coerceIn(0, 100)
        if (slidingGlassDispersion == value) return
        slidingGlassDispersion = value
        if (persist) prefs?.edit()?.putInt("sliding_glass_dispersion", value)?.apply()
    }

    fun updateSlidingGlassJelly(percent: Int, persist: Boolean = true) {
        val value = percent.coerceIn(0, 100)
        if (slidingGlassJelly == value) return
        slidingGlassJelly = value
        if (persist) prefs?.edit()?.putInt("sliding_glass_jelly", value)?.apply()
    }

    fun updateSlidingGlassHighlight(percent: Int, persist: Boolean = true) {
        val value = percent.coerceIn(0, 100)
        if (slidingGlassHighlight == value) return
        slidingGlassHighlight = value
        if (persist) prefs?.edit()?.putInt("sliding_glass_highlight", value)?.apply()
    }

    fun persistSlidingGlassTuning() {
        prefs?.edit()
            ?.putString("sliding_glass_style", slidingGlassStyle.name)
            ?.putInt("sliding_glass_refraction", slidingGlassRefraction)
            ?.putInt("sliding_glass_dispersion", slidingGlassDispersion)
            ?.putInt("sliding_glass_jelly", slidingGlassJelly)
            ?.putInt("sliding_glass_highlight", slidingGlassHighlight)
            ?.apply()
    }

    fun resetSlidingGlassTuning(style: SlidingGlassStyle = slidingGlassStyle) {
        when (style) {
            SlidingGlassStyle.PRISM -> {
                slidingGlassRefraction = 48
                slidingGlassDispersion = 65
                slidingGlassJelly = 45
                slidingGlassHighlight = 65
            }
            SlidingGlassStyle.DROPLET -> {
                slidingGlassRefraction = 72
                slidingGlassDispersion = 78
                slidingGlassJelly = 75
                slidingGlassHighlight = 82
            }
        }
        persistSlidingGlassTuning()
    }

    /** Percentage of the underlying surface visible through the card, not content opacity. */
    fun updateCardTransparency(percent: Int, persist: Boolean = true) {
        val value = percent.coerceIn(0, 60)
        if (cardTransparency == value) return
        cardTransparency = value
        if (persist) prefs?.edit()?.putInt("card_transparency", value)?.apply()
    }

    /** Zero disables backdrop capture; transparency remains independent. */
    fun updateMaterialBlur(radius: Int, persist: Boolean = true) {
        val value = radius.coerceIn(0, 64)
        if (value == 0) {
            if (frostedGlassEnabled) selectFrostedGlass(false, persist = persist)
        } else {
            if (glassBlurRadius != value) updateGlassRadius(value, persist = persist)
            if (!frostedGlassEnabled) selectFrostedGlass(true, persist = persist)
        }
    }

    fun selectFrostedGlass(enabled: Boolean, persist: Boolean = true) {
        frostedGlassEnabled = enabled
        if (persist) prefs?.edit()?.putBoolean("frosted_glass", enabled)?.apply()
    }

    fun updateGlassRadius(radius: Int, persist: Boolean = true) {
        glassBlurRadius = radius.coerceIn(2, 64)
        if (persist) prefs?.edit()?.putInt("glass_blur_radius", glassBlurRadius)?.apply()
    }

    /** Batches blur, frosted toggle, and card transparency into a single SharedPreferences write. */
    fun persistMaterialSettings() {
        prefs?.edit()
            ?.putBoolean("frosted_glass", frostedGlassEnabled)
            ?.putInt("glass_blur_radius", glassBlurRadius)
            ?.putInt("card_transparency", cardTransparency)
            ?.apply()
    }

    private data class ResolveKey(
        val theme: AppTheme,
        val pureBlack: Boolean,
        val style: ThemeColorStyle,
        val seedArgb: Long?
    )

    private class Resolved(val theme: AppTheme, val map: Map<String, Long>, val scheme: ColorScheme, val colors: ThemeColors)
    // Keyed by theme value + active Prism modifiers so changing style/seed/pureBlack never serves stale entries.
    private val cache = HashMap<ResolveKey, Resolved>()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        appContext = context.applicationContext
        val p = context.applicationContext.getSharedPreferences("app_themes", Context.MODE_PRIVATE)
        prefs = p
        ChatPaletteSettings.init(p)
        frostedGlassEnabled = p.getBoolean("frosted_glass", true)
        glassBlurRadius = p.getInt("glass_blur_radius", 12).coerceIn(2, 64)
        glassMaterialStyle = runCatching {
            p.getString("glass_material_style", null)?.let { GlassMaterialStyle.valueOf(it) }
        }.getOrNull() ?: GlassMaterialStyle.FROSTED
        liquidGlassPlus = p.getBoolean("liquid_glass_plus", false)
        slidingGlassStyle = runCatching {
            p.getString("sliding_glass_style", null)?.let { SlidingGlassStyle.valueOf(it) }
        }.getOrNull() ?: SlidingGlassStyle.DROPLET
        slidingGlassRefraction = p.getInt("sliding_glass_refraction", 72).coerceIn(0, 100)
        slidingGlassDispersion = p.getInt("sliding_glass_dispersion", 78).coerceIn(0, 100)
        slidingGlassJelly = p.getInt("sliding_glass_jelly", 75).coerceIn(0, 100)
        slidingGlassHighlight = p.getInt("sliding_glass_highlight", 82).coerceIn(0, 100)
        capsuleSelectorStyle = runCatching {
            p.getString("capsule_selector_style", null)?.let { CapsuleSelectorStyle.valueOf(it) }
        }.getOrNull() ?: CapsuleSelectorStyle.MONOCHROME
        popupMotionStyle = runCatching {
            p.getString("popup_motion_style", null)?.let { PopupMotionStyle.valueOf(it) }
        }.getOrNull() ?: PopupMotionStyle.BOUNCY
        pureBlackEnabled = p.getBoolean("pure_black_enabled", false)
        colorStyle = runCatching {
            p.getString("color_style", null)?.let { ThemeColorStyle.valueOf(it) }
        }.getOrNull() ?: ThemeColorStyle.VIVID
        customAccentArgb = if (p.contains("custom_accent_argb")) {
            p.getLong("custom_accent_argb", 0L) or 0xFF000000L
        } else {
            null
        }
        customAccentPresets = runCatching {
            parseAccentPresets(p.getString("custom_accent_presets", null))
        }.getOrNull() ?: DefaultAccentSeedPresets
        filledPrefixIcons = p.getBoolean("filled_prefix_icons", false)
        themeCrossFadeEnabled = p.getBoolean("theme_cross_fade_enabled", true)
        cardTransparency = p.getInt("card_transparency", if (frostedGlassEnabled) 12 else 0).coerceIn(0, 60)
        if (!p.contains("card_transparency")) p.edit().putInt("card_transparency", cardTransparency).apply()
        customThemes = runCatching { parseList(p.getString("custom", null)) }.getOrDefault(emptyList())
        lightId = p.getString("light_id", null) ?: BuiltInThemes.LIGHT_DEFAULT
        darkId = p.getString("dark_id", null) ?: BuiltInThemes.DARK_DEFAULT
        // the mode decides which side shows before the first frame (the UI corrects it if the system says otherwise)
        isDark = p.getString("last_dark", null) == "1"
        cachedColors = null
    }

    // ---------------------------------------------------------------- reading

    fun all(): List<AppTheme> = BuiltInThemes.all + customThemes

    /** By id, or by name (any case, also part of a name). */
    fun find(idOrName: String?): AppTheme? {
        val q = idOrName?.trim().orEmpty()
        if (q.isEmpty()) return null
        val builtIn = BuiltInThemes.all
        val custom = customThemes
        (builtIn.firstOrNull { it.id == q } ?: custom.firstOrNull { it.id == q })?.let { return it }
        val list = builtIn + custom
        val lower = q.lowercase()
        val norm = lower.replace(' ', '_')
        return list.firstOrNull { it.id == norm }
            ?: list.firstOrNull { it.name.equals(q, true) }
            ?: list.firstOrNull { it.name.lowercase().contains(lower) }
    }

    /** The theme used for the light or the dark side. */
    fun themeFor(dark: Boolean): AppTheme =
        find(if (dark) darkId else lightId)?.takeIf { it.dark == dark } ?: BuiltInThemes.default(dark)

    val current: AppTheme get() = themeFor(isDark)

    @Volatile private var cachedColors: ThemeColors? = null
    @Volatile private var cachedId: String? = null
    @Volatile private var cachedDark = false
    @Volatile private var cachedList: List<AppTheme>? = null
    @Volatile private var cachedPureBlack = false
    @Volatile private var cachedStyle = ThemeColorStyle.VIVID
    @Volatile private var cachedAccent: Long? = null

    /**
     * Colors of the theme on screen now. Works before [init] too (then the default themes). Read very often (every
     * palette color of every screen), so it only resolves again when the theme, the side, custom themes, or Prism
     * style modifiers change.
     */
    val colors: ThemeColors get() {
        val dark = isDark
        val id = if (dark) darkId else lightId
        val list = customThemes
        val pureBlack = pureBlackEnabled
        val style = colorStyle
        val accent = customAccentArgb
        val c = cachedColors
        if (c != null &&
            cachedId == id &&
            cachedDark == dark &&
            cachedList === list &&
            cachedPureBlack == pureBlack &&
            cachedStyle == style &&
            cachedAccent == accent
        ) return c
        val fresh = resolve(themeFor(dark), pureBlack, style, accent).colors
        cachedColors = fresh
        cachedId = id
        cachedDark = dark
        cachedList = list
        cachedPureBlack = pureBlack
        cachedStyle = style
        cachedAccent = accent
        return fresh
    }

    /** Raw pre-derivation Material ColorScheme of [theme], for preview/settings to avoid double derivation. */
    fun baseSchemeOf(theme: AppTheme): ColorScheme =
        ThemeTokens.scheme(resolveMap(theme, 0), theme.dark)

    fun schemeOf(theme: AppTheme): ColorScheme =
        resolve(theme, pureBlackEnabled, colorStyle, customAccentArgb).scheme

    fun colorsOf(theme: AppTheme): ThemeColors =
        resolve(theme, pureBlackEnabled, colorStyle, customAccentArgb).colors

    /** Every token of [theme] as ARGB (Material slots it leaves to Material's defaults included). */
    fun resolvedColors(theme: AppTheme): Map<String, Long> {
        val r = resolve(theme, pureBlackEnabled, colorStyle, customAccentArgb)
        val out = LinkedHashMap<String, Long>()
        val s = r.scheme
        fun put(k: String, c: Color) { out[k] = argb(c) }
        put("primary", s.primary); put("on_primary", s.onPrimary); put("primary_container", s.primaryContainer); put("on_primary_container", s.onPrimaryContainer)
        put("secondary", s.secondary); put("on_secondary", s.onSecondary); put("secondary_container", s.secondaryContainer); put("on_secondary_container", s.onSecondaryContainer)
        put("tertiary", s.tertiary); put("on_tertiary", s.onTertiary); put("tertiary_container", s.tertiaryContainer); put("on_tertiary_container", s.onTertiaryContainer)
        put("background", s.background); put("on_background", s.onBackground); put("surface", s.surface); put("on_surface", s.onSurface)
        put("surface_variant", s.surfaceVariant); put("on_surface_variant", s.onSurfaceVariant)
        put("surface_container_lowest", s.surfaceContainerLowest); put("surface_container_low", s.surfaceContainerLow); put("surface_container", s.surfaceContainer)
        put("surface_container_high", s.surfaceContainerHigh); put("surface_container_highest", s.surfaceContainerHighest)
        put("outline", s.outline); put("outline_variant", s.outlineVariant)
        put("error", s.error); put("on_error", s.onError); put("error_container", s.errorContainer); put("on_error_container", s.onErrorContainer)
        put("inverse_surface", s.inverseSurface); put("inverse_on_surface", s.inverseOnSurface); put("inverse_primary", s.inversePrimary)
        ThemeTokens.app.forEach { t -> r.map[t.key]?.let { out[t.key] = it } }
        return out
    }

    private fun argb(c: Color): Long = c.toArgb().toLong() and 0xFFFFFFFFL

    @Synchronized
    private fun resolve(
        theme: AppTheme,
        pureBlack: Boolean,
        style: ThemeColorStyle,
        seedArgb: Long?
    ): Resolved {
        val key = ResolveKey(theme, pureBlack, style, seedArgb)
        cache[key]?.let { return it }
        val baseMap = resolveMap(theme, 0)
        val baseScheme = ThemeTokens.scheme(baseMap, theme.dark)
        val derivedScheme = derivePrismColorScheme(
            baseScheme = baseScheme,
            seedArgb = seedArgb,
            isDark = theme.dark,
            style = style,
            pureBlack = pureBlack
        )
        val effectiveMap = if (derivedScheme === baseScheme) {
            baseMap
        } else {
            LinkedHashMap(baseMap).apply {
                put("card", argb(derivedScheme.surfaceContainer))
                put("selected_surface", argb(derivedScheme.surfaceContainerHighest))
                put("user_bubble", argb(derivedScheme.surfaceVariant))
                put("thinking_bg", argb(derivedScheme.surfaceContainerLow))
                put("text_secondary", argb(derivedScheme.onSurfaceVariant))
                put("text_tertiary", argb(derivedScheme.onSurfaceVariant.copy(alpha = 0.72f)))
                put("border", argb(derivedScheme.outlineVariant))
                put("fill", argb(derivedScheme.surfaceContainerHigh))
                put("accent_alt", argb(derivedScheme.tertiary))
                put("accent_indigo", argb(derivedScheme.primary))
                put("accent_teal", argb(derivedScheme.secondary))
                put("accent_pink", argb(derivedScheme.tertiary))
                if (pureBlack && theme.dark) {
                    put("terminal_bg", 0xFF000000L)
                }
            }
        }
        val r = Resolved(theme, effectiveMap, derivedScheme, ThemeColors(derivedScheme, effectiveMap))
        if (cache.size > 40) cache.clear()
        cache[key] = r
        return r
    }

    /** Built-in: its colors. Custom: the base's colors with its changes on top, dependent colors worked out again. */
    private fun resolveMap(theme: AppTheme, depth: Int): Map<String, Long> {
        val m = LinkedHashMap<String, Long>()
        if (theme.builtIn || depth > 5) {
            m.putAll(theme.colors)
        } else {
            val base = find(theme.base)?.takeIf { it.id != theme.id } ?: BuiltInThemes.default(theme.dark)
            m.putAll(resolveMap(base, depth + 1))
            m.putAll(theme.colors)
            ThemeTokens.derive(m, theme.colors.keys, theme.dark)
        }
        // AntiGem's own colors always exist (from the default theme of the same side)
        if (theme.id != BuiltInThemes.default(theme.dark).id) {
            BuiltInThemes.default(theme.dark).colors.forEach { (k, v) -> if (!ThemeTokens.isMaterial(k)) m.putIfAbsent(k, v) }
        }
        return m
    }

    // ---------------------------------------------------------------- changing

    /** Called by GeminiTheme inside LaunchedEffect(darkTheme) with the side the app shows. */
    fun setEffectiveDark(dark: Boolean) {
        if (isDark != dark) {
            isDark = dark
        }
        val persisted = if (dark) "1" else "0"
        if (prefs?.getString("last_dark", null) != persisted) {
            prefs?.edit()?.putString("last_dark", persisted)?.apply()
        }
    }

    /**
     * Uses [theme] for its side (light or dark). When the app's mode would not show that side, the mode is switched
     * to it so the theme is visible right away. Returns the new mode ("LIGHT"/"DARK") when it changed, else null.
     */
    fun select(theme: AppTheme, switchMode: Boolean = true): String? {
        if (theme.dark) darkId = theme.id else lightId = theme.id
        prefs?.edit()?.putString(if (theme.dark) "dark_id" else "light_id", theme.id)?.apply()
        if (switchMode && isDark != theme.dark) {
            val mode = if (theme.dark) "DARK" else "LIGHT"
            setMode(mode)
            return mode
        }
        return null
    }

    /** The app's theme mode: "SYSTEM", "LIGHT" or "DARK" (the same setting as Settings → Themes). */
    fun setMode(mode: String) {
        optimisticThemeMode = mode
        if (mode == "DARK") {
            isDark = true
        } else if (mode == "LIGHT") {
            isDark = false
        }
        val ctx = appContext ?: return
        io.launch { runCatching { ai.antigem.data.preferences.AuthPreferences.getInstance(ctx).saveThemeMode(mode) } }
    }

    /**
     * Tells Android the app's own light / dark mode (Android 12+), so the startup splash and system dialogs match it
     * even when it differs from the phone's setting. Only calls the system when the mode really changed.
     */
    fun syncSystemNightMode(mode: String) {
        val ctx = appContext ?: return
        val want = when (mode) {
            "DARK" -> android.app.UiModeManager.MODE_NIGHT_YES
            "LIGHT" -> android.app.UiModeManager.MODE_NIGHT_NO
            else -> android.app.UiModeManager.MODE_NIGHT_AUTO
        }
        if (prefs?.getInt("app_night_mode", -1) == want) return
        runCatching {
            ctx.getSystemService(android.app.UiModeManager::class.java)?.setApplicationNightMode(want)
            prefs?.edit()?.putInt("app_night_mode", want)?.apply()
        }
    }

    fun mode(): String = optimisticThemeMode
        ?: appContext?.let { runCatching { ai.antigem.data.preferences.AuthPreferences.getInstance(it).getThemeModeSync() }.getOrNull() }
        ?: "DARK"

    /** Adds or replaces a custom theme. */
    fun saveCustom(theme: AppTheme): AppTheme {
        val t = theme.copy(builtIn = false, id = theme.id.ifBlank { newId(theme.name) })
        customThemes = customThemes.filter { it.id != t.id } + t
        persist()
        return t
    }

    /** Removes a custom theme; a side that used it goes back to the default theme. */
    fun deleteCustom(id: String): Boolean {
        val t = customThemes.firstOrNull { it.id == id } ?: return false
        customThemes = customThemes.filter { it.id != id }
        if (lightId == id) { lightId = BuiltInThemes.LIGHT_DEFAULT; prefs?.edit()?.putString("light_id", lightId)?.apply() }
        if (darkId == id) { darkId = BuiltInThemes.DARK_DEFAULT; prefs?.edit()?.putString("dark_id", darkId)?.apply() }
        persist()
        return t.id == id
    }

    fun newId(name: String): String {
        val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(24).ifBlank { "theme" }
        var id = "custom_$slug"
        if (all().any { it.id == id }) id = "${id}_${UUID.randomUUID().toString().take(4)}"
        return id
    }

    // ---------------------------------------------------------------- storage

    fun toJson(t: AppTheme): JSONObject = JSONObject().apply {
        put("id", t.id); put("name", t.name); put("dark", t.dark); put("about", t.about)
        t.base?.let { put("base", it) }
        put("colors", JSONObject().apply { t.colors.forEach { (k, v) -> put(k, ThemeTokens.hex(v)) } })
    }

    fun fromJson(o: JSONObject): AppTheme? {
        val name = o.optString("name").trim().ifBlank { return null }
        val colors = LinkedHashMap<String, Long>()
        o.optJSONObject("colors")?.let { c -> c.keys().forEach { k -> if (k in ThemeTokens.keys) ThemeTokens.parse(c.optString(k))?.let { colors[k] = it } } }
        return AppTheme(
            id = o.optString("id").trim(), name = name.take(40), dark = o.optBoolean("dark"),
            about = o.optString("about").take(200), builtIn = false, base = o.optString("base").ifBlank { null }, colors = colors
        )
    }

    private fun parseList(raw: String?): List<AppTheme> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = JSONArray(raw)
        return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { fromJson(it) }?.takeIf { it.id.isNotBlank() } }
    }

    private fun persist() {
        val arr = JSONArray().apply { customThemes.forEach { put(toJson(it)) } }
        prefs?.edit()?.putString("custom", arr.toString())?.apply()
        synchronized(this) { cache.clear() }
        cachedColors = null
    }
}

/** The resolved colors of one theme, ready to use. */
class ThemeColors(internal val scheme: ColorScheme, internal val map: Map<String, Long>) {
    private fun c(map: Map<String, Long>, k: String, d: Color) = map[k]?.let { Color(it.toInt()) } ?: d

    val primary = scheme.primary
    val secondary = scheme.secondary
    val tertiary = scheme.tertiary
    val background = scheme.background
    val surface = scheme.surface
    val onBackground = scheme.onBackground
    val card = c(map, "card", scheme.surfaceContainer)
    val selectedSurface = c(map, "selected_surface", scheme.surfaceContainerHighest)
    val textSecondary = c(map, "text_secondary", scheme.onSurfaceVariant)
    val textTertiary = c(map, "text_tertiary", scheme.onSurfaceVariant.copy(alpha = 0.78f))
    val userBubble = c(map, "user_bubble", scheme.surfaceVariant)
    val thinkingBg = c(map, "thinking_bg", scheme.surfaceVariant)
    val codeBg = c(map, "code_bg", Color(0xFF1E1E1C))
    val codeText = c(map, "code_text", Color(0xFFF5F5F4))
    val success = c(map, "success", Color(0xFF16A34A))
    val warning = c(map, "warning", Color(0xFFD97706))
    val danger = c(map, "danger", Color(0xFFDC2626))
    val info = c(map, "info", Color(0xFF3B82F6))
    val accentAlt = c(map, "accent_alt", Color(0xFF8B5CF6))
    val syntaxKeyword = c(map, "syntax_keyword", Color(0xFFC678DD))
    val syntaxType = c(map, "syntax_type", Color(0xFFE5C07B))
    val syntaxString = c(map, "syntax_string", Color(0xFF98C379))
    val syntaxNumber = c(map, "syntax_number", Color(0xFFD19A66))
    val syntaxComment = c(map, "syntax_comment", Color(0xFF7F848E))
    val syntaxFunction = c(map, "syntax_function", Color(0xFF61AFEF))
    val syntaxAnnotation = c(map, "syntax_annotation", Color(0xFFE5C07B))
    val syntaxPunctuation = c(map, "syntax_punctuation", Color(0xFFABB2BF))
    val syntaxControl = c(map, "syntax_control", Color(0xFFC678DD))
    val syntaxTag = c(map, "syntax_tag", Color(0xFFE06C75))
    val syntaxAttribute = c(map, "syntax_attribute", Color(0xFFD19A66))
    val border = c(map, "border", Color(0xFFE5E7EB))
    val fill = c(map, "fill", Color(0xFFF3F4F6))
    val successContainer = c(map, "success_container", Color(0xFFE8F5E9))
    val warningContainer = c(map, "warning_container", Color(0xFFFFF3E0))
    val dangerContainer = c(map, "danger_container", Color(0xFFFEF2F2))
    val infoContainer = c(map, "info_container", Color(0xFFE3F2FD))
    val accentIndigo = c(map, "accent_indigo", Color(0xFF6366F1))
    val accentTeal = c(map, "accent_teal", Color(0xFF00ACC1))
    val accentPink = c(map, "accent_pink", Color(0xFFEC4899))
    val editorBg = c(map, "editor_bg", Color(0xFF1E1E1E))
    val editorPanel = c(map, "editor_panel", Color(0xFF252526))
    val editorText = c(map, "editor_text", Color(0xFFD4D4D4))
    val editorMuted = c(map, "editor_muted", Color(0xFF888888))
    val editorBorder = c(map, "editor_border", Color(0xFF3C3C3C))
    val editorSelection = c(map, "editor_selection", Color(0xFF264F78))
    val editorLine = c(map, "editor_line", Color(0xFF2D2D2D))
    val editorAddedBg = c(map, "editor_added_bg", Color(0xFF1B4728))
    val editorAddedText = c(map, "editor_added_text", Color(0xFFB9F6CA))
    val editorRemovedBg = c(map, "editor_removed_bg", Color(0xFF4B1E1E))
    val editorRemovedText = c(map, "editor_removed_text", Color(0xFFFFCDD2))
    val editorInfoBg = c(map, "editor_info_bg", Color(0xFF1E293B))
    val editorInfoText = c(map, "editor_info_text", Color(0xFF90CAF9))
    val terminalBg = c(map, "terminal_bg", Color(0xFF000000))
    val terminalFg = c(map, "terminal_fg", Color(0xFFFFFFFF))
    val terminalCursor = c(map, "terminal_cursor", Color(0xFFFFFFFF))
    val inverseSurface = scheme.inverseSurface
    val inverseOnSurface = scheme.inverseOnSurface
    /** Terminal ANSI palette 0-15 (ARGB). */
    val ansi: IntArray = IntArray(16) { i -> (map["ansi_$i"] ?: 0xFF808080L).toInt() }
}

/**
 * The colors of the theme on screen, by role. Use [LocalThemeColors] (or [AppColors.current]) inside
 * composables so scoped themes like [DarkWorkspaceTheme] never leak light colors; the non-composable
 * properties remain backed by [ThemeManager.colors] for shared non-composable helpers and tests.
 */
object AppColors {
    val current: ThemeColors
        @Composable get() = LocalThemeColors.current

    val primary: Color get() = ThemeManager.colors.primary
    val secondary: Color get() = ThemeManager.colors.secondary
    val tertiary: Color get() = ThemeManager.colors.tertiary
    val background: Color get() = ThemeManager.colors.background
    val surface: Color get() = ThemeManager.colors.surface
    val onBackground: Color get() = ThemeManager.colors.onBackground
    val card: Color get() = ThemeManager.colors.card
    val selectedSurface: Color get() = ThemeManager.colors.selectedSurface
    val textSecondary: Color get() = ThemeManager.colors.textSecondary
    val textTertiary: Color get() = ThemeManager.colors.textTertiary
    val userBubble: Color get() = ThemeManager.colors.userBubble
    val thinkingBg: Color get() = ThemeManager.colors.thinkingBg
    val codeBg: Color get() = ThemeManager.colors.codeBg
    val codeText: Color get() = ThemeManager.colors.codeText
    val success: Color get() = ThemeManager.colors.success
    val warning: Color get() = ThemeManager.colors.warning
    val danger: Color get() = ThemeManager.colors.danger
    val info: Color get() = ThemeManager.colors.info
    val accentAlt: Color get() = ThemeManager.colors.accentAlt
    val syntaxKeyword: Color get() = ThemeManager.colors.syntaxKeyword
    val syntaxType: Color get() = ThemeManager.colors.syntaxType
    val syntaxString: Color get() = ThemeManager.colors.syntaxString
    val syntaxNumber: Color get() = ThemeManager.colors.syntaxNumber
    val syntaxComment: Color get() = ThemeManager.colors.syntaxComment
    val syntaxFunction: Color get() = ThemeManager.colors.syntaxFunction
    val syntaxAnnotation: Color get() = ThemeManager.colors.syntaxAnnotation
    val syntaxPunctuation: Color get() = ThemeManager.colors.syntaxPunctuation
    val syntaxControl: Color get() = ThemeManager.colors.syntaxControl
    val syntaxTag: Color get() = ThemeManager.colors.syntaxTag
    val syntaxAttribute: Color get() = ThemeManager.colors.syntaxAttribute
    val border: Color get() = ThemeManager.colors.border
    val fill: Color get() = ThemeManager.colors.fill
    val successContainer: Color get() = ThemeManager.colors.successContainer
    val warningContainer: Color get() = ThemeManager.colors.warningContainer
    val dangerContainer: Color get() = ThemeManager.colors.dangerContainer
    val infoContainer: Color get() = ThemeManager.colors.infoContainer
    val accentIndigo: Color get() = ThemeManager.colors.accentIndigo
    val accentTeal: Color get() = ThemeManager.colors.accentTeal
    val accentPink: Color get() = ThemeManager.colors.accentPink
    val editorBg: Color get() = ThemeManager.colors.editorBg
    val editorPanel: Color get() = ThemeManager.colors.editorPanel
    val editorText: Color get() = ThemeManager.colors.editorText
    val editorMuted: Color get() = ThemeManager.colors.editorMuted
    val editorBorder: Color get() = ThemeManager.colors.editorBorder
    val editorSelection: Color get() = ThemeManager.colors.editorSelection
    val editorLine: Color get() = ThemeManager.colors.editorLine
    val editorAddedBg: Color get() = ThemeManager.colors.editorAddedBg
    val editorAddedText: Color get() = ThemeManager.colors.editorAddedText
    val editorRemovedBg: Color get() = ThemeManager.colors.editorRemovedBg
    val editorRemovedText: Color get() = ThemeManager.colors.editorRemovedText
    val editorInfoBg: Color get() = ThemeManager.colors.editorInfoBg
    val editorInfoText: Color get() = ThemeManager.colors.editorInfoText
    val terminalBg: Color get() = ThemeManager.colors.terminalBg
    val terminalFg: Color get() = ThemeManager.colors.terminalFg
    val terminalCursor: Color get() = ThemeManager.colors.terminalCursor
    val inverseSurface: Color get() = ThemeManager.colors.inverseSurface
    val inverseOnSurface: Color get() = ThemeManager.colors.inverseOnSurface
}
