package com.agclio.data.webpreview

import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.agclio.data.session.AgclioV2ServicesClient
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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

data class WebPreviewActionStep(
    val action: String,
    val ref: String? = null,
    val value: String? = null,
    val deltaY: Int? = null,
    val settle: Boolean = true,
    val timeoutMs: Int = 3000,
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
    suspend fun navigate(url: String): JSONObject
    suspend fun reload(): JSONObject
    suspend fun evaluateJson(script: String): JSONObject
    suspend fun captureScreenshot(savePath: String?): JSONObject
    suspend fun setViewport(viewport: WebPreviewViewport): JSONObject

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

/**
 * Process-wide coordinator bridging the Run screen's Dev Preview WebView and
 * [WebPreviewMcp] (`/web-preview` on [com.agclio.data.remote.AndroidLocalBridgeServer]).
 */
object WebPreviewBridge {
    private val ANSI_ESCAPE = Regex("""\u001B\[[0-9;?]*[A-Za-z]""")
    private val DEV_URL_REGEX = Regex(
        """https?://(?:localhost|127\.0\.0\.1|0\.0\.0\.0|\[::1\]):(\d{2,5})(?:/[^\s"'<>)\]]*)?""",
        RegexOption.IGNORE_CASE
    )
    private const val MAX_PINS = 12
    private const val MAX_ROUTES = 12
    const val MAX_TABS = 6
    const val MAX_BATCH_STEPS = 12

    private val _state = MutableStateFlow(WebPreviewState())
    val state: StateFlow<WebPreviewState> = _state.asStateFlow()

    // Compose recreates the renderer on navigation/rotation. Finish old cleanup before a new
    // renderer may claim the same Rust preview. This mutex owns no UI state or preview registry.
    private val ownerHandoff = Mutex()

    suspend fun holdOwnership(
        source: WebPreviewSource,
        pageUrl: String,
        mayAttach: () -> Boolean,
    ) = ownerHandoff.withLock {
        if (!mayAttach()) return@withLock
        val client = AgclioV2ServicesClient.forPinnedSharedBridge(nativeHostTimeoutSeconds = 5)
        val target = source.binding.target
        var claimed: AgclioV2ServicesClient.WebPreviewReceipt? = null
        try {
            val base = client.webPreviewCommand("inspect", target, mayDispatch = mayAttach)
            val page = _state.value
            withContext(NonCancellable) {
                // Retain the real receipt across disposal while the attach request is in flight.
                // If the receipt is lost, never retry a write blindly; Rust expires that lease.
                claimed = client.webPreviewCommand(
                    "attach", target,
                    JSONObject().put("expectedRevision", base.revision).put("url", pageUrl)
                        .put("title", page.title).put("viewport", page.viewport.name.lowercase()),
                    mayDispatch = mayAttach,
                ).also { check(it.active && it.id == base.id && it.revision > base.revision) }
            }
            val receipt = checkNotNull(claimed)
            while (mayAttach()) {
                delay(6_000)
                if (!mayAttach()) break
                val renewed = client.webPreviewCommand(
                    "renew", target, JSONObject().put("revision", receipt.revision), mayDispatch = mayAttach,
                )
                check(renewed == receipt)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The WebView remains usable; networking cannot invent an active Rust preview.
        } finally {
            val receipt = claimed
            if (receipt != null && source.binding.isCurrent()) withContext(NonCancellable) {
                runCatching {
                    val released = client.webPreviewCommand(
                        "detach", target, JSONObject().put("revision", receipt.revision),
                        mayDispatch = source.binding::isCurrent,
                    )
                    check(!released.active && released.id == receipt.id && released.revision > receipt.revision)
                }
            }
        }
    }

    /** Requests RunScreen to switch to the Preview tab and optionally load a URL. */
    private val _openRequests = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val openRequests: SharedFlow<String> = _openRequests.asSharedFlow()

    /** Emits right before an agent mutating action so UI can snapshot a Before frame. */
    private val _beforeActionEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
    val beforeActionEvents: SharedFlow<Unit> = _beforeActionEvents.asSharedFlow()

    @Volatile
    private var activeHost: WebPreviewHost? = null

    @Volatile
    private var backgroundHostProvider: (suspend () -> WebPreviewHost?)? = null

    private val hostEnsureMutex = Mutex()
    private val handoffMutex = Mutex()

    @Volatile
    private var activeHandoffDeferred: Pair<String, CompletableDeferred<WebPreviewHandoffOutcome>>? = null

    @Volatile
    private var snapshotRevision: Int = 0

    @Volatile
    private var lastSnapshotLines: List<String> = emptyList()

    @Volatile
    private var docEpoch: Int = 0

    fun registerBackgroundHostProvider(provider: (suspend () -> WebPreviewHost?)?) {
        backgroundHostProvider = provider
    }

    fun attachHost(host: WebPreviewHost) {
        activeHost = host
        _state.update { it.copy(attached = true) }
    }

    fun detachHost(host: WebPreviewHost) {
        if (activeHost === host) {
            activeHost = null
            _state.update {
                it.copy(
                    attached = false,
                    loading = false,
                    pickerActive = false,
                    agentAction = null,
                )
            }
        }
    }

    private suspend fun ensureHost(): WebPreviewHost? {
        activeHost?.let { return it }
        return hostEnsureMutex.withLock {
            activeHost?.let { return@withLock it }
            val created = backgroundHostProvider?.invoke() ?: return@withLock null
            activeHost = created
            _state.update { it.copy(attached = true) }
            created
        }
    }

    private fun markAgentActivity() {
        val now = System.currentTimeMillis()
        _state.update { it.copy(agentDriving = true, lastAgentActivityTs = now) }
    }

    fun openTakeoverSheet() {
        _state.update { it.copy(takeoverSheetOpen = true) }
    }

    fun closeTakeoverSheet() {
        _state.update { it.copy(takeoverSheetOpen = false) }
    }

    fun dismissLivePreview() {
        completeHandoff(resume = false)
        _state.update {
            it.copy(
                agentDriving = false,
                agentPaused = false,
                agentAction = null,
                takeoverSheetOpen = false,
            )
        }
    }

    fun updateTabs(tabs: List<WebPreviewTabSummary>, activeTabId: String) {
        val active = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull { it.active }
        _state.update { cur ->
            cur.copy(
                tabs = tabs,
                activeTabId = active?.id ?: activeTabId,
                url = active?.url?.ifBlank { cur.url } ?: cur.url,
                title = active?.title?.ifBlank { cur.title } ?: cur.title,
                loading = active?.loading ?: cur.loading,
            )
        }
    }

    fun currentDocumentEpoch():Int=docEpoch
    suspend fun selectionGeometry(selector:String):JSONObject{
        val host=activeHost?:return JSONObject()
        return host.evaluateJson("JSON.stringify((()=>{const e=document.querySelector("+JSONObject.quote(selector)+");if(!e)return {};const r=e.getBoundingClientRect();return {x:r.x,y:r.y,w:r.width,h:r.height,vw:innerWidth,vh:innerHeight}})())")
    }
    fun onPageStarted() {
        docEpoch++
        lastSnapshotLines = emptyList()
        _state.update { it.copy(pinnedElements = emptyList(), viteOverlay = null, agentAction = null) }
    }

    fun updateState(transform: (WebPreviewState) -> WebPreviewState) {
        _state.update(transform)
    }

    fun clearPins() {
        _state.update { it.copy(pinnedElements = emptyList(), pickerActive = false) }
    }

    fun clearAgentAction() {
        _state.update { it.copy(agentAction = null) }
    }

    fun setAgentPaused(paused: Boolean) {
        _state.update { it.copy(agentPaused = paused) }
    }

    fun updateLastPinAnnotation(note: String, intent: String?) {
        _state.update { cur ->
            if (cur.pinnedElements.isEmpty()) return@update cur
            val updated = cur.pinnedElements.toMutableList()
            val last = updated.last()
            updated[updated.lastIndex] = last.copy(note = note.trim(), intent = intent?.ifBlank { null })
            cur.copy(pinnedElements = updated)
        }
    }

    fun dismissViteOverlay() {
        _state.update { it.copy(viteOverlay = null) }
    }

    fun requestOpen(url: String, source: WebPreviewSource? = null) {
        val normalized = normalizeUrl(url)
        if (normalized.isNotBlank()) {
            _state.update { it.copy(url = normalized, source = source?.takeIf { it.matchesOrigin(normalized) }) }
            _openRequests.tryEmit(normalized)
        }
    }

    fun handleBridgeMessage(rawJson: String, documentEpoch:Int=docEpoch) {
        if(documentEpoch!=docEpoch||rawJson.length>256*1024)return
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
        when (obj.optString("type")) {
            "stats" -> {
                _state.update {
                    it.copy(
                        consoleErrors = obj.optInt("consoleErrors", it.consoleErrors),
                        networkErrors = obj.optInt("networkErrors", it.networkErrors),
                    )
                }
            }
            "hmr" -> {
                val ev = obj.optString("event")
                val ts = obj.optLong("ts", System.currentTimeMillis())
                _state.update { cur ->
                    cur.copy(
                        hmrStatus = ev,
                        hmrPulseTs = ts,
                        viteOverlay = if (ev == "updated") null else cur.viteOverlay,
                    )
                }
            }
            "route" -> {
                val path = obj.optString("path").trim()
                if (path.isNotBlank()) {
                    _state.update { cur ->
                        val next = (listOf(path) + cur.recentRoutes.filterNot { it == path }).take(MAX_ROUTES)
                        cur.copy(recentRoutes = next)
                    }
                }
            }
            "agentAction" -> {
                val r = obj.optJSONObject("rect") ?: return
                val visual = AgentActionVisual(
                    op = obj.optString("op", "act"),
                    ref = obj.optString("ref"),
                    label = obj.optString("label"),
                    x = r.optDouble("x", 0.0).toFloat(),
                    y = r.optDouble("y", 0.0).toFloat(),
                    w = r.optDouble("w", 0.0).toFloat(),
                    h = r.optDouble("h", 0.0).toFloat(),
                    vw = obj.optDouble("vw", 1.0).toFloat().coerceAtLeast(1f),
                    vh = obj.optDouble("vh", 1.0).toFloat().coerceAtLeast(1f),
                )
                _state.update { it.copy(agentAction = visual) }
            }
            "viteOverlay" -> {
                val msg = obj.optString("message").trim()
                if (msg.isNotBlank()) {
                    val info = ViteErrorOverlayInfo(
                        url = obj.optString("url"),
                        plugin = obj.optString("plugin"),
                        message = msg,
                        file = obj.optString("file"),
                        frame = obj.optString("frame"),
                        stack = obj.optString("stack"),
                    )
                    _state.update { it.copy(viteOverlay = info) }
                }
            }
            "viteOverlayCleared" -> {
                _state.update { it.copy(viteOverlay = null) }
            }
            "picked", "retarget" -> {
                if(documentEpoch!=docEpoch||!_state.value.pickerActive&&_state.value.pinnedElements.isEmpty())return
                val picked = parsePicked(obj)
                val isRetarget = obj.optString("type") == "retarget"
                _state.update { cur ->
                    val next = if (isRetarget && cur.pinnedElements.isNotEmpty()) {
                        val prev = cur.pinnedElements.last()
                        cur.pinnedElements.dropLast(1) + picked.copy(note = prev.note, intent = prev.intent)
                    } else {
                        (cur.pinnedElements + picked).takeLast(MAX_PINS)
                    }
                    cur.copy(pinnedElements = next)
                }
            }
        }
    }

    private fun parsePicked(obj: JSONObject): PickedElementInfo {
        val rect = obj.optJSONObject("rect")
        val rectStr = if (rect != null) {
            "${rect.optInt("w")}×${rect.optInt("h")} @ (${rect.optInt("x")}, ${rect.optInt("y")})"
        } else ""
        val styles = obj.optJSONObject("styles")
        val stylesStr = if (styles != null) {
            listOf("display", "fontSize", "color", "backgroundColor", "padding", "margin")
                .mapNotNull { k -> styles.optString(k).takeIf { it.isNotBlank() }?.let { "$k: $it" } }
                .joinToString("; ")
        } else ""
        val src = obj.optJSONObject("sourceInfo") ?: obj.optJSONObject("react")
        val ancArr = obj.optJSONArray("ancestors")
        val ancestors = buildList {
            if (ancArr != null) {
                for (i in 0 until minOf(ancArr.length(),12)) {
                    val a = ancArr.optJSONObject(i) ?: continue
                    val sel = a.optString("selector")
                    val label = a.optString("label")
                    if (sel.isNotBlank() && label.isNotBlank()) {
                        add(ElementAncestor(selector = sel, tag = a.optString("tag"), label = label))
                    }
                }
            }
        }
        return PickedElementInfo(
            url = runCatching { URI(obj.optString("url")).let { URI(it.scheme,null,it.host,it.port,it.path,null,null).toString() } }.getOrDefault("").take(512),
            tag = obj.optString("tag").take(64),
            selector = obj.optString("selector").take(512),
            text = if(obj.optString("tag").equals("input",true)) "" else obj.optString("text").take(160),
            rectSummary = rectStr,
            stylesSummary = stylesStr,
            framework = src?.optString("framework")?.ifBlank { null },
            component = src?.optString("component")?.ifBlank { null },
            source = src?.optString("source")?.substringBefore("?")?.take(512)?.ifBlank { null },
            ancestors = ancestors,
        )
    }

    fun statusJson(): JSONObject {
        val s = _state.value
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

    suspend fun navigate(
        url: String,
        includeSnapshot: Boolean = true,
        maxElements: Int = 80,
    ): JSONObject {
        val normalized = normalizeUrl(url)
        if (normalized.isBlank()) return errorJson("Invalid or empty URL")
        markAgentActivity()
        val host = ensureHost()
        if (host != null) {
            val res = host.navigate(normalized)
            if (includeSnapshot && res.optBoolean("ok", false)) {
                val snap = runCatching {
                    snapshot(
                        inViewportOnly = false,
                        maxElements = maxElements.coerceIn(10, 250),
                        diff = false,
                    )
                }.getOrNull()
                if (snap != null && snap.optBoolean("ok", true)) {
                    res.put("snapshot", snap)
                }
            }
            return res
        }
        requestOpen(normalized)
        return JSONObject().apply {
            put("ok", true)
            put("url", normalized)
            put("note", "Preview host is not mounted yet; queued URL for when the browser host starts.")
        }
    }

    suspend fun manageTabs(
        action: String,
        url: String? = null,
        tabId: String? = null,
    ): JSONObject {
        val op = action.trim().lowercase()
        val host = ensureHost() ?: return notAttachedJson()
        return when (op) {
            "list" -> host.listTabs()
            "new" -> {
                markAgentActivity()
                val normalized = if (url.isNullOrBlank()) null else {
                    normalizeUrl(url).also { if (it.isBlank()) return errorJson("Invalid URL: '$url'") }
                }
                host.newTab(normalized)
            }
            "select" -> {
                val target = tabId?.trim().orEmpty()
                if (target.isBlank()) return errorJson("tab_id is required for action 'select'.")
                markAgentActivity()
                host.selectTab(target)
            }
            "close" -> {
                val target = tabId?.trim().orEmpty()
                if (target.isBlank()) return errorJson("tab_id is required for action 'close'.")
                host.closeTab(target)
            }
            else -> errorJson("Unsupported tabs action '$action'. Use list, new, select, or close.")
        }
    }

    suspend fun goBack(): JSONObject {
        val host = ensureHost() ?: return notAttachedJson()
        return host.goBack()
    }

    suspend fun goForward(): JSONObject {
        val host = ensureHost() ?: return notAttachedJson()
        return host.goForward()
    }

    suspend fun requestHandoff(
        reason: String,
        timeoutMs: Long = 300_000L,
    ): JSONObject {
        val cleanReason = reason.trim().ifBlank { "Manual interaction required in browser." }
        val boundedTimeout = timeoutMs.coerceIn(200L, 600_000L)
        ensureHost()
        val handoffId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<WebPreviewHandoffOutcome>()
        handoffMutex.withLock {
            activeHandoffDeferred?.second?.complete(WebPreviewHandoffOutcome.CANCELLED)
            activeHandoffDeferred = handoffId to deferred
            val currentUrl = _state.value.url
            _state.update {
                it.copy(
                    agentDriving = true,
                    agentPaused = true,
                    takeoverSheetOpen = true,
                    lastAgentActivityTs = System.currentTimeMillis(),
                    handoff = WebPreviewHandoffState(
                        id = handoffId,
                        reason = cleanReason,
                        url = currentUrl,
                    ),
                )
            }
        }
        val outcome = try {
            withTimeoutOrNull(boundedTimeout) { deferred.await() } ?: WebPreviewHandoffOutcome.TIMED_OUT
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                handoffMutex.withLock {
                    if (activeHandoffDeferred?.first == handoffId) {
                        activeHandoffDeferred = null
                    }
                    _state.update { cur ->
                        if (cur.handoff?.id == handoffId) {
                            cur.copy(handoff = null, agentPaused = false)
                        } else cur
                    }
                }
            }
        }
        val current = _state.value
        val statusStr = when (outcome) {
            WebPreviewHandoffOutcome.COMPLETED -> "completed"
            WebPreviewHandoffOutcome.CANCELLED -> "cancelled"
            WebPreviewHandoffOutcome.TIMED_OUT -> "timed_out"
        }
        return JSONObject().apply {
            put("ok", outcome == WebPreviewHandoffOutcome.COMPLETED)
            put("status", statusStr)
            put("reason", cleanReason)
            put("url", current.url)
            put("title", current.title)
            put("activeTabId", current.activeTabId)
            if (outcome != WebPreviewHandoffOutcome.COMPLETED) {
                put("error", "Human handoff did not complete (status=$statusStr).")
            }
        }
    }

    fun completeHandoff(resume: Boolean = true): Boolean {
        val current = activeHandoffDeferred ?: return false
        activeHandoffDeferred = null
        val outcome = if (resume) WebPreviewHandoffOutcome.COMPLETED else WebPreviewHandoffOutcome.CANCELLED
        current.second.complete(outcome)
        _state.update { cur ->
            if (cur.handoff?.id == current.first) {
                cur.copy(handoff = null, agentPaused = false)
            } else cur
        }
        return true
    }

    suspend fun setViewport(mode: String): JSONObject {
        val target = when (mode.trim().lowercase()) {
            "mobile" -> WebPreviewViewport.MOBILE
            "tablet" -> WebPreviewViewport.TABLET
            "desktop" -> WebPreviewViewport.DESKTOP
            else -> return errorJson("Unsupported viewport '$mode'. Use mobile, tablet, or desktop.")
        }
        _state.update { it.copy(viewport = target) }
        val host = ensureHost() ?: return JSONObject().put("ok", true).put("viewport", target.name.lowercase())
        return host.setViewport(target)
    }

    suspend fun getConsole(level: String?, limit: Int): JSONObject {
        val host = ensureHost() ?: return notAttachedJson()
        val levelArg = if (level.isNullOrBlank()) "null" else JSONObject.quote(level)
        return host.evaluateJson(
            "JSON.stringify({ok:true,logs:(window.__agclioPreview?window.__agclioPreview.getConsole($levelArg,$limit):[])})"
        )
    }

    suspend fun getNetwork(failedOnly: Boolean, limit: Int): JSONObject {
        val host = ensureHost() ?: return notAttachedJson()
        return host.evaluateJson(
            "JSON.stringify({ok:true,requests:(window.__agclioPreview?window.__agclioPreview.getNetwork($failedOnly,$limit):[])})"
        )
    }

    suspend fun snapshot(inViewportOnly: Boolean, maxElements: Int, diff: Boolean = false): JSONObject {
        markAgentActivity()
        val host = ensureHost() ?: return notAttachedJson()
        val res = host.evaluateJson(
            "JSON.stringify(window.__agclioPreview?window.__agclioPreview.snapshot({inViewportOnly:$inViewportOnly,maxElements:$maxElements}):{ok:false,error:'Probe not injected'})"
        )
        if (!res.optBoolean("ok", true)) return res
        val rawElements = res.optString("elements")
        val currLines = if (rawElements.isBlank()) emptyList() else rawElements.split('\n')
        val prevLines = lastSnapshotLines
        val baseRev = snapshotRevision
        snapshotRevision++
        lastSnapshotLines = currLines
        res.put("revision", snapshotRevision)
        res.put("docEpoch", docEpoch)
        if (diff && prevLines.isNotEmpty()) {
            val delta = computeSnapshotDelta(prevLines, currLines)
            res.put("mode", "delta")
            res.put("baseRevision", baseRev)
            res.put("summary", JSONObject().apply {
                put("added", delta.added)
                put("removed", delta.removed)
                put("unchanged", delta.unchanged)
            })
            res.put("diff", delta.diffText)
            res.remove("elements")
        } else {
            res.put("mode", "full")
        }
        return res
    }

    suspend fun act(
        op: String,
        ref: String?,
        value: String?,
        deltaY: Int?,
        settle: Boolean = true,
        timeoutMs: Int = 3000,
        includeSnapshot: Boolean = true,
        maxElements: Int = 80,
    ): JSONObject {
        markAgentActivity()
        val host = ensureHost() ?: return notAttachedJson()
        if (_state.value.agentPaused && op in setOf("click", "type", "scroll", "reload")) {
            return errorJson("Web Preview automation is paused by the user. Ask the user to tap Resume before retrying.")
        }
        val res = when (op) {
            "reload" -> host.reload()
            "wait_idle", "wait_text", "wait_selector" ->
                pollWaitCondition(host, op, value, timeoutMs.coerceIn(200, 8000))
            else -> {
                val boundedTimeout = timeoutMs.coerceIn(200, 8000)
                if (op == "click" || op == "type") {
                    _beforeActionEvents.tryEmit(Unit)
                }
                val refArg = if (ref == null) "null" else JSONObject.quote(ref)
                val valArg = if (value == null) "null" else JSONObject.quote(value)
                val dyArg = deltaY?.toString() ?: "null"
                val execRes = host.evaluateJson(
                    "JSON.stringify(window.__agclioPreview?window.__agclioPreview.act(${JSONObject.quote(op)},$refArg,$valArg,$dyArg):{ok:false,error:'Probe not injected'})"
                )
                if (settle && execRes.optBoolean("ok", false) && (op == "click" || op == "type")) {
                    val settleRes = pollWaitCondition(host, "wait_idle", null, boundedTimeout.coerceAtMost(2000))
                    execRes.put("settled", settleRes.optBoolean("settled", false))
                    execRes.put("waitedMs", settleRes.optLong("waitedMs", 0L))
                    if (settleRes.has("pending")) execRes.put("pending", settleRes.optJSONArray("pending"))
                    execRes.put("consoleErrors", settleRes.optInt("consoleErrors", _state.value.consoleErrors))
                    execRes.put("networkErrors", settleRes.optInt("networkErrors", _state.value.networkErrors))
                }
                execRes
            }
        }
        if (includeSnapshot && res.optBoolean("ok", false)) {
            attachAutoSnapshot(res, maxElements)
        }
        return res
    }

    suspend fun actBatch(
        steps: List<WebPreviewActionStep>,
        includeSnapshot: Boolean = true,
        maxElements: Int = 80,
    ): JSONObject {
        if (steps.isEmpty()) return errorJson("steps must contain at least one action.")
        if (steps.size > MAX_BATCH_STEPS) {
            return errorJson("Too many batch steps (${steps.size}); maximum is $MAX_BATCH_STEPS.")
        }
        markAgentActivity()
        ensureHost() ?: return notAttachedJson()
        val results = JSONArray()
        var completed = 0
        var failedAt = -1
        var failureError: String? = null
        for ((index, step) in steps.withIndex()) {
            val stepRes = act(
                op = step.action,
                ref = step.ref,
                value = step.value,
                deltaY = step.deltaY,
                settle = step.settle,
                timeoutMs = step.timeoutMs,
                includeSnapshot = false,
                maxElements = maxElements,
            )
            stepRes.put("stepIndex", index)
            stepRes.put("action", step.action)
            results.put(stepRes)
            if (!stepRes.optBoolean("ok", false)) {
                failedAt = index
                failureError = stepRes.optString("error").ifBlank { "Step $index (${step.action}) failed." }
                break
            }
            completed++
        }
        val out = JSONObject().apply {
            put("ok", failedAt < 0)
            put("completedSteps", completed)
            put("totalSteps", steps.size)
            put("results", results)
            if (failedAt >= 0) {
                put("failedAtIndex", failedAt)
                put("error", failureError)
            }
        }
        if (includeSnapshot) {
            attachAutoSnapshot(out, maxElements)
        }
        return out
    }

    private suspend fun attachAutoSnapshot(target: JSONObject, maxElements: Int) {
        val snap = runCatching {
            snapshot(
                inViewportOnly = false,
                maxElements = maxElements.coerceIn(10, 250),
                diff = lastSnapshotLines.isNotEmpty(),
            )
        }.getOrNull()
        if (snap != null && snap.optBoolean("ok", true)) {
            target.put("snapshot", snap)
        }
    }

    private suspend fun pollWaitCondition(
        host: WebPreviewHost,
        kind: String,
        target: String?,
        timeoutMs: Int,
    ): JSONObject {
        val startMs = System.currentTimeMillis()
        val targetArg = if (target == null) "null" else JSONObject.quote(target)
        var last = JSONObject().put("ok", true).put("settled", false)
        while (System.currentTimeMillis() - startMs < timeoutMs) {
            val check = host.evaluateJson(
                "JSON.stringify(window.__agclioPreview?window.__agclioPreview.checkWait(${JSONObject.quote(kind)},$targetArg):{ok:false,error:'Probe not injected'})"
            )
            if (!check.optBoolean("ok", false)) return check
            last = check
            val done = if (kind == "wait_idle") check.optBoolean("settled", false) else check.optBoolean("matched", false)
            if (done) {
                check.put("waitedMs", System.currentTimeMillis() - startMs)
                return check
            }
            delay(100)
        }
        last.put("waitedMs", System.currentTimeMillis() - startMs)
        last.put("timedOut", true)
        return last
    }

    suspend fun audit(): JSONObject {
        val host = ensureHost() ?: return notAttachedJson()
        return host.evaluateJson(
            "JSON.stringify(window.__agclioPreview?window.__agclioPreview.audit():{ok:false,error:'Probe not injected'})"
        )
    }

    suspend fun getStorage(): JSONObject {
        val host = ensureHost() ?: return notAttachedJson()
        return host.evaluateJson(
            "JSON.stringify(window.__agclioPreview?window.__agclioPreview.getStorage():{ok:false,error:'Probe not injected'})"
        )
    }

    suspend fun evalExpr(expression: String): JSONObject {
        val host = ensureHost() ?: return notAttachedJson()
        return host.evaluateJson(
            "JSON.stringify(window.__agclioPreview?window.__agclioPreview.evalExpr(${JSONObject.quote(expression)}):{ok:false,error:'Probe not injected'})"
        )
    }

    suspend fun screenshot(savePath: String?): JSONObject {
        val host = ensureHost() ?: return notAttachedJson()
        return host.captureScreenshot(savePath)
    }

    data class SnapshotDelta(
        val added: Int,
        val removed: Int,
        val unchanged: Int,
        val diffText: String,
    )

    fun computeSnapshotDelta(prevLines: List<String>, currLines: List<String>): SnapshotDelta {
        val prevSet = prevLines.toSet()
        val currSet = currLines.toSet()
        val removed = prevLines.filterNot { it in currSet }
        val added = currLines.filterNot { it in prevSet }
        val unchanged = currLines.size - added.size
        val diff = buildString {
            removed.forEach { appendLine("- $it") }
            added.forEach { appendLine("+ $it") }
        }.trimEnd()
        return SnapshotDelta(
            added = added.size,
            removed = removed.size,
            unchanged = unchanged,
            diffText = diff.ifBlank { "(no changes)" },
        )
    }

    fun formatPickedListForChat(items: List<PickedElementInfo>): String {
        if (items.isEmpty()) return ""
        return buildString {
            val url = items.firstOrNull { it.url.isNotBlank() }?.url.orEmpty()
            if (items.size == 1) {
                appendLine("Web Preview selected element:")
            } else {
                appendLine("Web Preview selected elements (${items.size}):")
            }
            if (url.isNotBlank()) appendLine("- URL: $url")
            items.forEachIndexed { idx, item ->
                val prefix = if (items.size > 1) "#${idx + 1} " else ""
                val intentTag = item.intent?.let { " [$it]" }.orEmpty()
                appendLine("- ${prefix}Selector: `${item.selector}` (`<${item.tag}>`)$intentTag")
                item.sourceHeadline()?.let { src ->
                    val fw = item.framework?.let { " [$it]" }.orEmpty()
                    appendLine("  - Source$fw: $src")
                }
                if (item.note.isNotBlank()) appendLine("  - Note: \"${item.note}\"")
                if (item.text.isNotBlank()) appendLine("  - Text: \"${item.text}\"")
                if (item.rectSummary.isNotBlank()) appendLine("  - Box: ${item.rectSummary}")
                if (item.stylesSummary.isNotBlank()) appendLine("  - Styles: ${item.stylesSummary}")
            }
        }.trimEnd()
    }

    fun extractDevUrls(transcript: String): List<String> {
        if (transcript.isBlank()) return emptyList()
        val clean = ANSI_ESCAPE.replace(transcript, "")
        val seen = LinkedHashSet<String>()
        DEV_URL_REGEX.findAll(clean).forEach { m ->
            val raw = m.value.trimEnd('.', ',', ';', ')')
            val port = m.groupValues[1].toIntOrNull() ?: return@forEach
            if (port in 1024..65535) {
                val normalized = raw
                    .replace("://0.0.0.0:", "://localhost:", ignoreCase = true)
                    .replace("://[::1]:", "://localhost:", ignoreCase = true)
                seen.add(normalized)
            }
        }
        return seen.toList()
    }

    private val explicitScheme = Regex("""^[A-Za-z][A-Za-z0-9+.-]*:""")

    fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        val scheme = explicitScheme.find(trimmed)?.value?.dropLast(1)?.lowercase()
        if (scheme != null && scheme != "http" && scheme != "https") {
            // A bare host with a numeric port is also parsed as an opaque URI.
            // Keep that existing shorthand, but never reinterpret a non-web URI as HTTP.
            val address = runCatching { URI("http://$trimmed") }.getOrNull()
            if (address == null || address.host.isNullOrBlank() || address.port !in 1..65535 || address.rawUserInfo != null) return ""
        }
        val withScheme = when {
            trimmed.matches(Regex("""^:?\d{2,5}(/.*)?$""")) -> "http://localhost:${trimmed.removePrefix(":")}"
            trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            else -> "http://$trimmed"
        }
        return withScheme
            .replace("://0.0.0.0:", "://localhost:", ignoreCase = true)
            .replace("://[::1]:", "://localhost:", ignoreCase = true)
    }

    fun allowedOriginRulesFor(url: String): Set<String> {
        val normalized = normalizeUrl(url)
        val uri = runCatching { URI(normalized) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        val host = uri?.host?.lowercase()
        val port = uri?.port ?: -1
        if (scheme !in setOf("http", "https") || host.isNullOrBlank()) return emptySet()
        val portSuffix = if (port > 0) ":$port" else ""
        return if (host == "localhost" || host == "127.0.0.1") {
            setOf("$scheme://localhost$portSuffix", "$scheme://127.0.0.1$portSuffix")
        } else {
            setOf("$scheme://$host$portSuffix")
        }
    }

    private fun notAttachedJson(): JSONObject = errorJson(
        "Web Preview is not currently open. Open Run -> Preview in Agclio (or call web_preview_navigate first)."
    )

    private fun errorJson(msg: String): JSONObject = JSONObject().apply {
        put("ok", false)
        put("error", msg)
    }

    fun formatConsoleForChat(logs: JSONArray, url: String): String = buildString {
        appendLine("Web Preview console errors ($url):")
        for (i in 0 until logs.length()) {
            val item = logs.optJSONObject(i) ?: continue
            appendLine("- [${item.optString("level", "log")}] ${item.optString("text")}")
        }
    }.trimEnd()
}
