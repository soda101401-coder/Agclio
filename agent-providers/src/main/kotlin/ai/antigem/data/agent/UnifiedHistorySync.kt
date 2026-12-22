package ai.antigem.data.agent

import ai.antigem.data.history.UnifiedConversationStore
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.ConversationCatalogBridgeClient
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Mirrors completed conversations from every connected Agent/CLI into Agclio's cross-environment
 * unified conversation store (`/api/conversations/upsert`).
 *
 * Independent of `AgentMemory.enabled`: turning off AI memory injection never disables conversation
 * mirroring for offline viewing, cross-engine handoff, or `@thread` context references.
 */
object UnifiedHistorySync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false

    @Synchronized
    fun start(source: AgentRuntimeObservation) {
        if (started) return
        started = true
        scope.launch {
            ChatCompletionMonitor.events.collect { (conversation) ->
                if (AuthPreferences.isRemoteEndpoint()) return@collect
                if (conversation.id.isBlank()) return@collect
                try {
                    mirrorConversation(source, conversation)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    android.util.Log.w("UnifiedHistorySync", "Unable to mirror conversation ${conversation.id}", failure)
                }
            }
        }
    }

    suspend fun mirrorNow(source: AgentRuntimeObservation, conversation: Conversation): Boolean {
        if (AuthPreferences.isRemoteEndpoint() || conversation.id.isBlank()) return false
        return mirrorConversation(source, conversation)
    }

    private suspend fun mirrorConversation(source: AgentRuntimeObservation, conversation: Conversation): Boolean {
        val catalogScope = ConversationCatalogBridgeClient.localStorageScope()
        val foreground = source.messages.value
        val rawMessages = if (source.currentConversation.value?.id == conversation.id &&
            foreground.any { it.conversationId == conversation.id }) {
            foreground
        } else {
            source.loadMemoryMessages(conversation)
        }
        val normalized = normalizeMessages(rawMessages, conversation)
        if (normalized.isEmpty()) return false

        val engineKey = conversation.acpProvider?.takeIf { it.isNotBlank() }?.let { "acp:$it" }
            ?: conversation.agent.name.lowercase()
        val nativeBindingId = conversation.sessionId.takeIf { it.isNotBlank() } ?: conversation.id
        val createdAt = normalized.first().createdAt.takeIf { it > 0L } ?: conversation.createdAt
        val updatedAt = maxOf(
            normalized.last().createdAt,
            conversation.updatedAt,
            System.currentTimeMillis(),
        )
        val cleanTitle = PromptExpansion.cleanTitle(conversation.title).ifBlank { "New Chat" }
        val ok = UnifiedConversationStore.upsert(
            id = conversation.id,
            title = cleanTitle,
            primaryAgent = engineKey,
            workspaceUri = conversation.workspaceUri,
            createdAt = createdAt,
            updatedAt = updatedAt,
            engineBindings = mapOf(engineKey to nativeBindingId),
            messages = normalized,
        ).isSuccess
        if (ok && catalogScope != null) {
            val rowDto = ai.antigem.data.remote.ConversationCatalogRowDto.fromConversation(
                conversation = conversation.copy(
                    title = cleanTitle,
                    createdAt = createdAt,
                    updatedAt = updatedAt,
                ),
                localOptimistic = false,
                previewOverride = normalized.lastOrNull()?.content.orEmpty().take(160),
                enginesOverride = listOf(engineKey),
            )
            runCatching {
                ConversationCatalogBridgeClient.upsert(
                    rows = listOf(rowDto),
                    source = "native",
                    updatedAtMs = updatedAt,
                    scope = catalogScope,
                )
            }
        }
        return ok
    }

    internal fun normalizeMessages(
        messages: List<ChatMessage>,
        conversation: Conversation,
    ): List<UnifiedConversationStore.UnifiedMessage> {
        val agentName = conversation.acpProvider?.takeIf { it.isNotBlank() }
            ?: conversation.agent.name.lowercase()
        return messages.mapNotNull { msg ->
            if (msg.conversationId != conversation.id || msg.isStreaming) return@mapNotNull null
            val role = when (msg.role) {
                MessageRole.USER -> "user"
                MessageRole.ASSISTANT -> "assistant"
                else -> return@mapNotNull null
            }
            val clean = if (role == "user") PromptExpansion.collapse(msg.content).trim() else msg.content.trim()
            if (clean.isBlank()) return@mapNotNull null
            UnifiedConversationStore.UnifiedMessage(
                id = msg.id,
                role = role,
                content = clean,
                agent = agentName,
                model = msg.modelId?.takeIf { it.isNotBlank() } ?: conversation.modelId,
                createdAt = msg.createdAt,
            )
        }
    }
}
