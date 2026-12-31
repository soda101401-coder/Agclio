package com.agclio.ui.video

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.agclio.core.video.TrendDomExtractor
import com.agclio.core.video.TrendSnapshotSummary
import com.agclio.core.video.VideoBridgeClient
import com.agclio.theme.AgclioDesign
import com.agclio.core.resources.R
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatWebViewCache
import com.agclio.ui.components.PreviewWebViewHost
import com.agclio.ui.components.RendererSafeWebViewClient
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetHeightPolicy
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.dsGroupedCardColor
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class TrendQuickSite(
    val label: String,
    val url: String,
    val preferDesktopUa: Boolean = false,
)

private val QUICK_TREND_SITES = listOf(
    TrendQuickSite("抖音热点宝", "https://douhot.douyin.com/", preferDesktopUa = true),
    TrendQuickSite("小红书", "https://www.xiaohongshu.com/explore", preferDesktopUa = false),
    TrendQuickSite("B站热门", "https://www.bilibili.com/v/popular/all", preferDesktopUa = false),
    TrendQuickSite("YouTube", "https://www.youtube.com/feed/trending", preferDesktopUa = false),
    TrendQuickSite("TikTok", "https://www.tiktok.com/explore", preferDesktopUa = false),
)

private const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private enum class TrendSheetTab {
    BROWSER,
    CAPTURED,
}

