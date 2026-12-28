package com.agclio.data.agent.team

import org.json.JSONArray
import org.json.JSONObject

/** Simulates Rust's scheduler receipts at the Android transport boundary. The actual formatting is tested in Rust. */
internal fun schedulerReceipt(body: JSONObject, status: (JSONObject) -> JSONObject? = { null }): JSONObject? {
    fun JSONObject.text(key: String): String? = opt(key) as? String
    return when (body.getString("action")) {
        "prepare_delegation" -> {
            val idempotency = body.text("idempotency_key")
            require(idempotency == null || idempotency.matches(Regex("[A-Za-z0-9._-]{1,128}"))) { "Invalid idempotency_key" }
            require(!body.optBoolean("read_only") || body.optBoolean("supports_read_only")) { "Profile does not support read_only" }
            val title = body.optString("requested_title").ifBlank { body.getString("display_name") }
            val role = body.text("requested_role") ?: body.optString("profile_role_instructions")
            val handoff = body.opt("handoff_context").takeUnless { it == JSONObject.NULL }?.toString()
            val prompt = buildString {
                if (role.isNotBlank()) append("[Role Instructions (${body.getString("display_name")} / ${body.getString("profile_id")})]\n$role\n\n")
                if (!handoff.isNullOrBlank()) append("[Handoff Context]\n$handoff\n\n")
                if (role.isNotBlank() || !handoff.isNullOrBlank()) append("[Delegated Task]\n")
                append(body.getString("raw_prompt"))
                if (body.optBoolean("read_only")) append("\n\n[READ-ONLY MODE] Do not modify files, run mutating commands, or commit changes. Inspect and report findings only.")
            }
            JSONObject().put("title", title).put("roleInstructions", role).put("prompt", prompt)
        }
        "format_follow_up" -> {
            val role = body.text("role_instructions")
            val message = body.optString("message")
            require(message.isNotBlank() || role != null) { "Missing required argument: message" }
            val mode = body.text("mode")?.uppercase() ?: if (role != null) "STEER" else "QUEUE"
            require(mode in setOf("STEER", "QUEUE", "INTERRUPT")) { "Invalid delivery mode" }
            val outgoing = if (role == null) message else "[Updated Role Instructions]\n$role" +
                if (message.isBlank()) "" else "\n\n[Follow-up Task]\n$message"
            JSONObject().put("mode", mode).put("outgoing", outgoing)
        }
        "render_status" -> status(body)
        else -> null
    }
}

internal fun statusReceipt(root: String, rows: JSONArray, target: String? = null): JSONObject? {
    val list = (0 until rows.length()).map { index ->
        JSONObject(rows.getJSONObject(index).toString()).apply {
            remove("native_owner"); remove("binding_epoch"); remove("last_native_turn_id")
        }
    }
    val children = list.filter { !it.isNull("parent_session_id") }
    val terminal = setOf("COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED")
    val active = children.count { it.optString("status") !in terminal }
    val guidance = "Active child agents are still running and will report back automatically when finished. Avoid tight status-polling loops."
    val structured = if (target != null) {
        val row=list.firstOrNull { it.optString("session_id") == target } ?: return null
        row.apply { if (row.optString("status") !in terminal) put("guidance", guidance) }
    } else JSONObject().put("root_session_id", root).put("active_children", active)
        .put("terminal_children", children.size - active).put("sessions", JSONArray().apply { list.forEach { put(it) } })
        .apply { if (active > 0) put("guidance", guidance) }
    return JSONObject().put("rootSessionId", root).put("text", "Rust Team status").put("structured", structured)
}

internal class FakeControlBridge : TeamControlBridge {
    var nativeObservationUnavailable = false
    var rootAdmission: suspend (JSONObject, JSONObject) -> JSONObject? = { _, receipt -> receipt }
    var childAdmission: (JSONObject) -> JSONObject = { it }
    val admissions = mutableListOf<JSONObject>()
    val finished = mutableListOf<Pair<String, String>>()
    var statusUnavailable = false
    var scheduleUnavailable = false
    private val statusRows = linkedMapOf<String, JSONObject>()
    private val nodes = linkedMapOf<String, String?>() // sessionId -> parentSessionId
    private val epochs = mutableMapOf<String, String>()
    private val pendingCallers = mutableMapOf<String, String>()

    private fun isStrictDescendant(ancestor: String, target: String): Boolean {
        var cur = nodes[target]
        while (cur != null) {
            if (cur == ancestor) return true
            cur = nodes[cur]
        }
        return false
    }

    private fun postOrder(rootId: String): List<String> {
        val out = mutableListOf<String>()
        fun dfs(id: String) {
            nodes.entries.filter { it.value == id }.forEach { dfs(it.key) }
            out += id
        }
        dfs(rootId)
        return out
    }

    override suspend fun subagentSchedule(body: JSONObject): JSONObject? {
        if (scheduleUnavailable) return null
        return schedulerReceipt(body) { request ->
            if (statusUnavailable) null else {
                val caller = request.getString("caller")
                val root = generateSequence(caller) { nodes[it] }.last()
                if (epochs[caller] != request.getString("epoch")) null else {
                    val rows = JSONArray()
                    statusRows.forEach { (id, row) ->
                        if (row.optString("root_session_id") == root && epochs[id] == epochs[caller]) rows.put(row)
                    }
                    statusReceipt(root, rows, request.opt("target") as? String)
                }
            }
        }
    }

