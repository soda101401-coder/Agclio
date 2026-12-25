package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.extensions.teamMcpConfig
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamSessionNode
import ai.antigem.data.local.RustPublicServices.TeamMcpEndpoint
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.protocol.dsh.DshSettingsNamespace
import android.app.Application
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap

internal fun dshTeamMcpServerName(sessionId: String): String =
    "agclio_team_${sessionId.take(8)}"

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

    internal suspend fun onDisconnect() {
        val registrations = registeredRoots.entries.filter { (id, enrollment) ->
            registeredRoots.remove(id, enrollment)
        }
        val teamRuntime = runtime
        for ((id, enrollment) in registrations) teamRuntime?.stopRoot(id, enrollment)
    }
}
