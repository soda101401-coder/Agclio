package ai.antigem.theme

import android.content.SharedPreferences
import ai.antigem.core.resources.AppleChatPalette
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb

/** Independent chat roles; presets may deliberately share hues without merging roles. */
enum class ChatColorRole {
    ACTIVITY, READING, SEARCHING, EXECUTION, EDITING, COLLABORATION, INTERACTION,
    SUCCESS, ERROR, WARNING, LINK
}

// SPECTRUM is the persisted ID of the Apple-inspired palette.
enum class ChatPalettePreset { FOCUSED, CLASSIC, SPECTRUM, VIVID }

data class ChatContentColors private constructor(private val values: List<Color>) {
    operator fun get(role: ChatColorRole): Color = values[role.ordinal]
    val activity get() = get(ChatColorRole.ACTIVITY)
    val reading get() = get(ChatColorRole.READING)
    val searching get() = get(ChatColorRole.SEARCHING)
    val execution get() = get(ChatColorRole.EXECUTION)
    val editing get() = get(ChatColorRole.EDITING)
    val collaboration get() = get(ChatColorRole.COLLABORATION)
    val interaction get() = get(ChatColorRole.INTERACTION)
    val success get() = get(ChatColorRole.SUCCESS)
    val error get() = get(ChatColorRole.ERROR)
    val warning get() = get(ChatColorRole.WARNING)
    val link get() = get(ChatColorRole.LINK)
    val linkMuted get() = reading
    val inlineCode get() = editing
    val inlineCodeMuted get() = execution

    fun reference(muted: Boolean) = if (muted) linkMuted else link
    fun technical(muted: Boolean) = if (muted) inlineCodeMuted else inlineCode

    fun withOverrides(overrides: Map<ChatColorRole, Int>): ChatContentColors =
        ChatContentColors(ChatColorRole.entries.map { role ->
            overrides[role]?.let { Color(it) } ?: get(role)
        })

    companion object {
        private fun palette(vararg colors: Long) = ChatContentColors(colors.map { Color(it) })
        private val focusedLight = palette(0xFF3F3F46, 0xFF0369A1, 0xFF0369A1, 0xFF4338CA, 0xFF4338CA, 0xFF4338CA, 0xFF0369A1, 0xFF15803D, 0xFFC81E1E, 0xFF925600, 0xFF0369A1)
        private val focusedDark = palette(0xFFD4D4D8, 0xFF38BDF8, 0xFF38BDF8, 0xFF818CF8, 0xFF818CF8, 0xFF818CF8, 0xFF38BDF8, 0xFF4ADE80, 0xFFF87171, 0xFFFBBF24, 0xFF38BDF8)
        private val classicLight = palette(0xFF353535, 0xFF175AC4, 0xFF175AC4, 0xFF5053B7, 0xFFA34D16, 0xFF006E73, 0xFF006E73, 0xFF08783A, 0xFFC52F42, 0xFF855800, 0xFF175AC4)
        private val classicDark = palette(0xFFE6E6E6, 0xFF81B2FF, 0xFF81B2FF, 0xFFA5A7FF, 0xFFFFAF75, 0xFF5FD1D2, 0xFF5FD1D2, 0xFF65D995, 0xFFFF858E, 0xFFEFC35C, 0xFF81B2FF)
        private fun applePalette(dark: Boolean) = AppleChatPalette.colors(dark).let {
            palette(it.activity, it.reading, it.searching, it.execution, it.editing,
                it.collaboration, it.interaction, it.success, it.error, it.warning, it.link)
        }
        private val appleLight = applePalette(false)
        private val appleDark = applePalette(true)
        private val vividLight = palette(0xFF303030, 0xFF007695, 0xFF6D28D9, 0xFFC13B08, 0xFFBE185D, 0xFF2146C7, 0xFF007A59, 0xFF397500, 0xFFCF2035, 0xFF896000, 0xFF2146C7)
        private val vividDark = palette(0xFFF4F4F4, 0xFF38D9FF, 0xFFB58AFF, 0xFFFF7849, 0xFFFF68AE, 0xFF7394FF, 0xFF37E6B2, 0xFFACED56, 0xFFFF5369, 0xFFFFD83D, 0xFF7394FF)

        fun forTheme(dark: Boolean, preset: ChatPalettePreset = ChatPalettePreset.FOCUSED): ChatContentColors =
            when (preset) {
                ChatPalettePreset.FOCUSED -> if (dark) focusedDark else focusedLight
                ChatPalettePreset.CLASSIC -> if (dark) classicDark else classicLight
                ChatPalettePreset.SPECTRUM -> if (dark) appleDark else appleLight
                ChatPalettePreset.VIVID -> if (dark) vividDark else vividLight
            }

        fun parseHex(text: String): Int? {
            val digits = text.trim().removePrefix("#")
            if (digits.length != 6 || !digits.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) return null
            return digits.toInt(16) or (0xFF shl 24)
        }

        fun hex(color: Color): String = String.format(java.util.Locale.ROOT, "#%06X", color.toArgb() and 0xFFFFFF)
        fun contrast(color: Color, background: Color): Float {
            val a = color.luminance()
            val b = background.luminance()
            return (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
        }
    }
}

/** Stored in the existing ThemeManager preferences; Compose reads snapshot state directly. */
object ChatPaletteSettings {
    private var prefs: SharedPreferences? = null
    var preset by mutableStateOf(ChatPalettePreset.FOCUSED)
        private set
    var custom by mutableStateOf(false)
        private set
    private var lightOverrides by mutableStateOf<Map<ChatColorRole, Int>>(emptyMap())
    private var darkOverrides by mutableStateOf<Map<ChatColorRole, Int>>(emptyMap())

