package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Single unified Kotlin client, wire models, and process-wide live channel for the headless Rust
 * `team-control-v1` control plane (`RustPublicServices.teamControl*` & `localTeamControlEvents`).
 *
 * Shared by both runtime orchestration (`agent-providers`) and UI surfaces (`feature-chat` Team Dot
 * and Chat local team status) so the entire app maintains exactly ONE WebSocket connection, ONE
 * monotonic `(epoch, seq)` cursor, and ONE canonical snapshot/health state.
 */
enum class TeamControlNodeStatus {
    PENDING,
    RUNNING,
    IDLE,
    WAITING_APPROVAL,
    WAITING_INPUT,
    COMPLETED,
    FAILED,
    CANCEL_REQUESTED,
    CANCELLED,
    INTERRUPTED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED || this == INTERRUPTED

    val isActive: Boolean
        get() = !isTerminal

    companion object {
        fun fromWire(value: String?): TeamControlNodeStatus = when (value?.trim()?.uppercase()) {
            "PENDING" -> PENDING
            "RUNNING" -> RUNNING
            "IDLE" -> IDLE
            "WAITING_APPROVAL" -> WAITING_APPROVAL
            "WAITING_INPUT" -> WAITING_INPUT
            "COMPLETED" -> COMPLETED
            "FAILED" -> FAILED
            "CANCEL_REQUESTED" -> CANCEL_REQUESTED
            "CANCELLED" -> CANCELLED
            "INTERRUPTED" -> INTERRUPTED
            else -> PENDING
        }
    }
}

enum class TeamControlDeliveryMode {
    QUEUE,
    STEER,
    INTERRUPT;

    companion object {
        fun fromWire(value: String?): TeamControlDeliveryMode = when (value?.trim()?.uppercase()) {
            "STEER" -> STEER
            "INTERRUPT" -> INTERRUPT
            else -> QUEUE
        }
    }
}

enum class TeamControlMailboxStatus {
    QUEUED,
    HELD,
    DISPATCHING,
    DELIVERED,
    CANCELLED;

    companion object {
        fun fromWire(value: String?): TeamControlMailboxStatus = when (value?.trim()?.uppercase()) {
            "HELD" -> HELD
            "DISPATCHING" -> DISPATCHING
            "DELIVERED" -> DELIVERED
            "CANCELLED" -> CANCELLED
            else -> QUEUED
        }
    }
}

enum class TeamControlTaskStatus {
    PENDING,
    IN_PROGRESS,
    BLOCKED,
    COMPLETED,
    FAILED,
    CANCELLED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED

    companion object {
        fun fromWire(value: String?): TeamControlTaskStatus = when (value?.trim()?.uppercase()) {
            "IN_PROGRESS" -> IN_PROGRESS
            "BLOCKED" -> BLOCKED
            "COMPLETED" -> COMPLETED
            "FAILED" -> FAILED
            "CANCELLED" -> CANCELLED
            else -> PENDING
        }
    }
}

data class TeamControlCapabilities(
    val readOnly: Boolean = true,
    val worktree: Boolean = true,
    val steer: Boolean = true,
    val queue: Boolean = true,
    val interrupt: Boolean = true,
    val multiHop: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("read_only", readOnly)
        .put("worktree", worktree)
        .put("steer", steer)
        .put("queue", queue)
        .put("interrupt", interrupt)
        .put("multi_hop", multiHop)

    companion object {
        fun fromJson(obj: JSONObject?): TeamControlCapabilities {
            if (obj == null) return TeamControlCapabilities()
            return TeamControlCapabilities(
                readOnly = obj.optBoolean("read_only", true),
                worktree = obj.optBoolean("worktree", true),
                steer = obj.optBoolean("steer", true),
                queue = obj.optBoolean("queue", true),
                interrupt = obj.optBoolean("interrupt", true),
                multiHop = obj.optBoolean("multi_hop", true),
            )
        }
    }
}

data class TeamControlCheckpoint(
    val checkpointId: String,
    val workspace: String,
    val turn: Int,
    val label: String?,
    val createdAtMs: Long,
) {
    companion object {
        fun fromJson(obj: JSONObject): TeamControlCheckpoint = TeamControlCheckpoint(
            checkpointId = obj.optString("checkpoint_id"),
            workspace = obj.optString("workspace"),
            turn = obj.optInt("turn", 0),
            label = obj.optNullableString("label"),
            createdAtMs = obj.optLong("created_at_ms", 0L),
        )
    }
}

data class TeamControlNode(
    val sessionId: String,
    val rootSessionId: String,
    val parentSessionId: String?,
    val depth: Int,
    val profileId: String,
    val agentKind: String,
    val modelId: String,
    val title: String,
    val status: TeamControlNodeStatus,
    val turnCount: Int,
    val readOnly: Boolean,
    val worktreePath: String?,
    val bindingEpoch: String,
    val lastSummary: String,
    val error: String? = null,
    val capabilities: TeamControlCapabilities,
    val checkpoints: List<TeamControlCheckpoint>,
    val lastTriggeredBy: String?,
    val lastHeartbeatMs: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    val isInterrupted: Boolean
        get() = status == TeamControlNodeStatus.INTERRUPTED

    companion object {
        fun fromJson(obj: JSONObject): TeamControlNode {
            val cpArray = obj.optJSONArray("checkpoints")
            val checkpoints = buildList {
                if (cpArray != null) {
                    for (i in 0 until cpArray.length()) {
                        cpArray.optJSONObject(i)?.let { add(TeamControlCheckpoint.fromJson(it)) }
                    }
                }
            }
            return TeamControlNode(
                sessionId = obj.optString("session_id"),
                rootSessionId = obj.optString("root_session_id"),
                parentSessionId = obj.optNullableString("parent_session_id"),
                depth = obj.optInt("depth", 0),
                profileId = obj.optString("profile_id"),
                agentKind = obj.optString("agent_kind"),
                modelId = obj.optString("model_id"),
                title = obj.optString("title"),
                status = TeamControlNodeStatus.fromWire(obj.optString("status")),
                turnCount = obj.optInt("turn_count", 0),
                readOnly = obj.optBoolean("read_only", false),
                worktreePath = obj.optNullableString("worktree_path"),
                bindingEpoch = obj.optString("binding_epoch"),
                lastSummary = obj.optString("last_summary"),
                error = obj.optNullableString("error"),
                capabilities = TeamControlCapabilities.fromJson(obj.optJSONObject("capabilities")),
                checkpoints = checkpoints,
                lastTriggeredBy = obj.optNullableString("last_triggered_by"),
                lastHeartbeatMs = obj.optLong("last_heartbeat_ms", 0L),
                createdAtMs = obj.optLong("created_at_ms", 0L),
                updatedAtMs = obj.optLong("updated_at_ms", 0L),
            )
        }
    }
}

