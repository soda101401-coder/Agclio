package ai.antigem.data.agent.openai

import android.content.Context
import ai.antigem.data.agent.extensions.SharedMcpDefinition
import ai.antigem.data.agent.extensions.SharedMcpManager
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.types.*
import java.net.URI
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Public, non-secret projection of a shared MCP definition. Selection is chat-local. */
data class SiwcMcpOption(val id: String, val name: String, val host: String)
data class SiwcMcpApproval(val id: String, val server: String, val host: String, val tool: String, val arguments: String)
internal data class SiwcMcpResult(val text: String, val success: Boolean)

/** Only HTTPS Streamable HTTP servers configured by the user. The SDK owns MCP transport/handshake. */
internal class SiwcMcpSession(private val context: Context) {
    private data class Server(val definition: SharedMcpDefinition, val http: HttpClient, val client: Client)
    private data class Binding(val server: Server, val nativeName: String, val alias: String, val schema: JsonObject, val description: String)
    private val servers = mutableListOf<Server>()
    private val bindings = linkedMapOf<String, Binding>()

    companion object {
        const val NAMESPACE = "agclio_mcp"
        const val MAX_SERVERS = 4
        const val MAX_TOOLS = 32
        const val MAX_CALLS = 8
        const val MAX_ROUNDS = 4
        private val reserved = setOf("host", "content-length", "connection", "transfer-encoding", "mcp-session-id",
            "mcp-protocol-version", "accept", "content-type", "cookie", "proxy-authorization")
        private fun allowed(def: SharedMcpDefinition): Boolean = def.remote &&
            runCatching { URI(def.url).let { it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null && it.fragment == null } }.getOrDefault(false) &&
            def.headers.keys.none { it.lowercase() in reserved }

        suspend fun options(context: Context): List<SiwcMcpOption> =
            SharedMcpManager.directCatalog(context).filter(::allowed).map {
                SiwcMcpOption(it.id, it.name, URI(it.url).host)
            }

        internal fun alias(id: String, name: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest((id + ":" + name).encodeToByteArray())
                .take(16).joinToString("") { "%02x".format(it.toInt() and 255) }
            return "mcp_" + digest
        }
    }

    suspend fun discover(selected: Set<String>): List<JsonObject> {
        if (selected.isEmpty()) return emptyList()
        require(selected.size <= MAX_SERVERS)
        val definitions = SharedMcpManager.directCatalog(context).filter { it.id in selected && allowed(it) }
        if (definitions.size != selected.size) throw SiwcException("mcp_configuration_changed")
        for (def in definitions) {
            val http = HttpClient(CIO) {
                followRedirects = false
                install(SSE)
            }
            val client = Client(clientInfo = Implementation(name = "Agclio", version = "2"))
            val server = Server(def, http, client)
            servers += server
            withTimeout(30_000) {
                client.connect(StreamableHttpClientTransport(http, def.url, maxInlineSseEventSize = 1_048_576,
                    requestBuilder = { def.headers.forEach { (key, value) -> header(key, value) } }))
                var cursor: String? = null
                val cursors = mutableSetOf<String>()
                do {
                    val page = client.listTools(ListToolsRequest(cursor?.let { PaginatedRequestParams(cursor = it) }))
                    for (tool in page.tools) {
                        if (tool.execution?.taskSupport == TaskSupport.Required) continue
                        val key = alias(def.id, tool.name)
                        val schema = Json.encodeToJsonElement(ToolSchema.serializer(), tool.inputSchema).jsonObject
                        if (schema.toString().length > 32_768 || tool.name.length > 256) continue
                        if (key in bindings || bindings.size >= MAX_TOOLS) throw SiwcException("mcp_tool_limit")
                        bindings[key] = Binding(server, tool.name, key, schema, tool.description.orEmpty().take(3000))
                    }
                    cursor = page.nextCursor
                    if (cursor != null && (!cursors.add(cursor) || cursors.size >= 8))
                        throw SiwcException("mcp_tool_limit")
                } while (cursor != null)
            }
        }
        if (bindings.isEmpty()) return emptyList()
        return listOf(buildJsonObject {
            put("type", "namespace")
            put("name", NAMESPACE)
            put("description", "User-selected remote MCP services; calls require explicit user approval.")
            put("tools", buildJsonArray {
                bindings.values.forEach { binding ->
                    add(buildJsonObject {
                        put("type", "function"); put("name", binding.alias)
                        put("description", binding.server.definition.name + " · " + binding.nativeName + ": " + binding.description)
                        put("parameters", binding.schema); put("strict", false)
                    })
                }
            })
        })
    }

    fun approval(call: JsonObject): SiwcMcpApproval? {
        val namespace = call.text("namespace")
        if (namespace != NAMESPACE) return null
        val alias = call.text("name") ?: return null
        val binding = bindings[alias] ?: return null
        val id = call.text("call_id")?.takeIf { it.isNotBlank() && it.length <= 256 } ?: return null
        val arguments = call.text("arguments")?.takeIf { it.length <= 65_536 } ?: return null
        if (runCatching { Json.parseToJsonElement(arguments).jsonObject }.isFailure) return null
        return SiwcMcpApproval(id, binding.server.definition.name, URI(binding.server.definition.url).host,
            binding.nativeName, arguments)
    }

    suspend fun execute(call: JsonObject, approval: SiwcMcpApproval): SiwcMcpResult {
        // Re-check exact endpoint + headers immediately before sending; no implicit migration or retry.
        val alias = call.text("name") ?: return SiwcMcpResult("Unknown tool", false)
        val binding = bindings[alias] ?: return SiwcMcpResult("Unknown tool", false)
        val def = binding.server.definition
        val current = SharedMcpManager.directCatalog(context).singleOrNull { it.id == def.id }
        if (current == null || !allowed(current) || current.url != def.url || current.headers != def.headers)
            return SiwcMcpResult("MCP configuration changed; call not sent.", false)
        return try {
            val result = withTimeout(60_000) {
                binding.server.client.callTool(CallToolRequest(CallToolRequestParams(
                    name = binding.nativeName, arguments = Json.parseToJsonElement(approval.arguments).jsonObject)))
            }
            val text = buildString {
                result.structuredContent?.let { append(it); append('\n') }
                result.content.filterIsInstance<TextContent>().forEach { append(it.text); append('\n') }
                if (result.content.any { it !is TextContent }) append("[Non-text MCP content omitted]")
            }.take(32_768)
            SiwcMcpResult(text.ifBlank { if (result.isError == true) "Tool reported an error." else "Tool returned no text." },
                result.isError != true)
        } catch (timeout: TimeoutCancellationException) {
            SiwcMcpResult("MCP request timed out; execution outcome unknown. Do not retry automatically.", false)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { SiwcMcpResult("MCP request failed; execution outcome may be unknown. Do not retry automatically.", false) }
    }

    suspend fun close() = withContext(NonCancellable) {
        servers.forEach {
            try { withTimeoutOrNull(3000) { it.client.close() } }
            catch (_: Exception) { }
            finally { it.http.close() }
        }
        servers.clear()
        bindings.clear()
    }
}

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
internal fun siwcFunctionOutput(id: String, output: String): JsonObject = buildJsonObject {
    put("type", "function_call_output"); put("call_id", id); put("output", output)
}
