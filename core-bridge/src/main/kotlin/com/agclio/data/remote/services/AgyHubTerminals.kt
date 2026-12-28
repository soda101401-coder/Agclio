package com.agclio.data.remote.services

import com.agclio.data.session.AgyReviewOwner
import com.agclio.data.session.RustAgentChatBackend
import com.agclio.data.session.agyOwnedNativeAction
import kotlinx.serialization.json.*

/** Only renders terminal receipts from the selected Rust-owned native session. */
object AgyHubTerminals {
    data class Terminal(val id: String, val title: String, val cwd: String, val pid: Int?,
        val workspaceUri: String, val createdAt: String?) {
        internal fun identity() = buildJsonObject {
            put("id", id); put("title", title); put("cwd", cwd)
            put("pid", pid?.let { JsonPrimitive(it) } ?: JsonNull)
            put("workspaceUri", workspaceUri)
            put("createdAt", createdAt?.let { JsonPrimitive(it) } ?: JsonNull)
        }
    }
    class Snapshot internal constructor(val conversationId: String, val terminals: List<Terminal>,
        val omitted: Int, internal val owner: AgyReviewOwner)
    data class CloseResult(val stillListed: Boolean, val snapshot: Snapshot)

    internal fun project(owner: AgyReviewOwner, receipt: JsonElement): Snapshot {
        val inventory = receipt.jsonObject.getValue("inventory").jsonObject
        val entries = inventory.getValue("terminals").jsonArray.map { value ->
            val row = value.jsonObject
            Terminal(row.getValue("id").jsonPrimitive.content, row.getValue("title").jsonPrimitive.content,
                row.getValue("cwd").jsonPrimitive.content, row.getValue("pid").jsonPrimitive.intOrNull,
                row.getValue("workspaceUri").jsonPrimitive.content, row.getValue("createdAt").jsonPrimitive.contentOrNull)
        }
        check(entries.map { it.id }.distinct().size == entries.size)
        return Snapshot(owner.key.conversationId, entries, inventory.getValue("omitted").jsonPrimitive.int, owner)
    }

    suspend fun list(backend: RustAgentChatBackend, owner: AgyReviewOwner): Snapshot =
        project(owner, backend.agyOwnedNativeAction(owner, "ListTerminals"))

    suspend fun close(backend: RustAgentChatBackend, snapshot: Snapshot, terminal: Terminal): CloseResult {
        check(terminal.createdAt != null && terminal.pid != null && terminal in snapshot.terminals)
        val receipt = backend.agyOwnedNativeAction(snapshot.owner, "CloseTerminal", buildJsonObject {
            put("terminalId", terminal.id)
            put("expectedTerminal", terminal.identity())
            put("force", false)
        })
        val stillListed = receipt.jsonObject.getValue("stillListed").jsonPrimitive.boolean
        return CloseResult(stillListed, project(snapshot.owner, receipt))
    }
}
