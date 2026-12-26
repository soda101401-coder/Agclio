package ai.antigem.ui.run

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.WebPreviewPrefs
import ai.antigem.data.run.RunEntry
import ai.antigem.data.run.RunManager
import ai.antigem.data.run.RunStatus
import ai.antigem.data.webpreview.DesignTarget
import ai.antigem.data.webpreview.WebPreviewSource
import ai.antigem.data.webpreview.PickedElementInfo
import ai.antigem.data.webpreview.ViteErrorOverlayInfo
import ai.antigem.data.webpreview.WebPreviewBridge
import ai.antigem.data.webpreview.WebPreviewScripts
import ai.antigem.data.webpreview.WebPreviewViewport
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.ChatWebViewCache
import ai.antigem.ui.components.PreviewWebView
import ai.antigem.ui.components.capturePreviewBitmap
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsStatusTone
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
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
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
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private const val MAX_RENDERER_RECOVERIES = 3

@Composable
internal fun WebPreviewPanel(
    runs: List<RunEntry>,
    isVisible: Boolean,
    owner: DesignTarget?,
    stillSelected: (DesignTarget) -> Boolean,
    requireRunSource: Boolean = false,
    onSendToChat: suspend (String, String?, () -> Boolean) -> Boolean,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(context) { WebPreviewPrefs.ensureInit(context) }
    val state by WebPreviewBridge.state.collectAsStateWithLifecycle()
    val settings by WebPreviewPrefs.settings.collectAsStateWithLifecycle()

    var addressInput by remember { mutableStateOf(state.url) }
    var activeWebView by remember { mutableStateOf<PreviewWebView?>(null) }
    var renderGeneration by remember { mutableIntStateOf(0) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var crashCount by remember { mutableIntStateOf(0) }
    var pendingRecovery by remember { mutableStateOf(false) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var bridgeOrigins by remember { mutableStateOf<Set<String>>(emptySet()) }
    var detectedUrls by remember { mutableStateOf<List<Pair<String, RunEntry>>>(emptyList()) }
    var readyPage by remember { mutableStateOf<String?>(null) }
    val lifecycle by lifecycleOwner.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    val selectedCheck by androidx.compose.runtime.rememberUpdatedState(stillSelected)

    var showAnnotateSheet by remember { mutableStateOf(false) }
    var attachRegion by remember { mutableStateOf(false) }
    var sendingSelection by remember { mutableStateOf(false) }
    var showDiagnosticSheet by remember { mutableStateOf(false) }
    var showEnvSheet by remember { mutableStateOf(false) }
    var beforeBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var holdingCompare by remember { mutableStateOf(false) }
    var showingCompareWithoutHold by remember(state.url, settings.beforeAfterCompare, isVisible, renderGeneration) {
        mutableStateOf(false)
    }
    val showingCompare = holdingCompare || showingCompareWithoutHold

    DisposableEffect(Unit) {
        onDispose {
            beforeBitmap?.recycle()
            beforeBitmap = null
        }
    }

    LaunchedEffect(state.url) {
        if (state.url.isNotBlank() && state.url != addressInput) {
            addressInput = state.url
        }
    }

    // Watchdog: auto-clear live agent action highlight so it can never get stuck
    LaunchedEffect(state.agentAction?.ts) {
        val ts = state.agentAction?.ts ?: return@LaunchedEffect
        delay(1400L)
        if (WebPreviewBridge.state.value.agentAction?.ts == ts) {
            WebPreviewBridge.clearAgentAction()
        }
    }

    // Push user preference flags into the active WebView probe
    LaunchedEffect(activeWebView, settings.boxModelOverlay, settings.hmrPulseAndFlash) {
        activeWebView?.evaluateJavascript(
            "window.__agclioPreview?.setFlags({boxModel:${settings.boxModelOverlay},hmrFlash:${settings.hmrPulseAndFlash}});",
            null
        )
    }

    // Auto-capture Before bitmap right before agent mutating actions for Hold-to-Compare
    LaunchedEffect(settings.beforeAfterCompare, activeWebView) {
        if (!settings.beforeAfterCompare) return@LaunchedEffect
        WebPreviewBridge.beforeActionEvents.collect {
            val wv = activeWebView ?: return@collect
            if (wv.isAttachedToWindow && wv.width > 0 && wv.height > 0) {
                val bmp = capturePreviewBitmap(wv)
                if (bmp != null) {
                    val prev = beforeBitmap
                    beforeBitmap = bmp
                    prev?.recycle()
                }
            }
        }
    }

    // Periodically scan running dev servers for localhost URLs while visible
    LaunchedEffect(isVisible, runs, settings.autoDetectDevUrls) {
        if (!settings.autoDetectDevUrls) {
            detectedUrls = emptyList()
            return@LaunchedEffect
        }
        while (isVisible) {
            detectedUrls = runs.filter { it.status == RunStatus.RUNNING }.flatMap { run ->
                WebPreviewBridge.extractDevUrls(RunManager.recentOutput(run.id, 60)).map { it to run }
            }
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
                val epoch=WebPreviewBridge.currentDocumentEpoch()
                scope.launch(Dispatchers.Default) {
                    WebPreviewBridge.handleBridgeMessage(raw,epoch)
                }
            }
            bridgeOrigins = rules
        }
    }

    fun applyViewport(wv: PreviewWebView, viewport: WebPreviewViewport, reload: Boolean) {
        val desktop = viewport == WebPreviewViewport.DESKTOP
        wv.settings.userAgentString = if (desktop) DESKTOP_USER_AGENT else null
        val mode = viewport.name.lowercase()
        wv.evaluateJavascript("window.__agclioPreview?.setViewportMode('$mode');", null)
        if (reload && !wv.url.isNullOrBlank()) wv.reloadPreview()
    }

    fun restorePreviewIfStopped(): Boolean {
        if (crashCount <= MAX_RENDERER_RECOVERIES) return false
        crashCount = 0
        pendingRecovery = false
        renderGeneration++
        return true
    }

    fun loadTarget(raw: String, source: WebPreviewSource? = null) {
        val normalized = WebPreviewBridge.normalizeUrl(raw)
        if (normalized.isBlank()) return
        addressInput = normalized
        readyPage = null
        WebPreviewBridge.updateState {
            it.copy(
                url = normalized,
                source = source?.takeIf { it.matchesOrigin(normalized) },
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
        wv.openPreviewUrl(normalized)
    }

    LaunchedEffect(Unit) {
        WebPreviewBridge.openRequests.collect { requested ->
            val current = WebPreviewBridge.state.value
            if (current.url == requested) loadTarget(requested, current.source)
        }
    }

    fun currentOwnedPage(source: WebPreviewSource, page: String): Boolean =
        owner == source.binding.target && selectedCheck(source.binding.target) &&
            WebPreviewBridge.state.value.source === source && source.permits(page)

    LaunchedEffect(isVisible, lifecycle, state.source, readyPage, owner) {
        val source = state.source ?: return@LaunchedEffect
        val page = readyPage ?: return@LaunchedEffect
        if (!isVisible || !lifecycle.isAtLeast(Lifecycle.State.RESUMED) || !currentOwnedPage(source, page)) return@LaunchedEffect
        WebPreviewBridge.holdOwnership(source, page) { currentOwnedPage(source, page) && readyPage == page }
    }

    suspend fun sendRenderedPageToChat(text: String, path: String?): Boolean {
        val source = WebPreviewBridge.state.value.source
        val page = readyPage
        val view = activeWebView
        val epoch = WebPreviewBridge.currentDocumentEpoch()
        fun stillRendered(): Boolean = canHandoffRenderedWebPreview(
            owner = owner,
            stillSelected = selectedCheck,
            documentCurrent = page != null && view != null && view === activeWebView &&
                view.documentVisible && view.url == page && readyPage == page &&
                WebPreviewBridge.currentDocumentEpoch() == epoch &&
                WebPreviewBridge.state.value.source === source &&
                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
            runOwner = source?.binding?.target,
            runCurrent = source != null && page != null && source.permits(page),
            requireRunSource = requireRunSource,
        )
        if (!stillRendered()) {
            val message = if (owner == null || !selectedCheck(owner)) {
                "Select or reopen the current CLI conversation first"
            } else {
                "Preview changed or no longer belongs to this conversation"
            }
            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
            return false
        }
        return onSendToChat(text, path, ::stillRendered)
    }

    fun clearSelectionPins() {
        WebPreviewBridge.clearPins()
        activeWebView?.evaluateJavascript("window.__agclioPreview?.setPicker(false);window.__agclioPreview?.clearPins();", null)
    }

    suspend fun sendPins(){
        if(sendingSelection)return
        val pins=WebPreviewBridge.state.value.pinnedElements
        if(pins.isEmpty())return
        sendingSelection=true
        var path:String?=null
        try{
            val epoch=WebPreviewBridge.currentDocumentEpoch()
            val wv=activeWebView
            if(attachRegion&&pins.size==1&&wv!=null){
                val before=WebPreviewBridge.selectionGeometry(pins.single().selector)
                val bitmap=checkNotNull(capturePreviewBitmap(wv))
                try{
                    val after=WebPreviewBridge.selectionGeometry(pins.single().selector)
                    check(before.toString()==after.toString()&&epoch==WebPreviewBridge.currentDocumentEpoch()&&wv===activeWebView)
                    val vw=before.getDouble("vw");val vh=before.getDouble("vh")
                    check(vw>0&&vh>0)
                    val x=before.getDouble("x");val y=before.getDouble("y")
                    path=cropDesignImage(context,bitmap,android.graphics.RectF((x/vw*bitmap.width).toFloat(),(y/vh*bitmap.height).toFloat(),((x+before.getDouble("w"))/vw*bitmap.width).toFloat(),((y+before.getDouble("h"))/vh*bitmap.height).toFloat()))
                }finally{bitmap.recycle()}
            }
            check(epoch==WebPreviewBridge.currentDocumentEpoch()&&pins==WebPreviewBridge.state.value.pinnedElements)
            if(sendRenderedPageToChat(WebPreviewBridge.formatPickedListForChat(pins),path)){path=null;clearSelectionPins()}
        }catch(c:kotlinx.coroutines.CancellationException){throw c}catch(_:Exception){
            android.widget.Toast.makeText(context,"Selection changed or capture failed; retry",android.widget.Toast.LENGTH_SHORT).show()
        }finally{path?.let{java.io.File(it).delete()};sendingSelection=false}
    }
    fun captureBeforeSnapshot() {
        val wv = activeWebView ?: return
        scope.launch {
            if (wv.isAttachedToWindow && wv.width > 0 && wv.height > 0) {
                val bmp = capturePreviewBitmap(wv)
                if (bmp != null) {
                    val prev = beforeBitmap
                    beforeBitmap = bmp
                    prev?.recycle()
                    AppToastHelper.showToast(context.getString(R.string.run_preview_before_saved), ChatToastType.SUCCESS)
                }
            }
        }
    }

    val host = remember(context) {
        createDevPreviewHost(context, { activeWebView }, { loadTarget(it) }) { view, viewport ->
            applyViewport(view, viewport, reload = false)
        }
    }

    DisposableEffect(host, isVisible) {
        if (isVisible) WebPreviewBridge.attachHost(host)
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
                        if (wv != null && !wv.url.isNullOrBlank()) wv.reloadPreview()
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

        // Developer action strip: viewport, picker, env tools, compare, Eruda, errors, detected ports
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
            val envActive = state.colorScheme != "system" || state.motionPaused || state.networkSim != "normal"
            PreviewActionChip(
                icon = DsRoundedIcons.Settings,
                label = stringResource(R.string.run_preview_env_tools),
                selected = envActive,
                onClick = { showEnvSheet = true },
            )
            if (settings.beforeAfterCompare && state.url.isNotBlank()) {
                val hasBefore = beforeBitmap != null
                val cmpShape = RoundedCornerShape(AgclioDesign.radii.pill)
                val cmpBg = if (showingCompare) dsSoftSelectedFill() else dsGroupedCardColor()
                val snapshotLabel = stringResource(R.string.run_preview_capture_before_a11y)
                val activateLabel = when {
                    !hasBefore -> snapshotLabel
                    showingCompareWithoutHold -> stringResource(R.string.run_preview_show_current_a11y)
                    else -> stringResource(R.string.run_preview_show_before_a11y)
                }
                val cmpFg = if (hasBefore) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                Row(
                    modifier = Modifier
                        .clip(cmpShape)
                        .background(cmpBg)
                        .border(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f), cmpShape)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            onClick(label = activateLabel) {
                                if (beforeBitmap == null) captureBeforeSnapshot()
                                else showingCompareWithoutHold = !showingCompareWithoutHold
                                true
                            }
                            if (hasBefore) {
                                customActions = listOf(CustomAccessibilityAction(snapshotLabel) {
                                    captureBeforeSnapshot()
                                    true
                                })
                            }
                        }
                        .pointerInput(hasBefore) {
                            detectTapGestures(
                                onTap = { captureBeforeSnapshot() },
                                onPress = {
                                    if (beforeBitmap != null) {
                                        holdingCompare = true
                                        try {
                                            tryAwaitRelease()
                                        } finally {
                                            holdingCompare = false
                                        }
                                    }
                                },
                            )
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(DsRoundedIcons.Diff, contentDescription = null, tint = cmpFg, modifier = Modifier.size(14.dp))
                    Text(
                        text = stringResource(if (hasBefore) R.string.run_preview_hold_compare else R.string.run_preview_snap_before),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = cmpFg,
                        maxLines = 1,
                    )
                }
            }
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
                            if (text.isNotBlank()) scope.launch { sendRenderedPageToChat(text,null) }
                        }
                    },
                )
            }
            detectedUrls.forEach { (devUrl, run) ->
                val shortLabel = devUrl.removePrefix("http://").removePrefix("https://").trimEnd('/')
                val ambiguous = detectedUrls.count { it.first == devUrl } > 1
                PreviewActionChip(
                    icon = DsRoundedIcons.Globe,
                    label = if (ambiguous) "$shortLabel · ${run.name}" else shortLabel,
                    selected = state.url.trimEnd('/') == devUrl.trimEnd('/') &&
                        (!ambiguous || state.source?.runId == run.id),
                    onClick = { loadTarget(devUrl, run.previewSource(devUrl)) },
                )
            }
        }

        // Auto Vite/Next build & runtime error overlay banner with 1-tap "Fix in chat"
        DsExpandableContent(expanded = settings.autoErrorBanner && state.viteOverlay != null) {
            state.viteOverlay?.let { ov ->
                ViteOverlayBanner(
                    overlay = ov,
                    onFix = {
                        scope.launch { if(sendRenderedPageToChat(ov.toChatPrompt(),null))WebPreviewBridge.dismissViteOverlay() }
                    },
                    onDismiss = { WebPreviewBridge.dismissViteOverlay() },
                )
            }
        }

        // Multi-element Pin Queue banner + DOM Parent/Child Breadcrumb Stepper
        DsExpandableContent(expanded = state.pinnedElements.isNotEmpty()) {
            if (state.pinnedElements.isNotEmpty()) {
                val latest = state.pinnedElements.last()
                Column(Modifier.fillMaxWidth()) {
                    if(state.pinnedElements.size==1)DsSettingsRow(title="Attach selected region image",trailing={DsSwitch(checked=attachRegion,onCheckedChange={attachRegion=it},enabled=!sendingSelection)})
                    PinnedElementsBanner(
                        pins = state.pinnedElements,
                        onAnnotate = { showAnnotateSheet = true },
                        onSend = {
                            scope.launch { sendPins() }
                        },
                        onDismiss = { clearSelectionPins() },
                    )
                    DomBreadcrumbBar(
                        ancestors = latest.ancestors,
                        activeSelector = latest.selector,
                        onSelectAncestor = { sel ->
                            activeWebView?.evaluateJavascript(
                                "window.__agclioPreview?.retargetPin(${JSONObject.quote(sel)});",
                                null
                            )
                        },
                    )
                }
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
                        stringResource(R.string.run_preview_open_detected, it.first.removePrefix("http://").trimEnd('/'))
                    },
                    onAction = detectedUrls.firstOrNull()?.let { (url, run) -> { loadTarget(url, run.previewSource(url)) } },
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
                            ChatWebViewCache.ensureWholeDocumentDrawEnabled()
                            createDevPreviewWebView(
                                context = ctx,
                                initialUrl = state.url,
                                isDesktop = state.viewport == WebPreviewViewport.DESKTOP,
                                onAttach = { wv ->
                                    activeWebView = wv
                                    registerBridgeListener(wv, state.url)
                                },
                                onPageChanged = pageChanged@{ wv, url, title, loading, back, forward ->
                                    if (wv !== activeWebView) return@pageChanged
                                    canGoBack = back
                                    canGoForward = forward
                                    if (loading) {
                                        readyPage = null
                                        loadError = null
                                        WebPreviewBridge.onPageStarted()
                                    }
                                    WebPreviewBridge.updateState {
                                        it.copy(
                                            url = url.ifBlank { it.url },
                                            source = it.source?.takeIf { source -> url.isBlank() || source.matchesOrigin(url) },
                                            title = title,
                                            loading = loading,
                                        )
                                    }
                                    if (url.isNotBlank()) addressInput = url
                                },
                                onPageReady = pageReady@{ wv ->
                                    if (wv !== activeWebView) return@pageReady
                                    if (wv.documentVisible && loadError == null) {
                                        readyPage = wv.url
                                    }
                                    wv.evaluateJavascript(WebPreviewScripts.PROBE_JS, null)
                                    val cur = WebPreviewBridge.state.value
                                    val curPrefs = WebPreviewPrefs.settings.value
                                    wv.evaluateJavascript(
                                        "window.__agclioPreview?.setFlags({boxModel:${curPrefs.boxModelOverlay},hmrFlash:${curPrefs.hmrPulseAndFlash}});",
                                        null
                                    )
                                    if (cur.viewport != WebPreviewViewport.MOBILE) {
                                        wv.evaluateJavascript("window.__agclioPreview?.setViewportMode('${cur.viewport.name.lowercase()}');", null)
                                    }
                                    if (cur.colorScheme != "system") {
                                        wv.evaluateJavascript("window.__agclioPreview?.setColorScheme('${cur.colorScheme}');", null)
                                    }
                                    if (cur.motionPaused) {
                                        wv.evaluateJavascript("window.__agclioPreview?.setMotionPaused(true);", null)
                                    }
                                    if (cur.networkSim != "normal") {
                                        wv.evaluateJavascript("window.__agclioPreview?.setNetworkSim('${cur.networkSim}');", null)
                                    }
                                    if (cur.erudaEnabled) {
                                        wv.evaluateJavascript("window.__agclioPreview?.toggleEruda(true);", null)
                                    }
                                },
                                onLoadError = loadFailed@{ wv, detail ->
                                    if (wv !== activeWebView) return@loadFailed
                                    readyPage = null
                                    loadError = detail
                                    WebPreviewBridge.updateState { it.copy(loading = false) }
                                },
                                onRendererGone = gone@{ wv ->
                                    if (activeWebView !== wv) return@gone
                                    readyPage = null
                                    activeWebView = null
                                    bridgeOrigins = emptySet()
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
                            if (activeWebView === wv) {
                                readyPage = null
                                activeWebView = null
                                bridgeOrigins = emptySet()
                            }
                            ChatWebViewCache.destroyView(wv)
                        },
                    )
                }

                loadError?.let { error ->
                    DsHintBanner(
                        text = stringResource(R.string.interactive_ui_view_load_error, error),
                        tone = DsStatusTone.DANGER,
                        actionLabel = stringResource(R.string.run_preview_reload),
                        onAction = { activeWebView?.reloadPreview() },
                        modifier = Modifier.align(Alignment.TopCenter).padding(AgclioDesign.spacing.sm)
                    )
                }

                // Hold-to-Compare Before bitmap overlay
                if (showingCompare && beforeBitmap != null) {
                    val bmp = beforeBitmap
                    if (bmp != null && !bmp.isRecycled) {
                        Box(Modifier.fillMaxSize()) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = stringResource(R.string.run_preview_before_badge),
                                contentScale = ContentScale.FillBounds,
                                modifier = Modifier.fillMaxSize(),
                            )
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(10.dp)
                                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                    .background(AppColors.current.info.copy(alpha = 0.9f))
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.run_preview_before_badge),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            }
                        }
                    }
                }

                // Native Compose Agent Action highlight ring + ripple (zero DOM mutation)
                if (settings.agentActionOverlay) {
                    state.agentAction?.let { act ->
                        AgentActionCanvasOverlay(action = act)
                    }
                    AgentStatusPill(
                        action = state.agentAction,
                        paused = state.agentPaused,
                        onTogglePause = { WebPreviewBridge.setAgentPaused(!state.agentPaused) },
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
                    )
                }

                // Transient HMR pulse chip
                if (settings.hmrPulseAndFlash) {
                    HmrPulseChip(
                        status = state.hmrStatus,
                        pulseTs = state.hmrPulseTs,
                        modifier = Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 10.dp),
                    )
                }

                // Lightweight native Diagnostic Health Badge
                if (settings.diagnosticBadge) {
                    DiagnosticHealthBadge(
                        errorCount = state.consoleErrors + state.networkErrors,
                        onClick = { showDiagnosticSheet = true },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(end = 10.dp, bottom = 10.dp),
                    )
                }
            }
        }
    }

    // Bottom sheets
    if (showAnnotateSheet && state.pinnedElements.isNotEmpty()) {
        PinAnnotationSheet(
            pin = state.pinnedElements.last(),
            pinCount = state.pinnedElements.size,
            onDismiss = { showAnnotateSheet = false },
            onSave = { note, intent ->
                WebPreviewBridge.updateLastPinAnnotation(note, intent)
                showAnnotateSheet = false
            },
            onSendNow = { note, intent ->
                WebPreviewBridge.updateLastPinAnnotation(note, intent)
                showAnnotateSheet = false
                scope.launch { sendPins() }
            },
        )
    }

    if (showDiagnosticSheet) {
        DiagnosticPeekSheet(
            url = state.url,
            onDismiss = { showDiagnosticSheet = false },
            onHighlightSelector = { sel ->
                showDiagnosticSheet = false
                activeWebView?.evaluateJavascript(
                    "window.__agclioPreview?.highlightSelector(${JSONObject.quote(sel)});",
                    null
                )
            },
            onFixInChat = { prompt ->
                showDiagnosticSheet = false
                scope.launch { sendRenderedPageToChat(prompt,null) }
            },
        )
    }

    if (showEnvSheet) {
        EnvironmentToolsSheet(
            colorScheme = state.colorScheme,
            motionPaused = state.motionPaused,
            networkSim = state.networkSim,
            recentRoutes = state.recentRoutes,
            onColorScheme = { mode ->
                WebPreviewBridge.updateState { it.copy(colorScheme = mode) }
                activeWebView?.evaluateJavascript("window.__agclioPreview?.setColorScheme('$mode');", null)
            },
            onMotionPaused = { paused ->
                WebPreviewBridge.updateState { it.copy(motionPaused = paused) }
                activeWebView?.evaluateJavascript("window.__agclioPreview?.setMotionPaused($paused);", null)
            },
            onNetworkSim = { sim ->
                WebPreviewBridge.updateState { it.copy(networkSim = sim) }
                activeWebView?.evaluateJavascript("window.__agclioPreview?.setNetworkSim('$sim');", null)
            },
            onCleanSlate = {
                showEnvSheet = false
                runCatching { CookieManager.getInstance().removeAllCookies(null) }
                activeWebView?.let { wv ->
                    wv.clearCache(true)
                    wv.evaluateJavascript("window.__agclioPreview?.clearClientState();", null)
                    wv.reloadPreview()
                }
                AppToastHelper.showToast(context.getString(R.string.run_preview_clean_slate_done), ChatToastType.SUCCESS)
            },
            onJumpRoute = { route ->
                showEnvSheet = false
                val origin = runCatching {
                    val u = URI(state.url)
                    val p = if (u.port > 0) ":${u.port}" else ""
                    "${u.scheme}://${u.host}$p"
                }.getOrNull()
                if (!origin.isNullOrBlank()) loadTarget("$origin$route", state.source)
            },
            onDismiss = { showEnvSheet = false },
        )
    }
}
