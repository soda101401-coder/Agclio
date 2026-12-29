package com.agclio.data.webpreview

import org.json.JSONArray
import org.json.JSONObject

enum class WebPreviewViewport { MOBILE, TABLET, DESKTOP }

data class ElementAncestor(
    val selector: String,
    val tag: String,
    val label: String,
)

data class PickedElementInfo(
    val url: String,
    val tag: String,
    val selector: String,
    val text: String,
    val rectSummary: String,
    val stylesSummary: String,
    val framework: String? = null,
    val component: String? = null,
    val source: String? = null,
    val note: String = "",
    val intent: String? = null,
    val ancestors: List<ElementAncestor> = emptyList(),
) {
    fun sourceHeadline(): String? = when {
        !component.isNullOrBlank() && !source.isNullOrBlank() -> "in `$component` (at `$source`)"
        !component.isNullOrBlank() -> "in `$component`"
        !source.isNullOrBlank() -> "at `$source`"
        else -> null
    }

    fun toChatPrompt(): String = WebPreviewBridge.formatPickedListForChat(listOf(this))
}

data class AgentActionVisual(
    val op: String,
    val ref: String,
    val label: String,
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val vw: Float,
    val vh: Float,
    val ts: Long = System.currentTimeMillis(),
)

data class ViteErrorOverlayInfo(
    val url: String,
    val plugin: String = "",
    val message: String,
    val file: String = "",
    val frame: String = "",
    val stack: String = "",
) {
    fun toChatPrompt(): String = buildString {
        appendLine("Web Preview build/runtime error ($url):")
        if (plugin.isNotBlank()) appendLine("- Plugin: $plugin")
        if (file.isNotBlank()) appendLine("- File: `$file`")
        appendLine("- Error: $message")
        if (frame.isNotBlank()) {
            appendLine("```")
            appendLine(frame)
            appendLine("```")
        }
        if (stack.isNotBlank()) {
            appendLine("Stack:")
            appendLine(stack)
        }
    }.trimEnd()
}

data class WebPreviewTabSummary(
    val id: String,
    val url: String = "",
    val title: String = "",
    val loading: Boolean = false,
    val active: Boolean = false,
)

enum class WebPreviewHandoffOutcome { COMPLETED, CANCELLED, TIMED_OUT }

data class WebPreviewHandoffState(
    val id: String,
    val reason: String,
    val url: String = "",
    val requestedAtMs: Long = System.currentTimeMillis(),
)

data class WebPreviewState(
    val source: WebPreviewSource? = null,
    val url: String = "",
    val title: String = "",
    val loading: Boolean = false,
    val viewport: WebPreviewViewport = WebPreviewViewport.MOBILE,
    val erudaEnabled: Boolean = false,
    val pickerActive: Boolean = false,
    val consoleErrors: Int = 0,
    val networkErrors: Int = 0,
    val attached: Boolean = false,
    val pinnedElements: List<PickedElementInfo> = emptyList(),
    val viteOverlay: ViteErrorOverlayInfo? = null,
    val agentAction: AgentActionVisual? = null,
    val agentPaused: Boolean = false,
    internal val agentControlEpoch: Long = 0,
    val hmrStatus: String = "",
    val hmrPulseTs: Long = 0L,
    val recentRoutes: List<String> = emptyList(),
    val colorScheme: String = "system",
    val motionPaused: Boolean = false,
    val networkSim: String = "normal",
    val tabs: List<WebPreviewTabSummary> = emptyList(),
    val activeTabId: String = "",
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val handoff: WebPreviewHandoffState? = null,
    val agentDriving: Boolean = false,
    val lastAgentActivityTs: Long = 0L,
    val takeoverSheetOpen: Boolean = false,
)

