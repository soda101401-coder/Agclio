package com.agclio.data.agent.team

import com.agclio.data.local.RustPublicServices
import com.agclio.domain.model.AgentKind
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.security.MessageDigest
import java.util.UUID
import com.agclio.domain.util.toHexString

/** Queue admission is not proof the coordinator read the result or resumed. */
enum class TeamResultDelivery { NONE, UNCONFIRMED, QUEUED }

@Serializable
data class TeamAttemptReceipt(
    val taskId: String,
    val attemptId: String,
    val agentKind: AgentKind,
    val status: TeamSessionStatus,
    val observedAtMs: Long,
    val sessionId: String? = null,
    val delivery: TeamResultDelivery = TeamResultDelivery.NONE,
) {
    companion object {
        internal fun begin(kind: AgentKind, now: Long) = TeamAttemptReceipt(
            UUID.randomUUID().toString(), UUID.randomUUID().toString(), kind, TeamSessionStatus.PENDING, now,
        )
    }
}

internal fun teamReceiptScope(profile: String, runtime: String, workspace: String, root: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (value in listOf(profile, runtime, workspace.trimEnd('/').ifEmpty { "/" }, root)) {
        val bytes = value.encodeToByteArray()
        digest.update("${bytes.size}:".encodeToByteArray())
        digest.update(bytes)
    }
    return digest.digest().toHexString()
}

/**
 * Native runtime capabilities advertised per provider/profile so caller models can select
 * compatible specialists and TeamOrchestrator can preflight or degrade delivery cleanly.
 */
data class TeamProviderCapabilities(
    val supportsReadOnly: Boolean = true,
    val supportsWorktree: Boolean = true,
    val supportsSteer: Boolean = true,
    val supportsQueue: Boolean = true,
    val supportsInterrupt: Boolean = true,
    val supportsMultiHop: Boolean = true,
) {
    fun summaryTags(): List<String> = buildList {
        if (supportsReadOnly) add("read_only")
        if (supportsWorktree) add("worktree")
        if (supportsSteer) add("steer")
        if (supportsQueue) add("queue")
        if (supportsInterrupt) add("interrupt")
        if (supportsMultiHop) add("multi_hop")
    }
}

data class TeamMemberProfile(
    val id: String,
    val displayName: String,
    val agentKind: AgentKind,
    val modelId: String,
    val roleDescription: String = "",
    val available: Boolean = true,
    val roleInstructions: String = "",
    val acpProviderId: String? = null,
    val capabilities: TeamProviderCapabilities = TeamProviderCapabilities(),
)

enum class TeamSessionStatus {
    PENDING,
    RUNNING,
    IDLE,
    WAITING_APPROVAL,
    WAITING_INPUT,
    CANCEL_REQUESTED,
    REJECTED,
    COMPLETED,
    FAILED,
    CANCELLED,
    UNCONFIRMED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED || this == REJECTED || this == UNCONFIRMED
}

enum class TeamDeliveryMode {
    STEER,
    QUEUE,
    INTERRUPT,
}

/** A provider-observed phase, kept independently of the internal orchestration outcome. */
data class TeamStatusReceipt(val status: TeamSessionStatus, val observedAtMs: Long)

data class TeamSessionNode(
    val sessionId: String,
    val parentSessionId: String?,
    val rootSessionId: String,
    val depth: Int,
    val profileId: String,
    val agentKind: AgentKind,
    val modelId: String,
    val title: String,
    val worktreePath: String?,
    val readOnly: Boolean,
    val status: TeamSessionStatus,
    val lastSummary: String,
    val turnCount: Int,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val unconfirmedReceipt: TeamStatusReceipt? = null,
    val endReceiptAfterClose: TeamStatusReceipt? = null,
    val attempt: TeamAttemptReceipt? = null,
    internal val receiptScope: String? = null,
    internal val bindingEpoch: String? = null,
    internal val hasKeyedReceipt: Boolean = false,
    val roleInstructions: String = "",
    val capabilities: TeamProviderCapabilities = TeamProviderCapabilities(),
    val nativeOwner: TeamNativeOwner? = null,
)

data class TeamNativeOwner(val profile:String,val provider:String,val conversationId:String,val runtimeId:String?,val generation:String?=null,val executionId:String?=null)
private fun TeamNativeOwner.matchesNativeScope(profile: String, provider: String, conversation: String,
    runtime: String, generation: String): Boolean = this.profile == profile && this.provider == provider &&
        conversationId == conversation && runtimeId == runtime && (this.generation ?: executionId) == generation
