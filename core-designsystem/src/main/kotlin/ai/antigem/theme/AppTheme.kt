package ai.antigem.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import java.util.HexFormat

/**
 * One app theme: a name, whether it is dark, and its colors by token (see [ThemeTokens]).
 *
 * Built-in themes carry their own colors. A custom theme (made in the app or by a model through theme_mcp) stores only
 * what it changes on top of [base]; everything else comes from the base, and colors that depend on a changed one
 * (e.g. the primary container on a new primary) are worked out again ([ThemeTokens.derive]).
 */
data class AppTheme(
    val id: String,
    val name: String,
    val dark: Boolean,
    val about: String = "",
    val builtIn: Boolean = false,
    /** Custom themes: the theme they build on. */
    val base: String? = null,
    /** Token → ARGB. Built-in: the theme's colors. Custom: only the changed ones. */
    val colors: Map<String, Long> = emptyMap()
)

/** Every color a theme can set, with what it is used for. */
object ThemeTokens {
    class Token(val key: String, val group: String, val about: String)

    /** Material color slots (the whole UI reads these). */
    val material = listOf(
        Token("primary", "accent", "Main accent: buttons, selected items, links, the send button, active icons"),
        Token("on_primary", "accent", "Text and icons on primary"),
        Token("primary_container", "accent", "Soft accent fill (selected chips, highlighted rows)"),
        Token("on_primary_container", "accent", "Text on primary_container"),
        Token("secondary", "accent", "Second accent (pressed / darker accent, secondary buttons)"),
        Token("on_secondary", "accent", "Text on secondary"),
        Token("secondary_container", "accent", "Soft fill of the second accent"),
        Token("on_secondary_container", "accent", "Text on secondary_container"),
        Token("tertiary", "accent", "Third accent (badges, special highlights)"),
        Token("on_tertiary", "accent", "Text on tertiary"),
        Token("tertiary_container", "accent", "Soft fill of the third accent"),
        Token("on_tertiary_container", "accent", "Text on tertiary_container"),
        Token("background", "surface", "Screen background behind everything"),
        Token("on_background", "text", "Main text on the background"),
        Token("surface", "surface", "Default surface (top bars, sheets, the chat area)"),
        Token("on_surface", "text", "Main text on surfaces (used almost everywhere)"),
        Token("surface_variant", "surface", "Raised or tinted surface (inputs, chips, user message bubble)"),
        Token("on_surface_variant", "text", "Secondary text and icons (hints, captions, inactive icons)"),
        Token("surface_container_lowest", "surface", "Lowest container level"),
        Token("surface_container_low", "surface", "Low container level"),
        Token("surface_container", "surface", "Container level (menus, cards)"),
        Token("surface_container_high", "surface", "High container level (dialogs, raised menus)"),
        Token("surface_container_highest", "surface", "Highest container level"),
        Token("outline", "line", "Strong borders (text fields, outlined buttons)"),
        Token("outline_variant", "line", "Subtle dividers and card borders"),
        Token("error", "status", "Errors (Material components)"),
        Token("on_error", "status", "Text on error"),
        Token("error_container", "status", "Soft error fill"),
        Token("on_error_container", "status", "Text on error_container"),
        Token("inverse_surface", "surface", "Snackbars and toasts background"),
        Token("inverse_on_surface", "text", "Text on inverse_surface"),
        Token("inverse_primary", "accent", "Accent on inverse_surface")
    )