/** Live WebView host attached by either RunScreen Preview or the background offscreen host. */
interface WebPreviewHost {
    /** Android WebView profile storage, if a native browser owner requested isolation. */
    val storageIsolated: Boolean? get() = null
    suspend fun navigate(url: String): JSONObject
    suspend fun reload(): JSONObject
    suspend fun evaluateJson(script: String): JSONObject
    suspend fun evaluateJson(script: String, isCurrent: () -> Boolean): JSONObject =
        if (isCurrent()) evaluateJson(script) else previewOwnerChanged()
    suspend fun reload(isCurrent: () -> Boolean): JSONObject =
        if (isCurrent()) reload() else previewOwnerChanged()
    suspend fun onActivated() = Unit
    suspend fun captureScreenshot(savePath: String?): JSONObject
    suspend fun setViewport(viewport: WebPreviewViewport): JSONObject
    suspend fun applyViewport(viewport: WebPreviewViewport, reload: Boolean): JSONObject = setViewport(viewport)

    suspend fun listTabs(): JSONObject = JSONObject().put("ok", true).put("tabs", JSONArray())
    suspend fun newTab(url: String? = null): JSONObject =
        JSONObject().put("ok", false).put("error", "Multi-tab is not supported by the active preview host.")
    suspend fun selectTab(tabId: String): JSONObject =
        JSONObject().put("ok", false).put("error", "Multi-tab is not supported by the active preview host.")
    suspend fun closeTab(tabId: String): JSONObject =
        JSONObject().put("ok", false).put("error", "Multi-tab is not supported by the active preview host.")
    suspend fun goBack(): JSONObject =
        JSONObject().put("ok", false).put("error", "Navigation history is not supported by the active preview host.")
    suspend fun goForward(): JSONObject =
        JSONObject().put("ok", false).put("error", "Navigation history is not supported by the active preview host.")
}

internal fun parseWebPreviewViewport(mode: String?): WebPreviewViewport? = when (mode?.trim()?.lowercase()) {
    "mobile" -> WebPreviewViewport.MOBILE
    "tablet" -> WebPreviewViewport.TABLET
    "desktop" -> WebPreviewViewport.DESKTOP
    else -> null
}

internal fun defaultViewportForUrl(url: String): WebPreviewViewport {
    val host = runCatching { java.net.URI(url).host?.lowercase()?.trim('[', ']') }.getOrNull().orEmpty()
    val isLocalDev = host.isBlank() ||
        host == "localhost" ||
        host == "127.0.0.1" ||
        host == "::1" ||
        host == "0.0.0.0" ||
        host.endsWith(".local") ||
        host.startsWith("10.") ||
        host.startsWith("192.168.") ||
        Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(host)
    return if (isLocalDev) WebPreviewViewport.MOBILE else WebPreviewViewport.DESKTOP
}

internal fun previewStatusJson(s: WebPreviewState, docEpoch: Int): JSONObject {
    if (s.agentPaused) return JSONObject()
        .put("attached", s.attached)
        .put("agentPaused", true)
        .put("handoffPending", s.handoff != null)
    val tabsArray = JSONArray().apply {
        s.tabs.forEach { tab ->
            put(JSONObject().apply {
                put("id", tab.id)
                put("url", tab.url)
                put("title", tab.title)
                put("loading", tab.loading)
                put("active", tab.active)
            })
        }
    }
    return JSONObject().apply {
        put("attached", s.attached)
        put("url", s.url)
        put("title", s.title)
        put("loading", s.loading)
        put("viewport", s.viewport.name.lowercase())
        put("erudaEnabled", s.erudaEnabled)
        put("consoleErrors", s.consoleErrors)
        put("networkErrors", s.networkErrors)
        put("pinnedCount", s.pinnedElements.size)
        put("hasViteErrorOverlay", s.viteOverlay != null)
        put("agentPaused", s.agentPaused)
        put("agentDriving", s.agentDriving)
        put("hmrStatus", s.hmrStatus)
        put("docEpoch", docEpoch)
        put("activeTabId", s.activeTabId)
        put("tabCount", s.tabs.size)
        put("tabs", tabsArray)
        put("canGoBack", s.canGoBack)
        put("canGoForward", s.canGoForward)
        put("handoffPending", s.handoff != null)
        if (s.handoff != null) put("handoffReason", s.handoff.reason)
    }
}
