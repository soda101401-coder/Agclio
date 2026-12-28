package com.agclio.ui.team

import com.agclio.data.agent.team.DotGroupTurnResult
import com.agclio.data.agent.team.DotGroupExecutionUpdate
import com.agclio.data.session.ToolRecord
import com.agclio.data.agent.team.NativeTeamRuntime
import com.agclio.domain.model.ChatAttachment
import com.agclio.data.agent.team.DotPersonalMemoryInput
import com.agclio.core.resources.R
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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

    private val dispatch = Mutex()
    private val stateLock = Any()
    private var turn: Job? = null
    private var runningRoom: String? = null
    private data class UserWave(
        val user: TeamDotThreadItem.UserBubble,
        val config: TeamDotConfig,
        val members: List<GroupMemberConfig>,
        val attachments: List<ChatAttachment> = emptyList(),
    )

    private val pendingWaves = ArrayDeque<UserWave>()

    fun submit(
        roomId: String,
        user: TeamDotThreadItem.UserBubble,
        config: TeamDotConfig,
        members: List<GroupMemberConfig>,
        attachments: List<ChatAttachment> = emptyList(),
    ) {
        store.appendMessage(roomId, user)
        val wave = UserWave(user, config, members, attachments)
        val job = synchronized(stateLock) {
            if (runningRoom == roomId && turn != null) {
                pendingWaves.addLast(wave)
                return
            }
            turn?.cancel()
            pendingWaves.clear()
            runningRoom = roomId
            _running.value = true
            scope.launch(start = CoroutineStart.LAZY) {
                val self = currentCoroutineContext()[Job]
                try {
                    dispatch.withLock {
                        var current: UserWave? = wave
                        while (current != null) {
                            runSingleUserWave(roomId, current.user, current.config, current.members, current.attachments)
                            current = synchronized(stateLock) {
                                if (turn !== self) null
                                else pendingWaves.removeFirstOrNull().also {
                                    if (it == null) finishRunLocked()
                                }
                            }
                        }
                    }
                } finally {
                    synchronized(stateLock) {
                        if (turn === self) finishRunLocked()
                    }
                }
            }.also { turn = it }
        }
        job.start()
    }

    private fun finishRunLocked() {
        turn = null
        runningRoom = null
        pendingWaves.clear()
        _running.value = false
        _readingMemberIds.value = emptySet()
    }

    private fun hasInterjection(roomId: String): Boolean = synchronized(stateLock) {
        runningRoom == roomId && pendingWaves.isNotEmpty()
    }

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
            store.appendMessage(roomId, TeamDotThreadItem.SystemNotice(
                id = "group-routing-${UUID.randomUUID()}",
                timestampMs = System.currentTimeMillis(),
                text = context.getString(R.string.team_dot_status_offline),
            ))
            return
        }
        when (plan.shape) {
            RustGroupChatRouting.Shape.PARALLEL -> runMembersParallel(
                roomId, user, plan.targets, members, config, policy, attachments,
                publicDiscussion = plan.publicDiscussion,
            )
            RustGroupChatRouting.Shape.SEQUENTIAL -> {
                for (member in plan.targets) {
                    currentCoroutineContext().ensureActive()
                    runMember(roomId, user, member, members, config, policy, attachments, publicDiscussion = plan.publicDiscussion)
                    if (hasInterjection(roomId)) return
                }
            }
            RustGroupChatRouting.Shape.RELAY -> {
                var speaker = plan.targets.firstOrNull() ?: return
                repeat(plan.maxRounds) { round ->
                    currentCoroutineContext().ensureActive()
                    val reply = runMember(roomId, user, speaker, members, config, policy, attachments, publicDiscussion = plan.publicDiscussion) ?: return
                    if (reply.stop || hasInterjection(roomId) || round + 1 >= plan.maxRounds) return
                    val next = routing.relay(reply.text, speaker.memberId)?.targets?.firstOrNull() ?: return
                    if (hasInterjection(roomId)) return
                    speaker = next
                }
            }
            RustGroupChatRouting.Shape.AUTONOMOUS -> {
                val primary = plan.targets.firstOrNull() ?: return
                val reply = runMember(
                    roomId, user, primary, members, config, policy, attachments,
                    allowSilentPass = plan.allowSilentPass,
                    isTaskOwner = plan.taskTargeted,
                    publicDiscussion = plan.publicDiscussion,
                )
                if (hasInterjection(roomId) || reply?.stop == true) return
                if (reply == null && !plan.continueOnSilence) return
                val peers = routing.peers(
                    reply?.text.orEmpty(), primary.memberId, plan.taskTargeted, config.autonomousChatPace,
                )?.targets ?: return
                runMembersParallel(
                    roomId, user, peers, members, config, policy,
                    allowSilentPass = true,
                    publicDiscussion = plan.publicDiscussion,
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
    ): List<Pair<GroupMemberConfig, Reply?>> {
        if (targets.isEmpty() || hasInterjection(roomId)) return emptyList()
        if (targets.size == 1) {
            val single = targets.first()
            return listOf(
                single to runMember(
                    roomId = roomId,
                    user = user,
                    member = single,
                    members = members,
                    config = config,
                    policy = policy,
                    attachments = attachments,
                    allowSilentPass = allowSilentPass,
                    isTaskOwner = isTaskOwner,
                    publicDiscussion = publicDiscussion,
                )
            )
        }
        return coroutineScope {
            targets.map { member ->
                async {
                    member to runMember(
                        roomId = roomId,
                        user = user,
                        member = member,
                        members = members,
                        config = config,
                        policy = policy,
                        attachments = attachments,
                        allowSilentPass = allowSilentPass,
                        isTaskOwner = isTaskOwner,
                        publicDiscussion = publicDiscussion,
                        deferBubbleInsert = allowSilentPass,
                    )
                }
            }.awaitAll()
        }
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
        val job = synchronized(stateLock) {
            if (runningRoom == roomId && turn != null) return
            turn?.cancel()
            pendingWaves.clear()
            runningRoom = roomId
            _running.value = true
            scope.launch(start = CoroutineStart.LAZY) {
                val self = currentCoroutineContext()[Job]
                try {
                    dispatch.withLock {
                        runMember(
                            roomId = roomId,
                            user = syntheticUser,
                            member = member,
                            members = members,
                            config = loadGroupData(roomId, config),
                            policy = GroupRoutingPolicy.MENTION_ONLY,
                            personalUserTurn = false,
                        )
                    }
                } finally {
                    synchronized(stateLock) {
                        if (turn === self) finishRunLocked()
                    }
                }
            }.also { turn = it }
        }
        job.start()
    }

    fun pause(roomId: String? = null) {
        synchronized(stateLock) {
            if (roomId != null && runningRoom != roomId) return
            turn?.cancel()
            finishRunLocked()
        }
    }

    fun onMemberRemoved(roomId: String, memberId: String) {
        pause(roomId)
        runtime.dotGroup.closeMember(roomId, memberId)
    }

    fun onTopicReset(roomId: String) {
        pause(roomId)
        runtime.dotGroup.closeRoom(roomId)
    }

    fun dispose() = pause()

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
    ): Reply? {
        currentCoroutineContext().ensureActive()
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
        ) ?: run {
            if (!allowSilentPass) store.appendMessage(roomId, TeamDotThreadItem.SystemNotice(
                id = "group-context-${UUID.randomUUID()}",
                timestampMs = System.currentTimeMillis(),
                text = context.getString(R.string.team_dot_status_offline),
            ))
            return null
        }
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
            val result = try {
                val runNative: suspend () -> DotGroupTurnResult = {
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
                        personalConversation = !publicDiscussion,
                        personalMemory = if (!publicDiscussion && personalUserTurn)
                            DotPersonalMemoryInput(user.id, user.text) else null,
                        attachments = attachments,
                        onSession = { store.bindBackendConversation(roomId, it) },
                        onTeamRoot = { store.bindTeamRoot(roomId, it) },
                        onReplyObserved = { text ->
                            if (text.isNotBlank()) synchronized(publicationLock) { observeNativeReply() }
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
                                _executions.update { it + (streamingBubble.id to GroupExecutionPublication(roomId, member, state)) }
                            }
                        } else null,
                    )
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
            when (result) {
                is DotGroupTurnResult.Completed -> {
                    // Native terminal receipt also proves delivery, even if no visible text.
                    observedReply = true
                    val cleaned = stripSelfPrefix(result.text, member.displayName)
                    if (policy == GroupRoutingPolicy.AUTONOMOUS) {
                        val parsed = TeamDotGroupProtocol.parseFinalReply(
                            raw = cleaned,
                            allowSilentPass = allowSilentPass,
                            transcriptRefs = groupContext.transcriptRefs,
                        )
                        val repeatsPublishedText = publicDiscussion && allowSilentPass &&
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
                        settleReceipt(GroupReadStatus.SPOKE)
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
            synchronized(publicationLock) {
                if (!receiptSettled) markMemberReceipt(user.id, member.memberId,
                    if (observedReply) GroupReadStatus.READ else priorReceipt)
            }
            _executions.update { it - streamingBubble.id }
            setMemberReading(member.memberId, false)
        }
    }

    companion object {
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
