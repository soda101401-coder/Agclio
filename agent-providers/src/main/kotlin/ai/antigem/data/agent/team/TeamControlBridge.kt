package ai.antigem.data.agent.team

import ai.antigem.data.local.TeamControlCapabilities
import ai.antigem.data.local.TeamControlClient
import ai.antigem.data.local.TeamControlDeliveryMode
import ai.antigem.data.local.TeamControlNode
import ai.antigem.data.local.TeamControlNodeStatus
import ai.antigem.data.local.RustLocalBridge

/** Native execution observations go directly to the Rust owner and return its actual receipt. */
internal interface TeamControlBridge {
    suspend fun admission(body: org.json.JSONObject): org.json.JSONObject?
    suspend fun subagentSchedule(body: org.json.JSONObject): org.json.JSONObject? = null
    suspend fun observeNodePhase(
        sessionId: String,
        status: TeamSessionStatus,
        summary: String? = null,
        triggeredBy: String? = null,
    ): TeamControlNode?
    suspend fun observeTurnFinished(
        sessionId: String,
        status: TeamSessionStatus,
        summary: String,
    ): TeamControlNode?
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

/** Uses the same live control host for the request and the resulting authoritative observation. */
internal class RustTeamControlBridge(
    private val client: TeamControlClient,
    private val hostProvider: () -> RustLocalBridge.Session? = { null },
) : TeamControlBridge {
    override suspend fun admission(body: org.json.JSONObject): org.json.JSONObject? {
        val host = hostProvider() ?: return null
        return client.admission(body, host)?.takeIf { hostProvider() === host }
    }

    override suspend fun subagentSchedule(body: org.json.JSONObject): org.json.JSONObject? {
        val host = hostProvider() ?: return null
        return client.subagentSchedule(body, host)?.takeIf { hostProvider() === host }
    }

    override suspend fun observeNodePhase(
        sessionId: String,
        status: TeamSessionStatus,
        summary: String?,
        triggeredBy: String?,
    ): TeamControlNode? {
        val host = hostProvider() ?: return null
        return client.updateNodePhase(sessionId, status.toControlNodeStatus(), summary, triggeredBy, expectedHost = host)
            ?.takeIf { hostProvider() === host }
    }

    override suspend fun observeTurnFinished(
        sessionId: String,
        status: TeamSessionStatus,
        summary: String,
    ): TeamControlNode? {
        val host = hostProvider() ?: return null
        return client.turnFinished(sessionId, status.toControlNodeStatus(), summary, expectedHost = host)
            ?.takeIf { hostProvider() === host }
    }
}
