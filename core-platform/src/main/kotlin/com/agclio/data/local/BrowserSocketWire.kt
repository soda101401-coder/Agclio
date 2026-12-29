package com.agclio.data.local

import org.json.JSONArray
import org.json.JSONObject

/** Native browser commands use monotonically assigned IDs. Distinct owners
 * may run concurrently and complete out of order; cancel revokes just one ID. */
internal class BrowserSocketWire(private val profile: String, private val bridgeGeneration: String) {
    init { require(bridgeGeneration.isNotBlank()) }
    private var lastId = 0L
    private val pending = mutableMapOf<Long, Command>()

    sealed interface Frame
    data class Cancel(val id: Long) : Frame
    data class Command(
        val id: Long,
        val owner: RuntimeBridgeHooks.BrowserSessionOwner,
        val turnId: String,
        val tool: String,
        val args: JSONObject,
        val devPreview: RuntimeBridgeHooks.BrowserDevLease? = null,
    ) : Frame

    fun read(raw: String): Frame {
        val frame = JSONObject(raw)
        if (frame.has("cancel")) {
            val id = frame.getLong("cancel")
            check(id in 1..lastId) { "Unexpected browser cancellation receipt" }
            pending.remove(id)
            return Cancel(id)
        }
        val id = frame.getLong("id")
        check(lastId < Long.MAX_VALUE && id == lastId + 1 && pending.size < 16) {
            "Unexpected browser request receipt"
        }
        val request = frame.getJSONObject("request")
        check(request.getString("profile") == profile && request.getString("kind") == "androidBrowser") {
            "Browser request belongs to a different scope"
        }
        val intent = request.getJSONObject("intent")
        fun JSONObject.required(name: String) = (opt(name) as? String).also {
            check(!it.isNullOrBlank()) { "Missing browser request owner" }
        }!!
        val owner = RuntimeBridgeHooks.BrowserSessionOwner(
            profile, request.required("provider"), request.required("runtimeId"),
            request.required("conversationId"), intent.required("generation"), bridgeGeneration,
        )
        // Only this authenticated native intent field can select the Dev
        // renderer. Model arguments are not an owner or lease receipt.
        val devPreview = if (intent.has("devPreview") && !intent.isNull("devPreview")) {
            val lease = intent.getJSONObject("devPreview")
            val leaseId = lease.required("id")
            check(leaseId.none(Char::isISOControl)) { "Invalid Dev preview lease" }
            val revision = (lease.opt("revision") as? Number)?.toString()?.toLongOrNull()
            check(revision != null && revision > 0) { "Invalid Dev preview revision" }
            RuntimeBridgeHooks.BrowserDevLease(leaseId, revision)
        } else null
        val command = Command(id, owner, intent.required("turnId"), intent.required("tool"), intent.getJSONObject("args"), devPreview)
        lastId = id
        pending[id] = command
        return command
    }

    fun reply(command: Command, result: JSONObject): String? {
        // Canceled, already returned or foreign commands cannot publish.
        if (pending[command.id] !== command) return null
        check(result.getJSONArray("content").length() > 0) { "Browser tool outcome is unconfirmed" }
        pending.remove(command.id)
        // Do not mutate a registry-owned result or reparse large screenshot
        // data just to add the broker's envelope ID.
        val reply = JSONObject()
        result.keys().forEach { name -> if (name != "id") reply.put(name, result.get(name)) }
        return reply.put("id", command.id).toString()
    }
}

internal fun browserUnknownOutcome(): JSONObject = JSONObject().put("isError", true)
    .put("content", JSONArray().put(JSONObject().put("type", "text")
        .put("text", "Browser scope changed or outcome unknown. Stop and do not replay.")))
