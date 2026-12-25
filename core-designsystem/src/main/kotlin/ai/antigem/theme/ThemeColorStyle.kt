package ai.antigem.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Prism-inspired chroma style controlling how accent seeds tint surfaces and foreground controls.
 */
enum class ThemeColorStyle {
    VIVID,
    TINTED,
    SOFT,
    MONOCHROME
}

/**
 * Semantic icon tile categories used in grouped settings rows.
 */
enum class SettingsGlyphTone {
    CONNECTION,
    DATA,
    SETTINGS,
    SYSTEM,
    NEUTRAL
}

@Immutable
data class SettingsGlyphFill(
    val container: Color,
    val content: Color
)

@Immutable
data class SettingsGlyphPalette(
    val connection: SettingsGlyphFill,
    val data: SettingsGlyphFill,
    val settings: SettingsGlyphFill,
    val system: SettingsGlyphFill,
    val neutral: SettingsGlyphFill
) {
    fun of(tone: SettingsGlyphTone): SettingsGlyphFill = when (tone) {
        SettingsGlyphTone.CONNECTION -> connection
        SettingsGlyphTone.DATA -> data
        SettingsGlyphTone.SETTINGS -> settings
        SettingsGlyphTone.SYSTEM -> system
        SettingsGlyphTone.NEUTRAL -> neutral
    }
}

/** Calibrated cobalt/azure blue seed replacing the legacy iOS systemBlue preset. */
const val META_BLUE_ACCENT_SEED: Long = 0xFF0064D4L

/** Default accent seed presets for the theme palette. */
val DefaultAccentSeedPresets: List<Long> = listOf(
    0xFFF44847L,
    META_BLUE_ACCENT_SEED,
    0xFFCB30E0L,
    0xFFFF2D55L,
    0xFFFF8D28L,
    0xFFFFCC00L,
    0xFF34C759L,
    0xFF8E8E93L
)

private val PureInk = Color(0xFF111114)
private val PureWhite = Color.White

/**
 * 4-tier surface hierarchy:
 * Page -> Card -> Block -> Inset, with dark-only elevation for sheets/dialogs.
 */
enum class DsSurfaceLevel {
    Page,
    Card,
    Block,
    Inset;

    fun next(): DsSurfaceLevel = when (this) {
        Page -> Card
        Card -> Block
        Block, Inset -> Inset
    }

    fun colorOf(scheme: ColorScheme, isDark: Boolean): Color = when (this) {
        Page -> if (isDark) scheme.surface else scheme.surfaceContainerLow
        Card -> if (isDark) scheme.surfaceContainer else scheme.surfaceContainerLowest
        Block -> if (isDark) scheme.surfaceContainerHigh else scheme.surfaceContainer
        Inset -> scheme.surfaceContainerHighest
    }
}

/**
 * Current surface nesting tier provided by page/modal/card containers so nested cards,
 * inputs, and tonal controls step cleanly across Page -> Card -> Block -> Inset in both modes.
 */
val LocalSurfaceLevel = compositionLocalOf { DsSurfaceLevel.Page }

/**
 * Lifts every dark surface slot up one tier,
 * preventing BottomSheets, Dialogs, and floating overlays from vanishing into Pure Black OLED.
 */
fun elevateDarkColorScheme(scheme: ColorScheme): ColorScheme {
    val liftedHighest = lerp(scheme.surfaceContainerHighest, Color.White, 0.06f)
    return scheme.copy(
        background = scheme.surfaceContainer,
        surface = scheme.surfaceContainer,
        surfaceContainerLowest = scheme.surfaceContainerLow,
        surfaceContainerLow = scheme.surfaceContainer,
        surfaceContainer = scheme.surfaceContainerHigh,
        surfaceContainerHigh = scheme.surfaceContainerHighest,
        surfaceContainerHighest = liftedHighest,
        surfaceVariant = scheme.surfaceContainerHigh
    )
}

private val OledLowest = Color(0xFF000000)
private val OledLow = Color(0xFF0B0B0F)
private val OledContainer = Color(0xFF131318)
private val OledHigh = Color(0xFF1B1B22)
private val OledHighest = Color(0xFF24242D)
private val OledVariant = Color(0xFF16161C)

