package ai.antigem.data.agent.team

import ai.antigem.data.local.TeamControlCapabilities
import ai.antigem.data.local.TeamControlClient
import ai.antigem.data.local.TeamControlDeliveryMode
import ai.antigem.data.local.TeamControlNodeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Non-blocking FIFO write adapter invoked by [TeamOrchestrator] outside all locks.
 * Delegates all actual HTTP transport and canonical wire models to `core-platform`'s
 * [TeamControlClient], keeping orchestration decoupled from Android Context for pure-JVM tests.
 */
internal interface TeamControlBridge {
    fun isActive(): Boolean = false
    val ownsOrchestration:Boolean get()=false
    suspend fun admission(body:org.json.JSONObject):org.json.JSONObject?=null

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
}

internal fun TeamSessionStatus.toControlNodeStatus(): TeamControlNodeStatus = when (this) {
    TeamSessionStatus.PENDING -> TeamControlNodeStatus.PENDING
    TeamSessionStatus.RUNNING -> TeamControlNodeStatus.RUNNING
    TeamSessionStatus.IDLE -> TeamControlNodeStatus.IDLE
    TeamSessionStatus.WAITING_APPROVAL -> TeamControlNodeStatus.WAITING_APPROVAL
    TeamSessionStatus.WAITING_INPUT -> TeamControlNodeStatus.WAITING_INPUT
    TeamSessionStatus.COMPLETED -> TeamControlNodeStatus.COMPLETED
    TeamSessionStatus.FAILED -> TeamControlNodeStatus.FAILED
    TeamSessionStatus.CANCEL_REQUESTED -> TeamControlNodeStatus.CANCEL_REQUESTED
    TeamSessionStatus.CANCELLED -> TeamControlNodeStatus.CANCELLED
    TeamSessionStatus.REJECTED -> TeamControlNodeStatus.FAILED
    TeamSessionStatus.UNCONFIRMED -> TeamControlNodeStatus.INTERRUPTED
}

internal fun TeamControlNodeStatus.toSessionStatus(): TeamSessionStatus = when (this) {
    TeamControlNodeStatus.PENDING -> TeamSessionStatus.PENDING
    TeamControlNodeStatus.RUNNING -> TeamSessionStatus.RUNNING
    TeamControlNodeStatus.IDLE -> TeamSessionStatus.IDLE
    TeamControlNodeStatus.WAITING_APPROVAL -> TeamSessionStatus.WAITING_APPROVAL
    TeamControlNodeStatus.WAITING_INPUT -> TeamSessionStatus.WAITING_INPUT
    TeamControlNodeStatus.COMPLETED -> TeamSessionStatus.COMPLETED
    TeamControlNodeStatus.FAILED -> TeamSessionStatus.FAILED
    TeamControlNodeStatus.CANCEL_REQUESTED -> TeamSessionStatus.CANCEL_REQUESTED
    TeamControlNodeStatus.CANCELLED -> TeamSessionStatus.CANCELLED
    TeamControlNodeStatus.INTERRUPTED -> TeamSessionStatus.UNCONFIRMED
}

internal fun TeamDeliveryMode.toControlDeliveryMode(): TeamControlDeliveryMode = when (this) {
    TeamDeliveryMode.QUEUE -> TeamControlDeliveryMode.QUEUE
    TeamDeliveryMode.STEER -> TeamControlDeliveryMode.STEER
    TeamDeliveryMode.INTERRUPT -> TeamControlDeliveryMode.INTERRUPT
}

internal fun TeamProviderCapabilities.toControlCapabilities(): TeamControlCapabilities =
    TeamControlCapabilities(
        readOnly = supportsReadOnly,
        worktree = supportsWorktree,
        steer = supportsSteer,
        queue = supportsQueue,
        interrupt = supportsInterrupt,
        multiHop = supportsMultiHop,
    )

/**
 * Single-consumer FIFO write queue backed by the shared [TeamControlClient] in `core-platform`
 * so rapid lifecycle transitions arrive at `agclio-local-bridge` in exact order without ever
 * blocking `TeamOrchestrator.registryMutex` or `NativeTeamRuntime.rootLifecycleMutex`.
 */
