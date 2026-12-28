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
 * Mirrors only confirmed legacy execution paths into the unified conversation store.
 * Rust SessionRuntime writes its own snapshots and catalog at durable native events.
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
            ChatCompletionMonitor.events.collect { completion ->
                val historyScope = completion.legacyHistoryScope ?: return@collect
                val conversation = completion.conversation
                try {
                    mirrorConversation(source, conversation, historyScope, legacyOnly = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    android.util.Log.w("UnifiedHistorySync", "Unable to mirror conversation ${conversation.id}", failure)
                }
            }
        }
    }

    /** Explicit cold-history import is separate from the automatic legacy mirror. */
    suspend fun mirrorNow(
        source: AgentRuntimeObservation,
        conversation: Conversation,
        historyScope: String = UnifiedConversationStore.storageScope(),
        rustStillMissing: suspend () -> Boolean,
    ): Boolean = mirrorConversation(source, conversation, historyScope, legacyOnly = false, rustStillMissing = rustStillMissing)

    private suspend fun mirrorConversation(
        source: AgentRuntimeObservation,
        conversation: Conversation,
        historyScope: String,
        legacyOnly: Boolean,
        rustStillMissing: (suspend () -> Boolean)? = null,
    ): Boolean {
        fun canWrite(): Boolean = historyMirrorAdmission(
            historyScope, UnifiedConversationStore.storageScope(), AuthPreferences.isRemoteEndpoint(),
            !legacyOnly || source.ownsLegacyConversationHistory(conversation), conversation.id,
        )
        if (!canWrite()) return false
        val catalogScope = ConversationCatalogBridgeClient.localStorageScope()
        val foreground = source.messages.value
        val legacyForeground = (legacyOnly || source.ownsLegacyConversationHistory(conversation)) &&
            legacyHistorySourceMatches(conversation, source.currentConversation.value, rustOwned = false) &&
            foreground.any { it.conversationId == conversation.id }
        val rawMessages = if (legacyForeground) {
            foreground
        } else if (legacyOnly) {
            source.loadMemoryMessages(conversation)
        } else {
            source.readUnmirroredHistoryForHandoff(conversation)
        }
        if (!canWrite()) return false
        // A native read may have populated a Rust snapshot, even without a persisted mirror.
        // Let Rust's actual handoff resolver read that snapshot before considering a legacy import.
        // A successful or non-missing Rust receipt must never become a Kotlin write.
        if (!legacyOnly && !historyImportStillNeeded(::canWrite, rustStillMissing ?: return false)) return false
        if (legacyForeground && !source.ownsLegacyConversationHistory(conversation)) return false
        val normalized = normalizeMessages(rawMessages, conversation)
        if (normalized.isEmpty() || !canWrite()) return false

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
            scope = historyScope,
            onlyIfMissing = !legacyOnly,
            provider = UnifiedConversationStore.providerFor(conversation),
        ).isSuccess
        // Modern Rust sessions already own the catalog; only legacy execution writes a row.
        if (ok && catalogScope != null && canWrite() && source.ownsLegacyConversationHistory(conversation)) {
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

internal fun historyMirrorAdmission(
    capturedScope: String,
    currentScope: String,
    remote: Boolean,
    legacyOrExplicitImport: Boolean,
    conversationId: String,
): Boolean = !remote && capturedScope == currentScope &&
    legacyOrExplicitImport && conversationId.isNotBlank()

/** Check the real Rust handoff after native reading, then recheck the exact source before any fallback. */
internal suspend fun historyImportStillNeeded(canWrite: () -> Boolean, rustStillMissing: suspend () -> Boolean): Boolean =
    canWrite() && rustStillMissing() && canWrite()
