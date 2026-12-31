package com.agclio.ui.cloud

import com.agclio.core.resources.R
import com.agclio.data.agent.agy.AgyCloud
import com.agclio.domain.model.ChatMessage
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.components.ChatWebViewCache
import com.agclio.ui.components.PreviewWebView
import com.agclio.ui.components.PreviewWebViewHost
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsChoiceRow
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsFullScreenDialog
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsPresetChip
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.DsTopBarActionCapsule
import com.agclio.ui.designsystem.DsTopBarCapsuleAction
import com.agclio.ui.designsystem.DsTopBarIconButton
import android.annotation.SuppressLint
import androidx.activity.compose.BackHandler
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.runBlocking
import java.util.Locale

/** The address the preview page is served from; nothing goes to the internet for it (every request is intercepted). */
private const val PREVIEW_HOST = "preview.cloud.antigem"
private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "0.0.0.0")

/** Cloud preview and inspection surfaces that display an inline paused-environment notice + one-click resume. */
enum class CloudPreviewSurface {
    WEB_PREVIEW,
    ARTIFACT_VIEWER,
    DIRECTORY_VIEWER,
    FILE_EXPLORER,
}

@Composable
private fun CloudPreviewSurface.localizedLabel(): String? {
    val isZh = (LocalConfiguration.current.locales[0]?.language ?: Locale.getDefault().language).startsWith("zh")
    return when (this) {
        CloudPreviewSurface.WEB_PREVIEW -> null
        CloudPreviewSurface.ARTIFACT_VIEWER -> if (isZh) "产物预览" else "Artifact Viewer"
        CloudPreviewSurface.DIRECTORY_VIEWER -> if (isZh) "目录浏览" else "Directory Viewer"
        CloudPreviewSurface.FILE_EXPLORER -> if (isZh) "文件浏览器" else "File Explorer"
    }
}

/**
 * Shared inline `"Environment paused"` / `"环境已暂停"` notice + one-click `"Resume environment"` / `"恢复环境"`
 * banner for cloud preview, Artifact Viewer, Directory Viewer, and File Explorer surfaces.
 */
@Composable
fun CloudPausedSurfaceBanner(
    conversationId: String,
    surface: CloudPreviewSurface,
    modifier: Modifier = Modifier,
    errorText: String? = null,
    forceVisible: Boolean = false,
    onResumed: () -> Unit = {},
) {
    val envStates by AgyCloud.environmentStates.collectAsStateWithLifecycle()
    val errorIndicatesPaused = remember(errorText) { AgyCloud.isPausedEnvironmentError(errorText) }
    LaunchedEffect(conversationId, errorText, errorIndicatesPaused) {
        if (conversationId.isNotBlank() && errorIndicatesPaused) {
            AgyCloud.markEnvironmentPaused(conversationId, AgyCloud.friendlyError(errorText))
        }
    }
    val state = envStates[conversationId]
    val visible = conversationId.isNotBlank() && (
        forceVisible ||
            errorIndicatesPaused ||
            state == AgyCloud.CloudEnvironmentState.PAUSED ||
            state == AgyCloud.CloudEnvironmentState.RESUMING
        )
    DsExpandableContent(expanded = visible, modifier = modifier) {
        CloudEnvironmentPausedBanner(
            conversationId = conversationId,
            surfaceLabel = surface.localizedLabel(),
            errorMessage = errorText?.takeIf { !errorIndicatesPaused },
            onResumed = onResumed
        )
    }
}

private val CONTENT_TYPE_CHARSET_REGEX = Regex("charset=([^;]+)", RegexOption.IGNORE_CASE)

private val previewPortPatterns by lazy {
    listOf(
        Regex("""(?:--port|-p|PORT=|--listen)[ =]?(\d{2,5})\b"""),
        Regex("""(?:localhost|127\.0\.0\.1|0\.0\.0\.0):(\d{2,5})\b"""),
        Regex("""http\.server\s+(\d{2,5})\b"""),
        Regex("""(?:port|Port|PORT)\s+(\d{2,5})\b""")
    )
}

/** Ports a web server in the chat probably listens on (from the agent's commands and their output), most recent first. */
fun cloudPreviewPorts(messages: List<ChatMessage>): List<Int> {
    val patterns = previewPortPatterns
    val found = LinkedHashSet<Int>()
    for (message in messages.asReversed()) {
        for (tool in message.toolCalls.asReversed()) {
            val text = tool.command + "\n" + tool.output.takeLast(4000)
            for (pattern in patterns) {
                for (match in pattern.findAll(text)) {
                    val port = match.groupValues[1].toIntOrNull() ?: continue
                    if (port in 80..65535 && found.add(port) && found.size == 6) return found.toList()
                }
            }
        }
    }
    return found.toList()
}