/**
 * Derives a restrained-chroma Prism-inspired [ColorScheme] from [baseScheme].
 *
 * When [seedArgb] is null, [pureBlack] is false, and [style] is [ThemeColorStyle.VIVID],
 * returns [baseScheme] unchanged so existing default themes remain 100% intact.
 */
fun derivePrismColorScheme(
    baseScheme: ColorScheme,
    seedArgb: Long?,
    isDark: Boolean,
    style: ThemeColorStyle,
    pureBlack: Boolean
): ColorScheme {
    val applyPureBlack = pureBlack && isDark
    if (seedArgb == null && !applyPureBlack && style == ThemeColorStyle.VIVID) {
        return baseScheme
    }
    val hasCustomSeed = seedArgb != null

    if (style == ThemeColorStyle.MONOCHROME) {
        return deriveMonochromeScheme(baseScheme, isDark, applyPureBlack)
    }

    // Pure-black-only override on the default VIVID scheme keeps existing accent colors intact.
    if (!hasCustomSeed && style == ThemeColorStyle.VIVID && applyPureBlack) {
        val onBg = ensureContrast(baseScheme.onBackground, Color.Black, 7.0f)
        val onSurf = ensureContrast(baseScheme.onSurface, Color.Black, 7.0f)
        val onSurfVar = ensureContrast(baseScheme.onSurfaceVariant, OledContainer, 4.5f)
        return baseScheme.copy(
            background = Color.Black,
            surface = Color.Black,
            onBackground = onBg,
            onSurface = onSurf,
            onSurfaceVariant = onSurfVar,
            surfaceVariant = OledVariant,
            surfaceContainerLowest = OledLowest,
            surfaceContainerLow = OledLow,
            surfaceContainer = OledContainer,
            surfaceContainerHigh = OledHigh,
            surfaceContainerHighest = OledHighest,
            outlineVariant = Color(0xFF24242C)
        )
    }

    val seedColor = if (hasCustomSeed) {
        Color((seedArgb!! or 0xFF000000L).toInt())
    } else {
        baseScheme.primary
    }
    val seedHsl = toHsl(seedColor)
    val isAchromaticSeed = seedHsl.s < 0.08f

    // Restrained surface ramp: keep neutral paper/card chroma low so surfaces never look muddy.
    val tintColor = if (isAchromaticSeed) {
        if (isDark) Color(0xFF8E8E98) else Color(0xFF70707A)
    } else {
        fromHsl(seedHsl.h, min(seedHsl.s, 0.55f), if (isDark) 0.42f else 0.52f)
    }
    val surfaceTintAmount = when (style) {
        ThemeColorStyle.VIVID -> if (hasCustomSeed) 0.014f else 0f
        ThemeColorStyle.TINTED -> if (isDark) 0.065f else 0.052f
        ThemeColorStyle.SOFT -> if (isDark) 0.032f else 0.026f
        ThemeColorStyle.MONOCHROME -> 0f
    }

    val background: Color
    val surface: Color
    val surfaceVariant: Color
    val containerLowest: Color
    val containerLow: Color
    val container: Color
    val containerHigh: Color
    val containerHighest: Color
    val outline: Color
    val outlineVariant: Color

    if (applyPureBlack) {
        val oledTint = if (style == ThemeColorStyle.TINTED) 0.055f else 0f
        background = Color.Black
        surface = Color.Black
        containerLowest = OledLowest
        containerLow = if (oledTint > 0f) lerp(OledLow, tintColor, oledTint * 0.7f) else OledLow
        container = if (oledTint > 0f) lerp(OledContainer, tintColor, oledTint) else OledContainer
        containerHigh = if (oledTint > 0f) lerp(OledHigh, tintColor, oledTint * 1.15f) else OledHigh
        containerHighest = if (oledTint > 0f) lerp(OledHighest, tintColor, oledTint * 1.25f) else OledHighest
        surfaceVariant = if (oledTint > 0f) lerp(OledVariant, tintColor, oledTint) else OledVariant
        outline = lerp(Color(0xFF646470), tintColor, oledTint * 1.5f)
        outlineVariant = lerp(Color(0xFF24242C), tintColor, oledTint * 1.5f)
    } else if (isDark) {
        background = lerp(Color(0xFF050505), tintColor, surfaceTintAmount)
        surface = lerp(Color(0xFF050505), tintColor, surfaceTintAmount)
        containerLowest = lerp(Color(0xFF050505), tintColor, surfaceTintAmount * 0.6f)
        containerLow = lerp(Color(0xFF0C0C0E), tintColor, surfaceTintAmount * 0.9f)
        container = lerp(Color(0xFF141416), tintColor, surfaceTintAmount * 1.1f)
        containerHigh = lerp(Color(0xFF222326), tintColor, surfaceTintAmount * 1.25f)
        containerHighest = lerp(Color(0xFF38393B), tintColor, surfaceTintAmount * 1.4f)
        surfaceVariant = lerp(Color(0xFF222326), tintColor, surfaceTintAmount * 1.15f)
        outline = lerp(Color(0xFF6A6A76), tintColor, surfaceTintAmount * 1.6f)
        outlineVariant = lerp(Color(0xFF232428), tintColor, surfaceTintAmount * 1.5f)
    } else {
        background = lerp(Color(0xFFFCFCFC), tintColor, surfaceTintAmount)
        surface = lerp(Color(0xFFFCFCFC), tintColor, surfaceTintAmount)
        containerLowest = lerp(Color.White, tintColor, surfaceTintAmount * 0.35f)
        containerLow = lerp(Color(0xFFF5F6F8), tintColor, surfaceTintAmount * 0.85f)
        container = lerp(Color(0xFFF0F1F4), tintColor, surfaceTintAmount * 1.05f)
        containerHigh = lerp(Color(0xFFE9EAEE), tintColor, surfaceTintAmount * 1.2f)
        containerHighest = lerp(Color(0xFFE0E1E3), tintColor, surfaceTintAmount * 1.35f)
        surfaceVariant = lerp(Color(0xFFF0F1F4), tintColor, surfaceTintAmount * 1.1f)
        outline = lerp(Color(0xFF838390), tintColor, surfaceTintAmount * 1.5f)
        outlineVariant = lerp(Color(0xFFE6E7EA), tintColor, surfaceTintAmount * 1.4f)
    }

    val onBackground = ensureContrast(
        if (isDark) Color(0xFFF4F4F8) else Color(0xFF121216),
        background,
        7.0f
    )
    val onSurface = ensureContrast(
        if (isDark) Color(0xFFF4F4F8) else Color(0xFF121216),
        surface,
        7.0f
    )
    val onSurfaceVariant = ensureContrast(
        lerp(if (isDark) Color(0xFFA5A5B2) else Color(0xFF555562), tintColor, surfaceTintAmount * 1.2f),
        container,
        4.5f
    )

    // Derive primary accent + restrained neutral-aligned secondary/tertiary (single-accent 2-tone discipline).
    val isCalibratedMetaBlue = seedArgb == META_BLUE_ACCENT_SEED && style == ThemeColorStyle.VIVID
    val whitePreferred = !isAchromaticSeed && prefersWhiteOnAccent(seedHsl)
    val primary = when {
        isCalibratedMetaBlue -> if (isDark) Color(0xFF0070EC) else Color(0xFF0064D4)
        !hasCustomSeed && isAchromaticSeed -> if (isDark) Color(0xFFE8E8EE) else Color(0xFF1C1C21)
        else -> tuneAccent(seedHsl, isDark, style, hueShift = 0f, satScale = 1f, preferWhite = whitePreferred)
    }
    val adjustedPrimary = if (isCalibratedMetaBlue) {
        primary
    } else {
        ensureReadablePrimary(primary, isDark, preferWhite = whitePreferred)
    }
    val onPrimary = if (isCalibratedMetaBlue) PureWhite else pickOnColor(adjustedPrimary, preferWhite = whitePreferred)

    val primaryContainerMix = when (style) {
        ThemeColorStyle.SOFT -> if (isDark) 0.22f else 0.14f
        ThemeColorStyle.TINTED -> if (isDark) 0.30f else 0.20f
        else -> if (isDark) 0.28f else 0.18f
    }
    val primaryContainer = lerp(container, adjustedPrimary, primaryContainerMix)
    val onPrimaryContainer = ensureContrast(
        lerp(adjustedPrimary, if (isDark) PureWhite else PureInk, if (isDark) 0.58f else 0.52f),
        primaryContainer,
        4.5f
    )

    // Keep secondary neutral so secondary actions never compete with the single primary accent.
    val secondaryBase = if (isDark) Color(0xFFB8B9C2) else Color(0xFF4A4B54)
    val adjustedSecondary = ensureReadablePrimary(
        lerp(secondaryBase, tintColor, surfaceTintAmount * 1.2f),
        isDark,
        preferWhite = !isDark
    )
    val onSecondary = pickOnColor(adjustedSecondary, preferWhite = !isDark)
    val secondaryContainer = containerHigh
    val onSecondaryContainer = ensureContrast(onSurface, secondaryContainer, 4.5f)

    // Keep tertiary aligned with the primary hue at softer saturation instead of introducing an unrelated hue.
    val tertiary = if (!hasCustomSeed && isAchromaticSeed) {
        if (isDark) Color(0xFF9E9EAA) else Color(0xFF63636E)
    } else {
        tuneAccent(seedHsl, isDark, style, hueShift = 0f, satScale = 0.62f, preferWhite = whitePreferred)
    }
    val adjustedTertiary = ensureReadablePrimary(tertiary, isDark, preferWhite = whitePreferred)
    val onTertiary = pickOnColor(adjustedTertiary, preferWhite = whitePreferred)
    val tertiaryContainer = lerp(container, adjustedTertiary, if (isDark) 0.20f else 0.13f)
    val onTertiaryContainer = ensureContrast(
        lerp(adjustedTertiary, if (isDark) PureWhite else PureInk, if (isDark) 0.58f else 0.52f),
        tertiaryContainer,
        4.5f
    )

    val inverseSurface = onSurface
    val inverseOnSurface = ensureContrast(surface, inverseSurface, 7.0f)
    val inversePrimary = ensureContrast(
        tuneAccent(seedHsl, !isDark, style, hueShift = 0f, satScale = 0.9f, preferWhite = whitePreferred),
        inverseSurface,
        4.5f
    )

    return baseScheme.copy(
        primary = adjustedPrimary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        inversePrimary = inversePrimary,
        secondary = adjustedSecondary,
        onSecondary = onSecondary,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        tertiary = adjustedTertiary,
        onTertiary = onTertiary,
        tertiaryContainer = tertiaryContainer,
        onTertiaryContainer = onTertiaryContainer,
        background = background,
        onBackground = onBackground,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = surfaceVariant,
        onSurfaceVariant = onSurfaceVariant,
        surfaceTint = Color.Transparent,
        inverseSurface = inverseSurface,
        inverseOnSurface = inverseOnSurface,
        outline = outline,
        outlineVariant = outlineVariant,
        surfaceContainerLowest = containerLowest,
        surfaceContainerLow = containerLow,
        surfaceContainer = container,
        surfaceContainerHigh = containerHigh,
        surfaceContainerHighest = containerHighest
    )
}

