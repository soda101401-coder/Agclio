package ai.antigem.ui.team

import ai.antigem.core.voice.CascadedCallSummarySnapshot
import ai.antigem.core.voice.VoiceModeSessionController
import ai.antigem.data.agent.team.TeamSessionNode
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.local.TeamControlClient
import ai.antigem.data.local.TeamControlDeliveryMode
import ai.antigem.data.local.TeamControlEvent
import ai.antigem.data.local.TeamControlMailboxStatus
import ai.antigem.data.local.TeamControlNode
import ai.antigem.data.local.TeamControlNodeStatus
import ai.antigem.data.local.TeamControlSnapshot
import ai.antigem.data.local.TeamControlStore
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.ui.chat.ChatViewModel
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Single-source-of-truth controller for the standalone Dots-style Team page.
 * Unifies:
 * - Headless Rust `team-control-v1` control plane (`TeamControlStore`)
 * - Local `NativeTeamRuntime` active children
 * - Enabled multi-model roster & Coordinator selection
 * - Non-blocking dual-sided IM timeline + Stage 1 unified voice call summaries
 */
@Stable
internal class TeamDotController(
    appContext: Context,
    private val viewModel: ChatViewModel,
    private val scope: CoroutineScope,
    private val voiceController: VoiceModeSessionController?,
) {
    private val client = TeamControlClient(appContext.applicationContext)
    private val localEntries = MutableStateFlow<List<TeamDotThreadItem>>(emptyList())
    private val coordinatorAgent = MutableStateFlow(
        viewModel.enabledAgents.value.firstOrNull() ?: viewModel.newChatAgent.value
    )
    private val sending = MutableStateFlow(false)
    private val cancelingIds = MutableStateFlow<Set<String>>(emptySet())
    private val degradedQueue = MutableStateFlow(false)
    private val resolvedApprovals = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    private val seenWakeupMessageIds = LinkedHashSet<String>()
    private val seenMirroredAssistantIds = LinkedHashSet<String>()
    private var lastDispatchedPrompt: String? = null
    private var lastMirroredConversationId: String? = null

    private val store = TeamControlStore(
        client = client,
        scope = scope,
        rootSessionId = null,
        onEventApplied = ::onControlEvent,
    )

    private val _uiState = MutableStateFlow(TeamDotUiState(coordinatorAgent = coordinatorAgent.value))
    val uiState: StateFlow<TeamDotUiState> = _uiState.asStateFlow()

    init {
        store.start()
        observeUnifiedState()
    }

    fun dispose() {
        store.stop()
    }

    fun selectCoordinator(agent: AgentKind) {
        coordinatorAgent.value = agent
        viewModel.setNewChatAgent(agent)
    }

    fun dismissDegradedQueueNotice() {
        degradedQueue.value = false
    }

    fun sendMessage(rawText: String, fromVoice: Boolean = false) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        val now = System.currentTimeMillis()
        val activeCoordinator = coordinatorAgent.value
        val activeConvId = viewModel.currentConversation.value?.id
        val rootId = activeConvId?.takeIf { it.isNotBlank() } ?: DEFAULT_TEAM_DOT_ROOT_ID
        lastDispatchedPrompt = text
        lastMirroredConversationId = activeConvId

        appendLocalItem(
            TeamDotThreadItem.UserBubble(
                id = "user-${UUID.randomUUID()}",
                text = text,
                timestampMs = now,
                fromVoice = fromVoice,
            )
        )

        sending.value = true
        scope.launch(Dispatchers.IO) {
            try {
                // 1. Register / update root node in team-control-v1 so background state persists across restarts.
                client.upsertNode(
                    sessionId = rootId,
                    rootSessionId = rootId,
                    depth = 0,
                    profileId = "dot-coordinator",
                    agentKind = activeCoordinator.name,
                    modelId = agentDisplayName(activeCoordinator),
                    title = "Team Dot",
                    status = TeamControlNodeStatus.RUNNING,
                )

                // 2. Enqueue user turn into team-control-v1 mailbox (non-blocking continuous IM thread).
                val enqueueRes = client.enqueueMailbox(
                    recipientSessionId = rootId,
                    senderSessionId = "user",
                    bodyText = text,
                    mode = TeamControlDeliveryMode.QUEUE,
                )
                if (enqueueRes?.degradedToQueue == true) {
                    degradedQueue.value = true
                }

                // 3. Dispatch to the selected Coordinator agent with Dot concise-colleague & delegation framing.
                val enabledPool = viewModel.enabledAgents.value
                    .ifEmpty { setOf(activeCoordinator) }
                    .joinToString(", ") { agentDisplayName(it) }
                val wrappedPrompt = buildDotCoordinatorPrompt(
                    userMessage = text,
                    coordinatorName = agentDisplayName(activeCoordinator),
                    enabledPool = enabledPool,
                )
                viewModel.setNewChatAgent(activeCoordinator)
                viewModel.sendMessage(
                    content = wrappedPrompt,
                    onUndelivered = { _, reason ->
                        appendLocalItem(
                            TeamDotThreadItem.CoordinatorBubble(
                                id = "err-${UUID.randomUUID()}",
                                text = reason,
                                agentKind = activeCoordinator,
                                modelLabel = agentDisplayName(activeCoordinator),
                                timestampMs = System.currentTimeMillis(),
                            )
                        )
                    },
                )
            } finally {
                sending.value = false
            }
        }
    }

    fun mirrorConversationMessages(conversationId: String?, messages: List<ChatMessage>, isRunning: Boolean) {
        if (lastDispatchedPrompt == null) return
        if (conversationId == null) return
        if (lastMirroredConversationId != null && lastMirroredConversationId != conversationId) {
            // Adopt newly created conversation when started from empty chat
            if (messages.none { it.role == MessageRole.USER }) return
            lastMirroredConversationId = conversationId
        }
        val latestAssistant = messages.lastOrNull {
            it.role == MessageRole.ASSISTANT && it.content.isNotBlank()
        } ?: return
        val itemId = "coord-${latestAssistant.id}"
        val coord = coordinatorAgent.value
        val existingIdx = localEntries.value.indexOfFirst { it.id == itemId }
        val bubble = TeamDotThreadItem.CoordinatorBubble(
            id = itemId,
            text = latestAssistant.content.trim(),
            agentKind = coord,
            modelLabel = agentDisplayName(coord),
            timestampMs = latestAssistant.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
            isStreaming = latestAssistant.isStreaming || isRunning,
        )
        if (existingIdx >= 0) {
            localEntries.update { list ->
                list.toMutableList().also { it[existingIdx] = bubble }
            }
        } else if (seenMirroredAssistantIds.add(latestAssistant.id)) {
            appendLocalItem(bubble)
        }
    }

    fun cancelNode(node: TeamControlNode) {
        if (node.sessionId in cancelingIds.value) return
        cancelingIds.update { it + node.sessionId }
        scope.launch(Dispatchers.IO) {
            try {
                viewModel.teamRuntime.cancelChild(node.rootSessionId, node.sessionId)
                client.updateNodePhase(
                    sessionId = node.sessionId,
                    status = TeamControlNodeStatus.CANCEL_REQUESTED,
                )
                store.refreshNow()
            } finally {
                cancelingIds.update { it - node.sessionId }
            }
        }
    }

    fun resolveApproval(sessionId: String, approved: Boolean) {
        resolvedApprovals.update { it + (sessionId to approved) }
        scope.launch(Dispatchers.IO) {
            val nextStatus = if (approved) TeamControlNodeStatus.RUNNING else TeamControlNodeStatus.CANCEL_REQUESTED
            client.updateNodePhase(
                sessionId = sessionId,
                status = nextStatus,
                triggeredBy = "user",
            )
            if (!approved) {
                val target = _uiState.value.waitingApprovalNodes.firstOrNull { it.sessionId == sessionId }
                if (target != null) {
                    viewModel.teamRuntime.cancelChild(target.rootSessionId, target.sessionId)
                }
            }
            store.refreshNow()
        }
    }

    fun holdRootMailbox() {
        val rootId = _uiState.value.rootSessionId
        scope.launch(Dispatchers.IO) {
            client.holdMailbox(rootId)
            store.refreshNow()
        }
    }

    fun resumeRootMailbox() {
        val rootId = _uiState.value.rootSessionId
        scope.launch(Dispatchers.IO) {
            client.resumeMailbox(rootId)
            store.refreshNow()
        }
    }

    fun flushPendingWakeups() {
        scope.launch(Dispatchers.IO) {
            val flushed = client.flushWakeups(forceAll = true)
            flushed.forEach { msg ->
                if (seenWakeupMessageIds.add(msg.messageId)) {
                    appendLocalItem(
                        TeamDotThreadItem.CoalescedUpdate(
                            id = "wake-${msg.messageId}",
                            senderId = msg.senderSessionId,
                            body = msg.body,
                            noticeCount = countNoticesInBody(msg.body),
                            timestampMs = msg.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        )
                    )
                }
            }
            store.refreshNow()
        }
    }

    fun resetRootState() {
        val rootId = _uiState.value.rootSessionId
        scope.launch(Dispatchers.IO) {
            client.closeRoot(rootId)
            store.refreshNow()
        }
    }

    fun recordCallSummary(snapshot: CascadedCallSummarySnapshot) {
        val durationSec = ((snapshot.durationMs + 500L) / 1_000L).toInt().coerceAtLeast(1)
        val summary = buildString {
            val userPart = snapshot.lastUserTranscript.trim()
            val assistantPart = snapshot.lastAssistantTranscript.trim()
            if (userPart.isNotEmpty()) append(userPart)
            if (assistantPart.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append(assistantPart)
            }
        }
        appendLocalItem(
            TeamDotThreadItem.CallSummary(
                id = "call-${UUID.randomUUID()}",
                durationSec = durationSec,
                coordinatorLabel = agentDisplayName(coordinatorAgent.value),
                summaryText = summary,
                timestampMs = System.currentTimeMillis(),
            )
        )
    }

    private fun onControlEvent(event: TeamControlEvent) {
        if (event.kind == "wakeup_batch_flushed") {
            val body = event.payload.optString("body")
            val messageId = event.payload.optString("message_id").ifBlank { "${event.epoch}-${event.seq}" }
            if (body.isNotBlank() && seenWakeupMessageIds.add(messageId)) {
                appendLocalItem(
                    TeamDotThreadItem.CoalescedUpdate(
                        id = "wake-$messageId",
                        senderId = event.payload.optString("sender_session_id", "team-control-batch"),
                        body = body,
                        noticeCount = countNoticesInBody(body),
                        timestampMs = event.timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    )
                )
                voiceController?.updatePhoneCallTeam(
                    count = _uiState.value.activeNodes.size,
                    announcement = summarizeForVoice(body),
                )
            }
        }
    }

    private fun observeUnifiedState() {
        scope.launch {
            val controlFlow = combine(
                store.snapshot,
                store.connected,
                viewModel.teamRuntime.sessions,
                viewModel.enabledAgents,
                coordinatorAgent,
            ) { snap, connected, runtimeSessions, enabled, coord ->
                ControlSlice(snap, connected, runtimeSessions, enabled, coord)
            }
            val uiExtrasFlow = combine(
                localEntries,
                sending,
                cancelingIds,
                degradedQueue,
                resolvedApprovals,
            ) { local, isSending, canceling, degraded, approvals ->
                UiExtrasSlice(local, isSending, canceling, degraded, approvals)
            }
            combine(controlFlow, uiExtrasFlow) { ctrl, extras ->
                projectUiState(ctrl, extras)
            }.collect { projected ->
                _uiState.value = projected
            }
        }
    }

    private fun projectUiState(ctrl: ControlSlice, extras: UiExtrasSlice): TeamDotUiState {
        val snap = ctrl.snapshot
        val runtimeAsNodes = ctrl.runtimeSessions.map { it.toControlNode() }
        val mergedNodesById = LinkedHashMap<String, TeamControlNode>()
        snap.nodes.forEach { mergedNodesById[it.sessionId] = it }
        runtimeAsNodes.forEach { rt ->
            mergedNodesById.putIfAbsent(rt.sessionId, rt)
        }
        val allNodes = mergedNodesById.values.toList()
        val childNodes = allNodes.filter { it.depth > 0 || it.parentSessionId != null }

        val activeNodes = childNodes.filter {
            it.status == TeamControlNodeStatus.PENDING ||
                it.status == TeamControlNodeStatus.RUNNING ||
                it.status == TeamControlNodeStatus.IDLE ||
                it.status == TeamControlNodeStatus.CANCEL_REQUESTED
        }
        val waitingApproval = childNodes.filter {
            it.status == TeamControlNodeStatus.WAITING_APPROVAL ||
                it.status == TeamControlNodeStatus.WAITING_INPUT
        }
        val completed = childNodes.filter {
            it.status == TeamControlNodeStatus.COMPLETED ||
                it.status == TeamControlNodeStatus.FAILED ||
                it.status == TeamControlNodeStatus.CANCELLED
        }
        val interrupted = childNodes.filter { it.status == TeamControlNodeStatus.INTERRUPTED }

        val enabledSet = ctrl.enabledAgents.ifEmpty { setOf(ctrl.coordinator) }
        val activeCoord = if (ctrl.coordinator in enabledSet) ctrl.coordinator else enabledSet.first()
        val roster = enabledSet.map { kind ->
            val busyCount = activeNodes.count { parseAgentKindOrDefault(it.agentKind, kind) == kind }
            TeamDotRosterMember(
                agentKind = kind,
                displayName = agentDisplayName(kind),
                activeTaskCount = busyCount,
                isCoordinator = kind == activeCoord,
            )
        }

        // Merge local IM messages + live dispatch notices + approval prompts + mailbox coalesced updates
        val timeline = buildList {
            addAll(extras.localEntries)
            childNodes.forEach { node ->
                add(
                    TeamDotThreadItem.DispatchNotice(
                        id = "node-${node.sessionId}",
                        childSessionId = node.sessionId,
                        rootSessionId = node.rootSessionId,
                        title = node.title.ifBlank { node.modelId.ifBlank { node.agentKind } },
                        agentKind = parseAgentKindOrDefault(node.agentKind, activeCoord),
                        modelId = node.modelId,
                        status = node.status,
                        summary = node.lastSummary,
                        readOnly = node.readOnly,
                        timestampMs = node.updatedAtMs.takeIf { it > 0L } ?: node.createdAtMs,
                    )
                )
            }
            waitingApproval.forEach { node ->
                val resolvedChoice = extras.resolvedApprovals[node.sessionId]
                add(
                    TeamDotThreadItem.ApprovalPrompt(
                        id = "approval-${node.sessionId}",
                        sessionId = node.sessionId,
                        title = node.title.ifBlank { node.agentKind },
                        detail = node.lastSummary,
                        agentKind = parseAgentKindOrDefault(node.agentKind, activeCoord),
                        resolved = resolvedChoice != null,
                        approved = resolvedChoice,
                        timestampMs = node.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    )
                )
            }
            snap.mailbox
                .filter { it.fromSubscription && it.body.isNotBlank() }
                .forEach { msg ->
                    val wakeId = "wake-${msg.messageId}"
                    if (extras.localEntries.none { it.id == wakeId }) {
                        add(
                            TeamDotThreadItem.CoalescedUpdate(
                                id = wakeId,
                                senderId = msg.senderSessionId,
                                body = msg.body,
                                noticeCount = countNoticesInBody(msg.body),
                                timestampMs = msg.createdAtMs,
                            )
                        )
                    }
                }
        }.sortedBy { it.timestampMs }

        val heldCount = snap.mailbox.count { it.status == TeamControlMailboxStatus.HELD }
        val activeRootId = viewModel.currentConversation.value?.id?.takeIf { it.isNotBlank() }
            ?: allNodes.firstOrNull { it.depth == 0 }?.rootSessionId
            ?: DEFAULT_TEAM_DOT_ROOT_ID

        return TeamDotUiState(
            rootSessionId = activeRootId,
            coordinatorAgent = activeCoord,
            roster = roster,
            timeline = timeline,
            activeNodes = activeNodes,
            waitingApprovalNodes = waitingApproval,
            completedNodes = completed,
            interruptedNodes = interrupted,
            tasks = snap.tasks,
            heldMailboxCount = heldCount,
            pendingWakeupBatchCount = snap.pendingWakeups.size,
            recoveryStats = snap.recovery,
            controlPlaneConnected = ctrl.connected,
            isSending = extras.isSending,
            cancelingNodeIds = extras.cancelingIds,
            degradedToQueueNotice = extras.degradedQueue,
        )
    }

    private fun appendLocalItem(item: TeamDotThreadItem) {
        localEntries.update { list -> list + item }
    }

    private data class ControlSlice(
        val snapshot: TeamControlSnapshot,
        val connected: Boolean,
        val runtimeSessions: List<TeamSessionNode>,
        val enabledAgents: Set<AgentKind>,
        val coordinator: AgentKind,
    )

    private data class UiExtrasSlice(
        val localEntries: List<TeamDotThreadItem>,
        val isSending: Boolean,
        val cancelingIds: Set<String>,
        val degradedQueue: Boolean,
        val resolvedApprovals: Map<String, Boolean>,
    )
}

