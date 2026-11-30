package ai.antigem.data.agent.acp

import ai.antigem.data.local.AgyNativeFeedbackLease
import kotlinx.serialization.json.*

/** An observed tool call, not a server connection or effective tool list. */
data class AgyNativeMcpCall(
    val nativeSessionId: String, val toolId: String?, val nativeName: String,
    val server: String?, val tool: String?, val status: String, val observedAtMs: Long,
    val diagnostic: String? = null, val stepIdx: Long? = null, val source: String = "ACP"
)
data class AgyMcpUseObservation(val rootSessionId: String, val conversationTitle: String,
    val call: AgyNativeMcpCall, val connected: Boolean)

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun identifier(value: String?) = value?.takeIf { it.length in 1..256 && it.all { c ->
    c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "_.-"
} }
private fun identity(name: String?, args: JsonObject?): Triple<String, String?, String?>? {
    if (name == "call_mcp_tool") return Triple(name, identifier(args?.string("ServerName")), identifier(args?.string("ToolName")))
    // Eager names can contain underscores in both components. Do not split
    // them or assign to a server without explicit native identity.
    val eager = identifier(name)?.takeIf { it.startsWith("mcp_") && it.length > 4 } ?: return null
    return Triple(eager, null, null)
}

internal fun observeAgyMcpUpdate(before: List<AgyNativeMcpCall>, sessionId: String,
    event: JsonObject, now: Long): List<AgyNativeMcpCall> {
    if (event.string("sessionUpdate") !in setOf("tool_call", "tool_call_update")) return before
    val id = event.string("toolCallId")?.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) } ?: return before
    val old = before.firstOrNull { it.nativeSessionId == sessionId && it.toolId == id }
    // ACP title is a display field; recognize only an exact native name or
    // an already identified call, never infer identity from arbitrary text.
    val found = identity(event.string("title"), event["rawInput"] as? JsonObject)
    if (old == null && found == null) return before
    val status = event.string("status")?.takeIf { it in setOf("pending", "in_progress", "completed", "failed", "cancelled", "canceled") }
        ?: old?.status ?: "unknown"
    val diagnostic = if (status == "failed") {
        val nativeError = (event["rawOutput"] as? JsonObject)?.get("error")
        nativeError?.let { AgyNativeOutcomeReader.stop("ERROR", it, now)?.notice() } ?: "原生工具失败"
    } else if (status in setOf("cancelled", "canceled")) "原生取消" else null
    val call = AgyNativeMcpCall(sessionId, id, old?.nativeName ?: found!!.first,
        found?.second ?: old?.server, found?.third ?: old?.tool,
        status, now, diagnostic ?: old?.diagnostic?.takeIf { status == old?.status })
    return (before.filterNot { it.nativeSessionId == sessionId && it.toolId == id } + call).takeLast(128)
}

fun mergeAgyMcpHookCalls(before: List<AgyNativeMcpCall>, events: List<AgyNativeFeedbackLease.HookEvent>): List<AgyNativeMcpCall> {
    val calls = before.toMutableList()
    for (event in events.sortedBy { it.sequence }) {
        if (event.event != "PostToolUse") continue
        val found = identity(event.toolName, null) ?: continue
        val server = identifier(event.mcpServer)
        val tool = identifier(event.mcpTool)
        val index = calls.indexOfFirst { old -> old.nativeSessionId == event.nativeSessionId &&
            event.toolId != null && event.toolId == old.toolId && old.nativeName == found.first }
        val old = calls.getOrNull(index)
        // Only match identical native tool IDs inside the same session.
        // A step-only hook remains an observation, not a guessed ACP call.
        if (old != null && old.observedAtMs > event.observedAtMs) {
            calls[index] = old.copy(server = old.server ?: server, tool = old.tool ?: tool)
            continue
        }
        val call = AgyNativeMcpCall(event.nativeSessionId, event.toolId, found.first,
            server ?: old?.server, tool ?: old?.tool,
            if (event.error == null) "completed" else "failed", event.observedAtMs, event.error,
            event.stepIdx, "Hook")
        if (index >= 0) calls[index] = call else calls.add(call)
    }
    return calls.sortedByDescending { it.observedAtMs }.take(128)
}
