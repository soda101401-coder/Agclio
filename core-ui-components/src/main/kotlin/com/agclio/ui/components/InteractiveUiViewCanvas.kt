package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsFullScreenDialog
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.DsTopBarActionCapsule
import com.agclio.ui.designsystem.DsTopBarCapsuleAction
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.FileProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val INLINE_COLLAPSED_MAX_DP = 520
private const val INLINE_EXPANDED_MAX_DP = 1400

internal fun inlinePreviewHeight(raw: Int, expanded: Boolean): Int =
    raw.coerceIn(48, if (expanded) INLINE_EXPANDED_MAX_DP else INLINE_COLLAPSED_MAX_DP)
private const val FULLSCREEN_SLOW_LOAD_MS = 15_000L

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
            copyPlainTextToClipboard(context, "Preview Error", error, context.getString(R.string.interactive_ui_view_copied_error), ChatToastType.INFO)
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
    modifier: Modifier = Modifier,
    badgeText: String? = null,
    badgeColor: Color = AppColors.success,
    actionLabel: String? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val fadeBase = if (com.agclio.theme.isAppInDarkTheme()) scheme.background else scheme.surfaceContainerLow
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    0.00f to Color.Transparent,
                    0.28f to fadeBase.copy(alpha = 0.35f),
                    0.52f to fadeBase.copy(alpha = 0.86f),
                    0.74f to fadeBase,
                    1.00f to fadeBase,
                )
            )
            .padding(start = 14.dp, end = 14.dp, top = 34.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (showLiveBadge) {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(badgeColor.copy(alpha = 0.12f))
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(badgeColor)
                    )
                    Text(
                        text = badgeText ?: stringResource(R.string.interactive_ui_view_live_badge),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = badgeColor,
                        maxLines = 1,
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(scheme.primary)
                .clickable(
                    role = Role.Button,
                    onClickLabel = actionLabel ?: stringResource(R.string.interactive_ui_view_open_fullscreen),
                    onClick = onOpenFullscreen
                )
                .padding(horizontal = 13.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                text = actionLabel ?: stringResource(R.string.interactive_ui_view_open_fullscreen),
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
    session: InteractiveWebPreviewSession,
    title: String,
    html: String,
    documentLease: String,
    rawHtml: String,
    baseUrl: String,
    allowLocalFileAccess: Boolean,
    reloadKey: Int,
    isDark: Boolean,
    missingMessage: String?,
    onDownloadHtml: () -> Unit,
    onCopyCode: () -> Unit,
    onRestartApp: () -> Unit,
    extraMenuActions: List<InteractiveUiMenuAction> = emptyList(),
    prepareScreenshotAttachment: (() -> (Uri) -> Boolean)? = null,
    onDismiss: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val hasDocument = html.isNotBlank()
    var showCode by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }
    var runtimeError by remember(html, reloadKey) { mutableStateOf<String?>(null) }

    DsFullScreenDialog(
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = scheme.background
    ) {
        val context = LocalContext.current
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val scope = rememberCoroutineScope()
        var capturingScreenshot by remember { mutableStateOf(false) }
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
                                        onClick = onDownloadHtml,
                                        enabled = hasDocument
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
                                    enabled = hasDocument,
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
                                    enabled = hasDocument,
                                    onClick = {
                                        menuExpanded = false
                                        onCopyCode()
                                    }
                                )
                                if (hasDocument && !showCode && prepareScreenshotAttachment != null && !capturingScreenshot) {
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.interactive_ui_view_attach_screenshot)) },
                                        leadingIcon = {
                                            Icon(DsRoundedIcons.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            val attach = prepareScreenshotAttachment()
                                            capturingScreenshot = true
                                            scope.launch {
                                                try {
                                                    val file = session.visiblePage()?.let { stagePreviewScreenshot(context, it, window) }
                                                    val uri = file?.let {
                                                        runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) }.getOrNull()
                                                    }
                                                    if (uri != null && attach(uri)) onDismiss()
                                                    else {
                                                        file?.delete()
                                                        AppToastHelper.showToast(context.getString(R.string.interactive_ui_view_capture_failed))
                                                    }
                                                } finally {
                                                    capturingScreenshot = false
                                                }
                                            }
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
            // The document and its native child may disappear while the fullscreen
            // Compose owner remains. Keep one holder and replace only the body overlay.
            InteractiveWebCanvas(
                session = session,
                html = html,
                documentLease = documentLease,
                baseUrl = baseUrl,
                allowFileAccess = allowLocalFileAccess,
                reloadKey = reloadKey,
                isDark = isDark,
                fill = true,
                active = hasDocument && !showCode,
                onError = { runtimeError = it },
                modifier = Modifier.fillMaxSize()
            )
            if (!hasDocument) {
                // Keep the fullscreen native window throughout a writer's truncate/replace
                // interval. Only replace the body, and never render/export the old revision.
                Box(
                    modifier = Modifier.fillMaxSize().background(scheme.background).padding(AgclioDesign.spacing.md),
                    contentAlignment = Alignment.Center,
                ) {
                    if (missingMessage != null) {
                        Text(
                            text = missingMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                    } else {
                        DsLoadingRow(label = stringResource(R.string.interactive_ui_view_loading_page))
                    }
                }
            } else if (showCode) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    CodeBlock(code = rawHtml, language = "html", modifier = Modifier.fillMaxSize())
                }
            } else {
                runtimeError?.let { error ->
                    Box(Modifier.align(Alignment.TopCenter).padding(horizontal = AgclioDesign.spacing.md)) {
                        InteractiveUiRuntimeErrorBanner(error = error)
                    }
                }
            }
        }
    }
}

