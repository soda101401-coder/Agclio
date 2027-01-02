package com.agclio.data.webpreview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.agclio.data.remote.AndroidLocalBridgeServer
import com.agclio.data.remote.LocalMcpEndpointProvider
import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner
import com.agclio.data.local.RuntimeBridgeHooks.BrowserDevLease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Local MCP endpoint (`/web-preview`) exposing Agclio's in-app Dev Preview WebView
 * to all native and ACP coding agents (AGY, Codex, Claude, OpenCode, DSH).
 */
object WebPreviewMcp : LocalMcpEndpointProvider {
    const val SERVER_NAME = "web_preview_mcp"
    const val PATH = "/web-preview"

    override val endpoint = AndroidLocalBridgeServer.McpEndpoint.WEB_PREVIEW

    override fun instructions(context: Context?): String =
        "Built-in browser workflow:\n" +
            "- Start: open URLs or localhost ports directly with web_preview_navigate (public web URLs default to desktop, localhost defaults to mobile; pass viewport or call web_preview_viewport to switch desktop/tablet/mobile; pass show_preview=false for silent background checks); manage up to 6 tabs with web_preview_tabs.\n" +
            "- Act: chain same-page steps in web_preview_act (click, type with optional submit, press_key, scroll, back, forward, reload, wait_text, wait_selector, wait_idle); reuse the returned +/- snapshot delta and @eN refs directly.\n" +
            "- Inspect: use web_preview_audit for zero-vision layout checks, web_preview_console / web_preview_network / web_preview_storage for runtime state, and web_preview_screenshot for inline visual inspection.\n" +
            "- Handoff: call web_preview_handoff for manual login, 2FA, CAPTCHA, or user confirmation.\n" +
            "- Finish: call web_preview_close only when asked to close the browser or after silent background checks; keep the inline preview open when the user asked to open or view a page.\n" +
            "- Refresh: call web_preview_snapshot(diff=true) when you need a fresh ref map after out-of-band page changes."

