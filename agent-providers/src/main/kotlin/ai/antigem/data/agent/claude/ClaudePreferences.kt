package ai.antigem.data.agent.claude

import android.content.Context
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString

/** App-side Claude Code options (Claude's own options live in its settings.json, edited through the bridge). */
class ClaudePreferences(context: Context) {
    private val prefs = context.getSharedPreferences("claude_code_prefs", Context.MODE_PRIVATE)

    private val _newChatAgent = MutableStateFlow(
        runCatching { AgentKind.valueOf(prefs.getString(KEY_NEW_CHAT_AGENT, AgentKind.AGY.name)!!) }.getOrDefault(AgentKind.AGY)
    )
    val newChatAgent: StateFlow<AgentKind> = _newChatAgent.asStateFlow()

    /** The last `initialize` info used by the model list before the CLI is ready. */
    fun cachedInfo(): ClaudeInitializeInfo? =
        prefs.getString(KEY_INFO_CACHE, null)?.let { runCatching { ClaudeJson.decodeFromString<ClaudeInitializeInfo>(it) }.getOrNull() }

    fun saveInfo(info: ClaudeInitializeInfo) {
        // Slash commands are shown only from a current native catalogue.
        prefs.edit().putString(KEY_INFO_CACHE, ClaudeJson.encodeToString(info.copy(commands = emptyList()))).apply()
    }

    /** Permission mode new chats start in, as the bridge last reported it (Auto unless set in settings.json). */
    fun cachedDefaultMode(): String = prefs.getString(KEY_DEFAULT_MODE, null) ?: "auto"

    fun hasUserDefaultMode(): Boolean = prefs.getBoolean(KEY_USER_DEFAULT_MODE, false)

    fun saveDefaultMode(mode: String, userSelected: Boolean = false) {
        prefs.edit().apply {
            putString(KEY_DEFAULT_MODE, mode)
            if (userSelected) putBoolean(KEY_USER_DEFAULT_MODE, true)
        }.apply()
    }

    fun setNewChatAgent(agent: AgentKind) {
        prefs.edit().putString(KEY_NEW_CHAT_AGENT, agent.name).apply()
        _newChatAgent.value = agent
    }

    private companion object {
        const val KEY_DEFAULT_MODE = "default_permission_mode"
        const val KEY_USER_DEFAULT_MODE = "user_selected_default_permission_mode"
        const val KEY_NEW_CHAT_AGENT = "new_chat_agent"
        const val KEY_INFO_CACHE = "initialize_info_cache"
    }
}
