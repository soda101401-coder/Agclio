package ai.antigem.ui.team

import ai.antigem.data.agent.team.DotGroupTurnResult
import ai.antigem.data.agent.team.NativeTeamRuntime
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    private val dispatch = Mutex()
    private val stateLock = Any()
    private var turn: Job? = null
    private var runningRoom: String? = null
    private val topicEffortByRoom = java.util.concurrent.ConcurrentHashMap<String, String>()

    private data class UserWave(
        val user: TeamDotThreadItem.UserBubble,
        val config: TeamDotConfig,
        val members: List<GroupMemberConfig>,
    )

    private var pendingInterjection: UserWave? = null

    fun submit(
        roomId: String,
        user: TeamDotThreadItem.UserBubble,
        config: TeamDotConfig,
        members: List<GroupMemberConfig>,
    ) {
        store.appendGroupUserMessage(roomId, user)
        val wave = UserWave(user, config, members)
        val job = synchronized(stateLock) {
            if (runningRoom == roomId && turn != null) {
                pendingInterjection = wave
                return
            }
            turn?.cancel()
            pendingInterjection = null
            runningRoom = roomId
            _running.value = true
            scope.launch(start = CoroutineStart.LAZY) {
                val self = currentCoroutineContext()[Job]
                try {
                    dispatch.withLock {
                        var current: UserWave? = wave
                        while (current != null) {
                            runSingleUserWave(roomId, current.user, current.config, current.members)
                            current = synchronized(stateLock) {
                                if (turn !== self) null
                                else pendingInterjection.also {
                                    pendingInterjection = null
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
        pendingInterjection = null
        _running.value = false
    }

    private fun hasInterjection(roomId: String): Boolean = synchronized(stateLock) {
        runningRoom == roomId && pendingInterjection != null
    }

    private suspend fun runSingleUserWave(
        roomId: String,
        user: TeamDotThreadItem.UserBubble,
        config: TeamDotConfig,
        members: List<GroupMemberConfig>,
    ) {
        val lastSpeaker = store.messagesOfThread(roomId)
            .filterIsInstance<TeamDotThreadItem.DotBubble>()
            .filter { it.groupMemberId != null && !it.failed && it.groupStatus == GroupBubbleStatus.COMPLETED }
            .maxByOrNull { it.seq }?.groupMemberId
        val mentioned = parseMentions(user.text, members)
        val ordered = rotateAfter(members, lastSpeaker)
        val policy = config.groupRoutingPolicy

        when (policy) {
            GroupRoutingPolicy.MENTION_ONLY -> {
                val targets = mentioned.ifEmpty { listOf(members.first()) }
                if (targets.size <= 1) {
                    targets.forEach { member ->
                        runMember(roomId, member, members, config, policy)
                    }
                } else {
                    // Concurrent execution for multi-@mention: each member owns an isolated persistent session.
                    coroutineScope {
                        targets.map { member ->
                            async { runMember(roomId, member, members, config, policy) }
                        }.awaitAll()
                    }
                }
            }

            GroupRoutingPolicy.ROUND_ROBIN -> {
                for (member in ordered) {
                    currentCoroutineContext().ensureActive()
                    runMember(roomId, member, members, config, policy)
                    // If user interjected mid-round, yield immediately so outer loop handles the fresh wave.
                    if (hasInterjection(roomId)) return
                }
            }

            GroupRoutingPolicy.AUTO_RELAY -> {
                val maxRounds = config.maxRelayRounds.coerceIn(3, 5)
                var speaker = mentioned.firstOrNull() ?: ordered.first()
                repeat(maxRounds) {
                    currentCoroutineContext().ensureActive()
                    val reply = runMember(roomId, speaker, members, config, policy) ?: return
                    if (reply.stop) return
                    // If user interjected mid-relay, let the outer loop pivot cleanly on the next baton.
                    if (hasInterjection(roomId)) return
                    speaker = parseMentions(reply.text, members).firstOrNull { it != speaker }
                        ?: rotateAfter(members, speaker.memberId).firstOrNull { it != speaker }
                        ?: return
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
        topicEffortByRoom.remove(roomId)
        runtime.dotGroup.closeRoom(roomId)
    }

    fun dispose() = pause()

    private data class Reply(val text: String, val stop: Boolean)

    private data class UnreadContext(
        val initialPrompt: suspend () -> String,
        val deltaPrompt: String,
        val readUpToSeq: Long,
        val reasoningEffort: String,
    )

    private fun buildUnreadContext(
        roomId: String,
        member: GroupMemberConfig,
        members: List<GroupMemberConfig>,
        config: TeamDotConfig,
        policy: GroupRoutingPolicy,
    ): UnreadContext {
        val boundarySeq = store.topicBoundarySeq(roomId)
        val cursorSeq = maxOf(boundarySeq, store.memberReadCursor(roomId, member.memberId))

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

        val unread = localCompleted.filter { item ->
            val notSelf = item !is TeamDotThreadItem.DotBubble || item.groupMemberId != member.memberId
            notSelf && item.sequence > cursorSeq
        }.sortedBy { it.sequence }
        val readUpToSeq = unread.lastOrNull()?.sequence ?: cursorSeq
        val topicEffort = resolveTopicEffort(roomId, localCompleted)

        val latestUserText = localCompleted
            .filterIsInstance<TeamDotThreadItem.UserBubble>()
            .lastOrNull()
            ?.text
            .orEmpty()
        val peerList = members.filter { it != member }.joinToString { "@${it.mentionHandle}" }
        val header = buildDotGroupSystemHeader(
            config = config,
            member = member,
            peerList = peerList,
            policy = policy,
            isComplex = topicEffort == TeamDotEffortPolicy.EFFORT_HIGH,
        )

        // Bounded cold-start bootstrap prompt (only post-divider messages, capped by count & total chars).
        val initialPrompt: suspend () -> String = {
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

            buildString {
                append(header)
                if (dotMemoryBlock != null) {
                    appendLine()
                    appendLine("Dot personal memory:")
                    appendLine(dotMemoryBlock)
                }
                appendLine()
                appendLine("Recent group transcript:")
                val recent = localCompleted.sortedBy { it.sequence }.takeLast(COLD_START_WINDOW)
                if (recent.isEmpty()) {
                    appendLine("[User] (start of conversation)")
                } else {
                    appendTranscriptLines(recent, MAX_COLD_START_CHARS)
                }
            }.trim()
        }

        // Bounded incremental delta prompt (prevents a single verbose peer from blowing up peers' context).
        val deltaPrompt = buildString {
            if (policy == GroupRoutingPolicy.AUTO_RELAY) {
                appendLine("New group messages since your last turn (keep reply short like a real chat bubble, 1-3 sentences, no essays; end with [PASS] if no further peer reply is needed):")
            } else {
                appendLine("New group messages since your last turn (keep reply short like a real chat bubble, 1-3 sentences, no headings or long essays):")
            }
            if (unread.size > MAX_DELTA_MESSAGES) {
                appendLine("[...${unread.size - MAX_DELTA_MESSAGES} earlier unread messages omitted...]")
            }
            appendTranscriptLines(unread.takeLast(MAX_DELTA_MESSAGES), MAX_DELTA_TOTAL_CHARS)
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
    ): Reply? {
        currentCoroutineContext().ensureActive()
        val unread = buildUnreadContext(roomId, member, members, config, policy)
        val streamingBubble = TeamDotThreadItem.DotBubble(
            id = "group-${UUID.randomUUID()}",
            text = "",
            timestampMs = System.currentTimeMillis(),
            groupMemberId = member.memberId,
            senderAgent = member.agentKind,
            senderName = member.displayName,
            groupStatus = GroupBubbleStatus.STREAMING,
        )
        store.upsertMessage(roomId, streamingBubble, persist = true)
        var latestStreamText = ""
        var lastStreamEmitMs = 0L
        fun finish(status: GroupBubbleStatus, text: String = "", reason: String? = null) {
            store.updateGroupReply(roomId, streamingBubble.copy(
                text = text,
                groupStatus = status,
                errorReason = reason?.trim()?.take(240),
                failed = status == GroupBubbleStatus.FAILED,
            ), persist = true, readUpToSeq = unread.readUpToSeq)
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
                        initialPrompt = unread.initialPrompt,
                        deltaPrompt = unread.deltaPrompt,
                        reasoningEffort = unread.reasoningEffort,
                        pureChat = config.dotWorkProfile == DotWorkProfile.PURE_CHAT,
                        onSession = { store.bindMemberBackendConversation(roomId, member.memberId, it) },
                        onText = { rawPartial ->
                            val cleaned = stripSelfPrefix(rawPartial, member.displayName)
                                .replace(stopMarker, "")
                                .replace(partialStopTail, "")
                                .trimEnd()
                            if (cleaned.isNotBlank() && cleaned != latestStreamText) {
                                latestStreamText = cleaned
                                val now = System.currentTimeMillis()
                                if (now - lastStreamEmitMs >= 80L) {
                                    lastStreamEmitMs = now
                                    store.updateGroupReply(roomId, streamingBubble.copy(text = cleaned), persist = false)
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
                    val stop = stopMarker.containsMatchIn(cleaned)
                    val text = cleaned.replace(stopMarker, "").trim()
                    if (text.isBlank() && !stop) {
                        finish(GroupBubbleStatus.FAILED, reason = "Model returned an empty reply")
                    } else {
                        finish(GroupBubbleStatus.COMPLETED, text)
                        return Reply(text, stop)
                    }
                }
                is DotGroupTurnResult.Aborted -> finish(
                    GroupBubbleStatus.ABORTED,
                    stripSelfPrefix(result.partialText, member.displayName).replace(stopMarker, "").trim(),
                )
                is DotGroupTurnResult.Failed -> finish(GroupBubbleStatus.FAILED, reason = result.reason)
            }
            return null
        } catch (e: CancellationException) {
            finish(GroupBubbleStatus.ABORTED, latestStreamText)
            throw e
        }
    }

    private val TeamDotThreadItem.sequence: Long
        get() = when (this) {
            is TeamDotThreadItem.UserBubble -> seq
            is TeamDotThreadItem.DotBubble -> seq
            is TeamDotThreadItem.TopicDivider -> seq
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

    private fun clipPeerText(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length <= MAX_MSG_CHARS) return trimmed
        val head = trimmed.take(CLIP_HEAD_CHARS).trimEnd()
        val tail = trimmed.takeLast(CLIP_TAIL_CHARS).trimStart()
        val omitted = (trimmed.length - head.length - tail.length).coerceAtLeast(1)
        return "$head\n[...$omitted chars omitted...]\n$tail"
    }

    private fun StringBuilder.appendTranscriptLines(items: List<TeamDotThreadItem>, maxTotalChars: Int) {
        var remaining = maxTotalChars
        val lines = ArrayDeque<Pair<String, String>>()
        for (item in items.asReversed()) {
            val (sender, body) = when (item) {
                is TeamDotThreadItem.UserBubble -> "User" to clipPeerText(item.text)
                is TeamDotThreadItem.DotBubble -> (item.senderName?.takeIf { it.isNotBlank() } ?: "Dot") to clipPeerText(item.text)
                is TeamDotThreadItem.TopicDivider -> continue
            }
            if (body.isEmpty()) continue
            val available = remaining - sender.length - 4
            if (available <= 0) break
            val fitted = if (body.length > available) "…" + body.takeLast(available - 1) else body
            lines.addFirst(sender to fitted)
            remaining -= sender.length + fitted.length + 4
        }
        var lastSender: String? = null
        for ((sender, body) in lines) {
            if (lastSender == sender) appendLine(body) else appendLine("[$sender] $body")
            lastSender = sender
        }
    }

    companion object {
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
