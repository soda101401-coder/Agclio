package ai.antigem.data.agent

import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryAutoExtractor
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

/**
 * Listens for completed chat turns (and opened conversations) across all agents, then:
 * 1. (Phase 1) Syncs any top-level ```antigem-memory blocks from assistant replies to /api/memory/sync.
 * 2. (Phase 2) When background auto-extraction is enabled and no explicit memory block was applied
 *    in the completed turn, triggers [MemoryAutoExtractor.extractAndSave] asynchronously.
 */
object MemorySync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false

    @Synchronized
    fun start(source: AgentRuntimeObservation) {
        if (started) return
        started = true

        // Sync + optional Phase 2 extraction whenever any chat finishes a turn
        scope.launch {
            ChatCompletionMonitor.events.collect { conversation ->
                syncConversation(source, conversation, allowAutoExtract = true)
            }
        }

        // Also sync any unsynced ```antigem-memory blocks when opening an existing chat
        scope.launch {
            source.currentConversation
                .distinctUntilChangedBy { it?.id }
                .collect { conversation ->
                    if (conversation != null) {
                        syncConversation(source, conversation, allowAutoExtract = false)
                    }
                }
        }
    }

    private suspend fun syncConversation(
        source: AgentRuntimeObservation,
        conversation: Conversation,
        allowAutoExtract: Boolean
    ) {
        val canWrite = AgentMemory.canWrite(conversation.agent)
        val phase1Enabled = AgentMemory.enabled.value && canWrite
        val mode = AgentMemory.extractMode.value
        val baseUrl = AgentMemory.extractBaseUrl.value.trim().lowercase()
        val hasCloudCredential = AgentMemory.extractApiKey.value.isNotBlank() ||
            baseUrl.startsWith("http://127.0.0.1") || baseUrl.startsWith("http://localhost")
        val phase2Enabled = allowAutoExtract &&
            AgentMemory.enabled.value &&
            canWrite &&
            (mode == "opencode" || (mode == "cloud" && hasCloudCredential))
        if (!phase1Enabled && !phase2Enabled) return

        val messages = loadMessagesFor(source, conversation)
        if (messages.isEmpty()) return

        val turns = messages.mapNotNull { msg ->
            val role = when (msg.role) {
                MessageRole.USER -> "user"
                MessageRole.ASSISTANT -> "assistant"
                else -> return@mapNotNull null
            }
            val rawText = if (role == "user") PromptExpansion.collapse(msg.content) else msg.content
            val text = rawText.trim()
            if (text.isEmpty()) return@mapNotNull null
            MemoryBridgeClient.Turn(role = role, text = text, at = msg.createdAt)
        }
        if (turns.isEmpty()) return

        val agentKey = conversation.agent.name.lowercase()
        val project = conversation.workspaceUri?.takeIf { it.isNotBlank() }
        val storageScope = MemoryBridgeClient.storageScope()

        var appliedExplicit = false
        if (phase1Enabled) {
            val hasBlock = turns.any {
                it.role == "assistant" && (it.text.contains("antigem-memory") || it.text.contains("agclio-memory"))
            }
            if (hasBlock) {
                MemoryBridgeClient.sync(
                    chatId = conversation.id,
                    agent = agentKey,
                    project = project,
                    title = PromptExpansion.cleanTitle(conversation.title),
                    turns = turns,
                    history = false,
                    scope = storageScope
                ).onSuccess { applied ->
                    if (applied.isNotEmpty()) {
                        appliedExplicit = true
                        AgentMemory.changed()
                    }
                }
            }
        }

        if (phase2Enabled && !appliedExplicit) {
            MemoryAutoExtractor.extractAndSave(
                chatId = conversation.id,
                agent = agentKey,
                project = project,
                turns = turns,
                scope = storageScope
            )
        }
    }

    private suspend fun loadMessagesFor(
        source: AgentRuntimeObservation,
        conversation: Conversation
    ): List<ChatMessage> {
        val current = source.currentConversation.value
        if (current?.id == conversation.id) {
            val foreground = source.messages.value.filter { it.conversationId == conversation.id }
            if (foreground.isNotEmpty()) return foreground
        }
        return runCatching {
            when (conversation.agent) {
                AgentKind.CLAUDE -> source.loadClaudeMessages(conversation.id)
                AgentKind.OPENCODE -> source.loadOpenCodeMessages(conversation.id)
                AgentKind.CODEX -> source.loadCodexMessages(conversation.id)
                AgentKind.AGY, AgentKind.DSH -> source.messages.value.filter { it.conversationId == conversation.id }
            }
        }.getOrDefault(emptyList())
    }
}
