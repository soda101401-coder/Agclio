package ai.antigem.ui.team

import ai.antigem.core.voice.CascadedCallSummarySnapshot
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.team.DotGroupTurnResult
import ai.antigem.data.agent.team.dotVisibleReply
import ai.antigem.data.agent.team.TeamSessionNode
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.local.TeamControlCapabilities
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
import ai.antigem.data.files.AttachedFiles
import ai.antigem.data.files.FileExplorerApi
import ai.antigem.data.files.ImageShrinker
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ai.antigem.ui.chat.SendMessageResult
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap


internal fun TeamDotController.cancelNode(node: TeamControlNode) {
    if (node.sessionId in cancelingIds.value) return
    cancelingIds.update { it + node.sessionId }
    scope.launch(Dispatchers.IO) {
        try {
            val handled = viewModel.teamRuntime.cancelChild(node.rootSessionId, node.sessionId)
            if (!handled && node.nativeOwner==null) {
                client.updateNodePhase(sessionId=node.sessionId,status=TeamControlNodeStatus.CANCEL_REQUESTED)
            } else if(!handled) AppToastHelper.showToast(appContext.getString(ai.antigem.core.resources.R.string.chat_local_team_cancel_unconfirmed),ChatToastType.ERROR)
            channel.refreshNow()
        } finally {
            cancelingIds.update { it - node.sessionId }
        }
    }
}

internal fun TeamDotController.dismissNode(node: TeamControlNode) {
    scope.launch(Dispatchers.IO) {
        viewModel.teamRuntime.dismissRecoveredNode(node.sessionId)
    }
}

