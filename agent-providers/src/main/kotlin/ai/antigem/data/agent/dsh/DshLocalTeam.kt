package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.extensions.teamMcpConfig
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamSessionNode
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices.TeamMcpEndpoint
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import android.app.Application
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap

private val dshTeamMcpMutex = Mutex()

internal fun dshTeamMcpServerName(sessionId: String): String =
    "agclio_team_${sessionId.take(8)}"

internal suspend fun upsertDshTeamMcp(
    rpc: DshRpcClient,
    sessionId: String,
    endpoint: TeamMcpEndpoint,
): String = dshTeamMcpMutex.withLock {
    val serverName = dshTeamMcpServerName(sessionId)
    val ns = rpc.describeSettings().firstOrNull { it.ns == DshBackendService.MCP_MANAGER_NAMESPACE }
        ?: error("DSH mcp-manager settings namespace unavailable")
    val configJson = teamMcpConfig(endpoint, AgentKind.DSH)
    rpc.mutateSettings(
        ns = DshBackendService.MCP_MANAGER_NAMESPACE,
        ops = listOf(DshSettingsOp.Set(listOf("servers", serverName), configJson)),
        expectedRevision = ns.revision,
    )
    serverName
}

/** Removing an override can restore a base entry. Only remove the unchanged row we installed. */
internal fun dshTeamMcpRemovalRevision(
    namespace: DshSettingsNamespace,
    serverName: String,
    endpoint: TeamMcpEndpoint,
): Int? {
    val base = namespace.base ?: return null
    val baseServers = base["servers"]
    if (!namespace.writable || (baseServers != null && (baseServers !is JsonObject || serverName in baseServers))) return null
    val owned = (namespace.user?.get("servers") as? JsonObject)?.get(serverName)
    return namespace.revision?.takeIf { owned == teamMcpConfig(endpoint, AgentKind.DSH) }
}

internal suspend fun removeDshTeamMcp(
    rpc: DshRpcClient,
    sessionId: String,
    endpoint: TeamMcpEndpoint,
) = dshTeamMcpMutex.withLock {
    val serverName = dshTeamMcpServerName(sessionId)
    runCatching {
        val ns = rpc.describeSettings().firstOrNull { it.ns == DshBackendService.MCP_MANAGER_NAMESPACE }
            ?: return@withLock
        val revision = dshTeamMcpRemovalRevision(ns, serverName, endpoint) ?: return@withLock
        rpc.mutateSettings(
            ns = DshBackendService.MCP_MANAGER_NAMESPACE,
            ops = listOf(DshSettingsOp.Unset(listOf("servers", serverName))),
            expectedRevision = revision,
        )
    }.onFailure {
        if (it is CancellationException) throw it
        Log.w("DshLocalTeam", "Unable to remove DSH team MCP $serverName")
    }
}

/** DSH-native local team enrollment, per-session MCP registration, and message delivery. */
class DshLocalTeam internal constructor(private val dsh: DshChatBackend) {
    private val app: Application? get() = dsh.service.context.applicationContext as? Application
    private val runtime: NativeTeamRuntime? get() = app?.let(NativeTeamRuntime::get)

    val sessions get() = runtime?.sessions
    val attemptReceiptChanges get() = runtime?.attemptReceiptChanges
    fun receiptScope(conversation: Conversation) = runtime?.receiptScope(conversation)
    fun receiptBelongsTo(node: TeamSessionNode, scope: String?) = runtime?.receiptBelongsTo(node, scope) == true
    suspend fun recoveredAttempts(scope: String) = runtime?.recoveredAttempts(scope).orEmpty()
    val statusFeedReady get() = runtime?.statusFeedReady

    suspend fun cancelChild(rootId: String, childId: String): Boolean =
        runtime?.cancelChild(rootId, childId) ?: false

    private val registeredRoots = ConcurrentHashMap<String, NativeTeamRuntime.Enrollment>()

