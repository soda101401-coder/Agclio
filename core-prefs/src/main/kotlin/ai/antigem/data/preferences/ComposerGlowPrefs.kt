package ai.antigem.data.preferences

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Extensible palette specification for the chat composer's active-run border glow.
 * Supports single-hue analogous palettes, multi-color aurora blends, or custom ARGB stops.
 */
data class ComposerGlowPalette(
    val id: String,
    val label: String,
    val argbColors: List<Long>
)

/**
 * Persisted composer glow configuration.
 *
 * [customArgbColors] reserves a multi-color custom mixer slot: when [presetId] == [PRESET_CUSTOM]
 * and [customArgbColors] has at least 2 colors, those stops are rendered directly.
 */
data class ComposerGlowConfig(
    val presetId: String = ComposerGlowPrefs.PRESET_BLUE_AURA,
    val customArgbColors: List<Long> = emptyList()
) {
    val isEnabled: Boolean
        get() = presetId != ComposerGlowPrefs.PRESET_OFF && resolvedArgbColors().size >= 2

    fun resolvedArgbColors(): List<Long> {
        if (presetId == ComposerGlowPrefs.PRESET_OFF) return emptyList()
        if (presetId == ComposerGlowPrefs.PRESET_CUSTOM && customArgbColors.size >= 2) {
            return customArgbColors
        }
        return ComposerGlowPrefs.presets
            .firstOrNull { it.id == presetId }
            ?.argbColors
            ?: ComposerGlowPrefs.defaultPalette.argbColors
    }
}

/**
 * Lightweight persistent store for the chat composer's active-run border glow palette.
 * Decoupled from chat state so changing colors never resets drafts or active sessions.
 */
object ComposerGlowPrefs {
    private const val PREFS_NAME = "composer_glow_prefs"
    private const val KEY_PRESET_ID = "preset_id"
    private const val KEY_CUSTOM_COLORS = "custom_colors"

    const val PRESET_BLUE_AURA = "blue_aura"
    const val PRESET_TERRACOTTA = "terracotta_amber"
    const val PRESET_AURORA = "aurora"
    const val PRESET_OCEAN = "ocean_cyan"
    const val PRESET_EMERALD = "emerald_mint"
    const val PRESET_VIOLET = "violet_prism"
    const val PRESET_YELLOW = "yellow"
    const val PRESET_PINK = "pink"
    const val PRESET_CUSTOM = "custom"
    const val PRESET_OFF = "off"

    val defaultPalette = ComposerGlowPalette(
        id = PRESET_BLUE_AURA,
        label = "蓝色",
        argbColors = listOf(0xFF2563EBL, 0xFF38BDF8L, 0xFF60A5FAL, 0xFF818CF8L)
    )

    val presets: List<ComposerGlowPalette> = listOf(
        defaultPalette,
        ComposerGlowPalette(
            id = PRESET_AURORA,
            label = "彩色",
            argbColors = listOf(0xFF38BDF8L, 0xFF818CF8L, 0xFFC084FCL, 0xFF2DD4BFL)
        ),
        ComposerGlowPalette(
            id = PRESET_TERRACOTTA,
            label = "橙色",
            argbColors = listOf(0xFFD97757L, 0xFFF2A66EL, 0xFFE88D67L, 0xFFC25B3CL)
        ),
        ComposerGlowPalette(
            id = PRESET_OCEAN,
            label = "青色",
            argbColors = listOf(0xFF0EA5E9L, 0xFF38BDF8L, 0xFF2DD4BFL, 0xFF2563EBL)
        ),
        ComposerGlowPalette(
            id = PRESET_EMERALD,
            label = "绿色",
            argbColors = listOf(0xFF10B981L, 0xFF34D399L, 0xFF14B8A6L, 0xFF059669L)
        ),
        ComposerGlowPalette(
            id = PRESET_VIOLET,
            label = "紫色",
            argbColors = listOf(0xFF8B5CF6L, 0xFFA78BFAL, 0xFFEC4899L, 0xFF6366F1L)
        ),
        ComposerGlowPalette(
            id = PRESET_YELLOW,
            label = "黄色",
            argbColors = listOf(0xFFFACC15L, 0xFFFDE047L, 0xFFEAB308L, 0xFFFBBF24L)
        ),
        ComposerGlowPalette(
            id = PRESET_PINK,
            label = "粉色",
            argbColors = listOf(0xFFEC4899L, 0xFFF472B6L, 0xFFF9A8D4L, 0xFFDB2777L)
        ),
        ComposerGlowPalette(
            id = PRESET_OFF,
            label = "关闭",
            argbColors = emptyList()
        )
    )

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    private val _config = MutableStateFlow(ComposerGlowConfig())
    val config: StateFlow<ComposerGlowConfig> = _config.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        val presetId = sp.getString(KEY_PRESET_ID, PRESET_BLUE_AURA).orEmpty().ifBlank { PRESET_BLUE_AURA }
        val customRaw = sp.getString(KEY_CUSTOM_COLORS, "").orEmpty()
        val customColors = parseCustomColors(customRaw)
        _config.value = ComposerGlowConfig(presetId = presetId, customArgbColors = customColors)
    }

    fun selectPreset(presetId: String) {
        val next = _config.value.copy(presetId = presetId)
        persist(next)
    }

    /** Reserved API for future multi-color custom mixer UI. */
    fun setCustomColors(argbColors: List<Long>) {
        if (argbColors.size < 2) return
        val next = ComposerGlowConfig(presetId = PRESET_CUSTOM, customArgbColors = argbColors)
        persist(next)
    }

    private fun persist(next: ComposerGlowConfig) {
        _config.value = next
        prefs?.edit()?.apply {
            putString(KEY_PRESET_ID, next.presetId)
            putString(KEY_CUSTOM_COLORS, encodeCustomColors(next.customArgbColors))
        }?.apply()
    }

    internal fun encodeCustomColors(colors: List<Long>): String =
        colors.joinToString(",") { java.lang.Long.toHexString(it) }

    internal fun parseCustomColors(raw: String): List<Long> =
        raw.split(',')
            .mapNotNull { token -> token.trim().takeIf { it.isNotEmpty() }?.toLongOrNull(16) }
}