    /** AntiGem's own colors (cards, chat, code, status). */
    val app = listOf(
        Token("card", "surface", "Cards and panels (settings cards, pickers, bottom sheets)"),
        Token("selected_surface", "surface", "Selected row / item surface"),
        Token("text_secondary", "text", "Secondary text in Agclio's own screens"),
        Token("text_tertiary", "text", "Auxiliary / muted caption text"),
        Token("user_bubble", "chat", "Your messages in the chat"),
        Token("thinking_bg", "chat", "Thinking / summary blocks in the chat"),
        Token("code_bg", "code", "Code block background in chats"),
        Token("code_text", "code", "Plain code text on code_bg"),
        Token("success", "status", "Success, running OK, online, positive quota"),
        Token("warning", "status", "Warnings, waiting, quota running low"),
        Token("danger", "status", "Failures, stop and delete buttons, offline"),
        Token("info", "status", "Information, links to other places, the browser accent"),
        Token("accent_alt", "accent", "Extra accent for special features (purple by default)"),
        Token("syntax_keyword", "code", "Code: keywords (if, fun, class)"),
        Token("syntax_type", "code", "Code: types and class names"),
        Token("syntax_string", "code", "Code: strings"),
        Token("syntax_number", "code", "Code: numbers"),
        Token("syntax_comment", "code", "Code: comments"),
        Token("syntax_function", "code", "Code: function names"),
        Token("syntax_annotation", "code", "Code: annotations and decorators"),
        Token("syntax_punctuation", "code", "Code: punctuation and operators"),
        Token("syntax_control", "code", "Code: control keywords (return, if, for); default = syntax_keyword"),
        Token("syntax_tag", "code", "Code: HTML/XML tags"),
        Token("syntax_attribute", "code", "Code: attributes and properties"),
        Token("border", "line", "Borders of cards, inputs and chips in Agclio's own screens"),
        Token("fill", "surface", "Subtle fills: icon circles, inactive chips, hovered rows"),
        Token("success_container", "status", "Soft success background (added files, OK banners)"),
        Token("warning_container", "status", "Soft warning background (modified files, notices)"),
        Token("danger_container", "status", "Soft danger background (errors, deleted files)"),
        Token("info_container", "status", "Soft info background (tips, renamed files)"),
        Token("accent_indigo", "accent", "Decorative indigo (backups, some settings groups)"),
        Token("accent_teal", "accent", "Decorative teal / cyan (utilities, tools)"),
        Token("accent_pink", "accent", "Decorative pink"),
        Token("editor_bg", "editor", "IDE editor, diff and log viewers background"),
        Token("editor_panel", "editor", "IDE side panels, tab bar, toolbars"),
        Token("editor_text", "editor", "IDE plain text"),
        Token("editor_muted", "editor", "IDE line numbers and hints"),
        Token("editor_border", "editor", "IDE borders and separators"),
        Token("editor_selection", "editor", "IDE selection and search matches"),
        Token("editor_line", "editor", "IDE current line / inactive tab"),
        Token("editor_added_bg", "editor", "Diff: added line background"),
        Token("editor_added_text", "editor", "Diff: added line text"),
        Token("editor_removed_bg", "editor", "Diff: removed line background"),
        Token("editor_removed_text", "editor", "Diff: removed line text"),
        Token("editor_info_bg", "editor", "Diff: hunk header background"),
        Token("editor_info_text", "editor", "Diff: hunk header text"),
        Token("terminal_bg", "terminal", "Terminal background"),
        Token("terminal_fg", "terminal", "Terminal text"),
        Token("terminal_cursor", "terminal", "Terminal cursor")
    ) + (0..15).map { Token("ansi_$it", "terminal", "Terminal ANSI color $it (" + ansiNames[it] + ")") }

    private val ansiNames get() = listOf("black", "red", "green", "yellow", "blue", "magenta", "cyan", "white",
        "bright black", "bright red", "bright green", "bright yellow", "bright blue", "bright magenta", "bright cyan", "bright white")

    val all = material + app
    val keys: Set<String> = all.map { it.key }.toSet()
    private val materialKeys = material.map { it.key }.toSet()
    fun isMaterial(key: String) = key in materialKeys

    /** The colors a new theme should set; the rest is worked out from them. */
    val seeds = listOf(
        "background", "surface", "card", "surface_variant", "on_background", "on_surface_variant",
        "primary", "secondary", "tertiary", "success", "warning", "danger", "info", "code_bg",
        "syntax_keyword", "syntax_type", "syntax_string", "syntax_number", "syntax_comment", "syntax_function",
        "syntax_annotation", "syntax_punctuation"
    )

