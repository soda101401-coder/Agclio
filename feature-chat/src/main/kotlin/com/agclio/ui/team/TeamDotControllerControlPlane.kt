package com.agclio.ui.team

import com.agclio.core.voice.CascadedCallSummarySnapshot
import com.agclio.data.agent.AgentChatOptionsBackend
import com.agclio.data.agent.team.DotGroupTurnResult
import com.agclio.data.agent.team.dotVisibleReply
import com.agclio.data.memory.AgentMemory
import com.agclio.data.memory.MemoryBridgeClient
import com.agclio.data.local.TeamControlEvent
import com.agclio.data.local.TeamControlMailboxStatus
import com.agclio.data.local.TeamControlNode
import com.agclio.data.local.TeamControlRecoveryStats
import com.agclio.data.local.TeamControlNodeStatus
import com.agclio.data.local.TeamControlSnapshot
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.ui.chat.ChatViewModel
import com.agclio.ui.chat.projectTeamExecutionRows
import android.content.Context
import com.agclio.data.files.AttachedFiles
import com.agclio.data.files.FileExplorerApi
import com.agclio.data.files.ImageShrinker
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.localTeamHosts
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.ChatAttachment
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.agclio.ui.chat.SendMessageResult
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap


internal fun TeamDotController.cancelNode(node: TeamControlNode) {
    if (node.sessionId in cancelingIds.value) return
    cancelingIds.update { it + node.sessionId }
    scope.launch(Dispatchers.IO) {
        try {
            val handled = viewModel.teamRuntime.cancelChild(node.rootSessionId, node.sessionId)
            if (!handled) AppToastHelper.showToast(appContext.getString(com.agclio.core.resources.R.string.chat_local_team_cancel_unconfirmed),ChatToastType.ERROR)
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
        val node = _uiState.value.waitingApprovalNodes.firstOrNull { it.sessionId == sessionId } ?: return@launch
        // The summary row has no native approval request ID. Never fabricate approval.
        if (approved) AppToastHelper.showToast(appContext.getString(com.agclio.core.resources.R.string.team_dot_approval_native_required), ChatToastType.INFO)
        else if (!viewModel.teamRuntime.cancelChild(node.rootSessionId, node.sessionId)) {
            AppToastHelper.showToast(appContext.getString(com.agclio.core.resources.R.string.chat_local_team_cancel_unconfirmed), ChatToastType.ERROR)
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
        val catalogChanges = combine(AgentKind.entries.map {
            viewModel.backendRegistry.backendOf(it).availableModels
        }) { Unit }
        val target = combine(prefs.config, viewModel.enabledAgents, coordinatorAgent, catalogChanges) { cfg, enabled, coord, _ ->
            val pool = enabled.ifEmpty { setOf(coord) }
            val agent = cfg.dotAgent?.takeIf { it in pool } ?: coord.takeIf { it in pool } ?: pool.first()
            val modelId = if (cfg.dotAgent == agent) cfg.dotModelId else ""
            val models = viewModel.availableModelsFor(agent)
            Triple(agent, modelId.ifBlank { models.firstOrNull()?.id.orEmpty() }, models)
        }.distinctUntilChanged()
        combine(target, viewModel.runtimeSelection, AgentPersistentStorage.observeActiveProfile(appContext),
            RustPublicServices.localTeamHosts, RustBridgeControlStore.scopedAuthCatalog) { (agent, model, models), _, _, _, _ ->
            TeamDotModelRouter.reasoningOwner(appContext, viewModel, agent, model) to models
        }.distinctUntilChanged().flatMapLatest { (owner, _) ->
            flow<TeamDotReasoningOption?> {
                if (owner == null || reasoningOption.value?.owner != owner) emit(null)
                if (owner != null) emit(TeamDotModelRouter.readReasoningControl(appContext, viewModel, owner))
            }
        }.collect { reasoningOption.value = it }
    }
}

internal fun TeamDotController.observeUnifiedState() {
    scope.launch {
        val controlFlow = combine(
            viewModel.teamRuntime.graphSnapshot,
            viewModel.runtimeSelection,
            viewModel.enabledAgents,
            coordinatorAgent,
        ) { graph, runtime, enabled, coord ->
            ControlSlice(graph, runtime.id, enabled, coord)
        }
        val activeRoom = withContext(Dispatchers.IO) { convStore.activeRoom }
        val convFlow = combine(activeRoom, convStore.threads) { room, threads ->
            ConvSlice(room.messages, threads, room.roomId)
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
            convStore.groupRoomPresence,
            pendingAttachments,
            groupActions.isSummarizing,
        ) { running, roomPresence, pending, summarizing ->
            GroupStateSlice(running, roomPresence, pending, summarizing)
        }
        combine(controlFlow, convFlow, extrasFlow, groupStateFlow) { ctrl, conv, extras, grp ->
            projectUiState(ctrl, conv, extras, grp)
        }.collect { projected ->
            _uiState.value = projected
            val timeline = DotRoomTimeline(projected.activeThreadId, projected.timeline)
            if (_timelineMessagesFlow.value != timeline) {
                _timelineMessagesFlow.value = timeline
            }
            val nextPresence = TeamDotGroupPresenceState(
                roomId = projected.activeThreadId,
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
    val roomPresence: Map<String, GroupRoomPresence>,
    val pending: List<TeamDotAttachment>,
    val isSummarizing: Boolean,
)

private fun TeamDotController.projectUiState(
    ctrl: ControlSlice,
    conv: ConvSlice,
    extras: UiExtrasSlice,
    grp: GroupStateSlice,
): TeamDotUiState {
    // The flow triggers reprojection, but an emitted snapshot may predate a host switch.
    val roomPresence = convStore.groupPresenceOf(conv.activeThreadId)
    val groupRunning = (grp.running && group.ownsRunningRoom(conv.activeThreadId)) ||
        (roomPresence.running && !group.isPaused(conv.activeThreadId))
    val pending = pendingAttachments.value.takeIf { pendingAttachmentRoomId == conv.activeThreadId }.orEmpty()
    val isSummarizingGroup = grp.isSummarizing
    val snap = ctrl.graph ?: TeamControlSnapshot()
    val thread = conv.threads.firstOrNull { it.id == conv.activeThreadId }
    val config = extras.config.forRoomProjection(thread)
    val ownedRoots = snap.nodes.filter {
        it.parentSessionId == null && it.nativeOwner?.runtimeId == ctrl.runtimeId &&
            it.sessionId in thread?.boundTeamRootIds.orEmpty()
    }
    val activeRootId = ownedRoots.maxByOrNull { it.updatedAtMs }?.sessionId ?: conv.activeThreadId
    val scopedRoots = ownedRoots.mapTo(hashSetOf()) { it.sessionId }
    val dotRoots = scopedRoots + conv.activeThreadId
    val childNodes = snap.nodes.filter { it.rootSessionId in scopedRoots && it.parentSessionId != null }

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
    val activeCoord = config.dotAgent?.takeIf { it in enabledSet }
        ?: ctrl.coordinator.takeIf { it in enabledSet }
        ?: enabledSet.first()
    val selectedModelId = if (config.dotAgent == activeCoord) config.dotModelId else ""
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
    val roomSummaries = conv.threads.map { meta ->
        val profile = config.roomProfiles[meta.id]
        val resolvedPreset = profile?.groupPresetId?.takeIf { it.isNotBlank() } ?: meta.presetId
        val resolvedTitle = profile?.groupName?.takeIf { it.isNotBlank() } ?: meta.title
        val resolvedAvatar = profile?.groupAvatarEmoji?.takeIf { it.isNotBlank() } ?: meta.avatarEmoji
        val memberCount = when {
            meta.mode == TeamDotMode.COORDINATOR -> 1
            meta.id == conv.activeThreadId -> config.groupMembers.size.coerceAtLeast(1)
            else -> (profile?.groupMembers?.size ?: 0).coerceAtLeast(1)
        }
        TeamDotRoomSummary(
            id = meta.id,
            title = resolvedTitle,
            mode = meta.mode,
            presetId = resolvedPreset,
            avatarEmoji = resolvedAvatar,
            lastPreview = meta.lastPreview,
            updatedAtMs = meta.updatedAtMs,
            memberCount = memberCount,
        )
    }.sortedWith(
        compareBy<TeamDotRoomSummary>(
            { it.id != TeamDotConversationStore.SOLO_STREAM_ID },
            { -it.updatedAtMs },
        ),
    )
    val groupOptions = modelOptions.filter {
        it.modelId.isNotBlank() && viewModel.teamRuntime.dotGroup.supports(it.agentKind)
    }
    return TeamDotUiState(
        rooms = roomSummaries,
        mode = mode,
        groupPresetId = config.groupPresetId,
        groupName = config.groupName,
        groupAvatarEmoji = config.groupAvatarEmoji,
        ownerNickname = config.ownerNickname,
        ownerAvatarEmoji = config.ownerAvatarEmoji,
        groupAnnouncement = config.groupAnnouncement,
        groupAnnouncementUpdatedAtMs = config.groupAnnouncementUpdatedAtMs,
        pinnedMessages = config.pinnedMessages,
        groupFiles = config.groupFiles,
        isSummarizingGroup = isSummarizingGroup,
        groupMembers = config.groupMembers,
        groupModelOptions = groupOptions,
        groupRoutingPolicy = config.groupRoutingPolicy,
        workAdministrator = config.workAdministrator.validFor(config.groupMembers),
        maxRelayRounds = config.maxRelayRounds,
        groupRunning = groupRunning,
        groupReadingMemberIds = if (groupRunning) roomPresence.readingMemberIds else emptySet(),
        groupReceipts = visibleGroupReceipts(roomPresence.receipts, timeline),
        rootSessionId = activeRootId,
        activeThreadId = conv.activeThreadId,
        coordinatorAgent = activeCoord,
        coordinatorModelId = activeModelOption?.modelId.orEmpty(),
        coordinatorDisplayName = coordDisplay,
        dotNickname = config.dotNickname,
        dotAvatarEmoji = config.dotAvatarEmoji,
        modelOptions = modelOptions,
        reasoningOption = extras.reasoningOption?.projectDotSelection(
            TeamDotModelRouter.reasoningOwner(appContext, viewModel, activeCoord, selectedModelId),
            config.dotReasoningOptionId, config.dotReasoningChoiceId,
        ),
        isAutoReasoning = config.dotReasoningChoiceId.isBlank(),
        dotWorkProfile = config.dotWorkProfile,
        dotBuiltInEnabled = config.dotBuiltInEnabled,
        dotBuiltInTemplate = config.dotBuiltInTemplate,
        dotChatStyle = config.dotChatStyle,
        dotBubbleStyle = config.dotBubbleStyle,
        dotCustomInstructions = config.dotCustomInstructions,
        pinnedModelKeys = config.pinnedModelKeys,
        fastVoiceTarget = TeamDotModelRouter.resolveFastVoiceTarget(
            viewModel = viewModel,
            config = config,
            fallbackAgent = activeCoord,
            modelOptions = modelOptions,
        ),
        roster = roster,
        timeline = timeline,
        pendingAttachments = pending,
        teamExecutionRows = projectTeamExecutionRows(
            childNodes, snap.attempts.filter { it.rootSessionId in scopedRoots },
            snap.mailbox, appContext::getString,
        ),
        activeNodes = activeNodes,
        waitingApprovalNodes = waitingApproval,
        completedNodes = completed,
        interruptedNodes = interrupted,
        tasks = snap.tasks.filter { it.rootSessionId in dotRoots },
        heldMailboxCount = heldCount,
        pendingWakeupBatchCount = snap.pendingWakeups.count { it.parentSessionId in dotRoots },
        recoveryStats = TeamControlRecoveryStats(recoveredNodes = interrupted.size),
        controlPlaneConnected = ctrl.graph != null,
        isSending = extras.isSending,
        coordinatorTyping = extras.coordinatorTyping && pendingCoordinatorThreadId == conv.activeThreadId,
        coordinatorRunning = extras.coordinatorRunning && pendingCoordinatorThreadId == conv.activeThreadId,
        cancelingNodeIds = extras.cancelingIds,
    )
}


private data class ControlSlice(
    val graph: TeamControlSnapshot?,
    val runtimeId: String,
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

