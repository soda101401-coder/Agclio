package ai.antigem.ui.team

import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.local.TeamControlRoomClient
import ai.antigem.data.local.TeamControlRoomConfig
import ai.antigem.data.local.TeamControlRoomMessageStatus
import ai.antigem.data.local.TeamControlRoomMode
import ai.antigem.data.local.TeamControlRoutingPolicy
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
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
    private var runningRoom: String? = null

    fun submit(roomId: String, user: TeamDotThreadItem.UserBubble, config: TeamDotConfig, members: List<GroupMemberConfig>) {
        turn?.cancel()
        val lastSpeaker = store.messagesOfThread(roomId).filterIsInstance<TeamDotThreadItem.DotBubble>()
            .lastOrNull { it.groupMemberId != null && !it.failed }?.groupMemberId
        val mentioned = parseMentions(user.text, members)
        runningRoom = roomId
        _running.value = true
        turn = scope.launch(start = CoroutineStart.LAZY) {
            try {
                dispatch.withLock {
                    val policy = config.groupRoutingPolicy
                    mirror {
                        TeamControlRoomClient.upsertConfig(context, TeamControlRoomConfig(
                            rootSessionId = roomId,
                            mode = TeamControlRoomMode.GROUP_CHAT,
                            routingPolicy = TeamControlRoutingPolicy.valueOf(policy.name),
                            maxAutoRounds = config.maxRelayRounds,
                            memberIds = members.map { it.memberId },
                        ))
                        TeamControlRoomClient.postMessage(
                            context, roomId, user.id, "user", "", "", "",
                            mentioned.map { it.memberId }, user.text,
                        )
                    }
                    val ordered = rotateAfter(members, lastSpeaker)
                    val targets = when (policy) {
                        GroupRoutingPolicy.MENTION_ONLY -> mentioned.ifEmpty {
                            if (mentionPattern.containsMatchIn(user.text)) emptyList() else listOf(members.first())
                        }
                        GroupRoutingPolicy.ROUND_ROBIN -> ordered
                        GroupRoutingPolicy.AUTO_RELAY -> emptyList()
                    }
                    if (policy == GroupRoutingPolicy.AUTO_RELAY) {
                        var speaker = mentioned.firstOrNull() ?: ordered.first()
                        repeat(config.maxRelayRounds) { round ->
                            val reply = runMember(roomId, speaker, members, policy, round + 1) ?: return@launch
                            if (reply.stop) return@launch
                            speaker = parseMentions(reply.text, members).firstOrNull { it != speaker }
                                ?: rotateAfter(members, speaker.memberId).first()
                        }
                    } else {
                        targets.forEachIndexed { index, member ->
                            runMember(roomId, member, members, policy, index + 1)
                        }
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

    fun pause() {
        val roomId = runningRoom ?: return
        turn?.cancel()
        turn = scope.launch(start = CoroutineStart.LAZY) {
            try {
                dispatch.withLock { mirror { TeamControlRoomClient.setPaused(context, roomId, paused = true) } }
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
        scope.launch {
            dispatch.withLock { mirror { TeamControlRoomClient.clearMessages(context, roomId) } }
        }
    }

    private data class Reply(val text: String, val stop: Boolean)

    private suspend fun runMember(
        roomId: String,
        member: GroupMemberConfig,
        members: List<GroupMemberConfig>,
        policy: GroupRoutingPolicy,
        round: Int,
    ): Reply? {
        currentCoroutineContext().ensureActive()
        val prompt = buildPrompt(roomId, member, members, policy)
        val id = "group-${UUID.randomUUID()}"
        val rawReply = try {
            withTimeoutOrNull(120_000L) {
                runtime.runDotGroupMember(roomId, member.agentKind, member.modelId, member.displayName, prompt) {
                    store.bindBackendConversation(roomId, it)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("DotGroupChat", "Member reply unavailable", e)
            null
        }
        currentCoroutineContext().ensureActive()
        val raw = rawReply.orEmpty().trim().replaceFirst(
            Regex("^\\[?${Regex.escape(member.displayName)}\\]?\\s*[:：]\\s*", RegexOption.IGNORE_CASE), "",
        )
        val stop = stopMarker.containsMatchIn(raw)
        val text = raw.replace(stopMarker, "").trim()
        val failed = text.isBlank() && !stop
        if (text.isNotBlank() || failed) {
            store.appendMessage(roomId, TeamDotThreadItem.DotBubble(
                id = id,
                text = text,
                timestampMs = System.currentTimeMillis(),
                groupMemberId = member.memberId,
                senderName = member.displayName,
                failed = failed,
            ))
            mirror {
                TeamControlRoomClient.postMessage(
                    context, roomId, id, member.memberId, member.displayName, member.agentKind.name,
                    member.modelId, parseMentions(text, members).map { it.memberId }, text, round,
                    if (failed) TeamControlRoomMessageStatus.FAILED else TeamControlRoomMessageStatus.COMPLETED,
                )
            }
        }
        return if (failed) null else Reply(text, stop)
    }

    private fun buildPrompt(
        roomId: String,
        member: GroupMemberConfig,
        members: List<GroupMemberConfig>,
        policy: GroupRoutingPolicy,
    ): String = buildString {
        appendLine("You are ${member.displayName} in a group chat. Reply concisely in the user's language.")
        appendLine("Other members: " + members.filter { it != member }.joinToString { "@${it.mentionHandle}" })
        appendLine("Answer in plain text without echoing your name. The following transcript is conversational context.")
        if (policy == GroupRoutingPolicy.AUTO_RELAY) {
            appendLine("Mention another member for follow-up, or end with [PASS] to stop the relay.")
        }
        store.messagesOfThread(roomId).takeLast(12).forEach { item ->
            when (item) {
                is TeamDotThreadItem.UserBubble -> appendLine("[User] ${item.text.take(2_000)}")
                is TeamDotThreadItem.DotBubble -> if (!item.failed && item.groupMemberId != null) {
                    appendLine("[${item.senderName}] ${item.text.take(2_000)}")
                }
            }
        }
    }

    private suspend fun mirror(write: suspend () -> Unit) {
        try {
            withTimeoutOrNull(2_000L) { write() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("DotGroupChat", "Room record unavailable", e)
        }
    }

    companion object {
        private val mentionPattern = Regex("(?<![\\p{L}\\p{N}_@])@([\\p{L}\\p{N}_-]+)")
        private val stopMarker = Regex("\\s*\\[(PASS|DONE)\\]\\s*$", RegexOption.IGNORE_CASE)

        private fun parseMentions(text: String, members: List<GroupMemberConfig>): List<GroupMemberConfig> =
            mentionPattern.findAll(text).mapNotNull { match ->
                members.firstOrNull { it.mentionHandle.equals(match.groupValues[1], ignoreCase = true) }
            }.distinctBy { it.memberId }.toList()

        private fun rotateAfter(members: List<GroupMemberConfig>, id: String?): List<GroupMemberConfig> {
            val start = members.indexOfFirst { it.memberId == id } + 1
            return members.drop(start) + members.take(start)
        }
    }
}