internal fun TeamDotController.resolveApproval(sessionId: String, approved: Boolean) {
    scope.launch(Dispatchers.IO) {
        val managed=_uiState.value.waitingApprovalNodes.firstOrNull{it.sessionId==sessionId&&it.nativeOwner!=null}
        if(managed!=null){
            // The summary row has no native approval request ID. Never fabricate approval.
            if(approved) AppToastHelper.showToast(appContext.getString(ai.antigem.core.resources.R.string.team_dot_approval_native_required),ChatToastType.INFO)
            else if(!viewModel.teamRuntime.cancelChild(managed.rootSessionId,managed.sessionId)) AppToastHelper.showToast(appContext.getString(ai.antigem.core.resources.R.string.chat_local_team_cancel_unconfirmed),ChatToastType.ERROR)
            channel.refreshNow();return@launch
        }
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

internal fun TeamDotController.holdRootMailbox() {
    val rootId = _uiState.value.rootSessionId
    scope.launch(Dispatchers.IO) {
        client.holdMailbox(rootId)
        channel.refreshNow()
    }
}

internal fun TeamDotController.resumeRootMailbox() {
    val rootId = _uiState.value.rootSessionId
    scope.launch(Dispatchers.IO) {
        client.resumeMailbox(rootId)
        channel.refreshNow()
    }
}

internal fun TeamDotController.flushPendingWakeups() {
    scope.launch(Dispatchers.IO) {
        val flushed = client.flushWakeups(forceAll = true)
        flushed.forEach { msg ->
            val threadId = convStore.threadIdForBackend(msg.recipientSessionId) ?: return@forEach
            if (markWakeupSeen(msg.messageId)) {
                val human = formatCoalescedForChat(msg.body)
                if (human.isNotBlank()) {
                    convStore.appendMessage(
                        threadId,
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

internal fun TeamDotController.clearCurrentHistory() {
    if (activeMode() != TeamDotMode.GROUP_CHAT) return
    val threadId = convStore.activeThreadId.value
    if (threadId.isBlank()) return
    group.onTopicReset(threadId)
    convStore.clearThreadMessages(threadId)
}

internal fun TeamDotController.resetRootState() {
    if (activeMode() == TeamDotMode.GROUP_CHAT) {
        clearCurrentHistory()
        return
    }
    val rootId = _uiState.value.rootSessionId
    val threadId = convStore.activeThreadId.value
    cancelSoloTurn(closeRoomThreadId = threadId.ifBlank { null })
    coordinatorTopicEffortByThread.remove(threadId)
    coordinatorTurnCountByThread.remove(threadId)
    coordinatorLastActiveByThread.remove(threadId)
    scope.launch(Dispatchers.IO) {
        client.closeRoot(rootId)
        convStore.clearThreadMessages(threadId)
        channel.refreshNow()
    }
}


internal fun TeamDotController.onControlEvent(event: TeamControlEvent) {
    if (event.kind == "wakeup_batch_flushed") {
        val rootId = event.rootSessionId ?: return
        val threadId = convStore.threadIdForBackend(rootId) ?: return
        val body = event.payload.optString("body")
        val messageId = event.payload.optString("message_id").ifBlank { "${event.epoch}-${event.seq}" }
        if (body.isNotBlank() && markWakeupSeen(messageId)) {
            val human = formatCoalescedForChat(body)
            if (human.isNotBlank()) {
                convStore.appendMessage(
                    threadId,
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

internal fun TeamDotController.observeReasoningControl() {
    scope.launch {
        combine(
            prefs.config,
            viewModel.enabledAgents,
            coordinatorAgent,
        ) { cfg, enabled, coord ->
            val pool = enabled.ifEmpty { setOf(coord) }
            val agent = cfg.dotAgent?.takeIf { it in pool }
                ?: coord.takeIf { it in pool }
                ?: pool.first()
            val modelId = if (cfg.dotAgent == agent) cfg.dotModelId else ""
            agent to modelId
        }.distinctUntilChanged().flatMapLatest { (agent, modelId) ->
            TeamDotModelRouter.observeReasoningControl(viewModel, agent, modelId)
        }.collect { reasoningOption.value = it }
    }
}

internal fun TeamDotController.observeUnifiedState() {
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
        val activeMessages = withContext(Dispatchers.IO) { convStore.activeMessages }
        val convFlow = combine(
            activeMessages,
            convStore.threads,
            convStore.activeThreadId,
        ) { messages, threads, activeThreadId ->
            ConvSlice(messages, threads, activeThreadId)
        }
        val catalogChanges = combine(AgentKind.entries.map {
            viewModel.backendRegistry.backendOf(it).availableModels
        }) { Unit }
        val extrasFlow = combine(
            prefs.config,
            reasoningOption,
            combine(sending, coordinatorTyping, coordinatorRunning) { s, t, r -> Triple(s, t, r) },
            cancelingIds,
            catalogChanges,
        ) { config, reasoning, (isSending, isTyping, isCoordRunning), canceling, _ ->
            UiExtrasSlice(config, reasoning, isSending, isTyping, isCoordRunning, canceling)
        }
        val groupStateFlow = combine(
            group.running,
            group.readingMemberIds,
            group.messageReceipts,
            pendingAttachments,
            groupActions.isSummarizing,
        ) { running, readingIds, receipts, pending, summarizing ->
            GroupStateSlice(running, readingIds, receipts, pending, summarizing)
        }
        combine(controlFlow, convFlow, extrasFlow, groupStateFlow) { ctrl, conv, extras, grp ->
            projectUiState(ctrl, conv, extras, grp)
        }.collect { projected ->
            _uiState.value = projected
            if (_timelineMessagesFlow.value != projected.timeline) {
                _timelineMessagesFlow.value = projected.timeline
            }
            val nextPresence = TeamDotGroupPresenceState(
                readingMemberIds = projected.groupReadingMemberIds,
                receipts = projected.groupReceipts,
            )
            if (_groupPresenceFlow.value != nextPresence) {
                _groupPresenceFlow.value = nextPresence
            }
            val nextChrome = projected.copy(
                timeline = emptyList(),
                groupReadingMemberIds = emptySet(),
                groupReceipts = emptyMap(),
            )
            if (_chromeStateFlow.value != nextChrome) {
                _chromeStateFlow.value = nextChrome
            }
        }
    }
}

private data class GroupStateSlice(
    val running: Boolean,
    val readingMemberIds: Set<String>,
    val receipts: Map<String, Map<String, GroupReadStatus>>,
    val pending: List<TeamDotAttachment>,
    val isSummarizing: Boolean,
)

private fun TeamDotController.projectUiState(
    ctrl: ControlSlice,
    conv: ConvSlice,
    extras: UiExtrasSlice,
    grp: GroupStateSlice,
): TeamDotUiState {
    val groupRunning = grp.running
    val pending = grp.pending
    val isSummarizingGroup = grp.isSummarizing
    val snap = ctrl.snapshot
    val runtimeAsNodes = ctrl.runtimeSessions.map { it.toControlNode() }
    val mergedNodesById = LinkedHashMap<String, TeamControlNode>()
    snap.nodes.forEach { mergedNodesById[it.sessionId] = it }
    runtimeAsNodes.forEach { rt -> mergedNodesById.putIfAbsent(rt.sessionId, rt) }
    val thread=conv.threads.firstOrNull{it.id==conv.activeThreadId}
    val profile=ai.antigem.data.local.AgentPersistentStorage.activeProfile(appContext)
    val ownedRoots=mergedNodesById.values.filter{it.parentSessionId==null&&it.nativeOwner?.profile==profile&&it.sessionId in thread?.boundTeamRootIds.orEmpty()}
    val legacyRoots=mergedNodesById.values.filter{it.parentSessionId==null&&it.nativeOwner==null&&it.sessionId in thread?.boundBackendConversationIds.orEmpty()&&runtimeAsNodes.any{live->live.sessionId==it.sessionId&&live.nativeOwner==null}}.map{it.sessionId}.toSet()
    val scopedRoots=ownedRoots.map{it.sessionId}.toSet()
    val activeRootId=ownedRoots.maxByOrNull{it.updatedAtMs}?.sessionId ?: legacyRoots.lastOrNull() ?: conv.activeThreadId
    val dotRoots=scopedRoots+legacyRoots+conv.activeThreadId
    val allNodes = mergedNodesById.values.filter { it.rootSessionId in dotRoots && (it.nativeOwner?.let { owner -> owner.profile==profile } ?: true) }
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
    val activeCoord = extras.config.dotAgent?.takeIf { it in enabledSet }
        ?: ctrl.coordinator.takeIf { it in enabledSet }
        ?: enabledSet.first()
    val selectedModelId = if (extras.config.dotAgent == activeCoord) extras.config.dotModelId else ""
    val modelOptions = TeamDotModelRouter.collectAvailableModels(
        viewModel = viewModel,
        selectedAgent = activeCoord,
        selectedModelId = selectedModelId,
    )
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

    val timeline = conv.messages.sortedBy { it.timestampMs }
    val heldCount = snap.mailbox.count { it.recipientSessionId in dotRoots && it.status == TeamControlMailboxStatus.HELD }

    val mode = conv.threads.firstOrNull { it.id == conv.activeThreadId }?.mode ?: TeamDotMode.COORDINATOR
    val groupOptions = modelOptions.filter {
        it.modelId.isNotBlank() && viewModel.teamRuntime.dotGroup.supports(it.agentKind)
    }
    return TeamDotUiState(
        mode = mode,
        groupName = extras.config.groupName,
        groupAvatarEmoji = extras.config.groupAvatarEmoji,
        ownerNickname = extras.config.ownerNickname,
        ownerAvatarEmoji = extras.config.ownerAvatarEmoji,
        groupAnnouncement = extras.config.groupAnnouncement,
        groupAnnouncementUpdatedAtMs = extras.config.groupAnnouncementUpdatedAtMs,
        pinnedMessages = extras.config.pinnedMessages,
        groupFiles = extras.config.groupFiles,
        isSummarizingGroup = isSummarizingGroup,
        groupMembers = extras.config.groupMembers,
        groupModelOptions = groupOptions,
        groupRoutingPolicy = extras.config.groupRoutingPolicy,
        maxRelayRounds = extras.config.maxRelayRounds,
        groupRunning = groupRunning,
        groupReadingMemberIds = grp.readingMemberIds,
        groupReceipts = grp.receipts,
        rootSessionId = activeRootId,
        activeThreadId = conv.activeThreadId,
        coordinatorAgent = activeCoord,
        coordinatorModelId = activeModelOption?.modelId.orEmpty(),
        coordinatorDisplayName = coordDisplay,
        modelOptions = modelOptions,
        reasoningOption = extras.reasoningOption,
        isAutoReasoning = extras.config.dotReasoningChoiceId.isBlank(),
        dotWorkProfile = extras.config.dotWorkProfile,
        dotBuiltInEnabled = extras.config.dotBuiltInEnabled,
        dotBuiltInTemplate = extras.config.dotBuiltInTemplate,
        dotChatStyle = extras.config.dotChatStyle,
        dotBubbleStyle = extras.config.dotBubbleStyle,
        dotCustomInstructions = extras.config.dotCustomInstructions,
        pinnedModelKeys = extras.config.pinnedModelKeys,
        fastVoiceTarget = TeamDotModelRouter.resolveFastVoiceTarget(
            viewModel = viewModel,
            config = extras.config,
            fallbackAgent = activeCoord,
            modelOptions = modelOptions,
        ),
        roster = roster,
        timeline = timeline,
        pendingAttachments = pending,
        activeNodes = activeNodes,
        waitingApprovalNodes = waitingApproval,
        completedNodes = completed,
        interruptedNodes = interrupted,
        tasks = snap.tasks.filter { it.rootSessionId in dotRoots },
        heldMailboxCount = heldCount,
        pendingWakeupBatchCount = snap.pendingWakeups.count { it.parentSessionId in dotRoots },
        recoveryStats = snap.recovery,
        controlPlaneConnected = ctrl.connected,
        isSending = extras.isSending,
        coordinatorTyping = extras.coordinatorTyping,
        coordinatorRunning = extras.coordinatorRunning,
        cancelingNodeIds = extras.cancelingIds,
    )
}


private data class ControlSlice(
    val snapshot: TeamControlSnapshot,
    val connected: Boolean,
    val runtimeSessions: List<TeamSessionNode>,
    val enabledAgents: Set<AgentKind>,
    val coordinator: AgentKind,
)

private data class ConvSlice(
    val messages: List<TeamDotThreadItem>,
    val threads: List<TeamDotThreadMeta>,
    val activeThreadId: String,
)

private data class UiExtrasSlice(
    val config: TeamDotConfig,
    val reasoningOption: TeamDotReasoningOption?,
    val isSending: Boolean,
    val coordinatorTyping: Boolean,
    val coordinatorRunning: Boolean,
    val cancelingIds: Set<String>,
)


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
    capabilities = TeamControlCapabilities(capabilities.supportsReadOnly,capabilities.supportsWorktree,capabilities.supportsSteer,capabilities.supportsQueue,capabilities.supportsInterrupt,capabilities.supportsMultiHop),
    checkpoints = emptyList(),
    lastTriggeredBy = null,
    lastHeartbeatMs = updatedAtMs,
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
    nativeOwner = nativeOwner?.let { ai.antigem.data.local.TeamControlNativeOwner(it.profile,it.provider,it.conversationId,it.runtimeId,it.generation,it.executionId) },
)
