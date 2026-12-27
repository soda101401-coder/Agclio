package ai.antigem.ui.video

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import ai.antigem.core.resources.R
import ai.antigem.core.video.LinkMediaImporter
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBlockScanIndicator
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSheetHeightPolicy
import ai.antigem.ui.designsystem.DsSnapBottomSheet
import ai.antigem.ui.designsystem.DsSquircleShape
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.dsGroupedCardColor
import kotlinx.coroutines.Dispatchers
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
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var rawInput by remember { mutableStateOf("") }
    var phase by remember { mutableStateOf<LinkImportPhase>(LinkImportPhase.Idle) }
    var expandWebView by remember { mutableStateOf(false) }
    val sniffHandled = remember { AtomicBoolean(false) }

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

    fun startDownload(
        mediaUrl: String,
        referer: String?,
        userAgent: String?,
        cookieHeader: String?,
    ) {
        phase = LinkImportPhase.Downloading(progress = 0f)
        scope.launch {
            runCatching {
                LinkMediaImporter.downloadVideo(
                    context = context,
                    mediaUrl = mediaUrl,
                    referer = referer,
                    userAgent = userAgent,
                    cookieHeader = cookieHeader,
                    onProgress = { fraction ->
                        phase = LinkImportPhase.Downloading(progress = fraction)
                    },
                )
            }.onSuccess { file ->
                onImported(Uri.fromFile(file))
            }.onFailure { err ->
                sniffHandled.set(false)
                phase = LinkImportPhase.Failed(err.message ?: "视频下载失败，请检查链接或重试")
            }
        }
    }

    fun triggerImport() {
        val url = LinkMediaImporter.extractFirstUrl(rawInput)
        if (url == null) {
            phase = LinkImportPhase.Failed("未识别到有效链接，请粘贴包含 http 或 https 的分享文案")
            return
        }
        if (LinkMediaImporter.isUnsupportedStreamingManifest(url)) {
            phase = LinkImportPhase.Failed("当前链接是分段流媒体（HLS/DASH），暂不支持直链保存，请先下载 MP4 或从相册导入")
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
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = AgclioDesign.sizes.sheetHeaderMinHeight)
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.xs),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "从链接导入",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!isWorking) {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.accounts_ui_close),
                    onClick = dismiss,
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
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
                        text = "视频链接或分享文案",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    DsButton(
                        text = "粘贴",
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
                            text = "直接粘贴分享链接，自动识别并本地下载",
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
                                text = "正在页面中解析视频流…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        DsButton(
                            text = if (expandWebView) "收起页面" else "需要验证点此展开",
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
                                WebView(ctx).apply {
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    settings.mediaPlaybackRequiresUserGesture = false
                                    CookieManager.getInstance().setAcceptCookie(true)
                                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                                    webChromeClient = WebChromeClient()
                                    webViewClient = object : WebViewClient() {
                                        override fun shouldInterceptRequest(
                                            view: WebView?,
                                            request: WebResourceRequest?,
                                        ): WebResourceResponse? {
                                            val candidate = request?.url?.toString().orEmpty()
                                            if (candidate.startsWith("http") &&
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
                                            if (sniffHandled.get() || view == null) return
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
                            },
                            onRelease = { view ->
                                view.stopLoading()
                                view.destroy()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    DsButton(
                        text = "取消解析",
                        onClick = { phase = LinkImportPhase.Idle },
                        kind = DsButtonKind.SECONDARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                is LinkImportPhase.Downloading -> {
                    if (current.progress != null) {
                        DsProgress(
                            progress = current.progress,
                            label = "正在下载到本地…",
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
                                text = "正在流式下载视频…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                is LinkImportPhase.Failed -> {
                    Text(
                        text = current.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    DsButton(
                        text = "重新解析并导入",
                        onClick = { triggerImport() },
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                LinkImportPhase.Idle -> {
                    DsButton(
                        text = "解析并导入",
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
