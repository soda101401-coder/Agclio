package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private const val INLINE_COLLAPSED_MAX_DP = 520
private const val INLINE_EXPANDED_MAX_DP = 1400

internal class InteractiveUiJsBridge(
    private val context: Context,
    private val onToast: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    var onHeight: ((Int) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    @JavascriptInterface
    fun showToast(message: String) {
        mainHandler.post { onToast(message) }
    }

    @JavascriptInterface
    fun copyToClipboard(text: String) {
        mainHandler.post {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Interactive UI", text)
            clipboard.setPrimaryClip(clip)
            onToast("已复制到剪贴板")
        }
    }

    @JavascriptInterface
    fun onHeight(cssHeight: Int) {
        if (cssHeight > 0) {
            mainHandler.post { onHeight?.invoke(cssHeight) }
        }
    }

    @JavascriptInterface
    fun onError(message: String) {
        val clean = message.trim()
        if (clean.isNotEmpty()) {
            mainHandler.post { onError?.invoke(clean) }
        }
    }
}

private class InteractiveWebPageView(
    context: Context,
    onToast: (String) -> Unit
) : WebView(context) {
    val bridge = InteractiveUiJsBridge(context, onToast)
}

@Composable
internal fun InteractiveUiRuntimeErrorBanner(
    error: String
) {
    val context = LocalContext.current
    DsHintBanner(
        text = error,
        tone = DsStatusTone.DANGER,
        actionLabel = stringResource(R.string.interactive_ui_view_copy_error),
        onAction = {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Preview Error", error))
            AppToastHelper.showToast(context.getString(R.string.interactive_ui_view_copied_error))
        },
        modifier = Modifier.padding(top = AgclioDesign.spacing.xs)
    )
}

/**
 * Clean bottom fade overlay for inline interactive previews:
 * title + subtle status on the left, and a single theme-synced primary Fullscreen pill on the right.
 * Secondary actions (View Source, Download, Copy, Reload) live inside the fullscreen top bar.
 */
@Composable
internal fun InteractiveUiPreviewFooterOverlay(
    title: String,
    showLiveBadge: Boolean,
    onOpenFullscreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    0.0f to Color.Transparent,
                    0.46f to scheme.background.copy(alpha = 0.88f),
                    1.0f to scheme.background.copy(alpha = 0.98f)
                )
            )
            .padding(start = 12.dp, end = 12.dp, top = 28.dp, bottom = 10.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (showLiveBadge) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(AppColors.success)
                    )
                }
                Text(
                    text = title,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = if (showLiveBadge) {
                    stringResource(R.string.interactive_ui_view_live_badge)
                } else {
                    stringResource(R.string.interactive_ui_view_open_fullscreen)
                },
                fontSize = 11.sp,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(scheme.primary)
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.interactive_ui_view_open_fullscreen),
                    onClick = onOpenFullscreen
                )
                .padding(horizontal = 13.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                text = stringResource(R.string.interactive_ui_view_open_fullscreen),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onPrimary,
                maxLines = 1
            )
            Icon(
                imageVector = DsRoundedIcons.External,
                contentDescription = null,
                tint = scheme.onPrimary,
                modifier = Modifier.size(13.dp)
            )
        }
    }
}

