package ai.antigem.data.agent.extensions

import ai.antigem.data.local.RustPublicServices.MemoryMcpEndpoint
import ai.antigem.domain.model.AgentKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.URI

/** The one built-in MCP registration shared by every local Agent host. */
internal const val AGCLIO_MEMORY_MCP_NAME = "agclio-memory"

private const val MEMORY_PROJECTION_ID = "00000000000000000000000000000000"

/**
 * Reuse the existing native MCP projection rules for the built-in memory service.
 * The endpoint is resolved by the caller so this helper stays pure and testable.
 */
internal fun memoryMcpConfig(endpoint: MemoryMcpEndpoint, agent: AgentKind): JsonObject =
    nativeMcpConfig(
        SharedMcpDefinition(
            name = "memory",
            url = endpoint.url,
            headers = endpoint.headers,
            id = MEMORY_PROJECTION_ID,
        ),
        agent,
    )

/** Standard ACP `session/new` representation of the same HTTP MCP server. */
internal fun memoryMcpAcpEntry(endpoint: MemoryMcpEndpoint): JsonObject = buildJsonObject {
    put("type", "http")
    put("name", AGCLIO_MEMORY_MCP_NAME)
    put("url", endpoint.url)
    put("headers", JsonArray(endpoint.headers.toSortedMap().map { (name, value) ->
        buildJsonObject {
            put("name", name)
            put("value", value)
        }
    }))
}

/** Only an exact endpoint/configuration match is managed by Agclio. */
internal fun memoryMcpMatches(endpoint: MemoryMcpEndpoint, agent: AgentKind, actual: JsonObject): Boolean =
    matchesMcpConfig(memoryMcpConfig(endpoint, agent), actual)

/** A stale Agclio loopback registration may be refreshed; an unrelated same-name server may not. */
internal fun memoryMcpLooksLikeAgclio(actual: JsonObject): Boolean =
    listOf("url", "serverUrl").mapNotNull { (actual[it] as? JsonPrimitive)?.contentOrNull }
        .any { raw ->
            runCatching { URI(raw) }.getOrNull()?.let { uri ->
                uri.scheme in setOf("http", "https") &&
                    uri.host in setOf("127.0.0.1", "localhost", "::1", "[::1]") &&
                    uri.path.trimEnd('/') == "/api/mcp/memory"
            } == true
        }
