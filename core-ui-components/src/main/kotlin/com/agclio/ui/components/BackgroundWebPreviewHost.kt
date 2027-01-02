package com.agclio.ui.components

import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.widget.FrameLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.agclio.data.webpreview.WebPreviewBridge
import com.agclio.data.webpreview.WebPreviewSession
import com.agclio.data.webpreview.WebPreviewHost
import com.agclio.data.webpreview.WebPreviewScripts
import com.agclio.data.webpreview.WebPreviewTabSummary
import com.agclio.data.webpreview.WebPreviewViewport
import com.agclio.data.webpreview.previewOwnerChanged
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

private const val BACKGROUND_DESKTOP_USER_AGENT =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

private const val OFFSCREEN_IDLE_DETACH_MS = 4_000L

/**
 * Process-scoped background multi-tab [PreviewWebView] host backing [WebPreviewBridge].
 *
 * Keeps up to [WebPreviewSession.MAX_TABS] live Android System WebView tabs hosted inside
 * an invisible offscreen container attached to the Activity window so models can navigate,
 * snapshot, act, and capture screenshots even when no preview UI is open. When the user
 * views the inline chat preview card or opens the fullscreen takeover sheet, the active
 * tab's [PreviewWebView] is reparented seamlessly with zero page reload.
 */
