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

    fun ownerOf(conversation: Conversation?): Owner = when {
        conversation?.siwcAccountId != null -> Owner.SIWC
        conversation?.paseo == true -> Owner.PASEO
        conversation?.acpProvider != null -> Owner.ACP
        else -> Owner.NATIVE
    }

    fun ownsAcp(id: String?): Boolean = id != null && id in acp.sessions.value
    fun controlBackend(id: String): AgentChatControlBackend? = when {
        siwc.owns(id) -> siwc
        ownsAcp(id) -> acp
        else -> null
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

    fun renameConversation(id: String, title: String, isPaseo: Boolean, agent: AgentKind) {
        if (siwc.owns(id)) siwc.rename(id, title)
        else if (ownsAcp(id)) acp.rename(id, title)
        else if (isPaseo) paseo.rename(id, title)
        else backendOf(agent).renameConversation(id, title)
    }

    fun setArchived(id: String, archived: Boolean, isPaseo: Boolean, agent: AgentKind): Boolean {
        if (siwc.owns(id)) { siwc.archive(id, archived); return true }
        if (ownsAcp(id)) {
            acp.archive(id, archived)
            return true
        }
        if (isPaseo) {
            if (archived) {
                paseo.archive(id)
                return true
            }
            return false
        }
        backendOf(agent).setArchived(id, archived)
        return true
    }

    fun stopStreaming(conversation: Conversation?) {
        when (ownerOf(conversation)) {
            Owner.SIWC -> conversation?.id?.let(siwc::stop)
            Owner.ACP -> conversation?.id?.let(acp::cancel)
            Owner.PASEO -> paseo.stopCurrent()
            Owner.NATIVE -> backendOf(conversation?.agent).stopStreaming()
        }
    }
}
