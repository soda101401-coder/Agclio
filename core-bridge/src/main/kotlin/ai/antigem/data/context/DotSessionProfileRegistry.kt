package ai.antigem.data.context

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import java.util.concurrent.ConcurrentHashMap

data class DotSessionProfile(
    val disableTools: Boolean = true,
    val systemPrompt: String? = null,
)

/** Launch settings scoped to a native conversation or its unique local draft. */
object DotSessionProfileRegistry {
    private data class Key(val agent: AgentKind, val id: String, val draft: Boolean)

    private val profiles = ConcurrentHashMap<Key, DotSessionProfile>()

    private fun Conversation.key(): Key =
        Key(agent, id.ifBlank { sessionId }, id.isBlank())

    fun set(conversation: Conversation, profile: DotSessionProfile?) {
        val key = conversation.key()
        if (profile == null) profiles.remove(key) else profiles[key] = profile
    }

    fun resolve(conversation: Conversation?): DotSessionProfile? =
        conversation?.let { profiles[it.key()] }

    fun bind(conversation: Conversation, nativeId: String, profile: DotSessionProfile) {
        val oldKey = conversation.key()
        val newKey = Key(conversation.agent, nativeId, draft = false)
        if (oldKey != newKey && profiles.remove(oldKey, profile)) profiles.putIfAbsent(newKey, profile)
    }
}