@Composable
internal fun InteractiveWebCanvas(
    session: InteractiveWebPreviewSession,
    html: String,
    documentLease: String,
    baseUrl: String,
    allowFileAccess: Boolean,
    reloadKey: Int,
    isDark: Boolean,
    fill: Boolean,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 0.dp,
    active: Boolean = true,
    presented: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val kept = !fill
    val cache = LocalChatWebViewCache.current
    val slot = if (kept) keptWebViewSlot("interactive_ui") else null
    val cachedHeight = remember(slot) { slot?.let { cache?.height(it) } }
    var rawHeightDp by remember(slot) { mutableIntStateOf(cachedHeight ?: 120) }
    var expandedInline by remember(slot, reloadKey) { mutableStateOf(slot?.let { cache?.isPreviewExpanded(it) } == true) }
    var measured by remember(slot) { mutableStateOf(cachedHeight != null) }
    var loadFailure by remember(html, baseUrl, reloadKey) { mutableStateOf<String?>(null) }
    var rendererRetry by remember(html, baseUrl, reloadKey) { mutableIntStateOf(0) }
    var pageVisible by remember(html, baseUrl, reloadKey, rendererRetry) { mutableStateOf(false) }
    var slowLoad by remember(html, baseUrl, reloadKey, rendererRetry) { mutableStateOf(false) }
    val radiusPx = with(LocalDensity.current) { cornerRadius.toPx() }
    val context = LocalContext.current
    val onHeight: (Int) -> Unit = { cssHeight ->
        // The page reports CSS pixels, which are 1:1 dp when loadWithOverviewMode is off.
        val clampedRaw = cssHeight.coerceIn(48, INLINE_EXPANDED_MAX_DP)
        rawHeightDp = clampedRaw
        measured = true
        if (slot != null) cache?.setHeight(slot, clampedRaw)
    }
    // 兜底：JS 没能上报时（脚本报错、被 CSP 拦截）也要让内容可见
    if (presented) {
        LaunchedEffect(slot, reloadKey) {
            delay(900)
            measured = true
        }
    }

    if (fill && active && !pageVisible && loadFailure == null) {
        LaunchedEffect(html, baseUrl, reloadKey, rendererRetry) {
            delay(FULLSCREEN_SLOW_LOAD_MS)
            slowLoad = !pageVisible && loadFailure == null
        }
    }

    val isOverflowing = !fill && rawHeightDp > INLINE_COLLAPSED_MAX_DP
    val displayHeightDp = inlinePreviewHeight(rawHeightDp, expandedInline)

    val window = LocalChatPreviewWindow.current?.value ?: ChatPreviewWindow.Unrestricted
    var hasMounted by remember(session) { mutableStateOf(false) }
    val mount = presented && active && (fill || window.mount || (window.visible && hasMounted))
    androidx.compose.runtime.SideEffect { if (hasMounted != mount) hasMounted = mount }

    val error = loadFailure.takeIf { mount }
    val inlineRevealAlpha by animateFloatAsState(
        targetValue = if (measured) 1f else 0f,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
        label = "interactive_ui_reveal_alpha"
    )
    Box(modifier = when {
        !presented -> Modifier.size(0.dp)
        fill -> modifier.fillMaxSize()
        else -> modifier.fillMaxWidth()
    }) {
        InteractivePreviewNativeHost(
            session = session,
            fill = fill,
            active = mount && error == null,
            parkWhenInactive = active && !fill && !window.visible && !mount,
            modifier = when {
                !presented || error != null -> Modifier.size(0.dp)
                fill -> Modifier.fillMaxSize()
                else -> Modifier
                    .fillMaxWidth()
                    .height(displayHeightDp.dp)
                    // 未测量前先隐藏：WebView 仍参与布局以便测量，但用户看不到那次高度跳变
                    .graphicsLayer { alpha = inlineRevealAlpha }
            },
            updatePage = { preview ->
                preview.bridge.bindDocument(documentLease)
                preview.bridge.onHeight = if (fill) null else onHeight
                preview.bridge.onError = onError
                preview.onLoadFailure = { loadFailure = context.getString(R.string.interactive_ui_view_load_error, it) }
                preview.onPageVisible = if (fill && !pageVisible) ({ pageVisible = true }) else null
                preview.onRendererExit = {
                    session.forgetDead(preview)
                    if (rendererRetry == 0) rendererRetry++
                    else {
                        loadFailure = preview.context.getString(R.string.interactive_ui_view_renderer_error)
                    }
                }
                preview.settings.allowFileAccess = allowFileAccess
                preview.loadDocument(documentLease, baseUrl, html)
                preview.setPresentation(fill, radiusPx)
                if (fill) pageVisible = preview.documentVisible
            },
        )

        if (error != null) {
            Box(
                modifier = (if (fill) Modifier.fillMaxSize() else Modifier.fillMaxWidth()).padding(
                    start = AgclioDesign.spacing.md,
                    end = AgclioDesign.spacing.md,
                    top = AgclioDesign.spacing.md,
                    bottom = if (fill) AgclioDesign.spacing.md else 72.dp
                ),
                contentAlignment = if (fill) Alignment.Center else Alignment.TopStart,
            ) {
                InteractiveUiRuntimeErrorBanner(error)
            }
        }

        if (mount && error == null && fill && !pageVisible) {
            // A reused WebView can draw its previous navigation until commit-visible.
            // Keep it attached for rendering, but cover those stale pixels with the
            // same page surface and loading row until the current document is visible.
            Box(
                modifier = Modifier.matchParentSize()
                    .background(scheme.background)
                    .padding(AgclioDesign.spacing.md),
                contentAlignment = Alignment.Center,
            ) {
                DsLoadingRow(label = stringResource(
                    if (slowLoad) R.string.interactive_ui_view_slow_load
                    else R.string.interactive_ui_view_loading_page
                ))
            }
        }

        if (mount && error == null && isOverflowing && measured && !expandedInline) {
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
                        .clickable(role = Role.Button) {
                            expandedInline = true
                            if (slot != null) cache?.markPreviewExpanded(slot)
                            session.markUsed()
                        }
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