/**
 * Derives semantic rounded-tile icon fills for grouped settings rows,
 * adapting to dark mode and [ThemeColorStyle].
 */
fun deriveSettingsGlyphPalette(
    scheme: ColorScheme,
    isDark: Boolean,
    style: ThemeColorStyle
): SettingsGlyphPalette {
    val neutralFill = SettingsGlyphFill(
        container = scheme.surfaceContainerHigh,
        content = ensureContrast(scheme.onSurface, scheme.surfaceContainerHigh, 4.5f)
    )

    if (style == ThemeColorStyle.MONOCHROME) {
        val primaryFill = SettingsGlyphFill(
            container = scheme.primaryContainer,
            content = ensureContrast(scheme.onPrimaryContainer, scheme.primaryContainer, 4.5f)
        )
        val monoTile = SettingsGlyphFill(
            container = scheme.surfaceContainerHighest,
            content = ensureContrast(scheme.onSurface, scheme.surfaceContainerHighest, 4.5f)
        )
        return SettingsGlyphPalette(
            connection = monoTile,
            data = monoTile,
            settings = primaryFill,
            system = monoTile,
            neutral = neutralFill
        )
    }

    val connectionBase = if (isDark) Color(0xFF60A5FA) else Color(0xFF2563EB)
    val dataBase = if (isDark) Color(0xFF34D399) else Color(0xFF059669)
    val settingsBase = scheme.primary
    val systemBase = if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)

    return SettingsGlyphPalette(
        connection = buildGlyphFill(connectionBase, scheme, isDark, style),
        data = buildGlyphFill(dataBase, scheme, isDark, style),
        settings = buildGlyphFill(settingsBase, scheme, isDark, style),
        system = buildGlyphFill(systemBase, scheme, isDark, style),
        neutral = neutralFill
    )
}

