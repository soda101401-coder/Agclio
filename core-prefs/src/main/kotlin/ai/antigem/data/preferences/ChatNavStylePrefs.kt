package ai.antigem.data.preferences

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ChatNavStyle {
    /** 手势滑动胶囊导航 + 顶部品牌氛围光晕 + 页面视差联动 */
    GESTURE_SWIPE_CAPSULE;

    val usesBottomWorkspace: Boolean
        get() = true
}

/**
 * Persistent preferences for the chat navigation capsule (context indicator & long-press action).
 */
enum class ContextIndicatorPosition { TOP_CAPSULE, COMPOSER_TOP, COMPOSER_BOTTOM }

enum class CapsuleLongPressAction { CONTEXT, MODEL }

/**
 * User-selectable layout combining workspace switcher, plan list, and live subagent status:
 * - [BOTTOM_CAPSULES_WITH_ISLAND]: Keep existing bottom workspace/plan capsules and show a
 *   minimalist Prism-glass live subagent Dynamic Island in the top center capsule.
 * - [TOP_WORKSPACE_WITH_COMPOSER_CARD]: Keep the top center capsule strictly single-line,
 *   replace the top-right action with the workspace switcher, and show an attached expandable
 *   status card on top of the composer for active plan and subagents.
 */
enum class ChatWorkspaceLayoutMode {
    BOTTOM_CAPSULES_WITH_ISLAND,
    TOP_WORKSPACE_WITH_COMPOSER_CARD,
}

object ChatNavStylePrefs {
    private const val PREFS_NAME = "chat_nav_style_prefs"
    private const val KEY_STYLE = "nav_style"
    private const val KEY_CONTEXT_ON_CAPSULE = "context_on_capsule" // legacy migration only
    private const val KEY_CONTEXT_POSITION = "context_indicator_position"
    private const val KEY_LONG_PRESS = "capsule_long_press"
    private const val KEY_WORKSPACE_LAYOUT = "workspace_layout_mode"

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    private val _style = MutableStateFlow(ChatNavStyle.GESTURE_SWIPE_CAPSULE)
    val style: StateFlow<ChatNavStyle> = _style.asStateFlow()
    private val _contextPosition = MutableStateFlow(ContextIndicatorPosition.TOP_CAPSULE)
    val contextPosition: StateFlow<ContextIndicatorPosition> = _contextPosition.asStateFlow()
    private val _longPressAction = MutableStateFlow(CapsuleLongPressAction.CONTEXT)
    val longPressAction: StateFlow<CapsuleLongPressAction> = _longPressAction.asStateFlow()
    private val _workspaceLayoutMode = MutableStateFlow(ChatWorkspaceLayoutMode.BOTTOM_CAPSULES_WITH_ISLAND)
    val workspaceLayoutMode: StateFlow<ChatWorkspaceLayoutMode> = _workspaceLayoutMode.asStateFlow()

    @Synchronized
    fun ensureInit(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        // Lock to GESTURE_SWIPE_CAPSULE as the single unified top navigation bar.
        _style.value = ChatNavStyle.GESTURE_SWIPE_CAPSULE
        if (sp.getString(KEY_STYLE, null) != ChatNavStyle.GESTURE_SWIPE_CAPSULE.name) {
            sp.edit().putString(KEY_STYLE, ChatNavStyle.GESTURE_SWIPE_CAPSULE.name).apply()
        }
        val legacyPosition = if (sp.getBoolean(KEY_CONTEXT_ON_CAPSULE, true)) ContextIndicatorPosition.TOP_CAPSULE else ContextIndicatorPosition.COMPOSER_BOTTOM
        _contextPosition.value = ContextIndicatorPosition.entries.firstOrNull { it.name == sp.getString(KEY_CONTEXT_POSITION, null) } ?: legacyPosition
        _longPressAction.value = CapsuleLongPressAction.entries.firstOrNull { it.name == sp.getString(KEY_LONG_PRESS, null) } ?: CapsuleLongPressAction.CONTEXT
        _workspaceLayoutMode.value = ChatWorkspaceLayoutMode.entries.firstOrNull { it.name == sp.getString(KEY_WORKSPACE_LAYOUT, null) } ?: ChatWorkspaceLayoutMode.BOTTOM_CAPSULES_WITH_ISLAND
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

    fun setWorkspaceLayoutMode(context: Context, mode: ChatWorkspaceLayoutMode) {
        ensureInit(context)
        _workspaceLayoutMode.value = mode
        prefs?.edit()?.putString(KEY_WORKSPACE_LAYOUT, mode.name)?.apply()
    }

    fun setStyle(context: Context, @Suppress("UNUSED_PARAMETER") style: ChatNavStyle) {
        ensureInit(context)
        _style.value = ChatNavStyle.GESTURE_SWIPE_CAPSULE
        prefs?.edit()?.putString(KEY_STYLE, ChatNavStyle.GESTURE_SWIPE_CAPSULE.name)?.apply()
    }
}
