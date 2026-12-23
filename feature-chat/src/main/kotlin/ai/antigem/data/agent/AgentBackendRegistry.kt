package ai.antigem.data.agent

import ai.antigem.data.agent.acp.AcpSessionFacade
import ai.antigem.data.session.ProviderCapabilities
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.data.session.toProviderId
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf

/**
 * Owns multi-backend lifecycle routing inside `data.agent` so [ai.antigem.ui.chat.ChatViewModel]
 * delegates backend selection, display-focus detach, and common conversation operations through
 * one registry rather than duplicating 4/5-way `when` branches.
 *
 * When [rustHub] is attached, every provider listed in [rustProviders] routes directly through
 * Rust `session-runtime-v2` without dual-write compatibility shells.
 */
class AgentBackendRegistry(
    private val agy: AgentChatBackend,
    private val claude: AgentChatBackend,
    private val openCode: AgentChatBackend,
    private val codex: AgentChatBackend,
    val acp: AcpSessionFacade,
    private val dsh: AgentChatBackend? = null,
    val rustHub: RustSessionHub? = null,
    private val rustProviders: Set<ProviderId> = ProviderId.entries.toSet(),
) {
    internal val fallbackFailures = RuntimeFailureJournal()

    private val legacyBackends: List<AgentChatBackend> = listOfNotNull(agy, claude, openCode, codex, dsh)

    private fun providerOf(agent: AgentKind?): ProviderId = when (agent) {
        AgentKind.CLAUDE -> ProviderId.CLAUDE
        AgentKind.OPENCODE -> ProviderId.OPENCODE
        AgentKind.CODEX -> ProviderId.CODEX
        AgentKind.DSH -> ProviderId.DSH
        else -> ProviderId.AGY
    }

    fun rustBackend(provider: ProviderId): RustAgentChatBackend? =
        rustHub?.takeIf { provider in rustProviders }?.backend(provider)

    fun rustBackendFor(conversation: Conversation?): RustAgentChatBackend? =
        conversation?.let { rustBackend(it.toProviderId()) }

    fun capabilitiesFor(conversation: Conversation?): ProviderCapabilities? =
        rustBackendFor(conversation)?.currentCapabilities(conversation?.id)

    /** Live capability map across all registered Rust providers for capability-driven UI gating. */
    fun capabilitiesByProvider(): Flow<Map<ProviderId, ProviderCapabilities>> {
        val entries = ProviderId.entries.mapNotNull { provider ->
            rustBackend(provider)?.let { backend -> provider to backend }
        }
        if (entries.isEmpty()) return flowOf(emptyMap())
        return combine(entries.map { it.second.capabilities }) {
            buildMap {
                entries.forEach { (provider, backend) ->
                    backend.currentCapabilities()?.let { put(provider, it) }
                }
            }
        }
    }

    /** Combines run states across every active backend without hardcoding agent kinds. */
    fun nativeRunStates(): Flow<List<AgentRunSnapshot>> {
        val flows = buildList {
            for (agent in listOf(AgentKind.AGY, AgentKind.CLAUDE, AgentKind.OPENCODE, AgentKind.CODEX, AgentKind.DSH)) {
                val rust = rustBackend(providerOf(agent))
                if (rust != null) {
                    add(rust.runState)
                } else {
                    legacyBackends.firstOrNull { it.kind == agent }?.let { add(it.runState) }
                }
            }
            rustBackend(ProviderId.ACP)?.let { add(it.runState) }
            rustBackend(ProviderId.PASEO)?.let { add(it.runState) }
        }
        return if (flows.isEmpty()) flowOf(emptyList()) else combine(flows) { it.toList() }
    }

    enum class Owner { NATIVE, PASEO, ACP }

    fun ownerOf(conversation: Conversation?): Owner = classifyOwner(conversation)

    fun nativeAgentOf(conversation: Conversation?): AgentKind? =
        conversation?.takeIf { ownerOf(it) == Owner.NATIVE }?.agent

    companion object {
        // An explicit Agent choice changes the display owner, not the title of
        // a draft. Providers may create a real session before the first message.
        internal fun requiresNewChatForAgent(conversation: Conversation?, agent: AgentKind): Boolean =
            conversation == null || classifyOwner(conversation) != Owner.NATIVE || conversation.agent != agent

        internal fun classifyOwner(conversation: Conversation?): Owner = when {
            conversation?.paseo == true -> Owner.PASEO
            conversation?.acpProvider != null -> Owner.ACP
            else -> Owner.NATIVE
        }
    }

    fun ownsAcp(id: String?): Boolean = id != null && (rustBackend(ProviderId.ACP)?.conversations?.value?.any { it.id == id } == true || id in acp.sessions.value)

    fun controlBackend(conversation: Conversation): AgentChatControlBackend? =
        rustBackend(conversation.toProviderId()) ?: when (ownerOf(conversation)) {
            Owner.ACP -> acp.takeIf { ownsAcp(conversation.id) }
            else -> null
        }

    fun messageDeliveryBackend(conversation: Conversation): AgentMessageDeliveryBackend? =
        rustBackend(conversation.toProviderId()) ?: when (ownerOf(conversation)) {
            Owner.NATIVE -> backendOf(conversation.agent) as? AgentMessageDeliveryBackend
            Owner.ACP -> controlBackend(conversation) as? AgentMessageDeliveryBackend
            Owner.PASEO -> null
        }

    /** Look up the live owner catalogs, not the filtered/asynchronous sidebar projection. */
    fun findConversation(id: String, focused: Conversation?): Conversation? {
        focused?.takeIf { it.id == id }?.let { return it }
        rustHub?.allInitializedBackends()?.forEach { backend ->
            backend.conversations.value.firstOrNull { it.id == id }?.let { return it }
        }
        acp.sessions.value[id]?.transcript?.conversation?.let { return it }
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

    fun selectModel(conversation: Conversation?, modelId: String) {
        if (conversation != null && ownerOf(conversation) == Owner.NATIVE && conversation.agent == AgentKind.DSH && dsh != null) {
            dsh.selectModel(modelId)
            return
        }
        if (conversation != null) {
            rustBackend(conversation.toProviderId())?.let {
                it.selectModel(conversation.id, modelId)
                return
            }
        }
        when (ownerOf(conversation)) {
            Owner.ACP -> conversation?.let { controlBackend(it)?.selectModel(it.id, modelId) }
            Owner.PASEO -> Unit
            Owner.NATIVE -> backendOf(conversation?.agent).selectModel(modelId)
        }
    }

    fun backendOf(agent: AgentKind?): AgentChatBackend {
        val provider = providerOf(agent)
        rustBackend(provider)?.let { return it }
        return when (agent) {
            AgentKind.CLAUDE -> claude
            AgentKind.OPENCODE -> openCode
            AgentKind.CODEX -> codex
            AgentKind.DSH -> dsh ?: agy
            else -> agy
        }
    }

    fun refreshRustSessions(agents: Set<AgentKind>) {
        agents.forEach { agent -> rustBackend(providerOf(agent))?.onAppForegrounded() }
        rustHub?.allInitializedBackends()
            ?.filter { it.provider == ProviderId.ACP || it.provider == ProviderId.PASEO }
            ?.forEach { it.onAppForegrounded() }
    }

    /** Detaches UI display focus from every backend except [keep] (or keeps Paseo when [keep] is null). */
    fun detachAllExcept(keep: AgentKind? = null) {
        for (backend in legacyBackends) {
            if (backend.kind != keep) backend.detach()
        }
        rustHub?.detachAllExcept(keep?.let(::providerOf))
    }

    /** Detaches UI display focus from every backend except [keepProvider] (used for Rust ACP/Paseo cutover). */
    fun detachAllExceptProvider(keepProvider: ProviderId?) {
        for (backend in legacyBackends) {
            if (providerOf(backend.kind) != keepProvider) backend.detach()
        }
        rustHub?.detachAllExcept(keepProvider)
    }

    fun renameConversation(conversation: Conversation, title: String) {
        val id = conversation.id
        rustBackend(conversation.toProviderId())?.let {
            it.renameConversation(id, title)
            return
        }
        when (ownerOf(conversation)) {
            Owner.ACP -> acp.rename(id, title)
            Owner.PASEO -> Unit
            Owner.NATIVE -> backendOf(conversation.agent).renameConversation(id, title)
        }
    }

    fun setArchived(conversation: Conversation, archived: Boolean): Boolean {
        val id = conversation.id
        rustBackend(conversation.toProviderId())?.let {
            it.setArchived(id, archived)
            return true
        }
        when (ownerOf(conversation)) {
            Owner.ACP -> acp.archive(id, archived)
            Owner.PASEO -> return false
            Owner.NATIVE -> backendOf(conversation.agent).setArchived(id, archived)
        }
        return true
    }

    fun stopStreaming(conversation: Conversation?) {
        if (conversation == null) return
        rustBackend(conversation.toProviderId())?.let {
            it.stopStreaming(conversation)
            return
        }
        when (ownerOf(conversation)) {
            Owner.ACP -> acp.cancel(conversation.id)
            Owner.PASEO -> Unit
            Owner.NATIVE -> backendOf(conversation.agent).stopStreaming(conversation)
        }
    }
}

fun isPaseoDraftId(id: String?): Boolean =
    id != null && (id.startsWith("paseo-draft:") || id.startsWith("paseo-new-"))

fun isAcpDraftId(id: String?): Boolean =
    id != null && id.startsWith("acp-new-")
