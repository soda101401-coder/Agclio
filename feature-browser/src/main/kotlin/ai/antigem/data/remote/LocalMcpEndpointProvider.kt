package ai.antigem.data.remote

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Pluggable MCP endpoint provider registered by UI-hosted capabilities (Browser, MiniApp Dev,
 * Extension Dev, Google Flow) so [AndroidLocalBridgeServer] focuses on HTTP/JSON-RPC transport,
 * auth, and dispatch rather than directly coupling to `ui.browser.*` and `ui.miniapps.*`.
 */
interface LocalMcpEndpointProvider {
    val endpoint: AndroidLocalBridgeServer.McpEndpoint
    fun instructions(context: Context?): String = ""
    fun isHiddenTool(toolName: String): Boolean = false
    suspend fun tools(context: Context): JSONArray
    fun canHandleTool(toolName: String): Boolean
    suspend fun callTool(context: Context, toolName: String, args: JSONObject): JSONObject
}

object LocalMcpRegistry {
    private val providers = ConcurrentHashMap<AndroidLocalBridgeServer.McpEndpoint, LocalMcpEndpointProvider>()

    fun register(provider: LocalMcpEndpointProvider) {
        providers[provider.endpoint] = provider
    }

    fun providerFor(endpoint: AndroidLocalBridgeServer.McpEndpoint): LocalMcpEndpointProvider? =
        providers[endpoint]

    fun providerForTool(toolName: String): LocalMcpEndpointProvider? =
        providers.values.firstOrNull { it.canHandleTool(toolName) }
}