@Composable
internal fun rememberTeamDotController(
    viewModel: ChatViewModel,
    voiceController: VoiceModeSessionController?,
    conversationId: String?,
    messages: List<ChatMessage>,
    isRunning: Boolean,
): TeamDotController {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember(viewModel, voiceController) {
        TeamDotController(
            appContext = context.applicationContext,
            viewModel = viewModel,
            scope = scope,
            voiceController = voiceController,
        )
    }
    DisposableEffect(controller) {
        onDispose { controller.dispose() }
    }
    LaunchedEffect(conversationId, messages, isRunning) {
        controller.mirrorConversationMessages(conversationId, messages, isRunning)
    }
    return controller
}

private fun buildDotCoordinatorPrompt(
    userMessage: String,
    coordinatorName: String,
    enabledPool: String,
): String = buildString {
    append("[Team Dot Coordinator: ")
    append(coordinatorName)
    append(" | Available Models: ")
    append(enabledPool)
    append(" — Reply concisely like a colleague in an IM thread. Delegate heavy or parallel subtasks via team tools when helpful.]\n")
    append(userMessage)
}

private fun countNoticesInBody(body: String): Int {
    val count = Regex("\\[Team Child Update\\]").findAll(body).count()
    return count.coerceAtLeast(1)
}

