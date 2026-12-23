package ai.antigem.ui.chat

import android.content.Context
import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustClaudeRuntime
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.preferences.TokenUsageStatsStore
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import java.util.Locale

private data class TokenUsageObservation(
    val engine: String,
    val scope: String,
    val summary: SessionUsageSummary,
    val conversationCreatedAt: Long,
    val collectionStartedAt: Long,
)

@OptIn(ExperimentalCoroutinesApi::class)
internal fun observeLocalTokenUsage(
    context: Context,
    scope: CoroutineScope,
    currentConversation: StateFlow<Conversation?>,
    registry: AgentBackendRegistry,
) {
    TokenUsageStatsStore.init(context, onlyWhenCollecting = true)
    scope.launch {
        TokenUsageStatsStore.collectionStart.flatMapLatest { started ->
            if (started == null) return@flatMapLatest emptyFlow()
            currentConversation.filterNotNull()
                .distinctUntilChangedBy { listOf(it.id, it.sessionId, it.agent.name, it.acpProvider, it.paseo) }
                .flatMapLatest { conversation ->
                    boundTokenObservations(context, registry, conversation, started)
                }
        }.collect { observed ->
            TokenUsageStatsStore.recordSessionUsage(
                observed.engine, observed.scope, observed.summary,
                observed.conversationCreatedAt, observed.collectionStartedAt,
            )
        }
    }
}

/** Match usage to its producer and exact conversation before deriving any local ledger key. */
private fun boundTokenObservations(
    context: Context,
    registry: AgentBackendRegistry,
    conversation: Conversation,
    collectionStartedAt: Long,
): Flow<TokenUsageObservation> {
    val profile = AgentPersistentStorage.activeProfile(context)
    fun sample(engine: String, runtime: String?, account: String?, summary: SessionUsageSummary): TokenUsageObservation? {
        if (runtime.isNullOrBlank() || summary.conversationId != conversation.id || !summary.hasAnyData ||
            profile != AgentPersistentStorage.activeProfile(context)
        ) return null
        val namespace = listOf(profile, runtime, account.orEmpty(), conversation.sessionId)
            .joinToString("") { "${it.length}:$it" }
        val usage = if (summary.costCurrency?.equals("USD", ignoreCase = true) == false) {
            summary.copy(totalCostUsd = null, modelRecords = summary.modelRecords.map { it.copy(costUsd = null) })
        } else summary
        return TokenUsageObservation(engine, namespace, usage, conversation.createdAt, collectionStartedAt)
    }

    return when (registry.ownerOf(conversation)) {
        AgentBackendRegistry.Owner.PASEO -> (registry.rustHub?.backend(ProviderId.PASEO)?.sessionUsage ?: emptyFlow()).mapNotNull { summary ->
            if (!summary.hasAnyData || summary.conversationId != conversation.id) return@mapNotNull null
            sample("paseo", RuntimeEnvironments.current(context).id, null, summary)
        }
        AgentBackendRegistry.Owner.ACP -> {
            val rustAcpUsage = registry.rustHub?.backend(ProviderId.ACP)?.sessionUsage
                ?: kotlinx.coroutines.flow.flowOf(ai.antigem.domain.model.SessionUsageSummary.EMPTY)
            combine(rustAcpUsage, registry.acp.sessions) { rustUsage, sessions ->
                val session = sessions[conversation.id]
                val providerId = conversation.acpProvider?.takeIf { it.isNotBlank() }
                    ?: session?.transcript?.provider?.id
                    ?: "acp"
                if (rustUsage.hasAnyData && rustUsage.conversationId == conversation.id) {
                    val runtimeId = session?.transcript?.runtimeId?.takeIf { it.isNotBlank() }
                        ?: RuntimeEnvironments.current(context).id
                    sample("acp:$providerId", runtimeId, session?.transcript?.accountIdentity, rustUsage)
                } else if (session != null) {
                    val transcript = session.transcript
                    if (transcript.conversation.id != conversation.id ||
                        transcript.conversation.sessionId != conversation.sessionId ||
                        transcript.provider.id != conversation.acpProvider
                    ) null
                    else sample("acp:${transcript.provider.id}", transcript.runtimeId, transcript.accountIdentity, session.sessionUsageSnapshot())
                } else null
            }.filterNotNull()
        }
        AgentBackendRegistry.Owner.NATIVE -> {
            val backend = registry.backendOf(conversation.agent)
            if (backend.kind != conversation.agent) return emptyFlow()
            backend.sessionUsage.mapNotNull { summary ->
                val focused = backend.currentConversation.value
                if (focused?.id != conversation.id || focused.sessionId != conversation.sessionId) return@mapNotNull null
                sample(backend.kind.name.lowercase(Locale.ROOT), backend.boundUsageRuntime(context, focused.id), null, summary)
            }
        }
    }
}

private fun AgentChatBackend.boundUsageRuntime(context: Context, id: String): String? = when (this) {
    is RustAgentChatBackend -> when (provider) {
        ProviderId.AGY -> LocalServerManager.agyHubCascadeRuntimeId(context, id)
            ?: RuntimeEnvironments.current(context).id
        ProviderId.CLAUDE -> RustClaudeRuntime.runtimeIdForSession(context, id)
            ?: RuntimeEnvironments.current(context).id
        ProviderId.CODEX, ProviderId.OPENCODE, ProviderId.DSH, ProviderId.ACP ->
            RuntimeEnvironments.current(context).id
        else -> null
    }
    is DshChatBackend -> nativeRuntimeId(id)
    else -> null
}
