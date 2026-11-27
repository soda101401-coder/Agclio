package ai.antigem.data.preferences

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ChatNavStyle {
    /** 方案一：单行悬浮导航（顶部居中 Agent/CLI 下拉 + 工作区下拉） */
    FLOATING_DROPDOWN,
    /** 方案二：原地折叠胶囊导航 + 底部输入框上方工作区与上下文条 */
    COLLAPSIBLE_CAPSULE_BOTTOM_WORKSPACE
}

/**
 * Persistent preference for choosing between the two Grok-inspired chat navigation layouts.
 */
object ChatNavStylePrefs {
    private const val PREFS_NAME = "chat_nav_style_prefs"
    private const val KEY_STYLE = "nav_style"
    private const val KEY_CONTEXT_ON_CAPSULE = "context_on_capsule"

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    private val _style = MutableStateFlow(ChatNavStyle.FLOATING_DROPDOWN)
    val style: StateFlow<ChatNavStyle> = _style.asStateFlow()
    private val _contextOnCapsule = MutableStateFlow(true)
    val contextOnCapsule: StateFlow<Boolean> = _contextOnCapsule.asStateFlow()

    @Synchronized
    fun ensureInit(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        val saved = sp.getString(KEY_STYLE, ChatNavStyle.FLOATING_DROPDOWN.name)
        _style.value = ChatNavStyle.entries.firstOrNull { it.name == saved }
            ?: ChatNavStyle.FLOATING_DROPDOWN
        _contextOnCapsule.value = sp.getBoolean(KEY_CONTEXT_ON_CAPSULE, true)
    }

    fun setContextOnCapsule(context: Context, enabled: Boolean) {
        ensureInit(context)
        _contextOnCapsule.value = enabled
        prefs?.edit()?.putBoolean(KEY_CONTEXT_ON_CAPSULE, enabled)?.apply()
    }

    fun setStyle(context: Context, style: ChatNavStyle) {
        ensureInit(context)
        _style.value = style
        prefs?.edit()?.putString(KEY_STYLE, style.name)?.apply()
    }
}
