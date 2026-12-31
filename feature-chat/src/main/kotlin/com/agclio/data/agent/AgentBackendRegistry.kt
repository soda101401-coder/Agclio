package com.agclio.data.agent

import com.agclio.data.session.ProviderCapabilities
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RustAgentChatBackend
import com.agclio.data.session.SessionRunDirectory
import com.agclio.data.session.toProviderId
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Owns multi-backend lifecycle routing inside `data.agent` so [com.agclio.ui.chat.ChatViewModel]
 * delegates backend selection, display-focus detach, and common conversation operations through
 * one registry rather than duplicating 4/5-way `when` branches.
 *
 * All ordinary chat owners are registered in the same Rust `session-runtime-v2` hub.
 */
class AgentBackendRegistry(val rustHub: RustSessionHub) {
    internal val fallbackFailures = RuntimeFailureJournal()

    fun rustBackend(provider: ProviderId): RustAgentChatBackend = rustHub.backend(provider)

    fun rustBackendFor(conversation: Conversation?): RustAgentChatBackend? =
        conversation?.let { rustBackend(it.toProviderId()) }

    fun capabilitiesFor(conversation: Conversation?): ProviderCapabilities? =
        rustBackendFor(conversation)?.currentCapabilities(conversation?.id)

    /** Live capability map across all registered Rust providers for capability-driven UI gating. */
    fun capabilitiesByProvider(): Flow<Map<ProviderId, ProviderCapabilities>> {
        val entries = ProviderId.entries.map { provider -> provider to rustBackend(provider) }
        return combine(entries.map { it.second.capabilities }) {
            buildMap {
                entries.forEach { (provider, backend) ->
                    backend.currentCapabilities()?.let { put(provider, it) }
                }
            }
        }
    }

    /** Every native owner is Rust; no independent legacy run-state overlay. */
    fun nativeRunChanges(): Flow<Unit> = combine(ProviderId.entries.map { provider ->
        rustBackend(provider).observeScopedRunChanges()
    }) { Unit }

    suspend fun currentRunDirectory(profile: String): SessionRunDirectory {
        val backends = ProviderId.entries.map { provider -> provider to rustBackend(provider) }
        // Capture mutable owner/focus state on its coroutine. Only immutable row projection leaves it.
        val hosts = backends.associate { (provider, backend) -> provider to backend.currentRunHost() }
        val focused = backends.mapNotNull { (_, backend) -> backend.currentScopedRun() }
        val catalogs = backends.mapNotNull { (_, backend) -> backend.currentRunCatalogSnapshot() }
        return projectFocusedRunDirectory(profile, hosts, focused, catalogs)
    }

    enum class Owner { NATIVE, ACP }

    fun ownerOf(conversation: Conversation?): Owner = classifyOwner(conversation)

    fun nativeAgentOf(conversation: Conversation?): AgentKind? =
        conversation?.takeIf { ownerOf(it) == Owner.NATIVE }?.agent

    companion object {
        // An explicit Agent choice changes the display owner, not the title of
        // a draft. Providers may create a real session before the first message.
        internal fun requiresNewChatForAgent(conversation: Conversation?, agent: AgentKind): Boolean =
            conversation == null || classifyOwner(conversation) != Owner.NATIVE || conversation.agent != agent

        internal fun classifyOwner(conversation: Conversation?): Owner = when {
            conversation?.acpProvider != null -> Owner.ACP
            else -> Owner.NATIVE
        }
    }

    fun controlBackend(conversation: Conversation): AgentChatControlBackend? =
        rustBackendFor(conversation)

    fun messageDeliveryBackend(conversation: Conversation): AgentMessageDeliveryBackend? =
        rustBackendFor(conversation)

    /** Look up the live owner catalogs, not the filtered/asynchronous sidebar projection. */
    fun findConversation(id: String, focused: Conversation?, provider: ProviderId? = null): Conversation? {
        if (id.isBlank()) return null
        val candidates = ArrayList<Conversation>()
        focused?.takeIf { it.id == id && rustBackend(it.toProviderId()).let { backend ->
            backend.ownsKnownSession(id) || backend.isDraft(id)
        } }?.let(candidates::add)
        rustHub.allInitializedBackends().forEach { backend ->
            if (backend.ownsKnownSession(id)) candidates.addAll(backend.conversations.value.filter { it.id == id })
        }
        // Legacy ID-only callers cannot choose between different native owners.
        return candidates.filter { provider == null || it.toProviderId() == provider }
            .distinctBy { it.toProviderId() }.singleOrNull()
    }

