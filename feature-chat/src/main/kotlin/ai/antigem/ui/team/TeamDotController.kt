package ai.antigem.ui.team

import ai.antigem.core.voice.CascadedCallSummarySnapshot
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.team.DotGroupTurnResult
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
    appContext: Context,
    private val viewModel: ChatViewModel,
    private val scope: CoroutineScope,
) {
    private val prefs = TeamDotPreferences.get(appContext)
    private val convStore = TeamDotConversationStore.get(appContext)
    private val group = GroupChatRouter(appContext, viewModel.teamRuntime, convStore, scope)
    private val channel = viewModel.teamRuntime.controlChannel
    private val client = channel.client
    private val coordinatorAgent = MutableStateFlow(
        prefs.config.value.dotAgent?.takeIf { it in viewModel.enabledAgents.value }
            ?: viewModel.enabledAgents.value.firstOrNull()
            ?: viewModel.newChatAgent.value
    )
    private val reasoningOption = MutableStateFlow<TeamDotReasoningOption?>(null)
    private val sending = MutableStateFlow(false)
    private val coordinatorTyping = MutableStateFlow(false)
    private val coordinatorRunning = MutableStateFlow(false)
    private val cancelingIds = MutableStateFlow<Set<String>>(emptySet())
    private val seenWakeupMessageIds = object : LinkedHashMap<String, Boolean>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > 500
    }
    private val seenWakeupLock = Any()
    private fun markWakeupSeen(id: String): Boolean = synchronized(seenWakeupLock) {
        if (seenWakeupMessageIds.containsKey(id)) false else {
            seenWakeupMessageIds[id] = true
            true
        }
    }
    private val coordinatorTopicEffortByThread = ConcurrentHashMap<String, String>()
    private val coordinatorTurnCountByThread = ConcurrentHashMap<String, Int>()
    private val coordinatorLastActiveByThread = ConcurrentHashMap<String, Long>()
    private var soloJob: Job? = null
    private var dispatchThreadId: String? = null
    private var voiceThreadId: String? = null
    private var lastAssistantBubbleIdBeforeSend: String? = null
    private var pendingCoordinatorBubbleId: String? = null
    private var pendingCoordinatorThreadId: String? = null
    private val mirroredStableKeys = ConcurrentHashMap<String, String>()

    private val _uiState = MutableStateFlow(TeamDotUiState(coordinatorAgent = coordinatorAgent.value))
    val uiState: StateFlow<TeamDotUiState> = _uiState.asStateFlow()

    init {
        scope.launch {
            channel.events.collect(::onControlEvent)
        }
        observeReasoningControl()
        observeUnifiedState()
    }

    fun selectModel(option: TeamDotModelOption) {
        prefs.setDotModel(option.agentKind, option.modelId)
        coordinatorAgent.value = option.agentKind
        val threadId = convStore.activeThreadId.value
        if (threadId.isNotBlank() && activeMode() == TeamDotMode.COORDINATOR && usesIsolatedSoloRuntime(option.agentKind)) {
            cancelSoloTurn(closeRoomThreadId = threadId)
            return
        }
        val convId = viewModel.currentConversation.value?.id
        val isDotConversation = convId != null && convId in convStore.boundBackendConversationIds(threadId)
        if (isDotConversation) {
            TeamDotModelRouter.applyDotProfile(viewModel, prefs.config.value, option.agentKind, convId)
        }
    }

    fun selectReasoningTier(optionId: String, choiceId: String) {
        if (optionId.isBlank() || choiceId.isBlank()) return
        prefs.setDotReasoningTier(optionId, choiceId)
        val agent = activeAgent()
        val modelId = activeModelId(agent).ifBlank { _uiState.value.coordinatorModelId }
        val threadId = convStore.activeThreadId.value
        val convId = viewModel.currentConversation.value?.id
        val isDotConversation = convId != null && convId in convStore.boundBackendConversationIds(threadId)
        if (isDotConversation && modelId.isNotBlank()) {
            (viewModel.backendRegistry.backendOf(agent) as? AgentChatOptionsBackend)
                ?.selectChatOption(convId, modelId, optionId, choiceId)
        }
    }

    fun selectAutoReasoningTier() {
        prefs.setDotReasoningTier("", "")
    }

    private fun activeMode(): TeamDotMode =
        convStore.threads.value.firstOrNull { it.id == convStore.activeThreadId.value }?.mode
            ?: TeamDotMode.COORDINATOR

    fun setMode(mode: TeamDotMode) {
        if (mode == activeMode()) return
        val thread = convStore.threads.value.firstOrNull { it.mode == mode }
        if (thread == null) createThread(mode) else switchThread(thread.id)
    }

    fun toggleGroupMember(option: TeamDotModelOption) {
        val wasSelected = prefs.config.value.groupMembers.any { it.memberId == option.groupMemberId }
        prefs.toggleGroupMember(option)
        if (wasSelected) {
            group.onMemberRemoved(convStore.activeThreadId.value, option.groupMemberId)
        }
    }
    fun setGroupRoutingPolicy(policy: GroupRoutingPolicy) = prefs.setGroupRoutingPolicy(policy)
    fun setMaxRelayRounds(rounds: Int) = prefs.setMaxRelayRounds(rounds)
    fun pauseGroupChat() = group.pause()

    private fun clearPendingCoordinatorBubble() {
        val pendingId = pendingCoordinatorBubbleId
        val pendingThread = pendingCoordinatorThreadId
        pendingCoordinatorBubbleId = null
        pendingCoordinatorThreadId = null
        coordinatorTyping.value = false
        if (pendingId != null && pendingThread != null) {
            convStore.removeMessage(pendingThread, pendingId, persist = false)
        }
    }

    private fun usesIsolatedSoloRuntime(agent: AgentKind = activeAgent()): Boolean =
        viewModel.teamRuntime.dotGroup.supports(agent)

    private fun cancelSoloTurn(closeRoomThreadId: String? = null) {
        soloJob?.cancel()
        soloJob = null
        coordinatorRunning.value = false
        clearPendingCoordinatorBubble()
        if (!closeRoomThreadId.isNullOrBlank()) {
            viewModel.teamRuntime.dotGroup.closeRoom(closeRoomThreadId)
        }
    }

    fun stopCoordinatorReply() {
        dispatchThreadId = null
        if (soloJob != null) {
            cancelSoloTurn()
            return
        }
        clearPendingCoordinatorBubble()
        coordinatorRunning.value = false
        viewModel.stopStreaming()
    }

    fun dispose() {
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
        dispatchThreadId = null
        coordinatorTopicEffortByThread.remove(threadId)
        coordinatorTurnCountByThread.remove(threadId)
        coordinatorLastActiveByThread.remove(threadId)
        if (activeMode() == TeamDotMode.COORDINATOR) {
            if (usesIsolatedSoloRuntime()) {
                cancelSoloTurn(closeRoomThreadId = threadId)
            } else {
                clearPendingCoordinatorBubble()
                ensureActiveBackendConversation(forceFresh = true)
            }
        } else {
            clearPendingCoordinatorBubble()
        }
    }

    fun setDotWorkProfile(profile: DotWorkProfile) {
        if (prefs.config.value.dotWorkProfile == profile) return
        prefs.setDotWorkProfile(profile)
        val threadId = convStore.activeThreadId.value
        if (activeMode() == TeamDotMode.COORDINATOR) {
            dispatchThreadId = null
            if (usesIsolatedSoloRuntime()) {
                cancelSoloTurn(closeRoomThreadId = threadId.ifBlank { null })
            } else {
                clearPendingCoordinatorBubble()
                ensureActiveBackendConversation(forceFresh = true)
            }
        } else if (threadId.isNotBlank()) {
            group.onTopicReset(threadId)
        }
    }

    fun setDotBuiltInEnabled(enabled: Boolean) = prefs.setDotBuiltInEnabled(enabled)

    fun setDotBuiltInTemplate(template: String?) = prefs.setDotBuiltInTemplate(template)

    fun setDotChatStyle(style: DotChatStyle) = prefs.setDotChatStyle(style)

    fun setDotCustomInstructions(instructions: String) = prefs.setDotCustomInstructions(instructions)

    fun createNewThread() = createThread(activeMode())

    private fun createThread(mode: TeamDotMode) {
        if (activeMode() == TeamDotMode.GROUP_CHAT) group.pause()
        cancelSoloTurn()
        convStore.createThread(mode)
        dispatchThreadId = null
        if (mode == TeamDotMode.COORDINATOR && !usesIsolatedSoloRuntime()) {
            ensureActiveBackendConversation(forceFresh = true)
        }
    }

    fun switchThread(threadId: String) {
        if (threadId == convStore.activeThreadId.value) return
        val previousMode = activeMode()
        if (!convStore.switchThread(threadId)) return
        if (previousMode == TeamDotMode.GROUP_CHAT) group.pause()
        dispatchThreadId = null
        cancelSoloTurn()
        if (activeMode() == TeamDotMode.COORDINATOR && !usesIsolatedSoloRuntime()) {
            ensureActiveBackendConversation(forceFresh = false)
        }
    }

    fun deleteThread(threadId: String) {
        val wasActive = convStore.activeThreadId.value == threadId
        if (convStore.threads.value.any { it.id == threadId && it.mode == TeamDotMode.GROUP_CHAT }) {
            group.onTopicReset(threadId)
        } else {
            viewModel.teamRuntime.dotGroup.closeRoom(threadId)
        }
        convStore.deleteThread(threadId)
        coordinatorTopicEffortByThread.remove(threadId)
        coordinatorTurnCountByThread.remove(threadId)
        coordinatorLastActiveByThread.remove(threadId)
        if (!wasActive) return
        dispatchThreadId = null
        cancelSoloTurn()
        if (activeMode() != TeamDotMode.COORDINATOR || usesIsolatedSoloRuntime()) return
        ensureActiveBackendConversation(forceFresh = false)
    }

    /** Ensures a voice call started from Dot runs inside the active isolated Dot conversation. */
    fun prepareVoiceCall(): String? {
        if (activeMode() == TeamDotMode.GROUP_CHAT) return null
        val id = ensureActiveBackendConversation(forceFresh = false) ?: return null
        voiceThreadId = convStore.activeThreadId.value
        return id
    }

    fun recordVoiceUserTurn(rawText: String) {
        val threadId = voiceThreadId ?: return
        val id = viewModel.currentConversation.value?.id ?: return
        if (id.isNotBlank() && id !in convStore.boundBackendConversationIds(threadId)) return
        val text = rawText.trim()
        if (text.isEmpty()) return
        convStore.appendMessage(
            threadId,
            TeamDotThreadItem.UserBubble(
                id = "voice-user-${UUID.randomUUID()}",
                text = text,
                timestampMs = System.currentTimeMillis(),
                fromVoice = true,
            )
        )
    }

    fun sendMessage(rawText: String, fromVoice: Boolean = false) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        if (activeMode() == TeamDotMode.GROUP_CHAT) {
            val config = prefs.config.value
            val members = config.groupMembers.filter {
                it.agentKind in viewModel.enabledAgents.value && viewModel.teamRuntime.dotGroup.supports(it.agentKind)
            }
            if (members.size < 2) return
            val roomId = convStore.activeThreadId.value
            val user = TeamDotThreadItem.UserBubble("user-${UUID.randomUUID()}", text, System.currentTimeMillis())
            group.submit(roomId, user, config, members)
            return
        }
        if (sending.value || coordinatorRunning.value) return
        val activeCoordinator = activeAgent()
        val threadId = convStore.activeThreadId.value.ifBlank { convStore.createThread().id }
        val now = System.currentTimeMillis()

        // Silent idle / turn-cap session rotation for Coordinator (Solo) mode when no child tasks are active.
        val lastActive = coordinatorLastActiveByThread[threadId] ?: 0L
        val priorTurns = coordinatorTurnCountByThread[threadId] ?: 0
        val shouldRotate = _uiState.value.activeNodes.isEmpty() && (
            (lastActive > 0L && now - lastActive >= COORDINATOR_IDLE_ROTATE_MS) ||
                priorTurns >= COORDINATOR_MAX_TURNS
            )
        if (shouldRotate) {
            coordinatorTopicEffortByThread.remove(threadId)
            coordinatorTurnCountByThread.remove(threadId)
        }

        // Local native agents run in an isolated headless DotGroupRuntime session so Dot IM never
        // hijacks or leaks into the main Workspace ChatViewModel conversation list.
        if (usesIsolatedSoloRuntime(activeCoordinator)) {
            if (shouldRotate) {
                viewModel.teamRuntime.dotGroup.closeRoom(threadId)
            }
            sendIsolatedSoloTurn(
                threadId = threadId,
                activeCoordinator = activeCoordinator,
                text = text,
                fromVoice = fromVoice,
                now = now,
            )
            return
        }

        val backendId = ensureActiveBackendConversation(forceFresh = shouldRotate) ?: return
        dispatchThreadId = threadId
        coordinatorLastActiveByThread[threadId] = now
        coordinatorTurnCountByThread[threadId] = (coordinatorTurnCountByThread[threadId] ?: 0) + 1

        // Session-aware monotonic effort escalation ("low" for casual chat -> sticky "high" on complex tasks).
        val desiredEffort = if (
            coordinatorTopicEffortByThread[threadId] == TeamDotEffortPolicy.EFFORT_HIGH ||
            TeamDotEffortPolicy.isComplexTaskPrompt(text)
        ) {
            TeamDotEffortPolicy.EFFORT_HIGH
        } else {
            TeamDotEffortPolicy.EFFORT_LOW
        }
        coordinatorTopicEffortByThread[threadId] = desiredEffort
        if (prefs.config.value.dotReasoningChoiceId.isBlank()) {
            val opt = reasoningOption.value
            val targetChoice = opt?.let { TeamDotEffortPolicy.resolveChoiceId(it, desiredEffort) }
            if (opt != null && !targetChoice.isNullOrBlank() && targetChoice != opt.selectedChoiceId) {
                val modelId = activeModelId(activeCoordinator).ifBlank { _uiState.value.coordinatorModelId }
                (viewModel.backendRegistry.backendOf(activeCoordinator) as? AgentChatOptionsBackend)
                    ?.selectChatOption(backendId, modelId, opt.optionId, targetChoice)
            }
        }

        lastAssistantBubbleIdBeforeSend = convStore.messagesOfThread(threadId)
            .filterIsInstance<TeamDotThreadItem.DotBubble>()
            .lastOrNull { !it.isAck }
            ?.id

        convStore.appendMessage(
            threadId,
            TeamDotThreadItem.UserBubble(
                id = "user-${UUID.randomUUID()}",
                text = text,
                timestampMs = now,
                fromVoice = fromVoice,
            )
        )

        // Insert an ephemeral 3-dot waiting bubble so the first streamed token morphs it in-place.
        clearPendingCoordinatorBubble()
        val pendingId = "dot-pending-${UUID.randomUUID()}"
        pendingCoordinatorBubbleId = pendingId
        pendingCoordinatorThreadId = threadId
        convStore.upsertMessage(
            threadId,
            TeamDotThreadItem.DotBubble(
                id = pendingId,
                text = "",
                timestampMs = now + 1L,
                isAck = false,
                groupStatus = GroupBubbleStatus.STREAMING,
                stableKey = pendingId,
            ),
            persist = false,
        )
        coordinatorTyping.value = true
        sending.value = true
        try {
            val config = prefs.config.value
            val enabledPool = viewModel.enabledAgents.value.ifEmpty { setOf(activeCoordinator) }
            val result = viewModel.sendMessage(
                content = text,
                onUndelivered = { _, reason ->
                    clearPendingCoordinatorBubble()
                    convStore.appendMessage(
                        threadId,
                        TeamDotThreadItem.DotBubble(
                            id = "err-${UUID.randomUUID()}",
                            text = reason,
                            timestampMs = System.currentTimeMillis(),
                        )
                    )
                },
                contextMode = ChatViewModel.ChatContextMode.DOT_IM,
                dotSystemContext = buildDotSoloSystemContext(
                    config = config,
                    enabledPool = enabledPool.joinToString { agentDisplayName(it) },
                    isComplex = desiredEffort == TeamDotEffortPolicy.EFFORT_HIGH,
                ),
                dotDisableTools = config.dotWorkProfile == DotWorkProfile.PURE_CHAT,
            )
            if (result == SendMessageResult.REJECTED || result == SendMessageResult.CANCELLED_ORIGIN_CHANGED) {
                dispatchThreadId = null
                clearPendingCoordinatorBubble()
            }
        } finally {
            sending.value = false
        }
    }

    private fun sendIsolatedSoloTurn(
        threadId: String,
        activeCoordinator: AgentKind,
        text: String,
        fromVoice: Boolean,
        now: Long,
    ) {
        coordinatorAgent.value = activeCoordinator
        coordinatorLastActiveByThread[threadId] = now
        coordinatorTurnCountByThread[threadId] = (coordinatorTurnCountByThread[threadId] ?: 0) + 1

        val desiredEffort = if (
            coordinatorTopicEffortByThread[threadId] == TeamDotEffortPolicy.EFFORT_HIGH ||
            TeamDotEffortPolicy.isComplexTaskPrompt(text)
        ) {
            TeamDotEffortPolicy.EFFORT_HIGH
        } else {
            TeamDotEffortPolicy.EFFORT_LOW
        }
        coordinatorTopicEffortByThread[threadId] = desiredEffort

        val config = prefs.config.value
        val resolvedEffort = config.dotReasoningChoiceId.ifBlank { desiredEffort }
        val enabledPool = viewModel.enabledAgents.value.ifEmpty { setOf(activeCoordinator) }
        val modelId = activeModelId(activeCoordinator).ifBlank { _uiState.value.coordinatorModelId }
        val displayName = _uiState.value.coordinatorDisplayName
        val userBubbleId = "user-${UUID.randomUUID()}"

        convStore.appendMessage(
            threadId,
            TeamDotThreadItem.UserBubble(
                id = userBubbleId,
                text = text,
                timestampMs = now,
                fromVoice = fromVoice,
            )
        )

        clearPendingCoordinatorBubble()
        val pendingId = "dot-${UUID.randomUUID()}"
        pendingCoordinatorBubbleId = pendingId
        pendingCoordinatorThreadId = threadId
        convStore.upsertMessage(
            threadId,
            TeamDotThreadItem.DotBubble(
                id = pendingId,
                text = "",
                timestampMs = now + 1L,
                isAck = false,
                groupStatus = GroupBubbleStatus.STREAMING,
                stableKey = pendingId,
            ),
            persist = false,
        )
        coordinatorTyping.value = true
        coordinatorRunning.value = true

        soloJob?.cancel()
        soloJob = scope.launch {
            var latestStreamed = ""
            try {
                val result = viewModel.teamRuntime.dotGroup.runMemberTurn(
                    roomId = threadId,
                    memberId = "solo:${activeCoordinator.name.lowercase()}",
                    kind = activeCoordinator,
                    modelId = modelId,
                    displayName = displayName,
                    initialPrompt = {
                        buildIsolatedSoloInitialPrompt(
                            threadId = threadId,
                            triggerUserId = userBubbleId,
                            userText = text,
                            activeCoordinator = activeCoordinator,
                            config = config,
                            enabledPool = enabledPool,
                            isComplex = desiredEffort == TeamDotEffortPolicy.EFFORT_HIGH,
                        )
                    },
                    roomPrompt = text,
                    reasoningEffort = resolvedEffort,
                    pureChat = config.dotWorkProfile == DotWorkProfile.PURE_CHAT,
                    onSession = {},
                    onText = { raw ->
                        val cleaned = cleanDotReplyText(raw)
                        if (cleaned.isNotEmpty()) {
                            latestStreamed = cleaned
                            coordinatorTyping.value = false
                            convStore.upsertMessage(
                                threadId,
                                TeamDotThreadItem.DotBubble(
                                    id = pendingId,
                                    text = cleaned,
                                    timestampMs = System.currentTimeMillis(),
                                    isAck = false,
                                    groupStatus = GroupBubbleStatus.STREAMING,
                                    stableKey = pendingId,
                                ),
                                persist = false,
                            )
                        }
                    },
                )
                when (result) {
                    is DotGroupTurnResult.Completed -> {
                        val finalText = cleanDotReplyText(result.text).ifEmpty { latestStreamed }
                        if (finalText.isNotEmpty()) {
                            convStore.upsertMessage(
                                threadId,
                                TeamDotThreadItem.DotBubble(
                                    id = pendingId,
                                    text = finalText,
                                    timestampMs = System.currentTimeMillis(),
                                    isAck = false,
                                    groupStatus = GroupBubbleStatus.COMPLETED,
                                    stableKey = pendingId,
                                ),
                                persist = true,
                            )
                        } else {
                            convStore.removeMessage(threadId, pendingId, persist = false)
                        }
                    }

                    is DotGroupTurnResult.Aborted -> {
                        val partial = cleanDotReplyText(result.partialText).ifEmpty { latestStreamed }
                        if (partial.isNotEmpty()) {
                            convStore.upsertMessage(
                                threadId,
                                TeamDotThreadItem.DotBubble(
                                    id = pendingId,
                                    text = partial,
                                    timestampMs = System.currentTimeMillis(),
                                    isAck = false,
                                    groupStatus = GroupBubbleStatus.ABORTED,
                                    stableKey = pendingId,
                                ),
                                persist = true,
                            )
                        } else {
                            convStore.removeMessage(threadId, pendingId, persist = false)
                        }
                    }

                    is DotGroupTurnResult.Failed -> {
                        if (latestStreamed.isNotEmpty()) {
                            convStore.upsertMessage(
                                threadId,
                                TeamDotThreadItem.DotBubble(
                                    id = pendingId,
                                    text = latestStreamed,
                                    timestampMs = System.currentTimeMillis(),
                                    isAck = false,
                                    groupStatus = GroupBubbleStatus.COMPLETED,
                                    stableKey = pendingId,
                                ),
                                persist = true,
                            )
                        } else {
                            convStore.upsertMessage(
                                threadId,
                                TeamDotThreadItem.DotBubble(
                                    id = pendingId,
                                    text = result.reason.ifBlank { "Request failed." },
                                    timestampMs = System.currentTimeMillis(),
                                    isAck = false,
                                    groupStatus = GroupBubbleStatus.FAILED,
                                    errorReason = result.reason.ifBlank { null },
                                    failed = true,
                                    stableKey = pendingId,
                                ),
                                persist = true,
                            )
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                if (latestStreamed.isNotEmpty()) {
                    convStore.upsertMessage(
                        threadId,
                        TeamDotThreadItem.DotBubble(
                            id = pendingId,
                            text = latestStreamed,
                            timestampMs = System.currentTimeMillis(),
                            isAck = false,
                            groupStatus = GroupBubbleStatus.ABORTED,
                            stableKey = pendingId,
                        ),
                        persist = true,
                    )
                } else {
                    convStore.removeMessage(threadId, pendingId, persist = false)
                }
                throw cancelled
            } finally {
                if (pendingCoordinatorBubbleId == pendingId) {
                    pendingCoordinatorBubbleId = null
                    pendingCoordinatorThreadId = null
                }
                coordinatorTyping.value = false
                coordinatorRunning.value = false
                soloJob = null
            }
        }
    }

    private suspend fun buildIsolatedSoloInitialPrompt(
        threadId: String,
        triggerUserId: String,
        userText: String,
        activeCoordinator: AgentKind,
        config: TeamDotConfig,
        enabledPool: Set<AgentKind>,
        isComplex: Boolean,
    ): String {
        val systemContext = buildDotSoloSystemContext(
            config = config,
            enabledPool = enabledPool.joinToString { agentDisplayName(it) },
            isComplex = isComplex,
        )
        val memory = if (AgentMemory.enabled.value && AgentMemory.canRecall(activeCoordinator)) {
            withTimeoutOrNull(1_500L) {
                MemoryBridgeClient.recall(
                    project = null,
                    message = userText,
                    scope = MemoryBridgeClient.storageScope(),
                    limit = AgentMemory.listLimit.value,
                    namespace = MemoryBridgeClient.DOT_NAMESPACE,
                )
            }?.trim()?.takeIf { it.isNotEmpty() }
        } else null

        val transcript = convStore.messagesOfThread(threadId)
        val topic = transcript.drop(transcript.indexOfLast { it is TeamDotThreadItem.TopicDivider } + 1)
        val triggerIdx = topic.indexOfFirst { it.id == triggerUserId }.let { if (it < 0) topic.size else it }
        val prior = topic.take(triggerIdx).filter { item ->
            when (item) {
                is TeamDotThreadItem.UserBubble -> item.text.isNotBlank()
                is TeamDotThreadItem.DotBubble -> !item.failed && item.text.isNotBlank() &&
                    item.groupStatus == GroupBubbleStatus.COMPLETED
                is TeamDotThreadItem.TopicDivider -> false
            }
        }.takeLast(12)

        return buildString {
            appendLine(systemContext)
            if (memory != null) {
                appendLine()
                appendLine("Dot personal memory:")
                appendLine(memory)
            }
            if (prior.isNotEmpty()) {
                appendLine()
                appendLine("Recent conversation in this Dot thread:")
                var chars = 0
                for (item in prior) {
                    val line = when (item) {
                        is TeamDotThreadItem.UserBubble -> "User: ${item.text.trim()}"
                        is TeamDotThreadItem.DotBubble -> "Dot: ${item.text.trim()}"
                        is TeamDotThreadItem.TopicDivider -> continue
                    }
                    if (chars + line.length > 4_000) break
                    appendLine(line)
                    chars += line.length
                }
            }
            appendLine()
            append(userText)
        }
    }

    fun mirrorConversationMessages(conversationId: String?, messages: List<ChatMessage>, isRunning: Boolean) {
        if (conversationId == null) return
        val threadId = convStore.activeThreadId.value.ifBlank { return }
        if (activeMode() == TeamDotMode.GROUP_CHAT) return
        val boundIds = convStore.boundBackendConversationIds(threadId)
        if (conversationId !in boundIds) {
            val handoff = viewModel.currentConversation.value?.firstPromptHandoff ?: return
            if ((dispatchThreadId != threadId && voiceThreadId != threadId) ||
                handoff.conversationId != conversationId ||
                (handoff.draftId !in boundIds && handoff.draftId.isNotEmpty()) ||
                messages.none { it.conversationId == conversationId && it.role == MessageRole.USER &&
                    it.renderClientId == handoff.clientId }
            ) return
            convStore.bindBackendConversation(threadId, conversationId)
        }
        coordinatorRunning.value = isRunning
        val latestAssistant = messages.lastOrNull {
            it.conversationId == conversationId && it.role == MessageRole.ASSISTANT && it.content.isNotBlank()
        }
        if (latestAssistant == null) {
            if (!isRunning && !sending.value) clearPendingCoordinatorBubble()
            return
        }
        val cleaned = cleanDotReplyText(latestAssistant.content)
        if (cleaned.isEmpty()) {
            if (!isRunning && !sending.value) clearPendingCoordinatorBubble()
            return
        }
        val itemId = "dot-${latestAssistant.id}"
        val isNewReply = itemId != lastAssistantBubbleIdBeforeSend
        val activePendingId = pendingCoordinatorBubbleId?.takeIf {
            isNewReply && pendingCoordinatorThreadId == threadId
        }
        if (activePendingId != null) {
            mirroredStableKeys[itemId] = activePendingId
            pendingCoordinatorBubbleId = null
            pendingCoordinatorThreadId = null
            coordinatorTyping.value = false
        } else if (isNewReply || (!isRunning && !sending.value)) {
            clearPendingCoordinatorBubble()
        }
        val stableKey = mirroredStableKeys[itemId] ?: itemId
        val bubble = TeamDotThreadItem.DotBubble(
            id = itemId,
            text = cleaned,
            timestampMs = latestAssistant.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
            isAck = false,
            groupStatus = if (latestAssistant.isStreaming) GroupBubbleStatus.STREAMING else GroupBubbleStatus.COMPLETED,
            stableKey = stableKey,
        )
        val persist = !latestAssistant.isStreaming && !isRunning
        if (activePendingId != null) {
            convStore.promoteMessage(threadId, activePendingId, bubble, persist)
        } else {
            convStore.upsertMessage(threadId, bubble, persist)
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

    fun resetRootState() {
        val rootId = _uiState.value.rootSessionId
        val threadId = convStore.activeThreadId.value
        if (activeMode() == TeamDotMode.GROUP_CHAT) {
            group.onTopicReset(threadId)
            convStore.clearThreadMessages(threadId)
            return
        }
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

    fun recordCallSummary(snapshot: CascadedCallSummarySnapshot) {
        val threadId = voiceThreadId ?: return
        voiceThreadId = null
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

    private fun onControlEvent(event: TeamControlEvent) {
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

    private fun observeReasoningControl() {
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
            val convFlow = combine(
                convStore.activeMessages,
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
            combine(controlFlow, convFlow, extrasFlow, group.running) { ctrl, conv, extras, groupRunning ->
                projectUiState(ctrl, conv, extras, groupRunning)
            }.collect { projected ->
                _uiState.value = projected
            }
        }
    }

    private fun projectUiState(
        ctrl: ControlSlice,
        conv: ConvSlice,
        extras: UiExtrasSlice,
        groupRunning: Boolean,
    ): TeamDotUiState {
        val snap = ctrl.snapshot
        val runtimeAsNodes = ctrl.runtimeSessions.map { it.toControlNode() }
        val mergedNodesById = LinkedHashMap<String, TeamControlNode>()
        snap.nodes.forEach { mergedNodesById[it.sessionId] = it }
        runtimeAsNodes.forEach { rt -> mergedNodesById.putIfAbsent(rt.sessionId, rt) }
        val boundRoots = conv.threads.firstOrNull { it.id == conv.activeThreadId }?.boundBackendConversationIds.orEmpty()
        val activeRootId = boundRoots.lastOrNull() ?: conv.activeThreadId
        val dotRoots = boundRoots + conv.activeThreadId
        val allNodes = mergedNodesById.values.filter { it.rootSessionId in dotRoots }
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
            groupMembers = extras.config.groupMembers,
            groupModelOptions = groupOptions,
            groupRoutingPolicy = extras.config.groupRoutingPolicy,
            maxRelayRounds = extras.config.maxRelayRounds,
            groupRunning = groupRunning,
            rootSessionId = activeRootId,
            activeThreadId = conv.activeThreadId,
            threads = conv.threads.filter { it.mode == mode },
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
            dotCustomInstructions = extras.config.dotCustomInstructions,
            fastVoiceTarget = TeamDotModelRouter.resolveFastVoiceTarget(
                viewModel = viewModel,
                config = extras.config,
                fallbackAgent = activeCoord,
            ),
            roster = roster,
            timeline = timeline,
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

    private fun activeAgent(): AgentKind {
        val cfg = prefs.config.value
        val pool = viewModel.enabledAgents.value.ifEmpty { setOf(coordinatorAgent.value) }
        return cfg.dotAgent?.takeIf { it in pool }
            ?: coordinatorAgent.value.takeIf { it in pool }
            ?: pool.first()
    }

    private fun activeModelId(agent: AgentKind): String {
        val cfg = prefs.config.value
        return if (cfg.dotAgent == null || cfg.dotAgent == agent) cfg.dotModelId else ""
    }

    private fun ensureActiveBackendConversation(forceFresh: Boolean): String? {
        val agent = activeAgent()
        coordinatorAgent.value = agent
        val threadId = convStore.activeThreadId.value.ifBlank { convStore.createThread().id }
        val config = prefs.config.value
        val owns = convStore.boundBackendConversationIds(threadId)
        val current = viewModel.currentConversation.value
        val bound = owns.lastOrNull { id -> viewModel.conversationFor(id)?.let { it.agent == agent && !it.readOnly } == true }
        val reused = if (forceFresh) null else {
            current?.takeIf { it.id in owns && it.agent == agent && !it.readOnly }?.id ?: bound
        }
        when {
            reused == null -> viewModel.startNewChat(agent)
            reused != current?.id -> viewModel.selectConversation(reused)
        }
        val target = viewModel.currentConversation.value?.takeIf {
            it.agent == agent && !it.readOnly &&
                (if (reused == null) it.sessionId != current?.sessionId || it.id != current?.id
                else it.id == reused)
        } ?: return null
        convStore.bindBackendConversation(threadId, target.id)
        TeamDotModelRouter.applyDotProfile(viewModel, config, agent, target.id)
        return target.id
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

    companion object {
        private const val COORDINATOR_IDLE_ROTATE_MS = 45L * 60L * 1_000L
        private const val COORDINATOR_MAX_TURNS = 24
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
    DisposableEffect(controller) {
        onDispose { controller.dispose() }
    }
    LaunchedEffect(conversationId, messages, isRunning) {
        controller.mirrorConversationMessages(conversationId, messages, isRunning)
    }
    return controller
}



private val DOT_INTERNAL_HEADER_LINE = Regex("(?m)^\\[(?:Dot IM Chat \\||Team Child Update\\])[^\\n]*\\n?")
private val DOT_TRAILING_CONTROL_MARKER = Regex("\\s*\\[(?:PASS|DONE)\\][.。!！]*\\s*$", RegexOption.IGNORE_CASE)

private fun cleanDotReplyText(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    return trimmed
        .replace(DOT_INTERNAL_HEADER_LINE, "")
        .replace(Regex("^```[a-zA-Z0-9_-]*\\n?"), "")
        .replace(Regex("\\n?```$"), "")
        .replace(DOT_TRAILING_CONTROL_MARKER, "")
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
