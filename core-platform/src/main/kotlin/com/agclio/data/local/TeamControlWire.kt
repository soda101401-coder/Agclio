package com.agclio.data.local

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
    UNCERTAIN,
    DELIVERED,
    CANCELLED;

    companion object {
        fun fromWire(value: String?): TeamControlMailboxStatus = when (value?.trim()?.uppercase()) {
            "HELD" -> HELD
            "DISPATCHING" -> DISPATCHING
            "UNCERTAIN" -> UNCERTAIN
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
            label = obj.teamControlNullableString("label"),
            createdAtMs = obj.optLong("created_at_ms", 0L),
        )
    }
}

data class TeamControlNativeOwner(val profile:String,val provider:String,val conversationId:String,val runtimeId:String?,val generation:String?=null,val executionId:String?=null) {
    companion object {
        fun fromJson(obj:JSONObject?):TeamControlNativeOwner? {
            obj ?: return null
            val profile=obj.teamControlNullableString("profile") ?: return null
            val provider=obj.teamControlNullableString("provider") ?: return null
            val conversation=obj.teamControlNullableString("conversationId") ?: return null
            return TeamControlNativeOwner(profile,provider,conversation,obj.teamControlNullableString("runtimeId"),obj.teamControlNullableString("generation"),obj.teamControlNullableString("executionId"))
        }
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
    val nativeOwner:TeamControlNativeOwner?=null,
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
                parentSessionId = obj.teamControlNullableString("parent_session_id"),
                depth = obj.optInt("depth", 0),
                profileId = obj.optString("profile_id"),
                agentKind = obj.optString("agent_kind"),
                modelId = obj.optString("model_id"),
                title = obj.optString("title"),
                status = TeamControlNodeStatus.fromWire(obj.optString("status")),
                turnCount = obj.optInt("turn_count", 0),
                readOnly = obj.optBoolean("read_only", false),
                worktreePath = obj.teamControlNullableString("worktree_path"),
                bindingEpoch = obj.optString("binding_epoch"),
                lastSummary = obj.optString("last_summary"),
                error = obj.teamControlNullableString("error"),
                capabilities = TeamControlCapabilities.fromJson(obj.optJSONObject("capabilities")),
                checkpoints = checkpoints,
                lastTriggeredBy = obj.teamControlNullableString("last_triggered_by"),
                lastHeartbeatMs = obj.optLong("last_heartbeat_ms", 0L),
                createdAtMs = obj.optLong("created_at_ms", 0L),
                updatedAtMs = obj.optLong("updated_at_ms", 0L),
                nativeOwner = TeamControlNativeOwner.fromJson(obj.optJSONObject("native_owner")),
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
            worktreePath = obj.teamControlNullableString("worktree_path"),
            checkpointId = obj.teamControlNullableString("checkpoint_id"),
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
                assignedSessionId = obj.teamControlNullableString("assigned_session_id"),
                dependsOn = deps,
                parentTaskId = obj.teamControlNullableString("parent_task_id"),
                handoffContext = obj.teamControlNullableString("handoff_context"),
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


data class TeamControlSnapshot(
    val epoch: String = "",
    val seq: Long = 0L,
    val nodes: List<TeamControlNode> = emptyList(),
    val mailbox: List<TeamControlMailboxMessage> = emptyList(),
    val pendingWakeups: List<TeamControlWakeupBatch> = emptyList(),
    val subscriptions: List<TeamControlSubscription> = emptyList(),
    val tasks: List<TeamControlTask> = emptyList(),
    val recovery: TeamControlRecoveryStats = TeamControlRecoveryStats(),
    val rootReceiptScopes:Map<String,String> = emptyMap(),
    val attempts: List<TeamControlAttempt> = emptyList(),
) {
    companion object {
        fun fromJson(obj: JSONObject): TeamControlSnapshot {
            val nodes = obj.optJSONArray("nodes").teamControlObjects(TeamControlNode::fromJson)
            val mailbox = obj.optJSONArray("mailbox").teamControlObjects(TeamControlMailboxMessage::fromJson)
            val pendingWakeups = obj.optJSONArray("pending_wakeups").teamControlObjects(TeamControlWakeupBatch::fromJson)
            val subscriptions = obj.optJSONArray("subscriptions").teamControlObjects(TeamControlSubscription::fromJson)
            val tasks = obj.optJSONArray("tasks").teamControlObjects(TeamControlTask::fromJson)
            return TeamControlSnapshot(
                epoch = obj.optString("epoch"),
                seq = obj.optLong("seq", 0L),
                nodes = nodes,
                mailbox = mailbox,
                pendingWakeups = pendingWakeups,
                subscriptions = subscriptions,
                tasks = tasks,
                recovery = TeamControlRecoveryStats.fromJson(obj.optJSONObject("recovery")),
                attempts = obj.optJSONArray("attempts").teamControlObjects(TeamControlAttempt::fromJson),
                rootReceiptScopes = obj.optJSONObject("root_receipt_scopes")?.let { scopes -> scopes.keys().asSequence().associateWith { scopes.getString(it) } }.orEmpty(),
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
                rootSessionId = obj.teamControlNullableString("root_session_id"),
                payload = obj.optJSONObject("payload") ?: JSONObject(),
            )
        }
    }
}

sealed interface TeamControlEventsReplay {
    data class Current(val epoch: String, val seq: Long) : TeamControlEventsReplay
    data class Replay(val epoch: String, val seq: Long, val events: List<TeamControlEvent>) : TeamControlEventsReplay
    data class ResyncRequired(val epoch: String, val seq: Long, val reason: String) : TeamControlEventsReplay
}

data class TeamControlAttempt(
    val attemptId: String,
    val taskId: String,
    val rootSessionId: String,
    val parentSessionId: String,
    val bindingEpoch: String,
    val title: String,
    val agentKind: String,
    val modelId: String,
    val status: String,
    val observedAtMs: Long,
    val childSessionId: String?,
    val workspacePath: String? = null,
) {
    companion object {
        fun fromJson(obj: JSONObject) = TeamControlAttempt(
            obj.optString("attempt_id"), obj.optString("task_id"), obj.optString("root_session_id"),
            obj.optString("parent_session_id"), obj.optString("binding_epoch"), obj.optString("title"),
            obj.optString("agent_kind"), obj.optString("model_id"), obj.optString("status"),
            obj.optLong("observed_at_ms"), obj.teamControlNullableString("child_session_id"), obj.teamControlNullableString("workspace_path"),
        )
    }
}

internal fun JSONObject.teamControlNullableString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key).takeIf { it.isNotBlank() }
}

internal inline fun <T> JSONArray?.teamControlObjects(mapper: (JSONObject) -> T): List<T> {
    if (this == null) return emptyList()
    return buildList(length()) {
        for (i in 0 until length()) {
            optJSONObject(i)?.let { add(mapper(it)) }
        }
    }
}

internal inline fun <T> JSONArray?.teamControlObjectsNotNull(mapper: (JSONObject) -> T?): List<T> {
    if (this == null) return emptyList()
    return buildList(length()) {
        for (i in 0 until length()) {
            optJSONObject(i)?.let(mapper)?.let { add(it) }
        }
    }
}
