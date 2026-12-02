package ai.antigem.data.preferences

import android.content.Context
import ai.antigem.domain.model.ChatDisplayMode
import ai.antigem.domain.model.ChatDisplayPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persistent user preferences for unified chat message display density and block visibility.
 * Decoupled from raw session history, model context, and backend persistence.
 */
enum class ChatInlineAccent(val lightArgb: Long, val darkArgb: Long) {
    BLUE(0xFF2E66D4L, 0xFF7AA2F7L),
    TEAL(0xFF0F766EL, 0xFF5EEAD4L),
    INDIGO(0xFF4F46E5L, 0xFFA5B4FCL),
    SKY(0xFF0284C7L, 0xFF38BDF8L),
    MONO(0xFF18181BL, 0xFFF4F4F5L);

    fun argb(isDark: Boolean): Long = if (isDark) darkArgb else lightArgb
}

enum class ChatVisualStyle { MINIMAL, STANDARD, ENGINEERING }

object ChatDisplayPrefs {
    private const val PREFS_NAME = "chat_display_policy"
    private const val KEY_STYLE = "visual_style"
    private const val KEY_MODE = "mode"
    private const val KEY_INLINE_ACCENT = "inline_accent"
    private const val KEY_SHOW_THINKING = "show_thinking"
    private const val KEY_SHOW_TOOL_CALLS = "show_tool_calls"
    private const val KEY_SHOW_TOOL_RESULTS = "show_tool_results"
    private const val KEY_SHOW_INTERMEDIATE = "show_intermediate"

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    private val _policy = MutableStateFlow(ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD))
    val policy: StateFlow<ChatDisplayPolicy> = _policy.asStateFlow()

    private val _visualStyle = MutableStateFlow(ChatVisualStyle.MINIMAL)
    val visualStyle: StateFlow<ChatVisualStyle> = _visualStyle.asStateFlow()

    private val _inlineAccent = MutableStateFlow(ChatInlineAccent.BLUE)
    val inlineAccent: StateFlow<ChatInlineAccent> = _inlineAccent.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        val styleName = sp.getString(KEY_STYLE, null)
        _visualStyle.value = if (styleName == "EXPRESSIVE") ChatVisualStyle.STANDARD
            else ChatVisualStyle.entries.firstOrNull { it.name == styleName } ?: ChatVisualStyle.MINIMAL
        if (styleName == "EXPRESSIVE") sp.edit().putString(KEY_STYLE, ChatVisualStyle.STANDARD.name).apply()
        val accentName = sp.getString(KEY_INLINE_ACCENT, ChatInlineAccent.BLUE.name)
        _inlineAccent.value = ChatInlineAccent.entries.firstOrNull { it.name == accentName } ?: ChatInlineAccent.BLUE
        val modeName = sp.getString(KEY_MODE, ChatDisplayMode.STANDARD.name)
        val mode = ChatDisplayMode.entries.firstOrNull { it.name == modeName } ?: ChatDisplayMode.STANDARD
        val defaults = ChatDisplayPolicy.forMode(mode)
        _policy.value = ChatDisplayPolicy(
            mode = mode,
            showThinking = sp.getBoolean(KEY_SHOW_THINKING, defaults.showThinking),
            showToolCalls = sp.getBoolean(KEY_SHOW_TOOL_CALLS, defaults.showToolCalls),
            showToolResults = sp.getBoolean(KEY_SHOW_TOOL_RESULTS, defaults.showToolResults),
            showIntermediateText = sp.getBoolean(KEY_SHOW_INTERMEDIATE, defaults.showIntermediateText)
        )
    }

    fun setVisualStyle(style: ChatVisualStyle) {
        _visualStyle.value = style
        prefs?.edit()?.putString(KEY_STYLE, style.name)?.apply()
    }

    fun setInlineAccent(accent: ChatInlineAccent) {
        _inlineAccent.value = accent
        prefs?.edit()?.putString(KEY_INLINE_ACCENT, accent.name)?.apply()
    }

    fun setMode(mode: ChatDisplayMode) {
        update(ChatDisplayPolicy.forMode(mode))
    }

    fun setShowThinking(show: Boolean) {
        update(_policy.value.copy(showThinking = show))
    }

    fun setShowToolCalls(show: Boolean) {
        update(_policy.value.copy(showToolCalls = show))
    }

    fun setShowToolResults(show: Boolean) {
        update(_policy.value.copy(showToolResults = show))
    }

    fun setShowIntermediateText(show: Boolean) {
        update(_policy.value.copy(showIntermediateText = show))
    }

    fun update(newPolicy: ChatDisplayPolicy) {
        _policy.value = newPolicy
        prefs?.edit()?.apply {
            putString(KEY_MODE, newPolicy.mode.name)
            putBoolean(KEY_SHOW_THINKING, newPolicy.showThinking)
            putBoolean(KEY_SHOW_TOOL_CALLS, newPolicy.showToolCalls)
            putBoolean(KEY_SHOW_TOOL_RESULTS, newPolicy.showToolResults)
            putBoolean(KEY_SHOW_INTERMEDIATE, newPolicy.showIntermediateText)
        }?.apply()
    }
}