/**
 * A web app running in the cloud chat's VM, shown in the app: every request of the page goes through the hub to the
 * chosen port in the VM (and `localhost:<other port>` calls of the page to that port). Hot reload does not work (it
 * needs a WebSocket); reload to see changes.
 */
private val DEFAULT_PORTS = listOf(5173, 3000, 8080, 8000, 4200, 5000)

/**
 * Before a preview: which port, and where to show it (in the app, or in the system browser through
 * [com.agclio.data.agent.agy.CloudPreviewServer] on this phone).
 */
@Composable
fun CloudPreviewChooser(
    suggestedPorts: List<Int>,
    onOpenInApp: (Int) -> Unit,
    onOpenInBrowser: (Int) -> Unit,
    onDismiss: () -> Unit,
    conversationId: String? = null,
) {
    val ports = remember(suggestedPorts) { (suggestedPorts + DEFAULT_PORTS).distinct().take(8) }
    var portText by remember { mutableStateOf(ports.first().toString()) }
    val port = portText.toIntOrNull()?.takeIf { it in 1..65535 }
    var choosingPort by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        imePadding = true,
        dismissible = !choosingPort,
    ) {
        BackHandler(enabled = choosingPort) { choosingPort = false }
        Column(
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg),
        ) {
            DsSheetHeader(
                title = stringResource(
                    if (choosingPort) R.string.cloud_preview_suggested_ports
                    else R.string.cloud_preview_preview_the_cloud_vm
                ),
                leading = {
                    DsIconButton(
                        icon = if (choosingPort) DsRoundedIcons.Back else DsRoundedIcons.Close,
                        label = stringResource(if (choosingPort) R.string.chat_app_skill_back else R.string.accounts_ui_cancel),
                        onClick = { if (choosingPort) choosingPort = false else onDismiss() },
                    )
                },
                actions = if (!choosingPort) {
                    {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.External,
                            contentDescription = stringResource(R.string.cloud_preview_open_in_browser),
                            enabled = port != null,
                            onClick = { port?.let(onOpenInBrowser) },
                        )
                        DsButton(
                            text = stringResource(R.string.cloud_preview_open_in_app),
                            kind = DsButtonKind.TEXT,
                            enabled = port != null,
                            onClick = { port?.let(onOpenInApp) },
                        )
                    }
                } else null,
            )
            DsMorphingContent(
                targetState = choosingPort,
                direction = { _, to -> if (to) 1 else -1 },
                modifier = Modifier.fillMaxWidth(),
                label = "cloud_preview_port_choice",
            ) { onSuggestions ->
                DsSheetScrollColumn(
                    contentPadding = PaddingValues(
                        top = AgclioDesign.spacing.xs,
                        bottom = AgclioDesign.spacing.lg,
                    ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    if (onSuggestions) {
                        ports.forEach { candidate ->
                            DsChoiceRow(
                                title = ":$candidate" + if (candidate in suggestedPorts) " ·" else "",
                                selected = candidate == port,
                                onClick = {
                                    if (choosingPort) {
                                        portText = candidate.toString()
                                        choosingPort = false
                                    }
                                },
                            )
                        }
                        if (suggestedPorts.isNotEmpty()) {
                            DsSectionFooter(text = stringResource(R.string.cloud_preview_ports_from_the_agent_s_commands_are))
                        }
                    } else {
                        if (!conversationId.isNullOrBlank()) {
                            CloudPausedSurfaceBanner(
                                conversationId = conversationId,
                                surface = CloudPreviewSurface.WEB_PREVIEW,
                            )
                        }
                        DsTextField(
                            value = portText,
                            onValueChange = { v -> portText = v.filter { it.isDigit() }.take(5) },
                            label = stringResource(R.string.cloud_preview_port),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        DsSettingsRow(
                            title = stringResource(R.string.cloud_preview_suggested_ports),
                            showChevron = true,
                            onClick = {
                                focusManager.clearFocus()
                                choosingPort = true
                            },
                        )
                        DsSectionFooter(text = stringResource(R.string.cloud_preview_pick_the_port_your_server_listens_on))
                        DsSectionFooter(text = stringResource(R.string.cloud_preview_in_the_browser_it_opens_as_http))
                    }
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun CloudPreviewDialog(conversationId: String, suggestedPorts: List<Int>, initialPort: Int? = null, onDismiss: () -> Unit) {
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val ports = remember(suggestedPorts, initialPort) { (listOfNotNull(initialPort) + suggestedPorts + DEFAULT_PORTS).distinct().take(8) }
    var port by remember { mutableIntStateOf(ports.first()) }
    var portText by remember { mutableStateOf(port.toString()) }
    var path by remember { mutableStateOf("/") }
    var loading by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var webView by remember { mutableStateOf<PreviewWebView?>(null) }
    val proxy = remember(conversationId) { SandboxProxy(conversationId) }
    proxy.port = port

    fun open() {
        val p = path.trim().ifBlank { "/" }.let { if (it.startsWith("/")) it else "/$it" }
        webView?.openPreviewUrl("https://$PREVIEW_HOST$p")
    }

    DsFullScreenDialog(onDismissRequest = onDismiss) {
        DsPageFrame(
            containerColor = MaterialTheme.colorScheme.background,
            overlayHeader = false, // ui-native: WebView preview
            header = {
                DsTopBar(
                    title = stringResource(R.string.cloud_preview_preview),
                    navigationIcon = DsRoundedIcons.Close,
                    navigationDescription = stringResource(R.string.accounts_ui_close),
                    onNavigateBack = onDismiss,
                    scrolled = false,
                    titleLeading = {
                        Icon(DsRoundedIcons.Cloud, null, tint = AppColors.info, modifier = Modifier.size(18.dp))
                    },
                    containerColor = MaterialTheme.colorScheme.background,
                    applyEdgeMaterial = false
                ) {
                    // the same page in the system browser (served on this phone through the hub)
                    val openBrowserDesc = stringResource(R.string.cloud_preview_open_in_browser)
                    val reloadDesc = stringResource(R.string.browser_screen_reload)
                    DsTopBarActionCapsule(
                        actions = listOf(
                            DsTopBarCapsuleAction(
                                icon = DsRoundedIcons.External,
                                contentDescription = openBrowserDesc,
                                onClick = {
                                    val p = path.trim().ifBlank { "/" }.removePrefix("/")
                                    uriHandler.openUri(com.agclio.data.agent.agy.CloudPreviewServer.urlFor(conversationId, port) + p)
                                }
                            ),
                            DsTopBarCapsuleAction(
                                icon = DsRoundedIcons.Refresh,
                                contentDescription = reloadDesc,
                                onClick = { reloadKey++; open() }
                            )
                        )
                    )
                }
            }
        ) {
            Column(Modifier.fillMaxSize()) {
                CloudPausedSurfaceBanner(
                    conversationId = conversationId,
                    surface = CloudPreviewSurface.WEB_PREVIEW,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    onResumed = { reloadKey++; open() }
                )
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DsTextField(
                        value = portText,
                        onValueChange = { v -> portText = v.filter { it.isDigit() }.take(5) },
                        label = stringResource(R.string.cloud_preview_port),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { portText.toIntOrNull()?.let { port = it; proxy.port = it; open() } }),
                        modifier = Modifier.width(96.dp)
                    )
                    DsTextField(
                        value = path,
                        onValueChange = { path = it },
                        label = stringResource(R.string.cloud_preview_path),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { portText.toIntOrNull()?.let { port = it; proxy.port = it }; open() }),
                        modifier = Modifier.weight(1f)
                    )
                }
                LazyRow(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(ports) { p ->
                        DsPresetChip(
                            label = ":$p" + if (p in suggestedPorts) " ·" else "",
                            selected = p == port,
                            onClick = { port = p; portText = p.toString(); proxy.port = p; open() }
                        )
                    }
                }
                if (loading) {
                    DsLoadingRow(
                        label = stringResource(R.string.agy_cloud_ui_loading),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
                    )
                }
                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    factory = { ctx ->
                        PreviewWebViewHost(ctx, PreviewWebView(ctx).apply {
                            settings.loadWithOverviewMode = true
                            // the page is https://preview…; calls of the page to http://localhost:<port> are served too
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            onInterceptRequest = proxy::intercept
                            onNavigationStarted = { loading = true }
                            onNavigationFinished = { loading = false }
                            onRendererExit = {
                                loading = false
                                if (webView === this) webView = null
                            }
                            webView = this
                            openPreviewUrl("https://$PREVIEW_HOST/")
                        })
                    },
                    onRelease = release@{ host ->
                        val view = host.releaseWebView() ?: return@release
                        if (webView === view) webView = null
                        ChatWebViewCache.destroyView(view)
                    }
                )
            }
        }
    }
}

