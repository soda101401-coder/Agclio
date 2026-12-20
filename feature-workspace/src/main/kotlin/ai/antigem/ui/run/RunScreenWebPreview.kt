package ai.antigem.ui.run

import ai.antigem.core.resources.R
import ai.antigem.data.run.RunEntry
import ai.antigem.data.run.RunManager
import ai.antigem.data.run.RunStatus
import ai.antigem.data.webpreview.PickedElementInfo
import ai.antigem.data.webpreview.ViteErrorOverlayInfo
import ai.antigem.data.webpreview.WebPreviewBridge
import ai.antigem.data.webpreview.WebPreviewHost
import ai.antigem.data.webpreview.WebPreviewScripts
import ai.antigem.data.webpreview.WebPreviewViewport
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_RENDERER_RECOVERIES = 3

@Composable
internal fun WebPreviewPanel(
    runs: List<RunEntry>,
    isVisible: Boolean,
    onSendToChat: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val state by WebPreviewBridge.state.collectAsState()

    var addressInput by remember { mutableStateOf(state.url) }
    var activeWebView by remember { mutableStateOf<WebView?>(null) }
    var renderGeneration by remember { mutableIntStateOf(0) }
    var crashCount by remember { mutableIntStateOf(0) }
    var pendingRecovery by remember { mutableStateOf(false) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var bridgeOrigins by remember { mutableStateOf<Set<String>>(emptySet()) }
    var detectedUrls by remember { mutableStateOf<List<String>>(emptyList()) }

    LaunchedEffect(state.url) {
        if (state.url.isNotBlank() && state.url != addressInput) {
            addressInput = state.url
        }
    }

    // Periodically scan running dev servers for localhost URLs while visible
    LaunchedEffect(isVisible, runs) {
        while (isVisible) {
            val urls = LinkedHashSet<String>()
            runs.filter { it.status == RunStatus.RUNNING }.forEach { run ->
                urls.addAll(WebPreviewBridge.extractDevUrls(RunManager.recentOutput(run.id, 60)))
            }
            detectedUrls = urls.toList()
            delay(1500)
        }
    }

    fun registerBridgeListener(wv: WebView, targetUrl: String) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        val rules = WebPreviewBridge.allowedOriginRulesFor(targetUrl)
        if (rules.isEmpty() || rules == bridgeOrigins) return
        runCatching { WebViewCompat.removeWebMessageListener(wv, WebPreviewScripts.BRIDGE_OBJECT_NAME) }
        runCatching {
            WebViewCompat.addWebMessageListener(
                wv,
                WebPreviewScripts.BRIDGE_OBJECT_NAME,
                rules,
            ) { view, message, sourceOrigin, isMainFrame, _ ->
                if (view !== activeWebView || !isMainFrame) return@addWebMessageListener
                val originStr = sourceOrigin.toString().trimEnd('/')
                if (originStr !in rules) return@addWebMessageListener
                val raw = message.data ?: return@addWebMessageListener
                scope.launch(Dispatchers.Default) {
                    WebPreviewBridge.handleBridgeMessage(raw)
                }
            }
            bridgeOrigins = rules
        }
    }

    fun applyViewport(wv: WebView, viewport: WebPreviewViewport, reload: Boolean) {
        val desktop = viewport == WebPreviewViewport.DESKTOP
        wv.settings.userAgentString = if (desktop) DESKTOP_USER_AGENT else null
        val mode = viewport.name.lowercase()
        wv.evaluateJavascript("window.__agclioPreview?.setViewportMode('$mode');", null)
        if (reload && !wv.url.isNullOrBlank()) wv.reload()
    }

    fun restorePreviewIfStopped(): Boolean {
        if (crashCount <= MAX_RENDERER_RECOVERIES) return false
        crashCount = 0
        pendingRecovery = false
        renderGeneration++
        return true
    }

    fun loadTarget(raw: String) {
        val normalized = WebPreviewBridge.normalizeUrl(raw)
        if (normalized.isBlank()) return
        addressInput = normalized
        WebPreviewBridge.updateState {
            it.copy(
                url = normalized,
                consoleErrors = 0,
                networkErrors = 0,
                pinnedElements = emptyList(),
                viteOverlay = null,
                pickerActive = false,
            )
        }
        if (restorePreviewIfStopped()) return
        val wv = activeWebView ?: return
        registerBridgeListener(wv, normalized)
        wv.loadUrl(normalized)
    }

    fun clearSelectionPins() {
        WebPreviewBridge.clearPins()
        activeWebView?.evaluateJavascript("window.__agclioPreview?.setPicker(false);window.__agclioPreview?.clearPins();", null)
    }

    // Attach host delegate so /web-preview MCP tools can drive this live WebView
    val host = remember(context) {
        object : WebPreviewHost {
            override suspend fun navigate(url: String): JSONObject = withContext(Dispatchers.Main) {
                val wv = activeWebView ?: return@withContext JSONObject().put("ok", false).put("error", "WebView not ready")
                loadTarget(url)
                JSONObject().put("ok", true).put("url", url)
            }

            override suspend fun setViewport(viewport: WebPreviewViewport): JSONObject = withContext(Dispatchers.Main) {
                val wv = activeWebView ?: return@withContext JSONObject().put("ok", false).put("error", "WebView not ready")
                applyViewport(wv, viewport, reload = false)
                JSONObject().put("ok", true).put("viewport", viewport.name.lowercase())
            }

            override suspend fun evaluateJson(script: String): JSONObject = withContext(Dispatchers.Main) {
                val wv = activeWebView ?: return@withContext JSONObject().put("ok", false).put("error", "WebView not ready")
                val raw = withTimeoutOrNull(8_000L) {
                    suspendCancellableCoroutine<String?> { cont ->
                        wv.evaluateJavascript(script) { value ->
                            if (cont.isActive) cont.resume(value)
                        }
                    }
                } ?: return@withContext JSONObject().put("ok", false).put("error", "JavaScript evaluation timed out")
                parseWebViewEvalJson(raw)
            }

            override suspend fun captureScreenshot(savePath: String?): JSONObject = withContext(Dispatchers.Main) {
                val wv = activeWebView ?: return@withContext JSONObject().put("ok", false).put("error", "WebView not ready")
                if (!wv.isAttachedToWindow || wv.width <= 0 || wv.height <= 0) {
                    return@withContext JSONObject().put("ok", false).put("error", "WebView is not currently visible")
                }
                val bitmap = captureWebViewBitmap(wv, context)
                    ?: return@withContext JSONObject().put("ok", false).put("error", "Screenshot capture failed")
                val outFile = withContext(Dispatchers.IO) {
                    val file = if (!savePath.isNullOrBlank()) {
                        File(savePath).also { it.parentFile?.mkdirs() }
                    } else {
                        val dir = File(context.cacheDir, "web-preview").apply { mkdirs() }
                        File(dir, "preview-${System.currentTimeMillis()}.png")
                    }
                    FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 92, it) }
                    file
                }
                val w = bitmap.width
                val h = bitmap.height
                bitmap.recycle()
                JSONObject().apply {
                    put("ok", true)
                    put("path", outFile.absolutePath)
                    put("width", w)
                    put("height", h)
                }
            }
        }
    }

    DisposableEffect(host) {
        WebPreviewBridge.attachHost(host)
        onDispose { WebPreviewBridge.detachHost(host) }
    }

    DisposableEffect(lifecycleOwner, activeWebView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> activeWebView?.onPause()
                Lifecycle.Event.ON_RESUME -> {
                    if (pendingRecovery && crashCount <= MAX_RENDERER_RECOVERIES) {
                        pendingRecovery = false
                        renderGeneration++
                    } else {
                        activeWebView?.onResume()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        // Compact borderless URL pill + nav controls
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(dsGroupedCardColor())
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            DsIconButton(
                icon = DsRoundedIcons.Back,
                label = stringResource(R.string.agent_approval_panel_back),
                enabled = canGoBack,
                onClick = { activeWebView?.goBack() },
                modifier = Modifier.size(32.dp),
                iconSize = 16.dp,
            )
            DsIconButton(
                icon = DsRoundedIcons.Refresh,
                label = stringResource(R.string.run_preview_reload),
                onClick = {
                    if (!restorePreviewIfStopped()) {
                        val wv = activeWebView
                        if (wv != null && !wv.url.isNullOrBlank()) wv.reload()
                        else if (addressInput.isNotBlank()) loadTarget(addressInput)
                    }
                },
                modifier = Modifier.size(32.dp),
                iconSize = 16.dp,
            )
            val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(34.dp)
                    .clip(pillShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (addressInput.isBlank()) {
                    Text(
                        text = stringResource(R.string.run_preview_url_placeholder),
                        fontSize = 12.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = addressInput,
                    onValueChange = { addressInput = it },
                    singleLine = true,
                    textStyle = TextStyle(
                        fontSize = 12.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { loadTarget(addressInput) }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            DsIconButton(
                icon = DsRoundedIcons.External,
                label = stringResource(R.string.run_preview_open_external),
                enabled = state.url.isNotBlank(),
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(state.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }.onFailure {
                        AppToastHelper.showToast(it.message ?: "Failed to open browser", ChatToastType.ERROR)
                    }
                },
                modifier = Modifier.size(32.dp),
                iconSize = 16.dp,
            )
        }

        // Developer action strip: viewport cycle, multi-element picker, Eruda, errors, detected ports
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val vpLabel = when (state.viewport) {
                WebPreviewViewport.MOBILE -> stringResource(R.string.run_preview_mobile)
                WebPreviewViewport.TABLET -> stringResource(R.string.run_preview_tablet)
                WebPreviewViewport.DESKTOP -> stringResource(R.string.run_preview_desktop)
            }
            PreviewActionChip(
                icon = if (state.viewport == WebPreviewViewport.DESKTOP) DsRoundedIcons.Monitor else DsRoundedIcons.Device,
                label = vpLabel,
                selected = state.viewport != WebPreviewViewport.MOBILE,
                onClick = {
                    val next = when (state.viewport) {
                        WebPreviewViewport.MOBILE -> WebPreviewViewport.TABLET
                        WebPreviewViewport.TABLET -> WebPreviewViewport.DESKTOP
                        WebPreviewViewport.DESKTOP -> WebPreviewViewport.MOBILE
                    }
                    WebPreviewBridge.updateState { it.copy(viewport = next) }
                    activeWebView?.let { applyViewport(it, next, reload = true) }
                },
            )
            PreviewActionChip(
                icon = DsRoundedIcons.Touch,
                label = stringResource(R.string.run_preview_pick_element),
                selected = state.pickerActive,
                onClick = {
                    val next = !state.pickerActive
                    WebPreviewBridge.updateState { it.copy(pickerActive = next) }
                    activeWebView?.evaluateJavascript("window.__agclioPreview?.setPicker($next);", null)
                },
            )
            PreviewActionChip(
                icon = DsRoundedIcons.Bug,
                label = stringResource(R.string.run_preview_devtools),
                selected = state.erudaEnabled,
                onClick = {
                    val next = !state.erudaEnabled
                    WebPreviewBridge.updateState { it.copy(erudaEnabled = next) }
                    activeWebView?.evaluateJavascript("window.__agclioPreview?.toggleEruda($next);", null)
                },
            )
            val totalErrs = state.consoleErrors + state.networkErrors
            if (totalErrs > 0) {
                PreviewActionChip(
                    icon = DsRoundedIcons.Send,
                    label = stringResource(R.string.run_preview_send_errors, totalErrs),
                    selected = false,
                    danger = true,
                    onClick = {
                        scope.launch {
                            val res = WebPreviewBridge.getConsole(level = "error", limit = 25)
                            val logs = res.optJSONArray("logs") ?: JSONArray()
                            val net = WebPreviewBridge.getNetwork(failedOnly = true, limit = 15).optJSONArray("requests") ?: JSONArray()
                            val text = buildString {
                                if (logs.length() > 0) appendLine(WebPreviewBridge.formatConsoleForChat(logs, state.url))
                                if (net.length() > 0) {
                                    appendLine("Failed network requests (${state.url}):")
                                    for (i in 0 until net.length()) {
                                        val r = net.optJSONObject(i) ?: continue
                                        appendLine("- ${r.optString("method")} ${r.optString("url")} -> ${r.optInt("status")} (${r.optInt("ms")}ms)")
                                    }
                                }
                            }.trim()
                            if (text.isNotBlank()) onSendToChat(text)
                        }
                    },
                )
            }
            detectedUrls.forEach { devUrl ->
                val shortLabel = devUrl.removePrefix("http://").removePrefix("https://").trimEnd('/')
                PreviewActionChip(
                    icon = DsRoundedIcons.Globe,
                    label = shortLabel,
                    selected = state.url.trimEnd('/') == devUrl.trimEnd('/'),
                    onClick = { loadTarget(devUrl) },
                )
            }
        }

        // Auto Vite build/runtime error overlay banner with 1-tap "Fix in chat"
        DsExpandableContent(expanded = state.viteOverlay != null) {
            state.viteOverlay?.let { ov ->
                ViteOverlayBanner(
                    overlay = ov,
                    onFix = {
                        onSendToChat(ov.toChatPrompt())
                        WebPreviewBridge.dismissViteOverlay()
                    },
                    onDismiss = { WebPreviewBridge.dismissViteOverlay() },
                )
            }
        }

        // Multi-element Pin Queue banner with 1-tap batched send to chat
        DsExpandableContent(expanded = state.pinnedElements.isNotEmpty()) {
            if (state.pinnedElements.isNotEmpty()) {
                PinnedElementsBanner(
                    pins = state.pinnedElements,
                    onSend = {
                        val prompt = WebPreviewBridge.formatPickedListForChat(state.pinnedElements)
                        if (prompt.isNotBlank()) onSendToChat(prompt)
                        clearSelectionPins()
                    },
                    onDismiss = { clearSelectionPins() },
                )
            }
        }

        // Main preview surface
        if (state.url.isBlank()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                DsEmptyState(
                    icon = DsRoundedIcons.Globe,
                    title = stringResource(R.string.run_preview_empty_title),
                    subtitle = stringResource(R.string.run_preview_empty_body),
                    actionLabel = detectedUrls.firstOrNull()?.let {
                        stringResource(R.string.run_preview_open_detected, it.removePrefix("http://").trimEnd('/'))
                    },
                    onAction = detectedUrls.firstOrNull()?.let { url -> { loadTarget(url) } },
                )
            }
        } else if (crashCount > MAX_RENDERER_RECOVERIES) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                DsEmptyState(
                    icon = DsRoundedIcons.Globe,
                    title = stringResource(R.string.run_preview_stopped_title),
                    subtitle = stringResource(R.string.run_preview_stopped_body),
                    actionLabel = stringResource(R.string.run_preview_reload),
                    onAction = { restorePreviewIfStopped() },
                )
            }
        } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                key(renderGeneration) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            ai.antigem.ui.components.ChatWebViewCache.ensureWholeDocumentDrawEnabled()
                            createDevPreviewWebView(
                                context = ctx,
                                initialUrl = state.url,
                                isDesktop = state.viewport == WebPreviewViewport.DESKTOP,
                                onAttach = { wv ->
                                    activeWebView = wv
                                    registerBridgeListener(wv, state.url)
                                },
                                onPageChanged = { url, title, loading, back, forward ->
                                    canGoBack = back
                                    canGoForward = forward
                                    if (loading) WebPreviewBridge.onPageStarted()
                                    WebPreviewBridge.updateState {
                                        it.copy(
                                            url = url.ifBlank { it.url },
                                            title = title,
                                            loading = loading,
                                        )
                                    }
                                    if (url.isNotBlank()) addressInput = url
                                },
                                onPageReady = { wv ->
                                    wv.evaluateJavascript(WebPreviewScripts.PROBE_JS, null)
                                    val vp = WebPreviewBridge.state.value.viewport
                                    if (vp != WebPreviewViewport.MOBILE) {
                                        wv.evaluateJavascript("window.__agclioPreview?.setViewportMode('${vp.name.lowercase()}');", null)
                                    }
                                    if (WebPreviewBridge.state.value.erudaEnabled) {
                                        wv.evaluateJavascript("window.__agclioPreview?.toggleEruda(true);", null)
                                    }
                                },
                                onRendererGone = { wv ->
                                    if (activeWebView === wv) activeWebView = null
                                    bridgeOrigins = emptySet()
                                    (wv.parent as? ViewGroup)?.removeView(wv)
                                    runCatching { wv.destroy() }
                                    crashCount++
                                    if (crashCount <= MAX_RENDERER_RECOVERIES) {
                                        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                            renderGeneration++
                                        } else {
                                            pendingRecovery = true
                                        }
                                    }
                                },
                            )
                        },
                        onRelease = { wv ->
                            if (activeWebView === wv) activeWebView = null
                            bridgeOrigins = emptySet()
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            runCatching {
                                wv.stopLoading()
                                wv.loadUrl("about:blank")
                                wv.destroy()
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun PreviewActionChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    selected: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(AgclioDesign.radii.pill)
    val bg = when {
        danger -> AppColors.current.danger.copy(alpha = 0.14f)
        selected -> dsSoftSelectedFill()
        else -> dsGroupedCardColor()
    }
    val fg = when {
        danger -> AppColors.current.danger
        selected -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val borderColor = when {
        danger -> AppColors.current.danger.copy(alpha = 0.35f)
        selected -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    }
    Row(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(AgclioDesign.borders.hairline, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = fg, maxLines = 1)
    }
}

@Composable
private fun ViteOverlayBanner(
    overlay: ViteErrorOverlayInfo,
    onFix: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(AppColors.current.danger.copy(alpha = 0.12f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = overlay.file.ifBlank { overlay.plugin.ifBlank { "Vite Error" } },
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = AppColors.current.danger,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = overlay.message,
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        PreviewActionChip(
            icon = DsRoundedIcons.Send,
            label = stringResource(R.string.run_preview_fix_error),
            selected = false,
            danger = true,
            onClick = onFix,
        )
        DsIconButton(
            icon = DsRoundedIcons.Close,
            label = stringResource(R.string.accounts_ui_close),
            onClick = onDismiss,
            modifier = Modifier.size(28.dp),
            iconSize = 14.dp,
        )
    }
}

@Composable
private fun PinnedElementsBanner(
    pins: List<PickedElementInfo>,
    onSend: () -> Unit,
    onDismiss: () -> Unit,
) {
    val latest = pins.last()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(dsSoftSelectedFill())
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val compPart = latest.component?.let { "$it · " }.orEmpty()
            val prefix = if (pins.size > 1) "#${pins.size} " else ""
            Text(
                text = "$prefix$compPart${latest.selector}",
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = listOfNotNull(
                latest.source,
                latest.text.takeIf { it.isNotBlank() },
                latest.rectSummary.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (sub.isNotBlank()) {
                Text(
                    text = sub,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        PreviewActionChip(
            icon = DsRoundedIcons.Send,
            label = if (pins.size > 1) {
                stringResource(R.string.run_preview_send_elements, pins.size)
            } else {
                stringResource(R.string.run_preview_send_element)
            },
            selected = true,
            onClick = onSend,
        )
        DsIconButton(
            icon = DsRoundedIcons.Close,
            label = stringResource(R.string.accounts_ui_close),
            onClick = onDismiss,
            modifier = Modifier.size(28.dp),
            iconSize = 14.dp,
        )
    }
}
