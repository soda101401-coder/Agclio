package ai.antigem.data.agent.team

import android.app.Application
import ai.antigem.data.local.RustLocalBridge
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.json.JSONObject

data class TeamControlRecoveryStats(
    val recoveredNodes: Int = 0,
    val recoveredMessages: Int = 0,
    val recoveredTasks: Int = 0,
    val corruptBackupCreated: Boolean = false,
)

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
)

data class TeamControlNodeRecord(
    val sessionId: String,
    val rootSessionId: String,
    val parentSessionId: String?,
    val depth: Int,
    val profileId: String,
    val agentKind: AgentKind,
    val modelId: String,
    val title: String,
    val status: TeamSessionStatus,
    val rustStatus: String,
    val turnCount: Int,
    val readOnly: Boolean,
    val worktreePath: String?,
    val bindingEpoch: String,
    val lastSummary: String,
    val error: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    val isInterrupted: Boolean
        get() = rustStatus.equals("INTERRUPTED", ignoreCase = true)
}

data class TeamControlMailboxMessage(
    val messageId: String,
    val recipientSessionId: String,
    val senderSessionId: String,
    val effectiveMode: TeamDeliveryMode,
    val body: String,
    val fromSubscription: Boolean,
)

data class TeamControlSnapshot(
    val epoch: String,
    val seq: Long,
    val nodes: List<TeamControlNodeRecord>,
    val recovery: TeamControlRecoveryStats,
)

/**
 * Non-blocking control-plane bridge invoked by [TeamOrchestrator] outside all locks.
 * Implementations must preserve FIFO write ordering and never throw into orchestration callers.
 */
internal interface TeamControlBridge {
    fun isActive(): Boolean = false

    fun mirrorUpsertNode(node: TeamSessionNode)
    fun mirrorNodePhase(
        sessionId: String,
        status: TeamSessionStatus,
        summary: String? = null,
        triggeredBy: String? = null,
    )
    fun mirrorTurnFinished(
        sessionId: String,
        status: TeamSessionStatus,
        summary: String,
    )
    fun mirrorCloseRoot(rootSessionId: String)
    fun mirrorDeliveredMessage(
        recipientSessionId: String,
        senderSessionId: String,
        mode: TeamDeliveryMode,
        body: String,
        sourceTurn: Int? = null,
    )

    suspend fun fetchHealth(
        expectedHost: RustLocalBridge.Session? = null,
        previous: TeamControlHealthState? = null,
    ): TeamControlHealthState? = null