    /** A same-storage, old-generation row is only a history-open intent, not command ownership. */
    fun findHistorySelectionCandidate(id: String, provider: ProviderId? = null): Conversation? =
        rustHub.allInitializedBackends().filter { provider == null || it.provider == provider }.mapNotNull { it.historySelectionCandidate(id) }
            .distinctBy { it.toProviderId() }.singleOrNull()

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
        val chat = conversation ?: return
        rustBackendFor(chat)?.selectModel(chat.id, modelId)
    }

    fun backendOf(agent: AgentKind?): RustAgentChatBackend = rustBackend(agent?.toProviderId() ?: ProviderId.AGY)

    fun refreshRustSessions(agents: Set<AgentKind>) {
        agents.forEach { agent -> backendOf(agent).onAppForegrounded() }
        rustHub.allInitializedBackends()
            .filter { it.provider == ProviderId.ACP }
            .forEach { it.onAppForegrounded() }
    }

    fun warmRustHistoryCatalogs(agents: Set<AgentKind>) {
        (agents.map(::backendOf) + rustBackend(ProviderId.ACP)).distinctBy { it.provider }
            .forEach { it.warmHistoryCatalog() }
    }

    /** Detach UI display focus; the Rust owner keeps executing accepted turns. */
    fun detachAllExcept(keep: AgentKind? = null) = detachAllExceptProvider(keep?.toProviderId())

    fun detachAllExceptProvider(keepProvider: ProviderId?) = rustHub.detachAllExcept(keepProvider)

    fun renameConversation(conversation: Conversation, title: String) {
        rustBackendFor(conversation)?.renameConversation(conversation.id, title)
    }

    fun setArchived(conversation: Conversation, archived: Boolean) {
        rustBackendFor(conversation)?.setArchived(conversation.id, archived)
    }

    fun deleteConversation(conversation: Conversation, onDeleted: () -> Unit, onFailure: (String) -> Unit) {
        val backend = rustBackendFor(conversation) ?: return onFailure("会话所属后端不可用。")
        backend.deleteConversationWithReceipt(conversation.id, onDeleted, onFailure)
    }

    fun forkConversation(conversation: Conversation, maySelect: () -> Boolean, beforeSelect: () -> Unit,
        afterSelect: (String) -> Unit, onFailure: (String) -> Unit) {
        val backend = rustBackendFor(conversation) ?: return onFailure("会话所属后端不可用。")
        backend.forkConversationWithSelection(conversation.id, maySelect, beforeSelect, afterSelect, onFailure)
    }

    fun sessionRuntimeId(conversation: Conversation?): String? =
        conversation?.let { rustBackendFor(it)?.sessionRuntimeId(it.id)?.takeIf(String::isNotBlank) }

    fun stopStreaming(conversation: Conversation?) {
        val chat = conversation ?: return
        rustBackendFor(chat)?.stopStreaming(chat)
    }

}

/**
 * Declarative per-provider UI & turn policy (modeled on t3code ProviderClientDefinition),
 * replacing scattered `when (agent)` turn/composer quirks in `feature-chat`.
 */
data class ProviderUiPolicy(
    val appendTurnContext: Boolean = false,
    val allowsCloudSend: Boolean = true,
    val nativeSlashAliases: Set<String> = emptySet(),
) {
    fun matchesNativeSlashAlias(leadingCommand: String): Boolean =
        nativeSlashAliases.any { leadingCommand.equals(it, ignoreCase = true) }

    companion object {
        private val DEFAULT = ProviderUiPolicy()
        private val BY_AGENT: Map<AgentKind, ProviderUiPolicy> = mapOf(
            AgentKind.CODEX to ProviderUiPolicy(
                allowsCloudSend = true,
                nativeSlashAliases = setOf("/compact"),
            ),
            AgentKind.AGY to ProviderUiPolicy(
                nativeSlashAliases = setOf("/btw", "/side"),
            ),
            AgentKind.DSH to ProviderUiPolicy(
                appendTurnContext = true,
            ),
        )

        fun forAgent(agent: AgentKind?): ProviderUiPolicy = agent?.let(BY_AGENT::get) ?: DEFAULT
    }
}


fun isAcpDraftId(id: String?): Boolean =
    id != null && id.startsWith("acp-new-")
