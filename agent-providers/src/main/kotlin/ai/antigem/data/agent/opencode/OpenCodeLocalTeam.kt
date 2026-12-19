package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.extensions.AGCLIO_TEAM_MCP_NAME
import ai.antigem.data.agent.extensions.reconcileLocalTeamMcp
import ai.antigem.data.agent.extensions.scopedTeamMcpName
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamSessionNode
import ai.antigem.data.agent.team.teamWorkspace
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

private val openCodeTeamMcpMutex = Mutex()

internal suspend fun upsertOpenCodeTeamMcp(
    context: Context,
    client: OpenCodeBridgeClient,
    endpoint: RustPublicServices.TeamMcpEndpoint,
    scope: OpenCodeBridgeClient.McpLocation,
): String? = openCodeTeamMcpMutex.withLock {
    val actor = endpoint.headers["X-Agclio-Team-Session"]?.takeIf { it.isNotBlank() }
        ?: return@withLock null
    val callerToken = endpoint.headers["X-Agclio-Team-Token"]?.takeIf { it.isNotBlank() }
        ?: return@withLock null
    val serverName = scopedTeamMcpName(actor)
    val existing = client.mcpList(scope).getOrThrow()
        .firstOrNull { it.name == serverName }
    reconcileLocalTeamMcp(
        context = context,
        agent = AgentKind.OPENCODE,
        callerSessionId = actor,
        callerToken = callerToken,
        shouldAttach = true,
        existingPresent = existing != null,
        existingConfig = existing?.config,
        onRemove = {
            client.removeMcp(serverName, location = scope).getOrThrow()
        },
        onUpsert = { resolved, _ ->
            client.addRemoteMcp(
                serverName,
                resolved.url,
                resolved.headers,
                location = scope,
            ).getOrThrow()
        },
    )
    serverName
}

internal suspend fun removeOpenCodeTeamMcp(
    context: Context,
    client: OpenCodeBridgeClient,
    serverName: String,
    scope: OpenCodeBridgeClient.McpLocation,
) = openCodeTeamMcpMutex.withLock {
    if (AuthPreferences.isRemoteEndpoint() || !scope.native) return@withLock
    runCatching {
        val existing = client.mcpList(scope).getOrNull()
            ?.firstOrNull { it.name == serverName }
        reconcileLocalTeamMcp(
            context = context,
            agent = AgentKind.OPENCODE,
            callerSessionId = null,
            callerToken = null,
            shouldAttach = false,
            existingPresent = existing != null,
            existingConfig = existing?.config,
            onRemove = {
                client.removeMcp(serverName, location = scope).getOrThrow()
            },
            onUpsert = { _, _ -> },
        )
    }.onFailure {
        if (it is CancellationException) throw it
        Log.w("OpenCodeLocalTeam", "Unable to remove OpenCode local team MCP $serverName: ${it.message}")
    }
}

/** OpenCode-native local team enrollment, MCP attachment, and message delivery. */
class OpenCodeLocalTeam internal constructor(private val openCode: OpenCodeChatBackend) {
    private val runtime get() = NativeTeamRuntime.get(openCode.application)
    val sessions get() = runtime.sessions
    val attemptReceiptChanges get() = runtime.attemptReceiptChanges
    fun receiptScope(conversation: Conversation) = runtime.receiptScope(conversation)
    fun receiptBelongsTo(node: TeamSessionNode, scope: String?) = runtime.receiptBelongsTo(node, scope)
    suspend fun recoveredAttempts(scope: String) = runtime.recoveredAttempts(scope)
    val statusFeedReady get() = runtime.statusFeedReady

    suspend fun cancelChild(rootId: String, childId: String): Boolean = runtime.cancelChild(rootId, childId)

    internal data class PreparedRoot(
        val enrollment: NativeTeamRuntime.Enrollment,
        val mcpServerName: String,
        val binding: TeamRuntimeBinding,
        val scope: OpenCodeBridgeClient.McpLocation,
    )

    private data class ActiveRoot(
        val enrollment: NativeTeamRuntime.Enrollment,
        val mcpServerName: String,
        val scope: OpenCodeBridgeClient.McpLocation,
    )

    private val activeRoots = ConcurrentHashMap<String, ActiveRoot>()

