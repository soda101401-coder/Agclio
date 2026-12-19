package ai.antigem.data.agent.team

import ai.antigem.data.local.RoomRoutingPolicy
import ai.antigem.data.local.TeamControlCapabilities
import ai.antigem.data.local.TeamControlClient
import ai.antigem.data.local.TeamControlNodeStatus
import ai.antigem.data.local.TeamRoomMember
import ai.antigem.data.local.TeamRoomMessage
import ai.antigem.data.local.TeamRoomMode
import ai.antigem.data.local.TeamRoomRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure, deterministic Group Chat routing, mention resolution, sentinel parsing, and incremental
 * context projection engine. Zero Android or `org.json` dependencies so it is 100% unit-testable
 * on the pure JVM.
 *
 * Implements mature multi-agent Group Chat safeguards:
 * - Explicit speaker routing (`ROUND_ROBIN`, `MENTION_ONLY`, `AUTO_RELAY`).
 * - Consecutive-speaker guard (a model cannot self-mention to loop infinitely).
 * - Hard `maxAutoRounds` budget per user turn wave.
 * - `[PASS]` silence sentinel and `[TERMINATE]` stop sentinel.
 * - Incremental delta projection (`roomSeq > member.lastSeenSeq`) with unique round/seq headers
 *   (preventing Codex `receiptId` collisions on repeated user prompts).
 */
object GroupChatRouter {
    const val USER_SENDER_ID = "user"
    const val USER_SENDER_KIND = "USER"
    const val PASS_SENTINEL = "[PASS]"
    const val TERMINATE_SENTINEL = "[TERMINATE]"
    const val MAX_FIRST_TURN_HISTORY = 24
    const val MAX_PROJECTED_MESSAGE_CHARS = 3_000

    private val mentionRegex = Regex("""@([A-Za-z0-9_.\-\u4e00-\u9fff]+)""")
    private val allAliases = setOf("all", "everyone", "team", "所有人", "全体")

    /**
     * Resolves `@mentions` in [text] against [members] (matching `memberId`, `displayName`,
     * `profileId`, or `agentKind` case-insensitively). `@all` / `@所有人` expands to all unmuted
     * members in room order.
     */
    fun extractMentions(text: String, members: List<TeamRoomMember>): List<String> {
        if (text.isBlank() || members.isEmpty()) return emptyList()
        val unmuted = members.filterNot { it.muted }
        if (unmuted.isEmpty()) return emptyList()

        val tokens = mentionRegex.findAll(text)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (tokens.isEmpty()) return emptyList()

        val resolved = LinkedHashSet<String>()
        for (rawToken in tokens) {
            val lower = rawToken.lowercase(Locale.ROOT)
            if (lower in allAliases) {
                unmuted.forEach { resolved.add(it.memberId) }
                continue
            }
            val matched = unmuted.filter { member ->
                member.memberId.equals(rawToken, ignoreCase = true) ||
                    member.profileId.equals(rawToken, ignoreCase = true) ||
                    member.displayName.replace(" ", "").equals(rawToken, ignoreCase = true) ||
                    member.displayName.equals(rawToken, ignoreCase = true) ||
                    member.agentKind.equals(rawToken, ignoreCase = true)
            }
            matched.forEach { resolved.add(it.memberId) }
        }
        return resolved.toList()
    }

    fun isPassResponse(content: String): Boolean {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return true
        return trimmed.equals(PASS_SENTINEL, ignoreCase = true) ||
            trimmed.equals("PASS", ignoreCase = true)
    }

    fun isTerminateResponse(content: String): Boolean =
        content.contains(TERMINATE_SENTINEL, ignoreCase = true)

    fun stripControlSentinels(content: String): String = content
        .replace(Regex("""\[TERMINATE]""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\[PASS]""", RegexOption.IGNORE_CASE), "")
        .trim()

    /**
     * Selects the initial speaker queue triggered by a new user message.
     *
     * - `MENTION_ONLY`: speaks ONLY to explicitly `@mention`ed unmuted members.
     * - `ROUND_ROBIN` / `AUTO_RELAY`: if the user explicitly `@mention`ed specific members (subset),
     *   routes directly to those members in mention order; otherwise every unmuted member in room
     *   order shares their opinion.
     */
    fun selectInitialSpeakers(
        room: TeamRoomRecord,
        userMessage: TeamRoomMessage,
    ): List<TeamRoomMember> {
        val unmuted = room.members.filterNot { it.muted }
        if (unmuted.isEmpty()) return emptyList()
        val byId = unmuted.associateBy { it.memberId }
        val mentioned = userMessage.mentions.mapNotNull { byId[it] }.distinctBy { it.memberId }

        return when (room.routingPolicy) {
            RoomRoutingPolicy.MENTION_ONLY -> mentioned
            RoomRoutingPolicy.ROUND_ROBIN,
            RoomRoutingPolicy.AUTO_RELAY -> if (mentioned.isNotEmpty()) mentioned else unmuted
        }
    }

    /**
     * Selects follow-up relay speakers after a model replies in `AUTO_RELAY` mode.
     * Enforces:
     * - `remainingAutoRounds > 0`
     * - `[TERMINATE]` stops further auto-relay immediately
     * - Consecutive-speaker guard: a member cannot trigger themselves back-to-back
     * - Deduplicates against already-queued speakers
     */
    fun selectFollowUpSpeakers(
        room: TeamRoomRecord,
        lastMessage: TeamRoomMessage,
        queuedIds: Set<String>,
        remainingAutoRounds: Int,
    ): List<TeamRoomMember> {
        if (remainingAutoRounds <= 0) return emptyList()
        if (room.routingPolicy != RoomRoutingPolicy.AUTO_RELAY) return emptyList()
        if (isTerminateResponse(lastMessage.content)) return emptyList()
        if (lastMessage.mentions.isEmpty()) return emptyList()

        val byId = room.members.filterNot { it.muted }.associateBy { it.memberId }
        return lastMessage.mentions
            .asSequence()
            .filter { it != lastMessage.senderId && it !in queuedIds }
            .mapNotNull { byId[it] }
            .distinctBy { it.memberId }
            .toList()
    }

