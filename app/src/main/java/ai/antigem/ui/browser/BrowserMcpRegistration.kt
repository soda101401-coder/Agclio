package ai.antigem.ui.browser

import android.content.Context
import ai.antigem.data.remote.AndroidLocalBridgeServer.McpEndpoint
import ai.antigem.data.remote.LocalMcpEndpointProvider
import ai.antigem.data.remote.LocalMcpRegistry
import org.json.JSONArray
import org.json.JSONObject

/**
 * Registers UI-backed MCP endpoint providers (Extension Developer,
 * Google Flow) with [LocalMcpRegistry] at app startup.
 */
object BrowserMcpRegistration {
    private const val EXTENSION_DEV_INSTRUCTIONS =
        "Start with webview_extension_docs. Read developer-mcp.md and the required API references, " +
            "create a draft, write files, install or update, discover tools with webview_extension_test, " +
            "and inspect logs to fix failures. No app source or manual ZIP handling is needed."

    fun registerAll() {
        LocalMcpRegistry.register(object : LocalMcpEndpointProvider {
            override val endpoint = McpEndpoint.EXTENSION_DEVELOPER
            override fun instructions(context: Context?): String = EXTENSION_DEV_INSTRUCTIONS
            override suspend fun tools(context: Context): JSONArray =
                WebViewExtensionDeveloper.tools(context)
            override fun canHandleTool(toolName: String): Boolean = toolName.startsWith("webview_extension_")
            override suspend fun callTool(context: Context, toolName: String, args: JSONObject): JSONObject =
                WebViewExtensionDeveloper.call(context, toolName, args)
        })

        LocalMcpRegistry.register(object : LocalMcpEndpointProvider {
            override val endpoint = McpEndpoint.GOOGLE_FLOW
            override suspend fun tools(context: Context): JSONArray {
                val out = JSONArray()
                val extensionTools = BrowserExtensionManager.instance.tools("google-flow")
                for (i in 0 until extensionTools.length()) {
                    val tool = extensionTools.getJSONObject(i)
                    if (tool.optString("name").startsWith("flow_")) out.put(tool)
                }
                return out
            }
            override fun canHandleTool(toolName: String): Boolean = toolName.startsWith("flow_")
            override suspend fun callTool(context: Context, toolName: String, args: JSONObject): JSONObject =
                BrowserExtensionManager.instance.callTool("google-flow", toolName, args)
        })
    }
}
