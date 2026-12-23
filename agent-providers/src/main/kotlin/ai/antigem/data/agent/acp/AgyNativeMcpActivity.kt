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

