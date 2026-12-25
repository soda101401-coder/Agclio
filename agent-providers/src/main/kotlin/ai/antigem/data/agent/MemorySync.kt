package ai.antigem.data.agent

import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.local.OpenCodeExtractionScope
import ai.antigem.data.memory.MemoryAutoExtractor
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Writes only replies to a live, app-submitted turn, never a reopened transcript. */
object MemorySync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false

    private data class Pending(
        val agent: AgentKind,
        val storage: String,
        val startedAt: Long,
        val previousIds: Set<String>,
        val namespace: String = MemoryBridgeClient.DEFAULT_NAMESPACE,
        val openCodeScope: OpenCodeExtractionScope? = null,
    )

    private val pending = LinkedHashMap<String, Pending>()

    @Synchronized
    fun arm(
        chatId: String,
        agent: AgentKind,
        storage: String,
        startedAt: Long,
        previousIds: Set<String>,
        namespace: String = MemoryBridgeClient.DEFAULT_NAMESPACE,
        openCodeScope: OpenCodeExtractionScope? = null,
    ) {
        if (!AgentMemory.enabled.value || !AgentMemory.canWrite(agent)) return
        if (chatId.isBlank() || storage.endsWith(":unavailable")) return
        val ns = MemoryBridgeClient.normalizeNamespace(namespace)
        // Supplemental input must not replace the original turn's baseline.
        pending.putIfAbsent(chatId, Pending(agent, storage, startedAt, previousIds, ns, openCodeScope))
        while (pending.size > 128) pending.remove(pending.keys.first())
    }

    @Synchronized
    fun disarm(chatId: String, startedAt: Long) {
        if (pending[chatId]?.startedAt == startedAt) pending.remove(chatId)
    }

    @Synchronized
    private fun take(chatId: String): Pending? = pending.remove(chatId)

    @Synchronized
    fun start(source: AgentRuntimeObservation) {
        if (started) return
        started = true
        scope.launch {
            ChatCompletionMonitor.events.collect { (conversation) ->
                val turn = take(conversation.id) ?: return@collect
                try {
                    syncConversation(source, conversation, turn)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    android.util.Log.w("MemorySync", "Unable to persist completed memory write", failure)
                }
            }
        }
    }

    private suspend fun syncConversation(source: AgentRuntimeObservation, conversation: Conversation, turn: Pending) {
        if (conversation.agent != turn.agent || !AgentMemory.enabled.value || !AgentMemory.canWrite(turn.agent)) return
        val extraction = turn.openCodeScope.takeIf { AgentMemory.extractMode.value == "opencode" }
        extraction?.requireCurrent()
        val messages = loadMessagesFor(source, conversation)
        extraction?.requireCurrent()
        val fresh = completedMemoryReplies(messages, conversation.id, turn.startedAt, turn.previousIds)
        if (fresh.isEmpty()) return
        val blocks = fresh.filter { it.content.contains("antigem-memory") || it.content.contains("agclio-memory") }
        if (blocks.isNotEmpty()) {
            val isDot = turn.namespace == MemoryBridgeClient.DOT_NAMESPACE
            val applied = MemoryBridgeClient.sync(
                chatId = conversation.id,
                agent = turn.agent.name.lowercase(),
                project = if (isDot) null else conversation.workspaceUri.takeIf { it.isNotBlank() },
                title = PromptExpansion.cleanTitle(conversation.title),
                turns = blocks.map { MemoryBridgeClient.Turn("assistant", it.content, it.createdAt) },
                history = false,
                scope = turn.storage,
                namespace = turn.namespace,
            ).getOrThrow()
            if (applied.isNotEmpty()) {
                AgentMemory.changed()
                return
            }
        }
        // Keep the explicitly configured background extraction option, but never
        // call it just because a user opens a historical conversation.
        val mode = AgentMemory.extractMode.value
        val baseUrl = AgentMemory.extractBaseUrl.value.trim().lowercase()
        val hasCredential = AgentMemory.extractApiKey.value.isNotBlank() ||
            baseUrl.startsWith("http://127.0.0.1") || baseUrl.startsWith("http://localhost")
        if (mode == "opencode" || (mode == "cloud" && hasCredential)) {
            val turns = messages.filter { it.conversationId == conversation.id && it.createdAt >= turn.startedAt }
                .mapNotNull { message ->
                    when (message.role) {
                        MessageRole.USER -> MemoryBridgeClient.Turn("user", PromptExpansion.collapse(message.content), message.createdAt)
                        MessageRole.ASSISTANT -> if (message in fresh) MemoryBridgeClient.Turn("assistant", message.content, message.createdAt) else null
                        else -> null
                    }
                }
            val isDot = turn.namespace == MemoryBridgeClient.DOT_NAMESPACE
            MemoryAutoExtractor.extractAndSave(
                conversation.id,
                turn.agent.name.lowercase(),
                if (isDot) null else conversation.workspaceUri.takeIf { it.isNotBlank() },
                turns,
                scope = turn.storage,
                namespace = turn.namespace,
                openCodeScope = turn.openCodeScope,
            )
        }
    }

    private suspend fun loadMessagesFor(source: AgentRuntimeObservation, conversation: Conversation): List<ChatMessage> {
        val foreground = source.messages.value.filter { it.conversationId == conversation.id }
        if (source.currentConversation.value?.id == conversation.id && foreground.isNotEmpty()) return foreground
        return source.loadMemoryMessages(conversation)
    }
}

/** Native transcript timestamps may be rounded to seconds. The previous IDs
 * and accepted-send time jointly exclude loaded historical assistant messages. */
internal fun completedMemoryReplies(
    messages: List<ChatMessage>,
    chatId: String,
    startedAt: Long,
    previousIds: Set<String>,
): List<ChatMessage> = messages.filter {
    it.conversationId == chatId && it.role == MessageRole.ASSISTANT && !it.isStreaming &&
        it.id !in previousIds && it.createdAt >= startedAt - 999L
}
