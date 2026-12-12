package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsFullScreenDialog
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.key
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
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(AppColors.dangerContainer.copy(alpha = 0.65f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = DsRoundedIcons.Error,
            contentDescription = null,
            tint = AppColors.danger,
            modifier = Modifier.size(16.dp)
        )
        Text(
            text = error,
            fontSize = 12.sp,
            color = AppColors.danger,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        DsButton(
            text = stringResource(R.string.interactive_ui_view_copy_error),
            onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Preview Error", error))
                AppToastHelper.showToast(context.getString(R.string.interactive_ui_view_copied_error))
            },
            kind = DsButtonKind.TEXT,
            size = DsButtonSize.COMPACT
        )
    }
}

@Composable
internal fun InteractiveUiBottomBar(
    title: String,
    showLiveBadge: Boolean,
    hasHtml: Boolean,
    isCodeView: Boolean,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    onDownloadHtml: () -> Unit,
    onOpenFullscreen: () -> Unit,
    onToggleCodeView: () -> Unit,
    onRestartApp: () -> Unit,
    onCopyCode: () -> Unit,
    extraMenuActions: List<InteractiveUiMenuAction>
) {
    val scheme = MaterialTheme.colorScheme
    // Single-row bottom capsule bar: left = Live badge + subtle title, right = Download | Fullscreen | More
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (showLiveBadge) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                        .background(AppColors.successContainer)
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(AppColors.success)
                    )
                    Text(
                        text = stringResource(R.string.interactive_ui_view_live_badge),
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = AppColors.success
                    )
                }
            }
            Text(
                text = title,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurfaceVariant.copy(alpha = 0.8f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        val capsuleShape = RoundedCornerShape(AgclioDesign.radii.pill)
        Row(
            modifier = Modifier
                .clip(capsuleShape)
                .background(scheme.surfaceContainerHigh)
                .border(
                    width = AgclioDesign.borders.hairline,
                    color = scheme.outlineVariant.copy(alpha = 0.45f),
                    shape = capsuleShape
                )
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(
                modifier = Modifier
                    .clip(capsuleShape)
                    .clickable(
                        enabled = hasHtml,
                        role = Role.Button,
                        onClick = onDownloadHtml
                    )
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Download,
                    contentDescription = null,
                    tint = scheme.onSurface,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = stringResource(R.string.interactive_ui_view_download),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface
                )
            }

            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(14.dp)
                    .background(scheme.outlineVariant.copy(alpha = 0.45f))
            )

            DsIconButton(
                icon = DsRoundedIcons.Fullscreen,
                label = stringResource(R.string.interactive_ui_view_open_fullscreen),
                onClick = onOpenFullscreen,
                modifier = Modifier.size(28.dp),
                tint = scheme.onSurfaceVariant,
                iconSize = 16.dp
            )

            Box {
                DsIconButton(
                    icon = DsRoundedIcons.MoreHorizontal,
                    label = stringResource(R.string.interactive_ui_view_more_actions),
                    onClick = { onMenuExpandedChange(true) },
                    modifier = Modifier.size(28.dp),
                    tint = scheme.onSurfaceVariant,
                    iconSize = 16.dp
                )

                DsAnchoredPopup(
                    expanded = menuExpanded,
                    onDismissRequest = { onMenuExpandedChange(false) },
                    fitContent = true,
                    preferAbove = true
                ) {
                    DsActionItem(
                        text = {
                            Text(
                                stringResource(
                                    if (isCodeView) R.string.interactive_ui_view_back_to_preview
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
                            onMenuExpandedChange(false)
                            onToggleCodeView()
                        }
                    )
                    DsActionItem(
                        text = { Text(stringResource(R.string.interactive_ui_view_restart_app)) },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        onClick = {
                            onMenuExpandedChange(false)
                            onRestartApp()
                        }
                    )
                    if (hasHtml) {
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
                                onMenuExpandedChange(false)
                                onCopyCode()
                            }
                        )
                    }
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
                                    onMenuExpandedChange(false)
                                    action.onClick()
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun InteractiveUiFullscreenDialog(
    title: String,
    fullscreenHtml: String,
    baseUrl: String,
    allowLocalFileAccess: Boolean,
    reloadKey: Int,
    isDark: Boolean,
    onDownloadHtml: () -> Unit,
    onRestartApp: () -> Unit,
    onError: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    DsFullScreenDialog(
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = scheme.background
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = scheme.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(scheme.surface)
                        .statusBarsPadding()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Touch,
                            contentDescription = null,
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DsIconButton(
                            icon = DsRoundedIcons.Download,
                            label = stringResource(R.string.interactive_ui_view_download),
                            onClick = onDownloadHtml,
                            tint = scheme.onSurface
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Refresh,
                            label = stringResource(R.string.interactive_ui_view_restart_app),
                            onClick = onRestartApp,
                            tint = scheme.onSurface
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.FullscreenExit,
                            label = stringResource(R.string.interactive_ui_view_exit_fullscreen),
                            onClick = onDismiss,
                            tint = scheme.onSurfaceVariant
                        )
                    }
                }

                DsHairlineDivider()

                InteractiveWebCanvas(
                    html = fullscreenHtml,
                    baseUrl = baseUrl,
                    allowFileAccess = allowLocalFileAccess,
                    reloadKey = reloadKey,
                    isDark = isDark,
                    fill = true,
                    onError = onError,
                    modifier = Modifier.weight(1f)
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
        key(isDark) {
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
        }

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