    suspend fun fetchSnapshot(
        rootSessionId: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlSnapshot? = null

    suspend fun fetchEventsSince(
        epoch: String? = null,
        afterSeq: Long? = null,
        rootSessionId: String? = null,
        expectedHost: RustLocalBridge.Session? = null,
    ): JSONObject? = null

    suspend fun claimNextMailboxMessage(
        recipientSessionId: String,
        expectedHost: RustLocalBridge.Session? = null,
    ): TeamControlMailboxMessage? = null

    suspend fun ackMailboxMessage(
        messageId: String,
        delivered: Boolean,
        expectedHost: RustLocalBridge.Session? = null,
    ): Boolean = false
}

internal fun TeamSessionStatus.toControlPlaneStatus(): String = when (this) {
    TeamSessionStatus.UNCONFIRMED -> "INTERRUPTED"
    TeamSessionStatus.REJECTED -> "FAILED"
    else -> name
}

internal fun parseControlPlaneStatus(raw: String): TeamSessionStatus {
    val normalized = raw.trim().uppercase()
    if (normalized == "INTERRUPTED") return TeamSessionStatus.UNCONFIRMED
    return TeamSessionStatus.entries.firstOrNull { it.name == normalized } ?: TeamSessionStatus.UNCONFIRMED
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull

private fun JsonObject.bool(key: String, default: Boolean = false): Boolean =
    (this[key] as? JsonPrimitive)?.booleanOrNull ?: default

private fun JsonObject.intVal(key: String, default: Int = 0): Int =
    (this[key] as? JsonPrimitive)?.intOrNull ?: default

private fun JsonObject.longVal(key: String, default: Long = 0L): Long =
    (this[key] as? JsonPrimitive)?.longOrNull ?: default

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

private fun JSONObject?.toKotlinJsonObject(): JsonObject? {
    if (this == null) return null
    return runCatching { Json.parseToJsonElement(toString()) as? JsonObject }.getOrNull()
}

internal fun parseControlRecoveryStats(json: JsonObject?): TeamControlRecoveryStats {
    if (json == null) return TeamControlRecoveryStats()
    return TeamControlRecoveryStats(
        recoveredNodes = json.intVal("recovered_nodes", 0),
        recoveredMessages = json.intVal("recovered_messages", 0),
        recoveredTasks = json.intVal("recovered_tasks", 0),
        corruptBackupCreated = json.bool("corrupt_backup_created", false),
    )
}

internal fun parseControlHealth(
    json: JsonObject?,
    previous: TeamControlHealthState? = null,
): TeamControlHealthState? {
    val body = json?.obj("health") ?: json ?: return null
    val busy = body.bool("busy", false)
    if (busy && previous != null) {
        return previous.copy(
            ready = body.bool("ready", previous.ready),
            busy = true,
        )
    }
    return TeamControlHealthState(
        ready = body.bool("ready", false),
        epoch = body.str("epoch").orEmpty(),
        seq = body.longVal("seq", 0L),
        totalNodes = body.intVal("total_nodes", 0),
        activeNodes = body.intVal("active_nodes", 0),
        queuedMessages = body.intVal("queued_messages", 0),
        heldMessages = body.intVal("held_messages", 0),
        pendingWakeupBatches = body.intVal("pending_wakeup_batches", 0),
        totalTasks = body.intVal("total_tasks", 0),
        readyTasks = body.intVal("ready_tasks", 0),
        subscriptions = body.intVal("subscriptions", 0),
        dirty = body.bool("dirty", false),
        busy = busy,
        recovery = parseControlRecoveryStats(body.obj("recovery")),
    )
}

internal fun parseControlNodeRecord(json: JsonObject?): TeamControlNodeRecord? {
    if (json == null) return null
    val sessionId = json.str("session_id")?.trim().orEmpty()
    val rootSessionId = json.str("root_session_id")?.trim().orEmpty()
    if (sessionId.isEmpty() || rootSessionId.isEmpty()) return null
    val parentSessionId = json.str("parent_session_id")?.trim()?.takeIf { it.isNotEmpty() }
    val rawKind = json.str("agent_kind")?.trim().orEmpty()
    val agentKind = AgentKind.entries.firstOrNull { it.name.equals(rawKind, ignoreCase = true) } ?: AgentKind.AGY
    val rustStatus = json.str("status")?.trim()?.ifEmpty { "INTERRUPTED" } ?: "INTERRUPTED"
    val worktreePath = json.str("worktree_path")?.trim()?.takeIf { it.isNotEmpty() }
    return TeamControlNodeRecord(
        sessionId = sessionId,
        rootSessionId = rootSessionId,
        parentSessionId = parentSessionId,
        depth = json.intVal("depth", 0),
        profileId = json.str("profile_id").orEmpty(),
        agentKind = agentKind,
        modelId = json.str("model_id").orEmpty(),
        title = json.str("title").orEmpty(),
        status = parseControlPlaneStatus(rustStatus),
        rustStatus = rustStatus,
        turnCount = json.intVal("turn_count", 0),
        readOnly = json.bool("read_only", false),
        worktreePath = worktreePath,
        bindingEpoch = json.str("binding_epoch").orEmpty(),
        lastSummary = json.str("last_summary").orEmpty(),
        error = json.str("error")?.trim()?.takeIf { it.isNotEmpty() },
        createdAtMs = json.longVal("created_at_ms", 0L),
        updatedAtMs = json.longVal("updated_at_ms", 0L),
    )
}

internal fun parseControlMailboxMessage(json: JsonObject?): TeamControlMailboxMessage? {
    val body = json?.obj("message") ?: json ?: return null
    val messageId = body.str("message_id")?.trim().orEmpty()
    val recipientSessionId = body.str("recipient_session_id")?.trim().orEmpty()
    if (messageId.isEmpty() || recipientSessionId.isEmpty()) return null
    val rawMode = body.str("effective_mode")?.trim().orEmpty()
    val mode = TeamDeliveryMode.entries.firstOrNull { it.name.equals(rawMode, ignoreCase = true) }
        ?: TeamDeliveryMode.QUEUE
    return TeamControlMailboxMessage(
        messageId = messageId,
        recipientSessionId = recipientSessionId,
        senderSessionId = body.str("sender_session_id").orEmpty(),
        effectiveMode = mode,
        body = body.str("body").orEmpty(),
        fromSubscription = body.bool("from_subscription", false),
    )
}

internal fun parseControlSnapshot(json: JsonObject?): TeamControlSnapshot? {
    if (json == null || !json.bool("ok", false)) return null
    val epoch = json.str("epoch").orEmpty()
    val seq = json.longVal("seq", 0L)
    val nodesArray = json.arr("nodes")
    val nodes = buildList {
        nodesArray?.forEach { element ->
            parseControlNodeRecord(element as? JsonObject)?.let(::add)
        }
    }
    return TeamControlSnapshot(
        epoch = epoch,
        seq = seq,
        nodes = nodes,
        recovery = parseControlRecoveryStats(json.obj("recovery")),
    )
}

internal fun TeamProviderCapabilities.toControlJson(): JSONObject = JSONObject().apply {
    put("read_only", supportsReadOnly)
    put("worktree", supportsWorktree)
    put("steer", supportsSteer)
    put("queue", supportsQueue)
    put("interrupt", supportsInterrupt)
    put("multi_hop", supportsMultiHop)
}

/**
 * Capability-gated (`team-control-v1`) Rust control plane mirror with a single-consumer FIFO
 * write channel so rapid lifecycle transitions arrive at `agclio-local-bridge` in exact order
 * without ever blocking `TeamOrchestrator.registryMutex` or `NativeTeamRuntime.rootLifecycleMutex`.
 */
internal class RustTeamControlBridge(
    private val app: Application,
    scope: CoroutineScope,
    private val activeHostProvider: () -> RustLocalBridge.Session? = { RustPublicServices.localTeamHosts.value },
) : TeamControlBridge {

    private sealed class WriteOp {
        data class Nodes(val body: JSONObject) : WriteOp()
        data class DeliveredMailbox(
            val recipientSessionId: String,
            val senderSessionId: String,
            val mode: TeamDeliveryMode,
            val body: String,
            val sourceTurn: Int?,
        ) : WriteOp()
    }

    private val queue = Channel<WriteOp>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (op in queue) {
                try {
                    val host = currentControlHost() ?: continue
                    when (op) {
                        is WriteOp.Nodes -> {
                            RustPublicServices.teamControlNodes(app, op.body, expectedHost = host)
                        }
                        is WriteOp.DeliveredMailbox -> {
                            val enqueueBody = JSONObject().apply {
                                put("action", "enqueue")
                                put("recipient_session_id", op.recipientSessionId)
                                put("sender_session_id", op.senderSessionId)
                                put("mode", op.mode.name)
                                put("body", op.body)
                                put("from_subscription", false)
                                op.sourceTurn?.let { put("source_turn", it) }
                            }
                            val enqueued = RustPublicServices.teamControlMailbox(app, enqueueBody, expectedHost = host)
                            if (enqueued?.optBoolean("ok", false) == true) {
                                // Two-phase mailbox protocol: claim (QUEUED -> DISPATCHING), then ack (DISPATCHING -> DELIVERED).
                                val claimBody = JSONObject().apply {
                                    put("action", "claim")
                                    put("recipient_session_id", op.recipientSessionId)
                                }
                                val claimed = RustPublicServices.teamControlMailbox(app, claimBody, expectedHost = host)
                                val claimedId = claimed?.optJSONObject("message")
                                    ?.optString("message_id")
                                    ?.takeIf { it.isNotBlank() }
                                if (claimedId != null) {
                                    val ackBody = JSONObject().apply {
                                        put("action", "ack")
                                        put("message_id", claimedId)
                                        put("delivered", true)
                                    }
                                    RustPublicServices.teamControlMailbox(app, ackBody, expectedHost = host)
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Best-effort mirror; live Kotlin orchestration remains unaffected on bridge drop.
                }
            }
        }
    }

    private fun currentControlHost(expectedHost: RustLocalBridge.Session? = null): RustLocalBridge.Session? {
        if (AuthPreferences.isRemoteEndpoint()) return null
        val host = expectedHost ?: activeHostProvider() ?: return null
        return host.takeIf { it.isAlive && CAPABILITY_TEAM_CONTROL in it.capabilities }
    }

    override fun isActive(): Boolean = currentControlHost() != null

    override fun mirrorUpsertNode(node: TeamSessionNode) {
        val body = JSONObject().apply {
            put("action", "upsert")
            put("session_id", node.sessionId)
            put("root_session_id", node.rootSessionId)
            node.parentSessionId?.let { put("parent_session_id", it) }
            put("depth", node.depth)
            put("profile_id", node.profileId)
            put("agent_kind", node.agentKind.name)
            put("model_id", node.modelId)
            put("title", node.title)
            put("status", node.status.toControlPlaneStatus())
            put("read_only", node.readOnly)
            node.worktreePath?.let { put("worktree_path", it) }
            put("binding_epoch", node.bindingEpoch.orEmpty())
            put("capabilities", node.capabilities.toControlJson())
        }
        queue.trySend(WriteOp.Nodes(body))
    }

    override fun mirrorNodePhase(
        sessionId: String,
        status: TeamSessionStatus,
        summary: String?,
        triggeredBy: String?,
    ) {
        val body = JSONObject().apply {
            put("action", "phase")
            put("session_id", sessionId)
            put("status", status.toControlPlaneStatus())
            summary?.let { put("summary", it) }
            triggeredBy?.let { put("triggered_by", it) }
        }
        queue.trySend(WriteOp.Nodes(body))
    }

    override fun mirrorTurnFinished(
        sessionId: String,
        status: TeamSessionStatus,
        summary: String,
    ) {
        val body = JSONObject().apply {
            put("action", "turn_finished")
            put("session_id", sessionId)
            put("status", status.toControlPlaneStatus())
            put("summary", summary)
            // Rust team-control-v1 is the single source of truth for local wakeup coalescing:
            // let the supervisor batch child completions (2s quiet / 10s max) and emit wakeup_batch_flushed.
            put("immediate_wake", false)
            put("suppress_wakeup", false)
        }
        queue.trySend(WriteOp.Nodes(body))
    }

    override fun mirrorCloseRoot(rootSessionId: String) {
        val body = JSONObject().apply {
            put("action", "close_root")
            put("root_session_id", rootSessionId)
        }
        queue.trySend(WriteOp.Nodes(body))
    }

    override fun mirrorDeliveredMessage(
        recipientSessionId: String,
        senderSessionId: String,
        mode: TeamDeliveryMode,
        body: String,
        sourceTurn: Int?,
    ) {
        if (recipientSessionId.isBlank() || senderSessionId.isBlank() || body.isBlank()) return
        queue.trySend(
            WriteOp.DeliveredMailbox(
                recipientSessionId = recipientSessionId,
                senderSessionId = senderSessionId,
                mode = mode,
                body = body,
                sourceTurn = sourceTurn,
            ),
        )
    }

    override suspend fun fetchHealth(
        expectedHost: RustLocalBridge.Session?,
        previous: TeamControlHealthState?,
    ): TeamControlHealthState? {
        val host = currentControlHost(expectedHost) ?: return null
        val json = RustPublicServices.teamControlHealth(app, expectedHost = host)
        return parseControlHealth(json.toKotlinJsonObject(), previous)
    }

    override suspend fun fetchSnapshot(
        rootSessionId: String?,
        expectedHost: RustLocalBridge.Session?,
    ): TeamControlSnapshot? {
        val host = currentControlHost(expectedHost) ?: return null
        val json = RustPublicServices.teamControlSnapshot(app, rootSessionId = rootSessionId, expectedHost = host)
        return parseControlSnapshot(json.toKotlinJsonObject())
    }

    override suspend fun fetchEventsSince(
        epoch: String?,
        afterSeq: Long?,
        rootSessionId: String?,
        expectedHost: RustLocalBridge.Session?,
    ): JSONObject? {
        val host = currentControlHost(expectedHost) ?: return null
        return RustPublicServices.teamControlEventsSince(
            context = app,
            epoch = epoch,
            sinceSeq = afterSeq,
            rootSessionId = rootSessionId,
            expectedHost = host,
        )
    }

    override suspend fun claimNextMailboxMessage(
        recipientSessionId: String,
        expectedHost: RustLocalBridge.Session?,
    ): TeamControlMailboxMessage? {
        val host = currentControlHost(expectedHost) ?: return null
        val body = JSONObject().apply {
            put("action", "claim")
            put("recipient_session_id", recipientSessionId)
        }
        val response = RustPublicServices.teamControlMailbox(app, body, expectedHost = host)
        return parseControlMailboxMessage(response.toKotlinJsonObject())
    }

    override suspend fun ackMailboxMessage(
        messageId: String,
        delivered: Boolean,
        expectedHost: RustLocalBridge.Session?,
    ): Boolean {
        val host = currentControlHost(expectedHost) ?: return false
        val body = JSONObject().apply {
            put("action", "ack")
            put("message_id", messageId)
            put("delivered", delivered)
        }
        val response = RustPublicServices.teamControlMailbox(app, body, expectedHost = host)
        return response?.optBoolean("ok", false) == true
    }

    companion object {
        const val CAPABILITY_TEAM_CONTROL = "team-control-v1"
    }
}