internal class RustTeamControlBridge(
    private val client: TeamControlClient,
    scope: CoroutineScope,
    private val hostProvider:()->ai.antigem.data.local.RustLocalBridge.Session?={null},
) : TeamControlBridge {

    private sealed class WriteOp {
        data class UpsertNode(val node: TeamSessionNode) : WriteOp()
        data class NodePhase(
            val sessionId: String,
            val status: TeamControlNodeStatus,
            val summary: String?,
            val triggeredBy: String?,
        ) : WriteOp()
        data class TurnFinished(
            val sessionId: String,
            val status: TeamControlNodeStatus,
            val summary: String,
        ) : WriteOp()
        data class CloseRoot(val rootSessionId: String) : WriteOp()
        data class DeliveredMailbox(
            val recipientSessionId: String,
            val senderSessionId: String,
            val mode: TeamControlDeliveryMode,
            val body: String,
            val sourceTurn: Int?,
        ) : WriteOp()
    }

    private val queue = Channel<WriteOp>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (op in queue) {
                try {
                    if (!client.isActive()) continue
                    when (op) {
                        is WriteOp.UpsertNode -> {
                            val node = op.node
                            client.upsertNode(
                                sessionId = node.sessionId,
                                rootSessionId = node.rootSessionId,
                                parentSessionId = node.parentSessionId,
                                depth = node.depth,
                                profileId = node.profileId,
                                agentKind = node.agentKind.name,
                                modelId = node.modelId,
                                title = node.title,
                                status = node.status.toControlNodeStatus(),
                                readOnly = node.readOnly,
                                worktreePath = node.worktreePath,
                                bindingEpoch = node.bindingEpoch.orEmpty(),
                                capabilities = node.capabilities.toControlCapabilities(),
                            )
                        }
                        is WriteOp.NodePhase -> {
                            client.updateNodePhase(
                                sessionId = op.sessionId,
                                status = op.status,
                                summary = op.summary,
                                triggeredBy = op.triggeredBy,
                            )
                        }
                        is WriteOp.TurnFinished -> {
                            // Rust team-control-v1 is the single source of truth for local wakeup coalescing:
                            // let the supervisor batch child completions (2s quiet / 10s max) and emit wakeup_batch_flushed.
                            client.turnFinished(
                                sessionId = op.sessionId,
                                status = op.status,
                                summary = op.summary,
                                immediateWake = false,
                                suppressWakeup = false,
                            )
                        }
                        is WriteOp.CloseRoot -> {
                            client.closeRoot(op.rootSessionId)
                        }
                        is WriteOp.DeliveredMailbox -> {
                            client.enqueueMailbox(
                                recipientSessionId = op.recipientSessionId,
                                senderSessionId = op.senderSessionId,
                                bodyText = op.body,
                                mode = op.mode,
                                fromSubscription = false,
                                sourceTurn = op.sourceTurn,
                                recordedDelivery = true,
                            )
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

    override fun isActive(): Boolean = client.isActive()
    override val ownsOrchestration:Boolean get()=true
    override suspend fun admission(body:org.json.JSONObject):org.json.JSONObject? {
        val host=hostProvider() ?: return null
        return client.admission(body,host)?.takeIf { hostProvider()===host }
    }

    override fun mirrorUpsertNode(node: TeamSessionNode) {
        queue.trySend(WriteOp.UpsertNode(node))
    }

    override fun mirrorNodePhase(
        sessionId: String,
        status: TeamSessionStatus,
        summary: String?,
        triggeredBy: String?,
    ) {
        queue.trySend(
            WriteOp.NodePhase(
                sessionId = sessionId,
                status = status.toControlNodeStatus(),
                summary = summary,
                triggeredBy = triggeredBy,
            ),
        )
    }

    override fun mirrorTurnFinished(
        sessionId: String,
        status: TeamSessionStatus,
        summary: String,
    ) {
        queue.trySend(
            WriteOp.TurnFinished(
                sessionId = sessionId,
                status = status.toControlNodeStatus(),
                summary = summary,
            ),
        )
    }

    override fun mirrorCloseRoot(rootSessionId: String) {
        queue.trySend(WriteOp.CloseRoot(rootSessionId))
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
                mode = mode.toControlDeliveryMode(),
                body = body,
                sourceTurn = sourceTurn,
            ),
        )
    }
}
