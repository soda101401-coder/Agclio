package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Strongly-typed Kotlin client & monotonic state synchronizer for the headless Rust
 * `team-control-v1` control plane (`RustPublicServices.teamControl*` & `localTeamControlEvents`).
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
    val capabilities: TeamControlCapabilities,
    val checkpoints: List<TeamControlCheckpoint>,
    val lastTriggeredBy: String?,
    val lastHeartbeatMs: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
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

data class TeamControlSnapshot(
    val epoch: String = "",
    val seq: Long = 0L,
    val nodes: List<TeamControlNode> = emptyList(),
    val mailbox: List<TeamControlMailboxMessage> = emptyList(),
    val pendingWakeups: List<TeamControlWakeupBatch> = emptyList(),
    val subscriptions: List<TeamControlSubscription> = emptyList(),
    val tasks: List<TeamControlTask> = emptyList(),
    val recovery: TeamControlRecoveryStats = TeamControlRecoveryStats(),
) {
    companion object {
        fun fromJson(obj: JSONObject): TeamControlSnapshot {
            val nodes = obj.optJSONArray("nodes").toObjectList(TeamControlNode::fromJson)
            val mailbox = obj.optJSONArray("mailbox").toObjectList(TeamControlMailboxMessage::fromJson)
            val pendingWakeups = obj.optJSONArray("pending_wakeups").toObjectList(TeamControlWakeupBatch::fromJson)
            val subscriptions = obj.optJSONArray("subscriptions").toObjectList(TeamControlSubscription::fromJson)
            val tasks = obj.optJSONArray("tasks").toObjectList(TeamControlTask::fromJson)
            return TeamControlSnapshot(
                epoch = obj.optString("epoch"),
                seq = obj.optLong("seq", 0L),
                nodes = nodes,
                mailbox = mailbox,
                pendingWakeups = pendingWakeups,
                subscriptions = subscriptions,
                tasks = tasks,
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

class TeamControlClient(private val appContext: Context) {

    suspend fun snapshot(
        rootSessionId: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlSnapshot? {
        val raw = RustPublicServices.teamControlSnapshot(appContext, rootSessionId, expectedHost) ?: return null
        if (!raw.optBoolean("ok", true)) return null
        return TeamControlSnapshot.fromJson(raw)
    }

    suspend fun eventsSince(
        epoch: String?,
        sinceSeq: Long?,
        rootSessionId: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlEventsReplay? {
        val raw = RustPublicServices.teamControlEventsSince(appContext, epoch, sinceSeq, rootSessionId, expectedHost)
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
    ): TeamControlNode? {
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
        val raw = RustPublicServices.teamControlNodes(appContext, body) ?: return null
        return raw.optJSONObject("node")?.let(TeamControlNode::fromJson)
    }

    suspend fun updateNodePhase(
        sessionId: String,
        status: TeamControlNodeStatus,
        summary: String? = null,
        triggeredBy: String? = null,
    ): TeamControlNode? {
        val body = JSONObject()
            .put("action", "phase")
            .put("session_id", sessionId)
            .put("status", status.name)
        if (summary != null) body.put("summary", summary)
        if (!triggeredBy.isNullOrBlank()) body.put("triggered_by", triggeredBy)
        val raw = RustPublicServices.teamControlNodes(appContext, body) ?: return null
        return raw.optJSONObject("node")?.let(TeamControlNode::fromJson)
    }

    suspend fun closeRoot(rootSessionId: String): Int {
        val body = JSONObject()
            .put("action", "close_root")
            .put("root_session_id", rootSessionId)
        val raw = RustPublicServices.teamControlNodes(appContext, body) ?: return 0
        return raw.optInt("closed_nodes", 0)
    }

    suspend fun enqueueMailbox(
        recipientSessionId: String,
        senderSessionId: String,
        bodyText: String,
        mode: TeamControlDeliveryMode = TeamControlDeliveryMode.QUEUE,
        fromSubscription: Boolean = false,
        sourceTurn: Int? = null,
    ): TeamControlEnqueueResult? {
        val body = JSONObject()
            .put("action", "enqueue")
            .put("recipient_session_id", recipientSessionId)
            .put("sender_session_id", senderSessionId)
            .put("mode", mode.name)
            .put("body", bodyText)
            .put("from_subscription", fromSubscription)
        if (sourceTurn != null) body.put("source_turn", sourceTurn)
        val raw = RustPublicServices.teamControlMailbox(appContext, body) ?: return null
        val msg = raw.optJSONObject("message")?.let(TeamControlMailboxMessage::fromJson) ?: return null
        return TeamControlEnqueueResult(
            message = msg,
            degradedToQueue = raw.optBoolean("degraded_to_queue", false),
        )
    }

    suspend fun holdMailbox(recipientSessionId: String): Int {
        val body = JSONObject()
            .put("action", "hold")
            .put("recipient_session_id", recipientSessionId)
        val raw = RustPublicServices.teamControlMailbox(appContext, body) ?: return 0
        return raw.optInt("held_count", 0)
    }

    suspend fun resumeMailbox(recipientSessionId: String): Int {
        val body = JSONObject()
            .put("action", "resume")
            .put("recipient_session_id", recipientSessionId)
        val raw = RustPublicServices.teamControlMailbox(appContext, body) ?: return 0
        return raw.optInt("resumed_count", 0)
    }

    suspend fun flushWakeups(forceAll: Boolean = false): List<TeamControlMailboxMessage> {
        val body = JSONObject()
            .put("action", "flush_wakeups")
            .put("force_all", forceAll)
        val raw = RustPublicServices.teamControlMailbox(appContext, body) ?: return emptyList()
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
    ): TeamControlTask? {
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
        val raw = RustPublicServices.teamControlTasks(appContext, body) ?: return null
        return raw.optJSONObject("task")?.let(TeamControlTask::fromJson)
    }

    suspend fun transitionTask(
        taskId: String,
        status: TeamControlTaskStatus,
        assignedSessionId: String? = null,
    ): TeamControlTask? {
        val body = JSONObject()
            .put("action", "transition")
            .put("task_id", taskId)
            .put("status", status.name)
        if (!assignedSessionId.isNullOrBlank()) body.put("assigned_session_id", assignedSessionId)
        val raw = RustPublicServices.teamControlTasks(appContext, body) ?: return null
        return raw.optJSONObject("task")?.let(TeamControlTask::fromJson)
    }
}

/**
 * Monotonic, crash-recovery-aware live store for a `team-control-v1` root session.
 * Subscribes to WS events first, loads `/snapshot`, drains buffered post-snapshot events,
 * and falls back to `/events` replay or full `/snapshot` resync on any `{epoch, seq}` gap.
 */
class TeamControlStore(
    private val client: TeamControlClient,
    private val scope: CoroutineScope,
    private val rootSessionId: String? = null,
    private val onEventApplied: ((TeamControlEvent) -> Unit)? = null,
) {
    private val _snapshot = MutableStateFlow(TeamControlSnapshot())
    val snapshot: StateFlow<TeamControlSnapshot> = _snapshot.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val syncMutex = Mutex()
    private var collectorJob: Job? = null

    fun start() {
        if (collectorJob?.isActive == true) return
        collectorJob = scope.launch {
            RustPublicServices.localTeamHosts.collectLatest { host ->
                if (host == null || "team-control-v1" !in host.capabilities) {
                    _connected.value = false
                    return@collectLatest
                }
                while (true) {
                    val buffered = ArrayDeque<TeamControlEvent>()
                    var snapshotReady = false
                    try {
                        RustPublicServices.localTeamControlEvents(host).collect { raw ->
                            val type = raw.optString("type")
                            if (type == "connected") {
                                _connected.value = true
                                syncMutex.withLock {
                                    val snap = client.snapshot(rootSessionId, host)
                                    if (snap != null) {
                                        _snapshot.value = snap
                                        snapshotReady = true
                                        while (buffered.isNotEmpty()) {
                                            val queued = buffered.removeFirst()
                                            if (queued.epoch == snap.epoch && queued.seq > snap.seq) {
                                                handleEventLocked(queued, host)
                                            }
                                        }
                                    }
                                }
                            } else if (type == "team_control_event") {
                                val event = TeamControlEvent.fromJson(raw) ?: return@collect
                                if (rootSessionId != null &&
                                    event.rootSessionId != null &&
                                    event.rootSessionId != rootSessionId
                                ) {
                                    return@collect
                                }
                                syncMutex.withLock {
                                    if (!snapshotReady) {
                                        buffered.addLast(event)
                                        if (buffered.size > 256) buffered.removeFirst()
                                    } else {
                                        handleEventLocked(event, host)
                                    }
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        _connected.value = false
                    }
                    delay(1_500L)
                }
            }
        }
    }

    suspend fun refreshNow() {
        syncMutex.withLock {
            val snap = client.snapshot(rootSessionId) ?: return
            _snapshot.value = snap
        }
    }

    fun stop() {
        collectorJob?.cancel()
        collectorJob = null
        _connected.value = false
    }

    private suspend fun handleEventLocked(event: TeamControlEvent, host: RustLocalBridge.Session) {
        val current = _snapshot.value
        if (event.epoch == current.epoch && event.seq <= current.seq) {
            return
        }
        val isContiguous = event.epoch == current.epoch && event.seq == current.seq + 1L
        if (!isContiguous) {
            val replay = client.eventsSince(current.epoch.ifBlank { null }, current.seq, rootSessionId, host)
            when (replay) {
                is TeamControlEventsReplay.Replay -> {
                    if (replay.events.isNotEmpty()) {
                        val refreshed = client.snapshot(rootSessionId, host)
                        if (refreshed != null) {
                            _snapshot.value = refreshed
                        }
                        replay.events.forEach { onEventApplied?.invoke(it) }
                        return
                    }
                }
                is TeamControlEventsReplay.Current -> return
                is TeamControlEventsReplay.ResyncRequired, null -> {
                    val refreshed = client.snapshot(rootSessionId, host)
                    if (refreshed != null) {
                        _snapshot.value = refreshed
                    }
                    onEventApplied?.invoke(event)
                    return
                }
            }
        }
        // Contiguous event: fetch fresh snapshot for exact Rust state parity (cheap local loopback JSON)
        val refreshed = client.snapshot(rootSessionId, host)
        if (refreshed != null && (refreshed.epoch != current.epoch || refreshed.seq >= event.seq)) {
            _snapshot.value = refreshed
        } else {
            _snapshot.value = current.copy(epoch = event.epoch, seq = event.seq)
        }
        onEventApplied?.invoke(event)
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