/** Serves the preview page's requests from the cloud VM (WebView asks on a background thread). */
private class SandboxProxy(private val conversationId: String) {
    private val origin = com.agclio.data.session.RustBridgeControlStore.captureAgySessionScope()
    @Volatile var port: Int = 5173

    fun intercept(@Suppress("UNUSED_PARAMETER") view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url
        val host = url.host ?: return null
        val targetPort = when {
            host == PREVIEW_HOST -> port
            host in LOCAL_HOSTS -> if (url.port > 0) url.port else 80
            else -> return null // other sites (CDNs, fonts) load from the internet as usual
        }
        val path = (url.encodedPath?.ifBlank { "/" } ?: "/") + (url.encodedQuery?.let { "?$it" } ?: "")
        // no conditional requests: a 304 cannot be handed to WebView from here
        val skip = setOf("host", "origin", "referer", "accept-encoding", "connection", "if-none-match", "if-modified-since")
        val headers = request.requestHeaders.filterKeys { it.lowercase() !in skip } + ("Accept-Encoding" to "identity")
        val result = runBlocking { AgyCloud.fetchPort(conversationId, targetPort, path, request.method ?: "GET", headers, origin = origin) }
        return result.fold(
            onSuccess = { r -> toResponse(r, request.isForMainFrame) },
            onFailure = { e ->
                val detail = e.message.orEmpty()
                if (AgyCloud.isPausedEnvironmentError(detail)) {
                    pausedPage(detail, request.isForMainFrame)
                } else {
                    page(502, "无法连接云端机器上的端口 $targetPort", detail, request.isForMainFrame)
                }
            }
        )
    }

