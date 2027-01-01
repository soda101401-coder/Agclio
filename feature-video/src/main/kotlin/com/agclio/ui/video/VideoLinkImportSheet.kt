package com.agclio.ui.video

import androidx.compose.ui.res.stringResource
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.agclio.core.video.LinkMediaImporter
import com.agclio.theme.AgclioDesign
import com.agclio.core.resources.R
import com.agclio.ui.components.ChatWebViewCache
import com.agclio.ui.components.PreviewWebViewHost
import com.agclio.ui.components.RendererSafeWebViewClient
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsProgress
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsGroupedCardColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

private sealed interface LinkImportPhase {
    data object Idle : LinkImportPhase
    data class Sniffing(val pageUrl: String) : LinkImportPhase
    data class Downloading(val progress: Float?) : LinkImportPhase
    data class Failed(val message: String) : LinkImportPhase
}

/**
 * Zero-config built-in link import sheet:
 * - Reads clipboard URL automatically when available
 * - Downloads direct video URLs immediately via [LinkMediaImporter]
 * - Falls back to an in-sheet WebView media sniffer (with guest + CDN cookies) for web share links
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun VideoLinkImportSheet(
    onImported: (Uri) -> Unit,
    onDismiss: () -> Unit,
    initialBgmOnly: Boolean = false,
    onExtractBgm: ((Uri) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var rawInput by remember { mutableStateOf("") }
    var bgmOnlyMode by remember(initialBgmOnly) { mutableStateOf(initialBgmOnly && onExtractBgm != null) }
    var phase by remember { mutableStateOf<LinkImportPhase>(LinkImportPhase.Idle) }
    var expandWebView by remember { mutableStateOf(false) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    val sniffHandled = remember { AtomicBoolean(false) }

    DisposableEffect(Unit) {
        onDispose { downloadJob?.cancel() }
    }

    // Pre-fill from clipboard if it contains a valid HTTP(S) URL.
    LaunchedEffect(Unit) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        if (LinkMediaImporter.extractFirstUrl(clipText) != null) {
            rawInput = clipText
        }
    }

    fun mergeCookies(vararg urls: String?): String? {
        val cm = CookieManager.getInstance()
        val parts = linkedSetOf<String>()
        for (url in urls) {
            if (url.isNullOrBlank()) continue
            val raw = runCatching { cm.getCookie(url) }.getOrNull().orEmpty()
            raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { parts += it }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        sniffHandled.set(false)
        phase = LinkImportPhase.Idle
    }

    fun startDownload(
        mediaUrl: String,
        referer: String?,
        userAgent: String?,
        cookieHeader: String?,
    ) {
        downloadJob?.cancel()
        phase = LinkImportPhase.Downloading(progress = 0f)
        downloadJob = scope.launch {
            try {
                val file = LinkMediaImporter.downloadVideo(
                    context = context,
                    mediaUrl = mediaUrl,
                    referer = referer,
                    userAgent = userAgent,
                    cookieHeader = cookieHeader,
                    onProgress = { fraction ->
                        phase = LinkImportPhase.Downloading(progress = fraction)
                    },
                )
                val resultUri = Uri.fromFile(file)
                if (bgmOnlyMode && onExtractBgm != null) {
                    onExtractBgm(resultUri)
                } else {
                    onImported(resultUri)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                sniffHandled.set(false)
                phase = LinkImportPhase.Failed(err.message ?: context.getString(R.string.video_link_download_failed))
            }
        }
    }

    fun triggerImport() {
        val url = LinkMediaImporter.extractFirstUrl(rawInput)
        if (url == null) {
            phase = LinkImportPhase.Failed(context.getString(R.string.video_link_invalid_url))
            return
        }
        if (LinkMediaImporter.isUnsupportedStreamingManifest(url)) {
            phase = LinkImportPhase.Failed(context.getString(R.string.video_link_streaming_unsupported))
            return
        }
        sniffHandled.set(false)
        if (LinkMediaImporter.looksLikeDirectVideoUrl(url)) {
            startDownload(mediaUrl = url, referer = null, userAgent = null, cookieHeader = null)
        } else {
            phase = LinkImportPhase.Sniffing(pageUrl = url)
        }
    }

    val isWorking = phase is LinkImportPhase.Sniffing || phase is LinkImportPhase.Downloading

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        dismissible = !isWorking,
    ) { _ ->
        DsSheetHeader(
            title = if (bgmOnlyMode) stringResource(R.string.video_link_title_bgm) else stringResource(R.string.video_studio_import_from_link),
            showDefaultClose = !isWorking,
            modifier = Modifier.padding(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                bottom = AgclioDesign.spacing.sm,
            ),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            if (onExtractBgm != null) {
                DsSlidingSelector(
                    options = listOf(
                        DsSegmentOption(false, stringResource(R.string.video_link_mode_video)),
                        DsSegmentOption(true, stringResource(R.string.video_link_mode_bgm)),
                    ),
                    selected = bgmOnlyMode,
                    onSelect = { if (!isWorking) bgmOnlyMode = it },
                    modifier = Modifier.fillMaxWidth(),
                    equalWidth = true,
                    size = DsSlidingSelectorSize.Slim,
                )
            }
            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(AgclioDesign.spacing.md),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.video_link_input_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    DsButton(
                        text = stringResource(R.string.video_link_paste),
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clipText = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            if (clipText.isNotBlank()) rawInput = clipText
                        },
                        kind = DsButtonKind.TEXT,
                        size = DsButtonSize.COMPACT,
                        enabled = !isWorking,
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp),
                ) {
                    if (rawInput.isEmpty()) {
                        Text(
                            text = stringResource(R.string.video_link_input_placeholder),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                        )
                    }
                    BasicTextField(
                        value = rawInput,
                        onValueChange = {
                            rawInput = it
                            if (phase is LinkImportPhase.Failed) phase = LinkImportPhase.Idle
                        },
                        enabled = !isWorking,
                        maxLines = 4,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            when (val current = phase) {
                is LinkImportPhase.Sniffing -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                        ) {
                            DsBlockScanIndicator(
                                color = MaterialTheme.colorScheme.onSurface,
                                blockCount = 5,
                            )
                            Text(
                                text = stringResource(R.string.video_link_sniffing),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        DsButton(
                            text = if (expandWebView) stringResource(R.string.video_link_collapse_page) else stringResource(R.string.video_link_expand_page),
                            onClick = { expandWebView = !expandWebView },
                            kind = DsButtonKind.TEXT,
                            size = DsButtonSize.COMPACT,
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(if (expandWebView) 320.dp else 120.dp)
                            .clip(DsSquircleShape(AgclioDesign.radii.md))
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                    ) {
                        AndroidView(
                            factory = { ctx ->
                                val wv = WebView(ctx).apply {
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    settings.mediaPlaybackRequiresUserGesture = false
                                    CookieManager.getInstance().setAcceptCookie(true)
                                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                                    webChromeClient = WebChromeClient()
                                    webViewClient = object : RendererSafeWebViewClient({
                                        if (phase === current) {
                                            sniffHandled.set(false)
                                            phase = LinkImportPhase.Failed(context.getString(R.string.interactive_ui_view_renderer_error))
                                        }
                                    }) {
                                        override fun shouldInterceptRequest(
                                            view: WebView?,
                                            request: WebResourceRequest?,
                                        ): WebResourceResponse? {
                                            val candidate = request?.url?.toString().orEmpty()
                                            if (isActive && candidate.startsWith("http") &&
                                                LinkMediaImporter.looksLikeDirectVideoUrl(candidate) &&
                                                sniffHandled.compareAndSet(false, true)
                                            ) {
                                                val pageReferer = current.pageUrl
                                                val cookie = mergeCookies(candidate, pageReferer)
                                                val ua = request?.requestHeaders
                                                    ?.entries
                                                    ?.firstOrNull { it.key.equals("user-agent", ignoreCase = true) }
                                                    ?.value
                                                scope.launch(Dispatchers.Main) {
                                                    if (!isActive || phase !== current) return@launch
                                                    stopLoading()
                                                    startDownload(
                                                        mediaUrl = candidate,
                                                        referer = pageReferer,
                                                        userAgent = ua,
                                                        cookieHeader = cookie,
                                                    )
                                                }
                                            }
                                            return super.shouldInterceptRequest(view, request)
                                        }

                                        override fun onPageFinished(view: WebView?, url: String?) {
                                            super.onPageFinished(view, url)
                                            if (!isActive || sniffHandled.get() || view == null) return
                                            val js = """
                                                (function() {
                                                  var v = document.querySelector('video');
                                                  if (v && v.currentSrc && v.currentSrc.indexOf('http') === 0) return v.currentSrc;
                                                  if (v && v.src && v.src.indexOf('http') === 0) return v.src;
                                                  var s = document.querySelector('video source');
                                                  if (s && s.src && s.src.indexOf('http') === 0) return s.src;
                                                  var m = document.querySelector('meta[property="og:video"], meta[property="og:video:url"]');
                                                  if (m && m.content && m.content.indexOf('http') === 0) return m.content;
                                                  return '';
                                                })();
                                            """.trimIndent()
                                            view.evaluateJavascript(js) { rawResult ->
                                                if (!isActive || phase !== current) return@evaluateJavascript
                                                val cleaned = rawResult
                                                    ?.trim()
                                                    ?.removeSurrounding("\"")
                                                    ?.replace("\\u0026", "&")
                                                    ?.replace("\\/", "/")
                                                    .orEmpty()
                                                if (cleaned.startsWith("http") &&
                                                    !LinkMediaImporter.isUnsupportedStreamingManifest(cleaned) &&
                                                    sniffHandled.compareAndSet(false, true)
                                                ) {
                                                    val pageUrl = url ?: current.pageUrl
                                                    val cookie = mergeCookies(cleaned, pageUrl)
                                                    val ua = view.settings.userAgentString
                                                    scope.launch(Dispatchers.Main) {
                                                        if (!isActive || phase !== current) return@launch
                                                        view.stopLoading()
                                                        startDownload(
                                                            mediaUrl = cleaned,
                                                            referer = pageUrl,
                                                            userAgent = ua,
                                                            cookieHeader = cookie,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    loadUrl(current.pageUrl)
                                }
                                PreviewWebViewHost(ctx, wv)
                            },
                            onRelease = { host ->
                                host.mountedWebView()?.let { view ->
                                    (view.webViewClient as? RendererSafeWebViewClient)?.retire()
                                    host.releaseWebView()
                                    view.onPause()
                                    view.webChromeClient = null
                                    view.clearHistory()
                                    ChatWebViewCache.destroyView(view)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    DsButton(
                        text = stringResource(R.string.video_link_cancel_sniff),
                        onClick = { phase = LinkImportPhase.Idle },
                        kind = DsButtonKind.SECONDARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                is LinkImportPhase.Downloading -> {
                    if (current.progress != null) {
                        DsProgress(
                            progress = current.progress,
                            label = stringResource(R.string.video_link_downloading_local),
                            showPercent = true,
                        )
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                        ) {
                            DsBlockScanIndicator(
                                color = MaterialTheme.colorScheme.onSurface,
                                blockCount = 5,
                            )
                            Text(
                                text = stringResource(R.string.video_link_downloading_stream),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    DsButton(
                        text = stringResource(R.string.video_link_cancel_download),
                        onClick = ::cancelDownload,
                        kind = DsButtonKind.SECONDARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                is LinkImportPhase.Failed -> {
                    Text(
                        text = current.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    DsButton(
                        text = stringResource(R.string.video_link_retry_parse),
                        onClick = { triggerImport() },
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                LinkImportPhase.Idle -> {
                    DsButton(
                        text = stringResource(R.string.video_link_parse_and_import),
                        onClick = { triggerImport() },
                        kind = DsButtonKind.PRIMARY,
                        enabled = rawInput.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
