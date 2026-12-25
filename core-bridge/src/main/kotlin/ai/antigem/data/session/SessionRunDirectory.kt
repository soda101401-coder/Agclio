package ai.antigem.data.session

import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation

/** Opaque routing identity. Never use it as a UI label or a replacement native session ID. */
data class SessionRunHost(val scope: String, val generation: String?)
data class SessionRunOwner(val key: SessionKey, val host: SessionRunHost)
data class ScopedSessionRun(val owner: SessionRunOwner, val snapshot: AgentRunSnapshot)

/** One current-profile directory; native IDs are not globally unique. */
data class SessionRunDirectory(
    val profile: String = "",
    val hosts: Map<ProviderId, SessionRunHost> = emptyMap(),
    private val observations: List<ScopedSessionRun> = emptyList(),
    val catalogKeys: Set<SessionKey> = emptySet(),
) {
    val runs: Map<SessionRunOwner, AgentRunSnapshot> = observations.asSequence()
        .filter { (owner, snapshot) -> isCurrent(owner) && owner.key.conversationId == snapshot.conversationId }
        .associate { it.owner to it.snapshot }
    fun owner(conversation: Conversation): SessionRunOwner? =
        hosts[conversation.toProviderId()]?.let { SessionRunOwner(SessionKey(profile, conversation.toProviderId(), conversation.id), it) }
    fun isCurrent(owner: SessionRunOwner): Boolean = owner.key.profile == profile && hosts[owner.key.provider] == owner.host
    operator fun get(owner: SessionRunOwner): AgentRunSnapshot? = runs[owner]
    operator fun get(conversation: Conversation): AgentRunSnapshot? = owner(conversation)?.let { runs[it] }?.let { if (it.agent == conversation.agent) it else it.copy(agent = conversation.agent) }
}