private fun buildGlyphFill(
    accent: Color,
    scheme: ColorScheme,
    isDark: Boolean,
    style: ThemeColorStyle
): SettingsGlyphFill {
    val hsl = toHsl(accent)
    val tuned = when (style) {
        ThemeColorStyle.SOFT -> fromHsl(
            hsl.h,
            hsl.s * 0.55f,
            if (isDark) hsl.l.coerceIn(0.60f, 0.74f) else hsl.l.coerceIn(0.36f, 0.48f)
        )
        ThemeColorStyle.TINTED -> fromHsl(
            hsl.h,
            hsl.s * 0.85f,
            if (isDark) hsl.l.coerceIn(0.60f, 0.74f) else hsl.l.coerceIn(0.34f, 0.46f)
        )
        else -> accent
    }
    val containerMix = when (style) {
        ThemeColorStyle.SOFT -> if (isDark) 0.16f else 0.11f
        ThemeColorStyle.TINTED -> if (isDark) 0.22f else 0.14f
        else -> if (isDark) 0.24f else 0.15f
    }
    val container = lerp(scheme.surfaceContainer, tuned, containerMix)
    val fgCandidate = if (isDark) {
        lerp(tuned, PureWhite, 0.22f)
    } else {
        lerp(tuned, PureInk, 0.16f)
    }
    val content = ensureContrast(fgCandidate, container, 4.5f)
    return SettingsGlyphFill(container = container, content = content)
}

