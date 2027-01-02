package com.agclio.data.agent

import com.agclio.data.memory.AgentMemory
import com.agclio.data.local.OpenCodeExtractionScope
import com.agclio.data.memory.MemoryAutoExtractor
import com.agclio.data.memory.MemoryBridgeClient
import com.agclio.data.remote.PromptExpansion
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.MessageRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Legacy remote/cloud explicit memory completion only. Local native writes
 * and opt-in OpenCode extraction are owned by Rust's accepted-turn transaction. */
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
        nativeExplicit: Boolean = false,
    ) {
        if (!AgentMemory.enabled.value || !AgentMemory.canWrite(agent)) return
        if (nativeExplicit) return // The accepted native turn already has the Rust write owner.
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
            // Only legacy completion without a Rust native write owner reaches this path.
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
        // Rust generates and persists OpenCode extraction; this is status projection only.
        if (AgentMemory.extractMode.value == "opencode") MemoryAutoExtractor.refreshRustStatus()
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
