package com.agclio.data.webpreview

import java.net.URI
import java.net.URLEncoder
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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

/**
 * One live browser session's renderer, document state, waits and user handoff.
 * Session selection belongs to the authenticated caller, not the visible UI.
 */
open class WebPreviewSession {
    companion object {
        private const val MAX_PINS = 12
        private const val MAX_ROUTES = 12
        const val MAX_TABS = 6
        const val MAX_BATCH_STEPS = 12
    }

    internal val waits = WebPreviewWait()

    private val _state = MutableStateFlow(WebPreviewState())
    val state: StateFlow<WebPreviewState> = _state.asStateFlow()

    // Compose recreates the renderer on navigation/rotation. Finish old cleanup before a new
    // renderer may claim the same Rust preview. This mutex owns no UI state or preview registry.
    private val ownerHandoff = Mutex()

    suspend fun holdOwnership(
        source: WebPreviewSource,
        pageUrl: String,
        host: WebPreviewHost,
        mayAttach: () -> Boolean,
    ) = ownerHandoff.withLock {
        fun current() = isActiveHost(host) && mayAttach()
        if (!current()) return@withLock
        val client = AgclioV2ServicesClient.forPinnedSharedBridge(nativeHostTimeoutSeconds = 5)
        val target = source.binding.target
        var claimed: AgclioV2ServicesClient.WebPreviewReceipt? = null
        var binding: LiveDevelopmentPreviewRegistry.Binding? = null
        try {
            val base = client.webPreviewCommand("inspect", target, mayDispatch = ::current)
            val page = _state.value
            withContext(NonCancellable) {
                // Retain the real receipt across disposal while the attach request is in flight.
                // If the receipt is lost, never retry a write blindly; Rust expires that lease.
                claimed = client.webPreviewCommand(
                    "attach", target,
                    JSONObject().put("expectedRevision", base.revision).put("url", pageUrl)
                        .put("title", page.title).put("viewport", page.viewport.name.lowercase()),
                    mayDispatch = ::current,
                ).also { check(it.active && it.id == base.id && it.revision > base.revision) }
            }
            val receipt = checkNotNull(claimed)
            if (!current()) return@withLock
            binding = LiveDevelopmentPreviewRegistry.Binding(target, source.binding.bridgeGeneration, receipt,
                this, host, ::current, source::permits).also(LiveDevelopmentPreviewRegistry::attach)
            while (current()) {
                delay(6_000)
                if (!current()) break
                val renewed = client.webPreviewCommand(
                    "renew", target, JSONObject().put("revision", receipt.revision), mayDispatch = ::current,
                )
                check(renewed == receipt)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The WebView remains usable; networking cannot invent an active Rust preview.
        } finally {
            binding?.let(LiveDevelopmentPreviewRegistry::detach)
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
    private val handoffLock = Any()
    private var idleUserTurnsSinceActivity: Int = 0

    @Volatile
    private var activeHandoffDeferred: Pair<String, CompletableDeferred<WebPreviewHandoffOutcome>>? = null

    @Volatile
    private var snapshotRevision: Int = 0

    @Volatile
    private var lastSnapshotLines: List<String> = emptyList()

    @Volatile
    private var docEpoch: Int = 0
    @Volatile
    private var viewportExplicitlySet: Boolean = false
    @Volatile
    private var viewportAppliedHost: WebPreviewHost? = null

    fun registerBackgroundHostProvider(provider: (suspend () -> WebPreviewHost?)?) {
        backgroundHostProvider = provider
    }

    fun isActiveHost(host: WebPreviewHost): Boolean = activeHost === host

    fun attachHost(host: WebPreviewHost): Unit = synchronized(handoffLock) {
        if (activeHost !== host) {
            val replacesHost = activeHost != null
            completeHandoff(resume = false)
            activeHost = host
            viewportAppliedHost = null
            onPageStarted()
            _state.update { it.copy(tabs = emptyList(), activeTabId = "", agentPaused = false,
                agentControlEpoch = it.agentControlEpoch + if (replacesHost) 1 else 0, takeoverSheetOpen = false) }
        }
        _state.update { it.copy(attached = true) }
    }

    fun detachHost(host: WebPreviewHost): Unit = synchronized(handoffLock) {
        if (activeHost === host) {
            idleUserTurnsSinceActivity = 0
            completeHandoff(resume = false)
            activeHost = null
            viewportAppliedHost = null
            viewportExplicitlySet = false
            onPageStarted()
            _state.update {
                it.copy(
                    attached = false,
                    agentPaused = false,
                    agentControlEpoch = it.agentControlEpoch + 1,
                    takeoverSheetOpen = false,
                    loading = false,
                    pickerActive = false,
                    agentAction = null,
                    tabs = emptyList(),
                    activeTabId = "",
                )
            }
        }
    }

    /** A trusted Dev lease pins the physical renderer for every operation in this coroutine. */
    internal suspend fun <T> withPinnedHost(host: WebPreviewHost, isCurrent: () -> Boolean, block: suspend () -> T): T =
        withContext(PreviewHostPin(this, host, isCurrent)) { block() }

    private suspend fun ensureHost(): WebPreviewHost? {
        currentCoroutineContext()[PreviewHostPin]?.takeIf { it.session === this }?.let { pin ->
            check(isActiveHost(pin.host) && pin.isCurrent()) { "Development preview renderer changed" }
            return pin.host
        }
        activeHost?.let { return it }
        return hostEnsureMutex.withLock {
            activeHost?.let { return@withLock it }
            val created = backgroundHostProvider?.invoke() ?: return@withLock null
            attachHost(created)
            created.onActivated()
            created
        }
    }

    private fun markAgentActivity() = synchronized(handoffLock) {
        idleUserTurnsSinceActivity = 0
        val now = System.currentTimeMillis()
        _state.update { it.copy(agentDriving = true, lastAgentActivityTs = now) }
    }

    fun openTakeoverSheet(host: WebPreviewHost, tabId: String): Unit = synchronized(handoffLock) {
        if (!isActiveHost(host)) return@synchronized
        _state.update {
            if (it.activeTabId != tabId) it else it.copy(
                takeoverSheetOpen = true,
                agentPaused = true,
                agentControlEpoch = it.agentControlEpoch + 1,
                agentAction = null,
            )
        }
        waits.signal()
    }

    suspend fun openInteractiveHost(host: WebPreviewHost, stillCurrent: () -> Boolean): Boolean {
        if (!stillCurrent()) return false
        if (ensureHost() !== host || !stillCurrent() || !isActiveHost(host)) return false
        openTakeoverSheet(host, _state.value.activeTabId)
        val opened = stillCurrent() && isActiveHost(host) && _state.value.takeoverSheetOpen
        if (!opened) closeTakeoverSheet(host)
        return opened
    }

    fun closeTakeoverSheet(expectedHost: WebPreviewHost? = null): Unit = synchronized(handoffLock) {
        if (expectedHost == null || activeHost === expectedHost) {
            _state.update {
                // Before the agent has made any browser call, an interactive user preview
                // must not leave future agent calls permanently paused after it closes.
                it.copy(takeoverSheetOpen = false, agentPaused = if (!it.agentDriving && it.handoff == null) false else it.agentPaused)
            }
            waits.signal()
        }
    }

    fun dismissLivePreview(expectedHost: WebPreviewHost? = null): Unit = synchronized(handoffLock) {
        if (expectedHost != null && activeHost !== expectedHost) return@synchronized
        idleUserTurnsSinceActivity = 0
        completeHandoff(resume = false)
        _state.update {
            it.copy(
                agentDriving = false,
                agentAction = null,
                takeoverSheetOpen = false,
            )
        }
    }

    fun closePreviewByAgent(): JSONObject = synchronized(handoffLock) {
        val cur = _state.value
        if (cur.handoff != null || cur.takeoverSheetOpen) {
            return@synchronized JSONObject().put("ok", true).put("closed", false)
                .put("note", "User is currently interacting with the browser sheet.")
        }
        idleUserTurnsSinceActivity = 0
        _state.update {
            it.copy(
                agentDriving = false,
                agentAction = null,
            )
        }
        JSONObject().put("ok", true).put("closed", true)
    }

    /**
     * Advances the idle-turn counter when the user starts a new conversation turn.
     * Dismisses the inline preview card once [maxIdleTurns] consecutive user turns pass
     * without browser tool activity, keeping tabs and cookies intact.
     */
    fun onUserTurnStarted(expectedHost: WebPreviewHost? = null, maxIdleTurns: Int = 2): Boolean = synchronized(handoffLock) {
        if (expectedHost != null && activeHost !== expectedHost) return@synchronized false
        val cur = _state.value
        if (!cur.agentDriving || cur.handoff != null || cur.takeoverSheetOpen) {
            idleUserTurnsSinceActivity = 0
            return@synchronized false
        }
        idleUserTurnsSinceActivity += 1
        if (idleUserTurnsSinceActivity >= maxIdleTurns.coerceAtLeast(1)) {
            idleUserTurnsSinceActivity = 0
            _state.update {
                it.copy(
                    agentDriving = false,
                    agentAction = null,
                )
            }
            true
        } else {
            false
        }
    }

    fun updateTabs(tabs: List<WebPreviewTabSummary>, activeTabId: String) {
        val active = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull { it.active }
        val selected = active?.id ?: activeTabId
        if (_state.value.activeTabId != selected) onPageStarted()
        _state.update { cur ->
            cur.copy(
                tabs = tabs,
                activeTabId = selected,
                url = active?.url.orEmpty(),
                title = active?.title.orEmpty(),
                loading = active?.loading ?: false,
            )
        }
    }

    fun publishHostState(
        tabs: List<WebPreviewTabSummary>,
        activeTabId: String,
        attached: Boolean,
        url: String?,
        title: String?,
        loading: Boolean,
        canGoBack: Boolean,
        canGoForward: Boolean,
    ) {
        val active = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull { it.active }
        val selected = active?.id ?: activeTabId
        if (_state.value.activeTabId != selected) onPageStarted()
        _state.update { cur ->
            cur.copy(
                attached = attached,
                tabs = tabs,
                activeTabId = selected,
                url = url ?: cur.url,
                title = title ?: cur.title,
                loading = loading,
                canGoBack = canGoBack,
                canGoForward = canGoForward,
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

    fun setAgentPaused(paused: Boolean, expectedHost: WebPreviewHost? = null): Unit = synchronized(handoffLock) {
        if (expectedHost != null && activeHost !== expectedHost) return@synchronized
        _state.update {
            if (it.handoff != null || it.agentPaused == paused) it else it.copy(
                agentPaused = paused,
                agentControlEpoch = it.agentControlEpoch + 1,
                agentAction = if (paused) null else it.agentAction,
            )
        }
        waits.signal()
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
            "waitChanged" -> waits.signal()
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

    fun statusJson(): JSONObject = previewStatusJson(_state.value, docEpoch).apply {
        activeHost?.storageIsolated?.let { put("storageIsolated", it) }
    }

    suspend fun navigate(
        url: String,
        includeSnapshot: Boolean = true,
        maxElements: Int = 80,
        viewport: String? = null,
        showPreview: Boolean = true,
    ): JSONObject {
        val normalized = normalizeUrl(url)
        if (normalized.isBlank()) return errorJson("Invalid or empty URL")
        val requestedViewport = if (viewport.isNullOrBlank()) null else {
            parseWebPreviewViewport(viewport) ?: return errorJson("Unsupported viewport '$viewport'. Use mobile, tablet, or desktop.")
        }
        val desiredViewport = requestedViewport ?: if (!viewportExplicitlySet) defaultViewportForUrl(normalized) else null
        if (showPreview) {
            markAgentActivity()
        } else {
            val now = System.currentTimeMillis()
            _state.update { it.copy(lastAgentActivityTs = now) }
        }
        val host = ensureHost()
        if (host != null) {
            val target = desiredViewport ?: _state.value.viewport
            // The bridge retains its viewport across hosts, but a new renderer needs its own mode.
            if (viewportAppliedHost !== host || target != _state.value.viewport) {
                viewportAppliedHost = null
                val applied = host.applyViewport(target, reload = false)
                if (!applied.optBoolean("ok", false)) return applied
                if (!isActiveHost(host)) return previewOwnerChanged()
                _state.update { it.copy(viewport = target) }
                viewportAppliedHost = host
            }
            if (requestedViewport != null) viewportExplicitlySet = true
            val res = host.navigate(normalized)
            if (res.optBoolean("ok", false)) res.put("viewport", _state.value.viewport.name.lowercase())
            if (includeSnapshot && res.optBoolean("ok", false) && res.optBoolean("loaded", true) &&
                isActiveHost(host) && res.optString("tabId", _state.value.activeTabId) == _state.value.activeTabId
            ) {
                val snap = snapshotForOwner(owner(host), false, maxElements.coerceIn(10, 250), false)
                if (snap.optBoolean("ok", false)) res.put("snapshot", snap)
            }
            return res
        }
        if (requestedViewport != null) viewportExplicitlySet = true
        if (desiredViewport != null) _state.update { it.copy(viewport = desiredViewport) }
        requestOpen(normalized)
        return JSONObject().put("ok", true).put("loaded", false).put("url", normalized)
            .put("viewport", _state.value.viewport.name.lowercase())
            .put("note", "Preview host is not mounted yet; queued URL for when the browser host starts.")
    }

    /** Address bar navigation pins the interactive renderer and never reports agent activity. */
    suspend fun navigateByUser(rawInput: String, expectedHost: WebPreviewHost): JSONObject {
        val trimmed = rawInput.trim()
        if (trimmed.isBlank()) return errorJson("Invalid or empty URL")
        val looksLikeUrl = trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) ||
            trimmed.startsWith("localhost", true) || (!trimmed.any(Char::isWhitespace) &&
                (trimmed.contains('.') || trimmed.contains(':') || trimmed.matches(Regex("""\d{2,5}(/.*)?$"""))))
        val url = if (looksLikeUrl) normalizeUrl(trimmed)
            else "https://www.google.com/search?q=" + URLEncoder.encode(trimmed, "UTF-8")
        val address = runCatching { URI(url) }.getOrNull()
        if (address == null || address.host.isNullOrBlank() ||
            !address.scheme.equals("http", true) && !address.scheme.equals("https", true) ||
            address.rawUserInfo != null || address.port > 65535) return errorJson("Invalid URL")
        fun current() = isActiveHost(expectedHost) && _state.value.takeoverSheetOpen
        if (!current()) return previewOwnerChanged()
        val target = if (!viewportExplicitlySet) defaultViewportForUrl(url) else _state.value.viewport
        if (viewportAppliedHost !== expectedHost || target != _state.value.viewport) {
            viewportAppliedHost = null
            val applied = expectedHost.applyViewport(target, reload = false)
            if (!applied.optBoolean("ok", false)) return applied
            if (!current()) return previewOwnerChanged()
            _state.update { it.copy(viewport = target) }
            viewportAppliedHost = expectedHost
        }
        if (!current()) return previewOwnerChanged()
        val result = expectedHost.navigate(url)
        return if (current()) result else previewOwnerChanged()
    }

    suspend fun manageTabs(
        action: String,
        url: String? = null,
        tabId: String? = null,
        byUser: Boolean = false,
    ): JSONObject {
        val op = action.trim().lowercase()
        val host = ensureHost() ?: return notAttachedJson()
        return when (op) {
            "list" -> host.listTabs()
            "new" -> {
                if (!byUser) markAgentActivity()
                val normalized = if (url.isNullOrBlank()) null else {
                    normalizeUrl(url).also { if (it.isBlank()) return errorJson("Invalid URL: '$url'") }
                }
                host.newTab(normalized)
            }
            "select" -> {
                val target = tabId?.trim().orEmpty()
                if (target.isBlank()) return errorJson("tab_id is required for action 'select'.")
                if (!byUser) markAgentActivity()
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
        if (_state.value.agentPaused) return browserUnderHumanControl()
        val host = ensureHost() ?: return notAttachedJson()
        val handoffId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<WebPreviewHandoffOutcome>()
        synchronized(handoffLock) {
            if (!isActiveHost(host)) return previewOwnerChanged()
            if (_state.value.agentPaused || activeHandoffDeferred != null) return browserUnderHumanControl()
            activeHandoffDeferred = handoffId to deferred
            val currentUrl = _state.value.url
            _state.update {
                it.copy(
                    agentDriving = true,
                    agentPaused = true,
                    agentControlEpoch = it.agentControlEpoch + 1,
                    agentAction = null,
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
        waits.signal()
        val outcome = try {
            withTimeoutOrNull(boundedTimeout) { deferred.await() } ?: WebPreviewHandoffOutcome.TIMED_OUT
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            synchronized(handoffLock) {
                if (activeHandoffDeferred?.first == handoffId) activeHandoffDeferred = null
                _state.update { cur ->
                    // Timeout/cancellation is not consent. The user keeps control.
                    if (cur.handoff?.id == handoffId) cur.copy(handoff = null) else cur
                }
            }
        }
        val statusStr = when (outcome) {
            WebPreviewHandoffOutcome.COMPLETED -> "completed"
            WebPreviewHandoffOutcome.CANCELLED -> "cancelled"
            WebPreviewHandoffOutcome.TIMED_OUT -> "timed_out"
        }
        return JSONObject().apply {
            put("ok", outcome == WebPreviewHandoffOutcome.COMPLETED)
            put("status", statusStr)
            put("reason", cleanReason)
            if (outcome != WebPreviewHandoffOutcome.COMPLETED) {
                put("error", "Human handoff did not complete (status=$statusStr).")
            }
        }
    }

    fun completeHandoff(
        resume: Boolean = true,
        expectedId: String? = null,
        expectedHost: WebPreviewHost? = null,
    ): Boolean = synchronized(handoffLock) {
        if (expectedHost != null && activeHost !== expectedHost) return@synchronized false
        val current = activeHandoffDeferred ?: return@synchronized false
        if (expectedId != null && current.first != expectedId) return@synchronized false
        activeHandoffDeferred = null
        val outcome = if (resume) WebPreviewHandoffOutcome.COMPLETED else WebPreviewHandoffOutcome.CANCELLED
        _state.update { cur ->
            if (cur.handoff?.id == current.first) {
                cur.copy(handoff = null, agentPaused = !resume)
            } else cur
        }
        current.second.complete(outcome)
        true
    }

    suspend fun setViewport(mode: String): JSONObject {
        val target = parseWebPreviewViewport(mode)
            ?: return errorJson("Unsupported viewport '$mode'. Use mobile, tablet, or desktop.")
        viewportExplicitlySet = true
        _state.update { it.copy(viewport = target) }
        val host = ensureHost() ?: return JSONObject().put("ok", true).put("viewport", target.name.lowercase())
        viewportAppliedHost = null
        val applied = host.setViewport(target)
        if (applied.optBoolean("ok", false) && isActiveHost(host)) viewportAppliedHost = host
        return applied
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
        return snapshotForOwner(owner(host), inViewportOnly, maxElements, diff)
    }

    private fun owner(host: WebPreviewHost) = PreviewActionOwner(this, host, _state.value.activeTabId, docEpoch)

    internal suspend fun snapshotForOwner(owner: PreviewActionOwner, inViewportOnly: Boolean, maxElements: Int, diff: Boolean): JSONObject {
        if (_state.value.agentPaused) return browserUnderHumanControl()
        val res = owner.host.evaluateJson(
            "JSON.stringify(window.__agclioPreview?window.__agclioPreview.snapshot({inViewportOnly:$inViewportOnly,maxElements:$maxElements}):{ok:false,error:'Probe not injected'})"
        ) { owner.current(document = true) && !_state.value.agentPaused }
        if (!owner.current(document = true) || _state.value.agentPaused) return previewOwnerChanged()
        if (!res.optBoolean("ok", false)) return res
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
        op: String, ref: String?, value: String?, deltaY: Int?, settle: Boolean = true,
        timeoutMs: Int = 3000, includeSnapshot: Boolean = true, maxElements: Int = 80, submit: Boolean = false,
    ): JSONObject {
        markAgentActivity()
        val host = ensureHost() ?: return notAttachedJson()
        val target = owner(host)
        val result = performPreviewAction(target, op, ref, value, deltaY, settle, timeoutMs, submit) {
            _beforeActionEvents.tryEmit(Unit)
        }
        if (includeSnapshot && result.optBoolean("ok", false)) attachAutoSnapshot(result, maxElements, target)
        return result
    }

    suspend fun actBatch(
        steps: List<WebPreviewActionStep>, includeSnapshot: Boolean = true, maxElements: Int = 80,
    ): JSONObject {
        if (steps.isEmpty()) return errorJson("steps must contain at least one action.")
        if (steps.size > MAX_BATCH_STEPS) return errorJson("Too many batch steps (${steps.size}); maximum is $MAX_BATCH_STEPS.")
        markAgentActivity()
        val host = ensureHost() ?: return notAttachedJson()
        val target = owner(host)
        val out = runPreviewSteps(steps) { step, settle ->
            performPreviewAction(target, step.action, step.ref, step.value, step.deltaY, settle, step.timeoutMs, step.submit) {
                _beforeActionEvents.tryEmit(Unit)
            }
        }
        if (includeSnapshot) attachAutoSnapshot(out, maxElements, target)
        return out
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

}

private class PreviewHostPin(val session: WebPreviewSession, val host: WebPreviewHost, val isCurrent: () -> Boolean) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PreviewHostPin>
}
