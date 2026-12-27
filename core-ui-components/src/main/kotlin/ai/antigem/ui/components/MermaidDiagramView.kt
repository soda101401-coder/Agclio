package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.render.RenderBundle
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.DsTopBarSelector
import ai.antigem.ui.designsystem.dsGroupedCardColor
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay

/**
 * Standalone Mermaid diagram card aligned with A2UI's static [DsCard] frame (`cardGroup` 26dp)
 * and InteractiveUiView's clean bottom fade-open overlay (primary Fullscreen pill on right;
 * Diagram/Code toggle, Copy, and Zoom controls live in the fullscreen viewer).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MermaidDiagramView(
    code: String,
    modifier: Modifier = Modifier
) {
    val isDark = isAppInDarkTheme()
    val scheme = MaterialTheme.colorScheme
    val cardColor = dsGroupedCardColor()
    val blockColor = if (isDark) scheme.surfaceContainerHigh else scheme.surfaceContainerLow
    val fallbackTitle = stringResource(R.string.markdown_content_mermaid_diagram)
    val resolvedTitle = remember(code, fallbackTitle) { resolveMermaidTitle(code, fallbackTitle) }
    var isFullscreen by remember { mutableStateOf(false) }
    var isOverflowing by remember(code) { mutableStateOf(false) }
    var canHorizontalScroll by remember(code) { mutableStateOf(false) }

    val mermaidSrc = RenderBundle.MERMAID_CDN
    val themeColors = remember(
        isDark,
        cardColor,
        blockColor,
        scheme.onSurface,
        scheme.onSurfaceVariant
    ) {
        MermaidThemeColors.fromScheme(
            dark = isDark,
            surface = cardColor,
            blockSurface = blockColor,
            ink = scheme.onSurface,
            mutedInk = scheme.onSurfaceVariant
        )
    }
    val inlineHtmlContent = remember(code, isDark, mermaidSrc, themeColors) {
        mermaidDocument(
            code = code,
            dark = isDark,
            scriptUrl = mermaidSrc,
            colors = themeColors,
            inlineMobileLayout = true
        )
    }
    val fullscreenHtmlContent = remember(code, isDark, mermaidSrc, themeColors) {
        mermaidDocument(
            code = code,
            dark = isDark,
            scriptUrl = mermaidSrc,
            colors = themeColors,
            inlineMobileLayout = false
        )
    }

    DsCard(
        modifier = modifier.padding(vertical = AgclioDesign.spacing.xs),
        containerColor = cardColor,
        cornerRadius = AgclioDesign.radii.cardGroup,
        contentPadding = PaddingValues(0.dp),
        flat = true
    ) {
        // Keep AndroidView(WebView) in a fixed slot so overflow transitions never remount it.
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(modifier = Modifier.fillMaxWidth()) {
                MermaidCanvas(
                    html = inlineHtmlContent,
                    onOverflowChanged = { isOverflowing = it },
                    onHorizontalScrollableChanged = { canHorizontalScroll = it }
                )

                if (canHorizontalScroll) {
                    Box(modifier = Modifier.matchParentSize()) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .width(28.dp)
                                .fillMaxHeight()
                                .background(
                                    Brush.horizontalGradient(
                                        colors = listOf(Color.Transparent, cardColor.copy(alpha = 0.92f))
                                    )
                                )
                        )
                    }
                }

                if (isOverflowing) {
                    MermaidPreviewFooterBar(
                        title = resolvedTitle,
                        cardColor = cardColor,
                        overflowFade = true,
                        onOpenFullscreen = { isFullscreen = true },
                        modifier = Modifier.align(Alignment.BottomCenter)
                    )
                }
            }

            if (!isOverflowing) {
                DsHairlineDivider()
                MermaidPreviewFooterBar(
                    title = resolvedTitle,
                    cardColor = cardColor,
                    overflowFade = false,
                    onOpenFullscreen = { isFullscreen = true }
                )
            }
        }
    }

    if (isFullscreen) {
        MermaidFullscreenDialog(
            code = code,
            htmlContent = fullscreenHtmlContent,
            title = resolvedTitle,
            onDismiss = { isFullscreen = false }
        )
    }
}

/**
 * Single-line footer aligned with [InteractiveUiPreviewFooterOverlay] (`0becb3650`):
 * resolved title on the left (no redundant second-line subtitle) and a single Fullscreen pill on
 * the right. Uses the 5-stop bottom fade overlay only when the diagram actually overflows inline.
 */
