package ai.antigem.data.context

import ai.antigem.domain.model.AgentKind
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-session Dot IM isolation profile (no global CLI config edits, no second daemon).
 * Allows each native backend to disable coding tools and/or override system instructions
 * strictly for Dot IM sessions while leaving Workspace coding sessions untouched.
 */
data class DotSessionProfile(
    val disableTools: Boolean = true,
    val systemPrompt: String? = null,
)

object DotSessionProfileRegistry {
    private val byConversationId = ConcurrentHashMap<String, DotSessionProfile>()
    private val pendingByAgent = ConcurrentHashMap<AgentKind, DotSessionProfile>()

    fun register(conversationId: String?, agent: AgentKind, profile: DotSessionProfile) {
        val id = conversationId?.trim().orEmpty()
        if (id.isNotEmpty()) {
            byConversationId[id] = profile
            pendingByAgent.remove(agent)
        } else {
            pendingByAgent[agent] = profile
        }
    }

    fun bind(conversationId: String?, agent: AgentKind) {
        val id = conversationId?.trim().orEmpty()
        if (id.isEmpty()) return
        val pending = pendingByAgent.remove(agent) ?: return
        byConversationId[id] = pending
    }

    fun resolve(conversationId: String?, agent: AgentKind): DotSessionProfile? {
        val id = conversationId?.trim().orEmpty()
        if (id.isNotEmpty()) {
            byConversationId[id]?.let { return it }
        }
        return pendingByAgent[agent]
    }

    fun clear(conversationId: String?) {
        val id = conversationId?.trim().orEmpty()
        if (id.isNotEmpty()) byConversationId.remove(id)
    }

    fun clearPending(agent: AgentKind) {
        pendingByAgent.remove(agent)
    }
}