    override suspend fun tools(context: Context): JSONArray = JSONArray().apply {
        put(tool(
            name = "web_preview_status",
            description = "Get the current browser status. During human control, only attachment and takeover status are returned.",
            properties = JSONObject(),
        ))
        put(tool(
            name = "web_preview_navigate",
            description = "Load a local dev server or web URL (e.g. http://localhost:5173) in Agclio's built-in browser. Public web URLs default to desktop mode; localhost defaults to mobile. Auto-returns the initial @eN interactive snapshot by default.",
            properties = JSONObject().apply {
                put("url", prop("string", "Target URL or localhost port (e.g. http://localhost:5173 or 5173)"))
                put("viewport", JSONObject().apply {
                    put("type", "string")
                    put("enum", JSONArray(listOf("mobile", "tablet", "desktop")))
                    put("description", "Optional viewport mode applied before loading (desktop, tablet, or mobile)")
                })
                put("include_snapshot", prop("boolean", "Attach the initial @eN DOM snapshot after load (default true)"))
                put("max_elements", prop("integer", "Max interactive elements for auto-snapshot (default 80, max 250)"))
                put("show_preview", prop("boolean", "Show the inline browser preview card in chat (default true). Set false for silent background browsing."))
            },
            required = listOf("url"),
        ))
        put(tool(
            name = "web_preview_viewport",
            description = "Switch the preview viewport preset between mobile, tablet (768px), and desktop (1280px).",
            properties = JSONObject().apply {
                put("mode", JSONObject().apply {
                    put("type", "string")
                    put("enum", JSONArray(listOf("mobile", "tablet", "desktop")))
                    put("description", "Target viewport preset")
                })
            },
            required = listOf("mode"),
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
            description = "Read recent fetch/XHR requests captured in the preview page (with sensitive params/body fields redacted), including HTTP status, duration, and error body previews.",
            properties = JSONObject().apply {
                put("failed_only", prop("boolean", "Only return failed requests (status 0 or >= 400). Default false."))
                put("limit", prop("integer", "Max entries to return (default 30, max 50)"))
            },
        ))
        put(tool(
            name = "web_preview_snapshot",
            description = "Capture a compact interactive accessibility/DOM snapshot with @e1, @e2 refs. Set diff=true after an action to return only +/- changed lines.",
            properties = JSONObject().apply {
                put("in_viewport_only", prop("boolean", "Only include elements currently inside the visible viewport. Default false."))
                put("max_elements", prop("integer", "Max interactive elements to return (default 80, max 250)"))
                put("diff", prop("boolean", "Return compact +/- delta against the previous snapshot to save tokens. Default false."))
            },
        ))
        val actOps = listOf("click", "type", "press_key", "scroll", "back", "forward", "reload", "wait_idle", "wait_text", "wait_selector")
        put(tool(
            name = "web_preview_act",
            description = "Run one action or a batched 'steps' sequence (up to 12 steps) on the active page: click, type (supports contenteditable and optional submit), press_key (Enter/Escape/Tab/arrows), scroll, back, forward, reload, or wait_idle / wait_text / wait_selector. Returns a compact +/- snapshot delta.",
            properties = JSONObject().apply {
                put("action", JSONObject().apply {
                    put("type", "string")
                    put("enum", JSONArray(actOps))
                    put("description", "Action for a single-step call")
                })
                put("ref", prop("string", "Element ref from snapshot (e.g. @e3); required for click/type, optional for press_key"))
                put("value", prop("string", "Text for type, key name for press_key (e.g. Enter, Escape, Tab, Space; literal single space also valid), text for wait_text, or CSS selector for wait_selector"))
                put("submit", prop("boolean", "Press Enter/submit after type (default false)"))
                put("delta_y", prop("integer", "Vertical scroll delta in pixels (default 400), optional for scroll"))
                put("settle", prop("boolean", "Wait for DOM/network quiet window after click/type/press_key/back/forward (default true; intermediate batch type steps skip settle unless submit=true)"))
                put("timeout_ms", prop("integer", "Max wait duration in ms for settle or wait_* actions (default 3000, max 8000)"))
                put("steps", JSONObject().apply {
                    put("type", "array")
                    put("description", "Optional ordered batch of up to 12 actions executed sequentially in one turn (stops on first failure and returns a single final snapshot delta)")
                    put("items", JSONObject().apply {
                        put("type", "object")
                        put("properties", JSONObject().apply {
                            put("action", JSONObject().apply {
                                put("type", "string")
                                put("enum", JSONArray(actOps))
                            })
                            put("ref", prop("string", "Element ref (e.g. @e3)"))
                            put("value", prop("string", "Input text, key name, wait text, or CSS selector"))
                            put("submit", prop("boolean", "Press Enter/submit after type (default false)"))
                            put("delta_y", prop("integer", "Scroll delta in pixels"))
                            put("settle", prop("boolean", "Override default settle behavior for this step"))
                            put("timeout_ms", prop("integer", "Step wait timeout in ms (default 3000, max 8000)"))
                        })
                        put("required", JSONArray(listOf("action")))
                    })
                })
                put("include_snapshot", prop("boolean", "Attach a compact +/- snapshot delta after execution (default true)"))
                put("max_elements", prop("integer", "Max interactive elements for auto-snapshot (default 80, max 250)"))
            },
        ))
        put(tool(
            name = "web_preview_audit",
            description = "Run a fast zero-vision pure-JS layout & mobile health audit: horizontal overflow, broken images, failed webfonts, zero-size or occluded controls, tiny mobile tap targets, and missing accessible names.",
            properties = JSONObject(),
        ))
        put(tool(
            name = "web_preview_storage",
            description = "Inspect redacted URL/route state and localStorage, sessionStorage, and cookie key names (values omitted for safety).",
            properties = JSONObject(),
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
            description = "Capture the live preview viewport as a PNG saved to disk and return an inline JPEG image alongside its path and dimensions by default.",
            properties = JSONObject().apply {
                put("save_path", prop("string", "Optional absolute file path for the PNG. Defaults to app cache directory."))
                put("include_image", prop("boolean", "Return the compressed JPEG inline in the response (default true). Set false for path only."))
                put("max_width", prop("integer", "Scale inline JPEG to at most this width in pixels (default 720)"))
                put("quality", prop("integer", "Inline JPEG quality 10-100 (default 60)"))
            },
        ))
        put(tool(
            name = "web_preview_tabs",
            description = "Manage multi-tab browser sessions (up to 6 tabs): list open tabs, open a new tab, switch active tab, or close a tab.",
            properties = JSONObject().apply {
                put("action", JSONObject().apply {
                    put("type", "string")
                    put("enum", JSONArray(listOf("list", "new", "select", "close")))
                    put("description", "Tab management action")
                })
                put("url", prop("string", "Optional URL to load when action is 'new'"))
                put("tab_id", prop("string", "Target tab ID (e.g. tab-1), required when action is 'select' or 'close'"))
            },
            required = listOf("action"),
        ))
        put(tool(
            name = "web_preview_handoff",
            description = "Pause browser automation and hand the live browser sheet to the user for manual login, 2FA, CAPTCHA, or confirmation. Suspends until the user taps resume or timeout expires.",
            properties = JSONObject().apply {
                put("reason", prop("string", "Short user-facing explanation of what manual step is needed (e.g. 'Complete sign-in and 2FA verification')"))
                put("timeout_ms", prop("integer", "Max wait time in milliseconds before timing out (default 300000, max 600000)"))
            },
            required = listOf("reason"),
        ))
        put(tool(
            name = "web_preview_close",
            description = "Close and hide the inline built-in browser preview card in chat (keeps tabs and cookies intact). Only call when closing is requested or after background-only checks; leave open when the user asked to open or view a page.",
            properties = JSONObject(),
        ))
    }

