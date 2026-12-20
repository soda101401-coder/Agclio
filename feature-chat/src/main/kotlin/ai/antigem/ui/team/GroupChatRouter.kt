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
        val activePool = members.filterNot { it.mentionOnly }.ifEmpty { members }
        val orderedActive = rotateAfter(activePool, lastSpeaker)
        val policy = config.groupRoutingPolicy

        when (policy) {
            GroupRoutingPolicy.MENTION_ONLY -> {
                val targets = when {
                    mentioned.isNotEmpty() -> mentioned
                    quotedMember != null -> listOf(quotedMember)
                    else -> listOfNotNull(orderedActive.firstOrNull())
                }
                for (member in targets) runMember(roomId, user, member, members, config, policy, attachments)
            }

            GroupRoutingPolicy.ROUND_ROBIN -> {
                val targets = when {
                    mentioned.isNotEmpty() -> mentioned
                    quotedMember != null -> (listOf(quotedMember) + orderedActive.filterNot { it == quotedMember }).take(MAX_AUTO_RESPONDERS)
                    else -> orderedActive.take(MAX_AUTO_RESPONDERS)
                }
                for (member in targets) {
                    currentCoroutineContext().ensureActive()
                    runMember(roomId, user, member, members, config, policy, attachments)
                    // If user interjected mid-round, yield immediately so outer loop handles the fresh wave.
                    if (hasInterjection(roomId)) return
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

    private data class Reply(val text: String, val stop: Boolean)

    private data class GroupContext(
        val initialPrompt: suspend () -> String,
        val roomPrompt: String,
        val reasoningEffort: String,
    )

    private fun buildGroupContext(
        roomId: String,
        user: TeamDotThreadItem.UserBubble,
        member: GroupMemberConfig,
        members: List<GroupMemberConfig>,
        config: TeamDotConfig,
        policy: GroupRoutingPolicy,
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
        val sharedContext = buildDotGroupSharedContextBlock(config)
        val ownerName = config.ownerNickname.trim().ifBlank { "User" }

        val roomPrompt = buildString {
            if (sharedContext.isNotEmpty()) {
                appendLine(sharedContext)
                appendLine()
            }
            appendLine("Recent group chat for context:")
            appendTranscriptLines(context.takeLast(HISTORY_WINDOW), MAX_HISTORY_CHARS, ownerName)
            appendLine()
            appendLine("$ownerName message for this turn:")
            appendLine(formatUserBubbleWithQuote(user))
            append("Reply to this turn in a short chat bubble and build on any answers already given.")
            if (policy == GroupRoutingPolicy.AUTO_RELAY) append(" End with [PASS] if no further peer reply is needed.")
        }
        return GroupContext(
            initialPrompt = {
                val memory = if (AgentMemory.enabled.value && AgentMemory.canRecall(member.agentKind)) {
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
    ): Reply? {
        currentCoroutineContext().ensureActive()
        val groupContext = buildGroupContext(roomId, user, member, members, config, policy)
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
            ), persist = true)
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
                        attachments = attachments,
                        onSession = { store.bindBackendConversation(roomId, it) },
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
    ) {
        var remaining = maxTotalChars
        val lines = ArrayDeque<Pair<String, String>>()
        for (item in items.asReversed()) {
            val (sender, body) = when (item) {
                is TeamDotThreadItem.UserBubble -> ownerName to clipPeerText(formatUserBubbleWithQuote(item))
                is TeamDotThreadItem.DotBubble -> (item.senderName?.takeIf { it.isNotBlank() } ?: "Dot") to clipPeerText(item.text)
                is TeamDotThreadItem.TopicDivider -> continue
                is TeamDotThreadItem.SystemNotice -> continue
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
        private const val HISTORY_WINDOW = 8
        private const val MAX_AUTO_RESPONDERS = 3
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