private fun deriveMonochromeScheme(
    baseScheme: ColorScheme,
    isDark: Boolean,
    pureBlack: Boolean
): ColorScheme {
    return if (isDark) {
        val bg = if (pureBlack) Color.Black else Color(0xFF101010)
        val surf = if (pureBlack) Color.Black else Color(0xFF101010)
        val cLowest = if (pureBlack) Color(0xFF000000) else Color(0xFF0A0A0A)
        val cLow = if (pureBlack) Color(0xFF0A0A0A) else Color(0xFF161616)
        val cMid = if (pureBlack) Color(0xFF121212) else Color(0xFF1C1C1C)
        val cHigh = if (pureBlack) Color(0xFF1A1A1A) else Color(0xFF242424)
        val cHighest = if (pureBlack) Color(0xFF222222) else Color(0xFF2D2D2D)
        val surfVar = if (pureBlack) Color(0xFF151515) else Color(0xFF1F1F1F)
        baseScheme.copy(
            primary = Color(0xFFF2F2F2),
            onPrimary = Color(0xFF111111),
            primaryContainer = Color(0xFF2B2B2B),
            onPrimaryContainer = Color(0xFFF2F2F2),
            inversePrimary = Color(0xFF1C1C1C),
            secondary = Color(0xFFC4C4C4),
            onSecondary = Color(0xFF141414),
            secondaryContainer = Color(0xFF242424),
            onSecondaryContainer = Color(0xFFE5E5E5),
            tertiary = Color(0xFF9E9E9E),
            onTertiary = Color(0xFF141414),
            tertiaryContainer = Color(0xFF1F1F1F),
            onTertiaryContainer = Color(0xFFD6D6D6),
            background = bg,
            onBackground = Color(0xFFF4F4F4),
            surface = surf,
            onSurface = Color(0xFFF4F4F4),
            surfaceVariant = surfVar,
            onSurfaceVariant = Color(0xFFA8A8A8),
            surfaceTint = Color.Transparent,
            inverseSurface = Color(0xFFF4F4F4),
            inverseOnSurface = Color(0xFF121212),
            outline = Color(0xFF6E6E6E),
            outlineVariant = Color(0xFF2C2C2C),
            surfaceContainerLowest = cLowest,
            surfaceContainerLow = cLow,
            surfaceContainer = cMid,
            surfaceContainerHigh = cHigh,
            surfaceContainerHighest = cHighest
        )
    } else {
        baseScheme.copy(
            primary = Color(0xFF141414),
            onPrimary = Color.White,
            primaryContainer = Color(0xFFE6E6E6),
            onPrimaryContainer = Color(0xFF141414),
            inversePrimary = Color(0xFFE4E4E4),
            secondary = Color(0xFF454545),
            onSecondary = Color.White,
            secondaryContainer = Color(0xFFEEEEEE),
            onSecondaryContainer = Color(0xFF1F1F1F),
            tertiary = Color(0xFF636363),
            onTertiary = Color.White,
            tertiaryContainer = Color(0xFFF2F2F2),
            onTertiaryContainer = Color(0xFF292929),
            background = Color(0xFFF7F7F7),
            onBackground = Color(0xFF121212),
            surface = Color(0xFFF7F7F7),
            onSurface = Color(0xFF121212),
            surfaceVariant = Color(0xFFECECEC),
            onSurfaceVariant = Color(0xFF575757),
            surfaceTint = Color.Transparent,
            inverseSurface = Color(0xFF161616),
            inverseOnSurface = Color(0xFFF5F5F5),
            outline = Color(0xFF8A8A8A),
            outlineVariant = Color(0xFFD8D8D8),
            surfaceContainerLowest = Color.White,
            surfaceContainerLow = Color(0xFFF2F2F2),
            surfaceContainer = Color(0xFFEAEAEA),
            surfaceContainerHigh = Color(0xFFE2E2E2),
            surfaceContainerHighest = Color(0xFFDADADA)
        )
    }
}