    internal suspend fun onSessionCreated(
        sessionId: String,
        rpc: DshRpcClient,
        cwd: String?,
        modelId: String,
        title: String,
    ) {
        val application = app ?: return
        val teamRuntime = runtime ?: return
        if (AuthPreferences.isRemoteEndpoint() || DshLocalRuntime.usesRemoteEndpoint(application)) return
        if (AgentPreferences.hasChosenSync(application) &&
            !teamRuntime.hasEnabledMemberKind(AgentPreferences.enabledSync(application))
        ) {
            return
        }
        val runtimeEnv = dsh.service.nativeRuntimeId()?.let { RuntimeEnvironments.byId(application, it) }
            ?: RuntimeEnvironments.current(application)
        val workspace = RuntimeEnvironments.appWorkspacePath(application, cwd).takeIf { it.startsWith('/') }
            ?: cwd?.takeIf { it.startsWith('/') }
            ?: return
        val effectiveCwd = cwd?.takeIf { it.startsWith('/') } ?: workspace
        val enrollment = teamRuntime.enrollLocal(depth = 0, allowSpawn = true) ?: return

        var mcpAttached = false
        var registered = false
        try {
            upsertDshTeamMcp(rpc, sessionId, enrollment.endpoint)
            mcpAttached = true
            val binding = TeamRuntimeBinding(
                runtime = runtimeEnv,
                workspace = workspace,
                cwd = effectiveCwd,
                profile = AgentPersistentStorage.activeProfile(application),
            ) {
                dsh.service.connected.value &&
                    dsh.service.rpc === rpc &&
                    !DshLocalRuntime.usesRemoteEndpoint(application)
            }
            teamRuntime.registerRoot(
                id = sessionId,
                kind = AgentKind.DSH,
                model = modelId,
                title = title,
                enrollment = enrollment,
                binding = binding,
                canDispatch = { canDispatch(sessionId) },
                deliver = { text, mode -> deliver(sessionId, rpc, text, mode) },
            )
            registeredRoots[sessionId] = enrollment
            registered = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "Unable to register DSH local team root $sessionId", failure)
        } finally {
            if (!registered) {
                withContext(NonCancellable) {
                    runCatching { teamRuntime.revoke(enrollment) }
                    if (mcpAttached) removeDshTeamMcp(rpc, sessionId, enrollment.endpoint)
                }
            }
        }
    }

    internal suspend fun onSessionClosed(sessionId: String, rpc: DshRpcClient?) {
        val enrollment = registeredRoots.remove(sessionId) ?: return
        runtime?.stopRoot(sessionId, enrollment)
        if (rpc != null) {
            withContext(NonCancellable) {
                removeDshTeamMcp(rpc, sessionId, enrollment.endpoint)
            }
        }
    }

    internal suspend fun onDisconnect(rpc: DshRpcClient?) {
        val registrations = registeredRoots.entries.filter { (id, enrollment) ->
            registeredRoots.remove(id, enrollment)
        }
        val teamRuntime = runtime
        for ((id, enrollment) in registrations) teamRuntime?.stopRoot(id, enrollment)
        if (rpc != null && registrations.isNotEmpty()) {
            withContext(NonCancellable) {
                for ((id, enrollment) in registrations) {
                    removeDshTeamMcp(rpc, id, enrollment.endpoint)
                }
            }
        }
    }

    private fun canDispatch(id: String): Boolean {
        if (!dsh.service.connected.value) return false
        val plan = dsh.service._sessionControls.value?.takeIf { it.sessionId == dsh.service.currentConversation.value?.id }?.plan
        if (plan?.active == true || plan?.target == true) return false
        if (dsh.service.activePermissionPreset.value == "read-only") return false
        val current = dsh.service.currentConversation.value
        if (current != null && current.id == id) {
            return dsh.service.isStreaming.value || dsh.service.activeTranscript?.running == true
        }
        return true
    }

    private suspend fun deliver(
        id: String,
        rpc: DshRpcClient,
        text: String,
        mode: TeamDeliveryMode,
    ): Boolean {
        val application = app ?: return false
        if (!dsh.service.connected.value || dsh.service.rpc !== rpc ||
            DshLocalRuntime.usesRemoteEndpoint(application)
        ) {
            return false
        }
        val dshMode = if (mode == TeamDeliveryMode.STEER) "steer" else "queue"
        return runCatching {
            rpc.prompt(sessionId = id, text = text, mode = dshMode)
            true
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "Unable to deliver team message to DSH session $id: ${it.message}")
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "DshLocalTeam"
    }
}