    // ---------------------------------------------------------------- deriving dependent colors

    private val White = Color.White
    private val Black = Color(0xFF111111)

    /** Text color for a fill: whichever of near-black and white reads better on it. */
    fun on(c: Color): Color = if (contrast(c, Black) >= contrast(c, White)) Black else White

    private class Rule(val key: String, val sources: List<String>, val compute: (Map<String, Long>, Boolean) -> Color)

    private fun Map<String, Long>.c(key: String) = Color(getValue(key).toInt())

    private val rules = listOf(
        Rule("on_primary", listOf("primary")) { m, _ -> on(m.c("primary")) },
        Rule("primary_container", listOf("primary", "surface")) { m, d -> lerp(m.c("surface"), m.c("primary"), if (d) 0.30f else 0.18f) },
        Rule("on_primary_container", listOf("primary")) { m, d -> lerp(m.c("primary"), if (d) White else Black, if (d) 0.35f else 0.45f) },
        Rule("inverse_primary", listOf("primary")) { m, _ -> m.c("primary") },
        Rule("on_secondary", listOf("secondary")) { m, _ -> on(m.c("secondary")) },
        Rule("secondary_container", listOf("secondary", "surface")) { m, d -> lerp(m.c("surface"), m.c("secondary"), if (d) 0.30f else 0.18f) },
        Rule("on_secondary_container", listOf("secondary")) { m, d -> lerp(m.c("secondary"), if (d) White else Black, if (d) 0.35f else 0.45f) },
        Rule("on_tertiary", listOf("tertiary")) { m, _ -> on(m.c("tertiary")) },
        Rule("tertiary_container", listOf("tertiary", "surface")) { m, d -> lerp(m.c("surface"), m.c("tertiary"), if (d) 0.30f else 0.18f) },
        Rule("on_tertiary_container", listOf("tertiary")) { m, d -> lerp(m.c("tertiary"), if (d) White else Black, if (d) 0.35f else 0.45f) },
        Rule("on_surface", listOf("on_background")) { m, _ -> m.c("on_background") },
        Rule("text_secondary", listOf("on_surface_variant")) { m, _ -> m.c("on_surface_variant") },
        Rule("text_tertiary", listOf("on_surface_variant", "background")) { m, _ -> lerp(m.c("on_surface_variant"), m.c("background"), 0.22f) },
        Rule("selected_surface", listOf("surface_variant", "on_background")) { m, d -> lerp(m.c("surface_variant"), m.c("on_background"), if (d) 0.08f else 0.05f) },
        Rule("outline", listOf("on_surface_variant", "background")) { m, _ -> lerp(m.c("on_surface_variant"), m.c("background"), 0.25f) },
        Rule("outline_variant", listOf("on_background", "background")) { m, d -> lerp(m.c("background"), m.c("on_background"), if (d) 0.18f else 0.14f) },
        Rule("surface_container_lowest", listOf("background")) { m, d -> lerp(m.c("background"), if (d) Color.Black else White, if (d) 0.3f else 0.6f) },
        Rule("surface_container_low", listOf("background", "card")) { m, _ -> lerp(m.c("background"), m.c("card"), 0.5f) },
        Rule("surface_container", listOf("card")) { m, _ -> m.c("card") },
        Rule("surface_container_high", listOf("card", "on_background")) { m, d -> lerp(m.c("card"), m.c("on_background"), if (d) 0.06f else 0.04f) },
        Rule("surface_container_highest", listOf("card", "on_background")) { m, d -> lerp(m.c("card"), m.c("on_background"), if (d) 0.10f else 0.07f) },
        Rule("inverse_surface", listOf("on_background")) { m, _ -> m.c("on_background") },
        Rule("inverse_on_surface", listOf("background")) { m, _ -> m.c("background") },
        Rule("error", listOf("danger")) { m, _ -> m.c("danger") },
        Rule("on_error", listOf("danger")) { m, _ -> on(m.c("danger")) },
        Rule("error_container", listOf("danger", "surface")) { m, d -> lerp(m.c("surface"), m.c("danger"), if (d) 0.28f else 0.15f) },
        Rule("on_error_container", listOf("danger")) { m, d -> lerp(m.c("danger"), if (d) White else Black, if (d) 0.3f else 0.4f) },
        Rule("user_bubble", listOf("surface_variant")) { m, _ -> m.c("surface_variant") },
        Rule("thinking_bg", listOf("surface_variant", "background")) { m, _ -> lerp(m.c("surface_variant"), m.c("background"), 0.45f) },
        Rule("code_text", listOf("code_bg")) { m, _ -> if (m.c("code_bg").luminance() < 0.5f) Color(0xFFE6E6E6) else Color(0xFF1F2328) },
        Rule("accent_alt", listOf("tertiary")) { m, _ -> m.c("tertiary") },
        Rule("syntax_control", listOf("syntax_keyword")) { m, _ -> m.c("syntax_keyword") },
        Rule("syntax_tag", listOf("syntax_function")) { m, _ -> m.c("syntax_function") },
        Rule("syntax_attribute", listOf("syntax_type")) { m, _ -> m.c("syntax_type") },
        Rule("border", listOf("card", "on_background")) { m, d -> lerp(m.c("card"), m.c("on_background"), if (d) 0.14f else 0.11f) },
        Rule("fill", listOf("card", "on_background")) { m, d -> lerp(m.c("card"), m.c("on_background"), if (d) 0.07f else 0.05f) },
        Rule("success_container", listOf("success", "surface")) { m, d -> lerp(m.c("surface"), m.c("success"), if (d) 0.18f else 0.12f) },
        Rule("warning_container", listOf("warning", "surface")) { m, d -> lerp(m.c("surface"), m.c("warning"), if (d) 0.18f else 0.12f) },
        Rule("danger_container", listOf("danger", "surface")) { m, d -> lerp(m.c("surface"), m.c("danger"), if (d) 0.18f else 0.12f) },
        Rule("info_container", listOf("info", "surface")) { m, d -> lerp(m.c("surface"), m.c("info"), if (d) 0.18f else 0.12f) },
        Rule("accent_indigo", listOf("info", "accent_alt")) { m, _ -> lerp(m.c("info"), m.c("accent_alt"), 0.5f) },
        Rule("accent_teal", listOf("info", "success")) { m, _ -> lerp(m.c("info"), m.c("success"), 0.45f) },
        Rule("accent_pink", listOf("danger", "accent_alt")) { m, _ -> lerp(m.c("danger"), m.c("accent_alt"), 0.4f) },
        Rule("editor_bg", listOf("code_bg")) { m, _ -> m.c("code_bg") },
        Rule("editor_text", listOf("code_text")) { m, _ -> m.c("code_text") },
        Rule("editor_panel", listOf("editor_bg", "editor_text")) { m, _ -> lerp(m.c("editor_bg"), m.c("editor_text"), 0.05f) },
        Rule("editor_line", listOf("editor_bg", "editor_text")) { m, _ -> lerp(m.c("editor_bg"), m.c("editor_text"), 0.08f) },
        Rule("editor_border", listOf("editor_bg", "editor_text")) { m, _ -> lerp(m.c("editor_bg"), m.c("editor_text"), 0.15f) },
        Rule("editor_muted", listOf("editor_bg", "editor_text")) { m, _ -> lerp(m.c("editor_bg"), m.c("editor_text"), 0.5f) },
        Rule("editor_selection", listOf("editor_bg", "primary")) { m, _ -> lerp(m.c("editor_bg"), m.c("primary"), 0.32f) },
        Rule("editor_added_bg", listOf("editor_bg", "success")) { m, _ -> lerp(m.c("editor_bg"), m.c("success"), 0.22f) },
        Rule("editor_added_text", listOf("editor_text", "success")) { m, _ -> lerp(m.c("success"), m.c("editor_text"), 0.5f) },
        Rule("editor_removed_bg", listOf("editor_bg", "danger")) { m, _ -> lerp(m.c("editor_bg"), m.c("danger"), 0.22f) },
        Rule("editor_removed_text", listOf("editor_text", "danger")) { m, _ -> lerp(m.c("danger"), m.c("editor_text"), 0.5f) },
        Rule("editor_info_bg", listOf("editor_bg", "info")) { m, _ -> lerp(m.c("editor_bg"), m.c("info"), 0.18f) },
        Rule("editor_info_text", listOf("editor_text", "info")) { m, _ -> lerp(m.c("info"), m.c("editor_text"), 0.3f) },
        Rule("terminal_bg", listOf("code_bg")) { m, _ -> m.c("code_bg") },
        Rule("terminal_fg", listOf("code_text")) { m, _ -> m.c("code_text") },
        Rule("terminal_cursor", listOf("primary")) { m, _ -> m.c("primary") },
        Rule("ansi_0", listOf("terminal_bg", "terminal_fg")) { m, _ -> lerp(m.c("terminal_bg"), m.c("terminal_fg"), 0.18f) },
        Rule("ansi_1", listOf("danger")) { m, _ -> m.c("danger") },
        Rule("ansi_2", listOf("success")) { m, _ -> m.c("success") },
        Rule("ansi_3", listOf("warning")) { m, _ -> m.c("warning") },
        Rule("ansi_4", listOf("info")) { m, _ -> m.c("info") },
        Rule("ansi_5", listOf("accent_alt")) { m, _ -> m.c("accent_alt") },
        Rule("ansi_6", listOf("accent_teal")) { m, _ -> m.c("accent_teal") },
        Rule("ansi_7", listOf("terminal_bg", "terminal_fg")) { m, _ -> lerp(m.c("terminal_fg"), m.c("terminal_bg"), 0.15f) },
        Rule("ansi_8", listOf("terminal_bg", "terminal_fg")) { m, _ -> lerp(m.c("terminal_bg"), m.c("terminal_fg"), 0.45f) },
        Rule("ansi_9", listOf("ansi_1")) { m, _ -> lerp(m.c("ansi_1"), White, 0.25f) },
        Rule("ansi_10", listOf("ansi_2")) { m, _ -> lerp(m.c("ansi_2"), White, 0.25f) },
        Rule("ansi_11", listOf("ansi_3")) { m, _ -> lerp(m.c("ansi_3"), White, 0.25f) },
        Rule("ansi_12", listOf("ansi_4")) { m, _ -> lerp(m.c("ansi_4"), White, 0.25f) },
        Rule("ansi_13", listOf("ansi_5")) { m, _ -> lerp(m.c("ansi_5"), White, 0.25f) },
        Rule("ansi_14", listOf("ansi_6")) { m, _ -> lerp(m.c("ansi_6"), White, 0.25f) },
        Rule("ansi_15", listOf("terminal_fg")) { m, _ -> m.c("terminal_fg") }
    )

