package com.agclio.ui.team

import com.agclio.data.agent.team.DotGroupTurnResult
import com.agclio.data.agent.team.DotGroupExecutionUpdate
import com.agclio.data.session.ToolRecord
import com.agclio.data.agent.team.NativeTeamRuntime
import com.agclio.data.agent.team.TeamWorkSurface
import com.agclio.domain.model.ChatAttachment
import com.agclio.data.agent.team.DotPersonalMemoryInput
import com.agclio.core.resources.R
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.localTeamHosts
import com.agclio.data.local.startTeamDispatchHost
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Routes each room through the native member sessions using the local Dot transcript. */
internal class GroupChatRouter(
    private val context: Context,
    private val runtime: NativeTeamRuntime,
    private val store: TeamDotConversationStore,
    private val scope: CoroutineScope,
    private val loadGroupData: suspend (String, TeamDotConfig) -> TeamDotConfig,
) {
    private val _executions = MutableStateFlow<Map<String, GroupExecutionPublication>>(emptyMap())
    val executions = _executions.asStateFlow()

    internal fun publishExecution(bubbleId: String, publication: GroupExecutionPublication) {
        _executions.update { it + (bubbleId to publication) }
    }

    internal fun clearExecution(bubbleId: String) {
        _executions.update { it - bubbleId }
    }

    private val _running = MutableStateFlow(false)
    val running = _running.asStateFlow()

    private val _readingMemberIds = MutableStateFlow<Set<String>>(emptySet())
    val readingMemberIds = _readingMemberIds.asStateFlow()

    private val _messageReceipts = MutableStateFlow<Map<String, Map<String, GroupReadStatus>>>(emptyMap())
    val messageReceipts = _messageReceipts.asStateFlow()

    private fun markMemberReceipt(userMessageId: String, memberId: String, status: GroupReadStatus?) {
        _messageReceipts.update { current ->
            val updated = LinkedHashMap(current)
            val perMsg = LinkedHashMap(updated[userMessageId].orEmpty())
            if (status == null) perMsg.remove(memberId) else perMsg[memberId] = status
            if (perMsg.isEmpty()) updated.remove(userMessageId) else updated[userMessageId] = perMsg
            if (updated.size > 40) {
                val firstKey = updated.keys.firstOrNull()
                if (firstKey != null) updated.remove(firstKey)
            }
            updated
        }
    }

    private fun setMemberReading(memberId: String, reading: Boolean) {
        _readingMemberIds.update { current ->
            if (reading) current + memberId else current - memberId
        }
    }

    private val stateLock = Any()
    private var turn: Job? = null
    private var runningRoom: String? = null
    private var wakeAgain = false
    private val waves = GroupWaveDispatcher(context, store)
    private val recoveredRooms = mutableSetOf<String>()
    private var recoveredHost: Any? = null
    // Explicit pause is a local user intent until Rust confirms the next enqueue after it.
    private val pausedUntil = mutableMapOf<String, String?>()

    // A host reconnection/history acknowledgement is an event, not a polling loop or a CLI wake.
    private val queueObserver = scope.launch {
        combine(store.groupQueueUpdates, store.activeThreadId, RustPublicServices.localTeamHosts) { updates, room, host ->
            Triple(updates[room] ?: 0L, room, host)
        }.collect { (_, room, host) ->
            if (host != null && store.groupSyncedWith(room, host) && mayResume(room) && store.threads.value.any { it.id == room && it.mode == TeamDotMode.GROUP_CHAT }) {
                val recovered = wasRecovered(room, host)
                if (store.groupHasPending(room) || !recovered) startDrain(room)
            }
        }
    }

    private fun wasRecovered(roomId: String, host: Any): Boolean = synchronized(stateLock) {
        if (recoveredHost !== host) { recoveredHost = host; recoveredRooms.clear() }
        !recoveredRooms.add(roomId)
    }

    private fun mayResume(roomId: String): Boolean = synchronized(stateLock) {
        if (!pausedUntil.containsKey(roomId)) true else {
            val target = pausedUntil[roomId]
            if (target != null && store.groupCommittedMessage(roomId) == target) {
                pausedUntil.remove(roomId); true
            } else false
        }
    }

    private fun wakeForEnqueue(roomId: String, messageId: String) {
        synchronized(stateLock) { if (pausedUntil.containsKey(roomId)) pausedUntil[roomId] = messageId }
        if (RustPublicServices.localTeamHosts.value == null) scope.launch {
            try { RustPublicServices.startTeamDispatchHost(context) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { android.util.Log.w("DotGroupChat", "Group send remains in offline outbox", failure) }
        }
    }

    fun submit(
        roomId: String,
        user: TeamDotThreadItem.UserBubble,
        config: TeamDotConfig,
        members: List<GroupMemberConfig>,
        attachments: List<ChatAttachment> = emptyList(),
    ) {
        val payload = GroupWavePayload(user, config.copy(groupMembers = members), attachments,
            runtimeId = RuntimeEnvironments.current(context).id, profileId = AgentPersistentStorage.activeProfile(context))
        wakeForEnqueue(roomId, user.id)
        store.enqueueGroupWave(roomId, user, payload, visible = true)
    }

    private fun startDrain(roomId: String) {
        val job = synchronized(stateLock) {
            if (!mayResume(roomId)) return
            if (runningRoom == roomId && turn != null) {
                wakeAgain = true
                return
            }
            turn?.cancel()
            runningRoom = roomId
            wakeAgain = false
            _running.value = true
            scope.launch(start = CoroutineStart.LAZY) {
                val self = currentCoroutineContext()[Job]
                try {
                    processDispatch.withLock {
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val claim = waves.claim(roomId) ?: break
                            var success = false
                            var abandoned = false
                            try {
                                val payload = withContext(Dispatchers.IO) {
                                    store.readGroupWave(claim.messageId)?.let { GroupWavePayload.decode(context, store, it) }
                                }
                                if (payload == null || payload.user.id != claim.messageId) {
                                    store.appendMessage(roomId, TeamDotThreadItem.SystemNotice(
                                        id = "group-wave-${claim.messageId}", timestampMs = System.currentTimeMillis(),
                                        text = context.getString(R.string.team_dot_group_member_unavailable)))
                                } else if (!payload.matchesHost(context)) {
                                    store.appendMessage(roomId, TeamDotThreadItem.SystemNotice(
                                        id = "group-wave-scope-${claim.messageId}", timestampMs = System.currentTimeMillis(),
                                        text = context.getString(R.string.team_dot_group_dispatch_scope_changed)))
                                } else withContext(claim) {
                                    val config = payload.config
                                    val member = payload.nudgeMemberId?.let { id -> config.groupMembers.firstOrNull { it.memberId == id } }
                                    if (payload.nudgeMemberId == null) {
                                        runSingleUserWave(roomId, payload.user, config, config.groupMembers, payload.attachments)
                                    } else if (member != null) {
                                        runMember(roomId, payload.user, member, config.groupMembers, loadGroupData(roomId, config),
                                            GroupRoutingPolicy.MENTION_ONLY, personalUserTurn = false)
                                    }
                                    success = !claim.failedBeforeDispatch
                                }
                            } catch (cancelled: CancellationException) {
                                abandoned = true
                                throw cancelled
                            } finally {
                                withContext(NonCancellable) { claim.finish(success, abandoned) }
                            }
                        }
                    }
                } finally {
                    val restart = synchronized(stateLock) {
                        if (turn !== self) false else {
                            val again = wakeAgain
                            finishRunLocked()
                            again
                        }
                    }
                    if (restart && store.groupHasPending(roomId) && currentCoroutineContext()[Job]?.isCancelled != true) startDrain(roomId)
                }
            }.also { turn = it }
        }
        job.start()
    }

    private fun finishRunLocked() {
        turn = null
        runningRoom = null
        wakeAgain = false
        _running.value = false
        _readingMemberIds.value = emptySet()
    }

    private fun hasInterjection(roomId: String): Boolean = store.groupHasPending(roomId)

    private suspend fun runSingleUserWave(
        roomId: String,
        user: TeamDotThreadItem.UserBubble,
        baseConfig: TeamDotConfig,
        members: List<GroupMemberConfig>,
        attachments: List<ChatAttachment> = emptyList(),
    ) {
        val config = loadGroupData(roomId, baseConfig)
        val lastSpeaker = store.messagesOfThread(roomId)
            .filterIsInstance<TeamDotThreadItem.DotBubble>()
            .lastOrNull { it.groupMemberId != null && !it.failed && it.groupStatus == GroupBubbleStatus.COMPLETED }
            ?.groupMemberId
        val routing = RustGroupChatRouting(context, members)
        val policy = config.groupRoutingPolicy
        val plan = routing.wave(user, config, lastSpeaker, attachments.isNotEmpty()) ?: run {
            currentCoroutineContext().ensureActive()
            currentCoroutineContext()[GroupDispatchClaim]?.failedBeforeDispatch = true
            store.appendMessage(roomId, TeamDotThreadItem.SystemNotice(
                id = "group-routing-${UUID.randomUUID()}",
                timestampMs = System.currentTimeMillis(),
                text = context.getString(R.string.team_dot_status_offline),
            ))
            return
        }
        // User delivery and response routing are separate. Every member gets one real
        // native turn now; targets retain the selected task/response responsibility.
        val responders = plan.targets.mapTo(hashSetOf()) { it.memberId }
        val initial = runMembersParallel(
            roomId, user, plan.deliveries, members, config, policy, attachments,
            allowSilentPass = true,
            isTaskOwner = plan.taskTargeted,
            publicDiscussion = plan.publicDiscussion,
            initialResponders = responders,
        ).associate { (member, reply) -> member.memberId to reply }
        if (hasInterjection(roomId)) return
        when (plan.shape) {
            RustGroupChatRouting.Shape.PARALLEL, RustGroupChatRouting.Shape.SEQUENTIAL -> Unit
            RustGroupChatRouting.Shape.RELAY -> {
                var speaker = plan.targets.firstOrNull() ?: return
                var reply = initial[speaker.memberId] ?: return
                repeat((plan.maxRounds - 1).coerceAtLeast(0)) {
                    currentCoroutineContext().ensureActive()
                    if (reply.stop || reply.silent || reply.text.isBlank() || hasInterjection(roomId)) return
                    val next = routing.relay(reply.text, speaker.memberId)?.targets?.firstOrNull() ?: return
                    if (hasInterjection(roomId)) return
                    speaker = next
                    reply = runMember(
                        roomId, user, speaker, members, config, policy,
                        allowSilentPass = true, publicDiscussion = plan.publicDiscussion,
                        personalUserTurn = false, peerFollowUp = true,
                    ) ?: return
                }
            }
            RustGroupChatRouting.Shape.AUTONOMOUS -> {
                val primary = plan.targets.firstOrNull() ?: return
                val reply = initial[primary.memberId] ?: return
                if (reply.stop || reply.silent || reply.text.isBlank()) return
                val peers = routing.peers(
                    reply.text, primary.memberId, plan.taskTargeted, config.autonomousChatPace,
                )?.targets ?: return
                runMembersParallel(
                    roomId, user, peers, members, config, policy,
                    allowSilentPass = true, publicDiscussion = plan.publicDiscussion,
                    peerFollowUp = true,
                )
            }
        }
    }

    private suspend fun runMembersParallel(
        roomId: String,
        user: TeamDotThreadItem.UserBubble,
        targets: List<GroupMemberConfig>,
        members: List<GroupMemberConfig>,
        config: TeamDotConfig,
        policy: GroupRoutingPolicy,
        attachments: List<ChatAttachment> = emptyList(),
        allowSilentPass: Boolean = false,
        isTaskOwner: Boolean = false,
        publicDiscussion: Boolean = false,
        initialResponders: Set<String>? = null,
        peerFollowUp: Boolean = false,
    ): List<Pair<GroupMemberConfig, Reply?>> = coroutineScope {
        targets.map { member ->
            async {
                val deliveryOnly = initialResponders != null && member.memberId !in initialResponders
                member to runMember(
                    roomId = roomId,
                    user = user,
                    member = member,
                    members = members,
                    config = config,
                    policy = policy,
                    attachments = attachments,
                    allowSilentPass = allowSilentPass,
                    isTaskOwner = isTaskOwner && !deliveryOnly,
                    publicDiscussion = publicDiscussion,
                    deferBubbleInsert = allowSilentPass,
                    personalUserTurn = !deliveryOnly && !peerFollowUp,
                    deliveryOnly = deliveryOnly,
                    peerFollowUp = peerFollowUp,
                )
            }
        }.awaitAll()
    }

    fun nudge(
        roomId: String,
        member: GroupMemberConfig,
        members: List<GroupMemberConfig>,
        config: TeamDotConfig,
        nudgeText: String,
    ) {
        val syntheticUser = TeamDotThreadItem.UserBubble(
            id = "nudge-${System.nanoTime()}",
            text = nudgeText,
            timestampMs = System.currentTimeMillis(),
        )
        synchronized(stateLock) {
            if (runningRoom == roomId && turn != null) return
        }
        val payload = GroupWavePayload(syntheticUser, config.copy(groupMembers = members), emptyList(), member.memberId,
            RuntimeEnvironments.current(context).id, AgentPersistentStorage.activeProfile(context))
        wakeForEnqueue(roomId, syntheticUser.id)
        store.enqueueGroupWave(roomId, syntheticUser, payload, visible = false)
    }

    fun pause(roomId: String? = null) {
        val target = synchronized(stateLock) {
            val chosen = roomId ?: runningRoom ?: store.activeThreadId.value
            pausedUntil[chosen] = null
            if (runningRoom == chosen) {
                turn?.cancel()
                finishRunLocked()
            }
            chosen
        }
        if (store.threads.value.any { it.id == target && it.mode == TeamDotMode.GROUP_CHAT }) store.cancelGroupWaves(target)
    }

    fun onMemberRemoved(roomId: String, memberId: String) {
        pause(roomId)
        runtime.dotGroup.closeMember(roomId, memberId)
    }

    fun onTopicReset(roomId: String) {
        pause(roomId)
        runtime.dotGroup.closeRoom(roomId)
    }

    fun dispose() {
        queueObserver.cancel()
        synchronized(stateLock) { turn?.cancel(); finishRunLocked() }
    }

    private data class Reply(
        val text: String,
        val stop: Boolean,
        val silent: Boolean = false,
    )

    private data class GroupContext(
        val initialPrompt: suspend () -> String,
        val roomPrompt: String,
        val reasoningEffort: String,
        val transcriptRefs: Map<String, TeamDotReplyRef> = emptyMap(),
        val publishedTexts: Set<String> = emptySet(),
    )

    private suspend fun buildGroupContext(
        roomId: String,
        user: TeamDotThreadItem.UserBubble,
        member: GroupMemberConfig,
        members: List<GroupMemberConfig>,
        config: TeamDotConfig,
        policy: GroupRoutingPolicy,
        allowSilentPass: Boolean,
        isTaskOwner: Boolean,
        publicDiscussion: Boolean,
        deliveryOnly: Boolean,
        peerFollowUp: Boolean,
    ): GroupContext? {
        val peerList = members.filter { it != member }.joinToString { peer ->
            val role = peer.roleTitle.trim().takeIf { it.isNotEmpty() }?.let { "($it)" } ?: ""
            "@${peer.mentionHandle}$role"
        }
        // The active room observes native changes between member turns; a background room
        // uses only the snapshot loaded for its own user wave.
        val announcement = if (store.activeThreadId.value == roomId) {
            TeamDotPreferences.get(context).config.value.groupAnnouncement
        } else {
            config.groupAnnouncement
        }
        val projection = RustTeamDotContext.group(
            context = context,
            transcript = store.messagesOfThread(roomId),
            trigger = user,
            announcement = announcement,
            owner = config.ownerNickname,
            peers = peerList,
            shared = if (publicDiscussion) "" else buildDotGroupSharedContextBlock(config),
            policy = policy,
            workProfile = config.dotWorkProfile,
            publicDiscussion = publicDiscussion,
            allowSilentPass = allowSilentPass,
            taskOwner = isTaskOwner,
            deliveryOnly = deliveryOnly,
            peerFollowUp = peerFollowUp,
            handles = if (publicDiscussion) config.groupMembers.associate { it.memberId to it.mentionHandle } else emptyMap(),
        ) ?: return null
        val header = buildDotGroupSystemHeader(config, member, peerList, policy, projection.effort == "high")
        return GroupContext(
            initialPrompt = {
                buildString {
                    appendLine(header)
                    appendLine()
                    append(projection.prompt)
                }
            },
            roomPrompt = projection.prompt,
            reasoningEffort = projection.effort,
            transcriptRefs = projection.references,
            publishedTexts = projection.published,
        )
    }

    private suspend fun runMember(
        roomId: String,
        user: TeamDotThreadItem.UserBubble,
        member: GroupMemberConfig,
        members: List<GroupMemberConfig>,
        config: TeamDotConfig,
        policy: GroupRoutingPolicy,
        attachments: List<ChatAttachment> = emptyList(),
        allowSilentPass: Boolean = false,
        isTaskOwner: Boolean = false,
        publicDiscussion: Boolean = false,
        deferBubbleInsert: Boolean = false,
        personalUserTurn: Boolean = true,
        deliveryOnly: Boolean = false,
        peerFollowUp: Boolean = false,
    ): Reply? {
        currentCoroutineContext().ensureActive()
        val claim = currentCoroutineContext()[GroupDispatchClaim] ?: return null
        val groupContext = buildGroupContext(
            roomId = roomId,
            user = user,
            member = member,
            members = members,
            config = config,
            policy = policy,
            allowSilentPass = allowSilentPass,
            isTaskOwner = isTaskOwner,
            publicDiscussion = publicDiscussion,
            deliveryOnly = deliveryOnly,
            peerFollowUp = peerFollowUp,
        ) ?: run {
            claim.failedBeforeDispatch = true
            store.appendMessage(roomId, TeamDotThreadItem.SystemNotice(
                id = "group-context-${UUID.randomUUID()}",
                timestampMs = System.currentTimeMillis(),
                text = "${member.displayName} · ${context.getString(R.string.team_dot_status_offline)}",
            ))
            return null
        }
        val attempt = claim.reserve(member.memberId) ?: run {
            claim.failedBeforeDispatch = true
            return null
        }
        var attemptState = "unknown"
        var nativeSessionId: String? = null
        var nativeReceiptSettled = false
        val streamingBubble = TeamDotThreadItem.DotBubble(
            id = "group-${UUID.randomUUID()}",
            text = "",
            timestampMs = System.currentTimeMillis(),
            groupMemberId = member.memberId,
            senderAgent = member.agentKind,
            senderName = member.displayName,
            groupStatus = GroupBubbleStatus.STREAMING,
        )
        var bubbleInserted = false
        if (!allowSilentPass && !deferBubbleInsert) {
            store.upsertMessage(roomId, streamingBubble, persist = true)
            bubbleInserted = true
        } else {
            setMemberReading(member.memberId, true)
        }
        // The local bubble/indicator is pending intent, not proof that the provider saw it.
        val priorReceipt = _messageReceipts.value[user.id]?.get(member.memberId)
        val publicationLock = Any()
        var latestTools = emptyList<ToolRecord>()
        var observedReply = false
        var receiptSettled = false
        fun observeNativeReply() {
            observedReply = true
            setMemberReading(member.memberId, false)
            markMemberReceipt(user.id, member.memberId, GroupReadStatus.SPEAKING)
        }
        fun settleReceipt(status: GroupReadStatus) {
            receiptSettled = true
            markMemberReceipt(user.id, member.memberId, status)
        }
        fun finish(
            status: GroupBubbleStatus,
            text: String = "",
            reason: String? = null,
            replyTo: TeamDotReplyRef? = null,
        ) {
            val finalBubble = streamingBubble.copy(
                text = text,
                groupStatus = status,
                errorReason = reason?.trim()?.take(240),
                failed = status == GroupBubbleStatus.FAILED,
                replyTo = replyTo,
                executionTools = latestTools,
            )
            if (!bubbleInserted) {
                store.upsertMessage(roomId, finalBubble, persist = true)
                bubbleInserted = true
            } else {
                store.updateGroupReply(roomId, finalBubble, persist = true)
            }
        }
        try {
            var result = try {
                val runNative: suspend () -> DotGroupTurnResult = {
                    withContext(claim.nativeDispatch(attempt, member.memberId)) {
                    runtime.dotGroup.runMemberTurn(
                        roomId = roomId,
                        memberId = member.memberId,
                        kind = member.agentKind,
                        modelId = member.modelId,
                        displayName = member.displayName,
                        initialPrompt = groupContext.initialPrompt,
                        roomPrompt = groupContext.roomPrompt,
                        reasoningEffort = groupContext.reasoningEffort,
                        pureChat = config.dotWorkProfile == DotWorkProfile.PURE_CHAT,
                        useFixedGroupWorkspace = true,
                        workSurface = when (TeamDotGroupPreset.fromId(config.groupPresetId)) {
                            TeamDotGroupPreset.VIDEO_TEAM -> TeamWorkSurface.VIDEO
                            TeamDotGroupPreset.NOVEL_TEAM -> TeamWorkSurface.NOVEL
                            TeamDotGroupPreset.GENERAL -> null
                        },
                        personalConversation = !publicDiscussion,
                        personalMemory = if (!publicDiscussion && personalUserTurn)
                            DotPersonalMemoryInput(user.id, user.text) else null,
                        attachments = attachments,
                        onSession = { nativeSessionId = it; store.bindBackendConversation(roomId, it) },
                        onTeamRoot = { store.bindTeamRoot(roomId, it) },
                        onReplyObserved = { text ->
                            if (text.isNotBlank()) {
                                if (TeamDotGroupProtocol.sanitizeStreamingText(text).isNotBlank()) {
                                    synchronized(publicationLock) { observeNativeReply() }
                                }
                            }
                        },
                        onExecution = if (config.dotWorkProfile == DotWorkProfile.WORK) { state ->
                            synchronized(publicationLock) {
                                latestTools = state.tools
                                // New native tool records are evidence of this turn, not a queued send.
                                if (state.tools.isNotEmpty()) observeNativeReply()
                                if (!bubbleInserted && (state.tools.isNotEmpty() || state.requests.isNotEmpty())) {
                                    setMemberReading(member.memberId, false)
                                    store.upsertMessage(roomId, streamingBubble, persist = false)
                                    bubbleInserted = true
                                }
                                publishExecution(streamingBubble.id, GroupExecutionPublication(roomId, member, state))
                            }
                        } else null,
                    )
                    }
                }
                (if (config.dotWorkProfile == DotWorkProfile.PURE_CHAT) {
                    withTimeoutOrNull(MEMBER_TURN_TIMEOUT_MS) { runNative() }
                } else runNative()) ?: DotGroupTurnResult.Failed(null, "Reply timed out after 120s")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("DotGroupChat", "Member turn failed", e)
                DotGroupTurnResult.Failed(null, e.message ?: "Unexpected error while calling ${member.displayName}")
            }
            currentCoroutineContext().ensureActive()
            nativeSessionId = result.sessionId ?: nativeSessionId
            attemptState = when (result) {
                is DotGroupTurnResult.Completed -> "completed"
                // These adapters can report an unconfirmed transport loss as Failed or Aborted.
                // Do not replay any turn that had a native session before the missing receipt.
                is DotGroupTurnResult.Aborted -> if (nativeSessionId == null) "cancelled" else "unknown"
                is DotGroupTurnResult.Failed -> if (nativeSessionId == null) "failed" else "unknown"
            }
            val confirmed = claim.settle(attempt, attemptState, nativeSessionId)
            nativeReceiptSettled = confirmed != null
            if (result is DotGroupTurnResult.Completed && confirmed != "completed") {
                result = DotGroupTurnResult.Failed(nativeSessionId, "The native member completion could not be confirmed")
            }
            when (result) {
                is DotGroupTurnResult.Completed -> {
                    // Native terminal receipt also proves delivery, even if no visible text.
                    observedReply = true
                    val cleaned = stripSelfPrefix(result.text, member.displayName)
                    if (policy == GroupRoutingPolicy.AUTONOMOUS || allowSilentPass) {
                        val parsed = TeamDotGroupProtocol.parseFinalReply(
                            raw = cleaned,
                            allowSilentPass = allowSilentPass,
                            transcriptRefs = groupContext.transcriptRefs,
                            suppressFiller = policy == GroupRoutingPolicy.AUTONOMOUS,
                        )
                        val repeatsPublishedText = policy == GroupRoutingPolicy.AUTONOMOUS && publicDiscussion && allowSilentPass &&
                            parsed.visibleText in groupContext.publishedTexts
                        if ((parsed.silent || repeatsPublishedText) && latestTools.isEmpty()) {
                            if (bubbleInserted) {
                                store.removeMessage(roomId, streamingBubble.id, persist = true)
                            }
                            settleReceipt(GroupReadStatus.PASSED)
                            return Reply("", stop = publicDiscussion && parsed.stopRelay, silent = true)
                        }
                        if (parsed.visibleText.isBlank() && latestTools.isEmpty()) {
                            finish(GroupBubbleStatus.FAILED, reason = context.getString(R.string.team_dot_group_member_unavailable))
                            return null
                        }
                        finish(
                            status = GroupBubbleStatus.COMPLETED,
                            text = parsed.visibleText,
                            replyTo = parsed.replyTo,
                        )
                        settleReceipt(if (parsed.visibleText.isBlank()) GroupReadStatus.READ else GroupReadStatus.SPOKE)
                        return Reply(parsed.visibleText, stop = parsed.stopRelay, silent = false)
                    }
                    val stop = stopMarker.containsMatchIn(cleaned)
                    val text = cleaned.replace(stopMarker, "").trim()
                    if (text.isBlank() && !stop && latestTools.isEmpty()) {
                        finish(GroupBubbleStatus.FAILED, reason = "Model returned an empty reply")
                    } else {
                        finish(GroupBubbleStatus.COMPLETED, text)
                        settleReceipt(GroupReadStatus.SPOKE)
                        return Reply(text, stop)
                    }
                }
                is DotGroupTurnResult.Aborted -> {
                    if (allowSilentPass && latestTools.isEmpty()) {
                        if (bubbleInserted) store.removeMessage(roomId, streamingBubble.id, persist = true)
                    } else {
                        finish(GroupBubbleStatus.ABORTED)
                    }
                }
                is DotGroupTurnResult.Failed -> {
                    finish(GroupBubbleStatus.FAILED, reason = result.reason)
                }
            }
            return null
        } catch (e: CancellationException) {
            if (bubbleInserted) {
                if (allowSilentPass && latestTools.isEmpty()) {
                    store.removeMessage(roomId, streamingBubble.id, persist = true)
                } else {
                    finish(GroupBubbleStatus.ABORTED)
                }
            }
            throw e
        } finally {
            if (!nativeReceiptSettled) withContext(NonCancellable) { claim.settle(attempt, attemptState, nativeSessionId) }
            synchronized(publicationLock) {
                if (!receiptSettled) markMemberReceipt(user.id, member.memberId,
                    if (observedReply) GroupReadStatus.READ else priorReceipt)
            }
            clearExecution(streamingBubble.id)
            setMemberReading(member.memberId, false)
        }
    }

    companion object {
        // One Android UI process can host multiple controllers; only a single claim runner may
        // recover that process's previous claim after it has stopped.
        private val processDispatch = Mutex()
        private const val MEMBER_TURN_TIMEOUT_MS = 120_000L

        private val stopMarker = Regex("\\s*\\[(PASS|DONE)\\][.。!！]*\\s*$", RegexOption.IGNORE_CASE)

        private val selfPrefixRegexLock = Any()
        private val selfPrefixRegexCache = object : LinkedHashMap<String, Regex>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex>?): Boolean = size > 64
        }

        private fun selfPrefixRegex(displayName: String): Regex = synchronized(selfPrefixRegexLock) {
            selfPrefixRegexCache[displayName] ?: Regex(
                "^\\[?${Regex.escape(displayName)}\\]?\\s*[:：]\\s*",
                RegexOption.IGNORE_CASE,
            ).also { selfPrefixRegexCache[displayName] = it }
        }

        private fun stripSelfPrefix(raw: String, displayName: String): String {
            val trimmed = raw.trim()
            if (displayName.isBlank() || trimmed.isBlank()) return trimmed
            return trimmed.replaceFirst(selfPrefixRegex(displayName), "").trim()
        }
    }
}