/**
 * Built-in Trend Browser sheet:
 * - Preserves logged-in browser sessions (via Android CookieManager) for any creator hotspot site
 * - Supports desktop UA toggle & pinch zoom (ideal for web-first dashboards like Douyin Hotspots)
 * - Extracts rendered DOM items on demand into Rust `local-bridge` (`POST /api/video/trends`)
 * - Hands captured snapshots directly to Agclio's `video-trend` + `video-edit` agent workflow
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun VideoTrendBrowserSheet(
    activePlanId: String?,
    activeFileName: String?,
    onSubmitToAi: ((String) -> Unit)?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bridgeClient = remember(context) { VideoBridgeClient(context) }

    var activeTab by remember { mutableStateOf(TrendSheetTab.BROWSER) }
    var currentUrl by remember { mutableStateOf(QUICK_TREND_SITES.first().url) }
    var urlInput by remember { mutableStateOf(QUICK_TREND_SITES.first().url) }
    var currentTitle by remember { mutableStateOf(QUICK_TREND_SITES.first().label) }
    var nicheNote by remember { mutableStateOf("") }
    var desktopMode by remember { mutableStateOf(QUICK_TREND_SITES.first().preferDesktopUa) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var isCapturing by remember { mutableStateOf(false) }
    var isLoadingSnapshots by remember { mutableStateOf(false) }
    var snapshots by remember { mutableStateOf<List<TrendSnapshotSummary>>(emptyList()) }
    var lastCaptured by remember { mutableStateOf<TrendSnapshotSummary?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var defaultMobileUa by remember { mutableStateOf<String?>(null) }
    var renderGeneration by remember { mutableIntStateOf(0) }

    fun refreshSnapshots() {
        scope.launch {
            isLoadingSnapshots = true
            runCatching { bridgeClient.listTrends() }
                .onSuccess { snapshots = it }
            isLoadingSnapshots = false
        }
    }

    LaunchedEffect(Unit) {
        refreshSnapshots()
    }

    fun navigateTo(url: String, preferDesktop: Boolean? = null) {
        val normalized = TrendDomExtractor.normalizeInputUrl(url) ?: run {
            AppToastHelper.showToast("请输入有效的网页地址", ChatToastType.ERROR)
            return
        }
        val nextDesktop = preferDesktop ?: desktopMode
        desktopMode = nextDesktop
        currentUrl = normalized
        urlInput = normalized
        activeTab = TrendSheetTab.BROWSER
        webViewRef?.let { wv ->
            wv.settings.userAgentString = if (nextDesktop) DESKTOP_USER_AGENT else defaultMobileUa
            wv.loadUrl(normalized)
        } ?: run { renderGeneration++ }
    }

    fun toggleDesktopUa() {
        val next = !desktopMode
        desktopMode = next
        webViewRef?.let { wv ->
            wv.settings.userAgentString = if (next) DESKTOP_USER_AGENT else defaultMobileUa
            wv.reload()
        } ?: run { renderGeneration++ }
    }

    fun captureCurrentPage() {
        val wv = webViewRef ?: return
        if (isCapturing) return
        isCapturing = true
        val fallbackUrl = wv.url ?: currentUrl
        val fallbackTitle = wv.title ?: currentTitle
        wv.evaluateJavascript(TrendDomExtractor.EXTRACT_PAGE_JS) { rawResult ->
            if (webViewRef !== wv) return@evaluateJavascript
            scope.launch {
                val request = TrendDomExtractor.parseEvaluateJavascriptResult(
                    rawJsResult = rawResult,
                    fallbackUrl = fallbackUrl,
                    fallbackTitle = fallbackTitle,
                    nicheNote = nicheNote,
                )
                runCatching { bridgeClient.captureTrend(request) }
                    .onSuccess { summary ->
                        lastCaptured = summary
                        snapshots = listOf(summary) + snapshots.filterNot { it.snapshotId == summary.snapshotId }
                        AppToastHelper.showToast(
                            "已提取 ${summary.itemCount} 条热点到垂类库",
                            ChatToastType.SUCCESS,
                        )
                    }
                    .onFailure { err ->
                        AppToastHelper.showToast(
                            err.message ?: "当前页面未提取到有效内容，请等页面加载完成后重试",
                            ChatToastType.ERROR,
                        )
                    }
                isCapturing = false
            }
        }
    }

    fun sendSnapshotToAi(summary: TrendSnapshotSummary) {
        val callback = onSubmitToAi
        if (callback == null) {
            AppToastHelper.showToast("当前未连接智能体对话入口", ChatToastType.ERROR)
            return
        }
        val prompt = TrendDomExtractor.buildTrendAnalysisPrompt(
            summary = summary,
            activePlanId = activePlanId,
            activeFileName = activeFileName,
        )
        onDismiss()
        callback(prompt)
    }

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        heightPolicy = DsSheetHeightPolicy.STANDARD,
    ) { _ ->
        DsSheetHeader(
            title = "热点浏览器",
            showDefaultClose = true,
            modifier = Modifier.padding(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                bottom = AgclioDesign.spacing.xs,
            ),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            // Mode switch + quick bookmarks
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DsButton(
                    text = "浏览器",
                    onClick = { activeTab = TrendSheetTab.BROWSER },
                    kind = if (activeTab == TrendSheetTab.BROWSER) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                )
                DsButton(
                    text = "已采集 (${snapshots.size})",
                    onClick = {
                        activeTab = TrendSheetTab.CAPTURED
                        refreshSnapshots()
                    },
                    kind = if (activeTab == TrendSheetTab.CAPTURED) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                )
                Spacer(modifier = Modifier.weight(1f))
                if (activeTab == TrendSheetTab.BROWSER) {
                    DsButton(
                        text = if (desktopMode) "桌面版" else "移动版",
                        onClick = ::toggleDesktopUa,
                        kind = DsButtonKind.TEXT,
                        size = DsButtonSize.COMPACT,
                    )
                }
            }

            if (activeTab == TrendSheetTab.BROWSER) {
                // Quick-launch creator site chips
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                ) {
                    QUICK_TREND_SITES.forEach { site ->
                        val active = currentUrl.startsWith(site.url.removeSuffix("/"))
                        DsButton(
                            text = site.label,
                            onClick = { navigateTo(site.url, preferDesktop = site.preferDesktopUa) },
                            kind = if (active) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                        )
                    }
                }

                // URL bar + navigation controls
                DsCard(
                    containerColor = dsGroupedCardColor(),
                    contentPadding = PaddingValues(
                        horizontal = AgclioDesign.spacing.sm,
                        vertical = AgclioDesign.spacing.xs,
                    ),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Back,
                            contentDescription = "后退",
                            enabled = canGoBack,
                            onClick = { webViewRef?.goBack() },
                        )
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Forward,
                            contentDescription = "前进",
                            enabled = canGoForward,
                            onClick = { webViewRef?.goForward() },
                        )
                        BasicTextField(
                            value = urlInput,
                            onValueChange = { urlInput = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = { navigateTo(urlInput) }),
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 4.dp),
                        )
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Refresh,
                            contentDescription = "刷新",
                            onClick = { webViewRef?.reload() ?: run { renderGeneration++ } },
                        )
                    }
                }

                // Optional vertical niche tag input
                DsCard(
                    containerColor = dsGroupedCardColor(),
                    contentPadding = PaddingValues(
                        horizontal = AgclioDesign.spacing.md,
                        vertical = AgclioDesign.spacing.xs,
                    ),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 24.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (nicheNote.isEmpty()) {
                            Text(
                                text = "可选：标注你的垂类方向（如：数码测评、咖啡探店、独立开发）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = nicheNote,
                            onValueChange = { nicheNote = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                // WebView viewport
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(340.dp)
                        .clip(DsSquircleShape(AgclioDesign.radii.md))
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                ) {
                    key(renderGeneration) {
                        AndroidView(
                            factory = { ctx ->
                                val wv = WebView(ctx).apply {
                                    defaultMobileUa = settings.userAgentString
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    settings.useWideViewPort = true
                                    settings.loadWithOverviewMode = true
                                    settings.builtInZoomControls = true
                                    settings.displayZoomControls = false
                                    settings.mediaPlaybackRequiresUserGesture = true
                                    if (desktopMode) {
                                        settings.userAgentString = DESKTOP_USER_AGENT
                                    }
                                    CookieManager.getInstance().setAcceptCookie(true)
                                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                                    webChromeClient = object : WebChromeClient() {
                                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                            if (view === webViewRef) loadProgress = newProgress
                                        }

                                        override fun onReceivedTitle(view: WebView?, title: String?) {
                                            if (view === webViewRef && !title.isNullOrBlank()) currentTitle = title
                                        }
                                    }
                                    webViewClient = object : RendererSafeWebViewClient({ lost ->
                                        if (webViewRef === lost) {
                                            webViewRef = null
                                            loadProgress = 100
                                            canGoBack = false
                                            canGoForward = false
                                            isCapturing = false
                                            AppToastHelper.showToast(context.getString(R.string.interactive_ui_view_renderer_error), ChatToastType.ERROR)
                                        }
                                    }) {
                                        override fun onPageFinished(view: WebView?, url: String?) {
                                            if (!isActive || webViewRef !== view) return
                                            super.onPageFinished(view, url)
                                            if (!url.isNullOrBlank()) {
                                                currentUrl = url
                                                urlInput = url
                                            }
                                            canGoBack = view?.canGoBack() == true
                                            canGoForward = view?.canGoForward() == true
                                            runCatching { CookieManager.getInstance().flush() }
                                        }
                                    }
                                    webViewRef = this
                                    loadUrl(currentUrl)
                                }
                                PreviewWebViewHost(ctx, wv)
                            },
                            onRelease = { host ->
                                host.mountedWebView()?.let { wv ->
                                    (wv.webViewClient as? RendererSafeWebViewClient)?.retire()
                                    host.releaseWebView()
                                    runCatching { CookieManager.getInstance().flush() }
                                    if (webViewRef === wv) webViewRef = null
                                    ChatWebViewCache.destroyView(wv)
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    if (loadProgress in 1..99) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(AgclioDesign.spacing.xs)
                                .clip(DsSquircleShape(AgclioDesign.radii.sm))
                                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.88f))
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            DsBlockScanIndicator(
                                color = MaterialTheme.colorScheme.onSurface,
                                blockCount = 4,
                            )
                        }
                    }
                }

                // Instant handoff banner after capture
                val recent = lastCaptured
                if (recent != null) {
                    DsCard(
                        containerColor = dsGroupedCardColor(),
                        contentPadding = PaddingValues(AgclioDesign.spacing.sm),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "已采集 ${recent.itemCount} 条 · ${recent.sourceHost}",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                recent.previewTitles.firstOrNull()?.let { first ->
                                    Text(
                                        text = first,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (onSubmitToAi != null) {
                                DsButton(
                                    text = "立即拆解",
                                    onClick = { sendSnapshotToAi(recent) },
                                    kind = DsButtonKind.PRIMARY,
                                    size = DsButtonSize.COMPACT,
                                )
                            }
                        }
                    }
                }

                // Primary capture button
                DsButton(
                    text = if (isCapturing) "正在提取当前页面…" else "提取本页给智能体",
                    onClick = ::captureCurrentPage,
                    kind = DsButtonKind.PRIMARY,
                    enabled = !isCapturing,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                // Captured snapshots library
                if (isLoadingSnapshots && snapshots.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(240.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        DsBlockScanIndicator(
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            blockCount = 5,
                        )
                    }
                } else if (snapshots.isEmpty()) {
                    DsCard(
                        containerColor = dsGroupedCardColor(),
                        contentPadding = PaddingValues(AgclioDesign.spacing.xl),
                    ) {
                        Text(
                            text = "还没有采集的热点快照",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "切回「浏览器」打开抖音热点宝、小红书或 B 站对应垂类页，点「提取本页给智能体」即可保存。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 380.dp),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        items(snapshots, key = { it.snapshotId }) { snap ->
                            TrendSnapshotCard(
                                summary = snap,
                                canSubmitToAi = onSubmitToAi != null,
                                onSubmitToAi = { sendSnapshotToAi(snap) },
                                onOpenSource = { navigateTo(snap.sourceUrl) },
                                onDelete = {
                                    scope.launch {
                                        runCatching { bridgeClient.deleteTrend(snap.snapshotId) }
                                            .onSuccess {
                                                snapshots = snapshots.filterNot { it.snapshotId == snap.snapshotId }
                                                if (lastCaptured?.snapshotId == snap.snapshotId) lastCaptured = null
                                            }
                                            .onFailure {
                                                AppToastHelper.showToast("删除快照失败", ChatToastType.ERROR)
                                            }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrendSnapshotCard(
    summary: TrendSnapshotSummary,
    canSubmitToAi: Boolean,
    onSubmitToAi: () -> Unit,
    onOpenSource: () -> Unit,
    onDelete: () -> Unit,
) {
    val timeLabel = remember(summary.capturedAtMs) {
        if (summary.capturedAtMs <= 0L) "" else {
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(summary.capturedAtMs))
        }
    }
    DsCard(
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(AgclioDesign.spacing.md),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable(onClick = onOpenSource),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = summary.pageTitle.ifBlank { summary.sourceHost },
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val metaParts = buildList {
                    if (summary.sourceHost.isNotBlank()) add(summary.sourceHost)
                    add("${summary.itemCount} 条")
                    summary.nicheNote?.takeIf { it.isNotBlank() }?.let { add(it) }
                    if (timeLabel.isNotBlank()) add(timeLabel)
                }
                Text(
                    text = metaParts.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = DsRoundedIcons.Delete,
                contentDescription = "删除快照",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(20.dp)
                    .clickable(onClick = onDelete),
            )
        }

        if (summary.previewTitles.isNotEmpty()) {
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
            summary.previewTitles.forEach { title ->
                Text(
                    text = "· $title",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (canSubmitToAi) {
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
            DsButton(
                text = "交给智能体拆解",
                onClick = onSubmitToAi,
                kind = DsButtonKind.PRIMARY,
                size = DsButtonSize.COMPACT,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
