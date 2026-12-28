package com.agclio.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.core.resources.R
import com.agclio.data.webpreview.AgentActionVisual
import com.agclio.data.webpreview.WebPreviewBridge
import com.agclio.data.webpreview.WebPreviewState
import com.agclio.data.webpreview.WebPreviewTabSummary
import com.agclio.data.webpreview.WebPreviewViewport
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSheetHeightPolicy
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.dsFloatingSurfaceChrome
import com.agclio.ui.designsystem.dsGroupedCardColor
import java.net.URI
import kotlinx.coroutines.launch

/**
 * Mounts the invisible offscreen 390x844 WebView host container once at Activity scope
 * and hosts the top-level [AgentBrowserTakeoverSheet] whenever the user opens takeover
 * or the agent requests human handoff.
 */
@Composable
fun AgentBrowserHostBridge(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val offscreenWidthPx = remember(density) { with(density) { 390.dp.roundToPx() } }
    val offscreenHeightPx = remember(density) { with(density) { 844.dp.roundToPx() } }
    val offscreenContainer = remember(context) {
        FrameLayout(context).apply {
            visibility = View.INVISIBLE
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
    }
    val host = remember(context, offscreenContainer) {
        BackgroundWebPreviewHost(context, offscreenContainer)
    }

    DisposableEffect(host) {
        BackgroundWebPreviewHostRegistry.attach(host)
        onDispose {
            BackgroundWebPreviewHostRegistry.detach(host)
            host.destroy()
        }
    }

    Box(modifier = modifier) {
        AndroidView(
            factory = { offscreenContainer },
            modifier = Modifier
                .size(width = 390.dp, height = 844.dp)
                .alpha(0f),
            update = { view ->
                val lp = view.layoutParams
                if (lp == null || lp.width != offscreenWidthPx || lp.height != offscreenHeightPx) {
                    view.layoutParams = ViewGroup.LayoutParams(offscreenWidthPx, offscreenHeightPx)
                }
            },
        )
    }

    val previewState by WebPreviewBridge.state.collectAsStateWithLifecycle()
    if (previewState.takeoverSheetOpen) {
        AgentBrowserTakeoverSheet(
            state = previewState,
            host = host,
            onDismiss = {
                WebPreviewBridge.closeTakeoverSheet()
            },
        )
    }
}

/**
 * Unified inline live browser preview card aligned with Agclio's HTML preview visual grammar:
 * 1:1 live WebView viewport + subtle bottom fade + single primary takeover pill.
 * Shown only while the agent is actively driving the browser or waiting for human handoff.
 */
@Composable
fun AgentBrowserInlinePreviewHost(
    visible: Boolean,
    modifier: Modifier = Modifier,
) {
    val state by WebPreviewBridge.state.collectAsStateWithLifecycle()
    val host = BackgroundWebPreviewHostRegistry.current
    val shouldShow = visible &&
        host != null &&
        !state.takeoverSheetOpen &&
        (state.agentDriving || state.handoff != null) &&
        (state.url.isNotBlank() || state.tabs.isNotEmpty() || state.handoff != null)

    val reduced = AgclioDesign.reducedMotion
    AnimatedVisibility(
        visible = shouldShow,
        enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reduced)),
        exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST, reduced)),
        modifier = modifier,
    ) {
        if (host != null) {
            AgentBrowserInlinePreviewCard(
                state = state,
                host = host,
                onOpenTakeover = { WebPreviewBridge.openTakeoverSheet(host, state.activeTabId) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun AgentBrowserInlinePreviewCard(
    state: WebPreviewState,
    host: BackgroundWebPreviewHost,
    onOpenTakeover: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val cardShape = RoundedCornerShape(AgclioDesign.radii.lg)
    val cardBg = if (isDark) scheme.background else scheme.surfaceContainerLow
    val context = LocalContext.current
    val inlineContainer = remember(context) { FrameLayout(context) }

    DisposableEffect(host, inlineContainer) {
        host.bindInlineSurface(inlineContainer)
        onDispose { host.unbindInlineSurface(inlineContainer) }
    }

    val displayTitle = remember(state.title, state.url) {
        state.title.trim().ifBlank { extractDisplayHost(state.url) }
    }.ifBlank { stringResource(R.string.agent_browser_title) }

    val isHandoff = state.handoff != null
    val badgeText = stringResource(
        if (isHandoff) R.string.agent_browser_handoff_badge else R.string.agent_browser_live_badge
    )
    val badgeColor = if (isHandoff) AppColors.current.warning else AppColors.success

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(248.dp)
            .clip(cardShape)
            .background(cardBg)
            .border(AgclioDesign.borders.hairline, scheme.outlineVariant.copy(alpha = 0.55f), cardShape),
    ) {
        AndroidView(
            factory = { inlineContainer },
            modifier = Modifier.fillMaxSize(),
        )

        state.agentAction?.let { action ->
            AgentBrowserActionOverlay(
                action = action,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Prevent chat vertical scroll conflicts; tapping anywhere on the live viewport opens takeover.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.agent_browser_takeover_action),
                    onClick = onOpenTakeover,
                ),
        )

        InteractiveUiPreviewFooterOverlay(
            title = displayTitle,
            showLiveBadge = true,
            onOpenFullscreen = onOpenTakeover,
            badgeText = badgeText,
            badgeColor = badgeColor,
            actionLabel = stringResource(R.string.agent_browser_takeover_action),
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun AgentBrowserTakeoverSheet(
    state: WebPreviewState,
    host: BackgroundWebPreviewHost,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val sheetContainer = remember(context) { FrameLayout(context) }
    var showTabGrid by remember { mutableStateOf(false) }
    var showSecondaryMenu by remember { mutableStateOf(false) }

    DisposableEffect(host, sheetContainer, showTabGrid) {
        if (!showTabGrid) {
            host.bindSheetSurface(sheetContainer)
        } else {
            host.unbindSheetSurface(sheetContainer)
        }
        onDispose { host.unbindSheetSurface(sheetContainer) }
    }

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        heightPolicy = DsSheetHeightPolicy.STANDARD,
    ) { dismissSheet ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(scheme.surface),
        ) {
            // Minimal single topbar (solid surface, zero glass).
            val hostLabel = remember(state.url, state.title) {
                extractDisplayHost(state.url).ifBlank { state.title.trim() }
            }.ifBlank { stringResource(R.string.agent_browser_title) }
            val showScanner = state.loading || (state.agentDriving && !state.agentPaused && state.handoff == null)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (showScanner) {
                    DsBlockScanIndicator(
                        color = scheme.primary,
                        blockCount = 3,
                        blockWidth = 4.dp,
                        blockHeight = 8.dp,
                        blockSpacing = 2.5.dp,
                        lift = 2.dp,
                        cornerRadius = 1.5.dp,
                    )
                } else {
                    Icon(
                        imageVector = DsRoundedIcons.Globe,
                        contentDescription = null,
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }

                Text(
                    text = hostLabel,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (state.handoff == null && state.agentDriving) {
                    val paused = state.agentPaused
                    val pillBg = if (paused) scheme.primary else scheme.primaryContainer
                    val pillFg = if (paused) scheme.onPrimary else scheme.primary
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(pillBg)
                            .clickable(role = Role.Button) {
                                WebPreviewBridge.setAgentPaused(!paused)
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(
                                if (paused) R.string.agent_browser_resume_agent_action
                                else R.string.agent_browser_takeover_action
                            ),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = pillFg,
                            maxLines = 1,
                        )
                    }
                }

                DsIconButton(
                    icon = DsRoundedIcons.Close,
                    label = stringResource(R.string.agent_browser_close_sheet),
                    onClick = dismissSheet,
                    iconSize = 18.dp,
                )
            }

            // Compact handoff reason banner when waiting for user action.
            state.handoff?.let { handoff ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(scheme.primaryContainer)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(scheme.primary),
                    )
                    Text(
                        text = handoff.reason,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onPrimaryContainer,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // Main content: live interactive WebView or 2-column tab switcher grid.
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (showTabGrid) {
                    AgentBrowserTabSwitcherGrid(
                        tabs = state.tabs,
                        activeTabId = state.activeTabId,
                        onSelectTab = { tabId ->
                            showTabGrid = false
                            scope.launch { WebPreviewBridge.manageTabs("select", tabId = tabId) }
                        },
                        onCloseTab = { tabId ->
                            scope.launch { WebPreviewBridge.manageTabs("close", tabId = tabId) }
                        },
                        onNewTab = {
                            showTabGrid = false
                            scope.launch { WebPreviewBridge.manageTabs("new") }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    AndroidView(
                        factory = { sheetContainer },
                        modifier = Modifier.fillMaxSize(),
                    )
                    state.agentAction?.let { action ->
                        if (!state.agentPaused && state.handoff == null) {
                            AgentBrowserActionOverlay(
                                action = action,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }

                // Secondary overflow panel tucked cleanly above the floating bottom capsule.
                if (showSecondaryMenu) {
                    AgentBrowserSecondaryMenu(
                        state = state,
                        isDark = isDark,
                        onCopyUrl = {
                            copyUrlToClipboard(context, state.url)
                            showSecondaryMenu = false
                        },
                        onToggleViewport = {
                            val next = if (state.viewport == WebPreviewViewport.DESKTOP) "mobile" else "desktop"
                            showSecondaryMenu = false
                            scope.launch { WebPreviewBridge.setViewport(next) }
                        },
                        onTogglePause = {
                            WebPreviewBridge.setAgentPaused(!state.agentPaused)
                            showSecondaryMenu = false
                        },
                        onDismissPreview = {
                            showSecondaryMenu = false
                            WebPreviewBridge.dismissLivePreview()
                            dismissSheet()
                        },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 16.dp, bottom = 76.dp),
                    )
                }

                // True floating bottom capsule over scrolling WebView content.
                val handoff = state.handoff
                if (handoff != null) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .dsFloatingSurfaceChrome(
                                    shape = CircleShape,
                                    isDark = isDark,
                                    backdropBase = scheme.surfaceContainerHigh.copy(alpha = 0.88f),
                                )
                                .clickable(role = Role.Button) {
                                    WebPreviewBridge.completeHandoff(resume = false, expectedId = handoff.id)
                                }
                                .padding(horizontal = 16.dp, vertical = 11.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.agent_browser_handoff_cancel_button),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = scheme.onSurface,
                            )
                        }

                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(scheme.primary)
                                .clickable(role = Role.Button) {
                                    if (WebPreviewBridge.completeHandoff(resume = true, expectedId = handoff.id)) dismissSheet()
                                }
                                .padding(horizontal = 20.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Check,
                                contentDescription = null,
                                tint = scheme.onPrimary,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = stringResource(R.string.agent_browser_handoff_complete_button),
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = scheme.onPrimary,
                                maxLines = 1,
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 14.dp)
                            .clip(CircleShape)
                            .dsFloatingSurfaceChrome(
                                shape = CircleShape,
                                isDark = isDark,
                                backdropBase = scheme.surfaceContainerHigh.copy(alpha = 0.88f),
                            )
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        DsIconButton(
                            icon = DsRoundedIcons.Back,
                            label = stringResource(R.string.agent_browser_back),
                            enabled = state.canGoBack && !showTabGrid,
                            onClick = { scope.launch { WebPreviewBridge.goBack() } },
                            iconSize = 18.dp,
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Forward,
                            label = stringResource(R.string.agent_browser_forward),
                            enabled = state.canGoForward && !showTabGrid,
                            onClick = { scope.launch { WebPreviewBridge.goForward() } },
                            iconSize = 18.dp,
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Refresh,
                            label = stringResource(R.string.agent_browser_refresh),
                            enabled = !showTabGrid,
                            onClick = { scope.launch { WebPreviewBridge.act("reload", null, null, null) } },
                            iconSize = 18.dp,
                        )
                        // Tab count switcher button
                        val tabCount = state.tabs.size.coerceAtLeast(1)
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (showTabGrid) scheme.primaryContainer else Color.Transparent)
                                .clickable(role = Role.Button) {
                                    showSecondaryMenu = false
                                    showTabGrid = !showTabGrid
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Tabs,
                                contentDescription = stringResource(R.string.agent_browser_tabs),
                                tint = if (showTabGrid) scheme.primary else scheme.onSurfaceVariant,
                                modifier = Modifier.size(17.dp),
                            )
                            Text(
                                text = tabCount.toString(),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (showTabGrid) scheme.primary else scheme.onSurface,
                            )
                        }
                        DsIconButton(
                            icon = DsRoundedIcons.MoreHorizontal,
                            label = stringResource(R.string.agent_browser_more_actions),
                            onClick = { showSecondaryMenu = !showSecondaryMenu },
                            tint = if (showSecondaryMenu) scheme.primary else scheme.onSurfaceVariant,
                            iconSize = 18.dp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentBrowserTabSwitcherGrid(
    tabs: List<WebPreviewTabSummary>,
    activeTabId: String,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onNewTab: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val cardShape = RoundedCornerShape(AgclioDesign.radii.lg)
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 84.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.background(scheme.surfaceContainerLow),
    ) {
        items(tabs, key = { it.id }) { tab ->
            val isActive = tab.id == activeTabId || tab.active
            val borderColor = if (isActive) scheme.primary else scheme.outlineVariant.copy(alpha = 0.55f)
            val borderWidth = if (isActive) 1.5.dp else AgclioDesign.borders.hairline
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(148.dp)
                    .clip(cardShape)
                    .background(dsGroupedCardColor())
                    .border(borderWidth, borderColor, cardShape)
                    .clickable(role = Role.Button) { onSelectTab(tab.id) }
                    .padding(12.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = tab.title.ifBlank {
                            extractDisplayHost(tab.url).ifBlank { stringResource(R.string.agent_browser_blank_tab) }
                        },
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (tabs.size > 1) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button) { onCloseTab(tab.id) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Close,
                                contentDescription = stringResource(R.string.agent_browser_close_tab),
                                tint = scheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }

                Text(
                    text = extractDisplayHost(tab.url).ifBlank { tab.url.ifBlank { "about:blank" } },
                    fontSize = 11.5.sp,
                    color = scheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (tabs.size < WebPreviewBridge.MAX_TABS) {
            item(key = "new_tab_tile") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(148.dp)
                        .clip(cardShape)
                        .background(scheme.surfaceContainer)
                        .border(AgclioDesign.borders.hairline, scheme.outlineVariant.copy(alpha = 0.55f), cardShape)
                        .clickable(role = Role.Button, onClick = onNewTab),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Add,
                            contentDescription = null,
                            tint = scheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Text(
                            text = stringResource(R.string.agent_browser_new_tab),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentBrowserSecondaryMenu(
    state: WebPreviewState,
    isDark: Boolean,
    onCopyUrl: () -> Unit,
    onToggleViewport: () -> Unit,
    onTogglePause: () -> Unit,
    onDismissPreview: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(AgclioDesign.radii.lg)
    Column(
        modifier = modifier
            .width(210.dp)
            .clip(shape)
            .dsFloatingSurfaceChrome(
                shape = shape,
                isDark = isDark,
                backdropBase = scheme.surfaceContainerHigh.copy(alpha = 0.94f),
                usePopoverShadow = true,
                popoverCornerRadius = AgclioDesign.radii.lg,
            )
            .padding(vertical = 6.dp),
    ) {
        if (state.url.isNotBlank()) {
            SecondaryMenuItem(
                icon = DsRoundedIcons.Copy,
                label = stringResource(R.string.agent_browser_copy_url),
                onClick = onCopyUrl,
            )
        }
        SecondaryMenuItem(
            icon = DsRoundedIcons.Globe,
            label = stringResource(
                if (state.viewport == WebPreviewViewport.DESKTOP) R.string.agent_browser_viewport_mobile
                else R.string.agent_browser_viewport_desktop
            ),
            onClick = onToggleViewport,
        )
        SecondaryMenuItem(
            icon = if (state.agentPaused) DsRoundedIcons.Play else DsRoundedIcons.Pause,
            label = stringResource(
                if (state.agentPaused) R.string.agent_browser_resume_agent
                else R.string.agent_browser_pause_agent
            ),
            onClick = onTogglePause,
        )
        SecondaryMenuItem(
            icon = DsRoundedIcons.Close,
            label = stringResource(R.string.agent_browser_dismiss_preview),
            onClick = onDismissPreview,
        )
    }
}

@Composable
private fun SecondaryMenuItem(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Medium,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Animated bounding ring + ripple highlighting live agent clicks/typing without mutating DOM. */
@Composable
private fun AgentBrowserActionOverlay(
    action: AgentActionVisual,
    modifier: Modifier = Modifier,
) {
    val progress = remember(action.ts) { Animatable(0f) }
    val ringColor = MaterialTheme.colorScheme.primary
    LaunchedEffect(action.ts) {
        progress.snapTo(0f)
        progress.animateTo(1f, animationSpec = tween(durationMillis = AppMotion.Durations.WEB_PREVIEW_ACTION_RIPPLE))
    }
    Canvas(modifier = modifier.fillMaxSize()) {
        val sx = size.width / action.vw.coerceAtLeast(1f)
        val sy = size.height / action.vh.coerceAtLeast(1f)
        val left = (action.x * sx).coerceIn(0f, size.width)
        val top = (action.y * sy).coerceIn(0f, size.height)
        val rw = (action.w * sx).coerceAtLeast(18f).coerceAtMost((size.width - left).coerceAtLeast(0f))
        val rh = (action.h * sy).coerceAtLeast(18f).coerceAtMost((size.height - top).coerceAtLeast(0f))
        val alpha = (1f - progress.value * 0.45f).coerceIn(0.25f, 1f)
        drawRoundRect(
            color = ringColor.copy(alpha = 0.16f * alpha),
            topLeft = Offset(left, top),
            size = Size(rw, rh),
            cornerRadius = CornerRadius(10f, 10f),
        )
        drawRoundRect(
            color = ringColor.copy(alpha = alpha),
            topLeft = Offset(left, top),
            size = Size(rw, rh),
            cornerRadius = CornerRadius(10f, 10f),
            style = Stroke(width = 2.5.dp.toPx()),
        )
        val cx = left + rw / 2f
        val cy = top + rh / 2f
        val rippleRadius = 10.dp.toPx() + 30.dp.toPx() * progress.value
        drawCircle(
            color = ringColor.copy(alpha = (1f - progress.value).coerceIn(0f, 0.85f)),
            radius = rippleRadius,
            center = Offset(cx, cy),
            style = Stroke(width = 2.dp.toPx()),
        )
    }
}

private fun extractDisplayHost(rawUrl: String): String {
    if (rawUrl.isBlank()) return ""
    return runCatching {
        val uri = URI(rawUrl)
        val host = uri.host?.removePrefix("www.").orEmpty()
        val port = uri.port
        when {
            host.isBlank() -> rawUrl
            port > 0 && port != 80 && port != 443 -> "$host:$port"
            else -> host
        }
    }.getOrDefault(rawUrl)
}

private fun copyUrlToClipboard(context: Context, url: String) {
    if (url.isBlank()) return
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("url", url))
    AppToastHelper.showToast(context.getString(R.string.agent_browser_url_copied))
}
