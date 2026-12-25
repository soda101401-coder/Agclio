package ai.antigem.data.agent.claude

import android.content.Context
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** App-side Claude Code options (Claude's own options live in its settings.json, edited through the bridge). */
class ClaudePreferences(context: Context) {
    private val prefs = context.getSharedPreferences("claude_code_prefs", Context.MODE_PRIVATE)

    private val _newChatAgent = MutableStateFlow(
        runCatching { AgentKind.valueOf(prefs.getString(KEY_NEW_CHAT_AGENT, AgentKind.AGY.name)!!) }.getOrDefault(AgentKind.AGY)
    )
    val newChatAgent: StateFlow<AgentKind> = _newChatAgent.asStateFlow()

    fun setNewChatAgent(agent: AgentKind) {
        prefs.edit().putString(KEY_NEW_CHAT_AGENT, agent.name).apply()
        _newChatAgent.value = agent
    }

    private companion object {
        const val KEY_NEW_CHAT_AGENT = "new_chat_agent"
    }
}