    /**
     * Works out again every color that depends on one of [changed] (and was not set explicitly in [changed] itself),
     * in an order where a worked-out color can feed the next one.
     */
    fun derive(map: MutableMap<String, Long>, changed: Set<String>, dark: Boolean) {
        val touched = changed.toMutableSet()
        for (r in rules) {
            if (r.key in changed) continue
            if (r.sources.none { it in touched }) continue
            if (r.sources.any { it !in map }) continue
            map[r.key] = r.compute(map, dark).toArgb().toLong() and 0xFFFFFFFFL
            touched += r.key
        }
    }

    /** The Material color scheme of a resolved theme: slots it does not set stay at Material's own defaults. */
    fun scheme(colors: Map<String, Long>, dark: Boolean): ColorScheme {
        val b = if (dark) darkColorScheme() else lightColorScheme()
        fun c(k: String, d: Color) = colors[k]?.let { Color(it.toInt()) } ?: d
        return b.copy(
            primary = c("primary", b.primary), onPrimary = c("on_primary", b.onPrimary),
            primaryContainer = c("primary_container", b.primaryContainer), onPrimaryContainer = c("on_primary_container", b.onPrimaryContainer),
            inversePrimary = c("inverse_primary", b.inversePrimary),
            secondary = c("secondary", b.secondary), onSecondary = c("on_secondary", b.onSecondary),
            secondaryContainer = c("secondary_container", b.secondaryContainer), onSecondaryContainer = c("on_secondary_container", b.onSecondaryContainer),
            tertiary = c("tertiary", b.tertiary), onTertiary = c("on_tertiary", b.onTertiary),
            tertiaryContainer = c("tertiary_container", b.tertiaryContainer), onTertiaryContainer = c("on_tertiary_container", b.onTertiaryContainer),
            background = c("background", b.background), onBackground = c("on_background", b.onBackground),
            surface = c("surface", b.surface), onSurface = c("on_surface", b.onSurface),
            surfaceVariant = c("surface_variant", b.surfaceVariant), onSurfaceVariant = c("on_surface_variant", b.onSurfaceVariant),
            surfaceTint = Color.Transparent,
            inverseSurface = c("inverse_surface", b.inverseSurface), inverseOnSurface = c("inverse_on_surface", b.inverseOnSurface),
            error = c("error", b.error), onError = c("on_error", b.onError),
            errorContainer = c("error_container", b.errorContainer), onErrorContainer = c("on_error_container", b.onErrorContainer),
            outline = c("outline", b.outline), outlineVariant = c("outline_variant", b.outlineVariant),
            surfaceContainerLowest = c("surface_container_lowest", b.surfaceContainerLowest),
            surfaceContainerLow = c("surface_container_low", b.surfaceContainerLow),
            surfaceContainer = c("surface_container", b.surfaceContainer),
            surfaceContainerHigh = c("surface_container_high", b.surfaceContainerHigh),
            surfaceContainerHighest = c("surface_container_highest", b.surfaceContainerHighest)
        )
    }

