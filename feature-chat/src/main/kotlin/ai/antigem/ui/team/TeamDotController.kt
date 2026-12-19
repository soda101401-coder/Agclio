package ai.antigem.ui.team

import ai.antigem.core.voice.CascadedCallSummarySnapshot
import ai.antigem.data.agent.team.TeamSessionNode
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.local.TeamControlCapabilities
import ai.antigem.data.local.TeamControlDeliveryMode
import ai.antigem.data.local.TeamControlEvent
import ai.antigem.data.local.TeamControlMailboxStatus
import ai.antigem.data.local.TeamControlNode
import ai.antigem.data.local.TeamControlNodeStatus
import ai.antigem.data.local.TeamControlSnapshot
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.ui.chat.ChatViewModel
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Pure-IM controller for the standalone Team Dot screen.
 * - Persists chat bubbles locally (`team_dot_history.json`) across app restarts.
 * - Emits an immediate lightweight "收到" ack bubble on send, followed by concise colleague-style replies.
 * - Keeps background `team-control-v1` nodes/tasks accessible in the top-avatar sheet without cluttering the IM thread.
 * - Syncs voice-call user turns live (`recordVoiceUserTurn`) and call summaries on hangup without double-announcing.
 */
@Stable
internal class TeamDotController(
    private val appContext: Context,
    private val viewModel: ChatViewModel,
    private val scope: CoroutineScope,
) {
    private val historyFile = File(appContext.filesDir, "team_dot_history.json")
    private val channel = viewModel.teamRuntime.controlChannel
    private val client = channel.client
    private val localEntries = MutableStateFlow<List<TeamDotThreadItem>>(emptyList())
    private val coordinatorAgent = MutableStateFlow(
        viewModel.enabledAgents.value.firstOrNull() ?: viewModel.newChatAgent.value
    )
    private val selectedModelId = MutableStateFlow("")
    private val sending = MutableStateFlow(false)
    private val cancelingIds = MutableStateFlow<Set<String>>(emptySet())
    private val seenWakeupMessageIds = LinkedHashSet<String>()
    private val seenMirroredAssistantIds = LinkedHashSet<String>()
    private var lastDispatchedPrompt: String? = null
    private var lastMirroredConversationId: String? = null

    private val _uiState = MutableStateFlow(TeamDotUiState(coordinatorAgent = coordinatorAgent.value))
    val uiState: StateFlow<TeamDotUiState> = _uiState.asStateFlow()

    init {
        loadPersistedHistory()
        scope.launch {
            channel.events.collect(::onControlEvent)
        }
        observeUnifiedState()
    }

    fun selectModel(option: TeamDotModelOption) {
        coordinatorAgent.value = option.agentKind
        selectedModelId.value = option.modelId
        viewModel.setNewChatAgent(option.agentKind)
    }

    fun recordVoiceUserTurn(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        val now = System.currentTimeMillis()
        lastDispatchedPrompt = text
        lastMirroredConversationId = viewModel.currentConversation.value?.id
        appendLocalItem(
            TeamDotThreadItem.UserBubble(
                id = "voice-user-${UUID.randomUUID()}",
                text = text,
                timestampMs = now,
                fromVoice = true,
            )
        )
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

        // Immediate lightweight "收到" IM bubble so the chat feels responsive like Dots.
        val ackText = if (isChineseLocale()) "收到，先帮你看下。" else "Got it, taking a look."
        appendLocalItem(
            TeamDotThreadItem.DotBubble(
                id = "ack-${UUID.randomUUID()}",
                text = ackText,
                timestampMs = now + 1L,
                isAck = true,
            )
        )

        sending.value = true
        scope.launch(Dispatchers.IO) {
            try {
                client.upsertNode(
                    sessionId = rootId,
                    rootSessionId = rootId,
                    depth = 0,
                    profileId = "dot-coordinator",
                    agentKind = activeCoordinator.name,
                    modelId = selectedModelId.value.ifBlank { agentDisplayName(activeCoordinator) },
                    title = "Dot",
                    status = TeamControlNodeStatus.RUNNING,
                )
                client.enqueueMailbox(
                    recipientSessionId = rootId,
                    senderSessionId = "user",
                    bodyText = text,
                    mode = TeamControlDeliveryMode.QUEUE,
                )

                val enabledPool = viewModel.enabledAgents.value
                    .ifEmpty { setOf(activeCoordinator) }
                    .joinToString(", ") { agentDisplayName(it) }
                val wrappedPrompt = buildDotChatPrompt(
                    userMessage = text,
                    enabledPool = enabledPool,
                )
                viewModel.setNewChatAgent(activeCoordinator)
                viewModel.sendMessage(
                    content = wrappedPrompt,
                    onUndelivered = { _, reason ->
                        appendLocalItem(
                            TeamDotThreadItem.DotBubble(
                                id = "err-${UUID.randomUUID()}",
                                text = reason,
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
            if (messages.none { it.role == MessageRole.USER }) return
            lastMirroredConversationId = conversationId
        }
        val latestAssistant = messages.lastOrNull {
            it.role == MessageRole.ASSISTANT && it.content.isNotBlank()
        } ?: return
        // Wait for clean text chunks or completion; keep IM bubble concise & readable.
        val cleaned = cleanDotReplyText(latestAssistant.content)
        if (cleaned.isEmpty()) return
        val itemId = "dot-${latestAssistant.id}"
        val existingIdx = localEntries.value.indexOfFirst { it.id == itemId }
        val bubble = TeamDotThreadItem.DotBubble(
            id = itemId,
            text = cleaned,
            timestampMs = latestAssistant.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
            isAck = false,
        )
        if (existingIdx >= 0) {
            localEntries.update { list ->
                list.toMutableList().also { it[existingIdx] = bubble }
            }
            if (!latestAssistant.isStreaming && !isRunning) {
                persistHistoryAsync()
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
                val handled = viewModel.teamRuntime.cancelChild(node.rootSessionId, node.sessionId)
                if (!handled) {
                    client.updateNodePhase(
                        sessionId = node.sessionId,
                        status = TeamControlNodeStatus.CANCEL_REQUESTED,
                    )
                }
                channel.refreshNow()
            } finally {
                cancelingIds.update { it - node.sessionId }
            }
        }
    }

    fun dismissNode(node: TeamControlNode) {
        scope.launch(Dispatchers.IO) {
            viewModel.teamRuntime.dismissRecoveredNode(node.sessionId)
        }
    }

    fun resolveApproval(sessionId: String, approved: Boolean) {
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
            channel.refreshNow()
        }
    }

    fun holdRootMailbox() {
        val rootId = _uiState.value.rootSessionId
        scope.launch(Dispatchers.IO) {
            client.holdMailbox(rootId)
            channel.refreshNow()
        }
    }

    fun resumeRootMailbox() {
        val rootId = _uiState.value.rootSessionId
        scope.launch(Dispatchers.IO) {
            client.resumeMailbox(rootId)
            channel.refreshNow()
        }
    }

    fun flushPendingWakeups() {
        scope.launch(Dispatchers.IO) {
            val flushed = client.flushWakeups(forceAll = true)
            flushed.forEach { msg ->
                if (seenWakeupMessageIds.add(msg.messageId)) {
                    val human = formatCoalescedForChat(msg.body)
                    if (human.isNotBlank()) {
                        appendLocalItem(
                            TeamDotThreadItem.DotBubble(
                                id = "wake-${msg.messageId}",
                                text = human,
                                timestampMs = msg.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                            )
                        )
                    }
                }
            }
            channel.refreshNow()
        }
    }

    fun resetRootState() {
        val rootId = _uiState.value.rootSessionId
        scope.launch(Dispatchers.IO) {
            client.closeRoot(rootId)
            channel.refreshNow()
        }
    }

    fun recordCallSummary(snapshot: CascadedCallSummarySnapshot) {
        val durationSec = ((snapshot.durationMs + 500L) / 1_000L).toInt().coerceAtLeast(1)
        val summary = buildString {
            val assistantPart = cleanDotReplyText(snapshot.lastAssistantTranscript)
            val userPart = snapshot.lastUserTranscript.trim()
            if (assistantPart.isNotEmpty()) {
                append(assistantPart)
            } else if (userPart.isNotEmpty()) {
                append(userPart)
            }
        }
        appendLocalItem(
            TeamDotThreadItem.DotBubble(
                id = "call-${UUID.randomUUID()}",
                text = summary,
                timestampMs = System.currentTimeMillis(),
                isCallSummary = true,
                callDurationSec = durationSec,
            )
        )
    }

    private fun onControlEvent(event: TeamControlEvent) {
        if (event.kind == "wakeup_batch_flushed") {
            val body = event.payload.optString("body")
            val messageId = event.payload.optString("message_id").ifBlank { "${event.epoch}-${event.seq}" }
            if (body.isNotBlank() && seenWakeupMessageIds.add(messageId)) {
                val human = formatCoalescedForChat(body)
                if (human.isNotBlank()) {
                    appendLocalItem(
                        TeamDotThreadItem.DotBubble(
                            id = "wake-$messageId",
                            text = human,
                            timestampMs = event.timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        )
                    )
                }
            }
        }
    }

    private fun observeUnifiedState() {
        scope.launch {
            val controlFlow = combine(
                channel.snapshot,
                channel.connected,
                viewModel.teamRuntime.sessions,
                viewModel.enabledAgents,
                coordinatorAgent,
            ) { snap, connected, runtimeSessions, enabled, coord ->
                ControlSlice(snap, connected, runtimeSessions, enabled, coord)
            }
            val uiExtrasFlow = combine(
                localEntries,
                selectedModelId,
                sending,
                cancelingIds,
            ) { local, modelId, isSending, canceling ->
                UiExtrasSlice(local, modelId, isSending, canceling)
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
        runtimeAsNodes.forEach { rt -> mergedNodesById.putIfAbsent(rt.sessionId, rt) }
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
        val modelOptions = collectModelOptions(enabledSet, activeCoord, extras.selectedModelId)
        val activeModelOption = modelOptions.firstOrNull { it.selected }
            ?: modelOptions.firstOrNull { it.agentKind == activeCoord }
        val coordDisplay = activeModelOption?.displayName ?: agentDisplayName(activeCoord)

        val roster = enabledSet.map { kind ->
            val busyCount = activeNodes.count { parseAgentKindOrDefault(it.agentKind, kind) == kind }
            TeamDotRosterMember(
                agentKind = kind,
                displayName = agentDisplayName(kind),
                activeTaskCount = busyCount,
                isCoordinator = kind == activeCoord,
            )
        }

        // Pure IM timeline: only user bubbles and clean Dot bubbles (no dispatch cards or engineering chrome).
        val timeline = extras.localEntries.sortedBy { it.timestampMs }
        val heldCount = snap.mailbox.count { it.status == TeamControlMailboxStatus.HELD }
        val activeRootId = viewModel.currentConversation.value?.id?.takeIf { it.isNotBlank() }
            ?: allNodes.firstOrNull { it.depth == 0 }?.rootSessionId
            ?: DEFAULT_TEAM_DOT_ROOT_ID

        return TeamDotUiState(
            rootSessionId = activeRootId,
            coordinatorAgent = activeCoord,
            coordinatorModelId = activeModelOption?.modelId.orEmpty(),
            coordinatorDisplayName = coordDisplay,
            modelOptions = modelOptions,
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
        )
    }

    private fun collectModelOptions(
        enabledSet: Set<AgentKind>,
        activeCoord: AgentKind,
        selectedId: String,
    ): List<TeamDotModelOption> {
        val raw = buildList {
            enabledSet.forEach { kind ->
                val models = when (kind) {
                    AgentKind.AGY -> viewModel.agyBackend.availableModels.value
                    AgentKind.CODEX -> viewModel.codexBackend.availableModels.value
                    AgentKind.CLAUDE -> viewModel.claudeBackend.availableModels.value
                    AgentKind.OPENCODE -> viewModel.openCodeBackend.availableModels.value
                    AgentKind.DSH -> viewModel.dshBackend.availableModels.value
                }
                if (models.isEmpty()) {
                    add(
                        TeamDotModelOption(
                            agentKind = kind,
                            modelId = "",
                            displayName = agentDisplayName(kind),
                            selected = kind == activeCoord && selectedId.isBlank(),
                        )
                    )
                } else {
                    models.distinctBy { it.id }.take(8).forEach { model ->
                        val label = model.displayName.ifBlank { model.id }
                        add(
                            TeamDotModelOption(
                                agentKind = kind,
                                modelId = model.id,
                                displayName = label,
                                selected = kind == activeCoord && (selectedId == model.id || (selectedId.isBlank() && model == models.first())),
                            )
                        )
                    }
                }
            }
        }
        return if (raw.any { it.selected } || raw.isEmpty()) raw
        else raw.mapIndexed { idx, opt -> if (idx == 0) opt.copy(selected = true) else opt }
    }

    private fun appendLocalItem(item: TeamDotThreadItem) {
        localEntries.update { list -> (list + item).takeLast(MAX_PERSISTED_BUBBLES) }
        persistHistoryAsync()
    }

    private fun loadPersistedHistory() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (!historyFile.exists()) return@runCatching
                val arr = JSONArray(historyFile.readText(Charsets.UTF_8))
                val restored = buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("id").ifBlank { continue }
                        val text = obj.optString("text")
                        val ts = obj.optLong("ts", 0L)
                        when (obj.optString("kind")) {
                            "user" -> add(
                                TeamDotThreadItem.UserBubble(
                                    id = id,
                                    text = text,
                                    timestampMs = ts,
                                    fromVoice = obj.optBoolean("fromVoice", false),
                                )
                            )
                            "dot" -> add(
                                TeamDotThreadItem.DotBubble(
                                    id = id,
                                    text = text,
                                    timestampMs = ts,
                                    isAck = obj.optBoolean("isAck", false),
                                    isCallSummary = obj.optBoolean("isCallSummary", false),
                                    callDurationSec = obj.optInt("callDurationSec", 0),
                                )
                            )
                        }
                    }
                }
                if (restored.isNotEmpty() && localEntries.value.isEmpty()) {
                    localEntries.value = restored.takeLast(MAX_PERSISTED_BUBBLES)
                }
            }
        }
    }

    private fun persistHistoryAsync() {
        val snapshot = localEntries.value.takeLast(MAX_PERSISTED_BUBBLES)
        scope.launch(Dispatchers.IO) {
            runCatching {
                val arr = JSONArray()
                snapshot.forEach { item ->
                    val obj = JSONObject()
                        .put("id", item.id)
                        .put("ts", item.timestampMs)
                    when (item) {
                        is TeamDotThreadItem.UserBubble -> {
                            obj.put("kind", "user")
                                .put("text", item.text)
                                .put("fromVoice", item.fromVoice)
                        }
                        is TeamDotThreadItem.DotBubble -> {
                            obj.put("kind", "dot")
                                .put("text", item.text)
                                .put("isAck", item.isAck)
                                .put("isCallSummary", item.isCallSummary)
                                .put("callDurationSec", item.callDurationSec)
                        }
                    }
                    arr.put(obj)
                }
                val tmp = File(historyFile.parentFile, "${historyFile.name}.tmp")
                tmp.writeText(arr.toString(), Charsets.UTF_8)
                tmp.renameTo(historyFile)
            }
        }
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
        val selectedModelId: String,
        val isSending: Boolean,
        val cancelingIds: Set<String>,
    )

    companion object {
        private const val MAX_PERSISTED_BUBBLES = 200
    }
}

@Composable
internal fun rememberTeamDotController(
    viewModel: ChatViewModel,
    conversationId: String?,
    messages: List<ChatMessage>,
    isRunning: Boolean,
): TeamDotController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember(viewModel) {
        TeamDotController(
            appContext = context.applicationContext,
            viewModel = viewModel,
            scope = scope,
        )
    }
    LaunchedEffect(conversationId, messages, isRunning) {
        controller.mirrorConversationMessages(conversationId, messages, isRunning)
    }
    return controller
}

private fun isChineseLocale(): Boolean =
    Locale.getDefault().language.startsWith("zh", ignoreCase = true)

private fun buildDotChatPrompt(
    userMessage: String,
    enabledPool: String,
): String = buildString {
    append("[Dot Chat Mode | Available Team: ")
    append(enabledPool)
    append(" — Reply like a real colleague texting in a chat app: 1 to 3 short, natural sentences, plain conversational tone, no long reports or markdown walls. If work runs in the background, just give a crisp conclusion once done.]\n")
    append(userMessage)
}

private fun cleanDotReplyText(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    return trimmed
        .replace(Regex("^```[a-zA-Z0-9_-]*\\n?"), "")
        .replace(Regex("\\n?```$"), "")
        .trim()
}

private fun formatCoalescedForChat(raw: String): String {
    val lines = raw.lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("[Team Child Update]") }
    return lines.joinToString("\n").trim()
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
    capabilities = TeamControlCapabilities(),
    checkpoints = emptyList(),
    lastTriggeredBy = null,
    lastHeartbeatMs = updatedAtMs,
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
)
