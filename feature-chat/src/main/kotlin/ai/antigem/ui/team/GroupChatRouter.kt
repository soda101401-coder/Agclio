package ai.antigem.ui.team

import ai.antigem.data.agent.team.DotGroupTurnResult
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.local.TeamControlEvent
import ai.antigem.data.local.TeamControlRoomClient
import ai.antigem.data.local.TeamControlRoomConfig
import ai.antigem.data.local.TeamControlRoomMessage
import ai.antigem.data.local.TeamControlRoomMessageStatus
import ai.antigem.data.local.TeamControlRoomMode
import ai.antigem.data.local.TeamControlRoutingPolicy
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end group chat router backed by Rust `team-control-v1` rooms (`rooms.rs`)
 * and persistent `(roomId, memberId)` native sessions in [NativeTeamRuntime].
 *
 * Design patterns:
 * - Claude Code Agent Teams: persistent per-member sessions + cursor-based incremental unread delivery
 *   (`getCursor` -> `listMessages(afterSeq)` -> `message(delta)` -> `advanceCursor`).
 * - AutoGen v0.4: explicit `@mention` priority, hard round cap + `[PASS]`/`[DONE]` stop signal,
 *   mode-aware concurrency (`MENTION_ONLY` parallel fan-out; `ROUND_ROBIN` / `AUTO_RELAY` serial baton).
 * - LangGraph / SillyTavern: explicit message lifecycle (`STREAMING` -> `COMPLETED` / `ABORTED` / `FAILED`),
 *   graceful mid-relay user interjection without killing the active baton, and instant hard stop on Pause.
 */