    /** WCAG contrast ratio of two colors (1 = none, 21 = black on white). */
    fun contrast(a: Color, b: Color): Float {
        val la = a.luminance() + 0.05f
        val lb = b.luminance() + 0.05f
        return if (la > lb) la / lb else lb / la
    }

    /** Readability problems of a resolved theme, in plain words (empty = fine). */
    fun check(colors: Map<String, Long>): List<String> {
        fun c(k: String) = colors[k]?.let { Color(it.toInt()) }
        val pairs = listOf(
            Triple("on_background", "background", 4.5f), Triple("on_surface", "surface", 4.5f),
            Triple("on_surface", "card", 4.5f), Triple("on_surface_variant", "surface", 3f),
            Triple("text_secondary", "background", 3f), Triple("on_primary", "primary", 3f),
            Triple("primary", "background", 2.5f), Triple("on_surface", "user_bubble", 4.5f),
            Triple("code_text", "code_bg", 4.5f), Triple("syntax_comment", "code_bg", 2.5f),
            Triple("danger", "background", 2.5f), Triple("success", "background", 2.5f),
            Triple("editor_text", "editor_bg", 4.5f), Triple("editor_muted", "editor_bg", 2.5f),
            Triple("editor_added_text", "editor_added_bg", 4f), Triple("editor_removed_text", "editor_removed_bg", 4f),
            Triple("terminal_fg", "terminal_bg", 4.5f), Triple("on_background", "fill", 4.5f)
        )
        return pairs.mapNotNull { (fg, bg, min) ->
            val f = c(fg) ?: return@mapNotNull null
            val b = c(bg) ?: return@mapNotNull null
            val r = contrast(f, b)
            if (r < min) "$fg on $bg has contrast ${"%.1f".format(r)} (needs at least $min)" else null
        }
    }

