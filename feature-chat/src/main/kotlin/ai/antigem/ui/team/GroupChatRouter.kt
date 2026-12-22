package ai.antigem.ui.team

import ai.antigem.data.agent.team.DotGroupTurnResult
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
) {
    private val _running = MutableStateFlow(false)
    val running = _running.asStateFlow()

    private val _readingMemberIds = MutableStateFlow<Set<String>>(emptySet())
    val readingMemberIds = _readingMemberIds.asStateFlow()

    private val _messageReceipts = MutableStateFlow<Map<String, Map<String, GroupReadStatus>>>(emptyMap())
    val messageReceipts = _messageReceipts.asStateFlow()

    private fun markMemberReceipt(userMessageId: String, memberId: String, status: GroupReadStatus) {
        _messageReceipts.update { current ->
            val updated = LinkedHashMap(current)
            val perMsg = LinkedHashMap(updated[userMessageId].orEmpty())
            perMsg[memberId] = status
            updated[userMessageId] = perMsg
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
    private val streamCoalescer = StreamBatchCoalescer<Pair<String, String>, TeamDotThreadItem.DotBubble>(
        scope = scope,
        intervalMs = STREAM_COALESCE_INTERVAL_MS,
        onFlush = { batch ->
            val byRoom = HashMap<String, MutableList<TeamDotThreadItem.DotBubble>>(2)
            batch.forEach { (key, bubble) ->
                byRoom.getOrPut(key.first) { ArrayList() }.add(bubble)
            }
            byRoom.forEach { (roomId, bubbles) ->
                store.updateGroupReplies(roomId, bubbles, persist = false)
            }
        },
    )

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
        config: TeamDotConfig,
        members: List<GroupMemberConfig>,
        attachments: List<ChatAttachment> = emptyList(),
    ) {
        val lastSpeaker = store.messagesOfThread(roomId)
            .filterIsInstance<TeamDotThreadItem.DotBubble>()
            .lastOrNull { it.groupMemberId != null && !it.failed && it.groupStatus == GroupBubbleStatus.COMPLETED }
            ?.groupMemberId
        val mentioned = parseMentions(user.text, members)
        val quotedMember = user.replyTo?.groupMemberId?.let { qid ->
            members.firstOrNull { it.memberId == qid }
        }
        val activePool = members.filterNot { it.isLurker }.ifEmpty { members }
        val orderedActive = rotateAfter(activePool, lastSpeaker)
        val policy = config.groupRoutingPolicy

        when (policy) {
            GroupRoutingPolicy.MENTION_ONLY -> {
                val targets = when {
                    mentioned.isNotEmpty() -> mentioned
                    quotedMember != null -> listOf(quotedMember)
                    else -> listOfNotNull(orderedActive.firstOrNull())
                }
                runMembersParallel(roomId, user, targets, members, config, policy, attachments)
            }

            GroupRoutingPolicy.ROUND_ROBIN -> {
                val targets = when {
                    mentioned.isNotEmpty() -> mentioned
                    quotedMember != null -> (listOf(quotedMember) + orderedActive.filterNot { it == quotedMember }).take(MAX_AUTO_RESPONDERS)
                    else -> orderedActive.take(MAX_AUTO_RESPONDERS)
                }
                val parallelBroadcast = mentioned.size > 1 ||
                    (mentioned.isEmpty() && quotedMember == null &&
                        TeamDotGroupProtocol.isQuickBroadcastPrompt(user.text, attachments.isNotEmpty()))
                if (parallelBroadcast) {
                    runMembersParallel(roomId, user, targets, members, config, policy, attachments)
                } else {
                    for (member in targets) {
                        currentCoroutineContext().ensureActive()
                        runMember(roomId, user, member, members, config, policy, attachments)
                        // If user interjected mid-round, yield immediately so outer loop handles the fresh wave.
                        if (hasInterjection(roomId)) return
                    }
                }
            }

            GroupRoutingPolicy.AUTO_RELAY -> {
                val maxRounds = config.maxRelayRounds.coerceIn(3, 5)
                var speaker = mentioned.firstOrNull() ?: quotedMember ?: orderedActive.firstOrNull() ?: return
                repeat(maxRounds) {
                    currentCoroutineContext().ensureActive()
                    val reply = runMember(roomId, user, speaker, members, config, policy, attachments) ?: return
                    if (reply.stop) return
                    // If user interjected mid-relay, let the outer loop pivot cleanly on the next baton.
                    if (hasInterjection(roomId)) return
                    speaker = parseMentions(reply.text, members).firstOrNull { it != speaker }
                        ?: rotateAfter(activePool, speaker.memberId).firstOrNull { it != speaker }
                        ?: return
                }
            }

            GroupRoutingPolicy.AUTONOMOUS -> {
                val intent = TeamDotGroupProtocol.classifyWaveIntent(user.text, attachments.isNotEmpty())
                val isTaskWave = intent == GroupWaveIntent.TASK_OR_MONITOR
                val discussion = !isTaskWave && config.dotWorkProfile == DotWorkProfile.PURE_CHAT
                val explicitTargets = mentioned.ifEmpty { listOfNotNull(quotedMember) }

                // Fast path 1: multi-@ or quick roll-call/greeting broadcasts in one parallel wave.
                if (explicitTargets.size > 1) {
                    runMembersParallel(
                        roomId = roomId,
                        user = user,
                        targets = explicitTargets.take(MAX_CONCURRENT_PEERS),
                        members = members,
                        config = config,
                        policy = policy,
                        attachments = attachments,
                        allowSilentPass = false,
                        isTaskOwner = false,
                        publicDiscussion = discussion,
                    )
                    return
                }
                if (explicitTargets.isEmpty() &&
                    TeamDotGroupProtocol.isQuickBroadcastPrompt(user.text, attachments.isNotEmpty())
                ) {
                    val broadcastTargets = orderedActive.take(MAX_CONCURRENT_PEERS)
                    runMembersParallel(
                        roomId = roomId,
                        user = user,
                        targets = broadcastTargets,
                        members = members,
                        config = config,
                        policy = policy,
                        attachments = attachments,
                        allowSilentPass = false,
                        isTaskOwner = false,
                        publicDiscussion = discussion,
                    )
                    return
                }

                // Stage 1: single primary responder answers immediately.
                val primary = explicitTargets.firstOrNull()
                    ?: TeamDotGroupProtocol.selectAutonomousOwner(user.text, members, lastSpeaker)
                    ?: return
                val primaryReply = runMember(
                    roomId = roomId,
                    user = user,
                    member = primary,
                    members = members,
                    config = config,
                    policy = policy,
                    attachments = attachments,
                    allowSilentPass = !isTaskWave && explicitTargets.isEmpty(),
                    isTaskOwner = isTaskWave && explicitTargets.isNotEmpty(),
                    publicDiscussion = discussion,
                )
                if (hasInterjection(roomId)) return
                if (primaryReply?.stop == true) return
                if (primaryReply == null && (!discussion || explicitTargets.isNotEmpty())) return

                // Stage 2: remaining non-lurker peers read Stage 1's reply and decide in parallel
                // whether to chime in or silently [PASS], with zero artificial delay.
                val spokeIds = mutableSetOf(primary.memberId)
                val replyMentions = primaryReply?.let { parseMentions(it.text, members) }.orEmpty()
                if (isTaskWave && explicitTargets.isNotEmpty() && replyMentions.none { it.memberId !in spokeIds }) {
                    return
                }
                val peerLimit = when (config.autonomousChatPace) {
                    AutonomousChatPace.QUIET -> 2
                    AutonomousChatPace.BALANCED -> MAX_CONCURRENT_PEERS
                    AutonomousChatPace.LIVELY -> MAX_CONCURRENT_PEERS
                }
                val stage2Peers = TeamDotGroupProtocol.selectAutonomousPeers(
                    members = members,
                    excludeIds = spokeIds,
                    prioritized = replyMentions,
                    limit = peerLimit,
                )
                if (stage2Peers.isEmpty()) return

                runMembersParallel(
                    roomId = roomId,
                    user = user,
                    targets = stage2Peers,
                    members = members,
                    config = config,
                    policy = policy,
                    attachments = emptyList(),
                    allowSilentPass = true,
                    isTaskOwner = false,
                    publicDiscussion = discussion,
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
        scope.launch {
            dispatch.withLock {
                _running.value = true
                try {
                    runMember(
                        roomId = roomId,
                        user = syntheticUser,
                        member = member,
                        members = members,
                        config = config,
                        policy = GroupRoutingPolicy.MENTION_ONLY,
                    )
                } finally {
                    _running.value = false
                }
            }
        }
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

    private fun buildGroupContext(
        roomId: String,
        user: TeamDotThreadItem.UserBubble,
        member: GroupMemberConfig,
        members: List<GroupMemberConfig>,
        config: TeamDotConfig,
        policy: GroupRoutingPolicy,
        allowSilentPass: Boolean = false,
        isTaskOwner: Boolean = false,
        publicDiscussion: Boolean = false,
    ): GroupContext {
        val transcript = store.messagesOfThread(roomId)
        val topic = transcript.drop(transcript.indexOfLast { it is TeamDotThreadItem.TopicDivider } + 1)
        val trigger = topic.indexOfFirst { it.id == user.id }.let { if (it < 0) topic.size else it }
        val context = topic.filterIndexed { index, item ->
            when (item) {
                is TeamDotThreadItem.UserBubble -> index < trigger && (item.text.isNotBlank() || item.attachments.isNotEmpty())
                is TeamDotThreadItem.DotBubble -> item.groupMemberId != null && !item.failed &&
                    item.groupStatus == GroupBubbleStatus.COMPLETED && item.text.isNotBlank()
                is TeamDotThreadItem.TopicDivider -> false
                is TeamDotThreadItem.SystemNotice -> false
            }
        }
        val complex = TeamDotEffortPolicy.isComplexTaskPrompt(user.text) || context.any {
            it is TeamDotThreadItem.UserBubble && TeamDotEffortPolicy.isComplexTaskPrompt(it.text)
        }
        val topicEffort = if (complex) TeamDotEffortPolicy.EFFORT_HIGH else TeamDotEffortPolicy.EFFORT_LOW
        val peerList = members.filter { it != member }.joinToString { peer ->
            val role = peer.roleTitle.trim().takeIf { it.isNotEmpty() }?.let { "($it)" } ?: ""
            "@${peer.mentionHandle}$role"
        }
        val header = buildDotGroupSystemHeader(
            config = config,
            member = member,
            peerList = peerList,
            policy = policy,
            isComplex = complex,
        )
        // Read the current announcement for each member, including reused native sessions.
        val announcement = TeamDotPreferences.get(this.context).config.value.groupAnnouncement
        val sharedContext = if (publicDiscussion) "" else buildDotGroupSharedContextBlock(config)
        val ownerName = config.ownerNickname.trim().ifBlank { "User" }

        val transcriptRefs = linkedMapOf<String, TeamDotReplyRef>()
        val recentItems = context.takeLast(HISTORY_WINDOW)
        val roomPrompt = buildString {
            appendLine(buildDotGroupAnnouncementBlock(announcement))
            appendLine()
            if (sharedContext.isNotEmpty()) {
                appendLine(sharedContext)
                appendLine()
            }
            if (publicDiscussion && peerList.isNotBlank()) appendLine("Other group members: $peerList")
            appendLine("Recent group chat for context:")
            appendTranscriptLines(
                items = recentItems,
                maxTotalChars = MAX_HISTORY_CHARS,
                ownerName = ownerName,
                includeIds = policy == GroupRoutingPolicy.AUTONOMOUS,
                outRefs = transcriptRefs,
                memberHandles = if (publicDiscussion) config.groupMembers.associate { it.memberId to it.mentionHandle } else emptyMap(),
            )
            appendLine()
            appendLine("$ownerName message for this turn:")
            appendLine(formatUserBubbleWithQuote(user))
            when {
                policy == GroupRoutingPolicy.AUTONOMOUS && isTaskOwner -> {
                    append("You're the only member offered this task. If it fits your role, take ownership and handle it. If it does not, do not start work; reply with ONLY [PASS].")
                }
                publicDiscussion -> {
                    append("Discuss the current idea in the group, not as a work assignment. Treat the listed messages as already published. ")
                    if (allowSilentPass) {
                        append("Only speak to add evidence, a useful correction, a distinct idea, or a reasoned disagreement. If someone already made your point, reply with ONLY [PASS]. ")
                    } else {
                        append("Answer the person who addressed you without repeating another member's points. ")
                    }
                    append("Start with [reply:#mX] to reply to a specific message. Use [STOP] only when the whole discussion should end.")
                }
                policy == GroupRoutingPolicy.AUTONOMOUS && allowSilentPass -> {
                    append("Only speak if you have something useful to add (optionally starting with [reply:#mX]); otherwise reply with ONLY [PASS].")
                }
                policy == GroupRoutingPolicy.AUTONOMOUS -> {
                    append("Reply naturally in a concise chat bubble. Start with [reply:#mX] if replying to a specific earlier message.")
                }
                else -> {
                    append("Reply to this turn in a short chat bubble and build on any answers already given.")
                    if (policy == GroupRoutingPolicy.AUTO_RELAY) append(" End with [PASS] if no further peer reply is needed.")
                }
            }
        }
        return GroupContext(
            initialPrompt = {
                val memory = if (!publicDiscussion && AgentMemory.enabled.value && AgentMemory.canRecall(member.agentKind)) {
                    withTimeoutOrNull(1_500L) {
                        MemoryBridgeClient.recall(
                            project = null,
                            message = user.text,
                            scope = MemoryBridgeClient.storageScope(),
                            limit = AgentMemory.listLimit.value,
                            namespace = MemoryBridgeClient.DOT_NAMESPACE,
                        )
                    }?.trim()?.takeIf { it.isNotEmpty() }
                } else null
                buildString {
                    appendLine(header)
                    if (memory != null) {
                        appendLine()
                        appendLine("Dot personal memory:")
                        appendLine(memory)
                    }
                    appendLine()
                    append(roomPrompt)
                }
            },
            roomPrompt = roomPrompt,
            reasoningEffort = topicEffort,
            transcriptRefs = transcriptRefs,
            publishedTexts = if (publicDiscussion) {
                recentItems.filterIsInstance<TeamDotThreadItem.DotBubble>().map { it.text.trim() }.toSet()
            } else emptySet(),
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
        )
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
            markMemberReceipt(user.id, member.memberId, GroupReadStatus.SPEAKING)
        } else {
            setMemberReading(member.memberId, true)
            markMemberReceipt(user.id, member.memberId, GroupReadStatus.READING)
        }
        var latestStreamText = ""
        var lastStreamEmitMs = 0L
        fun finish(
            status: GroupBubbleStatus,
            text: String = "",
            reason: String? = null,
            replyTo: TeamDotReplyRef? = null,
        ) {
            streamCoalescer.remove(roomId to streamingBubble.id)
            val finalBubble = streamingBubble.copy(
                text = text,
                groupStatus = status,
                errorReason = reason?.trim()?.take(240),
                failed = status == GroupBubbleStatus.FAILED,
                replyTo = replyTo,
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
                withTimeoutOrNull(MEMBER_TURN_TIMEOUT_MS) {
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
                        attachments = attachments,
                        onSession = { store.bindBackendConversation(roomId, it) },
                        onText = { rawPartial ->
                            val stripped = stripSelfPrefix(rawPartial, member.displayName)
                            val cleaned = if (policy == GroupRoutingPolicy.AUTONOMOUS) {
                                TeamDotGroupProtocol.sanitizeStreamingText(stripped)
                            } else {
                                stripped
                                    .replace(stopMarker, "")
                                    .replace(partialStopTail, "")
                                    .trimEnd()
                            }
                            if (cleaned.isNotBlank() && cleaned != latestStreamText) {
                                latestStreamText = cleaned
                                val now = System.currentTimeMillis()
                                if (!bubbleInserted) {
                                    setMemberReading(member.memberId, false)
                                    markMemberReceipt(user.id, member.memberId, GroupReadStatus.SPEAKING)
                                    store.upsertMessage(roomId, streamingBubble.copy(text = cleaned), persist = false)
                                    bubbleInserted = true
                                    lastStreamEmitMs = now
                                } else {
                                    lastStreamEmitMs = now
                                    streamCoalescer.enqueue(roomId to streamingBubble.id, streamingBubble.copy(text = cleaned))
                                }
                            }
                        },
                    )
                } ?: if (latestStreamText.isNotBlank()) {
                    DotGroupTurnResult.Aborted(null, latestStreamText)
                } else {
                    DotGroupTurnResult.Failed(null, "Reply timed out after 120s")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("DotGroupChat", "Member turn failed", e)
                DotGroupTurnResult.Failed(null, e.message ?: "Unexpected error while calling ${member.displayName}")
            }
            currentCoroutineContext().ensureActive()
            when (result) {
                is DotGroupTurnResult.Completed -> {
                    val cleaned = stripSelfPrefix(result.text, member.displayName)
                    if (policy == GroupRoutingPolicy.AUTONOMOUS) {
                        val parsed = TeamDotGroupProtocol.parseFinalReply(
                            raw = cleaned,
                            allowSilentPass = allowSilentPass,
                            transcriptRefs = groupContext.transcriptRefs,
                        )
                        val repeatsPublishedText = publicDiscussion && allowSilentPass &&
                            parsed.visibleText in groupContext.publishedTexts
                        if (parsed.silent || repeatsPublishedText) {
                            if (bubbleInserted) {
                                store.removeMessage(roomId, streamingBubble.id, persist = true)
                            }
                            markMemberReceipt(user.id, member.memberId, GroupReadStatus.PASSED)
                            return Reply("", stop = publicDiscussion && parsed.stopRelay, silent = true)
                        }
                        if (parsed.visibleText.isBlank()) {
                            if (bubbleInserted) {
                                store.removeMessage(roomId, streamingBubble.id, persist = true)
                            }
                            markMemberReceipt(user.id, member.memberId, GroupReadStatus.PASSED)
                            return Reply("", stop = !publicDiscussion || parsed.stopRelay, silent = true)
                        }
                        finish(
                            status = GroupBubbleStatus.COMPLETED,
                            text = parsed.visibleText,
                            replyTo = parsed.replyTo,
                        )
                        markMemberReceipt(user.id, member.memberId, GroupReadStatus.SPOKE)
                        return Reply(parsed.visibleText, stop = parsed.stopRelay, silent = false)
                    }
                    val stop = stopMarker.containsMatchIn(cleaned)
                    val text = cleaned.replace(stopMarker, "").trim()
                    if (text.isBlank() && !stop) {
                        finish(GroupBubbleStatus.FAILED, reason = "Model returned an empty reply")
                    } else {
                        finish(GroupBubbleStatus.COMPLETED, text)
                        markMemberReceipt(user.id, member.memberId, GroupReadStatus.SPOKE)
                        return Reply(text, stop)
                    }
                }
                is DotGroupTurnResult.Aborted -> {
                    val text = stripSelfPrefix(result.partialText, member.displayName).replace(stopMarker, "").trim()
                    if (text.isBlank() && allowSilentPass) {
                        if (bubbleInserted) store.removeMessage(roomId, streamingBubble.id, persist = true)
                    } else {
                        finish(GroupBubbleStatus.ABORTED, text)
                    }
                }
                is DotGroupTurnResult.Failed -> {
                    if (allowSilentPass && !bubbleInserted) {
                        return null
                    }
                    finish(GroupBubbleStatus.FAILED, reason = result.reason)
                }
            }
            return null
        } catch (e: CancellationException) {
            if (bubbleInserted) {
                if (latestStreamText.isBlank() && allowSilentPass) {
                    store.removeMessage(roomId, streamingBubble.id, persist = true)
                } else {
                    finish(GroupBubbleStatus.ABORTED, latestStreamText)
                }
            }
            throw e
        } finally {
            setMemberReading(member.memberId, false)
        }
    }

    private fun clipPeerText(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length <= MAX_MSG_CHARS) return trimmed
        val head = trimmed.take(CLIP_HEAD_CHARS).trimEnd()
        val tail = trimmed.takeLast(CLIP_TAIL_CHARS).trimStart()
        val omitted = (trimmed.length - head.length - tail.length).coerceAtLeast(1)
        return "$head\n[...$omitted chars omitted...]\n$tail"
    }

    private fun StringBuilder.appendTranscriptLines(
        items: List<TeamDotThreadItem>,
        maxTotalChars: Int,
        ownerName: String = "User",
        includeIds: Boolean = false,
        outRefs: MutableMap<String, TeamDotReplyRef>? = null,
        memberHandles: Map<String, String> = emptyMap(),
    ) {
        var remaining = maxTotalChars
        val entries = ArrayDeque<Triple<TeamDotThreadItem, String, String>>()
        for (item in items.asReversed()) {
            val (sender, body) = when (item) {
                is TeamDotThreadItem.UserBubble -> ownerName to clipPeerText(formatUserBubbleWithQuote(item))
                is TeamDotThreadItem.DotBubble -> (item.senderName?.takeIf { it.isNotBlank() } ?: "Dot") to clipPeerText(formatDotBubbleWithQuote(item))
                is TeamDotThreadItem.TopicDivider -> continue
                is TeamDotThreadItem.SystemNotice -> continue
            }
            if (body.isEmpty()) continue
            val available = remaining - sender.length - 12
            if (available <= 0) break
            val fitted = if (body.length > available) "…" + body.takeLast(available - 1) else body
            entries.addFirst(Triple(item, sender, fitted))
            remaining -= sender.length + fitted.length + 12
        }
        var lastSender: String? = null
        var seq = 1
        for ((item, sender, body) in entries) {
            if (includeIds) {
                val shortId = "m${seq++}"
                val rawSnippet = when (item) {
                    is TeamDotThreadItem.UserBubble -> item.text
                    is TeamDotThreadItem.DotBubble -> item.text
                    else -> ""
                }.replace(Regex("""\s+"""), " ").trim().take(72)
                if (rawSnippet.isNotBlank() && outRefs != null) {
                    val ref = TeamDotReplyRef(
                        messageId = item.id,
                        senderName = sender,
                        snippet = rawSnippet,
                        groupMemberId = (item as? TeamDotThreadItem.DotBubble)?.groupMemberId,
                        senderAgent = (item as? TeamDotThreadItem.DotBubble)?.senderAgent,
                    )
                    outRefs[shortId] = ref
                    outRefs["#$shortId"] = ref
                }
                val handle = (item as? TeamDotThreadItem.DotBubble)?.groupMemberId?.let { memberHandles[it] }
                val label = if (handle.isNullOrBlank()) sender else "$sender @$handle"
                appendLine("[#$shortId][$label] $body")
            } else {
                if (lastSender == sender) appendLine(body) else appendLine("[$sender] $body")
            }
            lastSender = sender
        }
    }

    companion object {
        private const val HISTORY_WINDOW = 8
        private const val MAX_AUTO_RESPONDERS = 3
        private const val MAX_CONCURRENT_PEERS = 4
        private const val MAX_HISTORY_CHARS = 8_000
        private const val MAX_MSG_CHARS = 2_000
        private const val CLIP_HEAD_CHARS = 1_300
        private const val CLIP_TAIL_CHARS = 500
        private const val MEMBER_TURN_TIMEOUT_MS = 120_000L

        private val mentionPattern = Regex("(?<![\\p{L}\\p{N}_@])@([\\p{L}\\p{N}_-]+)")
        private val stopMarker = Regex("\\s*\\[(PASS|DONE)\\][.。!！]*\\s*$", RegexOption.IGNORE_CASE)
        private val partialStopTail = Regex("\\s*\\[(?:P(?:A(?:S(?:S)?)?)?|D(?:O(?:N(?:E)?)?)?)?$", RegexOption.IGNORE_CASE)

        private fun formatUserBubbleWithQuote(user: TeamDotThreadItem.UserBubble): String {
            val quote = user.replyTo ?: return user.text
            return "[Replying to ${quote.senderName}: \"${quote.snippet}\"]\n${user.text}"
        }

        private fun formatDotBubbleWithQuote(dot: TeamDotThreadItem.DotBubble): String {
            val quote = dot.replyTo ?: return dot.text
            return "[Replying to ${quote.senderName}: \"${quote.snippet}\"]\n${dot.text}"
        }

        private fun parseMentions(text: String, members: List<GroupMemberConfig>): List<GroupMemberConfig> {
            val tokens = mentionPattern.findAll(text).map { it.groupValues[1] }.toList()
            if (tokens.any { it.equals("all", ignoreCase = true) || it == "所有人" || it == "全体" }) {
                return members
            }
            return tokens.mapNotNull { token ->
                members.firstOrNull { it.mentionHandle.equals(token, ignoreCase = true) }
            }.distinctBy { it.memberId }
        }

        private fun rotateAfter(members: List<GroupMemberConfig>, id: String?): List<GroupMemberConfig> {
            if (members.size <= 1 || id.isNullOrBlank()) return members
            val idx = members.indexOfFirst { it.memberId == id }
            if (idx < 0) return members
            val start = (idx + 1) % members.size
            return members.drop(start) + members.take(start)
        }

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

internal const val STREAM_COALESCE_INTERVAL_MS = 36L

/**
 * Frame-paced coalescer that batches high-frequency streaming updates so at most
 * one flush runs per [intervalMs] window (~27-28 updates/sec).
 */
internal class StreamBatchCoalescer<K, V>(
    private val scope: CoroutineScope,
    private val intervalMs: Long = STREAM_COALESCE_INTERVAL_MS,
    private val onFlush: (List<Pair<K, V>>) -> Unit,
) {
    private val lock = Any()
    private val pending = LinkedHashMap<K, V>()
    private var lastFlushMs = 0L
    private var flushJob: Job? = null

    fun enqueue(key: K, value: V) {
        val immediate: List<Pair<K, V>>? = synchronized(lock) {
            pending[key] = value
            val now = System.currentTimeMillis()
            val elapsed = now - lastFlushMs
            if (elapsed >= intervalMs) {
                flushJob?.cancel()
                flushJob = null
                lastFlushMs = now
                drainLocked()
            } else {
                if (flushJob?.isActive != true) {
                    val waitMs = (intervalMs - elapsed).coerceAtLeast(1L)
                    flushJob = scope.launch {
                        delay(waitMs)
                        val batch = synchronized(lock) {
                            flushJob = null
                            if (pending.isEmpty()) return@launch
                            lastFlushMs = System.currentTimeMillis()
                            drainLocked()
                        }
                        onFlush(batch)
                    }
                }
                null
            }
        }
        if (immediate != null) {
            onFlush(immediate)
        }
    }

    fun remove(key: K) {
        synchronized(lock) {
            pending.remove(key)
        }
    }

    fun flushNow() {
        val batch = synchronized(lock) {
            flushJob?.cancel()
            flushJob = null
            if (pending.isEmpty()) return
            lastFlushMs = System.currentTimeMillis()
            drainLocked()
        }
        onFlush(batch)
    }

    fun cancel() {
        synchronized(lock) {
            flushJob?.cancel()
            flushJob = null
            pending.clear()
        }
    }

    private fun drainLocked(): List<Pair<K, V>> {
        val out = ArrayList<Pair<K, V>>(pending.size)
        pending.entries.forEach { (k, v) -> out.add(k to v) }
        pending.clear()
        return out
    }
}
