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
enum class ChatVisualStyle { MINIMAL, STANDARD, ENGINEERING }

object ChatDisplayPrefs {
    private const val PREFS_NAME = "chat_display_policy"
    private const val KEY_CHAT_PET = "chat_pet"
    private const val KEY_STYLE = "visual_style"
    private const val KEY_MODE = "mode"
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

    private val _chatPet = MutableStateFlow(false)
    val chatPet = _chatPet.asStateFlow()

    fun setChatPet(enabled: Boolean) {
        _chatPet.value = enabled
        prefs?.edit()?.putBoolean(KEY_CHAT_PET, enabled)?.apply()
    }

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        _chatPet.value = sp.getBoolean(KEY_CHAT_PET, false)
        val styleName = sp.getString(KEY_STYLE, null)
        _visualStyle.value = if (styleName == "EXPRESSIVE") ChatVisualStyle.STANDARD
            else ChatVisualStyle.entries.firstOrNull { it.name == styleName } ?: ChatVisualStyle.MINIMAL
        if (styleName == "EXPRESSIVE") sp.edit().putString(KEY_STYLE, ChatVisualStyle.STANDARD.name).apply()
        if (sp.contains("inline_accent")) sp.edit().remove("inline_accent").apply()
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
