package ai.antigem.data.remote

import android.app.Application
import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.data.agent.codex.CodexState
import ai.antigem.data.agent.opencode.OpenCodeState
import ai.antigem.data.service.AgclioService
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentNames
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.data.session.SessionRunOwner
import ai.antigem.data.session.toProviderId
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.ui.chat.ChatViewModel
import ai.antigem.ui.chat.ChatViewModelHolder
import ai.antigem.ui.chat.SendMessageResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Wires [ExternalMcpGateway] into Agclio's real [ChatViewModel] / [AgentBackendRegistry]
 * execution pipeline so external local MCP clients (such as Super XiaoAi) can inspect
 * agents/sessions, dispatch prompts, poll replies, and cancel active runs.
 */
class AppExternalMcpAgentBridge(
    private val application: Application
) : ExternalMcpAgentBridge {

    private fun viewModel(): ChatViewModel = ChatViewModelHolder.get(application)

    override fun listAgents(): List<ExternalMcpAgentInfo> {
        val vm = viewModel()
        val enabled = vm.enabledAgents.value
        val defaultAgent = vm.newChatAgent.value
        return AgentKind.entries.map { kind ->
            val (ready, status) = if (kind !in enabled) {
                false to "disabled"
            } else {
                when (kind) {
                    AgentKind.AGY -> when (vm.isServerOnline.value) {
                        true -> true to "ready"
                        false -> false to "offline"
                        null -> false to "checking"
                    }
                    AgentKind.CLAUDE -> {
                        val st = vm.claudeAccount.state.value
                        (st == ClaudeStatus.READY) to st.name.lowercase()
                    }
                    AgentKind.CODEX -> {
                        val st = vm.codexBackend.state.value
                        (st == CodexState.READY) to st.name.lowercase()
                    }
                    AgentKind.OPENCODE -> {
                        val st = vm.openCodeBackend.state.value
                        (st == OpenCodeState.READY) to st.name.lowercase()
                    }
                    AgentKind.DSH -> {
                        val connected = vm.dshBackend.connected.value
                        connected to if (connected) "ready" else "offline"
                    }
                }
            }
            ExternalMcpAgentInfo(
                id = kind.name.lowercase(),
                name = AgentNames.full(kind),
                ready = ready,
                status = status,
                isDefault = kind == defaultAgent
            )
        }
    }

    override fun listSessions(limit: Int): List<ExternalMcpSessionSummary> {
        val vm = viewModel()
        val runStates = vm.activeRunStates.value
        val safeLimit = limit.coerceIn(1, 50)
        return vm.allConversations.value
            .asSequence()
            .filterNot { it.archived }
            .sortedByDescending { it.updatedAt }
            .take(safeLimit)
            .map { conv ->
                val snapshot = runStates[conv]
                val status = resolveSessionStatus(conv, snapshot, isCurrentRunning = isCurrentRunning(vm, conv.id))
                val preview = (conv.runSummary?.takeIf { it.isNotBlank() }
                    ?: conv.summary?.takeIf { it.isNotBlank() }
                    ?: "").take(MAX_PREVIEW_CHARS)
                ExternalMcpSessionSummary(
                    sessionId = conv.id,
                    title = conv.title.ifBlank { "New Chat" },
                    agent = conv.agent.name.lowercase(),
                    status = status,
                    updatedAt = conv.updatedAt,
                    preview = preview
                )
            }
            .toList()
    }

    override fun getSession(sessionId: String): ExternalMcpSessionDetail? {
        val vm = viewModel()
        val conv = findConversation(vm, sessionId) ?: return null
        val snapshot = vm.activeRunStates.value[conv]
        val messages = loadMessagesFor(vm, conv)
        val phase = resolveSessionPhase(conv, snapshot, isCurrentRunning(vm, sessionId))
        val status = phase.sessionStatus()
        val latestReply = extractLatestAssistantReply(messages)
        val pendingPrompt = if (status == STATUS_WAITING_APPROVAL || status == STATUS_WAITING_INPUT) {
            extractPendingPrompt(messages, snapshot, conv)
        } else null
        val errorText = if (vm.currentConversation.value?.id == sessionId) {
            vm.conversationError.value?.takeIf { it.isNotBlank() }
        } else null

        return ExternalMcpSessionDetail(
            sessionId = conv.id,
            title = conv.title.ifBlank { "New Chat" },
            agent = conv.agent.name.lowercase(),
            status = status,
            phase = phase.name.lowercase(),
            latestReply = latestReply,
            pendingPrompt = pendingPrompt,
            updatedAt = maxOf(conv.updatedAt, snapshot?.updatedAtMs ?: 0L),
            error = errorText
        )
    }

    override fun runAgent(
        prompt: String,
        agent: String?,
        sessionId: String?,
        waitSeconds: Int
    ): ExternalMcpRunResult {
        val vm = viewModel()
        val requestedAgent = agent?.let(::parseAgentKind)
        if (agent != null && requestedAgent == null) {
            return ExternalMcpRunResult(
                sessionId = sessionId.orEmpty(),
                agent = agent,
                status = STATUS_FAILED,
                error = "Unknown agent '$agent'. Supported: agy, claude, opencode, codex, dsh."
            )
        }

        // Keep the app process alive during external MCP runs.
        if (!AgclioService.isRunning) {
            runCatching { AgclioService.start(application) }
        }

        return runBlocking {
            val dispatch = withContext(Dispatchers.Main) {
                if (sessionId != null) {
                    val existing = findConversation(vm, sessionId)
                        ?: return@withContext DispatchOutcome(
                            sessionId = sessionId,
                            agent = (requestedAgent ?: vm.newChatAgent.value).name.lowercase(),
                            error = "Session not found: $sessionId"
                        )
                    vm.selectConversation(existing.id)
                } else {
                    val chosen = requestedAgent
                        ?: vm.newChatAgent.value.takeIf { it in vm.enabledAgents.value }
                        ?: vm.enabledAgents.value.firstOrNull()
                        ?: AgentKind.AGY
                    vm.startNewChat(chosen)
                }

                val targetConv = vm.currentConversation.value
                val initialId = sessionId ?: targetConv?.id.orEmpty()
                val agentKind = targetConv?.agent ?: requestedAgent ?: vm.newChatAgent.value
                val resolvedAgent = agentKind.name.lowercase()
                if (initialId.isEmpty() || targetConv?.id != initialId) {
                    return@withContext DispatchOutcome(initialId, resolvedAgent, error = "The target chat is not available.")
                }
                val before = vm.activeRunStates.value[targetConv]
                val priorAssistantIds = vm.messages.value
                    .asSequence()
                    .filter { it.role == MessageRole.ASSISTANT && (initialId.isEmpty() || it.conversationId == initialId) }
                    .map { it.id }
                    .toSet()

                val sendResult = vm.sendMessage(
                    content = prompt,
                    allowAcpConnectionWait = true
                )
                when (sendResult) {
                    SendMessageResult.SUBMITTED,
                    SendMessageResult.QUEUED_FOR_UPLOAD,
                    SendMessageResult.QUEUED_FOR_CONNECTION -> DispatchOutcome(
                        sessionId = initialId,
                        agent = resolvedAgent,
                        priorAssistantIds = priorAssistantIds,
                        observation = ExternalMcpTurnObservation(initialId, agentKind, before?.turnId,
                            vm.activeRunStates.value.owner(targetConv))
                    )
                    SendMessageResult.REJECTED -> DispatchOutcome(
                        sessionId = initialId,
                        agent = resolvedAgent,
                        error = vm.conversationError.value?.takeIf { it.isNotBlank() } ?: "Prompt was rejected by the agent backend."
                    )
                    SendMessageResult.CANCELLED_ORIGIN_CHANGED -> DispatchOutcome(
                        sessionId = initialId,
                        agent = resolvedAgent,
                        error = "Active session changed before prompt could be dispatched."
                    )
                }
            }

            if (dispatch.error != null) {
                return@runBlocking ExternalMcpRunResult(
                    sessionId = dispatch.sessionId,
                    agent = dispatch.agent,
                    status = STATUS_FAILED,
                    error = dispatch.error
                )
            }

            val boundedWaitMs = waitSeconds.coerceIn(0, 25) * 1000L
            val observation = checkNotNull(dispatch.observation)
            observation.followFirstPromptHandoff(vm.currentConversation.value, vm.activeRunStates.value)
            if (boundedWaitMs == 0L) {
                return@runBlocking ExternalMcpRunResult(observation.conversationId, dispatch.agent, STATUS_RUNNING)
            }

            val deadlineMs = System.currentTimeMillis() + boundedWaitMs
            var latest: AgentRunPhase? = null
            while (System.currentTimeMillis() < deadlineMs) {
                observation.followFirstPromptHandoff(vm.currentConversation.value, vm.activeRunStates.value)
                val activeId = observation.conversationId
                latest = observation.phase(observation.scopedSnapshot(vm.activeRunStates.value))
                when (latest) {
                    AgentRunPhase.WAITING_APPROVAL, AgentRunPhase.WAITING_INPUT, AgentRunPhase.FAILED -> {
                        val detail = getSession(activeId)
                        // The live phase may change while history loads. Only return details for the same turn.
                        if (observation.phase(observation.scopedSnapshot(vm.activeRunStates.value)) != latest) continue
                        return@runBlocking ExternalMcpRunResult(
                            activeId, dispatch.agent, latest.sessionStatus(),
                            pendingPrompt = detail?.pendingPrompt, error = detail?.error,
                        )
                    }
                    AgentRunPhase.COMPLETED, AgentRunPhase.INTERRUPTED, AgentRunPhase.CANCELED -> {
                        val reply = if (latest == AgentRunPhase.COMPLETED) {
                            findConversation(vm, activeId)?.let { conv ->
                                loadMessagesFor(vm, conv).lastOrNull {
                                    it.role == MessageRole.ASSISTANT && !it.isStreaming &&
                                        it.conversationId == activeId && it.id !in dispatch.priorAssistantIds
                                }?.content?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_REPLY_CHARS)
                            }
                        } else null
                        if (observation.phase(observation.scopedSnapshot(vm.activeRunStates.value)) != latest) continue
                        return@runBlocking ExternalMcpRunResult(activeId, dispatch.agent, latest.sessionStatus(), reply)
                    }
                    else -> Unit
                }
                delay(POLL_INTERVAL_MS)
            }
            // No result for this exact native turn: report what is known without returning a
            // previous reply or following focus into another chat.
            ExternalMcpRunResult(observation.conversationId, dispatch.agent, latest?.sessionStatus() ?: STATUS_UNKNOWN)
        }
    }

    override fun stopSession(sessionId: String): ExternalMcpStopResult {
        val vm = viewModel()
        val existing = findConversation(vm, sessionId)
            ?: return ExternalMcpStopResult(
                sessionId = sessionId,
                stopped = false,
                message = "Session not found"
            )
        vm.stopConversationFromNotification(existing.id)
        return ExternalMcpStopResult(
            sessionId = existing.id,
            stopped = true,
            message = "Stop requested"
        )
    }

    private fun findConversation(vm: ChatViewModel, sessionId: String): Conversation? = vm.resolveRunConversation(sessionId)

    private fun isCurrentRunning(vm: ChatViewModel, sessionId: String): Boolean =
        vm.currentConversation.value?.id == sessionId && vm.isCurrentChatActivelyRunning.value

    private fun resolveSessionStatus(conv: Conversation, snapshot: AgentRunSnapshot?, isCurrentRunning: Boolean): String =
        resolveSessionPhase(conv, snapshot, isCurrentRunning).sessionStatus()

    private fun resolveSessionPhase(
        conv: Conversation,
        snapshot: AgentRunSnapshot?,
        isCurrentRunning: Boolean
    ): AgentRunPhase {
        val observed = snapshot?.takeIf { it.conversationId == conv.id && it.agent == conv.agent }
        when (val phase = observed?.phase) {
            null, AgentRunPhase.IDLE -> Unit
            AgentRunPhase.COMPLETED -> return if (observed.terminalConfirmed) phase else AgentRunPhase.IDLE
            else -> return phase
        }
        return if (conv.isRunning || isCurrentRunning) AgentRunPhase.GENERATING else AgentRunPhase.IDLE
    }

    private fun AgentRunPhase.sessionStatus(): String = when {
        this == AgentRunPhase.WAITING_APPROVAL -> STATUS_WAITING_APPROVAL
        this == AgentRunPhase.WAITING_INPUT -> STATUS_WAITING_INPUT
        this == AgentRunPhase.FAILED -> STATUS_FAILED
        this == AgentRunPhase.RECONNECTING -> STATUS_UNKNOWN
        isActive -> STATUS_RUNNING
        else -> STATUS_IDLE
    }

    private fun loadMessagesFor(vm: ChatViewModel, conv: Conversation): List<ChatMessage> {
        if (vm.currentConversation.value?.id == conv.id) {
            val live = vm.messages.value.filter { it.conversationId == conv.id }
            if (live.isNotEmpty()) return live
        }
        val loaded = runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(4_000L) {
                runCatching { vm.loadMemoryMessages(conv) }.getOrDefault(emptyList())
            }.orEmpty()
        }
        if (loaded.isNotEmpty()) return loaded
        if (conv.agent == AgentKind.AGY) {
            return vm.agyBackend.messages.value.filter { it.conversationId == conv.id }
        }
        return emptyList()
    }

    private fun extractLatestAssistantReply(messages: List<ChatMessage>): String? =
        messages.lastOrNull { it.role == MessageRole.ASSISTANT && it.content.isNotBlank() }
            ?.content?.trim()?.take(MAX_REPLY_CHARS)

    private fun extractPendingPrompt(
        messages: List<ChatMessage>,
        snapshot: AgentRunSnapshot?,
        conv: Conversation
    ): String? {
        val pendingTool = messages
            .asReversed()
            .firstNotNullOfOrNull { msg ->
                msg.toolCalls.lastOrNull { it.status == "PENDING_APPROVAL" }
            }
        if (pendingTool != null) {
            val detail = pendingTool.actionTitle?.takeIf { it.isNotBlank() }
                ?: pendingTool.command.takeIf { it.isNotBlank() }
                ?: pendingTool.name
            return detail.take(MAX_PREVIEW_CHARS)
        }
        return (snapshot?.notice?.takeIf { it.isNotBlank() }
            ?: conv.runSummary?.takeIf { it.isNotBlank() }
            ?: snapshot?.effectiveLabel?.takeIf { it.isNotBlank() })
            ?.take(MAX_PREVIEW_CHARS)
    }

    private fun parseAgentKind(raw: String): AgentKind? = when (raw.trim().lowercase()) {
        "agy", "antigravity" -> AgentKind.AGY
        "claude", "claude_code", "claudecode" -> AgentKind.CLAUDE
        "opencode", "open_code" -> AgentKind.OPENCODE
        "codex" -> AgentKind.CODEX
        "dsh", "deepseek" -> AgentKind.DSH
        else -> null
    }

    private data class DispatchOutcome(
        val sessionId: String,
        val agent: String,
        val priorAssistantIds: Set<String> = emptySet(),
        val observation: ExternalMcpTurnObservation? = null,
        val error: String? = null
    )

    private companion object {
        private const val STATUS_RUNNING = "running"
        private const val STATUS_WAITING_APPROVAL = "waiting_approval"
        private const val STATUS_WAITING_INPUT = "waiting_input"
        private const val STATUS_IDLE = "idle"
        private const val STATUS_FAILED = "failed"
        private const val POLL_INTERVAL_MS = 250L
        private const val STATUS_UNKNOWN = "unknown"
        private const val MAX_PREVIEW_CHARS = 240
        private const val MAX_REPLY_CHARS = 16_000
    }
}