@Composable
private fun MermaidPreviewFooterBar(
    title: String,
    cardColor: Color,
    overflowFade: Boolean,
    onOpenFullscreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val barModifier = if (overflowFade) {
        modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    0.00f to Color.Transparent,
                    0.28f to cardColor.copy(alpha = 0.35f),
                    0.52f to cardColor.copy(alpha = 0.86f),
                    0.74f to cardColor,
                    1.00f to cardColor,
                )
            )
            .padding(start = 16.dp, end = 14.dp, top = 34.dp, bottom = 10.dp)
    } else {
        modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 14.dp, top = 9.dp, bottom = 10.dp)
    }
    val pillBg = if (overflowFade) scheme.primary else scheme.surfaceContainerHigh
    val pillFg = if (overflowFade) scheme.onPrimary else scheme.onSurface

    Row(
        modifier = barModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = title,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )

        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(pillBg)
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
                color = pillFg,
                maxLines = 1
            )
            Icon(
                imageVector = DsRoundedIcons.External,
                contentDescription = null,
                tint = pillFg,
                modifier = Modifier.size(13.dp)
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MermaidFullscreenDialog(
    code: String,
    htmlContent: String,
    title: String? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var selectedTab by remember { mutableIntStateOf(0) }
    var isCopied by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<android.webkit.WebView?>(null) }

    LaunchedEffect(isCopied) {
        if (isCopied) {
            delay(2500)
            isCopied = false
        }
    }

    DsFullScreenDialog(
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = MaterialTheme.colorScheme.background
    ) {
        // ui-native: WebView/canvas surface must not be obscured by overlaid top bar
        DsPageFrame(
            containerColor = MaterialTheme.colorScheme.background,
            overlayHeader = false,
            header = {
                DsTopBar(
                    title = title ?: stringResource(R.string.markdown_content_mermaid_diagram_2),
                    navigationIcon = DsRoundedIcons.Close,
                    navigationDescription = stringResource(R.string.accounts_ui_close),
                    onNavigateBack = onDismiss,
                    centerContent = {
                        MermaidViewSelector(
                            selected = selectedTab,
                            onSelect = { selectedTab = it }
                        )
                    },
                    containerColor = MaterialTheme.colorScheme.background,
                    actions = {
                        DsTopBarIconButton(
                            icon = if (isCopied) DsRoundedIcons.Check else DsIconKind.Copy.vector,
                            contentDescription = stringResource(
                                if (isCopied) R.string.code_block_copied else R.string.copy_text
                            ),
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val clip = ClipData.newPlainText("Mermaid Diagram", code)
                                clipboard.setPrimaryClip(clip)
                                isCopied = true
                                AppToastHelper.showToast(
                                    context.getString(R.string.markdown_content_diagram_copied),
                                    ChatToastType.SUCCESS
                                )
                            },
                            contentColor = if (isCopied) QuotaGreen else MaterialTheme.colorScheme.onSurface
                        )
                    }
                )
            }
        ) {
            // Fullscreen Content (keep AndroidView(WebView) out of AnimatedContent)
            if (selectedTab == 0) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    AndroidView(
                        factory = { ctx ->
                            android.webkit.WebView(ctx).apply {
                                layoutParams = android.view.ViewGroup.LayoutParams(
                                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                                setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
                                isVerticalScrollBarEnabled = true
                                isHorizontalScrollBarEnabled = true
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.loadWithOverviewMode = true
                                settings.useWideViewPort = true
                                settings.setSupportZoom(true)
                                settings.builtInZoomControls = true
                                settings.displayZoomControls = false
                                webViewClient = RenderBundle.webViewClient(allowNetwork = true)
                                webViewRef = this
                                tag = htmlContent
                                loadDataWithBaseURL(
                                    "https://cdn.jsdelivr.net",
                                    htmlContent,
                                    "text/html",
                                    "UTF-8",
                                    null
                                )
                            }
                        },
                        update = { webView ->
                            webViewRef = webView
                            if (webView.tag != htmlContent) {
                                webView.tag = htmlContent
                                webView.loadDataWithBaseURL(
                                    "https://cdn.jsdelivr.net",
                                    htmlContent,
                                    "text/html",
                                    "UTF-8",
                                    null
                                )
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                    val zoomOutDesc = stringResource(R.string.markdown_content_zoom_out)
                    val zoomInDesc = stringResource(R.string.markdown_content_zoom_in)
                    val resetZoomDesc = stringResource(R.string.full_screen_image_dialog_reset_zoom)
                    DsTopBarActionCapsule(
                        actions = listOf(
                            DsTopBarCapsuleAction(
                                icon = DsRoundedIcons.ZoomOut,
                                contentDescription = zoomOutDesc,
                                onClick = { webViewRef?.zoomOut() }
                            ),
                            DsTopBarCapsuleAction(
                                icon = DsRoundedIcons.ZoomIn,
                                contentDescription = zoomInDesc,
                                onClick = { webViewRef?.zoomIn() }
                            ),
                            DsTopBarCapsuleAction(
                                icon = DsRoundedIcons.Refresh,
                                contentDescription = resetZoomDesc,
                                onClick = {
                                    webViewRef?.loadDataWithBaseURL(
                                        "https://cdn.jsdelivr.net",
                                        htmlContent,
                                        "text/html",
                                        "UTF-8",
                                        null
                                    )
                                }
                            )
                        ),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(bottom = AgclioDesign.spacing.md)
                    )
                }
            } else {
                MermaidSource(code, Modifier.fillMaxSize().verticalScroll(rememberScrollState()))
            }
        }
    }
}

@Composable
private fun MermaidSource(code: String, modifier: Modifier) {
    Box(
        modifier
            .background(AppColors.codeBg)
            .horizontalScroll(rememberScrollState())
            .padding(14.dp)
    ) {
        SelectionContainer {
            Text(
                text = code,
                color = AppColors.codeText,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.5.sp,
                lineHeight = 20.sp,
                softWrap = false
            )
        }
    }
}

@Composable
private fun MermaidViewSelector(selected: Int, onSelect: (Int) -> Unit) {
    DsTopBarSelector(
        options = listOf(
            DsSegmentOption(0, stringResource(R.string.markdown_content_diagram)),
            DsSegmentOption(1, stringResource(R.string.code_block_code))
        ),
        selected = selected,
        onSelect = onSelect
    )
}
