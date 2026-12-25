package ai.antigem.data.remote

import kotlinx.serialization.json.JsonObject

/** Android only relays the authorized local MCP intent to the single Rust owner. */
fun interface ExternalMcpAgentBridge {
    fun call(operation: String, args: JsonObject, authorized: () -> Boolean): JsonObject
}