    fun hex(argb: Long): String = "#${colorHex.toHexDigits(argb, 8)}"

    private val colorHex = HexFormat.of().withUpperCase()

    /** "#RRGGBB", "#AARRGGBB", "RRGGBB" or "0xAARRGGBB" → ARGB, or null. */
    fun parse(text: String): Long? {
        val t = text.trim()
        var start = if (t.startsWith('#')) 1 else 0
        if (t.startsWith("0x", start)) start += 2
        if (t.startsWith("0X", start)) start += 2
        val digits = t.length - start
        if (digits != 6 && digits != 8) return null
        for (i in start until t.length) if (!HexFormat.isHexDigit(t[i].code)) return null
        val v = HexFormat.fromHexDigitsToLong(t, start, t.length)
        return if (digits == 6) (0xFF000000L or v) else v
    }
}

/** The themes that come with the app: clean monochrome Light & Dark only. */
object BuiltInThemes {
    const val LIGHT_DEFAULT = "neutral_light"
    const val DARK_DEFAULT = "neutral_dark"
    const val NEUTRAL_LIGHT = "neutral_light"
    const val NEUTRAL_DARK = "neutral_dark"
    private const val BLUE_ACCENT_LIGHT = "blue_accent_light"
    private const val BLUE_ACCENT_DARK = "blue_accent_dark"