data class TeamControlMailboxMessage(
    val messageId: String,
    val recipientSessionId: String,
    val senderSessionId: String,
    val requestedMode: TeamControlDeliveryMode,
    val effectiveMode: TeamControlDeliveryMode,
    val body: String,
    val status: TeamControlMailboxStatus,
    val fromSubscription: Boolean,
    val sourceTurn: Int?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    companion object {
        fun fromJson(obj: JSONObject): TeamControlMailboxMessage = TeamControlMailboxMessage(
            messageId = obj.optString("message_id"),
            recipientSessionId = obj.optString("recipient_session_id"),
            senderSessionId = obj.optString("sender_session_id"),
            requestedMode = TeamControlDeliveryMode.fromWire(obj.optString("requested_mode")),
            effectiveMode = TeamControlDeliveryMode.fromWire(obj.optString("effective_mode")),
            body = obj.optString("body"),
            status = TeamControlMailboxStatus.fromWire(obj.optString("status")),
            fromSubscription = obj.optBoolean("from_subscription", false),
            sourceTurn = if (obj.has("source_turn") && !obj.isNull("source_turn")) obj.optInt("source_turn") else null,
            createdAtMs = obj.optLong("created_at_ms", 0L),
            updatedAtMs = obj.optLong("updated_at_ms", 0L),
        )
    }
}

data class TeamControlWakeupNotice(
    val childSessionId: String,
    val childTitle: String,
    val agentLabel: String,
    val status: String,
    val turns: Int,
    val readOnly: Boolean,
    val worktreePath: String?,
    val checkpointId: String?,
    val summary: String,
    val completedAtMs: Long,
) {
    companion object {
        fun fromJson(obj: JSONObject): TeamControlWakeupNotice = TeamControlWakeupNotice(
            childSessionId = obj.optString("child_session_id"),
            childTitle = obj.optString("child_title"),
            agentLabel = obj.optString("agent_label"),
            status = obj.optString("status"),
            turns = obj.optInt("turns", 0),
            readOnly = obj.optBoolean("read_only", false),
            worktreePath = obj.optNullableString("worktree_path"),
            checkpointId = obj.optNullableString("checkpoint_id"),
            summary = obj.optString("summary"),
            completedAtMs = obj.optLong("completed_at_ms", 0L),
        )
    }
}

data class TeamControlWakeupBatch(
    val parentSessionId: String,
    val firstEnqueuedMs: Long,
    val lastEnqueuedMs: Long,
    val notices: List<TeamControlWakeupNotice>,
) {
    companion object {
        fun fromJson(obj: JSONObject): TeamControlWakeupBatch {
            val arr = obj.optJSONArray("notices")
            val notices = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(TeamControlWakeupNotice.fromJson(it)) }
                    }
                }
            }
            return TeamControlWakeupBatch(
                parentSessionId = obj.optString("parent_session_id"),
                firstEnqueuedMs = obj.optLong("first_enqueued_ms", 0L),
                lastEnqueuedMs = obj.optLong("last_enqueued_ms", 0L),
                notices = notices,
            )
        }
    }
}

data class TeamControlSubscription(
    val subscriberSessionId: String,
    val targetSessionId: String,
    val boundToParent: Boolean,
    val lastNotifiedTurn: Int,
    val createdAtMs: Long,
) {
    companion object {
        fun fromJson(obj: JSONObject): TeamControlSubscription = TeamControlSubscription(
            subscriberSessionId = obj.optString("subscriber_session_id"),
            targetSessionId = obj.optString("target_session_id"),
            boundToParent = obj.optBoolean("bound_to_parent", true),
            lastNotifiedTurn = obj.optInt("last_notified_turn", 0),
            createdAtMs = obj.optLong("created_at_ms", 0L),
        )
    }
}

