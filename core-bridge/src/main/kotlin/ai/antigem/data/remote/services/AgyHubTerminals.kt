package ai.antigem.data.remote.services

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyAccounts
import org.json.JSONArray
import org.json.JSONObject

/** Native Hub terminal inventory, separate from Android/Runtime-owned PTYs.
 * Only explicitly owned conversation terminals can be managed.
 */
object AgyHubTerminals {
    data class Terminal(val id: String, val title: String, val cwd: String, val pid: Int?,
        val workspaceUri: String, val createdAt: String?)
    internal data class Origin(val endpoint: String, val bridge: String, val host: String?,
        val generation: Long?, val accountRevision: Long, val executionRevision: Long, val rust: Boolean)
    class Snapshot internal constructor(val conversationId: String, val terminals: List<Terminal>,
        val omitted: Int, internal val origin: Origin)
    data class CloseResult(val stillListed: Boolean, val snapshot: Snapshot)

    private fun origin(hub: String): Origin {
        check(AuthPreferences.currentHubUrl == hub)
        val state = LocalServerManager.agyHubPreviewStatus.value
        val rust = LocalServerManager.ownsAgyHub()
        if (rust) checkNotNull(LocalServerManager.currentAgyHubRpcBinding())
        return Origin(hub, AuthPreferences.currentBridgeHttpUrl, state.hostGeneration,
            state.generation, state.accountRevision, AgyAccounts.executionGeneration, rust)
    }

    private fun project(id: String, values: JSONArray?, origin: Origin): Snapshot {
        val rawItems = values.mapObjects { it }
        val entries = rawItems.groupBy { it.protoString("terminalId") }.values.mapNotNull { rows ->
            val entry = rows.singleOrNull() ?: return@mapNotNull null
            val terminalId = entry.protoString("terminalId")
            val conversationId = entry.protoString("conversationId")
            val projectId = entry.protoString("projectId")
            if (terminalId.isBlank() || terminalId.length > 256 ||
                conversationId != id || projectId.isNotBlank()) return@mapNotNull null
            Terminal(
                id = terminalId,
                title = entry.protoString("title").take(256),
                cwd = entry.protoString("cwd").take(2048),
                pid = entry.protoInt("pid").takeIf { it > 0 },
                workspaceUri = entry.protoString("workspaceUri").take(2048),
                createdAt = entry.protoTimestampIdentity("createdAt"),
            )
        }.take(200)
        return Snapshot(id, entries, rawItems.size - entries.size, origin)
    }

    suspend fun list(conversationId: String, hubUrl: String = AuthPreferences.currentHubUrl): Result<Snapshot> {
        require(conversationId.isNotBlank())
        return withAgyHubJsonCascade(hubUrl, conversationId) { client ->
            val before = origin(hubUrl)
            val entries = client.unary(
                method = "ListTerminals",
                body = JSONObject().put("conversationId", conversationId),
                requireBody = true,
            ).optJSONArray("terminals")
            check(origin(hubUrl) == before)
            project(conversationId, entries, before)
        }
    }

    suspend fun close(snapshot: Snapshot, terminal: Terminal): Result<CloseResult> =
        withAgyHubJsonCascade(snapshot.origin.endpoint, snapshot.conversationId) { client ->
            val id = snapshot.conversationId
            val before = snapshot.origin
            // Require a native creation identity and PID before offering a
            // destructive operation. An ID alone may be stale or reused.
            check(terminal.createdAt != null && terminal.pid != null && terminal in snapshot.terminals)
            check(origin(before.endpoint) == before)
            val request = JSONObject().put("conversationId", id)
            val current = project(id, client.unary("ListTerminals", request, requireBody = true).optJSONArray("terminals"), before)
            check(current.terminals.singleOrNull { it.id == terminal.id } == terminal &&
                origin(before.endpoint) == before) { "Native terminal identity changed" }
            client.unary(
                method = "CloseTerminal",
                body = JSONObject().put("terminalId", terminal.id).put("force", false),
            )
            check(origin(before.endpoint) == before)
            val after = client.unary("ListTerminals", request, requireBody = true).optJSONArray("terminals")
            check(origin(before.endpoint) == before)
            val stillListed = after.mapObjects { it.protoString("terminalId") }.any { it == terminal.id }
            CloseResult(stillListed, project(id, after, before))
        }
}