internal fun TeamNativeOwner.matchesPhoneScope(owner: com.agclio.data.local.RuntimeBridgeHooks.PhoneFocusScope):Boolean =
    matchesNativeScope(owner.profile, owner.provider, owner.thread, owner.runtime, owner.generation)
internal fun TeamNativeOwner.matchesBrowserScope(owner: com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner): Boolean =
    matchesNativeScope(owner.profile, owner.provider, owner.conversationId, owner.runtimeId, owner.generation)
internal fun teamNodeId(owner:TeamNativeOwner,epoch:String):String {
    val hash=java.security.MessageDigest.getInstance("SHA-256")
    for(value in listOf(owner.profile,owner.provider,owner.conversationId,epoch)){val bytes=value.encodeToByteArray();hash.update("${bytes.size}:".encodeToByteArray());hash.update(bytes)}
    return "team-"+hash.digest().toHexString()
}
internal fun TeamNativeOwner.toNativeJson()=org.json.JSONObject().put("profile",profile).put("provider",provider).put("conversationId",conversationId).put("runtimeId",runtimeId ?: org.json.JSONObject.NULL).put("generation",generation ?: org.json.JSONObject.NULL).put("executionId",executionId ?: org.json.JSONObject.NULL)

data class TeamGuardrails(
    val maxDepth: Int = 3,
    val maxChildrenPerParent: Int = 32,
    val maxTotalActive: Int = 64,
    val maxTurnsPerChild: Int = 16,
    val summaryMaxChars: Int = 2000,
)

data class TeamToolResult(
    val ok: Boolean,
    val text: String,
    val structured: JsonObject? = null,
)

/** Explicit built-in Dot workflow surface, separate from CLI/provider identity. */
enum class TeamWorkSurface { VIDEO, NOVEL }

data class TeamChildSpawnRequest(
    val parentSessionId: String,
    val rootSessionId: String,
    val depth: Int,
    val profile: TeamMemberProfile,
    val title: String,
    val prompt: String,
    val worktreePath: String? = null,
    val readOnly: Boolean = false,
    val dotImMode: Boolean = false,
    val isolatedDotBranch: Boolean = false,
    val reasoningEffort: String? = null,
    val attemptId: String? = null,
    internal val bindingEpoch: String? = null,
    internal val teamMcpEndpoint: RustPublicServices.TeamMcpEndpoint? = null,
    val workSurface: TeamWorkSurface? = null,
    val workspaceStrategy: String = "shared",
    internal val inheritedDotWork: Boolean = false,
) {
    /** Dot WORK has the user's full native work authorization; ordinary Team and pure chat
     * retain their own policies. This is not Android permission or a request response. */
    internal val autonomousDotWork: Boolean
        get() = (isolatedDotBranch || inheritedDotWork) && !dotImMode && !readOnly
}

/** A provider's preflight refused before it could create or start a child. */
internal class TeamDispatchRefused(message: String) : IllegalStateException(message)

data class TeamSpawnedSession(
    val sessionId: String,
    val worktreePath: String? = null,
    val initialStatus: TeamSessionStatus = TeamSessionStatus.RUNNING,
    val start: (() -> Unit)? = null,
    val abandon: (suspend () -> Unit)? = null,
    val capabilities: TeamProviderCapabilities? = null,
    val nativeOwner: TeamNativeOwner? = null,
)

interface TeamProfileDirectory {
    suspend fun listProfiles(providerFilter: AgentKind? = null): List<TeamMemberProfile>
    suspend fun forSession(sessionId: String, provider: AgentKind?): List<TeamMemberProfile> = listProfiles(provider)
}

interface TeamSessionDriver {
    suspend fun spawnChild(request: TeamChildSpawnRequest): TeamSpawnedSession
    suspend fun deliverMessage(sessionId: String, message: String, mode: TeamDeliveryMode): Boolean
    suspend fun cancelSession(sessionId: String, reason: String?): Boolean
    suspend fun deliverResult(sessionId: String, message: String, bindingEpoch: String?): Boolean =
        deliverMessage(sessionId, message, TeamDeliveryMode.QUEUE)
}
