package ai.antigem.data.agent

import ai.antigem.data.session.ProviderCapabilities
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.data.session.SessionRunDirectory
import ai.antigem.data.session.toProviderId
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Owns multi-backend lifecycle routing inside `data.agent` so [ai.antigem.ui.chat.ChatViewModel]
 * delegates backend selection, display-focus detach, and common conversation operations through
 * one registry rather than duplicating 4/5-way `when` branches.
 *
 * All ordinary chat owners are registered in the same Rust `session-runtime-v2` hub.
 */
class AgentBackendRegistry(val rustHub: RustSessionHub) {
    internal val fallbackFailures = RuntimeFailureJournal()

    fun rustBackend(provider: ProviderId): RustAgentChatBackend = rustHub.backend(provider)

    fun rustBackendFor(conversation: Conversation?): RustAgentChatBackend? =
        conversation?.takeUnless { it.paseo }?.let { rustBackend(it.toProviderId()) }

    fun capabilitiesFor(conversation: Conversation?): ProviderCapabilities? =
        rustBackendFor(conversation)?.currentCapabilities(conversation?.id)

    /** Live capability map across all registered Rust providers for capability-driven UI gating. */
    fun capabilitiesByProvider(): Flow<Map<ProviderId, ProviderCapabilities>> {
        val entries = ProviderId.entries.filterNot { it == ProviderId.PASEO }.map { provider -> provider to rustBackend(provider) }
        return combine(entries.map { it.second.capabilities }) {
            buildMap {
                entries.forEach { (provider, backend) ->
                    backend.currentCapabilities()?.let { put(provider, it) }
                }
            }
        }
    }

    /** Every native owner is Rust; no independent legacy run-state overlay. */
    fun nativeRunChanges(): Flow<Unit> = combine(ProviderId.entries.filterNot { it == ProviderId.PASEO }.map { provider ->
        rustBackend(provider).observeScopedRunChanges()
    }) { Unit }

    fun currentRunDirectory(profile: String): SessionRunDirectory {
        val backends = ProviderId.entries.filterNot { it == ProviderId.PASEO }.map { provider -> provider to rustBackend(provider) }
        return SessionRunDirectory(profile, backends.associate { (provider, backend) -> provider to backend.currentRunHost() },
            backends.mapNotNull { (_, backend) -> backend.currentScopedRun() },
            backends.flatMap { (_, backend) -> backend.currentRunCatalogKeys() }.toSet())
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

    fun controlBackend(conversation: Conversation): AgentChatControlBackend? =
        rustBackendFor(conversation)

    fun messageDeliveryBackend(conversation: Conversation): AgentMessageDeliveryBackend? =
        rustBackendFor(conversation)

    /** Look up the live owner catalogs, not the filtered/asynchronous sidebar projection. */
    fun findConversation(id: String, focused: Conversation?): Conversation? {
        if (id.isBlank()) return null
        val candidates = ArrayList<Conversation>()
        focused?.takeIf { !it.paseo && it.id == id && rustBackend(it.toProviderId()).let { backend ->
            backend.ownsKnownSession(id) || backend.isDraft(id)
        } }?.let(candidates::add)
        rustHub.allInitializedBackends().forEach { backend ->
            if (backend.ownsKnownSession(id)) candidates.addAll(backend.conversations.value.filter { it.id == id })
        }
        // Legacy ID-only callers cannot choose between different native owners.
        return candidates.distinctBy { it.toProviderId() }.singleOrNull()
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

    /** Detach UI display focus; the Rust owner keeps executing accepted turns. */
    fun detachAllExcept(keep: AgentKind? = null) = detachAllExceptProvider(keep?.toProviderId())

    fun detachAllExceptProvider(keepProvider: ProviderId?) = rustHub.detachAllExcept(keepProvider)

    fun renameConversation(conversation: Conversation, title: String) {
        rustBackendFor(conversation)?.renameConversation(conversation.id, title)
    }

    fun setArchived(conversation: Conversation, archived: Boolean) {
        rustBackendFor(conversation)?.setArchived(conversation.id, archived)
    }

    fun deleteConversation(conversation: Conversation) {
        rustBackendFor(conversation)?.deleteConversation(conversation.id)
    }

    fun forkConversation(conversation: Conversation) {
        rustBackendFor(conversation)?.forkConversation(conversation.id)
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
                allowsCloudSend = false,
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

fun isPaseoDraftId(id: String?): Boolean =
    id != null && (id.startsWith("paseo-draft:") || id.startsWith("paseo-new-"))

fun isAcpDraftId(id: String?): Boolean =
    id != null && id.startsWith("acp-new-")
