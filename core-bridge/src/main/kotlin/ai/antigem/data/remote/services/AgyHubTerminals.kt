package ai.antigem.data.remote.services

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyAccounts
import exa.language_server_pb.ListTerminalsRequest
import exa.language_server_pb.CloseTerminalRequest
import exa.language_server_pb.TerminalInfo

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

    private fun project(id: String, values: List<TerminalInfo>, origin: Origin): Snapshot {
        val entries = values.groupBy { it.terminal_id }.values.mapNotNull { rows ->
            val entry = rows.singleOrNull() ?: return@mapNotNull null
            if (entry.terminal_id.isBlank() || entry.terminal_id.length > 256 ||
                entry.conversation_id != id || entry.project_id.isNotBlank()) return@mapNotNull null
            Terminal(entry.terminal_id, entry.title.take(256), entry.cwd.take(2048),
                entry.pid.takeIf { it > 0 }, entry.workspace_uri.take(2048),
                entry.created_at?.let { "${it.seconds}:${it.nanos}" })
        }.take(200)
        return Snapshot(id, entries, values.size - entries.size, origin)
    }

    suspend fun list(conversationId: String, hubUrl: String = AuthPreferences.currentHubUrl): Result<Snapshot> {
        require(conversationId.isNotBlank())
        return withAgyHubCascade(hubUrl, conversationId) { client ->
            val before = origin(hubUrl)
            val entries = client.ListTerminals().execute(ListTerminalsRequest(conversation_id = conversationId)).terminals
            check(origin(hubUrl) == before)
            project(conversationId, entries, before)
        }
    }

    suspend fun close(snapshot: Snapshot, terminal: Terminal): Result<CloseResult> =
        withAgyHubCascade(snapshot.origin.endpoint, snapshot.conversationId) { client ->
            val id = snapshot.conversationId
            val before = snapshot.origin
            // Require a native creation identity and PID before offering a
            // destructive operation. An ID alone may be stale or reused.
            check(terminal.createdAt != null && terminal.pid != null && terminal in snapshot.terminals)
            check(origin(before.endpoint) == before)
            val request = ListTerminalsRequest(conversation_id = id)
            val current = project(id, client.ListTerminals().execute(request).terminals, before)
            check(current.terminals.singleOrNull { it.id == terminal.id } == terminal &&
                origin(before.endpoint) == before) { "Native terminal identity changed" }
            client.CloseTerminal().execute(CloseTerminalRequest(terminal_id = terminal.id, force = false))
            check(origin(before.endpoint) == before)
            val after = client.ListTerminals().execute(request).terminals
            check(origin(before.endpoint) == before)
            CloseResult(after.any { it.terminal_id == terminal.id }, project(id, after, before))
        }
}
