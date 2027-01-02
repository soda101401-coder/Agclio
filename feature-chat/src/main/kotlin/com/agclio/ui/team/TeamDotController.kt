package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.core.video.VideoStudioProjectHandoff
import com.agclio.core.voice.CascadedCallSummarySnapshot
import com.agclio.core.voice.VoicePreferences
import com.agclio.data.agent.AgentChatOptionsBackend
import com.agclio.data.agent.team.DotGroupTurnResult
import com.agclio.data.agent.team.dotVisibleReply
import com.agclio.data.agent.team.TeamSessionNode
import com.agclio.data.memory.AgentMemory
import com.agclio.data.memory.MemoryBridgeClient
import com.agclio.data.agent.team.TeamSessionStatus
import com.agclio.data.local.TeamControlCapabilities
import com.agclio.data.local.TeamControlEvent
import com.agclio.data.local.TeamControlMailboxStatus
import com.agclio.data.local.TeamControlNode
import com.agclio.data.local.TeamControlNodeStatus
import com.agclio.data.local.TeamControlSnapshot
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.ui.chat.ChatViewModel
import android.content.Context
import com.agclio.data.files.AttachedFiles
import com.agclio.data.files.FileExplorerApi
import com.agclio.data.files.ImageShrinker
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RustPublicServices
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.agclio.ui.chat.SendMessageResult
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap


/**
 * Pure-IM controller for the standalone Team Dot screen.
 * - Stores isolated Dot threads/messages in [TeamDotConversationStore] (migrating legacy history).
 * - Keeps Dot model + reasoning tier preferences in [TeamDotPreferences], separate from fast voice routing.
 * - Emits an immediate lightweight ack bubble on send, followed by concise colleague-style replies.
 * - Keeps background `team-control-v1` nodes/tasks accessible in the top-avatar sheet without cluttering the IM thread.
 * - Syncs voice-call user turns live (`recordVoiceUserTurn`) and call summaries on hangup without double-announcing.
 */
