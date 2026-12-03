package ai.antigem.data.agent

import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.paseo.PaseoChatBackend
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation

/**
 * Owns multi-backend lifecycle routing inside `data.agent` so [ai.antigem.ui.chat.ChatViewModel]
 * delegates backend selection, display-focus detach, and common conversation operations through
 * one registry rather than duplicating 4/5-way `when` branches.
 */
class AgentBackendRegistry(
    private val agy: AgentChatBackend,
    private val claude: AgentChatBackend,
    private val openCode: AgentChatBackend,
    private val codex: AgentChatBackend,
    private val paseo: PaseoChatBackend,
    val acp: AcpChatBackend,
    private val siwc: SiwcChatProvider
) {
    private val legacyBackends: List<AgentChatBackend> = listOf(agy, claude, openCode, codex)

    enum class Owner { NATIVE, PASEO, ACP, SIWC }

    fun ownerOf(conversation: Conversation?): Owner = classifyOwner(conversation)

    fun nativeAgentOf(conversation: Conversation?): AgentKind? =
        conversation?.takeIf { ownerOf(it) == Owner.NATIVE }?.agent

    companion object {
        internal fun classifyOwner(conversation: Conversation?): Owner = when {
            conversation?.siwcAccountId != null -> Owner.SIWC
            conversation?.paseo == true -> Owner.PASEO
            conversation?.acpProvider != null -> Owner.ACP
            else -> Owner.NATIVE
        }
    }

    fun ownsAcp(id: String?): Boolean = id != null && id in acp.sessions.value
    fun controlBackend(id: String): AgentChatControlBackend? = when {
        siwc.owns(id) -> siwc
        ownsAcp(id) -> acp
        else -> null
    }

    /** Look up the live owner catalogs, not the filtered/asynchronous sidebar projection. */
    fun findConversation(id: String, focused: Conversation?): Conversation? {
        focused?.takeIf { it.id == id }?.let { return it }
        siwc.conversations.value.firstOrNull { it.id == id }?.let { return it }
        siwc.active.value?.currentConversation?.value?.takeIf { it.id == id }?.let { return it }
        acp.sessions.value[id]?.transcript?.conversation?.let { return it }
        paseo.conversations.value.firstOrNull { it.id == id }?.let { return it }
        for (backend in legacyBackends) {
            backend.conversations.value.firstOrNull {
                it.id == id && ownerOf(it) == Owner.NATIVE && it.agent == backend.kind
            }?.let { return it }
        }
        return null
    }

    /** Message-card actions operate on the message of the currently attached native chat. */
    fun nativeAgentForMessage(conversation: Conversation?, messageId: String): AgentKind? {
        val agent = nativeAgentOf(conversation) ?: return null
        val id = conversation?.id ?: return null
        return agent.takeIf {
            backendOf(it).messages.value.any { message ->
                message.id == messageId && message.conversationId == id
            }
        }
    }

    fun nativeIndex(agent: AgentKind?): Int = legacyBackends.indexOf(backendOf(agent))
    fun selectModel(conversation: Conversation?, modelId: String) {
        when (ownerOf(conversation)) {
            Owner.ACP, Owner.SIWC -> conversation?.id?.let { controlBackend(it)?.selectModel(it, modelId) }
            Owner.PASEO -> Unit
            Owner.NATIVE -> backendOf(conversation?.agent).selectModel(modelId)
        }
    }

    fun backendOf(agent: AgentKind?): AgentChatBackend = when (agent) {
        AgentKind.CLAUDE -> claude
        AgentKind.OPENCODE -> openCode
        AgentKind.CODEX -> codex
        else -> agy
    }

    /** Detaches UI display focus from every backend except [keep] (or keeps Paseo when [keep] is null). */
    fun detachAllExcept(keep: AgentKind? = null) {
        for (backend in legacyBackends) {
            if (backend.kind != keep) backend.detach()
        }
        if (keep != null) paseo.detach()
    }

    fun renameConversation(conversation: Conversation, title: String) {
        val id = conversation.id
        when (ownerOf(conversation)) {
            Owner.SIWC -> siwc.rename(id, title)
            Owner.ACP -> acp.rename(id, title)
            Owner.PASEO -> paseo.rename(id, title)
            Owner.NATIVE -> backendOf(conversation.agent).renameConversation(id, title)
        }
    }

    fun setArchived(conversation: Conversation, archived: Boolean): Boolean {
        val id = conversation.id
        when (ownerOf(conversation)) {
            Owner.SIWC -> siwc.archive(id, archived)
            Owner.ACP -> acp.archive(id, archived)
            Owner.PASEO -> if (archived) paseo.archive(id) else return false
            Owner.NATIVE -> backendOf(conversation.agent).setArchived(id, archived)
        }
        return true
    }

    fun stopStreaming(conversation: Conversation?) {
        if (conversation == null) return
        when (ownerOf(conversation)) {
            Owner.SIWC -> conversation?.id?.let(siwc::stop)
            Owner.ACP -> conversation?.id?.let(acp::cancel)
            Owner.PASEO -> paseo.stopCurrent()
            Owner.NATIVE -> backendOf(conversation?.agent).stopStreaming()
        }
    }
}