    internal suspend fun prepareRoot(
        conversation: Conversation,
        preferredScope: OpenCodeBridgeClient.McpLocation? = null,
    ): PreparedRoot? {
        val app = openCode.application
        if (AuthPreferences.isRemoteEndpoint() || conversation.readOnly ||
            conversation.isCloud || conversation.paseo || conversation.acpProvider != null
        ) {
            return null
        }
        val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') } ?: return null
        if (AgentPreferences.hasChosenSync(app) &&
            !runtime.hasEnabledMemberKind(AgentPreferences.enabledSync(app))
        ) {
            return null
        }
        val currentRuntime = RuntimeEnvironments.current(app)
        val scope = preferredScope ?: runCatching {
            openCode.client.catalogLocation(expectedRuntimeId = currentRuntime.id)
        }.onFailure { if (it is CancellationException) throw it }.getOrNull() ?: return null
        if (!scope.native) return null

        val cwd = openCode.workspacePath(conversation) ?: workspace
        val enrollment = runtime.enrollLocal(depth = 0, allowSpawn = true) ?: return null
        val plannedServerName = scopedTeamMcpName(enrollment.actor)
        val mcpServerName = try {
            attachTeamMcp(enrollment, scope)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                runtime.revoke(enrollment)
                removeTeamMcp(plannedServerName, scope)
            }
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "Unable to attach OpenCode local team MCP", failure)
            withContext(NonCancellable) {
                runtime.revoke(enrollment)
                removeTeamMcp(plannedServerName, scope)
            }
            return null
        }
        if (mcpServerName == null) {
            withContext(NonCancellable) {
                runtime.revoke(enrollment)
                removeTeamMcp(plannedServerName, scope)
            }
            return null
        }
        val binding = TeamRuntimeBinding(
            runtime = currentRuntime,
            workspace = workspace,
            cwd = cwd,
            profile = AgentPersistentStorage.activeProfile(app),
        ) {
            !AuthPreferences.isRemoteEndpoint() &&
                openCode.state.value != OpenCodeState.DISABLED &&
                openCode.state.value != OpenCodeState.OFFLINE
        }
        return PreparedRoot(
            enrollment = enrollment,
            mcpServerName = mcpServerName,
            binding = binding,
            scope = scope,
        )
    }

    internal suspend fun completeRoot(
        prepared: PreparedRoot?,
        sessionId: String,
        modelId: String,
        title: String,
    ) {
        if (prepared == null) return
        try {
            runtime.registerRoot(
                id = sessionId,
                kind = AgentKind.OPENCODE,
                model = modelId,
                title = title,
                enrollment = prepared.enrollment,
                binding = prepared.binding,
                canDispatch = { canDispatch(sessionId) },
                deliver = { text, mode -> deliverToSession(sessionId, prepared.scope, text, mode) },
            )
            activeRoots[sessionId] = ActiveRoot(prepared.enrollment, prepared.mcpServerName, prepared.scope)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { cleanupPrepared(prepared) }
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "Unable to register OpenCode team root $sessionId", failure)
            withContext(NonCancellable) { cleanupPrepared(prepared) }
        }
    }

    internal suspend fun abortPrepared(prepared: PreparedRoot?) {
        if (prepared == null) return
        withContext(NonCancellable) { cleanupPrepared(prepared) }
    }

    internal fun onSessionDeleted(sessionId: String) {
        val removed = activeRoots.remove(sessionId)
        runtime.stopRoot(sessionId)
        if (removed != null) {
            openCode.backendScope.launch {
                withContext(NonCancellable) {
                    runCatching { runtime.revoke(removed.enrollment) }
                    removeTeamMcp(removed.mcpServerName, removed.scope)
                }
            }
        }
    }

    internal fun onStop() {
        val snapshot = activeRoots.entries.toList()
        activeRoots.clear()
        val scopes = mutableListOf<OpenCodeBridgeClient.McpLocation>()
        for ((id, active) in snapshot) {
            runtime.stopRoot(id)
            if (scopes.none { openCode.client.sameServer(it, active.scope) }) {
                scopes += active.scope
            }
        }
        if (snapshot.isEmpty()) return
        openCode.backendScope.launch {
            withContext(NonCancellable) {
                for ((_, active) in snapshot) {
                    runCatching { runtime.revoke(active.enrollment) }
                    removeTeamMcp(active.mcpServerName, active.scope)
                }
                for (scope in scopes) {
                    removeTeamMcp(AGCLIO_TEAM_MCP_NAME, scope)
                }
            }
        }
    }

    private suspend fun attachTeamMcp(
        enrollment: NativeTeamRuntime.Enrollment,
        scope: OpenCodeBridgeClient.McpLocation,
    ): String? = upsertOpenCodeTeamMcp(openCode.application, openCode.client, enrollment.endpoint, scope)

    private suspend fun cleanupPrepared(prepared: PreparedRoot) {
        runCatching { runtime.revoke(prepared.enrollment) }
        removeTeamMcp(prepared.mcpServerName, prepared.scope)
    }

    private suspend fun removeTeamMcp(serverName: String, scope: OpenCodeBridgeClient.McpLocation) =
        removeOpenCodeTeamMcp(openCode.application, openCode.client, serverName, scope)

    private fun canDispatch(id: String): Boolean =
        openCode._agent.value != "plan" && id in openCode.running

    private suspend fun deliverToSession(
        id: String,
        scope: OpenCodeBridgeClient.McpLocation,
        text: String,
        mode: TeamDeliveryMode,
    ): Boolean {
        if (AuthPreferences.isRemoteEndpoint()) return false
        val targetScope = runCatching {
            openCode.client.verifyLocation(scope)
            scope
        }.getOrElse {
            runCatching { openCode.client.mcpLocation(null, id) }.getOrNull() ?: return false
        }
        val msgId = OpenCodeChatBackend.newId("msg", descending = false)
        val body = buildJsonObject {
            put("id", msgId)
            put("text", text)
        }
        val posted = openCode.client.post("/session/$id/prompt", body, targetScope)
        if (posted.isFailure) return false
        if (mode == TeamDeliveryMode.STEER) {
            val itemSegment = URLEncoder.encode(msgId, "UTF-8").replace("+", "%20")
            openCode.client.api(
                "PATCH",
                "/session/$id/inbox/$itemSegment",
                buildJsonObject { put("delivery", "steer") },
                targetScope,
            )
        }
        return true
    }

    companion object {
        private const val TAG = "OpenCodeLocalTeam"
    }
}