    override suspend fun admission(body: JSONObject): JSONObject? {
        admissions += body
        return when (body.getString("action")) {
            "register_root" -> {
                val node = body.getJSONObject("node")
                val id = node.getString("session_id")
                nodes[id] = null
                epochs[id] = node.optString("binding_epoch", "ep-1")
                val receipt = JSONObject().put("ok", true).put("node", node.put("native_owner", body.getJSONObject("owner")))
                statusRows[id] = node
                rootAdmission(body, receipt)
            }
            "reserve" -> {
                pendingCallers[body.getString("attempt_id")] = body.getString("caller")
                JSONObject().put("replayed", false)
            }
            "commit" -> {
                val attemptId = body.getString("attempt_id")
                val sid = body.getJSONObject("owner").getString("conversationId")
                val caller = pendingCallers.remove(attemptId)
                nodes[sid] = caller
                epochs[sid] = body.optString("epoch", "ep-1")
                val root = generateSequence(sid) { nodes[it] }.last()
                val row = JSONObject().put("session_id", sid)
                    .put("root_session_id", root).put("parent_session_id", caller)
                    .put("binding_epoch", body.getString("epoch")).put("native_owner", body.getJSONObject("owner"))
                    .put("status", "PENDING").put("turn_count", 0)
                statusRows[sid] = JSONObject(row.toString())
                childAdmission(JSONObject().put("node", row)
                    .put("attempt", JSONObject().put("attemptId", attemptId).put("state", "prepared")))
            }
            "refuse" -> {
                pendingCallers.remove(body.getString("attempt_id"))
                JSONObject().put("ok", true)
            }
            "enqueue_send" -> {
                val caller = body.getString("caller")
                val target = body.getString("target")
                val epoch = body.optString("epoch")
                if (epochs[caller] != epoch || epochs[target] != epoch || !isStrictDescendant(caller, target)) {
                    return null
                }
                JSONObject().put("ok", true).put("mode", body.getString("mode"))
            }
            "status" -> {
                val caller = body.getString("caller")
                val epoch = body.getString("epoch")
                if (statusUnavailable || caller !in nodes || epochs[caller] != epoch) return null
                val root = generateSequence(caller) { nodes[it] }.last()
                val rows = JSONArray()
                for ((id, value) in statusRows) {
                    if (value.optString("root_session_id") != root || epochs[id] != epoch) continue
                    val row = JSONObject(value.toString())
                    rows.put(row)
                }
                val target = body.optString("target", caller)
                val active = nodes.keys.any { id ->
                    isStrictDescendant(target, id) && statusRows[id]?.optString("status") !in terminalStates
                } || pendingCallers.values.any { it == target || isStrictDescendant(target, it) }
                JSONObject().put("rootSessionId", root).put("nodes", rows).put("hasActiveDescendants", active)
            }
            "resolve_cancel" -> {
                val caller = body.getString("caller")
                val target = body.getString("target")
                val epoch = body.optString("epoch")
                if (target !in nodes || epochs[caller] != epoch || epochs[target] != epoch || !isStrictDescendant(caller, target)) {
                    return null
                }
                val ids = JSONArray()
                postOrder(target).forEach { ids.put(it) }
                JSONObject().put("sessionIds", ids)
            }
            else -> null
        }
    }

    private val terminalStates = setOf("COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED")

    override suspend fun observeNodePhase(
        sessionId: String, status: TeamSessionStatus, summary: String?, triggeredBy: String?,
    ): com.agclio.data.local.TeamControlNode? {
        if (nativeObservationUnavailable) return null
        val row = statusRows[sessionId] ?: return null
        val prior = row.optString("status")
        if (prior in terminalStates) return null
        if (prior != "CANCEL_REQUESTED" || status == TeamSessionStatus.UNCONFIRMED) {
            row.put("status", status.toControlNodeStatus().name)
            if (summary != null) row.put("last_summary", summary)
        }
        return com.agclio.data.local.TeamControlNode.fromJson(row)
    }

    override suspend fun observeTurnFinished(
        sessionId: String, status: TeamSessionStatus, summary: String,
    ): com.agclio.data.local.TeamControlNode? {
        if (nativeObservationUnavailable) return null
        val row = statusRows[sessionId] ?: return null
        if (row.optString("status") in terminalStates && row.optString("status") != "INTERRUPTED") return null
        val waiting = nodes.keys.any { id ->
            isStrictDescendant(sessionId, id) && statusRows[id]?.optString("status") !in terminalStates
        }
        val effective = if (status == TeamSessionStatus.COMPLETED && waiting) TeamSessionStatus.IDLE else status
        row.put("status", effective.toControlNodeStatus().name)
            .put("last_summary", summary).put("turn_count", row.optInt("turn_count") + 1)
        if (effective.isTerminal) finished += sessionId to summary
        return com.agclio.data.local.TeamControlNode.fromJson(row)
    }
}

