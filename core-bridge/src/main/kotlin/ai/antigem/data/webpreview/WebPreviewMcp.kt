package ai.antigem.data.webpreview

import android.content.Context
import ai.antigem.data.remote.AndroidLocalBridgeServer
import ai.antigem.data.remote.LocalMcpEndpointProvider
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local MCP endpoint (`/web-preview`) exposing Agclio's in-app Dev Preview WebView
 * to all native and ACP coding agents (AGY, Codex, Claude, OpenCode, DSH).
 */
object WebPreviewMcp : LocalMcpEndpointProvider {
    const val SERVER_NAME = "web_preview_mcp"
    const val PATH = "/web-preview"

    override val endpoint = AndroidLocalBridgeServer.McpEndpoint.WEB_PREVIEW

    override fun instructions(context: Context?): String =
        "Controls Agclio's in-app Web Dev Preview (Android WebView). " +
            "Use web_preview_snapshot for compact interactive @eN element refs, " +
            "web_preview_console / web_preview_network for runtime errors, " +
            "web_preview_act for click/type/scroll/reload, and web_preview_screenshot " +
            "(saves PNG to disk and returns the file path) only when visual layout verification is needed."

    override suspend fun tools(context: Context): JSONArray = JSONArray().apply {
        put(tool(
            name = "web_preview_status",
            description = "Get current in-app Web Dev Preview status: attached state, URL, title, viewport mode, console error count, and failed network count.",
            properties = JSONObject(),
        ))
        put(tool(
            name = "web_preview_navigate",
            description = "Load a local dev server or web URL (e.g. http://localhost:5173) in Agclio's in-app Web Dev Preview.",
            properties = JSONObject().apply {
                put("url", prop("string", "Target URL or localhost port (e.g. http://localhost:5173 or 5173)"))
            },
            required = listOf("url"),
        ))
        put(tool(
            name = "web_preview_console",
            description = "Read recent ring-buffered console logs, uncaught errors, and unhandled promise rejections from the preview page.",
            properties = JSONObject().apply {
                put("level", JSONObject().apply {
                    put("type", "string")
                    put("enum", JSONArray(listOf("error", "warn", "log", "info")))
                    put("description", "Optional log level filter")
                })
                put("limit", prop("integer", "Max entries to return (default 50, max 100)"))
            },
        ))
        put(tool(
            name = "web_preview_network",
            description = "Read recent fetch/XHR requests captured in the preview page, including HTTP status, duration, and error body previews.",
            properties = JSONObject().apply {
                put("failed_only", prop("boolean", "Only return failed requests (status 0 or >= 400). Default false."))
                put("limit", prop("integer", "Max entries to return (default 30, max 50)"))
            },
        ))
        put(tool(
            name = "web_preview_snapshot",
            description = "Capture a compact interactive accessibility/DOM snapshot of the preview page with @e1, @e2 refs for clicking and typing.",
            properties = JSONObject().apply {
                put("in_viewport_only", prop("boolean", "Only include elements currently inside the visible viewport. Default false."))
                put("max_elements", prop("integer", "Max interactive elements to return (default 80, max 250)"))
            },
        ))
        put(tool(
            name = "web_preview_act",
            description = "Perform an action on the preview page: click or type on an @eN element ref from web_preview_snapshot, scroll, or reload.",
            properties = JSONObject().apply {
                put("action", JSONObject().apply {
                    put("type", "string")
                    put("enum", JSONArray(listOf("click", "type", "scroll", "reload")))
                    put("description", "Action to execute")
                })
                put("ref", prop("string", "Element ref from web_preview_snapshot (e.g. @e3), required for click and type"))
                put("value", prop("string", "Text value to enter, required for type"))
                put("delta_y", prop("integer", "Vertical scroll delta in pixels (default 400), optional for scroll"))
            },
            required = listOf("action"),
        ))
        put(tool(
            name = "web_preview_eval",
            description = "Evaluate a JavaScript expression in the active preview page and return a bounded JSON string result.",
            properties = JSONObject().apply {
                put("expression", prop("string", "JavaScript expression to evaluate"))
            },
            required = listOf("expression"),
        ))
        put(tool(
            name = "web_preview_screenshot",
            description = "Capture the live preview viewport as a PNG saved to disk and return its file path and pixel dimensions.",
            properties = JSONObject().apply {
                put("save_path", prop("string", "Optional absolute file path for the PNG. Defaults to app cache directory."))
            },
        ))
    }

    override fun canHandleTool(toolName: String): Boolean = toolName.startsWith("web_preview_")

    override suspend fun callTool(context: Context, toolName: String, args: JSONObject): JSONObject {
        val result = when (toolName) {
            "web_preview_status" -> WebPreviewBridge.statusJson()
            "web_preview_navigate" -> WebPreviewBridge.navigate(args.optString("url"))
            "web_preview_console" -> WebPreviewBridge.getConsole(
                level = args.optString("level").ifBlank { null },
                limit = args.optInt("limit", 50).coerceIn(1, 100),
            )
            "web_preview_network" -> WebPreviewBridge.getNetwork(
                failedOnly = args.optBoolean("failed_only", false),
                limit = args.optInt("limit", 30).coerceIn(1, 50),
            )
            "web_preview_snapshot" -> WebPreviewBridge.snapshot(
                inViewportOnly = args.optBoolean("in_viewport_only", false),
                maxElements = args.optInt("max_elements", 80).coerceIn(10, 250),
            )
            "web_preview_act" -> WebPreviewBridge.act(
                op = args.optString("action"),
                ref = args.optString("ref").ifBlank { null },
                value = if (args.has("value")) args.optString("value") else null,
                deltaY = if (args.has("delta_y")) args.optInt("delta_y") else null,
            )
            "web_preview_eval" -> WebPreviewBridge.evalExpr(args.optString("expression"))
            "web_preview_screenshot" -> WebPreviewBridge.screenshot(args.optString("save_path").ifBlank { null })
            else -> JSONObject().put("ok", false).put("error", "Unknown tool: $toolName")
        }
        val isError = result.has("ok") && !result.optBoolean("ok", true)
        return JSONObject().apply {
            if (isError) put("isError", true)
            put("content", JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "text")
                    put("text", result.toString(2))
                })
            })
        }
    }

    private fun prop(type: String, description: String): JSONObject = JSONObject().apply {
        put("type", type)
        put("description", description)
    }

    private fun tool(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String> = emptyList(),
    ): JSONObject = JSONObject().apply {
        put("name", name)
        put("description", description)
        put("inputSchema", JSONObject().apply {
            put("type", "object")
            put("properties", properties)
            if (required.isNotEmpty()) put("required", JSONArray(required))
        })
    }
}