    private fun toResponse(r: AgyCloud.SandboxPortResponse, mainFrame: Boolean): WebResourceResponse {
        val hdrs = LinkedHashMap<String, String>()
        r.headers.forEach { h ->
            val k = h.name
            if (k.lowercase() in setOf("content-length", "content-encoding", "transfer-encoding", "connection")) return@forEach
            hdrs[k] = hdrs[k]?.let { "$it, ${h.value}" } ?: h.value
        }
        val status = r.statusCode
        if (status in 300..399) {
            // WebView cannot take a redirect from here: send the page there instead
            val loc = hdrs.entries.firstOrNull { it.key.equals("location", true) }?.value.orEmpty()
            val target = runCatching {
                val u = Uri.parse(loc)
                if (u.host == null || u.host in LOCAL_HOSTS) "https://$PREVIEW_HOST" + (u.encodedPath ?: "/") + (u.encodedQuery?.let { "?$it" } ?: "") else loc
            }.getOrDefault("/")
            return html(200, "<meta http-equiv=\"refresh\" content=\"0;url=${target.replace("\"", "%22")}\">")
        }
        val type = hdrs.entries.firstOrNull { it.key.equals("content-type", true) }?.value.orEmpty()
        val mime = type.substringBefore(';').trim().ifBlank { "application/octet-stream" }
        val charset = CONTENT_TYPE_CHARSET_REGEX.find(type)?.groupValues?.get(1)?.trim()
        val code = if (status in 100..299 || status in 400..599) status else 200
        if (r.truncated && mainFrame) android.util.Log.w("AgyCloud", "preview body truncated")
        return WebResourceResponse(mime, charset, code, reason(code), hdrs, r.body.inputStream())
    }

    private fun pausedPage(detail: String, mainFrame: Boolean): WebResourceResponse =
        if (!mainFrame) WebResourceResponse("text/plain", "utf-8", 503, reason(503), emptyMap(), detail.byteInputStream())
        else html(
            503,
            "<html><body style=\"font-family:-apple-system,sans-serif;padding:24px;color:#444\">" +
                "<h3>环境已暂停 · Environment paused</h3>" +
                "<p>${detail.replace("<", "&lt;")}</p>" +
                "<p>请点击上方“恢复环境 / Resume environment”按钮，恢复后会自动重新加载。</p></body></html>"
        )

    private fun page(code: Int, title: String, detail: String, mainFrame: Boolean): WebResourceResponse =
        if (!mainFrame) WebResourceResponse("text/plain", "utf-8", code, reason(code), emptyMap(), detail.byteInputStream())
        else html(
            code,
            "<html><body style=\"font-family:sans-serif;padding:24px;color:#444\"><h3>$title</h3>" +
                "<p>${detail.replace("<", "&lt;")}</p><p>Is the server running? Ask the agent to start it " +
                "(listening on 0.0.0.0), then reload.</p></body></html>"
        )

    private fun html(code: Int, body: String) =
        WebResourceResponse("text/html", "utf-8", code, reason(code), emptyMap(), body.byteInputStream())

    private fun reason(code: Int) = when (code) {
        200 -> "OK"; 201 -> "Created"; 204 -> "No Content"; 304 -> "Not Modified"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        403 -> "Forbidden"; 404 -> "Not Found"; 500 -> "Internal Server Error"; 502 -> "Bad Gateway"; 503 -> "Service Unavailable"; else -> "Status"
    }
}