private data class Hsl(val h: Float, val s: Float, val l: Float)

private fun toHsl(color: Color): Hsl {
    val r = color.red
    val g = color.green
    val b = color.blue
    val maxVal = max(r, max(g, b))
    val minVal = min(r, min(g, b))
    val l = (maxVal + minVal) * 0.5f
    val d = maxVal - minVal
    if (d < 1e-5f) return Hsl(0f, 0f, l)
    val s = if (l > 0.5f) d / (2f - maxVal - minVal) else d / (maxVal + minVal)
    val hRaw = when (maxVal) {
        r -> ((g - b) / d) + (if (g < b) 6f else 0f)
        g -> ((b - r) / d) + 2f
        else -> ((r - g) / d) + 4f
    }
    return Hsl(((hRaw * 60f) % 360f + 360f) % 360f, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
}

private fun fromHsl(h: Float, s: Float, l: Float): Color {
    val hue = ((h % 360f) + 360f) % 360f
    val sat = s.coerceIn(0f, 1f)
    val lig = l.coerceIn(0f, 1f)
    val c = (1f - abs(2f * lig - 1f)) * sat
    val x = c * (1f - abs(((hue / 60f) % 2f) - 1f))
    val m = lig - c * 0.5f
    val (r1, g1, b1) = when {
        hue < 60f -> Triple(c, x, 0f)
        hue < 120f -> Triple(x, c, 0f)
        hue < 180f -> Triple(0f, c, x)
        hue < 240f -> Triple(0f, x, c)
        hue < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Color(
        red = (r1 + m).coerceIn(0f, 1f),
        green = (g1 + m).coerceIn(0f, 1f),
        blue = (b1 + m).coerceIn(0f, 1f),
        alpha = 1f
    )
}

/**
 * Cool/deep saturated hue families (red, pink, purple, indigo, blue) are optically expected to carry
 * crisp white labels in both light and dark modes; naturally luminous hues (orange, yellow, green, gray)
 * carry near-black ink so they remain vibrant without turning muddy.
 */
private fun prefersWhiteOnAccent(seed: Hsl): Boolean {
    if (seed.s < 0.08f) return false
    return (seed.h >= 325f || seed.h <= 14f) || (seed.h in 195f..325f)
}

private fun tuneAccent(
    seed: Hsl,
    isDark: Boolean,
    style: ThemeColorStyle,
    hueShift: Float,
    satScale: Float,
    preferWhite: Boolean = false
): Color {
    val hue = seed.h + hueShift
    val isNeutral = seed.s < 0.08f
    val targetSat = if (isNeutral) {
        seed.s
    } else {
        val baseSat = when (style) {
            ThemeColorStyle.VIVID -> seed.s.coerceIn(0.45f, 0.95f)
            ThemeColorStyle.TINTED -> (seed.s * 0.86f).coerceIn(0.36f, 0.82f)
            ThemeColorStyle.SOFT -> (seed.s * 0.54f).coerceIn(0.20f, 0.50f)
            ThemeColorStyle.MONOCHROME -> 0f
        }
        (baseSat * satScale).coerceIn(0f, 0.95f)
    }
    val targetLightness = if (preferWhite && style != ThemeColorStyle.MONOCHROME) {
        when (style) {
            ThemeColorStyle.VIVID -> if (isDark) (seed.l + 0.04f).coerceIn(0.42f, 0.49f) else seed.l.coerceIn(0.36f, 0.46f)
            ThemeColorStyle.TINTED -> if (isDark) (seed.l + 0.03f).coerceIn(0.42f, 0.48f) else seed.l.coerceIn(0.36f, 0.45f)
            ThemeColorStyle.SOFT -> if (isDark) (seed.l + 0.02f).coerceIn(0.40f, 0.46f) else seed.l.coerceIn(0.38f, 0.46f)
            ThemeColorStyle.MONOCHROME -> if (isDark) 0.92f else 0.10f
        }
    } else {
        when (style) {
            ThemeColorStyle.VIVID -> if (isDark) seed.l.coerceIn(0.58f, 0.72f) else seed.l.coerceIn(0.48f, 0.58f)
            ThemeColorStyle.TINTED -> if (isDark) seed.l.coerceIn(0.60f, 0.73f) else seed.l.coerceIn(0.48f, 0.58f)
            ThemeColorStyle.SOFT -> if (isDark) seed.l.coerceIn(0.62f, 0.75f) else seed.l.coerceIn(0.50f, 0.60f)
            ThemeColorStyle.MONOCHROME -> if (isDark) 0.92f else 0.10f
        }
    }
    return fromHsl(hue, targetSat, targetLightness)
}

private fun pickOnColor(background: Color, preferWhite: Boolean = false): Color {
    if (preferWhite && ThemeTokens.contrast(background, PureWhite) >= 4.5f) {
        return PureWhite
    }
    return if (ThemeTokens.contrast(background, PureInk) >= ThemeTokens.contrast(background, PureWhite)) {
        PureInk
    } else {
        PureWhite
    }
}

/**
 * Ensures [color] has at least 4.5:1 contrast against its optimal on-color (white or near-black),
 * nudging lightness along the intended contrast polarity so white-text accents never bleach into
 * pastel-with-black-text.
 */
private fun ensureReadablePrimary(color: Color, isDark: Boolean, preferWhite: Boolean = false): Color {
    val targetOn = if (preferWhite) PureWhite else pickOnColor(color)
    if (ThemeTokens.contrast(color, targetOn) >= 4.5f) return color
    val hsl = toHsl(color)
    val direction = if (preferWhite) -1f else if (isDark) 1f else -1f
    var l = hsl.l
    repeat(20) {
        l = (l + direction * 0.02f).coerceIn(0.14f, 0.88f)
        val candidate = fromHsl(hsl.h, hsl.s, l)
        val checkOn = if (preferWhite) PureWhite else pickOnColor(candidate)
        if (ThemeTokens.contrast(candidate, checkOn) >= 4.5f) {
            return candidate
        }
    }
    return fromHsl(hsl.h, hsl.s, l)
}

private fun ensureContrast(foreground: Color, background: Color, minRatio: Float): Color {
    if (ThemeTokens.contrast(foreground, background) >= minRatio) return foreground
    val target = if (background.luminance() < 0.45f) PureWhite else PureInk
    for (step in 1..12) {
        val candidate = lerp(foreground, target, step / 12f)
        if (ThemeTokens.contrast(candidate, background) >= minRatio) {
            return candidate
        }
    }
    return target
}