    /** How many themes at the top of each side's list are marked as recommended (the first is the default). */
    const val RECOMMENDED_COUNT = 1

    private val oneDarkSyntax = listOf(0xFFC678DD, 0xFFE5C07B, 0xFF98C379, 0xFFD19A66, 0xFF7F848E, 0xFF61AFEF, 0xFFE5C07B, 0xFFABB2BF)
    private val syntaxKeys = listOf("syntax_keyword", "syntax_type", "syntax_string", "syntax_number", "syntax_comment", "syntax_function", "syntax_annotation", "syntax_punctuation")

    /** iOS HIG-aligned stepped monochrome surfaces: true OLED black in dark mode, clean neutral light grays with zero warm cast. */
    private fun pureNeutral(dark: Boolean): AppTheme {
        val m = mutableMapOf<String, Long>()
        if (dark) {
            m["background"] = 0xFF000000
            m["surface"] = 0xFF000000
            m["card"] = 0xFF1C1C1E
            m["surface_variant"] = 0xFF2C2C2E
            m["selected_surface"] = 0xFF3A3A3C
            m["on_background"] = 0xFFFFFFFF
            m["on_surface_variant"] = 0xFFAEAEB2
            m["text_tertiary"] = 0xFF8E8E93
            m["primary"] = 0xFFFFFFFF
            m["on_primary"] = 0xFF000000
            m["secondary"] = 0xFFAEAEB2
            m["tertiary"] = 0xFF8E8E93
            m["success"] = 0xFF30D158
            m["warning"] = 0xFFFF9F0A
            m["danger"] = 0xFFFF453A
            m["info"] = 0xFFAEAEB2
            m["code_bg"] = 0xFF1C1C1E
            syntaxKeys.zip(oneDarkSyntax).forEach { (k, v) -> m[k] = v }
        } else {
            m["background"] = 0xFFF2F2F7
            m["surface"] = 0xFFFFFFFF
            m["card"] = 0xFFFFFFFF
            m["surface_variant"] = 0xFFF2F2F7
            m["selected_surface"] = 0xFFE5E5EA
            m["on_background"] = 0xFF000000
            m["on_surface_variant"] = 0xFF636366
            m["text_tertiary"] = 0xFF8E8E93
            m["primary"] = 0xFF000000
            m["on_primary"] = 0xFFFFFFFF
            m["secondary"] = 0xFF636366
            m["tertiary"] = 0xFF8E8E93
            m["success"] = 0xFF248A3D
            m["warning"] = 0xFFB25000
            m["danger"] = 0xFFD70015
            m["info"] = 0xFF636366
            m["code_bg"] = 0xFF1C1C1E
            syntaxKeys.zip(oneDarkSyntax).forEach { (k, v) -> m[k] = v }
        }
        ThemeTokens.derive(m, m.keys.toSet(), dark)
        if (dark) {
            m["border"] = 0xFF38383A
            m["outline_variant"] = 0xFF38383A
            m["fill"] = 0xFF2C2C2E
            m["primary_container"] = 0xFF2C2C2E
            m["on_primary_container"] = 0xFFFFFFFF
            m["user_bubble"] = 0xFF2C2C2E
            m["surface_container_lowest"] = 0xFF000000
            m["surface_container_low"] = 0xFF000000
            m["surface_container"] = 0xFF1C1C1E
            m["surface_container_high"] = 0xFF2C2C2E
            m["surface_container_highest"] = 0xFF3A3A3C
        } else {
            m["border"] = 0xFFE5E5EA
            m["outline_variant"] = 0xFFE5E5EA
            m["fill"] = 0xFFEFEFF4
            m["primary_container"] = 0xFFE5E5EA
            m["on_primary_container"] = 0xFF000000
            m["user_bubble"] = 0xFFE5E5EA
            m["surface_container_lowest"] = 0xFFFFFFFF
            m["surface_container_low"] = 0xFFF2F2F7
            m["surface_container"] = 0xFFF2F2F7
            m["surface_container_high"] = 0xFFEBEBF0
            m["surface_container_highest"] = 0xFFE5E5EA
        }
        return AppTheme(
            id = if (dark) NEUTRAL_DARK else NEUTRAL_LIGHT,
            name = if (dark) "深色" else "浅色",
            dark = dark,
            builtIn = true,
            about = if (dark) "极简高对比度深色界面" else "极简高对比度浅色界面",
            colors = m
        )
    }