@Stable
internal class TeamDotController(
    internal val appContext: Context,
    internal val viewModel: ChatViewModel,
    internal val scope: CoroutineScope,
) {
    internal val prefs = TeamDotPreferences.get(appContext)
    internal val convStore = TeamDotConversationStore.get(appContext)
    internal val group = GroupChatRouter(appContext, viewModel.teamRuntime, convStore, scope, ::groupDataForRoom)
    internal val groupActions = TeamDotGroupActions(
        appContext = appContext,
        viewModel = viewModel,
        prefs = prefs,
        convStore = convStore,
        group = group,
        scope = scope,
    )
    internal val channel = viewModel.teamRuntime.controlChannel
    internal val client = channel.client
    internal val coordinatorAgent = MutableStateFlow(
        prefs.config.value.dotAgent?.takeIf { it in viewModel.enabledAgents.value }
            ?: viewModel.enabledAgents.value.firstOrNull()
            ?: viewModel.newChatAgent.value
    )
    internal val reasoningOption = MutableStateFlow<TeamDotReasoningOption?>(null)
    internal val sending = MutableStateFlow(false)
    internal val coordinatorTyping = MutableStateFlow(false)
    internal val coordinatorRunning = MutableStateFlow(false)
    internal val cancelingIds = MutableStateFlow<Set<String>>(emptySet())
    internal val pendingAttachments = MutableStateFlow<List<TeamDotAttachment>>(emptyList())
    internal var pendingAttachmentRoomId = convStore.activeThreadId.value
    internal var pendingAttachmentGeneration = 0L
    internal val roomAttachmentDrafts = mutableMapOf<String, TeamDotAttachmentDraft>()
    internal val scheduleProposal = MutableStateFlow<DotScheduleProposal?>(null)
    internal val schedulingDraftRoomId = MutableStateFlow<String?>(null)
    internal val pendingPayloads = ConcurrentHashMap<String, ChatAttachment>()
    internal val videoAttachmentMutex = kotlinx.coroutines.sync.Mutex()
    internal val selectedVideoProject = MutableStateFlow<DotVideoProjectRef?>(null)
    internal val pendingUploadJobs = ConcurrentHashMap<String, Job>()
    private suspend fun groupDataForRoom(roomId: String, base: TeamDotConfig): TeamDotConfig =
        groupActions.refreshGroupData(roomId, base)

    private val seenWakeupMessageIds = object : LinkedHashMap<String, Boolean>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > 500
    }
    private val seenWakeupLock = Any()
    internal fun markWakeupSeen(id: String): Boolean = synchronized(seenWakeupLock) {
        if (seenWakeupMessageIds.containsKey(id)) false else {
            seenWakeupMessageIds[id] = true
            true
        }
    }
    internal var soloJob: Job? = null
    internal val soloSupplementMutex = kotlinx.coroutines.sync.Mutex()
    internal var voiceCallOwner: TeamDotVoiceCallOwner? = null
    internal var soloVoiceMemberId: String? = null
    internal var voiceReasoningDirectory: TeamDotReasoningOption? = null
    internal var pendingCoordinatorBubbleId: String? = null
    internal var pendingCoordinatorThreadId: String? = null

    internal val _uiState = MutableStateFlow(TeamDotUiState(
        coordinatorAgent = coordinatorAgent.value,
        activeThreadId = convStore.activeThreadId.value,
        mode = activeMode(),
    ))
    val uiState: StateFlow<TeamDotUiState> = _uiState.asStateFlow()

    internal val _timelineMessagesFlow = MutableStateFlow(DotRoomTimeline(_uiState.value.activeThreadId, emptyList()))
    internal val timelineMessagesFlow: StateFlow<DotRoomTimeline> = _timelineMessagesFlow.asStateFlow()

    internal val _groupPresenceFlow = MutableStateFlow(TeamDotGroupPresenceState())
    val groupPresenceFlow: StateFlow<TeamDotGroupPresenceState> = _groupPresenceFlow.asStateFlow()

    internal val _chromeStateFlow = MutableStateFlow(_uiState.value)
    val chromeStateFlow: StateFlow<TeamDotUiState> = _chromeStateFlow.asStateFlow()

    init {
        scope.launch {
            channel.events.collect { onControlEvent(it) }
        }
        scope.launch {
            combine(convStore.activeThreadId, channel.connected) { roomId, connected -> roomId to connected }
                .distinctUntilChanged()
                .collect { (roomId, _) ->
                    if (convStore.threads.value.any { it.id == roomId && it.mode == TeamDotMode.GROUP_CHAT }) {
                        groupDataForRoom(roomId, prefs.config.value)
                    }
                }
        }
        observeReasoningControl()
        observeUnifiedState()
    }

    fun selectModel(option: TeamDotModelOption) {
        prefs.setDotModel(option.agentKind, option.modelId)
        coordinatorAgent.value = option.agentKind
    }

    private fun reasoningChoiceOwner(option: TeamDotReasoningOption): Boolean {
        val agent = activeAgent()
        val owner = TeamDotModelRouter.reasoningOwner(appContext, viewModel, agent, activeModelId(agent))
        val live = reasoningOption.value ?: return false
        return owner == option.owner && live.owner == owner && live.optionId == option.optionId
    }

    fun selectReasoningTier(option: TeamDotReasoningOption, choiceId: String) {
        if (!reasoningChoiceOwner(option) || reasoningOption.value?.choices?.none { it.id == choiceId } != false) return
        prefs.setDotReasoningTier(option.optionId, choiceId, option.owner)
    }

    fun selectAutoReasoningTier(option: TeamDotReasoningOption) {
        if (!reasoningChoiceOwner(option)) return
        prefs.setDotReasoningTier("", "")
    }

    internal fun activeMode(): TeamDotMode =
        convStore.threads.value.firstOrNull { it.id == convStore.activeThreadId.value }?.mode
            ?: TeamDotMode.COORDINATOR

    fun setMode(mode: TeamDotMode) {
        if (mode == activeMode()) return
        if (activeMode() == TeamDotMode.GROUP_CHAT) group.pause()
        val target = convStore.switchToMode(mode)
        switchPendingAttachmentRoom(target.id)
        if (target.mode == TeamDotMode.GROUP_CHAT) {
            prefs.activateRoom(target.id, target.presetId, target.title, target.avatarEmoji)
        }
    }

    fun switchToRoom(roomId: String) {
        if (roomId == convStore.activeThreadId.value) return
        if (activeMode() == TeamDotMode.GROUP_CHAT) group.pause()
        val target = convStore.switchToRoom(roomId) ?: return
        switchPendingAttachmentRoom(target.id)
        if (target.mode == TeamDotMode.GROUP_CHAT) {
            prefs.activateRoom(target.id, target.presetId, target.title, target.avatarEmoji)
        }
    }

    suspend fun deleteCustomGroup(roomId: String): Boolean {
        val target = convStore.threads.value.firstOrNull { it.id == roomId } ?: return false
        if (!isDeletableDotGroup(target.id, target.mode)) return false
        val nativeWork = channel.snapshot.value.nodes.any { node ->
            (node.sessionId in target.boundTeamRootIds || node.rootSessionId in target.boundTeamRootIds) &&
                !node.status.isTerminal && node.status != TeamControlNodeStatus.IDLE
        }
        if (group.ownsRunningRoom(roomId) || convStore.groupHasPending(roomId) || nativeWork) {
            AppToastHelper.showToast(appContext.getString(R.string.team_dot_delete_group_busy), ChatToastType.ERROR)
            return false
        }
        val deleted = try { convStore.deleteCustomGroup(roomId) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }
        if (!deleted) {
            AppToastHelper.showToast(appContext.getString(R.string.team_dot_delete_group_failed), ChatToastType.ERROR)
            return false
        }
        group.onTopicReset(roomId)
        if (pendingAttachmentRoomId == roomId) switchPendingAttachmentRoom(convStore.activeThreadId.value)
        val payloads = roomAttachmentDrafts.remove(roomId)?.payloads?.values.orEmpty()
        scope.launch(Dispatchers.IO) { payloads.forEach { runCatching { AttachedFiles.discardLocal(appContext, it) } } }
        prefs.removeRoomProfile(roomId)
        return true
    }

    fun createAndEnterRoom(
        preset: TeamDotGroupPreset?,
        mode: TeamDotMode,
        customTitle: String = "",
        customWorkProfile: DotWorkProfile = DotWorkProfile.PURE_CHAT,
    ) {
        if (activeMode() == TeamDotMode.GROUP_CHAT) group.pause()
        val resolvedPreset = preset ?: TeamDotGroupPreset.GENERAL
        val (target, isNew) = when {
            mode == TeamDotMode.COORDINATOR -> convStore.createRoom(
                title = customTitle.ifBlank { "Dot" },
                mode = TeamDotMode.COORDINATOR,
            ) to true
            resolvedPreset == TeamDotGroupPreset.VIDEO_TEAM -> convStore.ensurePresetRoom(
                preset = TeamDotGroupPreset.VIDEO_TEAM,
                defaultTitle = customTitle.ifBlank { VIDEO_TEAM_DEFAULT_GROUP_NAME },
                defaultAvatar = VIDEO_TEAM_DEFAULT_AVATAR,
            )
            resolvedPreset == TeamDotGroupPreset.NOVEL_TEAM -> convStore.ensurePresetRoom(
                preset = TeamDotGroupPreset.NOVEL_TEAM,
                defaultTitle = customTitle.ifBlank { NOVEL_TEAM_DEFAULT_GROUP_NAME },
                defaultAvatar = NOVEL_TEAM_DEFAULT_AVATAR,
            )
            else -> convStore.createRoom(
                title = customTitle.ifBlank { appContext.getString(R.string.team_dot_group_default_name) },
                mode = TeamDotMode.GROUP_CHAT,
                presetId = TeamDotGroupPreset.GENERAL.id,
            ) to true
        }
        convStore.switchToRoom(target.id)
        switchPendingAttachmentRoom(target.id)
        if (target.mode == TeamDotMode.GROUP_CHAT) {
            prefs.activateRoom(target.id, target.presetId, target.title, target.avatarEmoji,
                initialWorkProfile = customWorkProfile.takeIf { isNew && resolvedPreset == TeamDotGroupPreset.GENERAL })
            if ((isNew || prefs.config.value.groupMembers.size < TeamDotPreferences.MIN_GROUP_MEMBERS) &&
                resolvedPreset != TeamDotGroupPreset.GENERAL
            ) {
                groupActions.applyGroupPreset(resolvedPreset, _uiState.value.groupModelOptions)
            }
        }
    }

    /** Settings is only a shortcut to the existing conversational scheduling path.
     * A new room prevents a scheduling draft from replacing another conversation's input.
     */
    fun openSchedulingRoom(): Boolean {
        // Reuse the existing scheduling and Solo capability contract. An
        // unsupported runtime cannot receive a valid host scheduling proposal.
        val agent = activeAgent()
        if (dotScheduleContext(appContext, agent, "entry") == null || !usesIsolatedSoloRuntime(agent)) {
            AppToastHelper.showToast(appContext.getString(R.string.local_automations_agent_unavailable), ChatToastType.ERROR)
            return false
        }
        createAndEnterRoom(null, TeamDotMode.COORDINATOR, appContext.getString(R.string.settings_section_local_automations_title))
        schedulingDraftRoomId.value = convStore.activeThreadId.value
        return true
    }

    fun openOrCreateVideoRoomAndSend(prompt: String, project: VideoStudioProjectHandoff.Request? = null) {
        val clean = prompt.trim()
        if (clean.isEmpty()) return
        createAndEnterRoom(TeamDotGroupPreset.VIDEO_TEAM, TeamDotMode.GROUP_CHAT)
        if (project != null && project.profile == AgentPersistentStorage.activeProfile(appContext)) {
            selectedVideoProject.value = DotVideoProjectRef(convStore.activeThreadId.value, project.profile, project.planId)
        }
        sendMessage(clean)
    }

    fun toggleGroupMember(option: TeamDotModelOption) {
        val wasSelected = prefs.config.value.groupMembers.any { it.memberId == option.groupMemberId }
        prefs.toggleGroupMember(option)
        if (wasSelected) {
            group.onMemberRemoved(convStore.activeThreadId.value, option.groupMemberId)
        }
    }
    fun setWorkAdministrator(roomId: String, selected: GroupAdministratorRef?) = prefs.setWorkAdministrator(roomId, selected)
    fun setGroupRoutingPolicy(policy: GroupRoutingPolicy) = prefs.setGroupRoutingPolicy(policy)
    fun setMaxRelayRounds(rounds: Int) = prefs.setMaxRelayRounds(rounds)
    fun togglePinnedModel(option: TeamDotModelOption) = prefs.togglePinnedModel(option.groupMemberId)
    fun pauseGroupChat() = group.pause()
    fun updateGroupProfile(
        groupName: String,
        groupAvatarEmoji: String,
        ownerNickname: String,
        ownerAvatarEmoji: String,
    ) = groupActions.updateGroupProfile(groupName, groupAvatarEmoji, ownerNickname, ownerAvatarEmoji)
    suspend fun updateGroupAnnouncement(text: String, notifyAll: Boolean = false) =
        groupActions.updateGroupAnnouncement(text, notifyAll)
    fun addGroupMember(
        option: TeamDotModelOption,
        displayName: String = option.displayName,
        roleTitle: String = "",
        persona: String = "",
        mentionOnly: Boolean = false,
        avatarEmoji: String = "",
    ) = groupActions.addGroupMember(option, displayName, roleTitle, persona, mentionOnly, avatarEmoji)
    fun updateGroupMember(memberId: String, transform: (GroupMemberConfig) -> GroupMemberConfig) =
        groupActions.updateGroupMember(memberId, transform)
    fun removeGroupMember(memberId: String) = groupActions.removeGroupMember(memberId)
    fun applyGroupPreset(preset: TeamDotGroupPreset) =
        groupActions.applyGroupPreset(preset, _uiState.value.groupModelOptions)
    fun toggleMessageReaction(threadId: String, messageId: String, emoji: String): Boolean =
        convStore.toggleMessageReaction(threadId, messageId, emoji)
    fun deleteMessage(threadId: String, messageId: String) {
        convStore.removeMessage(threadId, messageId, persist = true)
        _uiState.value.pinnedMessages
            .firstOrNull { it.sourceMessageId == messageId }
            ?.let { groupActions.unpinMessage(it.id) }
    }
    fun togglePinMessage(target: TeamDotMessageMenuTarget) = groupActions.togglePinMessage(target)
    fun unpinMessage(pinId: String) = groupActions.unpinMessage(pinId)
    suspend fun addGroupFile(title: String, content: String) = groupActions.addGroupFile(title, content)
    fun removeGroupFile(fileId: String) = groupActions.removeGroupFile(fileId)
    fun nudgeGroupMember(memberId: String) = groupActions.nudgeGroupMember(memberId)
    fun summarizeGroupDiscussion(saveToAnnouncement: Boolean) =
        groupActions.summarizeGroupDiscussion(saveToAnnouncement)

    internal fun clearPendingCoordinatorBubble() {
        val pendingId = pendingCoordinatorBubbleId
        val pendingThread = pendingCoordinatorThreadId
        pendingCoordinatorBubbleId = null
        pendingCoordinatorThreadId = null
        coordinatorTyping.value = false
        if (pendingId != null && pendingThread != null) {
            convStore.removeMessage(pendingThread, pendingId, persist = false)
        }
    }

    internal fun usesIsolatedSoloRuntime(agent: AgentKind = activeAgent()): Boolean =
        viewModel.teamRuntime.dotGroup.supports(agent)

    internal fun cancelSoloTurn(closeRoomThreadId: String? = null) {
        soloJob?.cancel()
        soloJob = null
        soloVoiceMemberId = null
        coordinatorRunning.value = false
        clearPendingCoordinatorBubble()
        if (!closeRoomThreadId.isNullOrBlank()) {
            voiceCallOwner?.takeIf { it.roomId == closeRoomThreadId }?.let { closeVoiceCall(it.id) }
            viewModel.teamRuntime.dotGroup.closeRoom(closeRoomThreadId)
        }
    }

    fun stopCoordinatorReply() {
        if (soloJob != null) {
            val call = voiceCallOwner
            if (call != null && soloVoiceMemberId == call.memberId) interruptVoiceTurn(call.id)
            else cancelSoloTurn()
            return
        }
        clearPendingCoordinatorBubble()
        coordinatorRunning.value = false
    }

    fun dispose() {
        clearPendingAttachments(discardBlobs = true)
        val savedPayloads = roomAttachmentDrafts.values.flatMap { it.payloads.values }
        roomAttachmentDrafts.clear()
        scope.launch(Dispatchers.IO) {
            savedPayloads.forEach { runCatching { AttachedFiles.discardLocal(appContext, it) } }
        }
        voiceCallOwner?.let { closeVoiceCall(it.id) }
        cancelSoloTurn()
        group.dispose()
    }

    fun startNewTopic() {
        val threadId = convStore.activeThreadId.value
        if (threadId.isBlank()) return
        if (activeMode() == TeamDotMode.GROUP_CHAT) {
            group.onTopicReset(threadId)
        }
        convStore.startNewTopic(threadId)
        if (activeMode() == TeamDotMode.COORDINATOR) {
            cancelSoloTurn(closeRoomThreadId = threadId)
        } else {
            clearPendingCoordinatorBubble()
        }
    }

    fun setDotWorkProfile(profile: DotWorkProfile) {
        val threadId = convStore.activeThreadId.value
        val thread = convStore.threads.value.firstOrNull { it.id == threadId }
        if (thread?.mode != TeamDotMode.GROUP_CHAT) {
            if (prefs.config.value.soloWorkProfile != profile) prefs.setSoloWorkProfile(profile)
            return
        }
        val config = prefs.config.value.forRoomProjection(thread)
        val requested = effectiveGroupWorkProfile(config.groupPresetId, profile)
        if (config.dotWorkProfile == requested) return
        prefs.activateRoom(thread.id, thread.presetId, thread.title, thread.avatarEmoji)
        prefs.setDotWorkProfile(requested)
        group.onTopicReset(threadId)
    }

    fun setDotBuiltInEnabled(enabled: Boolean) = prefs.setDotBuiltInEnabled(enabled)

    fun setDotBuiltInTemplate(template: String?) = prefs.setDotBuiltInTemplate(template)

    fun setDotChatStyle(style: DotChatStyle) = prefs.setDotChatStyle(style)

    fun setDotBubbleStyle(style: DotBubbleStyle) = prefs.setDotBubbleStyle(style)
    fun setDotEmojiAnimationMode(mode: DotEmojiAnimationMode) = prefs.setDotEmojiAnimationMode(mode)

    fun setDotCustomInstructions(instructions: String) = prefs.setDotCustomInstructions(instructions)

    fun updateDotProfile(nickname: String, avatarEmoji: String) = prefs.updateDotProfile(nickname, avatarEmoji)

    /** Prepare only after microphone permission has been granted; never borrow the text slot. */
    fun prepareVoiceCall(): String? {
        if (activeMode() == TeamDotMode.GROUP_CHAT || coordinatorRunning.value) return null
        val agent = activeAgent()
        if (!usesIsolatedSoloRuntime(agent)) {
            AppToastHelper.showToast(
                appContext.getString(com.agclio.core.resources.R.string.team_dot_remote_unsupported),
                ChatToastType.ERROR,
            )
            return null
        }
        val config = prefs.config.value
        val threadId = convStore.activeThreadId.value.ifBlank {
            convStore.ensureModeStream(TeamDotMode.COORDINATOR).id
        }
        val fastTarget = TeamDotModelRouter.resolveFastVoiceTarget(viewModel, config, agent)
        val targetAgent = fastTarget.agentKind.takeIf { usesIsolatedSoloRuntime(it) } ?: agent
        val fastModel = fastTarget.modelId.takeIf { it.isNotBlank() && targetAgent == fastTarget.agentKind }
        val targetModel = fastModel ?: activeModelId(targetAgent).ifBlank { _uiState.value.coordinatorModelId }
        val displayName = fastTarget.displayName.takeIf { fastModel != null } ?: _uiState.value.coordinatorDisplayName
        voiceCallOwner?.let { closeVoiceCall(it.id) }
        val owner = TeamDotVoiceCallOwner(UUID.randomUUID().toString(), threadId, targetAgent, targetModel,
            displayName, AgentPersistentStorage.activeProfile(appContext), RuntimeEnvironments.current(appContext).id,
            config.soloWorkProfile)
        voiceCallOwner = owner
        voiceReasoningDirectory = null
        return owner.id
    }

    fun canDispatchVoiceTurn(callId: String): Boolean {
        val owner = voiceCallOwner?.takeIf { it.id == callId } ?: return false
        return !coordinatorRunning.value && usesIsolatedSoloRuntime(owner.agent) &&
            owner.matches(AgentPersistentStorage.activeProfile(appContext), RuntimeEnvironments.current(appContext).id,
                convStore.threads.value.any { it.id == owner.roomId && it.mode == TeamDotMode.COORDINATOR })
    }

    fun dispatchVoiceTurn(
        callId: String,
        rawText: String,
        directive: String?,
        onStreamingText: (String, Boolean) -> Unit,
        onEndedWithoutReply: () -> Unit,
    ): Boolean {
        val text = rawText.trim()
        if (text.isEmpty() || !canDispatchVoiceTurn(callId)) return false
        val owner = voiceCallOwner?.takeIf { it.id == callId } ?: return false
        sendIsolatedSoloTurn(
            threadId = owner.roomId,
            activeCoordinator = owner.agent,
            text = text,
            fromVoice = true,
            replyTo = null,
            now = System.currentTimeMillis(),
            voiceDirective = directive,
            voiceCall = owner,
            voiceSettings = VoicePreferences.settings.value,
            onVoiceStreamingText = onStreamingText,
            onVoiceEndedWithoutReply = onEndedWithoutReply,
        )
        return true
    }

    fun interruptVoiceTurn(callId: String) {
        val owner = voiceCallOwner?.takeIf { it.id == callId } ?: return
        if (soloVoiceMemberId == owner.memberId) {
            viewModel.teamRuntime.dotGroup.retireMemberWhenIdle(owner.roomId, owner.memberId)
            // A barge-in starts another native call slot; any accepted background work
            // remains attached to the old native root until its real work settles.
            voiceCallOwner = owner.copy(slotId = UUID.randomUUID().toString())
            cancelSoloTurn()
        }
    }

    fun closeVoiceCall(callId: String) {
        val owner = voiceCallOwner?.takeIf { it.id == callId } ?: return
        voiceCallOwner = null
        voiceReasoningDirectory = null
        viewModel.teamRuntime.dotGroup.retireMemberWhenIdle(owner.roomId, owner.memberId)
        if (soloVoiceMemberId == owner.memberId) cancelSoloTurn()
    }

    fun recordCallSummary(callId: String, snapshot: CascadedCallSummarySnapshot) {
        val owner = voiceCallOwner?.takeIf { it.id == callId } ?: return
        val threadId = owner.roomId
        closeVoiceCall(callId)
        if (!owner.matches(AgentPersistentStorage.activeProfile(appContext), RuntimeEnvironments.current(appContext).id,
                convStore.threads.value.any { it.id == threadId })) return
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
        convStore.appendMessage(
            threadId,
            TeamDotThreadItem.DotBubble(
                id = "call-${UUID.randomUUID()}",
                text = summary,
                timestampMs = System.currentTimeMillis(),
                isCallSummary = true,
                callDurationSec = durationSec,
            )
        )
    }


    internal fun activeAgent(): AgentKind {
        val cfg = prefs.config.value
        val pool = viewModel.enabledAgents.value.ifEmpty { setOf(coordinatorAgent.value) }
        return cfg.dotAgent?.takeIf { it in pool }
            ?: coordinatorAgent.value.takeIf { it in pool }
            ?: pool.first()
    }

    internal fun activeModelId(agent: AgentKind): String {
        val cfg = prefs.config.value
        return if (cfg.dotAgent == null || cfg.dotAgent == agent) cfg.dotModelId else ""
    }

}

