package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.render.RenderBundle
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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

private enum class MermaidBodyState {
    DIAGRAM,
    CODE
}

/**
 * Standalone interactive Mermaid diagram component matching InteractiveUiView's interaction model:
 * a clean header-free diagram canvas on top, paired with a compact floating bottom capsule bar
 * (tap title to open fullscreen, quick copy, and overflow menu for source view).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MermaidDiagramView(
    code: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()
    val scheme = MaterialTheme.colorScheme
    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Diagram, 1 = Code
    var isCopied by remember { mutableStateOf(false) }
    var isFullscreen by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(isCopied) {
        if (isCopied) {
            delay(2500)
            isCopied = false
        }
    }

    val mermaidSrc = RenderBundle.MERMAID_CDN
    val themeColors = remember(
        isDark,
        scheme.primary,
        scheme.surfaceContainerLow,
        scheme.onSurface,
        scheme.onSurfaceVariant
    ) {
        MermaidThemeColors.fromScheme(
            dark = isDark,
            accent = scheme.primary,
            surface = scheme.surfaceContainerLow,
            ink = scheme.onSurface,
            mutedInk = scheme.onSurfaceVariant
        )
    }
    val htmlContent = remember(code, isDark, mermaidSrc, themeColors) {
        mermaidDocument(code, isDark, mermaidSrc, themeColors)
    }

    val copyCode: () -> Unit = {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("Mermaid Diagram", code)
        clipboard.setPrimaryClip(clip)
        isCopied = true
        AppToastHelper.showToast(
            context.getString(R.string.markdown_content_diagram_copied),
            ChatToastType.SUCCESS
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = AgclioDesign.spacing.xs)
    ) {
        val bodyState = if (selectedTab == 0) MermaidBodyState.DIAGRAM else MermaidBodyState.CODE
        DsMorphingContent(
            targetState = bodyState,
            modifier = Modifier.fillMaxWidth(),
            direction = { from, to ->
                when {
                    from == MermaidBodyState.DIAGRAM && to == MermaidBodyState.CODE -> 1
                    from == MermaidBodyState.CODE && to == MermaidBodyState.DIAGRAM -> -1
                    else -> 0
                }
            },
            label = "mermaid_inline_body"
        ) { state ->
            when (state) {
                MermaidBodyState.DIAGRAM -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(scheme.surfaceContainerLow)
                    ) {
                        MermaidCanvas(htmlContent)
                    }
                }
                MermaidBodyState.CODE -> {
                    CodeBlock(code = code, language = "mermaid")
                }
            }
        }

        MermaidBottomBar(
            title = stringResource(R.string.markdown_content_mermaid_diagram),
            isCodeView = selectedTab == 1,
            isCopied = isCopied,
            menuExpanded = menuExpanded,
            onMenuExpandedChange = { menuExpanded = it },
            onOpenFullscreen = { isFullscreen = true },
            onToggleCodeView = { selectedTab = if (selectedTab == 1) 0 else 1 },
            onCopyCode = copyCode
        )
    }

    if (isFullscreen) {
        MermaidFullscreenDialog(
            code = code,
            htmlContent = htmlContent,
            onDismiss = { isFullscreen = false }
        )
    }
}

@Composable
private fun MermaidBottomBar(
    title: String,
    isCodeView: Boolean,
    isCopied: Boolean,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    onOpenFullscreen: () -> Unit,
    onToggleCodeView: () -> Unit,
    onCopyCode: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val barShape = RoundedCornerShape(14.dp)
    val itemShape = RoundedCornerShape(10.dp)
    val badgeShape = RoundedCornerShape(7.dp)

    // Unified capsule bar matching InteractiveUiBottomBar: tap left title area to open fullscreen,
    // right side holds quick Copy + overflow menu.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .heightIn(min = 42.dp)
            .clip(barShape)
            .background(scheme.surfaceContainerLow)
            .border(
                width = AgclioDesign.borders.hairline,
                color = scheme.outlineVariant.copy(alpha = 0.42f),
                shape = barShape
            )
            .padding(horizontal = 5.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(itemShape)
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.interactive_ui_view_open_fullscreen),
                    onClick = onOpenFullscreen
                )
                .padding(start = 5.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(badgeShape)
                    .background(scheme.surface)
                    .border(
                        width = AgclioDesign.borders.hairline,
                        color = scheme.outlineVariant.copy(alpha = 0.4f),
                        shape = badgeShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Branch,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(13.dp)
                )
            }
            Text(
                text = title,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = DsRoundedIcons.External,
                contentDescription = null,
                tint = scheme.onSurfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier.size(13.dp)
            )
        }

        Box(
            modifier = Modifier
                .width(1.dp)
                .height(16.dp)
                .background(scheme.outlineVariant.copy(alpha = 0.45f))
        )

        Row(
            modifier = Modifier
                .clip(itemShape)
                .clickable(
                    role = Role.Button,
                    onClick = onCopyCode
                )
                .padding(horizontal = 9.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = if (isCopied) DsRoundedIcons.Check else DsIconKind.Copy.vector,
                contentDescription = null,
                tint = if (isCopied) QuotaGreen else scheme.onSurface,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = stringResource(if (isCopied) R.string.code_block_copied else R.string.copy_text),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (isCopied) QuotaGreen else scheme.onSurface
            )
        }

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
                    text = { Text(stringResource(R.string.code_block_fullscreen)) },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Fullscreen,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    onClick = {
                        onMenuExpandedChange(false)
                        onOpenFullscreen()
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
                        onMenuExpandedChange(false)
                        onCopyCode()
                    }
                )
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MermaidFullscreenDialog(
    code: String,
    htmlContent: String,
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
                    title = stringResource(R.string.markdown_content_mermaid_diagram_2),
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
                        DsCircleIconButton(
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
            // Fullscreen Content
            DsSegmentedContent(
                selected = selectedTab,
                indexOf = { it },
                modifier = Modifier.fillMaxSize(),
                label = "mermaid_fullscreen_tab"
            ) { tab ->
                if (tab == 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                    ) {
                        AndroidView(
                            factory = { ctx ->
                                ChatWebViewCache.ensureWholeDocumentDrawEnabled()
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
    DsSlidingSelector(
        options = listOf(
            DsSegmentOption(0, stringResource(R.string.markdown_content_diagram)),
            DsSegmentOption(1, stringResource(R.string.code_block_code))
        ),
        selected = selected,
        onSelect = onSelect,
        border = null,
        indicatorBorderColor = Color.Transparent,
        contentPadding = PaddingValues(2.dp),
        itemSpacing = 2.dp,
        itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        textStyle = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp)
    )
}