class BackgroundWebPreviewHost(
    context: Context,
    activityContent: ViewGroup,
    private val session: WebPreviewSession = WebPreviewBridge,
    private val profileName: String? = null,
) : WebPreviewHost {
    private val context = MutableContextWrapper(context)
    private var activityContent: ViewGroup? = activityContent
    private val isolatedStorage = profileName != null && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    override val storageIsolated: Boolean? get() = if (profileName == null) null else isolatedStorage

    private class BrowserTab(
        val id: String,
        val webView: PreviewWebView,
        var url: String = "",
        var title: String = "",
        var loading: Boolean = false,
        var canGoBack: Boolean = false,
        var canGoForward: Boolean = false,
        var bridgeRules: Set<String> = emptySet(),
        var probeInjected: Boolean = false,
        var paused: Boolean = false,
        var pendingNavReady: CompletableDeferred<Boolean>? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val offscreenContainer = FrameLayout(this.context).apply {
        visibility = View.INVISIBLE
        isClickable = false
        isFocusable = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    private val tabCounter = AtomicInteger(0)
    private val tabs = mutableListOf<BrowserTab>()
    private var activeTabId: String = ""
    private var viewport: WebPreviewViewport = WebPreviewViewport.MOBILE
    private var inlineSurface: FrameLayout? = null
    private var sheetSurface: FrameLayout? = null
    private var activeOffscreenOps = 0
    private var offscreenAwake = false
    private var offscreenIdleJob: Job? = null
    private var destroyed = false

    /** Preserve the real WebView across Activity recreation; only the rendering surface changes. */
    fun attachActivity(context: Context, content: ViewGroup) {
        if (destroyed || activityContent === content) return
        activityContent?.let(::detachActivity)
        this.context.baseContext = context
        activityContent = content
        reconcileActiveSurface()
    }

    fun detachActivity(content: ViewGroup) {
        if (activityContent !== content) return
        offscreenIdleJob?.cancel()
        offscreenIdleJob = null
        offscreenAwake = false
        inlineSurface = null
        sheetSurface = null
        reconcileActiveSurface()
        content.removeView(offscreenContainer)
        activityContent = null
        context.baseContext = context.applicationContext
    }

    fun bindInlineSurface(surface: FrameLayout) {
        if (destroyed) return
        offscreenIdleJob?.cancel()
        offscreenIdleJob = null
        offscreenAwake = false
        inlineSurface = surface
        reconcileActiveSurface()
    }

    fun unbindInlineSurface(surface: FrameLayout) {
        if (inlineSurface === surface) {
            inlineSurface = null
            if (sheetSurface == null && activeOffscreenOps == 0) offscreenAwake = false
            reconcileActiveSurface()
        }
    }

    fun bindSheetSurface(surface: FrameLayout) {
        if (destroyed) return
        offscreenIdleJob?.cancel()
        offscreenIdleJob = null
        offscreenAwake = false
        sheetSurface = surface
        reconcileActiveSurface()
    }

    fun unbindSheetSurface(surface: FrameLayout) {
        if (sheetSurface === surface) {
            sheetSurface = null
            if (inlineSurface == null && activeOffscreenOps == 0) offscreenAwake = false
            reconcileActiveSurface()
        }
    }

    /** Synchronous bounded-resolution snapshot of the active WebView for Animation A BODY transitions. */
    fun captureQuickTransitionBitmap(): Bitmap? {
        if (destroyed) return null
        val view = activeTab()?.takeUnless { it.webView.rendererGone }?.webView ?: return null
        val width = view.width
        val height = view.height
        if (width <= 0 || height <= 0) return null
        val maxDim = 1080
        val scale = if (width > maxDim || height > maxDim) {
            minOf(maxDim.toFloat() / width, maxDim.toFloat() / height)
        } else {
            1f
        }
        val outW = (width * scale).roundToInt().coerceAtLeast(1)
        val outH = (height * scale).roundToInt().coerceAtLeast(1)
        val bitmap = runCatching { Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return null
        return runCatching {
            val canvas = android.graphics.Canvas(bitmap)
            if (scale < 1f) canvas.scale(scale, scale)
            view.draw(canvas)
            bitmap
        }.getOrElse {
            bitmap.recycle()
            null
        }
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        offscreenIdleJob?.cancel()
        offscreenIdleJob = null
        offscreenAwake = false
        inlineSurface = null
        sheetSurface = null
        tabs.forEach { tab ->
            tab.pendingNavReady?.complete(false)
            tab.pendingNavReady = null
            runCatching {
                tab.webView.releaseCallbacks()
                (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
                tab.webView.stopLoading()
                tab.webView.destroy()
            }
        }
        tabs.clear()
        activityContent?.removeView(offscreenContainer)
        activityContent = null
        context.baseContext = context.applicationContext
        activeTabId = ""
        scope.cancel()
        session.detachHost(this)
    }

    private fun activeTab(): BrowserTab? = tabs.firstOrNull { it.id == activeTabId }

    override suspend fun onActivated() = withContext(Dispatchers.Main) {
        publishState()
    }

    private fun createTabLocked(initialUrl: String?, makeActive: Boolean): BrowserTab {
        val id = "tab-${tabCounter.incrementAndGet()}"
        lateinit var tab: BrowserTab
        val webView = PreviewWebView(context, profileName).apply {
            settings.loadWithOverviewMode = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.builtInZoomControls = true
            if (viewport == WebPreviewViewport.DESKTOP) {
                settings.userAgentString = BACKGROUND_DESKTOP_USER_AGENT
            }
            if (isolatedStorage) WebViewCompat.getProfile(this).cookieManager.setAcceptCookie(true)
            else CookieManager.getInstance().setAcceptCookie(true)
            onNavigationStarted = { url ->
                tab.url = url
                tab.loading = true
                tab.probeInjected = false
                tab.canGoBack = canGoBack()
                tab.canGoForward = canGoForward()
                registerBridgeListenerIfNeeded(tab, url)
                if (tab.id == activeTabId && session.isActiveHost(this@BackgroundWebPreviewHost)) {
                    session.onPageStarted()
                }
                publishState()
            }
            onNavigationFinished = finish@{ url ->
                if (this.url != url) return@finish
                tab.url = url
                tab.title = title.orEmpty()
                tab.loading = false
                tab.canGoBack = canGoBack()
                tab.canGoForward = canGoForward()
                registerBridgeListenerIfNeeded(tab, url)
                injectProbe(tab)
                tab.pendingNavReady?.complete(true)
                tab.pendingNavReady = null
                publishState()
            }
            onPageVisible = {
                tab.title = title.orEmpty()
                injectProbe(tab)
                publishState()
            }
            onLoadFailure = {
                tab.loading = false
                tab.pendingNavReady?.complete(false)
                tab.pendingNavReady = null
                publishState()
            }
            onRendererExit = {
                tab.loading = false
                tab.probeInjected = false
                tab.pendingNavReady?.complete(false)
                tab.pendingNavReady = null
                publishState()
            }
        }
        tab = BrowserTab(
            id = id,
            webView = webView,
            url = initialUrl.orEmpty(),
        )
        tabs.add(tab)
        if (makeActive || activeTabId.isBlank()) {
            activeTabId = id
        }
        reconcileActiveSurface()
        if (!initialUrl.isNullOrBlank()) {
            registerBridgeListenerIfNeeded(tab, initialUrl)
            webView.openPreviewUrl(initialUrl)
        }
        publishState()
        return tab
    }

    private fun registerBridgeListenerIfNeeded(tab: BrowserTab, targetUrl: String) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        val rules = session.allowedOriginRulesFor(targetUrl)
        if (rules.isEmpty() || rules == tab.bridgeRules) return
        runCatching {
            WebViewCompat.removeWebMessageListener(tab.webView, WebPreviewScripts.BRIDGE_OBJECT_NAME)
        }
        runCatching {
            WebViewCompat.addWebMessageListener(
                tab.webView,
                WebPreviewScripts.BRIDGE_OBJECT_NAME,
                rules,
            ) { view, message, sourceOrigin, isMainFrame, _ ->
                if (!session.isActiveHost(this) || tab.id != activeTabId || view !== tab.webView || !isMainFrame) return@addWebMessageListener
                val originStr = sourceOrigin.toString().trimEnd('/')
                if (originStr !in rules) return@addWebMessageListener
                val raw = message.data ?: return@addWebMessageListener
                val epoch = session.currentDocumentEpoch()
                scope.launch(Dispatchers.Default) {
                    session.handleBridgeMessage(raw, epoch)
                }
            }
            tab.bridgeRules = rules
        }
    }

    private fun injectProbe(tab: BrowserTab) {
        val view = tab.webView
        if (destroyed || view.rendererGone) return
        val mode = viewport.name.lowercase()
        view.evaluateJavascript(
            "${WebPreviewScripts.PROBE_JS};window.__agclioPreview?.setViewportMode('$mode');",
            null,
        )
        tab.probeInjected = true
    }

    private suspend fun ensureProbeReady(tab: BrowserTab) {
        val view = tab.webView
        if (destroyed || view.rendererGone) return
        if (tab.probeInjected) return
        val mode = viewport.name.lowercase()
        withTimeoutOrNull(3_000L) {
            suspendCancellableCoroutine<Unit> { cont ->
                view.evaluateJavascript(
                    "${WebPreviewScripts.PROBE_JS};window.__agclioPreview?.setViewportMode('$mode');'ok';",
                ) {
                    tab.probeInjected = true
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }
    }

    private fun offscreenSizePx(): Pair<Int, Int> {
        val density = context.resources.displayMetrics.density
        return when (viewport) {
            WebPreviewViewport.DESKTOP -> 1280 to 800
            WebPreviewViewport.TABLET -> 768 to 1024
            WebPreviewViewport.MOBILE -> (390 * density).roundToInt().coerceAtMost(1080) to
                (844 * density).roundToInt().coerceAtMost(2340)
        }
    }

    private fun syncOffscreenBounds() {
        val (width, height) = offscreenSizePx()
        offscreenContainer.translationY = -height.toFloat()
        if (offscreenContainer.parent == null) {
            // Keep background rendering outside the Compose input tree.
            activityContent?.addView(offscreenContainer, 0, ViewGroup.LayoutParams(width, height))
        } else {
            val lp = offscreenContainer.layoutParams
            if (lp == null || lp.width != width || lp.height != height) {
                offscreenContainer.layoutParams = ViewGroup.LayoutParams(width, height)
            }
        }
    }

    private suspend fun <T> withOffscreenLease(
        keepAliveMs: Long = OFFSCREEN_IDLE_DETACH_MS,
        block: suspend () -> T,
    ): T {
        withContext(Dispatchers.Main.immediate) {
            if (!destroyed) {
                offscreenIdleJob?.cancel()
                offscreenIdleJob = null
                activeOffscreenOps += 1
                if (sheetSurface == null && inlineSurface == null && !offscreenAwake) {
                    offscreenAwake = true
                    reconcileActiveSurface()
                }
            }
        }
        return try {
            block()
        } finally {
            withContext(Dispatchers.Main.immediate) {
                activeOffscreenOps = (activeOffscreenOps - 1).coerceAtLeast(0)
                scheduleOffscreenIdleDetachIfNeeded(keepAliveMs)
            }
        }
    }

    private fun scheduleOffscreenIdleDetachIfNeeded(delayMs: Long = OFFSCREEN_IDLE_DETACH_MS) {
        if (destroyed) return
        if (sheetSurface != null || inlineSurface != null || activeOffscreenOps > 0) {
            offscreenIdleJob?.cancel()
            offscreenIdleJob = null
            return
        }
        if (!offscreenAwake) return
        offscreenIdleJob?.cancel()
        offscreenIdleJob = scope.launch {
            delay(delayMs)
            if (!destroyed && sheetSurface == null && inlineSurface == null && activeOffscreenOps == 0) {
                offscreenAwake = false
                reconcileActiveSurface()
            }
        }
    }

    private suspend fun awaitAttachedLayout(view: View): Boolean {
        if (view.isAttachedToWindow && view.width > 0 && view.height > 0) return true
        offscreenContainer.requestLayout()
        view.requestLayout()
        return withTimeoutOrNull(350L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                if (view.isAttachedToWindow && view.width > 0 && view.height > 0) {
                    cont.resume(true)
                    return@suspendCancellableCoroutine
                }
                val listener = object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(
                        v: View, left: Int, top: Int, right: Int, bottom: Int,
                        oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
                    ) {
                        if (v.isAttachedToWindow && v.width > 0 && v.height > 0) {
                            v.removeOnLayoutChangeListener(this)
                            if (cont.isActive) cont.resume(true)
                        }
                    }
                }
                view.addOnLayoutChangeListener(listener)
                cont.invokeOnCancellation { view.removeOnLayoutChangeListener(listener) }
            }
        } ?: (view.isAttachedToWindow && view.width > 0 && view.height > 0)
    }

    private fun reconcileActiveSurface() {
        if (destroyed) return
        if (tabs.isEmpty()) {
            offscreenIdleJob?.cancel()
            offscreenIdleJob = null
            offscreenAwake = false
            (offscreenContainer.parent as? ViewGroup)?.removeView(offscreenContainer)
            return
        }
        val visibleSurface = sheetSurface ?: inlineSurface
        val activeTarget: FrameLayout? = visibleSurface ?: if (offscreenAwake) offscreenContainer else null
        if (activeTarget === offscreenContainer) {
            syncOffscreenBounds()
        } else if (offscreenContainer.parent != null) {
            (offscreenContainer.parent as? ViewGroup)?.removeView(offscreenContainer)
        }
        tabs.forEach { tab ->
            val view = tab.webView
            if (view.rendererGone) return@forEach
            // Only keep the selected WebView attached and resumed while visibly presented
            // or actively servicing an offscreen automation lease; detach and pause when idle
            // so background Chromium compositing never competes with the Activity window.
            val selected = tab.id == activeTabId
            val target = if (selected) activeTarget else null
            val shouldPause = target == null
            if (tab.paused != shouldPause) {
                if (shouldPause) view.onPause() else view.onResume()
                tab.paused = shouldPause
            }
            val currentParent = view.parent as? ViewGroup
            if (target == null) {
                currentParent?.removeView(view)
            } else if (currentParent !== target) {
                currentParent?.removeView(view)
                target.addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
        }
    }

    private fun publishState() {
        if (destroyed || !session.isActiveHost(this)) return
        val active = tabs.firstOrNull { it.id == activeTabId }
        val summaries = tabs.map { tab ->
            WebPreviewTabSummary(
                id = tab.id,
                url = tab.url,
                title = tab.title,
                loading = tab.loading,
                active = tab.id == activeTabId,
            )
        }
        session.publishHostState(
            tabs = summaries,
            activeTabId = activeTabId,
            attached = !destroyed,
            url = active?.url,
            title = active?.title,
            loading = active?.loading ?: false,
            canGoBack = active?.canGoBack ?: false,
            canGoForward = active?.canGoForward ?: false,
        )
    }

    private fun tabsJson(): JSONArray = JSONArray().apply {
        tabs.forEach { tab ->
            put(JSONObject().apply {
                put("id", tab.id)
                put("url", tab.url)
                put("title", tab.title)
                put("loading", tab.loading)
                put("active", tab.id == activeTabId)
            })
        }
    }

    override suspend fun navigate(url: String): JSONObject = withOffscreenLease {
        val (tab, ready) = withContext(Dispatchers.Main) {
            if (destroyed) return@withContext null to null
            val active = activeTab() ?: if (tabs.isEmpty()) createTabLocked(null, true) else return@withContext null to null
            if (active.webView.rendererGone) return@withContext null to null
            registerBridgeListenerIfNeeded(active, url)
            active.pendingNavReady?.complete(false)
            val deferred = CompletableDeferred<Boolean>()
            active.pendingNavReady = deferred
            active.url = url
            active.loading = true
            active.probeInjected = false
            active.webView.openPreviewUrl(url)
            publishState()
            active to deferred
        }
        if (tab == null || ready == null) return@withOffscreenLease hostError("Browser host or active renderer is no longer available").put("loaded", false)
        val loaded = withTimeoutOrNull(8_000L) { ready.await() } ?: false
        withContext(Dispatchers.Main) {
            if (tab.pendingNavReady === ready) tab.pendingNavReady = null
            if (destroyed || !session.isActiveHost(this@BackgroundWebPreviewHost) || activeTab() !== tab)
                return@withContext previewOwnerChanged().put("loaded", false)
            if (!loaded || tab.webView.rendererGone)
                return@withContext hostError("Page did not finish loading").put("loaded", false).put("tabId", tab.id)
            publishState()
            JSONObject()
                .put("ok", true)
                .put("url", tab.url.ifBlank { url })
                .put("title", tab.title)
                .put("tabId", tab.id)
                .put("loaded", loaded)
        }
    }

    override suspend fun reload(): JSONObject = reload { true }

    override suspend fun reload(isCurrent: () -> Boolean): JSONObject = withOffscreenLease {
        withContext(Dispatchers.Main) {
        if (!isCurrent()) return@withContext previewOwnerChanged()
        if (destroyed) return@withContext hostError("Browser host is no longer active")
        val tab = activeTab()?.takeUnless { it.webView.rendererGone } ?: return@withContext hostError("No active browser page")
        if (tab.webView.reloadPreview()) {
            JSONObject().put("ok", true).put("op", "reload").put("tabId", tab.id)
        } else {
            hostError("No page loaded to reload")
        }
    }
    }

    override suspend fun goBack(): JSONObject = withOffscreenLease {
        withContext(Dispatchers.Main) {
        if (destroyed) return@withContext hostError("Browser host is no longer active")
        val tab = activeTab()?.takeUnless { it.webView.rendererGone } ?: return@withContext hostError("No active browser page")
        if (tab.webView.canGoBack()) {
            tab.webView.goBack()
            JSONObject().put("ok", true).put("op", "back").put("tabId", tab.id)
        } else hostError("No previous page in tab history")
    }
    }

    override suspend fun goForward(): JSONObject = withOffscreenLease {
        withContext(Dispatchers.Main) {
        if (destroyed) return@withContext hostError("Browser host is no longer active")
        val tab = activeTab()?.takeUnless { it.webView.rendererGone } ?: return@withContext hostError("No active browser page")
        if (tab.webView.canGoForward()) {
            tab.webView.goForward()
            JSONObject().put("ok", true).put("op", "forward").put("tabId", tab.id)
        } else hostError("No forward page in tab history")
    }
    }

    override suspend fun setViewport(viewport: WebPreviewViewport): JSONObject =
        applyViewport(viewport, reload = true)

    override suspend fun applyViewport(viewport: WebPreviewViewport, reload: Boolean): JSONObject = withOffscreenLease {
        withContext(Dispatchers.Main) {
        if (destroyed) return@withContext hostError("Browser host is no longer active")
        this@BackgroundWebPreviewHost.viewport = viewport
        val desktop = viewport == WebPreviewViewport.DESKTOP
        val mode = viewport.name.lowercase()
        if (offscreenContainer.parent != null) syncOffscreenBounds()
        tabs.forEach { tab ->
            tab.webView.settings.userAgentString = if (desktop) BACKGROUND_DESKTOP_USER_AGENT else null
            tab.webView.evaluateJavascript("window.__agclioPreview?.setViewportMode('$mode');", null)
        }
        if (reload) {
            val active = tabs.firstOrNull { it.id == activeTabId }
            if (active != null && !active.webView.url.isNullOrBlank()) {
                active.webView.reloadPreview()
            }
        }
        JSONObject().put("ok", true).put("viewport", mode)
    }
    }

    override suspend fun evaluateJson(script: String): JSONObject = evaluateJson(script) { true }

    override suspend fun evaluateJson(script: String, isCurrent: () -> Boolean): JSONObject = withOffscreenLease {
        withContext(Dispatchers.Main) {
        if (!isCurrent()) return@withContext previewOwnerChanged()
        if (destroyed) return@withContext hostError("Browser host is no longer active")
        val tab = activeTab()?.takeUnless { it.webView.rendererGone } ?: return@withContext hostError("No active browser page")
        if (tab.webView.rendererGone) return@withContext hostError("Browser renderer exited")
        if (script.contains("__agclioPreview") && !tab.probeInjected) {
            ensureProbeReady(tab)
        }
        if (!isCurrent() || activeTab() !== tab || destroyed || tab.webView.rendererGone) return@withContext previewOwnerChanged()
        val raw = withTimeoutOrNull(8_000L) {
            suspendCancellableCoroutine<String?> { cont ->
                tab.webView.evaluateJavascript(script) { value ->
                    if (cont.isActive) cont.resume(value)
                }
            }
        }
        if (!isCurrent() || activeTab() !== tab || destroyed) return@withContext previewOwnerChanged()
        if (raw == null) hostError("JavaScript evaluation timed out") else parseEvalJson(raw)
    }
    }

    override suspend fun captureScreenshot(savePath: String?): JSONObject = withOffscreenLease {
        withContext(Dispatchers.Main) {
        if (destroyed) return@withContext hostError("Browser host is no longer active")
        val tab = activeTab()?.takeUnless { it.webView.rendererGone } ?: return@withContext hostError("No active browser page")
        val view = tab.webView
        if (!awaitAttachedLayout(view)) {
            return@withContext hostError("Browser viewport is not ready for screenshot")
        }
        val bitmap = capturePreviewBitmap(view) ?: return@withContext hostError("Screenshot capture failed")
        try {
            val outFile = withContext(Dispatchers.IO) {
                val file = if (!savePath.isNullOrBlank()) {
                    File(savePath).also { it.parentFile?.mkdirs() }
                } else {
                    val dir = File(context.cacheDir, "web-preview").apply { mkdirs() }
                    File(dir, "browser-${UUID.randomUUID()}.png")
                }
                check(file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 92, it) })
                file
            }
            JSONObject()
                .put("ok", true)
                .put("path", outFile.absolutePath)
                .put("width", bitmap.width)
                .put("height", bitmap.height)
                .put("tabId", tab.id)
        } finally {
            bitmap.recycle()
        }
        }
    }

    override suspend fun listTabs(): JSONObject = withContext(Dispatchers.Main) {
        if (destroyed) return@withContext hostError("Browser host is no longer active")
        JSONObject()
            .put("ok", true)
            .put("activeTabId", activeTabId)
            .put("maxTabs", WebPreviewSession.MAX_TABS)
            .put("tabs", tabsJson())
    }

    override suspend fun newTab(url: String?): JSONObject = withOffscreenLease {
        withContext(Dispatchers.Main) {
        if (destroyed) return@withContext hostError("Browser host is no longer active")
        if (tabs.size >= WebPreviewSession.MAX_TABS) {
            return@withContext hostError("Maximum of ${WebPreviewSession.MAX_TABS} open tabs reached. Close an existing tab first.")
        }
        val created = createTabLocked(initialUrl = url, makeActive = true)
        JSONObject()
            .put("ok", true)
            .put("tabId", created.id)
            .put("activeTabId", activeTabId)
            .put("url", created.url)
            .put("tabs", tabsJson())
    }
    }

    override suspend fun selectTab(tabId: String): JSONObject = withOffscreenLease {
        withContext(Dispatchers.Main) {
        if (destroyed) return@withContext hostError("Browser host is no longer active")
        val target = tabs.firstOrNull { it.id == tabId }
            ?: return@withContext hostError("Tab '$tabId' not found")
        if (target.webView.rendererGone) return@withContext hostError("Browser renderer exited")
        activeTabId = target.id
        reconcileActiveSurface()
        publishState()
        JSONObject()
            .put("ok", true)
            .put("activeTabId", activeTabId)
            .put("url", target.url)
            .put("title", target.title)
            .put("tabs", tabsJson())
    }
    }

    override suspend fun closeTab(tabId: String): JSONObject = withContext(Dispatchers.Main) {
        if (destroyed) return@withContext hostError("Browser host is no longer active")
        val idx = tabs.indexOfFirst { it.id == tabId }
        if (idx < 0) return@withContext hostError("Tab '$tabId' not found")
        val removed = tabs.removeAt(idx)
        removed.pendingNavReady?.complete(false)
        removed.pendingNavReady = null
        runCatching {
            removed.webView.releaseCallbacks()
            (removed.webView.parent as? ViewGroup)?.removeView(removed.webView)
            removed.webView.stopLoading()
            removed.webView.destroy()
        }
        if (activeTabId == tabId) {
            activeTabId = tabs.getOrNull((idx - 1).coerceAtLeast(0))?.id.orEmpty()
        }
        reconcileActiveSurface()
        publishState()
        JSONObject()
            .put("ok", true)
            .put("closedTabId", tabId)
            .put("activeTabId", activeTabId)
            .put("tabs", tabsJson())
    }

    private fun parseEvalJson(raw: String): JSONObject {
        if (raw == "null" || raw.isBlank()) return hostError("Empty JS result")
        val unwrapped = runCatching {
            if (raw.startsWith("\"") && raw.endsWith("\"")) JSONObject("{\"v\":$raw}").getString("v") else raw
        }.getOrDefault(raw)
        return runCatching { JSONObject(unwrapped) }.getOrElse {
            JSONObject().put("ok", true).put("value", unwrapped)
        }
    }

    private fun hostError(message: String): JSONObject =
        JSONObject().put("ok", false).put("error", message)
}

/** Process-wide holder for the active [BackgroundWebPreviewHost] bound to the current Activity. */
object BackgroundWebPreviewHostRegistry {
    @Volatile
    var current: BackgroundWebPreviewHost? = null
        private set

    fun attach(host: BackgroundWebPreviewHost) {
        current = host
        WebPreviewBridge.registerBackgroundHostProvider { current }
    }

    fun detach(host: BackgroundWebPreviewHost) {
        if (current === host) {
            current = null
            WebPreviewBridge.registerBackgroundHostProvider(null)
        }
    }
}