internal class GroupChatRouter(
    private val context: Context,
    private val runtime: NativeTeamRuntime,
    private val store: TeamDotConversationStore,
    private val scope: CoroutineScope,
) {
    private val _running = MutableStateFlow(false)
    val running = _running.asStateFlow()

    private val dispatch = Mutex()
    private var turn: Job? = null
    @Volatile private var runningRoom: String? = null
    private val topicEffortByRoom = java.util.concurrent.ConcurrentHashMap<String, String>()

    private data class PendingInterjection(
        val roomId: String,
        val user: TeamDotThreadItem.UserBubble,
        val config: TeamDotConfig,
        val members: List<GroupMemberConfig>,
    )

    private val pendingInterjection = AtomicReference<PendingInterjection?>(null)

    fun submit(
        roomId: String,
        user: TeamDotThreadItem.UserBubble,
        config: TeamDotConfig,
        members: List<GroupMemberConfig>,
    ) {
        val mentioned = parseMentions(user.text, members)
        val quotedMember = user.replyTo?.groupMemberId?.let { qid ->
            members.firstOrNull { it.memberId == qid }
        }
        val effectiveMentionIds = if (mentioned.isNotEmpty()) {
            mentioned.map { it.memberId }
        } else {
            listOfNotNull(quotedMember?.memberId)
        }
        val wireContent = formatUserBubbleWithQuote(user)

        // Persist user message to Rust room immediately so seq advances even during an active relay.
        val postJob = scope.launch {
            mirror {
                TeamControlRoomClient.upsertConfig(
                    context,
                    TeamControlRoomConfig(
                        rootSessionId = roomId,
                        mode = TeamControlRoomMode.GROUP_CHAT,
                        routingPolicy = TeamControlRoutingPolicy.valueOf(config.groupRoutingPolicy.name),
                        maxAutoRounds = config.maxRelayRounds.coerceIn(3, 5),
                        paused = false,
                        memberIds = members.map { it.memberId },
                    ),
                )
            }
            val posted = mirrorResult {
                TeamControlRoomClient.postMessage(
                    context = context,
                    rootSessionId = roomId,
                    messageId = user.id,
                    senderId = USER_SENDER_ID,
                    senderName = "User",
                    agentKind = "",
                    modelId = "",
                    mentions = effectiveMentionIds,
                    content = wireContent,
                    roundIndex = 0,
                    status = TeamControlRoomMessageStatus.COMPLETED,
                )
            }
            val effectiveSeq = store.allocateSeq(roomId, posted?.seq ?: 0L)
            if (user.seq != effectiveSeq) {
                store.upsertMessage(roomId, user.copy(seq = effectiveSeq), persist = true)
            }
        }

        // Graceful mid-relay interjection: if the same room is already running a relay,
        // let the current baton finish cleanly and pick up this new user message on the very next baton.
        if (runningRoom == roomId && turn?.isActive == true) {
            pendingInterjection.set(PendingInterjection(roomId, user, config, members))
            return
        }

        // Different room or idle -> start fresh room run.
        turn?.cancel()
        pendingInterjection.set(null)
        runningRoom = roomId
        _running.value = true

        turn = scope.launch(start = CoroutineStart.LAZY) {
            try {
                postJob.join()
                dispatch.withLock {
                    var activeUser = user
                    var activeConfig = config
                    var activeMembers = members

                    while (true) {
                        currentCoroutineContext().ensureActive()
                        runSingleUserWave(roomId, activeUser, activeConfig, activeMembers)
                        val interjection = pendingInterjection.getAndSet(null)
                        if (interjection != null && interjection.roomId == roomId) {
                            activeUser = interjection.user
                            activeConfig = interjection.config
                            activeMembers = interjection.members
                            continue
                        }
                        break
                    }
                }
            } finally {
                if (turn === currentCoroutineContext()[Job]) {
                    runningRoom = null
                    _running.value = false
                }
            }
        }
        turn?.start()
    }

    private suspend fun runSingleUserWave(
        roomId: String,
        user: TeamDotThreadItem.UserBubble,
        config: TeamDotConfig,
        members: List<GroupMemberConfig>,
    ) {
        val lastSpeaker = store.messagesOfThread(roomId)
            .filterIsInstance<TeamDotThreadItem.DotBubble>()
            .lastOrNull {
                it.groupMemberId != null && !it.failed && it.groupStatus == GroupBubbleStatus.COMPLETED
            }?.groupMemberId
        val mentioned = parseMentions(user.text, members)
        val quotedMember = user.replyTo?.groupMemberId?.let { qid ->
            members.firstOrNull { it.memberId == qid }
        }
        val ordered = rotateAfter(members, lastSpeaker)
        val policy = config.groupRoutingPolicy

        when (policy) {
            GroupRoutingPolicy.MENTION_ONLY -> {
                val targets = when {
                    mentioned.isNotEmpty() -> mentioned
                    quotedMember != null -> listOf(quotedMember)
                    else -> listOf(members.first())
                }
                if (targets.size <= 1) {
                    targets.forEachIndexed { idx, member ->
                        runMember(roomId, member, members, config, policy, idx + 1)
                    }
                } else {
                    // Concurrent execution for multi-@mention: each member owns an isolated persistent session.
                    coroutineScope {
                        targets.mapIndexed { idx, member ->
                            async { runMember(roomId, member, members, config, policy, idx + 1) }
                        }.awaitAll()
                    }
                }
            }

            GroupRoutingPolicy.ROUND_ROBIN -> {
                val roundOrder = if (quotedMember != null) {
                    listOf(quotedMember) + ordered.filterNot { it == quotedMember }
                } else ordered
                for ((index, member) in roundOrder.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    runMember(roomId, member, members, config, policy, index + 1)
                    // If user interjected mid-round, yield immediately so outer loop handles the fresh wave.
                    if (pendingInterjection.get()?.roomId == roomId) return
                }
            }

            GroupRoutingPolicy.AUTO_RELAY -> {
                val maxRounds = config.maxRelayRounds.coerceIn(3, 5)
                var speaker = mentioned.firstOrNull() ?: quotedMember ?: ordered.first()
                for (round in 1..maxRounds) {
                    currentCoroutineContext().ensureActive()
                    val reply = runMember(roomId, speaker, members, config, policy, round) ?: return
                    if (reply.stop) return
                    // If user interjected mid-relay, let the outer loop pivot cleanly on the next baton.
                    if (pendingInterjection.get()?.roomId == roomId) return
                    speaker = parseMentions(reply.text, members).firstOrNull { it != speaker }
                        ?: rotateAfter(members, speaker.memberId).firstOrNull { it != speaker }
                        ?: return
                }
            }
        }
    }

    fun pause() {
        val roomId = runningRoom ?: return
        pendingInterjection.set(null)
        turn?.cancel()
        runtime.cancelDotGroupRoomActiveTurns(roomId)
        turn = scope.launch(start = CoroutineStart.LAZY) {
            try {
                dispatch.withLock {
                    mirror { TeamControlRoomClient.setPaused(context, roomId, paused = true) }
                }
            } finally {
                if (turn === currentCoroutineContext()[Job]) {
                    runningRoom = null
                    _running.value = false
                }
            }
        }
        turn?.start()
    }

    fun delete(roomId: String) {
        if (runningRoom == roomId) pause()
        pendingInterjection.updateAndGet { if (it?.roomId == roomId) null else it }
        runtime.closeDotGroupRoom(roomId)
        scope.launch {
            dispatch.withLock {
                mirror { TeamControlRoomClient.clearMessages(context, roomId) }
            }
        }
    }

    fun clearRoom(roomId: String) {
        if (runningRoom == roomId) pause()
        pendingInterjection.updateAndGet { if (it?.roomId == roomId) null else it }
        runtime.closeDotGroupRoom(roomId)
        scope.launch {
            dispatch.withLock {
                mirror { TeamControlRoomClient.clearMessages(context, roomId) }
            }
        }
    }

    fun onMemberRemoved(roomId: String, memberId: String) {
        runtime.closeDotGroupMember(roomId, memberId)
    }

    fun onTopicReset(roomId: String) {
        if (runningRoom == roomId) pause()
        topicEffortByRoom.remove(roomId)
        runtime.closeDotGroupRoom(roomId)
    }

    fun dispose() {
        val roomId = runningRoom
        pendingInterjection.set(null)
        turn?.cancel()
        if (roomId != null) {
            runtime.cancelDotGroupRoomActiveTurns(roomId)
        }
        runningRoom = null
        _running.value = false
    }

    fun onRoomControlEvent(event: TeamControlEvent) {
        val roomId = event.rootSessionId ?: return
        when (event.kind) {
            "room_config_updated" -> {
                val paused = event.payload.optJSONObject("config")?.optBoolean("paused", false) == true
                if (paused && runningRoom == roomId) {
                    pause()
                }
            }
            "room_messages_cleared" -> {
                if (runningRoom == roomId) pause()
                runtime.closeDotGroupRoom(roomId)
            }
        }
    }

    private data class Reply(val text: String, val stop: Boolean)

    private data class UnreadContext(
        val initialPrompt: String,
        val deltaPrompt: String,
        val readUpToSeq: Long,
        val reasoningEffort: String,
    )

    private suspend fun buildUnreadContext(
        roomId: String,
        member: GroupMemberConfig,
        members: List<GroupMemberConfig>,
        config: TeamDotConfig,
        policy: GroupRoutingPolicy,
    ): UnreadContext {
        val boundarySeq = store.topicBoundarySeq(roomId)
        val remoteCursor = mirrorResult { TeamControlRoomClient.getCursor(context, roomId, member.memberId) } ?: 0L
        val localCursor = store.memberReadCursor(roomId, member.memberId)
        val cursorSeq = maxOf(boundarySeq, remoteCursor, localCursor)

        val remoteUnread = mirrorResult {
            TeamControlRoomClient.listMessages(context, roomId, afterSeq = cursorSeq)
        }.orEmpty().filter { msg ->
            msg.seq > boundarySeq &&
                msg.senderId != member.memberId &&
                msg.status == TeamControlRoomMessageStatus.COMPLETED &&
                msg.content.isNotBlank()
        }

        val allLocal = store.messagesOfThread(roomId)
        val lastDividerIdx = allLocal.indexOfLast { it is TeamDotThreadItem.TopicDivider }
        val postDividerLocal = if (lastDividerIdx >= 0) allLocal.drop(lastDividerIdx + 1) else allLocal
        val localCompleted = postDividerLocal.filter { item ->
            when (item) {
                is TeamDotThreadItem.UserBubble -> item.text.isNotBlank() && (item.seq == 0L || item.seq > boundarySeq)
                is TeamDotThreadItem.DotBubble ->
                    !item.isAck &&
                        !item.failed &&
                        item.groupStatus == GroupBubbleStatus.COMPLETED &&
                        item.groupMemberId != null &&
                        item.text.isNotBlank() &&
                        (item.seq == 0L || item.seq > boundarySeq)
                is TeamDotThreadItem.TopicDivider -> false
            }
        }

        val maxSeqFromRemote = remoteUnread.maxOfOrNull { it.seq } ?: 0L
        val maxSeqFromLocal = localCompleted.maxOfOrNull {
            when (it) {
                is TeamDotThreadItem.UserBubble -> it.seq
                is TeamDotThreadItem.DotBubble -> it.seq
                is TeamDotThreadItem.TopicDivider -> it.seq
            }
        } ?: 0L
        val readUpToSeq = maxOf(cursorSeq, maxSeqFromRemote, maxSeqFromLocal)
        val topicEffort = resolveTopicEffort(roomId, localCompleted)

        val latestUserText = localCompleted
            .filterIsInstance<TeamDotThreadItem.UserBubble>()
            .lastOrNull()
            ?.text
            .orEmpty()
        val dotMemoryBlock = if (AgentMemory.enabled.value && AgentMemory.canRecall(member.agentKind) && latestUserText.isNotBlank()) {
            withTimeoutOrNull(1_500L) {
                MemoryBridgeClient.recall(
                    project = null,
                    message = latestUserText,
                    scope = MemoryBridgeClient.storageScope(),
                    limit = AgentMemory.listLimit.value,
                    namespace = MemoryBridgeClient.DOT_NAMESPACE,
                )
            }?.trim()?.takeIf { it.isNotEmpty() }
        } else null

        val peerList = members.filter { it != member }.joinToString { "@${it.mentionHandle}" }
        val header = buildString {
            appendLine("You are ${member.displayName} in a casual IM group chat (isolated from workspace/coding sessions). Reply in the user's language.")
            if (peerList.isNotBlank()) appendLine("Other members: $peerList")
            appendLine(dotStylePromptDirective(config.dotChatStyle, isComplex = topicEffort == TeamDotEffortPolicy.EFFORT_HIGH))
            val custom = config.dotCustomInstructions.trim()
            if (custom.isNotEmpty()) {
                appendLine("User's Dot persona / context instructions:")
                appendLine(custom)
            }
            appendLine("Reply in plain conversational text without echoing your own [Name]: prefix.")
            if (policy == GroupRoutingPolicy.AUTO_RELAY) {
                appendLine("Mention another member with @handle to pass the turn, or end with [PASS] if no further peer reply is needed.")
            }
        }

        // Bounded cold-start bootstrap prompt (only post-divider messages, capped by count & total chars).
        val initialPrompt = buildString {
            append(header)
            if (dotMemoryBlock != null) {
                appendLine()
                appendLine("Dot personal memory:")
                appendLine(dotMemoryBlock)
            }
            appendLine()
            appendLine("Recent group transcript:")
            val recent = localCompleted.takeLast(COLD_START_WINDOW)
            if (recent.isEmpty()) {
                appendLine("[User] (start of conversation)")
            } else {
                appendTranscriptLines(recent, MAX_COLD_START_CHARS)
            }
        }.trim()

        // Bounded incremental delta prompt (prevents a single verbose peer from blowing up peers' context).
        val deltaPrompt = buildString {
            if (policy == GroupRoutingPolicy.AUTO_RELAY) {
                appendLine("New group messages since your last turn (keep reply short like a real chat bubble, 1-3 sentences, no essays; end with [PASS] if no further peer reply is needed):")
            } else {
                appendLine("New group messages since your last turn (keep reply short like a real chat bubble, 1-3 sentences, no headings or long essays):")
            }
            if (remoteUnread.isNotEmpty()) {
                val boundedRemote = if (remoteUnread.size > MAX_DELTA_MESSAGES) {
                    val omitted = remoteUnread.size - MAX_DELTA_MESSAGES
                    appendLine("[...$omitted earlier unread messages omitted...]")
                    remoteUnread.takeLast(MAX_DELTA_MESSAGES)
                } else remoteUnread
                appendRemoteLines(boundedRemote, MAX_DELTA_TOTAL_CHARS)
            } else {
                val localDeltaAll = localCompleted.filter { item ->
                    val itemSeq = when (item) {
                        is TeamDotThreadItem.UserBubble -> item.seq
                        is TeamDotThreadItem.DotBubble -> item.seq
                        is TeamDotThreadItem.TopicDivider -> item.seq
                    }
                    val notSelf = item !is TeamDotThreadItem.DotBubble || item.groupMemberId != member.memberId
                    notSelf && (itemSeq == 0L || itemSeq > cursorSeq)
                }
                val localDelta = if (localDeltaAll.size > MAX_DELTA_MESSAGES) {
                    val omitted = localDeltaAll.size - MAX_DELTA_MESSAGES
                    appendLine("[...$omitted earlier unread messages omitted...]")
                    localDeltaAll.takeLast(MAX_DELTA_MESSAGES)
                } else localDeltaAll
                if (localDelta.isEmpty()) {
                    appendTranscriptLines(localCompleted.takeLast(3), MAX_DELTA_TOTAL_CHARS)
                } else {
                    appendTranscriptLines(localDelta, MAX_DELTA_TOTAL_CHARS)
                }
            }
        }.trim()

        return UnreadContext(
            initialPrompt = initialPrompt,
            deltaPrompt = deltaPrompt,
            readUpToSeq = readUpToSeq,
            reasoningEffort = topicEffort,
        )
    }

    private suspend fun runMember(
        roomId: String,
        member: GroupMemberConfig,
        members: List<GroupMemberConfig>,
        config: TeamDotConfig,
        policy: GroupRoutingPolicy,
        round: Int,
    ): Reply? {
        currentCoroutineContext().ensureActive()
        val unread = buildUnreadContext(roomId, member, members, config, policy)
        val messageId = "group-${UUID.randomUUID()}"
        val now = System.currentTimeMillis()

        // 1. Immediately publish durable STREAMING placeholder in UI and Rust Room.
        val streamingBubble = TeamDotThreadItem.DotBubble(
            id = messageId,
            text = "",
            timestampMs = now,
            groupMemberId = member.memberId,
            senderAgent = member.agentKind,
            senderName = member.displayName,
            groupStatus = GroupBubbleStatus.STREAMING,
            failed = false,
        )
        store.upsertMessage(roomId, streamingBubble, persist = true)
        mirror {
            TeamControlRoomClient.postMessage(
                context = context,
                rootSessionId = roomId,
                messageId = messageId,
                senderId = member.memberId,
                senderName = member.displayName,
                agentKind = member.agentKind.name,
                modelId = member.modelId,
                mentions = emptyList(),
                content = "",
                roundIndex = round,
                status = TeamControlRoomMessageStatus.STREAMING,
            )
        }

        // 2. Execute member turn on persistent native session (with 120s timeout, live streaming, and typed result).
        val latestStreamText = AtomicReference("")
        var lastStreamEmitMs = 0L
        val turnResult: DotGroupTurnResult = try {
            withTimeoutOrNull(MEMBER_TURN_TIMEOUT_MS) {
                runtime.runDotGroupMemberTurn(
                    roomId = roomId,
                    memberId = member.memberId,
                    kind = member.agentKind,
                    modelId = member.modelId,
                    displayName = member.displayName,
                    initialPrompt = unread.initialPrompt,
                    deltaPrompt = unread.deltaPrompt,
                    reasoningEffort = unread.reasoningEffort,
                    onSession = { sessionId ->
                        store.bindMemberBackendConversation(roomId, member.memberId, sessionId)
                    },
                    onPhase = { /* STREAMING placeholder already visible */ },
                    onText = { rawPartial ->
                        val cleaned = stripSelfPrefix(rawPartial, member.displayName)
                            .replace(stopMarker, "")
                            .replace(partialStopTail, "")
                            .trimEnd()
                        if (cleaned.isNotBlank() && cleaned != latestStreamText.get()) {
                            latestStreamText.set(cleaned)
                            val now = System.currentTimeMillis()
                            if (lastStreamEmitMs == 0L || now - lastStreamEmitMs >= 80L) {
                                lastStreamEmitMs = now
                                store.upsertMessage(
                                    roomId,
                                    streamingBubble.copy(text = cleaned),
                                    persist = false,
                                )
                            }
                        }
                    },
                )
            } ?: run {
                val partial = latestStreamText.get().orEmpty().trim()
                if (partial.isNotEmpty()) {
                    DotGroupTurnResult.Aborted(null, partial)
                } else {
                    DotGroupTurnResult.Failed(null, "Reply timed out after 120s")
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                finalizeAborted(
                    roomId,
                    streamingBubble,
                    member,
                    round,
                    partialText = latestStreamText.get().orEmpty(),
                )
            }
            throw e
        } catch (e: Exception) {
            android.util.Log.w("DotGroupChat", "Member turn failed", e)
            DotGroupTurnResult.Failed(
                null,
                e.message?.takeIf { it.isNotBlank() } ?: "Unexpected error while calling ${member.displayName}",
            )
        }

        currentCoroutineContext().ensureActive()

        return when (turnResult) {
            is DotGroupTurnResult.Completed -> {
                val cleanedRaw = stripSelfPrefix(turnResult.text, member.displayName)
                val stop = stopMarker.containsMatchIn(cleanedRaw)
                val text = cleanedRaw.replace(stopMarker, "").trim()
                if (text.isBlank() && !stop) {
                    finalizeFailed(roomId, streamingBubble, member, round, "Model returned an empty reply")
                    null
                } else {
                    val replyMentions = parseMentions(text, members).map { it.memberId }
                    val posted = mirrorResult {
                        TeamControlRoomClient.postMessage(
                            context = context,
                            rootSessionId = roomId,
                            messageId = messageId,
                            senderId = member.memberId,
                            senderName = member.displayName,
                            agentKind = member.agentKind.name,
                            modelId = member.modelId,
                            mentions = replyMentions,
                            content = text,
                            roundIndex = round,
                            status = TeamControlRoomMessageStatus.COMPLETED,
                        )
                    }
                    val finalSeq = store.allocateSeq(roomId, posted?.seq ?: 0L)
                    store.upsertMessage(
                        roomId,
                        streamingBubble.copy(
                            text = text,
                            groupStatus = GroupBubbleStatus.COMPLETED,
                            errorReason = null,
                            failed = false,
                            seq = finalSeq,
                        ),
                        persist = true,
                    )
                    // Advance cursor past both unread context AND this member's own reply seq.
                    val nextCursor = maxOf(unread.readUpToSeq, finalSeq)
                    store.advanceMemberReadCursor(roomId, member.memberId, nextCursor)
                    mirror {
                        TeamControlRoomClient.advanceCursor(context, roomId, member.memberId, nextCursor)
                    }
                    Reply(text, stop)
                }
            }

            is DotGroupTurnResult.Aborted -> {
                val partial = stripSelfPrefix(turnResult.partialText, member.displayName)
                    .replace(stopMarker, "")
                    .trim()
                finalizeAborted(roomId, streamingBubble, member, round, partial)
                null
            }

            is DotGroupTurnResult.Failed -> {
                finalizeFailed(roomId, streamingBubble, member, round, turnResult.reason)
                null
            }
        }
    }

    private suspend fun finalizeAborted(
        roomId: String,
        placeholder: TeamDotThreadItem.DotBubble,
        member: GroupMemberConfig,
        round: Int,
        partialText: String,
    ) {
        store.upsertMessage(
            roomId,
            placeholder.copy(
                text = partialText,
                groupStatus = GroupBubbleStatus.ABORTED,
                failed = false,
            ),
            persist = true,
        )
        mirror {
            TeamControlRoomClient.postMessage(
                context = context,
                rootSessionId = roomId,
                messageId = placeholder.id,
                senderId = member.memberId,
                senderName = member.displayName,
                agentKind = member.agentKind.name,
                modelId = member.modelId,
                mentions = emptyList(),
                content = partialText,
                roundIndex = round,
                status = TeamControlRoomMessageStatus.ABORTED,
            )
        }
    }

    private suspend fun finalizeFailed(
        roomId: String,
        placeholder: TeamDotThreadItem.DotBubble,
        member: GroupMemberConfig,
        round: Int,
        reason: String,
    ) {
        val cleanReason = reason.trim().take(240)
        store.upsertMessage(
            roomId,
            placeholder.copy(
                text = "",
                groupStatus = GroupBubbleStatus.FAILED,
                errorReason = cleanReason.ifBlank { null },
                failed = true,
            ),
            persist = true,
        )
        mirror {
            TeamControlRoomClient.postMessage(
                context = context,
                rootSessionId = roomId,
                messageId = placeholder.id,
                senderId = member.memberId,
                senderName = member.displayName,
                agentKind = member.agentKind.name,
                modelId = member.modelId,
                mentions = emptyList(),
                content = cleanReason,
                roundIndex = round,
                status = TeamControlRoomMessageStatus.FAILED,
            )
        }
    }

    /**
     * Session-aware monotonic effort escalation (Bifrost / Claude Code / Codex pattern):
     * - Casual group chat defaults to "low" for fast, low-token replies.
     * - Escalates sticky to "high" once a complex coding/architecture/debugging signal appears
     *   in the active topic, and never downgrades mid-topic on short follow-ups until New Topic.
     */
    private fun resolveTopicEffort(roomId: String, postDividerItems: List<TeamDotThreadItem>): String {
        val current = topicEffortByRoom[roomId]
        if (current == TeamDotEffortPolicy.EFFORT_HIGH) return TeamDotEffortPolicy.EFFORT_HIGH
        val needsHigh = postDividerItems.any { item ->
            item is TeamDotThreadItem.UserBubble && TeamDotEffortPolicy.isComplexTaskPrompt(item.text)
        }
        val resolved = if (needsHigh) TeamDotEffortPolicy.EFFORT_HIGH else TeamDotEffortPolicy.EFFORT_LOW
        topicEffortByRoom[roomId] = resolved
        return resolved
    }

    private fun formatUserBubbleWithQuote(user: TeamDotThreadItem.UserBubble): String {
        val quote = user.replyTo ?: return user.text
        return "[Replying to ${quote.senderName}: \"${quote.snippet}\"]\n${user.text}"
    }

    private fun clipPeerText(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length <= MAX_MSG_CHARS) return trimmed
        val head = trimmed.take(CLIP_HEAD_CHARS).trimEnd()
        val tail = trimmed.takeLast(CLIP_TAIL_CHARS).trimStart()
        val omitted = (trimmed.length - head.length - tail.length).coerceAtLeast(1)
        return "$head\n[...$omitted chars omitted...]\n$tail"
    }

    private fun StringBuilder.appendTranscriptLines(items: List<TeamDotThreadItem>, maxTotalChars: Int) {
        // Merge consecutive messages ONLY when from the same sender (Cherry Studio #15600).
        var lastSender: String? = null
        var usedChars = 0
        items.forEach { item ->
            if (usedChars >= maxTotalChars) return@forEach
            val (sender, body) = when (item) {
                is TeamDotThreadItem.UserBubble -> "User" to clipPeerText(formatUserBubbleWithQuote(item))
                is TeamDotThreadItem.DotBubble -> {
                    val label = item.senderName?.takeIf { it.isNotBlank() } ?: "Dot"
                    label to clipPeerText(item.text)
                }
                is TeamDotThreadItem.TopicDivider -> return@forEach
            }
            if (body.isEmpty()) return@forEach
            val remaining = (maxTotalChars - usedChars).coerceAtLeast(120)
            val fitted = if (body.length > remaining) body.take(remaining) + "…" else body
            if (sender == lastSender) {
                appendLine(fitted)
            } else {
                appendLine("[$sender] $fitted")
                lastSender = sender
            }
            usedChars += fitted.length
        }
    }

    private fun StringBuilder.appendRemoteLines(messages: List<TeamControlRoomMessage>, maxTotalChars: Int) {
        var lastSender: String? = null
        var usedChars = 0
        messages.forEach { msg ->
            if (usedChars >= maxTotalChars) return@forEach
            val sender = if (msg.senderId == USER_SENDER_ID) "User"
            else msg.senderName.ifBlank { msg.senderId }
            val body = clipPeerText(msg.content)
            if (body.isEmpty()) return@forEach
            val remaining = (maxTotalChars - usedChars).coerceAtLeast(120)
            val fitted = if (body.length > remaining) body.take(remaining) + "…" else body
            if (sender == lastSender) {
                appendLine(fitted)
            } else {
                appendLine("[$sender] $fitted")
                lastSender = sender
            }
            usedChars += fitted.length
        }
    }

    private suspend fun mirror(write: suspend () -> Unit) {
        try {
            withTimeoutOrNull(2_000L) { write() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("DotGroupChat", "Room control write unavailable", e)
        }
    }

    private suspend fun <T> mirrorResult(call: suspend () -> T): T? = try {
        withTimeoutOrNull(2_000L) { call() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("DotGroupChat", "Room control call unavailable", e)
        null
    }

    companion object {
        private const val USER_SENDER_ID = "user"
        private const val COLD_START_WINDOW = 10
        private const val MAX_COLD_START_CHARS = 12_000
        private const val MAX_DELTA_MESSAGES = 8
        private const val MAX_DELTA_TOTAL_CHARS = 8_000
        private const val MAX_MSG_CHARS = 2_000
        private const val CLIP_HEAD_CHARS = 1_300
        private const val CLIP_TAIL_CHARS = 500
        private const val MEMBER_TURN_TIMEOUT_MS = 120_000L

        private val mentionPattern = Regex("(?<![\\p{L}\\p{N}_@])@([\\p{L}\\p{N}_-]+)")
        private val stopMarker = Regex("\\s*\\[(PASS|DONE)\\][.。!！]*\\s*$", RegexOption.IGNORE_CASE)
        private val partialStopTail = Regex("\\s*\\[(?:P(?:A(?:S(?:S)?)?)?|D(?:O(?:N(?:E)?)?)?)?$", RegexOption.IGNORE_CASE)

        private fun parseMentions(text: String, members: List<GroupMemberConfig>): List<GroupMemberConfig> =
            mentionPattern.findAll(text).mapNotNull { match ->
                members.firstOrNull { it.mentionHandle.equals(match.groupValues[1], ignoreCase = true) }
            }.distinctBy { it.memberId }.toList()

        private fun rotateAfter(members: List<GroupMemberConfig>, id: String?): List<GroupMemberConfig> {
            if (members.size <= 1 || id.isNullOrBlank()) return members
            val idx = members.indexOfFirst { it.memberId == id }
            if (idx < 0) return members
            val start = (idx + 1) % members.size
            return members.drop(start) + members.take(start)
        }

        private fun stripSelfPrefix(raw: String, displayName: String): String {
            val trimmed = raw.trim()
            if (displayName.isBlank() || trimmed.isBlank()) return trimmed
            return trimmed.replaceFirst(
                Regex("^\\[?${Regex.escape(displayName)}\\]?\\s*[:：]\\s*", RegexOption.IGNORE_CASE),
                "",
            ).trim()
        }
    }
}