private fun summarizeForVoice(body: String): String {
    val cleaned = body.replace(Regex("\\[Team Child Update\\]\\s*"), "").trim()
    return if (cleaned.length <= 140) cleaned else cleaned.take(137) + "..."
}

private fun TeamSessionNode.toControlNode(): TeamControlNode = TeamControlNode(
    sessionId = sessionId,
    rootSessionId = rootSessionId,
    parentSessionId = parentSessionId,
    depth = depth,
    profileId = profileId,
    agentKind = agentKind.name,
    modelId = modelId,
    title = title,
    status = when (status) {
        TeamSessionStatus.PENDING -> TeamControlNodeStatus.PENDING
        TeamSessionStatus.RUNNING -> TeamControlNodeStatus.RUNNING
        TeamSessionStatus.IDLE -> TeamControlNodeStatus.IDLE
        TeamSessionStatus.WAITING_APPROVAL -> TeamControlNodeStatus.WAITING_APPROVAL
        TeamSessionStatus.WAITING_INPUT -> TeamControlNodeStatus.WAITING_INPUT
        TeamSessionStatus.COMPLETED -> TeamControlNodeStatus.COMPLETED
        TeamSessionStatus.FAILED -> TeamControlNodeStatus.FAILED
        TeamSessionStatus.CANCEL_REQUESTED -> TeamControlNodeStatus.CANCEL_REQUESTED
        TeamSessionStatus.CANCELLED -> TeamControlNodeStatus.CANCELLED
        TeamSessionStatus.REJECTED -> TeamControlNodeStatus.CANCELLED
        TeamSessionStatus.UNCONFIRMED -> TeamControlNodeStatus.INTERRUPTED
    },
    turnCount = turnCount,
    readOnly = readOnly,
    worktreePath = worktreePath,
    bindingEpoch = "",
    lastSummary = this.lastSummary,
    capabilities = ai.antigem.data.local.TeamControlCapabilities(),
    checkpoints = emptyList(),
    lastTriggeredBy = null,
    lastHeartbeatMs = updatedAtMs,
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
)
