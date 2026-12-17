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
                val snapshot = runStates[conv.id]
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
        val snapshot = vm.activeRunStates.value[sessionId]
        val messages = loadMessagesFor(vm, conv)
        val status = resolveSessionStatus(conv, snapshot, isCurrentRunning = isCurrentRunning(vm, sessionId))
        val phase = (snapshot?.phase ?: conv.runPhase).name.lowercase()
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
            phase = phase,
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
                val resolvedAgent = (targetConv?.agent ?: requestedAgent ?: vm.newChatAgent.value).name.lowercase()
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
                        sessionId = vm.currentConversation.value?.id ?: initialId,
                        agent = resolvedAgent,
                        priorAssistantIds = priorAssistantIds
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
            var activeId = dispatch.sessionId
            if (boundedWaitMs == 0L) {
                return@runBlocking ExternalMcpRunResult(
                    sessionId = activeId,
                    agent = dispatch.agent,
                    status = STATUS_RUNNING
                )
            }

            val startMs = System.currentTimeMillis()
            val deadlineMs = startMs + boundedWaitMs
            var sawActive = false

            while (System.currentTimeMillis() < deadlineMs) {
                delay(POLL_INTERVAL_MS)
                // Follow draft -> native session ID promotion for newly created chats.
                if (sessionId == null) {
                    vm.currentConversation.value?.id?.takeIf { it.isNotBlank() }?.let { activeId = it }
                }
                val conv = findConversation(vm, activeId)
                val snapshot = vm.activeRunStates.value[activeId]
                val status = if (conv != null) {
                    resolveSessionStatus(conv, snapshot, isCurrentRunning = isCurrentRunning(vm, activeId))
                } else if (isCurrentRunning(vm, activeId)) {
                    STATUS_RUNNING
                } else {
                    STATUS_IDLE
                }

                if (status == STATUS_RUNNING) {
                    sawActive = true
                    continue
                }

                if (status == STATUS_WAITING_APPROVAL || status == STATUS_WAITING_INPUT || status == STATUS_FAILED) {
                    val detail = getSession(activeId)
                    return@runBlocking ExternalMcpRunResult(
                        sessionId = activeId,
                        agent = detail?.agent ?: dispatch.agent,
                        status = status,
                        reply = detail?.latestReply,
                        pendingPrompt = detail?.pendingPrompt,
                        error = detail?.error
                    )
                }

                val currentMessages = if (conv != null) loadMessagesFor(vm, conv) else vm.messages.value
                val newReply = currentMessages
                    .lastOrNull { it.role == MessageRole.ASSISTANT && !it.isStreaming && it.id !in dispatch.priorAssistantIds }
                    ?.content?.trim()?.takeIf { it.isNotEmpty() }
                val elapsed = System.currentTimeMillis() - startMs

                if (newReply != null || (sawActive && elapsed >= SETTLE_GRACE_MS)) {
                    return@runBlocking ExternalMcpRunResult(
                        sessionId = activeId,
                        agent = conv?.agent?.name?.lowercase() ?: dispatch.agent,
                        status = STATUS_IDLE,
                        reply = (newReply ?: extractLatestAssistantReply(currentMessages))?.take(MAX_REPLY_CHARS)
                    )
                }
            }

            // Still running after bounded wait window; return session_id for polling via agclio_get_session.
            val detail = getSession(activeId)
            ExternalMcpRunResult(
                sessionId = activeId,
                agent = detail?.agent ?: dispatch.agent,
                status = detail?.status ?: STATUS_RUNNING,
                reply = detail?.latestReply,
                pendingPrompt = detail?.pendingPrompt,
                error = detail?.error
            )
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

    private fun findConversation(vm: ChatViewModel, sessionId: String): Conversation? =
        vm.currentConversation.value?.takeIf { it.id == sessionId }
            ?: vm.allConversations.value.firstOrNull { it.id == sessionId }

    private fun isCurrentRunning(vm: ChatViewModel, sessionId: String): Boolean =
        vm.currentConversation.value?.id == sessionId && vm.isCurrentChatActivelyRunning.value

    private fun resolveSessionStatus(
        conv: Conversation,
        snapshot: AgentRunSnapshot?,
        isCurrentRunning: Boolean
    ): String {
        val phase = snapshot?.phase ?: conv.runPhase
        return when {
            phase == AgentRunPhase.WAITING_APPROVAL ||
                (snapshot?.pendingApprovalCount ?: 0) > 0 ||
                conv.awaitingApproval -> STATUS_WAITING_APPROVAL
            phase == AgentRunPhase.WAITING_INPUT ||
                (snapshot?.pendingInputCount ?: 0) > 0 -> STATUS_WAITING_INPUT
            phase == AgentRunPhase.FAILED -> STATUS_FAILED
            phase.isActive || conv.isRunning || isCurrentRunning -> STATUS_RUNNING
            else -> STATUS_IDLE
        }
    }

    private fun loadMessagesFor(vm: ChatViewModel, conv: Conversation): List<ChatMessage> {
        if (vm.currentConversation.value?.id == conv.id) {
            val live = vm.messages.value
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
        val error: String? = null
    )

    private companion object {
        private const val STATUS_RUNNING = "running"
        private const val STATUS_WAITING_APPROVAL = "waiting_approval"
        private const val STATUS_WAITING_INPUT = "waiting_input"
        private const val STATUS_IDLE = "idle"
        private const val STATUS_FAILED = "failed"
        private const val POLL_INTERVAL_MS = 250L
        private const val SETTLE_GRACE_MS = 600L
        private const val MAX_PREVIEW_CHARS = 240
        private const val MAX_REPLY_CHARS = 16_000
    }
}