    /**
     * Builds the incremental prompt delivered to [target] for [roundIndex].
     *
     * Only projects room messages with `roomSeq > target.lastSeenSeq` (avoiding redundant replay
     * of older turns while keeping each persistent model session synchronized with peer opinions).
     * Always includes `[Room Round #$roundIndex | seq $latestSeq]` so providers with content-hash
     * message deduplication (such as Codex) never drop repeated user inputs.
     */
    fun buildProjectedPrompt(
        room: TeamRoomRecord,
        target: TeamRoomMember,
        messages: List<TeamRoomMessage>,
        roundIndex: Int,
        isFirstTurnForMember: Boolean,
        roleInstructions: String = "",
    ): String {
        val delta = messages
            .asSequence()
            .filter { it.roomId == room.roomId && it.roomSeq > target.lastSeenSeq }
            .sortedBy { it.roomSeq }
            .toList()
            .let { list ->
                if (isFirstTurnForMember && list.size > MAX_FIRST_TURN_HISTORY) {
                    list.takeLast(MAX_FIRST_TURN_HISTORY)
                } else {
                    list
                }
            }

        val latestSeq = delta.lastOrNull()?.roomSeq ?: room.nextMessageSeq
        val sb = StringBuilder()
        sb.append("[Group Chat Room: ").append(room.title.ifBlank { room.roomId })
            .append(" | Round #").append(roundIndex)
            .append(" | seq ").append(latestSeq).append("]\n")

        if (isFirstTurnForMember) {
            val roster = room.members.joinToString(", ") { m ->
                val label = m.displayName.ifBlank { m.memberId }
                "$label (@${m.memberId}, ${m.agentKind.ifBlank { "MODEL" }})"
            }
            sb.append("You are participating as **")
                .append(target.displayName.ifBlank { target.memberId })
                .append("** (@").append(target.memberId).append(") in a multi-model team group chat.\n")
            if (roster.isNotBlank()) {
                sb.append("Participants: ").append(roster).append('\n')
            }
            sb.append("Routing policy: ").append(room.routingPolicy.name).append(".\n")
            sb.append(
                "Guidelines: Share your own concise, substantive perspective based on your expertise. " +
                    "Do not repeat what teammates already covered. Reply with exactly [PASS] if you have nothing new to add. " +
                    "Do not paste raw internal tool logs into the group chat."
            )
            if (room.routingPolicy == RoomRoutingPolicy.AUTO_RELAY) {
                sb.append(" You may @mention another teammate (e.g. @member_id) if you want their follow-up, or include [TERMINATE] once consensus is reached.")
            }
            sb.append('\n')
            val trimmedInstructions = roleInstructions.trim()
            if (trimmedInstructions.isNotEmpty()) {
                sb.append("Role instructions:\n").append(trimmedInstructions.take(2_000)).append('\n')
            }
            sb.append('\n')
        }

        if (delta.isEmpty()) {
            sb.append("No new messages since your last turn. Share any final thoughts or reply [PASS].")
        } else {
            sb.append("New messages in room:\n")
            for (msg in delta) {
                val label = msg.senderName.ifBlank { msg.senderId }
                val content = msg.content.trim().let {
                    if (it.length > MAX_PROJECTED_MESSAGE_CHARS) {
                        it.take(MAX_PROJECTED_MESSAGE_CHARS) + " … [truncated]"
                    } else {
                        it
                    }
                }
                sb.append("- [").append(label).append(" (@").append(msg.senderId).append(")]: ")
                    .append(content).append('\n')
            }
            sb.append("\nRespond as ").append(target.displayName.ifBlank { target.memberId }).append(':')
        }
        return sb.toString().trim()
    }
}

/** Result of a single Group Chat member speaking turn. */
data class GroupChatTurnOutcome(
    val status: TeamSessionStatus,
    val content: String,
    val sessionId: String? = null,
)

/** Live UI-ready state of a Group Chat room (mirrors `team-control-v1` + in-flight turn status). */
data class TeamGroupChatRoomState(
    val room: TeamRoomRecord,
    val messages: List<TeamRoomMessage> = emptyList(),
    val isRunning: Boolean = false,
    val memberPhases: Map<String, TeamSessionStatus> = emptyMap(),
    val lastError: String? = null,
)

/**
 * Abstraction for persisting Group Chat room state & messages (backed by Rust `team-control-v1`
 * in production, with an automatic in-memory fallback when offline/remote or in unit tests).
 */
interface GroupChatStore {
    suspend fun upsertRoom(
        roomId: String,
        title: String,
        mode: TeamRoomMode,
        routingPolicy: RoomRoutingPolicy,
        maxAutoRounds: Int,
        members: List<TeamRoomMember>,
    ): TeamRoomRecord

    suspend fun postMessage(
        roomId: String,
        senderId: String,
        senderName: String,
        senderKind: String,
        content: String,
        mentions: List<String>,
        replyTo: String?,
        roundIndex: Int,
    ): TeamRoomMessage

    suspend fun setActiveSpeaker(roomId: String, activeSpeakerId: String?): TeamRoomRecord?

    suspend fun updateMemberCursor(
        roomId: String,
        memberId: String,
        sessionId: String? = null,
        lastSeenSeq: Long? = null,
        muted: Boolean? = null,
    ): TeamRoomRecord?

    suspend fun clearMessages(roomId: String): Boolean
    suspend fun deleteRoom(roomId: String): Boolean
}