@Composable
internal fun rememberTeamDotController(
    viewModel: ChatViewModel,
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
    DisposableEffect(controller) {
        onDispose { controller.dispose() }
    }
    return controller
}



internal data class TeamDotGroupPresenceState(
    val roomId: String = "",
    val readingMemberIds: Set<String> = emptySet(),
    val receipts: Map<String, Map<String, GroupReadStatus>> = emptyMap(),
)

private val DOT_INTERNAL_HEADER_LINE = Regex("(?m)^\\[(?:Dot IM Chat \\||Team Child Update\\])[^\\n]*\\n?")
private val DOT_TRAILING_CONTROL_MARKER = Regex("\\s*\\[(?:PASS|DONE)\\][.。!！]*\\s*$", RegexOption.IGNORE_CASE)
private val DOT_AGENT_REACTION_MARKER = Regex("\\[REACT:([^\\]\\s]{1,16})\\]\\s*", RegexOption.IGNORE_CASE)
private val DOT_STREAMING_PARTIAL_REACTION_MARKER = Regex("\\[REACT:[^\\]\\n]*$", RegexOption.IGNORE_CASE)

/** Extracts an optional single-emoji `[REACT:<emoji>]` control tag emitted by a Dot agent. */
internal fun extractDotAgentReactionEmoji(raw: String): String? {
    val candidate = DOT_AGENT_REACTION_MARKER.find(raw)?.groupValues?.getOrNull(1)?.trim() ?: return null
    if (candidate.isEmpty() || candidate.length > 16) return null
    // Reject plain ASCII words; accept only real emoji / symbol graphemes.
    if (candidate.all { it.code < 0x80 }) return null
    return candidate
}

internal fun cleanDotReplyText(raw: String, streaming: Boolean = false): String {
    val trimmed = dotVisibleReply(raw, streaming).trim()
    if (trimmed.isEmpty()) return ""
    val cleaned = trimmed
        .replace(DOT_INTERNAL_HEADER_LINE, "")
        .replace(DOT_AGENT_REACTION_MARKER, "")
        .replace(DOT_TRAILING_CONTROL_MARKER, "")
    return (if (streaming) cleaned.replace(DOT_STREAMING_PARTIAL_REACTION_MARKER, "") else cleaned).trim()
}

internal fun formatCoalescedForChat(raw: String): String {
    val lines = dotVisibleReply(raw).lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("[Team Child Update]") }
    return lines.joinToString("\n").trim()
}