data class TeamControlTask(
    val taskId: String,
    val rootSessionId: String,
    val title: String,
    val description: String,
    val status: TeamControlTaskStatus,
    val priority: Int,
    val assignedSessionId: String?,
    val dependsOn: List<String>,
    val parentTaskId: String?,
    val handoffContext: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    companion object {
        fun fromJson(obj: JSONObject): TeamControlTask {
            val depsArr = obj.optJSONArray("depends_on")
            val deps = buildList {
                if (depsArr != null) {
                    for (i in 0 until depsArr.length()) {
                        depsArr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
            return TeamControlTask(
                taskId = obj.optString("task_id"),
                rootSessionId = obj.optString("root_session_id"),
                title = obj.optString("title"),
                description = obj.optString("description"),
                status = TeamControlTaskStatus.fromWire(obj.optString("status")),
                priority = obj.optInt("priority", 0),
                assignedSessionId = obj.optNullableString("assigned_session_id"),
                dependsOn = deps,
                parentTaskId = obj.optNullableString("parent_task_id"),
                handoffContext = obj.optNullableString("handoff_context"),
                createdAtMs = obj.optLong("created_at_ms", 0L),
                updatedAtMs = obj.optLong("updated_at_ms", 0L),
            )
        }
    }
}

data class TeamControlRecoveryStats(
    val recoveredNodes: Int = 0,
    val recoveredMessages: Int = 0,
    val recoveredTasks: Int = 0,
    val corruptBackupCreated: Boolean = false,
) {
    val hasRecovery: Boolean
        get() = recoveredNodes > 0 || recoveredMessages > 0 || recoveredTasks > 0 || corruptBackupCreated

    companion object {
        fun fromJson(obj: JSONObject?): TeamControlRecoveryStats {
            if (obj == null) return TeamControlRecoveryStats()
            return TeamControlRecoveryStats(
                recoveredNodes = obj.optInt("recovered_nodes", 0),
                recoveredMessages = obj.optInt("recovered_messages", 0),
                recoveredTasks = obj.optInt("recovered_tasks", 0),
                corruptBackupCreated = obj.optBoolean("corrupt_backup_created", false),
            )
        }
    }
}

data class TeamControlHealthState(
    val ready: Boolean,
    val epoch: String = "",
    val seq: Long = 0L,
    val totalNodes: Int = 0,
    val activeNodes: Int = 0,
    val queuedMessages: Int = 0,
    val heldMessages: Int = 0,
    val pendingWakeupBatches: Int = 0,
    val totalTasks: Int = 0,
    val readyTasks: Int = 0,
    val subscriptions: Int = 0,
    val dirty: Boolean = false,
    val busy: Boolean = false,
    val recovery: TeamControlRecoveryStats = TeamControlRecoveryStats(),
) {
    companion object {
        fun fromJson(
            obj: JSONObject?,
            previous: TeamControlHealthState? = null,
        ): TeamControlHealthState? {
            val body = obj?.optJSONObject("health") ?: obj ?: return null
            val busy = body.optBoolean("busy", false)
            if (busy && previous != null) {
                return previous.copy(
                    ready = body.optBoolean("ready", previous.ready),
                    busy = true,
                )
            }
            return TeamControlHealthState(
                ready = body.optBoolean("ready", false),
                epoch = body.optString("epoch"),
                seq = body.optLong("seq", 0L),
                totalNodes = body.optInt("total_nodes", 0),
                activeNodes = body.optInt("active_nodes", 0),
                queuedMessages = body.optInt("queued_messages", 0),
                heldMessages = body.optInt("held_messages", 0),
                pendingWakeupBatches = body.optInt("pending_wakeup_batches", 0),
                totalTasks = body.optInt("total_tasks", 0),
                readyTasks = body.optInt("ready_tasks", 0),
                subscriptions = body.optInt("subscriptions", 0),
                dirty = body.optBoolean("dirty", false),
                busy = busy,
                recovery = TeamControlRecoveryStats.fromJson(body.optJSONObject("recovery")),
            )
        }
    }
}


enum class TeamRoomMode {
    SUPERVISOR,
    GROUP_CHAT;

    companion object {
        fun fromWire(value: String?): TeamRoomMode = when (value?.trim()?.uppercase()) {
            "GROUP_CHAT" -> GROUP_CHAT
            else -> SUPERVISOR
        }
    }
}

enum class RoomRoutingPolicy {
    ROUND_ROBIN,
    MENTION_ONLY,
    AUTO_RELAY;

    companion object {
        fun fromWire(value: String?): RoomRoutingPolicy = when (value?.trim()?.uppercase()) {
            "MENTION_ONLY" -> MENTION_ONLY
            "AUTO_RELAY" -> AUTO_RELAY
            else -> ROUND_ROBIN
        }
    }
}

data class TeamRoomMember(
    val memberId: String,
    val profileId: String = "",
    val agentKind: String = "",
    val modelId: String = "",
    val displayName: String = "",
    val sessionId: String? = null,
    val lastSeenSeq: Long = 0L,
    val muted: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("member_id", memberId)
        .put("profile_id", profileId)
        .put("agent_kind", agentKind)
        .put("model_id", modelId)
        .put("display_name", displayName)
        .put("last_seen_seq", lastSeenSeq)
        .put("muted", muted)
        .apply {
            if (!sessionId.isNullOrBlank()) put("session_id", sessionId)
        }

    companion object {
        fun fromJson(obj: JSONObject): TeamRoomMember = TeamRoomMember(
            memberId = obj.optString("member_id"),
            profileId = obj.optString("profile_id"),
            agentKind = obj.optString("agent_kind"),
            modelId = obj.optString("model_id"),
            displayName = obj.optString("display_name"),
            sessionId = obj.optNullableString("session_id"),
            lastSeenSeq = obj.optLong("last_seen_seq", 0L),
            muted = obj.optBoolean("muted", false),
        )
    }
}

data class TeamRoomRecord(
    val roomId: String,
    val title: String = "",
    val mode: TeamRoomMode = TeamRoomMode.GROUP_CHAT,
    val routingPolicy: RoomRoutingPolicy = RoomRoutingPolicy.ROUND_ROBIN,
    val maxAutoRounds: Int = 6,
    val members: List<TeamRoomMember> = emptyList(),
    val activeSpeakerId: String? = null,
    val nextMessageSeq: Long = 0L,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
) {
    companion object {
        fun fromJson(obj: JSONObject): TeamRoomRecord = TeamRoomRecord(
            roomId = obj.optString("room_id"),
            title = obj.optString("title"),
            mode = TeamRoomMode.fromWire(obj.optString("mode")),
            routingPolicy = RoomRoutingPolicy.fromWire(obj.optString("routing_policy")),
            maxAutoRounds = obj.optInt("max_auto_rounds", 6),
            members = obj.optJSONArray("members").toObjectList(TeamRoomMember::fromJson),
            activeSpeakerId = obj.optNullableString("active_speaker_id"),
            nextMessageSeq = obj.optLong("last_seq", obj.optLong("next_message_seq", 0L)),
            createdAtMs = obj.optLong("created_at_ms", 0L),
            updatedAtMs = obj.optLong("updated_at_ms", 0L),
        )
    }
}

data class TeamRoomMessage(
    val messageId: String,
    val roomId: String,
    val roomSeq: Long,
    val senderId: String,
    val senderName: String = "",
    val senderKind: String = "",
    val content: String,
    val mentions: List<String> = emptyList(),
    val replyTo: String? = null,
    val roundIndex: Int = 0,
    val createdAtMs: Long = 0L,
) {
    companion object {
        fun fromJson(obj: JSONObject): TeamRoomMessage {
            val mentionsArr = obj.optJSONArray("mentions")
            val mentions = buildList {
                if (mentionsArr != null) {
                    for (i in 0 until mentionsArr.length()) {
                        mentionsArr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
            return TeamRoomMessage(
                messageId = obj.optString("message_id"),
                roomId = obj.optString("room_id"),
                roomSeq = obj.optLong("seq", obj.optLong("room_seq", 0L)),
                senderId = obj.optString("sender_id"),
                senderName = obj.optString("sender_name"),
                senderKind = obj.optString("agent_kind").ifBlank { obj.optString("sender_kind") },
                content = obj.optString("content"),
                mentions = mentions,
                replyTo = obj.optNullableString("reply_to"),
                roundIndex = obj.optInt("round_index", 0),
                createdAtMs = obj.optLong("created_at_ms", 0L),
            )
        }
    }
}

data class TeamControlSnapshot(
    val epoch: String = "",
    val seq: Long = 0L,
    val nodes: List<TeamControlNode> = emptyList(),
    val mailbox: List<TeamControlMailboxMessage> = emptyList(),
    val pendingWakeups: List<TeamControlWakeupBatch> = emptyList(),
    val subscriptions: List<TeamControlSubscription> = emptyList(),
    val tasks: List<TeamControlTask> = emptyList(),
    val rooms: List<TeamRoomRecord> = emptyList(),
    val roomMessages: List<TeamRoomMessage> = emptyList(),
    val recovery: TeamControlRecoveryStats = TeamControlRecoveryStats(),
) {
    companion object {
        fun fromJson(obj: JSONObject): TeamControlSnapshot {
            val nodes = obj.optJSONArray("nodes").toObjectList(TeamControlNode::fromJson)
            val mailbox = obj.optJSONArray("mailbox").toObjectList(TeamControlMailboxMessage::fromJson)
            val pendingWakeups = obj.optJSONArray("pending_wakeups").toObjectList(TeamControlWakeupBatch::fromJson)
            val subscriptions = obj.optJSONArray("subscriptions").toObjectList(TeamControlSubscription::fromJson)
            val tasks = obj.optJSONArray("tasks").toObjectList(TeamControlTask::fromJson)
            val rooms = obj.optJSONArray("rooms").toObjectList(TeamRoomRecord::fromJson)
            val roomMessages = obj.optJSONArray("room_messages")?.toObjectList(TeamRoomMessage::fromJson)
                ?: obj.optJSONObject("room_messages")?.let { mapObj ->
                    buildList {
                        val keys = mapObj.keys()
                        while (keys.hasNext()) {
                            val roomKey = keys.next()
                            addAll(mapObj.optJSONArray(roomKey).toObjectList(TeamRoomMessage::fromJson))
                        }
                    }
                }.orEmpty()
            return TeamControlSnapshot(
                epoch = obj.optString("epoch"),
                seq = obj.optLong("seq", 0L),
                nodes = nodes,
                mailbox = mailbox,
                pendingWakeups = pendingWakeups,
                subscriptions = subscriptions,
                tasks = tasks,
                rooms = rooms,
                roomMessages = roomMessages,
                recovery = TeamControlRecoveryStats.fromJson(obj.optJSONObject("recovery")),
            )
        }
    }
}

data class TeamControlEvent(
    val epoch: String,
    val seq: Long,
    val timestampMs: Long,
    val kind: String,
    val rootSessionId: String?,
    val payload: JSONObject,
) {
    companion object {
        fun fromJson(obj: JSONObject): TeamControlEvent? {
            if (obj.optString("type").isNotBlank() && obj.optString("type") != "team_control_event") {
                return null
            }
            val epoch = obj.optString("epoch")
            val kind = obj.optString("kind")
            if (epoch.isBlank() || kind.isBlank()) return null
            return TeamControlEvent(
                epoch = epoch,
                seq = obj.optLong("seq", 0L),
                timestampMs = obj.optLong("timestamp_ms", 0L),
                kind = kind,
                rootSessionId = obj.optNullableString("root_session_id"),
                payload = obj.optJSONObject("payload") ?: JSONObject(),
            )
        }
    }
}

data class TeamControlEnqueueResult(
    val message: TeamControlMailboxMessage,
    val degradedToQueue: Boolean,
)

sealed interface TeamControlEventsReplay {
    data class Current(val epoch: String, val seq: Long) : TeamControlEventsReplay
    data class Replay(val epoch: String, val seq: Long, val events: List<TeamControlEvent>) : TeamControlEventsReplay
    data class ResyncRequired(val epoch: String, val seq: Long, val reason: String) : TeamControlEventsReplay
}

class TeamControlClient(
    private val appContext: Context,
    private val activeHostProvider: () -> RustLocalBridge.Session? = { RustPublicServices.localTeamHosts.value },
) {
    private fun resolveHost(expectedHost: RustLocalBridge.Session? = null): RustLocalBridge.Session? {
        if (AuthPreferences.isRemoteEndpoint()) return null
        val host = expectedHost ?: activeHostProvider() ?: return null
        return host.takeIf { it.isAlive && CAPABILITY_TEAM_CONTROL in it.capabilities }
    }

    fun isActive(expectedHost: RustLocalBridge.Session? = null): Boolean = resolveHost(expectedHost) != null

    suspend fun health(
        expectedHost: RustLocalBridge.Session? = null,
        previous: TeamControlHealthState? = null,
    ): TeamControlHealthState? {
        val host = resolveHost(expectedHost) ?: return null
        val raw = RustPublicServices.teamControlHealth(appContext, host) ?: return null
        return TeamControlHealthState.fromJson(raw, previous)
    }

    suspend fun snapshot(
        rootSessionId: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlSnapshot? {
        val host = resolveHost(expectedHost) ?: return null
        val raw = RustPublicServices.teamControlSnapshot(appContext, rootSessionId, host) ?: return null
        if (!raw.optBoolean("ok", true)) return null
        return TeamControlSnapshot.fromJson(raw)
    }

    suspend fun eventsSince(
        epoch: String?,
        sinceSeq: Long?,
        rootSessionId: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlEventsReplay? {
        val host = resolveHost(expectedHost) ?: return null
        val raw = RustPublicServices.teamControlEventsSince(appContext, epoch, sinceSeq, rootSessionId, host)
            ?: return null
        if (!raw.optBoolean("ok", true)) return null
        val respEpoch = raw.optString("epoch")
        val respSeq = raw.optLong("seq", 0L)
        return when (raw.optString("status")) {
            "current" -> TeamControlEventsReplay.Current(respEpoch, respSeq)
            "replay" -> {
                val events = raw.optJSONArray("events").toObjectListNotNull(TeamControlEvent::fromJson)
                TeamControlEventsReplay.Replay(respEpoch, respSeq, events)
            }
            else -> TeamControlEventsReplay.ResyncRequired(
                epoch = respEpoch,
                seq = respSeq,
                reason = raw.optString("reason", "unknown"),
            )
        }
    }

    suspend fun upsertNode(
        sessionId: String,
        rootSessionId: String,
        parentSessionId: String? = null,
        depth: Int = 0,
        profileId: String = "",
        agentKind: String = "",
        modelId: String = "",
        title: String = "",
        status: TeamControlNodeStatus = TeamControlNodeStatus.RUNNING,
        readOnly: Boolean = false,
        worktreePath: String? = null,
        bindingEpoch: String = "",
        capabilities: TeamControlCapabilities = TeamControlCapabilities(),
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlNode? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "upsert")
            .put("session_id", sessionId)
            .put("root_session_id", rootSessionId)
            .put("depth", depth)
            .put("profile_id", profileId)
            .put("agent_kind", agentKind)
            .put("model_id", modelId)
            .put("title", title)
            .put("status", status.name)
            .put("read_only", readOnly)
            .put("binding_epoch", bindingEpoch)
            .put("capabilities", capabilities.toJson())
        if (!parentSessionId.isNullOrBlank()) body.put("parent_session_id", parentSessionId)
        if (!worktreePath.isNullOrBlank()) body.put("worktree_path", worktreePath)
        val raw = RustPublicServices.teamControlNodes(appContext, body, host) ?: return null
        return raw.optJSONObject("node")?.let(TeamControlNode::fromJson)
    }

    suspend fun updateNodePhase(
        sessionId: String,
        status: TeamControlNodeStatus,
        summary: String? = null,
        triggeredBy: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlNode? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "phase")
            .put("session_id", sessionId)
            .put("status", status.name)
        if (summary != null) body.put("summary", summary)
        if (!triggeredBy.isNullOrBlank()) body.put("triggered_by", triggeredBy)
        val raw = RustPublicServices.teamControlNodes(appContext, body, host) ?: return null
        return raw.optJSONObject("node")?.let(TeamControlNode::fromJson)
    }

    suspend fun turnFinished(
        sessionId: String,
        status: TeamControlNodeStatus,
        summary: String,
        immediateWake: Boolean = false,
        suppressWakeup: Boolean = false,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlNode? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "turn_finished")
            .put("session_id", sessionId)
            .put("status", status.name)
            .put("summary", summary)
            .put("immediate_wake", immediateWake)
            .put("suppress_wakeup", suppressWakeup)
        val raw = RustPublicServices.teamControlNodes(appContext, body, host) ?: return null
        return raw.optJSONObject("node")?.let(TeamControlNode::fromJson)
    }

    suspend fun dismissNode(
        sessionId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): Boolean {
        val host = resolveHost(expectedHost) ?: return false
        val body = JSONObject()
            .put("action", "dismiss")
            .put("session_id", sessionId)
        val raw = RustPublicServices.teamControlNodes(appContext, body, host) ?: return false
        return raw.optBoolean("ok", false)
    }

    suspend fun closeRoot(
        rootSessionId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): Int {
        val host = resolveHost(expectedHost) ?: return 0
        val body = JSONObject()
            .put("action", "close_root")
            .put("root_session_id", rootSessionId)
        val raw = RustPublicServices.teamControlNodes(appContext, body, host) ?: return 0
        return raw.optInt("closed_nodes", 0)
    }

    suspend fun enqueueMailbox(
        recipientSessionId: String,
        senderSessionId: String,
        bodyText: String,
        mode: TeamControlDeliveryMode = TeamControlDeliveryMode.QUEUE,
        fromSubscription: Boolean = false,
        sourceTurn: Int? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlEnqueueResult? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "enqueue")
            .put("recipient_session_id", recipientSessionId)
            .put("sender_session_id", senderSessionId)
            .put("mode", mode.name)
            .put("body", bodyText)
            .put("from_subscription", fromSubscription)
        if (sourceTurn != null) body.put("source_turn", sourceTurn)
        val raw = RustPublicServices.teamControlMailbox(appContext, body, host) ?: return null
        if (!raw.optBoolean("ok", false)) return null
        val msg = raw.optJSONObject("message")?.let(TeamControlMailboxMessage::fromJson) ?: return null
        return TeamControlEnqueueResult(
            message = msg,
            degradedToQueue = raw.optBoolean("degraded_to_queue", false),
        )
    }

    suspend fun claimNextMailboxMessage(
        recipientSessionId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlMailboxMessage? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "claim")
            .put("recipient_session_id", recipientSessionId)
        val raw = RustPublicServices.teamControlMailbox(appContext, body, host) ?: return null
        val msgObj = raw.optJSONObject("message") ?: return null
        val parsed = TeamControlMailboxMessage.fromJson(msgObj)
        return parsed.takeIf { it.messageId.isNotBlank() && it.recipientSessionId.isNotBlank() }
    }

    suspend fun ackMailboxMessage(
        messageId: String,
        delivered: Boolean,
        expectedHost: RustLocalBridge.Session? = null,
    ): Boolean {
        val host = resolveHost(expectedHost) ?: return false
        val body = JSONObject()
            .put("action", "ack")
            .put("message_id", messageId)
            .put("delivered", delivered)
        val raw = RustPublicServices.teamControlMailbox(appContext, body, host) ?: return false
        return raw.optBoolean("ok", false)
    }

    suspend fun holdMailbox(
        recipientSessionId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): Int {
        val host = resolveHost(expectedHost) ?: return 0
        val body = JSONObject()
            .put("action", "hold")
            .put("recipient_session_id", recipientSessionId)
        val raw = RustPublicServices.teamControlMailbox(appContext, body, host) ?: return 0
        return raw.optInt("held_count", 0)
    }

    suspend fun resumeMailbox(
        recipientSessionId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): Int {
        val host = resolveHost(expectedHost) ?: return 0
        val body = JSONObject()
            .put("action", "resume")
            .put("recipient_session_id", recipientSessionId)
        val raw = RustPublicServices.teamControlMailbox(appContext, body, host) ?: return 0
        return raw.optInt("resumed_count", 0)
    }

    suspend fun flushWakeups(
        forceAll: Boolean = false,
        expectedHost: RustLocalBridge.Session? = null,
    ): List<TeamControlMailboxMessage> {
        val host = resolveHost(expectedHost) ?: return emptyList()
        val body = JSONObject()
            .put("action", "flush_wakeups")
            .put("force_all", forceAll)
        val raw = RustPublicServices.teamControlMailbox(appContext, body, host) ?: return emptyList()
        return raw.optJSONArray("flushed").toObjectList(TeamControlMailboxMessage::fromJson)
    }

    suspend fun upsertTask(
        taskId: String,
        rootSessionId: String,
        title: String,
        description: String = "",
        status: TeamControlTaskStatus = TeamControlTaskStatus.PENDING,
        priority: Int = 0,
        assignedSessionId: String? = null,
        dependsOn: List<String> = emptyList(),
        parentTaskId: String? = null,
        handoffContext: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlTask? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "upsert")
            .put("task_id", taskId)
            .put("root_session_id", rootSessionId)
            .put("title", title)
            .put("description", description)
            .put("status", status.name)
            .put("priority", priority)
            .put("depends_on", JSONArray(dependsOn))
        if (!assignedSessionId.isNullOrBlank()) body.put("assigned_session_id", assignedSessionId)
        if (!parentTaskId.isNullOrBlank()) body.put("parent_task_id", parentTaskId)
        if (!handoffContext.isNullOrBlank()) body.put("handoff_context", handoffContext)
        val raw = RustPublicServices.teamControlTasks(appContext, body, host) ?: return null
        return raw.optJSONObject("task")?.let(TeamControlTask::fromJson)
    }

    suspend fun transitionTask(
        taskId: String,
        status: TeamControlTaskStatus,
        assignedSessionId: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlTask? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "transition")
            .put("task_id", taskId)
            .put("status", status.name)
        if (!assignedSessionId.isNullOrBlank()) body.put("assigned_session_id", assignedSessionId)
        val raw = RustPublicServices.teamControlTasks(appContext, body, host) ?: return null
        return raw.optJSONObject("task")?.let(TeamControlTask::fromJson)
    }

    suspend fun upsertRoom(
        roomId: String,
        rootSessionId: String = roomId,
        title: String = "",
        mode: TeamRoomMode = TeamRoomMode.GROUP_CHAT,
        routingPolicy: RoomRoutingPolicy = RoomRoutingPolicy.ROUND_ROBIN,
        maxAutoRounds: Int? = null,
        members: List<TeamRoomMember> = emptyList(),
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamRoomRecord? {
        val host = resolveHost(expectedHost) ?: return null
        val membersArr = JSONArray()
        members.forEach { membersArr.put(it.toJson()) }
        val body = JSONObject()
            .put("action", "upsert_room")
            .put("room_id", roomId)
            .put("root_session_id", rootSessionId.ifBlank { roomId })
            .put("title", title)
            .put("mode", mode.name)
            .put("routing_policy", routingPolicy.name)
            .put("members", membersArr)
        if (maxAutoRounds != null) body.put("max_auto_rounds", maxAutoRounds)
        val raw = RustPublicServices.teamControlRooms(appContext, body, host) ?: return null
        if (!raw.optBoolean("ok", false)) return null
        return raw.optJSONObject("room")?.let(TeamRoomRecord::fromJson)
    }

    suspend fun postRoomMessage(
        roomId: String,
        senderId: String,
        senderName: String,
        senderKind: String,
        content: String,
        mentions: List<String> = emptyList(),
        replyTo: String? = null,
        roundIndex: Int = 0,
        messageId: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamRoomMessage? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "post_room_message")
            .put("room_id", roomId)
            .put("sender_id", senderId)
            .put("sender_name", senderName)
            .put("sender_kind", senderKind)
            .put("content", content)
            .put("mentions", JSONArray(mentions))
            .put("round_index", roundIndex)
        if (!messageId.isNullOrBlank()) body.put("message_id", messageId)
        if (!replyTo.isNullOrBlank()) body.put("reply_to", replyTo)
        val raw = RustPublicServices.teamControlRooms(appContext, body, host) ?: return null
        if (!raw.optBoolean("ok", false)) return null
        return raw.optJSONObject("message")?.let(TeamRoomMessage::fromJson)
    }

    suspend fun setRoomSpeaker(
        roomId: String,
        activeSpeakerId: String?,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamRoomRecord? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "set_room_speaker")
            .put("room_id", roomId)
            .put("speaker_id", activeSpeakerId ?: JSONObject.NULL)
        val raw = RustPublicServices.teamControlRooms(appContext, body, host) ?: return null
        if (!raw.optBoolean("ok", false)) return null
        return raw.optJSONObject("room")?.let(TeamRoomRecord::fromJson)
    }

    suspend fun updateRoomMemberCursor(
        roomId: String,
        memberId: String,
        sessionId: String? = null,
        lastSeenSeq: Long? = null,
        muted: Boolean? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamRoomRecord? {
        val host = resolveHost(expectedHost) ?: return null
        val body = JSONObject()
            .put("action", "update_room_member_cursor")
            .put("room_id", roomId)
            .put("member_id", memberId)
        if (sessionId != null) body.put("session_id", sessionId)
        if (lastSeenSeq != null) body.put("last_seen_seq", lastSeenSeq)
        if (muted != null) body.put("muted", muted)
        val raw = RustPublicServices.teamControlRooms(appContext, body, host) ?: return null
        if (!raw.optBoolean("ok", false)) return null
        return raw.optJSONObject("room")?.let(TeamRoomRecord::fromJson)
    }

    suspend fun clearRoomMessages(
        roomId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): Boolean {
        val host = resolveHost(expectedHost) ?: return false
        val body = JSONObject()
            .put("action", "clear_room_messages")
            .put("room_id", roomId)
        val raw = RustPublicServices.teamControlRooms(appContext, body, host) ?: return false
        return raw.optBoolean("ok", false)
    }

    suspend fun deleteRoom(
        roomId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): Boolean {
        val host = resolveHost(expectedHost) ?: return false
        val body = JSONObject()
            .put("action", "delete_room")
            .put("room_id", roomId)
        val raw = RustPublicServices.teamControlRooms(appContext, body, host) ?: return false
        return raw.optBoolean("ok", false) && raw.optBoolean("deleted", false)
    }

    companion object {
        const val CAPABILITY_TEAM_CONTROL = "team-control-v1"
    }
}

/**
 * Single process-wide live channel for `team-control-v1`.
 *
 * Maintains ONE WebSocket connection, ONE monotonic `{epoch, seq}` cursor, and ONE authoritative
 * snapshot/health state shared across `NativeTeamRuntime`, `TeamDotController`, and `ChatLocalTeamMode`.
 * Subscribes to WS events first, loads `/snapshot` + `/health`, drains buffered post-snapshot events,
 * and falls back to `/events` replay or full `/snapshot` resync on any `{epoch, seq}` gap.
 */
class TeamControlChannel private constructor(appContext: Context) {
    val client = TeamControlClient(appContext.applicationContext)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private var lastEventEpoch: String = ""
    private var lastEventSeq: Long = 0L

    private val _snapshot = MutableStateFlow(TeamControlSnapshot())
    val snapshot: StateFlow<TeamControlSnapshot> = _snapshot.asStateFlow()

    private val _health = MutableStateFlow<TeamControlHealthState?>(null)
    val health: StateFlow<TeamControlHealthState?> = _health.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _events = MutableSharedFlow<TeamControlEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<TeamControlEvent> = _events.asSharedFlow()

    private val _resyncEvents = MutableSharedFlow<TeamControlSnapshot>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val resyncEvents: SharedFlow<TeamControlSnapshot> = _resyncEvents.asSharedFlow()

    private fun resetStateLocked() {
        _connected.value = false
        _health.value = null
        _snapshot.value = TeamControlSnapshot()
        lastEventEpoch = ""
        lastEventSeq = 0L
    }

    init {
        scope.launch {
            RustPublicServices.localTeamHosts.collectLatest { host ->
                if (host == null || AuthPreferences.isRemoteEndpoint() ||
                    TeamControlClient.CAPABILITY_TEAM_CONTROL !in host.capabilities
                ) {
                    syncMutex.withLock { resetStateLocked() }
                    return@collectLatest
                }
                while (host.isAlive && !AuthPreferences.isRemoteEndpoint()) {
                    val buffered = ArrayDeque<TeamControlEvent>()
                    var snapshotReady = false
                    try {
                        RustPublicServices.localTeamControlEvents(host).collect { raw ->
                            val type = raw.optString("type")
                            if (type == "connected") {
                                var resyncedSnap: TeamControlSnapshot? = null
                                val drainedEvents = mutableListOf<TeamControlEvent>()
                                syncMutex.withLock {
                                    val snap = client.snapshot(expectedHost = host)
                                    if (snap != null) {
                                        _snapshot.value = snap
                                        lastEventEpoch = snap.epoch
                                        lastEventSeq = snap.seq
                                        snapshotReady = true
                                        _connected.value = true
                                        resyncedSnap = snap
                                        while (buffered.isNotEmpty()) {
                                            val queued = buffered.removeFirst()
                                            if (queued.epoch == lastEventEpoch && queued.seq > lastEventSeq) {
                                                drainedEvents += handleEventLocked(queued, host)
                                            }
                                        }
                                    } else {
                                        _connected.value = false
                                    }
                                    client.health(expectedHost = host, previous = _health.value)?.let {
                                        _health.value = it
                                    }
                                }
                                resyncedSnap?.let { _resyncEvents.tryEmit(it) }
                                drainedEvents.forEach { ev ->
                                    if (!_events.tryEmit(ev)) {
                                        _resyncEvents.tryEmit(_snapshot.value)
                                    }
                                }
                            } else if (type == "team_control_event") {
                                val event = TeamControlEvent.fromJson(raw) ?: return@collect
                                val emitted = mutableListOf<TeamControlEvent>()
                                var resyncedSnap: TeamControlSnapshot? = null
                                syncMutex.withLock {
                                    if (!snapshotReady) {
                                        buffered.addLast(event)
                                        if (buffered.size > 256) buffered.removeFirst()
                                    } else {
                                        val prevEpoch = lastEventEpoch
                                        val prevSeq = lastEventSeq
                                        emitted += handleEventLocked(event, host)
                                        if (lastEventEpoch != prevEpoch || lastEventSeq > prevSeq + 1L) {
                                            resyncedSnap = _snapshot.value
                                        }
                                    }
                                }
                                resyncedSnap?.let { _resyncEvents.tryEmit(it) }
                                emitted.forEach { ev ->
                                    if (!_events.tryEmit(ev)) {
                                        _resyncEvents.tryEmit(_snapshot.value)
                                    }
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // Reconnect on transient drop; finally clears _connected below.
                    } finally {
                        _connected.value = false
                    }
                    delay(1_000L)
                }
                syncMutex.withLock { resetStateLocked() }
            }
        }
    }

    suspend fun refreshNow() {
        syncMutex.withLock {
            if (!client.isActive()) {
                resetStateLocked()
                return
            }
            client.snapshot()?.let { snap ->
                _snapshot.value = snap
                if (lastEventEpoch != snap.epoch) {
                    lastEventEpoch = snap.epoch
                    lastEventSeq = snap.seq
                }
            }
            client.health(previous = _health.value)?.let { _health.value = it }
        }
    }

    suspend fun refreshHealth() {
        syncMutex.withLock {
            if (!client.isActive()) {
                _health.value = null
                return
            }
            val updated = client.health(previous = _health.value)
            if (client.isActive() && updated != null) {
                _health.value = updated
            } else if (!client.isActive()) {
                _health.value = null
            }
        }
    }

    private suspend fun handleEventLocked(
        event: TeamControlEvent,
        host: RustLocalBridge.Session,
    ): List<TeamControlEvent> {
        if (event.epoch == lastEventEpoch && event.seq <= lastEventSeq) {
            return emptyList()
        }
        val isContiguous = event.epoch == lastEventEpoch && event.seq == lastEventSeq + 1L
        if (!isContiguous) {
            val replay = client.eventsSince(lastEventEpoch.ifBlank { null }, lastEventSeq, expectedHost = host)
            when (replay) {
                is TeamControlEventsReplay.Replay -> {
                    if (replay.events.isNotEmpty()) {
                        client.snapshot(expectedHost = host)?.let { _snapshot.value = it }
                        client.health(expectedHost = host, previous = _health.value)?.let { _health.value = it }
                        lastEventEpoch = replay.epoch.ifBlank { event.epoch }
                        lastEventSeq = replay.events.maxOf { it.seq }.coerceAtLeast(replay.seq)
                        return replay.events
                    }
                }
                is TeamControlEventsReplay.Current -> {
                    lastEventEpoch = replay.epoch.ifBlank { lastEventEpoch }
                    lastEventSeq = replay.seq.coerceAtLeast(lastEventSeq)
                    client.health(expectedHost = host, previous = _health.value)?.let { _health.value = it }
                    return emptyList()
                }
                is TeamControlEventsReplay.ResyncRequired, null -> {
                    val snap = client.snapshot(expectedHost = host)
                    if (snap != null) {
                        _snapshot.value = snap
                        lastEventEpoch = snap.epoch
                        lastEventSeq = snap.seq
                    } else {
                        lastEventEpoch = event.epoch
                        lastEventSeq = event.seq
                    }
                    client.health(expectedHost = host, previous = _health.value)?.let { _health.value = it }
                    return listOf(event)
                }
            }
        }
        // Contiguous event: advance event cursor strictly by this event's seq (not by a potentially newer
        // HTTP /snapshot seq) so in-flight WS events (e.g. wakeup_batch_flushed) are never dropped.
        lastEventEpoch = event.epoch
        lastEventSeq = event.seq
        val current = _snapshot.value
        val refreshed = client.snapshot(expectedHost = host)
        if (refreshed != null && (refreshed.epoch != current.epoch || refreshed.seq >= event.seq)) {
            _snapshot.value = refreshed
        } else {
            _snapshot.value = current.copy(epoch = event.epoch, seq = event.seq)
        }
        client.health(expectedHost = host, previous = _health.value)?.let { _health.value = it }
        return listOf(event)
    }

    companion object {
        @Volatile
        private var instance: TeamControlChannel? = null

        fun get(context: Context): TeamControlChannel =
            instance ?: synchronized(this) {
                instance ?: TeamControlChannel(context.applicationContext).also { instance = it }
            }
    }
}

private fun JSONObject.optNullableString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key).takeIf { it.isNotBlank() }
}

private inline fun <T> JSONArray?.toObjectList(mapper: (JSONObject) -> T): List<T> {
    if (this == null) return emptyList()
    return buildList(length()) {
        for (i in 0 until length()) {
            optJSONObject(i)?.let { add(mapper(it)) }
        }
    }
}

private inline fun <T> JSONArray?.toObjectListNotNull(mapper: (JSONObject) -> T?): List<T> {
    if (this == null) return emptyList()
    return buildList(length()) {
        for (i in 0 until length()) {
            optJSONObject(i)?.let(mapper)?.let { add(it) }
        }
    }
}