/**
 * Abstraction for driving a Group Chat member's persistent model session across the 5 native
 * agents (AGY, Codex, Claude, OpenCode, DSH) + generic ACP.
 */
interface GroupChatMemberDriver {
    suspend fun runMemberTurn(
        roomId: String,
        member: TeamRoomMember,
        prompt: String,
        workspace: String,
        cwd: String,
        onPhase: suspend (TeamSessionStatus) -> Unit,
    ): GroupChatTurnOutcome

    suspend fun cancelMember(roomId: String, memberId: String): Boolean
    suspend fun closeRoom(roomId: String)
}

/**
 * Fallback/in-memory [GroupChatStore] used when `team-control-v1` is unavailable (remote endpoint,
 * legacy bridge) or during pure-JVM unit tests.
 */
class InMemoryGroupChatStore(
    private val clockMs: () -> Long = System::currentTimeMillis,
) : GroupChatStore {
    private val lock = Mutex()
    private val rooms = LinkedHashMap<String, TeamRoomRecord>()
    private val messages = mutableListOf<TeamRoomMessage>()

    override suspend fun upsertRoom(
        roomId: String,
        title: String,
        mode: TeamRoomMode,
        routingPolicy: RoomRoutingPolicy,
        maxAutoRounds: Int,
        members: List<TeamRoomMember>,
    ): TeamRoomRecord = lock.withLock {
        val now = clockMs()
        val prev = rooms[roomId]
        val prevMembers = prev?.members?.associateBy { it.memberId }.orEmpty()
        val merged = members.map { m ->
            val old = prevMembers[m.memberId]
            if (old != null) {
                m.copy(
                    sessionId = m.sessionId ?: old.sessionId,
                    lastSeenSeq = if (m.lastSeenSeq == 0L) old.lastSeenSeq else m.lastSeenSeq,
                )
            } else {
                m
            }
        }
        val record = TeamRoomRecord(
            roomId = roomId,
            title = title,
            mode = mode,
            routingPolicy = routingPolicy,
            maxAutoRounds = maxAutoRounds.coerceIn(1, 20),
            members = merged,
            activeSpeakerId = prev?.activeSpeakerId,
            nextMessageSeq = prev?.nextMessageSeq ?: 0L,
            createdAtMs = prev?.createdAtMs ?: now,
            updatedAtMs = now,
        )
        rooms[roomId] = record
        record
    }

    override suspend fun postMessage(
        roomId: String,
        senderId: String,
        senderName: String,
        senderKind: String,
        content: String,
        mentions: List<String>,
        replyTo: String?,
        roundIndex: Int,
    ): TeamRoomMessage = lock.withLock {
        val now = clockMs()
        val room = rooms.getOrPut(roomId) {
            TeamRoomRecord(roomId = roomId, createdAtMs = now, updatedAtMs = now)
        }
        val nextSeq = room.nextMessageSeq + 1L
        rooms[roomId] = room.copy(nextMessageSeq = nextSeq, updatedAtMs = now)
        val msg = TeamRoomMessage(
            messageId = "rm-$roomId-$nextSeq-$now",
            roomId = roomId,
            roomSeq = nextSeq,
            senderId = senderId,
            senderName = senderName,
            senderKind = senderKind,
            content = content,
            mentions = mentions,
            replyTo = replyTo,
            roundIndex = roundIndex,
            createdAtMs = now,
        )
        messages.add(msg)
        msg
    }

    override suspend fun setActiveSpeaker(roomId: String, activeSpeakerId: String?): TeamRoomRecord? =
        lock.withLock {
            val room = rooms[roomId] ?: return@withLock null
            val updated = room.copy(activeSpeakerId = activeSpeakerId, updatedAtMs = clockMs())
            rooms[roomId] = updated
            updated
        }

    override suspend fun updateMemberCursor(
        roomId: String,
        memberId: String,
        sessionId: String?,
        lastSeenSeq: Long?,
        muted: Boolean?,
    ): TeamRoomRecord? = lock.withLock {
        val room = rooms[roomId] ?: return@withLock null
        val updatedMembers = room.members.map { m ->
            if (m.memberId != memberId) {
                m
            } else {
                m.copy(
                    sessionId = if (sessionId != null) sessionId.trim().takeIf { it.isNotEmpty() } else m.sessionId,
                    lastSeenSeq = lastSeenSeq?.coerceAtLeast(m.lastSeenSeq) ?: m.lastSeenSeq,
                    muted = muted ?: m.muted,
                )
            }
        }
        val updated = room.copy(members = updatedMembers, updatedAtMs = clockMs())
        rooms[roomId] = updated
        updated
    }

    override suspend fun clearMessages(roomId: String): Boolean = lock.withLock {
        messages.removeAll { it.roomId == roomId }
        val room = rooms[roomId] ?: return@withLock false
        rooms[roomId] = room.copy(
            members = room.members.map { it.copy(lastSeenSeq = 0L) },
            activeSpeakerId = null,
            updatedAtMs = clockMs(),
        )
        true
    }

    override suspend fun deleteRoom(roomId: String): Boolean = lock.withLock {
        messages.removeAll { it.roomId == roomId }
        rooms.remove(roomId) != null
    }
}

/**
 * Rust `team-control-v1`-backed [GroupChatStore] with automatic fallback to [InMemoryGroupChatStore]
 * whenever the local bridge is inactive or offline.
 */