    internal fun init(store: SharedPreferences) {
        prefs = store
        preset = ChatPalettePreset.entries.firstOrNull { it.name == store.getString("chat_palette_preset", null) }
            ?: ChatPalettePreset.FOCUSED
        custom = store.getBoolean("chat_palette_custom", false)
        lightOverrides = readOverrides(store, false)
        darkOverrides = readOverrides(store, true)
    }

    private fun key(dark: Boolean, role: ChatColorRole) =
        "chat_palette_" + (if (dark) "dark_" else "light_") + role.name

    private fun readOverrides(store: SharedPreferences, dark: Boolean): Map<ChatColorRole, Int> =
        ChatColorRole.entries.mapNotNull { role ->
            store.getString(key(dark, role), null)?.let(ChatContentColors::parseHex)?.let { role to it }
        }.toMap()

    fun colors(dark: Boolean): ChatContentColors {
        val base = ChatContentColors.forTheme(dark, preset)
        return if (custom) base.withOverrides(if (dark) darkOverrides else lightOverrides) else base
    }

    fun select(preset: ChatPalettePreset) {
        this.preset = preset
        custom = false
        prefs?.edit()?.putString("chat_palette_preset", preset.name)?.putBoolean("chat_palette_custom", false)?.apply()
    }

    fun enableCustom() {
        custom = true
        prefs?.edit()?.putBoolean("chat_palette_custom", true)?.apply()
    }

    fun setBase(preset: ChatPalettePreset) {
        this.preset = preset
        prefs?.edit()?.putString("chat_palette_preset", preset.name)?.apply()
    }

    fun setColor(dark: Boolean, role: ChatColorRole, argb: Int) {
        val opaque = argb or (0xFF shl 24)
        if (dark) darkOverrides = darkOverrides + (role to opaque)
        else lightOverrides = lightOverrides + (role to opaque)
        prefs?.edit()?.putString(key(dark, role), ChatContentColors.hex(Color(opaque)))?.apply()
    }

    fun reset() {
        lightOverrides = emptyMap()
        darkOverrides = emptyMap()
        prefs?.edit()?.apply {
            for (dark in listOf(false, true)) for (role in ChatColorRole.entries) remove(key(dark, role))
        }?.apply()
    }
}

@Composable
fun chatContentColors(): ChatContentColors = ChatPaletteSettings.colors(isAppInDarkTheme())
