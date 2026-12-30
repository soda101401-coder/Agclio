package com.agclio.data.agent.team

import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.TeamControlNode
import com.agclio.data.local.localTeamHosts
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import com.agclio.domain.model.Conversation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject

internal data class ChildRetrySpec(
    val rootId: String,
    val prompt: String,
    val roleInstructions: String,
    val title: String,
    val readOnly: Boolean,
    val worktreePath: String?,
)

internal suspend fun retryChildImpl(
    runtime: NativeTeamRuntime,
    rootId: String,
    child: TeamControlNode,
): Boolean = withContext(Dispatchers.IO) {
    val bindingEpoch = runtime.liveBindingEpochForRoot(rootId) ?: return@withContext false
    val saved = runtime.childRetrySpecs[child.sessionId]
    val prompt = saved?.prompt?.takeIf { it.isNotBlank() }
        ?: recoverChildFirstUserPrompt(child)
        ?: child.title.ifBlank { child.profileId }
    val title = saved?.title?.takeIf { it.isNotBlank() }
        ?: child.title.takeIf { it.isNotBlank() }
    val roleInstructions = saved?.roleInstructions?.takeIf { it.isNotBlank() }
    val worktreePath = (saved?.worktreePath ?: child.worktreePath)?.takeIf { it.isNotBlank() }
    val args = JSONObject().apply {
        put("profile_id", child.profileId)
        put("prompt", prompt)
        title?.let { put("title", it) }
        roleInstructions?.let { put("role_instructions", it) }
        put("read_only", saved?.readOnly ?: child.readOnly)
        worktreePath?.let { put("worktree_path", it) }
    }
    runtime.orchestrator.handleMcpToolCall(
        rootId,
        TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
        Json.parseToJsonElement(args.toString()) as JsonObject,
        bindingEpoch,
    ).ok
}

internal suspend fun dispatchDirectMentionImpl(
    runtime: NativeTeamRuntime,
    callerSessionId: String,
    profileId: String,
    prompt: String,
    worktreePath: String? = null,
    handoffContext: String? = null,
    title: String? = null,
): TeamToolResult = withContext(Dispatchers.IO) {
    val bindingEpoch = runtime.liveBindingEpochForCaller(callerSessionId)
        ?: return@withContext TeamToolResult(false, "Team runtime unavailable")
    val args = JSONObject().apply {
        put("profile_id", profileId)
        put("prompt", prompt)
        title?.trim()?.takeIf { it.isNotBlank() }?.let { put("title", it) }
        handoffContext?.trim()?.takeIf { it.isNotBlank() }?.let { put("handoff_context", it) }
        worktreePath?.takeIf { it.isNotBlank() }?.let { put("worktree_path", it) }
    }
    runtime.orchestrator.handleMcpToolCall(
        callerSessionId,
        TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
        Json.parseToJsonElement(args.toString()) as JsonObject,
        bindingEpoch,
    )
}

internal suspend fun previewLocalProfilesImpl(
    runtime: NativeTeamRuntime,
    conversation: Conversation,
): List<TeamMemberProfile> = withContext(Dispatchers.IO) {
    if (AuthPreferences.isRemoteEndpoint() || conversation.readOnly || conversation.isCloud) {
        return@withContext emptyList()
    }
    val host = RustPublicServices.localTeamHosts.value?.takeIf { it.isAlive } ?: return@withContext emptyList()
    val activeRuntime = RuntimeEnvironments.current(runtime.app)
    val profile = AgentPersistentStorage.activeProfile(runtime.app)
    val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') }
        ?: runtime.app.filesDir.absolutePath
    val binding = TeamRuntimeBinding(
        runtime = activeRuntime,
        workspace = workspace,
        cwd = workspace,
        profile = profile,
        isLive = {
            !AuthPreferences.isRemoteEndpoint() &&
                AgentPersistentStorage.activeProfile(runtime.app) == profile &&
                RuntimeEnvironments.current(runtime.app).id == activeRuntime.id
        },
    )
    runtime.enumerateProfiles(binding, host, provider = null)
}