class RustGroupChatStore(
    private val client: TeamControlClient,
    private val fallback: InMemoryGroupChatStore = InMemoryGroupChatStore(),
) : GroupChatStore {
    override suspend fun upsertRoom(
        roomId: String,
        title: String,
        mode: TeamRoomMode,
        routingPolicy: RoomRoutingPolicy,
        maxAutoRounds: Int,
        members: List<TeamRoomMember>,
    ): TeamRoomRecord {
        val persisted = if (client.isActive()) {
            client.upsertRoom(
                roomId = roomId,
                title = title,
                mode = mode,
                routingPolicy = routingPolicy,
                maxAutoRounds = maxAutoRounds,
                members = members,
            )
        } else {
            null
        }
        val local = fallback.upsertRoom(roomId, title, mode, routingPolicy, maxAutoRounds, members)
        return persisted ?: local
    }

    override suspend fun postMessage(
        roomId: String,
        senderId: String,
        senderName: String,
        senderKind: String,
        content: String,
        mentions: List<String>,
        replyTo: String?,
        roundIndex: Int,
    ): TeamRoomMessage {
        val persisted = if (client.isActive()) {
            client.postRoomMessage(
                roomId = roomId,
                senderId = senderId,
                senderName = senderName,
                senderKind = senderKind,
                content = content,
                mentions = mentions,
                replyTo = replyTo,
                roundIndex = roundIndex,
            )
        } else {
            null
        }
        val local = fallback.postMessage(
            roomId, senderId, senderName, senderKind, content, mentions, replyTo, roundIndex,
        )
        return persisted ?: local
    }

    override suspend fun setActiveSpeaker(roomId: String, activeSpeakerId: String?): TeamRoomRecord? {
        val persisted = if (client.isActive()) {
            client.setRoomSpeaker(roomId, activeSpeakerId)
        } else {
            null
        }
        val local = fallback.setActiveSpeaker(roomId, activeSpeakerId)
        return persisted ?: local
    }

    override suspend fun updateMemberCursor(
        roomId: String,
        memberId: String,
        sessionId: String?,
        lastSeenSeq: Long?,
        muted: Boolean?,
    ): TeamRoomRecord? {
        val persisted = if (client.isActive()) {
            client.updateRoomMemberCursor(roomId, memberId, sessionId, lastSeenSeq, muted)
        } else {
            null
        }
        val local = fallback.updateMemberCursor(roomId, memberId, sessionId, lastSeenSeq, muted)
        return persisted ?: local
    }

    override suspend fun clearMessages(roomId: String): Boolean {
        if (client.isActive()) {
            client.clearRoomMessages(roomId)
        }
        return fallback.clearMessages(roomId)
    }

    override suspend fun deleteRoom(roomId: String): Boolean {
        if (client.isActive()) {
            client.deleteRoom(roomId)
        }
        return fallback.deleteRoom(roomId)
    }
}

/**
 * Multi-model Group Chat runtime coordinator.
 *
 * Orchestrates user messages into turn-based discussions across selected (or all enabled) team
 * models, backed by the unified `team-control-v1` control plane. Supports:
 * - Dynamic room creation/configuration (members, routing policy, auto-round budget)
 * - Turn-by-turn opinion collection (`ROUND_ROBIN`, `MENTION_ONLY`, `AUTO_RELAY`)
 * - Incremental context projection (only unseen room messages per model)
 * - Immediate user interjection (cancels active speaker turn and starts fresh wave)
 * - Member mute/unmute, room clear, and clean room teardown
 */
