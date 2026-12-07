package ai.antigem.data.preferences

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ChatNavStyle {
    /** 方案一：单行悬浮导航（顶部居中 Agent/CLI 下拉 + 工作区下拉） */
    FLOATING_DROPDOWN,
    /** 方案二：原地折叠胶囊导航 + 底部输入框上方工作区与上下文条 */
    COLLAPSIBLE_CAPSULE_BOTTOM_WORKSPACE,
    /** 方案三：手势滑动胶囊导航 + 顶部品牌氛围光晕 + 页面视差联动 */
    GESTURE_SWIPE_CAPSULE;

    val usesBottomWorkspace: Boolean
        get() = this != FLOATING_DROPDOWN
}

/**
 * Persistent preference for choosing between the two Grok-inspired chat navigation layouts.
 */
enum class ContextIndicatorPosition { TOP_CAPSULE, COMPOSER_TOP, COMPOSER_BOTTOM }

enum class CapsuleLongPressAction { CONTEXT, MODEL }

enum class ComposerWorkspaceLayout { COMPACT, SEPARATE }

object ChatNavStylePrefs {
    private const val PREFS_NAME = "chat_nav_style_prefs"
    private const val KEY_STYLE = "nav_style"
    private const val KEY_CONTEXT_ON_CAPSULE = "context_on_capsule" // legacy migration only
    private const val KEY_CONTEXT_POSITION = "context_indicator_position"
    private const val KEY_LONG_PRESS = "capsule_long_press"
    private const val KEY_WORKSPACE_LAYOUT = "composer_workspace_layout"

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    private val _style = MutableStateFlow(ChatNavStyle.FLOATING_DROPDOWN)
    val style: StateFlow<ChatNavStyle> = _style.asStateFlow()
    private val _contextPosition = MutableStateFlow(ContextIndicatorPosition.TOP_CAPSULE)
    val contextPosition: StateFlow<ContextIndicatorPosition> = _contextPosition.asStateFlow()
    private val _longPressAction = MutableStateFlow(CapsuleLongPressAction.CONTEXT)
    val longPressAction: StateFlow<CapsuleLongPressAction> = _longPressAction.asStateFlow()
    private val _workspaceLayout = MutableStateFlow(ComposerWorkspaceLayout.COMPACT)
    val workspaceLayout: StateFlow<ComposerWorkspaceLayout> = _workspaceLayout.asStateFlow()

    @Synchronized
    fun ensureInit(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        val saved = sp.getString(KEY_STYLE, ChatNavStyle.FLOATING_DROPDOWN.name)
        _style.value = ChatNavStyle.entries.firstOrNull { it.name == saved }
            ?: ChatNavStyle.FLOATING_DROPDOWN
        val legacyPosition = if (sp.getBoolean(KEY_CONTEXT_ON_CAPSULE, true)) ContextIndicatorPosition.TOP_CAPSULE else ContextIndicatorPosition.COMPOSER_BOTTOM
        _contextPosition.value = ContextIndicatorPosition.entries.firstOrNull { it.name == sp.getString(KEY_CONTEXT_POSITION, null) } ?: legacyPosition
        _longPressAction.value = CapsuleLongPressAction.entries.firstOrNull { it.name == sp.getString(KEY_LONG_PRESS, null) } ?: CapsuleLongPressAction.CONTEXT
        _workspaceLayout.value = ComposerWorkspaceLayout.entries.firstOrNull { it.name == sp.getString(KEY_WORKSPACE_LAYOUT, null) } ?: ComposerWorkspaceLayout.COMPACT
    }

    fun setWorkspaceLayout(context: Context, layout: ComposerWorkspaceLayout) {
        ensureInit(context)
        _workspaceLayout.value = layout
        prefs?.edit()?.putString(KEY_WORKSPACE_LAYOUT, layout.name)?.apply()
    }

    fun setContextPosition(context: Context, position: ContextIndicatorPosition) {
        ensureInit(context)
        _contextPosition.value = position
        prefs?.edit()?.putString(KEY_CONTEXT_POSITION, position.name)?.remove(KEY_CONTEXT_ON_CAPSULE)?.apply()
    }

    fun setLongPressAction(context: Context, action: CapsuleLongPressAction) {
        ensureInit(context)
        _longPressAction.value = action
        prefs?.edit()?.putString(KEY_LONG_PRESS, action.name)?.apply()
    }

    fun setStyle(context: Context, style: ChatNavStyle) {
        ensureInit(context)
        _style.value = style
        prefs?.edit()?.putString(KEY_STYLE, style.name)?.apply()
    }
}