@Composable
internal fun InteractiveUiFullscreenDialog(
    title: String,
    fullscreenHtml: String,
    rawHtml: String,
    baseUrl: String,
    allowLocalFileAccess: Boolean,
    reloadKey: Int,
    isDark: Boolean,
    onDownloadHtml: () -> Unit,
    onCopyCode: () -> Unit,
    onRestartApp: () -> Unit,
    extraMenuActions: List<InteractiveUiMenuAction> = emptyList(),
    onError: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    var showCode by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }

    DsFullScreenDialog(
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = scheme.background
    ) {
        // ui-native: WebView/canvas surface must not be obscured by overlaid top bar
        DsPageFrame(
            containerColor = scheme.background,
            overlayHeader = false,
            header = {
                DsTopBar(
                    title = title,
                    navigationIcon = DsRoundedIcons.FullscreenExit,
                    navigationDescription = stringResource(R.string.interactive_ui_view_exit_fullscreen),
                    onNavigateBack = onDismiss,
                    containerColor = scheme.background,
                    actions = {
                        val downloadDesc = stringResource(R.string.interactive_ui_view_download)
                        val restartDesc = stringResource(R.string.interactive_ui_view_restart_app)
                        val moreDesc = stringResource(R.string.interactive_ui_view_more_actions)
                        Box {
                            DsTopBarActionCapsule(
                                actions = listOf(
                                    DsTopBarCapsuleAction(
                                        icon = DsRoundedIcons.Download,
                                        contentDescription = downloadDesc,
                                        onClick = onDownloadHtml
                                    ),
                                    DsTopBarCapsuleAction(
                                        icon = DsRoundedIcons.Refresh,
                                        contentDescription = restartDesc,
                                        onClick = onRestartApp
                                    ),
                                    DsTopBarCapsuleAction(
                                        icon = DsRoundedIcons.MoreHorizontal,
                                        contentDescription = moreDesc,
                                        onClick = { menuExpanded = true }
                                    )
                                )
                            )
                            DsAnchoredPopup(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                                fitContent = true,
                                preferAbove = false
                            ) {
                                DsActionItem(
                                    text = {
                                        Text(
                                            stringResource(
                                                if (showCode) R.string.interactive_ui_view_back_to_preview
                                                else R.string.interactive_ui_view_view_source
                                            )
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = DsRoundedIcons.Code,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        showCode = !showCode
                                    }
                                )
                                DsActionItem(
                                    text = { Text(stringResource(R.string.interactive_ui_view_copy_code)) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = DsRoundedIcons.Copy,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        onCopyCode()
                                    }
                                )
                                if (extraMenuActions.isNotEmpty()) {
                                    DsHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))
                                    extraMenuActions.forEach { action ->
                                        DsActionItem(
                                            text = { Text(action.label) },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = action.icon,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            },
                                            onClick = {
                                                menuExpanded = false
                                                action.onClick()
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                )
            }
        ) {
            if (showCode) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    CodeBlock(code = rawHtml, language = "html", modifier = Modifier.fillMaxSize())
                }
            } else {
                InteractiveWebCanvas(
                    html = fullscreenHtml,
                    baseUrl = baseUrl,
                    allowFileAccess = allowLocalFileAccess,
                    reloadKey = reloadKey,
                    isDark = isDark,
                    fill = true,
                    onError = onError,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun InteractiveWebCanvas(
    html: String,
    baseUrl: String,
    allowFileAccess: Boolean,
    reloadKey: Int,
    isDark: Boolean,
    fill: Boolean,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val kept = !fill
    val cache = LocalChatWebViewCache.current
    val slot = if (kept) keptWebViewSlot("interactive_ui") else null
    val cachedHeight = remember(slot) { slot?.let { cache?.height(it) } }
    var rawHeightDp by remember(slot) { mutableIntStateOf(cachedHeight ?: 120) }
    var expandedInline by remember(slot, reloadKey) { mutableStateOf(false) }
    var measured by remember(slot) { mutableStateOf(cachedHeight != null) }
    val onHeight: (Int) -> Unit = { cssHeight ->
        // The page reports CSS pixels, which are 1:1 dp when loadWithOverviewMode is off.
        val clampedRaw = cssHeight.coerceIn(48, INLINE_EXPANDED_MAX_DP)
        rawHeightDp = clampedRaw
        measured = true
        if (slot != null) cache?.setHeight(slot, clampedRaw)
    }
    // 兜底：JS 没能上报时（脚本报错、被 CSP 拦截）也要让内容可见
    LaunchedEffect(slot, reloadKey) {
        delay(900)
        measured = true
    }

    val isOverflowing = !fill && rawHeightDp > INLINE_COLLAPSED_MAX_DP
    val displayHeightDp = if (expandedInline) {
        rawHeightDp.coerceIn(48, INLINE_EXPANDED_MAX_DP)
    } else {
        rawHeightDp.coerceIn(48, INLINE_COLLAPSED_MAX_DP)
    }

    Box(modifier = if (fill) modifier.fillMaxSize() else modifier.fillMaxWidth()) {
        KeptWebView(
            part = "interactive_ui",
            keep = kept,
            factory = { ctx ->
                InteractiveWebPageView(ctx) { msg ->
                    AppToastHelper.showToast(msg)
                }.apply {
                    setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    isVerticalScrollBarEnabled = fill
                    isHorizontalScrollBarEnabled = false
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        loadWithOverviewMode = fill
                        useWideViewPort = true
                        builtInZoomControls = fill
                        displayZoomControls = false
                        cacheMode = WebSettings.LOAD_NO_CACHE
                        this.allowFileAccess = allowFileAccess
                        allowContentAccess = false
                    }
                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            ChatWebViewCache.onRendererGone(view)
                            return true
                        }
                    }
                    addJavascriptInterface(this.bridge, "antiGemini")
                }
            },
            update = { view ->
                (view as? InteractiveWebPageView)?.bridge?.let {
                    it.onHeight = onHeight
                    it.onError = onError
                }
                view.settings.allowFileAccess = allowFileAccess
                view.settings.loadWithOverviewMode = fill
                val pageKey = "$reloadKey:$isDark:$fill:$baseUrl:${html.hashCode()}:${html.length}"
                if (view.tag != pageKey) {
                    view.tag = pageKey
                    view.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
                } else if (!fill) {
                    view.evaluateJavascript("try{window.__agclioReportHeight&&window.__agclioReportHeight();}catch(e){}", null)
                }
            },
            modifier = if (fill) {
                Modifier.fillMaxSize()
            } else {
                Modifier
                    .fillMaxWidth()
                    .height(displayHeightDp.dp)
                    // 未测量前先隐藏：WebView 仍参与布局以便测量，但用户看不到那次高度跳变
                    .graphicsLayer { alpha = if (measured) 1f else 0f }
            }
        )

        if (isOverflowing && measured && !expandedInline) {
            val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(64.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, scheme.background.copy(alpha = 0.94f))
                        )
                    )
                    .padding(bottom = 10.dp),
                contentAlignment = Alignment.BottomCenter
            ) {
                Box(
                    modifier = Modifier
                        .clip(pillShape)
                        .background(scheme.surfaceContainerHigh)
                        .border(
                            width = AgclioDesign.borders.hairline,
                            color = scheme.outlineVariant.copy(alpha = 0.55f),
                            shape = pillShape
                        )
                        .clickable(role = Role.Button) { expandedInline = true }
                        .padding(horizontal = 12.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = stringResource(R.string.interactive_ui_view_expand_full),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface
                    )
                }
            }
        }
    }
}