class TeamGroupChatCoordinator(
    private val store: GroupChatStore,
    private val driver: GroupChatMemberDriver,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val roleInstructionsProvider: (memberId: String) -> String = { "" },
) {
    private val _rooms = MutableStateFlow<Map<String, TeamGroupChatRoomState>>(emptyMap())
    val rooms: StateFlow<Map<String, TeamGroupChatRoomState>> = _rooms.asStateFlow()

    private val roomMutexes = ConcurrentHashMap<String, Mutex>()
    private val activeWaveJobs = ConcurrentHashMap<String, Job>()
    private val activeSpeakers = ConcurrentHashMap<String, String>()

    private fun mutexFor(roomId: String): Mutex = roomMutexes.computeIfAbsent(roomId) { Mutex() }

    /** Hydrates local room state from a `team-control-v1` snapshot (e.g. after reconnect/restart). */
    fun hydrateFromSnapshot(
        snapshotRooms: List<TeamRoomRecord>,
        snapshotMessages: List<TeamRoomMessage>,
    ) {
        if (snapshotRooms.isEmpty()) return
        val groupedMessages = snapshotMessages.groupBy { it.roomId }
        _rooms.update { current ->
            val next = current.toMutableMap()
            for (room in snapshotRooms) {
                val existing = next[room.roomId]
                val msgs = groupedMessages[room.roomId]?.sortedBy { it.roomSeq } ?: existing?.messages.orEmpty()
                next[room.roomId] = TeamGroupChatRoomState(
                    room = room,
                    messages = msgs,
                    isRunning = existing?.isRunning == true,
                    memberPhases = existing?.memberPhases.orEmpty(),
                    lastError = existing?.lastError,
                )
            }
            next
        }
    }

    /** Creates or updates a Group Chat room with the chosen (or all enabled) team members. */
    suspend fun configureRoom(
        roomId: String,
        title: String,
        members: List<TeamRoomMember>,
        routingPolicy: RoomRoutingPolicy = RoomRoutingPolicy.ROUND_ROBIN,
        maxAutoRounds: Int = 6,
        mode: TeamRoomMode = TeamRoomMode.GROUP_CHAT,
    ): TeamRoomRecord = mutexFor(roomId).withLock {
        val record = store.upsertRoom(
            roomId = roomId,
            title = title,
            mode = mode,
            routingPolicy = routingPolicy,
            maxAutoRounds = maxAutoRounds.coerceIn(1, 20),
            members = members,
        )
        _rooms.update { current ->
            val prev = current[roomId]
            current + (roomId to TeamGroupChatRoomState(
                room = record,
                messages = prev?.messages.orEmpty(),
                isRunning = prev?.isRunning == true,
                memberPhases = prev?.memberPhases.orEmpty(),
                lastError = null,
            ))
        }
        record
    }

    /** Mutes or unmutes a specific member inside [roomId]. */
    suspend fun setMemberMuted(roomId: String, memberId: String, muted: Boolean): TeamRoomRecord? =
        mutexFor(roomId).withLock {
            val updated = store.updateMemberCursor(roomId, memberId, muted = muted) ?: return@withLock null
            updateRoomRecordInState(roomId, updated)
            updated
        }

    /**
     * Immediately interrupts any in-flight model turn in [roomId] (user interjection / Stop).
     */
    suspend fun interruptRoom(roomId: String) {
        val runningJob = activeWaveJobs.remove(roomId)
        val currentSpeaker = activeSpeakers.remove(roomId)
        if (currentSpeaker != null) {
            runCatching { driver.cancelMember(roomId, currentSpeaker) }
        }
        if (runningJob != null && runningJob.isActive) {
            runningJob.cancelAndJoin()
        }
        mutexFor(roomId).withLock {
            val updated = store.setActiveSpeaker(roomId, null)
            _rooms.update { current ->
                val state = current[roomId] ?: return@update current
                current + (roomId to state.copy(
                    room = updated ?: state.room.copy(activeSpeakerId = null),
                    isRunning = false,
                ))
            }
        }
    }

    /**
     * Posts a user message into [roomId] and launches the Group Chat discussion wave.
     *
     * If a previous wave is still running, it is immediately interrupted so the user always holds
     * instant priority over the floor.
     *
     * Returns the posted user [TeamRoomMessage] immediately while the discussion wave executes
     * asynchronously (callers can await the returned [Job] in tests or observe [rooms] in UI).
     */
    suspend fun sendUserMessage(
        roomId: String,
        content: String,
        workspace: String,
        cwd: String = workspace,
        senderName: String = "User",
    ): Pair<TeamRoomMessage, Job> {
        val trimmed = content.trim()
        require(trimmed.isNotEmpty()) { "Group chat message cannot be blank." }

        // User interjection immediately takes the floor.
        interruptRoom(roomId)

        var displacedJob: Job? = null
        val (userMsg, waveJob) = mutexFor(roomId).withLock {
            val currentRoom = _rooms.value[roomId]?.room
                ?: error("Group chat room not configured: $roomId")
            val mentions = GroupChatRouter.extractMentions(trimmed, currentRoom.members)
            val posted = store.postMessage(
                roomId = roomId,
                senderId = GroupChatRouter.USER_SENDER_ID,
                senderName = senderName,
                senderKind = GroupChatRouter.USER_SENDER_KIND,
                content = trimmed,
                mentions = mentions,
                replyTo = null,
                roundIndex = 0,
            )
            val updatedRoom = currentRoom.copy(nextMessageSeq = maxOf(currentRoom.nextMessageSeq, posted.roomSeq))
            _rooms.update { current ->
                val prev = current[roomId] ?: TeamGroupChatRoomState(room = updatedRoom)
                current + (roomId to prev.copy(
                    room = updatedRoom,
                    messages = prev.messages + posted,
                    isRunning = true,
                    lastError = null,
                ))
            }
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                runDiscussionWave(
                    roomId = updatedRoom.roomId,
                    waveJob = job,
                    triggerMessage = posted,
                    workspace = workspace,
                    cwd = cwd,
                )
            }
            displacedJob = activeWaveJobs.put(roomId, job)
            posted to job
        }

        displacedJob?.takeIf { it.isActive }?.cancelAndJoin()
        waveJob.start()
        return userMsg to waveJob
    }

    /** Clears room message history and resets all member cursors without deleting the room. */
    suspend fun clearRoom(roomId: String): Boolean {
        interruptRoom(roomId)
        driver.closeRoom(roomId)
        return mutexFor(roomId).withLock {
            val ok = store.clearMessages(roomId)
            _rooms.update { current ->
                val state = current[roomId] ?: return@update current
                current + (roomId to state.copy(
                    room = state.room.copy(
                        members = state.room.members.map { it.copy(lastSeenSeq = 0L, sessionId = null) },
                        activeSpeakerId = null,
                    ),
                    messages = emptyList(),
                    isRunning = false,
                    memberPhases = emptyMap(),
                    lastError = null,
                ))
            }
            ok
        }
    }

    /** Closes all live member sessions and removes [roomId] from the control plane. */
    suspend fun deleteRoom(roomId: String): Boolean {
        interruptRoom(roomId)
        driver.closeRoom(roomId)
        return mutexFor(roomId).withLock {
            val ok = store.deleteRoom(roomId)
            _rooms.update { it - roomId }
            ok
        }
    }

    private suspend fun runDiscussionWave(
        roomId: String,
        waveJob: Job,
        triggerMessage: TeamRoomMessage,
        workspace: String,
        cwd: String,
    ) {
        val currentState = _rooms.value[roomId] ?: return
        val initialSpeakers = GroupChatRouter.selectInitialSpeakers(currentState.room, triggerMessage)
        if (initialSpeakers.isEmpty()) {
            finishWave(roomId, waveJob)
            return
        }

        val queue = ArrayDeque<TeamRoomMember>()
        initialSpeakers.forEach { queue.addLast(it) }
        val maxRounds = currentState.room.maxAutoRounds.coerceIn(1, 20)
        // Initial wave speakers count toward the wave; AUTO_RELAY follow-ups are bounded by maxRounds.
        var autoRelayRoundsUsed = 0
        var turnIndex = 0
        var lastReplyToId = triggerMessage.messageId

        try {
            while (queue.isNotEmpty()) {
                val speakerTemplate = queue.removeFirst()
                val latestState = _rooms.value[roomId] ?: break
                val liveSpeaker = latestState.room.members.firstOrNull { it.memberId == speakerTemplate.memberId }
                    ?: continue
                if (liveSpeaker.muted) continue

                turnIndex += 1
                activeSpeakers[roomId] = liveSpeaker.memberId
                store.setActiveSpeaker(roomId, liveSpeaker.memberId)?.let {
                    updateRoomRecordInState(roomId, it)
                }

                val isFirstTurn = liveSpeaker.sessionId.isNullOrBlank() && liveSpeaker.lastSeenSeq == 0L
                val prompt = GroupChatRouter.buildProjectedPrompt(
                    room = latestState.room,
                    target = liveSpeaker,
                    messages = latestState.messages,
                    roundIndex = turnIndex,
                    isFirstTurnForMember = isFirstTurn,
                    roleInstructions = roleInstructionsProvider(liveSpeaker.memberId),
                )

                val latestSeqBeforeTurn = latestState.messages.maxOfOrNull { it.roomSeq }
                    ?: latestState.room.nextMessageSeq

                setMemberPhase(roomId, liveSpeaker.memberId, TeamSessionStatus.RUNNING)
                val outcome = try {
                    driver.runMemberTurn(
                        roomId = roomId,
                        member = liveSpeaker,
                        prompt = prompt,
                        workspace = workspace,
                        cwd = cwd,
                        onPhase = { phase -> setMemberPhase(roomId, liveSpeaker.memberId, phase) },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    GroupChatTurnOutcome(
                        status = TeamSessionStatus.FAILED,
                        content = t.message?.takeIf { it.isNotBlank() } ?: "Member turn failed",
                    )
                }
                setMemberPhase(roomId, liveSpeaker.memberId, outcome.status)

                if (outcome.status == TeamSessionStatus.CANCELLED) {
                    break
                }

                val rawContent = outcome.content.trim()
                val terminated = GroupChatRouter.isTerminateResponse(rawContent)
                val passed = outcome.status == TeamSessionStatus.COMPLETED && GroupChatRouter.isPassResponse(rawContent)
                val cleanContent = GroupChatRouter.stripControlSentinels(rawContent)

                var postedMessage: TeamRoomMessage? = null
                if (!passed && cleanContent.isNotEmpty()) {
                    val roomAfterTurn = _rooms.value[roomId]?.room ?: latestState.room
                    val mentions = GroupChatRouter.extractMentions(cleanContent, roomAfterTurn.members)
                    val posted = store.postMessage(
                        roomId = roomId,
                        senderId = liveSpeaker.memberId,
                        senderName = liveSpeaker.displayName.ifBlank { liveSpeaker.memberId },
                        senderKind = liveSpeaker.agentKind.ifBlank { "MODEL" },
                        content = cleanContent,
                        mentions = mentions,
                        replyTo = lastReplyToId,
                        roundIndex = turnIndex,
                    )
                    postedMessage = posted
                    lastReplyToId = posted.messageId
                    _rooms.update { current ->
                        val st = current[roomId] ?: return@update current
                        current + (roomId to st.copy(
                            room = st.room.copy(nextMessageSeq = maxOf(st.room.nextMessageSeq, posted.roomSeq)),
                            messages = st.messages + posted,
                        ))
                    }
                } else if (outcome.status == TeamSessionStatus.FAILED) {
                    _rooms.update { current ->
                        val st = current[roomId] ?: return@update current
                        current + (roomId to st.copy(
                            lastError = "${liveSpeaker.displayName.ifBlank { liveSpeaker.memberId }}: ${rawContent.ifBlank { "failed" }}",
                        ))
                    }
                }

                val newCursorSeq = if (outcome.status == TeamSessionStatus.COMPLETED) {
                    postedMessage?.roomSeq ?: latestSeqBeforeTurn
                } else {
                    null
                }
                if (newCursorSeq != null || !outcome.sessionId.isNullOrBlank()) {
                    store.updateMemberCursor(
                        roomId = roomId,
                        memberId = liveSpeaker.memberId,
                        sessionId = outcome.sessionId,
                        lastSeenSeq = newCursorSeq,
                    )?.let { updateRoomRecordInState(roomId, it) }
                }

                if (terminated) {
                    break
                }

                // In AUTO_RELAY mode, allow @mentioned peers to follow up within maxAutoRounds.
                if (postedMessage != null && outcome.status == TeamSessionStatus.COMPLETED) {
                    val roomNow = _rooms.value[roomId]?.room ?: latestState.room
                    val remaining = (maxRounds - autoRelayRoundsUsed).coerceAtLeast(0)
                    val queuedIds = queue.mapTo(HashSet()) { it.memberId }
                    val followUps = GroupChatRouter.selectFollowUpSpeakers(
                        room = roomNow,
                        lastMessage = postedMessage,
                        queuedIds = queuedIds,
                        remainingAutoRounds = remaining,
                    )
                    for (nextMember in followUps) {
                        if (autoRelayRoundsUsed >= maxRounds) break
                        queue.addLast(nextMember)
                        autoRelayRoundsUsed += 1
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                finishWave(roomId, waveJob)
            }
        }
    }

    private suspend fun finishWave(roomId: String, waveJob: Job) {
        val removed = activeWaveJobs.remove(roomId, waveJob)
        if (!removed && activeWaveJobs[roomId] != null) {
            // A newer wave already owns this room; never clobber its speaker or running flag.
            return
        }
        activeSpeakers.remove(roomId)
        val updated = runCatching { store.setActiveSpeaker(roomId, null) }.getOrNull()
        _rooms.update { current ->
            val state = current[roomId] ?: return@update current
            current + (roomId to state.copy(
                room = updated ?: state.room.copy(activeSpeakerId = null),
                isRunning = false,
            ))
        }
    }

    private fun updateRoomRecordInState(roomId: String, updated: TeamRoomRecord) {
        _rooms.update { current ->
            val prev = current[roomId] ?: TeamGroupChatRoomState(room = updated)
            current + (roomId to prev.copy(room = updated))
        }
    }

    private fun setMemberPhase(roomId: String, memberId: String, phase: TeamSessionStatus) {
        _rooms.update { current ->
            val prev = current[roomId] ?: return@update current
            current + (roomId to prev.copy(memberPhases = prev.memberPhases + (memberId to phase)))
        }
    }
}

/**
 * Production [GroupChatMemberDriver] wired into [NativeTeamRuntime].
 *
 * Drives all 5 native providers (AGY, Codex, Claude, OpenCode, DSH) + generic ACP directly via
 * [NativeTeamProvider.prepare], maintaining persistent [NativeTeamChild] sessions per
 * `(roomId, memberId)` and mirroring member node lifecycle into Rust `team-control-v1`.
 *
 * Honors all provider-specific invariants:
 * 1. Sets `readOnly = provider.capabilities.supportsReadOnly` (AGY Hub & ACP refuse `readOnly = true`).
 * 2. Launches `awaitNextTurn` with [CoroutineStart.UNDISPATCHED] BEFORE calling `message(..., QUEUE)`
 *    to eliminate turn-start subscription races on OpenCode, DSH, and ACP.
 * 3. Transparently re-prepares a fresh [NativeTeamChild] if a prior session closed (e.g., Claude
 *    socket teardown after an interrupted turn) or `message()` returns `false`.
 */
internal class NativeGroupChatDriver(
    private val bindingFactory: (workspace: String, cwd: String) -> TeamRuntimeBinding?,
    private val profileResolver: suspend (binding: TeamRuntimeBinding, member: TeamRoomMember) -> Pair<NativeTeamProvider, TeamMemberProfile>?,
    private val controlClient: TeamControlClient,
    private val scope: CoroutineScope,
) : GroupChatMemberDriver {

    private data class MemberHandle(
        val child: NativeTeamChild,
        val provider: NativeTeamProvider,
        val profile: TeamMemberProfile,
        val workspace: String,
        val cwd: String,
    )

    private val handles = ConcurrentHashMap<String, MemberHandle>()
    private val memberLocks = ConcurrentHashMap<String, Mutex>()

    private fun key(roomId: String, memberId: String): String = "$roomId::$memberId"
    private fun lockFor(key: String): Mutex = memberLocks.computeIfAbsent(key) { Mutex() }

    override suspend fun runMemberTurn(
        roomId: String,
        member: TeamRoomMember,
        prompt: String,
        workspace: String,
        cwd: String,
        onPhase: suspend (TeamSessionStatus) -> Unit,
    ): GroupChatTurnOutcome {
        val handleKey = key(roomId, member.memberId)
        return lockFor(handleKey).withLock {
            val binding = bindingFactory(workspace, cwd)
                ?: return@withLock GroupChatTurnOutcome(
                    status = TeamSessionStatus.FAILED,
                    content = "Local runtime is unavailable for group chat.",
                )

            val existing = handles[handleKey]?.takeIf { it.workspace == workspace && it.cwd == cwd }
            if (existing != null) {
                val continued = tryContinueExisting(roomId, member, existing, prompt, onPhase)
                if (continued != null) {
                    return@withLock continued
                }
                // Stale/closed session — tear down and transparently re-prepare below.
                handles.remove(handleKey, existing)
                withContext(NonCancellable) { runCatching { existing.child.close() } }
            }

            val resolved = profileResolver(binding, member)
                ?: return@withLock GroupChatTurnOutcome(
                    status = TeamSessionStatus.FAILED,
                    content = "No available provider/profile for ${member.displayName.ifBlank { member.memberId }} (${member.agentKind}).",
                )
            val (provider, profile) = resolved

            val spawnReq = TeamChildSpawnRequest(
                parentSessionId = roomId,
                rootSessionId = roomId,
                depth = 1,
                profile = profile,
                title = member.displayName.ifBlank { profile.displayName },
                prompt = prompt,
                worktreePath = cwd.takeIf { it.isNotBlank() && it != workspace },
                dotImMode = true,
                // CRITICAL: AGY Hub & ACP throw TeamDispatchRefused when readOnly = true.
                readOnly = provider.capabilities.supportsReadOnly,
                attemptId = UUID.randomUUID().toString(),
            )

            val child = provider.prepare(binding, spawnReq)
            val newHandle = MemberHandle(
                child = child,
                provider = provider,
                profile = profile,
                workspace = workspace,
                cwd = cwd,
            )
            handles[handleKey] = newHandle

            mirrorNodeUpsert(roomId, child.id, member, profile, provider, spawnReq.readOnly)

            val phaseBridge: suspend (TeamSessionStatus) -> Unit = { phase ->
                onPhase(phase)
                mirrorNodePhase(child.id, phase)
            }

            val outcome = try {
                child.run(prompt, phaseBridge)
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    handles.remove(handleKey, newHandle)
                    runCatching { child.cancel() }
                    runCatching { child.close() }
                    mirrorNodeTurnFinished(child.id, TeamSessionStatus.CANCELLED, "Interrupted by user")
                }
                throw e
            }

            mirrorNodeTurnFinished(child.id, outcome.status, outcome.summary)
            if (outcome.status != TeamSessionStatus.COMPLETED) {
                handles.remove(handleKey, newHandle)
                withContext(NonCancellable) { runCatching { child.close() } }
            }
            GroupChatTurnOutcome(
                status = outcome.status,
                content = outcome.summary,
                sessionId = child.id,
            )
        }
    }

    private suspend fun tryContinueExisting(
        roomId: String,
        member: TeamRoomMember,
        handle: MemberHandle,
        prompt: String,
        onPhase: suspend (TeamSessionStatus) -> Unit,
    ): GroupChatTurnOutcome? {
        val phaseBridge: suspend (TeamSessionStatus) -> Unit = { phase ->
            onPhase(phase)
            mirrorNodePhase(handle.child.id, phase)
        }

        // CRITICAL: Start `awaitNextTurn` with UNDISPATCHED before `message()` so OpenCode, DSH,
        // and ACP subscribe to their turn-start event stream before the prompt is dispatched.
        val nextTurnDeferred = scope.async(start = CoroutineStart.UNDISPATCHED) {
            try {
                handle.child.awaitNextTurn(phaseBridge)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }

        val delivered = try {
            handle.child.message(prompt, TeamDeliveryMode.QUEUE)
        } catch (e: CancellationException) {
            nextTurnDeferred.cancel()
            throw e
        } catch (_: Throwable) {
            false
        }

        if (!delivered) {
            nextTurnDeferred.cancel()
            return null
        }

        mirrorNodePhase(handle.child.id, TeamSessionStatus.RUNNING)
        val outcome = try {
            nextTurnDeferred.await()
        } catch (e: CancellationException) {
            nextTurnDeferred.cancel()
            withContext(NonCancellable) {
                handles.remove(key(roomId, member.memberId), handle)
                runCatching { handle.child.cancel() }
                runCatching { handle.child.close() }
                mirrorNodeTurnFinished(handle.child.id, TeamSessionStatus.CANCELLED, "Interrupted by user")
            }
            throw e
        } ?: return null

        mirrorNodeTurnFinished(handle.child.id, outcome.status, outcome.summary)
        if (outcome.status != TeamSessionStatus.COMPLETED) {
            handles.remove(key(roomId, member.memberId), handle)
            withContext(NonCancellable) { runCatching { handle.child.close() } }
        }
        return GroupChatTurnOutcome(
            status = outcome.status,
            content = outcome.summary,
            sessionId = handle.child.id,
        )
    }

    override suspend fun cancelMember(roomId: String, memberId: String): Boolean {
        val handle = handles[key(roomId, memberId)] ?: return false
        return runCatching { handle.child.cancel() }.getOrDefault(false)
    }

    override suspend fun closeRoom(roomId: String) {
        val prefix = "$roomId::"
        val toClose = handles.entries.filter { it.key.startsWith(prefix) }
        for ((k, handle) in toClose) {
            if (handles.remove(k, handle)) {
                withContext(NonCancellable) {
                    runCatching { handle.child.cancel() }
                    runCatching { handle.child.close() }
                }
            }
        }
        if (controlClient.isActive()) {
            runCatching { controlClient.closeRoot(roomId) }
        }
    }

    private suspend fun mirrorNodeUpsert(
        roomId: String,
        sessionId: String,
        member: TeamRoomMember,
        profile: TeamMemberProfile,
        provider: NativeTeamProvider,
        readOnly: Boolean,
    ) {
        if (!controlClient.isActive()) return
        runCatching {
            controlClient.upsertNode(
                sessionId = sessionId,
                rootSessionId = roomId,
                parentSessionId = roomId,
                depth = 1,
                profileId = profile.id,
                agentKind = profile.agentKind.name,
                modelId = profile.modelId,
                title = member.displayName.ifBlank { profile.displayName },
                status = TeamControlNodeStatus.RUNNING,
                readOnly = readOnly,
                capabilities = TeamControlCapabilities(
                    readOnly = provider.capabilities.supportsReadOnly,
                    worktree = provider.capabilities.supportsWorktree,
                    steer = provider.capabilities.supportsSteer,
                    queue = provider.capabilities.supportsQueue,
                    interrupt = provider.capabilities.supportsInterrupt,
                    multiHop = provider.capabilities.supportsMultiHop,
                ),
            )
        }
    }

    private suspend fun mirrorNodePhase(sessionId: String, status: TeamSessionStatus) {
        if (!controlClient.isActive()) return
        runCatching {
            controlClient.updateNodePhase(
                sessionId = sessionId,
                status = status.toControlStatus(),
            )
        }
    }

    private suspend fun mirrorNodeTurnFinished(
        sessionId: String,
        status: TeamSessionStatus,
        summary: String,
    ) {
        if (!controlClient.isActive()) return
        runCatching {
            controlClient.turnFinished(
                sessionId = sessionId,
                status = status.toControlStatus(),
                summary = summary,
                immediateWake = false,
                suppressWakeup = true,
            )
        }
    }
}

private fun TeamSessionStatus.toControlStatus(): TeamControlNodeStatus = when (this) {
    TeamSessionStatus.PENDING -> TeamControlNodeStatus.PENDING
    TeamSessionStatus.RUNNING -> TeamControlNodeStatus.RUNNING
    TeamSessionStatus.IDLE -> TeamControlNodeStatus.IDLE
    TeamSessionStatus.WAITING_APPROVAL -> TeamControlNodeStatus.WAITING_APPROVAL
    TeamSessionStatus.WAITING_INPUT -> TeamControlNodeStatus.WAITING_INPUT
    TeamSessionStatus.CANCEL_REQUESTED -> TeamControlNodeStatus.CANCEL_REQUESTED
    TeamSessionStatus.COMPLETED -> TeamControlNodeStatus.COMPLETED
    TeamSessionStatus.FAILED,
    TeamSessionStatus.REJECTED,
    TeamSessionStatus.UNCONFIRMED -> TeamControlNodeStatus.FAILED
    TeamSessionStatus.CANCELLED -> TeamControlNodeStatus.CANCELLED
}

/** Convenience helper converting a discovered [TeamMemberProfile] into a [TeamRoomMember]. */
fun TeamMemberProfile.toRoomMember(): TeamRoomMember = TeamRoomMember(
    memberId = id,
    profileId = id,
    agentKind = agentKind.name,
    modelId = modelId,
    displayName = displayName.ifBlank { id },
)