    /** Native discovery explicitly distinguishes browser sessions from the live owned Run renderer. */
    suspend fun nativeTools(context: Context): JSONArray {
        val standard = tools(context)
        return JSONArray(standard.toString()).apply {
            for (index in 0 until standard.length()) {
                val spec = JSONObject(standard.getJSONObject(index).toString())
                val name = spec.getString("name")
                // The development renderer is a real single WebView, not a fake multi-tab host.
                if (name == "web_preview_tabs" || name == "web_preview_close") continue
                val description = if (name == "web_preview_navigate")
                    "Navigate the live owned Run renderer within its verified dev-server origin. Open other origins with the independent browser tool."
                else "Operate the live Run preview bound to this actual native session (not the independent browser). " + spec.getString("description")
                put(spec.put("name", "dev_$name").put("description", description))
            }
        }
    }

    fun unavailable(message: String): JSONObject = JSONObject().put("isError", true)
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))

    fun retireDevelopmentBridge(generation: String) = LiveDevelopmentPreviewRegistry.retireBridge(generation)

    suspend fun callDevelopmentTool(owner: BrowserSessionOwner, lease: BrowserDevLease, tool: String, args: JSONObject): JSONObject = coroutineScope {
        val operation = tool.removePrefix("dev_")
        if (!tool.startsWith("dev_web_preview_") || operation == "web_preview_tabs" || operation == "web_preview_close") {
            return@coroutineScope unavailable("This tool is not available for the single Run preview renderer.")
        }
        val binding = LiveDevelopmentPreviewRegistry.resolve(owner, lease)
            ?: return@coroutineScope unavailable("The verified development preview renderer or lease changed; reopen the matching Run preview.")
        if (operation == "web_preview_navigate") {
            val url = binding.session.normalizeUrl(args.optString("url"))
            if (!binding.permitsUrl(url)) {
                return@coroutineScope unavailable("This Run preview belongs to a different dev-server origin. Use independent browser navigation for other URLs.")
            }
        }
        val reply = async(start = CoroutineStart.LAZY) {
            binding.session.withPinnedHost(binding.host, binding::isCurrent) {
                callSessionTool(binding.session, operation, args)
            }
        }
        val watch = launch(start = CoroutineStart.UNDISPATCHED) {
            binding.active.first { !it }
            reply.cancel()
        }
        try {
            val result = reply.await()
            if (binding.owns(owner, lease)) result else unavailable("Development preview ownership changed; result is unconfirmed. Stop and do not replay.")
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!binding.isCurrent()) unavailable("Development preview ownership changed; result is unconfirmed. Stop and do not replay.") else throw cancelled
        } catch (failure: IllegalStateException) {
            if (!binding.isCurrent()) unavailable("Development preview ownership changed; result is unconfirmed. Stop and do not replay.") else throw failure
        } finally {
            watch.cancel()
        }
    }

    override fun canHandleTool(toolName: String): Boolean = toolName.startsWith("web_preview_")

    override suspend fun callTool(context: Context, toolName: String, args: JSONObject): JSONObject {
        return callSessionTool(WebPreviewBridge, toolName, args)
    }

    /** Native host callbacks supply the exact session; legacy callers keep the compatibility route. */
    suspend fun callSessionTool(session: WebPreviewSession, toolName: String, args: JSONObject): JSONObject {
        val result = dispatchBrowserTool(toolName, args, session)
        val isError = result.has("ok") && !result.optBoolean("ok", true)
        val content = JSONArray()
        if (!isError && toolName == "web_preview_screenshot" && args.optBoolean("include_image", true)) {
            val maxWidth = args.optInt("max_width", 720).coerceIn(200, 2000)
            val quality = args.optInt("quality", 60).coerceIn(10, 100)
            encodeInlineJpeg(result.optString("path"), maxWidth, quality)?.let { base64 ->
                content.put(JSONObject().put("type", "image").put("mimeType", "image/jpeg").put("data", base64))
            }
        }
        content.put(JSONObject().put("type", "text").put("text", result.toString()))
        return JSONObject().apply {
            if (isError) put("isError", true)
            put("content", content)
        }
    }

    private suspend fun encodeInlineJpeg(path: String, maxWidth: Int, quality: Int): String? {
        if (path.isBlank()) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val file = File(path)
                if (!file.isFile) return@runCatching null
                val raw = BitmapFactory.decodeFile(file.absolutePath) ?: return@runCatching null
                try {
                    val scaled = if (raw.width > maxWidth) Bitmap.createScaledBitmap(
                        raw, maxWidth, (raw.height * maxWidth / raw.width).coerceAtLeast(1), true
                    ) else raw
                    try {
                        val bytes = ByteArrayOutputStream(32 * 1024).also {
                            check(scaled.compress(Bitmap.CompressFormat.JPEG, quality, it))
                        }.toByteArray()
                        Base64.encodeToString(bytes, Base64.NO_WRAP)
                    } finally {
                        if (scaled !== raw) scaled.recycle()
                    }
                } finally {
                    raw.recycle()
                }
            }.getOrNull()
        }
    }

    internal suspend fun dispatchBrowserTool(
        toolName: String, args: JSONObject, session: WebPreviewSession = WebPreviewBridge,
    ): JSONObject = when (toolName) {
        "web_preview_status" -> session.statusJson()
        "web_preview_close" -> session.closePreviewByAgent()
        "web_preview_handoff" -> session.requestHandoff(
            reason = args.optString("reason"),
            timeoutMs = args.optLong("timeout_ms", 300_000L).coerceIn(10_000L, 600_000L),
        )
        else -> session.whileAgentHasControl { callBrowserTool(session, toolName, args) }
    }

    private suspend fun callBrowserTool(session: WebPreviewSession, toolName: String, args: JSONObject): JSONObject {
        return when (toolName) {
            "web_preview_navigate" -> session.navigate(
                url = args.optString("url"),
                includeSnapshot = args.optBoolean("include_snapshot", true),
                maxElements = args.optInt("max_elements", 80).coerceIn(10, 250),
                viewport = args.optString("viewport").ifBlank { null },
                showPreview = args.optBoolean("show_preview", true),
            )
            "web_preview_viewport" -> session.setViewport(args.optString("mode"))
            "web_preview_console" -> session.getConsole(
                level = args.optString("level").ifBlank { null },
                limit = args.optInt("limit", 50).coerceIn(1, 100),
            )
            "web_preview_network" -> session.getNetwork(
                failedOnly = args.optBoolean("failed_only", false),
                limit = args.optInt("limit", 30).coerceIn(1, 50),
            )
            "web_preview_snapshot" -> session.snapshot(
                inViewportOnly = args.optBoolean("in_viewport_only", false),
                maxElements = args.optInt("max_elements", 80).coerceIn(10, 250),
                diff = args.optBoolean("diff", false),
            )
            "web_preview_act" -> {
                val includeSnapshot = args.optBoolean("include_snapshot", true)
                val maxElements = args.optInt("max_elements", 80).coerceIn(10, 250)
                val rawSteps = args.optJSONArray("steps")
                if (args.has("steps")) {
                    if (rawSteps == null || rawSteps.length() == 0 || (0 until rawSteps.length()).any {
                            rawSteps.optJSONObject(it)?.optString("action").isNullOrBlank()
                        }) {
                        JSONObject().put("ok", false).put("error", "Each batch step must have an action")
                    } else {
                        val steps = buildList {
                            for (i in 0 until rawSteps.length()) {
                                val item = rawSteps.getJSONObject(i)
                                add(
                                    WebPreviewActionStep(
                                        action = item.optString("action"),
                                        ref = item.optString("ref").ifBlank { null },
                                        value = if (item.optString("action") == "press_key") item.opt("value") as? String
                                            else if (item.has("value")) item.optString("value") else null,
                                        deltaY = if (item.has("delta_y")) item.optInt("delta_y") else null,
                                        settle = if (item.has("settle")) item.optBoolean("settle", true) else null,
                                        timeoutMs = item.optInt("timeout_ms", 3000),
                                        submit = item.optBoolean("submit", false),
                                    )
                                )
                            }
                        }
                        session.actBatch(
                            steps = steps,
                            includeSnapshot = includeSnapshot,
                            maxElements = maxElements,
                        )
                    }
                } else {
                    session.act(
                        op = args.optString("action"),
                        ref = args.optString("ref").ifBlank { null },
                        value = if (args.optString("action") == "press_key") args.opt("value") as? String
                            else if (args.has("value")) args.optString("value") else null,
                        deltaY = if (args.has("delta_y")) args.optInt("delta_y") else null,
                        settle = args.optBoolean("settle", true),
                        timeoutMs = args.optInt("timeout_ms", 3000),
                        includeSnapshot = includeSnapshot,
                        maxElements = maxElements,
                        submit = args.optBoolean("submit", false),
                    )
                }
            }
            "web_preview_audit" -> session.audit()
            "web_preview_storage" -> session.getStorage()
            "web_preview_eval" -> session.evalExpr(args.optString("expression"))
            "web_preview_screenshot" -> session.screenshot(args.optString("save_path").ifBlank { null })
            "web_preview_tabs" -> session.manageTabs(
                action = args.optString("action"),
                url = args.optString("url").ifBlank { null },
                tabId = args.optString("tab_id").ifBlank { null },
            )
            else -> JSONObject().put("ok", false).put("error", "Unknown tool: $toolName")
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