    /** iOS systemBlue accent variant; neutral surfaces and semantic status colors stay unchanged. */
    private fun blueAccent(dark: Boolean): AppTheme {
        val neutral = default(dark)
        val accent = if (dark) 0xFF0A84FF else 0xFF007AFF
        val m = neutral.colors.toMutableMap()
        val overrides = mapOf(
            "primary" to accent,
            "on_primary" to 0xFFFFFFFF,
            "primary_container" to if (dark) 0xFF0D2847 else 0xFFE5F1FF,
            "on_primary_container" to if (dark) 0xFFD6EAFF else 0xFF004099,
            "selected_surface" to if (dark) 0xFF0D2847 else 0xFFE5F1FF,
            "inverse_primary" to accent,
            "user_bubble" to if (dark) 0xFF0D2847 else 0xFFE5F1FF
        )
        m.putAll(overrides)
        return neutral.copy(
            id = if (dark) BLUE_ACCENT_DARK else BLUE_ACCENT_LIGHT,
            name = if (dark) "蓝色 · 深色" else "蓝色 · 浅色",
            about = "中性界面与系统蓝强调色",
            colors = m
        )
    }

    private val neutralLight = lazy { pureNeutral(false) }
    private val neutralDark = lazy { pureNeutral(true) }
    private val themesById = mapOf(
        NEUTRAL_LIGHT to neutralLight,
        NEUTRAL_DARK to neutralDark,
        BLUE_ACCENT_LIGHT to lazy { blueAccent(false) },
        BLUE_ACCENT_DARK to lazy { blueAccent(true) }
    )

    val all: List<AppTheme> by lazy { themesById.values.map { it.value } }

    internal fun findById(id: String): AppTheme? = themesById[id]?.value

    fun default(dark: Boolean): AppTheme = if (dark) neutralDark.value else neutralLight.value

    /**
     * A built-in theme's place among the recommended ones of its side: 0 = the default (also the top pick);
     * null when it is not one of them (or a custom theme).
     */
    fun recommendedRank(theme: AppTheme): Int? {
        if (!theme.builtIn) return null
        val i = all.filter { it.dark == theme.dark }.indexOfFirst { it.id == theme.id }
        return i.takeIf { it in 0 until RECOMMENDED_COUNT }
    }
}