internal suspend fun respondChildApprovalImpl(
    child: TeamControlNode,
    allow: Boolean,
): Boolean = withContext(Dispatchers.IO) {
    val ownerWire = child.nativeOwner ?: return@withContext false
    val host = RustPublicServices.localTeamHosts.value?.takeIf { it.isAlive } ?: return@withContext false
    val provider = ProviderId.entries.firstOrNull { it.wire == ownerWire.provider } ?: return@withContext false
    val owner = TeamNativeOwner(
        ownerWire.profile,
        ownerWire.provider,
        ownerWire.conversationId,
        ownerWire.runtimeId,
        ownerWire.generation,
        ownerWire.executionId,
    )
    val key = SessionKey(owner.profile, provider, owner.conversationId)
    val headers = owner.dotHeaders()
    val client = AgclioSessionClient({ host.baseUrl }, { mapOf(host.authHeaderName to "1") })
    val snapshot = client.snapshot(key, headers).getOrNull() ?: return@withContext false
    val pending = snapshot.pendingApprovals.firstOrNull { item ->
        !item.kind.contains("question", ignoreCase = true) &&
            !item.kind.contains("elicitation", ignoreCase = true)
    } ?: return@withContext false
    val resultPayload = if (allow) {
        val choiceId = pending.options.firstOrNull { opt ->
            opt.kind?.startsWith("allow", ignoreCase = true) == true ||
                opt.id.equals("accept", ignoreCase = true) ||
                opt.id.equals("allow", ignoreCase = true) ||
                opt.id.equals("approve", ignoreCase = true) ||
                opt.id.equals("once", ignoreCase = true)
        }?.id ?: pending.options.firstOrNull { opt ->
            opt.kind?.startsWith("reject", ignoreCase = true) != true &&
                !opt.id.contains("reject", ignoreCase = true) &&
                !opt.id.contains("deny", ignoreCase = true) &&
                !opt.id.contains("decline", ignoreCase = true) &&
                !opt.id.contains("cancel", ignoreCase = true)
        }?.id ?: "accept"
        buildJsonObject {
            put("choiceId", choiceId)
            put("decision", choiceId)
        }
    } else {
        pending.options.firstOrNull { opt ->
            opt.kind?.startsWith("reject", ignoreCase = true) == true ||
                opt.id.contains("reject", ignoreCase = true) ||
                opt.id.contains("deny", ignoreCase = true) ||
                opt.id.contains("decline", ignoreCase = true)
        }?.id?.let { denyId ->
            buildJsonObject {
                put("choiceId", denyId)
                put("decision", denyId)
            }
        }
    }
    val errorPayload = if (!allow && resultPayload == null) {
        buildJsonObject { put("cancelled", true) }
    } else null
    client.respondApproval(
        key = key,
        requestId = pending.requestId,
        result = resultPayload,
        error = errorPayload,
        extraHeaders = headers,
    ).isSuccess
}

private suspend fun recoverChildFirstUserPrompt(child: TeamControlNode): String? {
    val ownerWire = child.nativeOwner ?: return null
    val host = RustPublicServices.localTeamHosts.value?.takeIf { it.isAlive } ?: return null
    val provider = ProviderId.entries.firstOrNull { it.wire == ownerWire.provider } ?: return null
    val owner = TeamNativeOwner(
        ownerWire.profile,
        ownerWire.provider,
        ownerWire.conversationId,
        ownerWire.runtimeId,
        ownerWire.generation,
        ownerWire.executionId,
    )
    val key = SessionKey(owner.profile, provider, owner.conversationId)
    val headers = owner.dotHeaders()
    val client = AgclioSessionClient({ host.baseUrl }, { mapOf(host.authHeaderName to "1") })
    val snapshot = client.snapshot(key, headers).getOrNull() ?: return null
    return snapshot.messages.firstOrNull {
        it.role.equals("user", ignoreCase = true) && it.text.isNotBlank()
    }?.text?.trim()
}
