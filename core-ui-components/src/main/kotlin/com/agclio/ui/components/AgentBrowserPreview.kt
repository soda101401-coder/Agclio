package com.agclio.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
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
import com.agclio.data.webpreview.WebPreviewSession
import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner
import com.agclio.data.webpreview.WebPreviewTabSummary
import com.agclio.data.webpreview.WebPreviewViewport
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsFocusOverlayLayer
import com.agclio.ui.designsystem.DsFullScreenDialog
import com.agclio.ui.designsystem.dsFocusOverlayLayer
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import com.agclio.ui.designsystem.dsFloatingSurfaceChrome
import com.agclio.ui.designsystem.dsMaterialHasBackdrop
import com.agclio.ui.designsystem.dsGroupedCardColor
import java.net.URI
import kotlinx.coroutines.launch

/**
 * Registers the Activity's browser host and shows [AgentBrowserTakeoverSheet] on handoff.
 */
@Composable
fun AgentBrowserHostBridge() {
    val context = LocalContext.current
    val rootView = LocalView.current.rootView
    val host = remember(context, rootView) {
        BackgroundWebPreviewHost(context, rootView.requireViewById<ViewGroup>(android.R.id.content))
    }

    DisposableEffect(host) {
        val content = rootView.requireViewById<ViewGroup>(android.R.id.content)
        BackgroundWebPreviewHostRegistry.attach(host)
        NativeBrowserSessions.attachActivity(context, content)
        onDispose {
            NativeBrowserSessions.detachActivity(content)
            BackgroundWebPreviewHostRegistry.detach(host)
            host.destroy()
        }
    }

    val previewState = WebPreviewBridge.browserPresentation(sheetOnly = true)
    if (previewState.takeoverSheetOpen && WebPreviewBridge.isActiveHost(host)) {
        AgentBrowserTakeoverSheet(
            state = previewState,
            host = host,
            session = WebPreviewBridge,
            onDismiss = {
                WebPreviewBridge.closeTakeoverSheet(host)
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
    cardPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
) {
    val state = WebPreviewBridge.browserPresentation(visible = visible)
    val host = BackgroundWebPreviewHostRegistry.current
    val hostOwnsPreview = host != null && WebPreviewBridge.isActiveHost(host)
    val shouldShow = visible &&
        hostOwnsPreview &&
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
        if (host != null && hostOwnsPreview) {
            AgentBrowserInlinePreviewCard(
                state = state,
                host = host,
                onOpenTakeover = { WebPreviewBridge.openTakeoverSheet(host, state.activeTabId) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(cardPadding),
            )
        }
    }
}

/** Project only browser entries belonging to the conversation/room being presented. */
@Composable
fun OwnedAgentBrowserInlinePreviewHost(
    visible: Boolean,
    ownerMatches: (BrowserSessionOwner) -> Boolean,
    modifier: Modifier = Modifier,
    renderTakeoverSheet: Boolean = true,
    includeSharedPreview: Boolean = false,
    cardPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
) {
    val selected = if (!visible) null else {
        val entries by NativeBrowserSessions.entries.collectAsStateWithLifecycle()
        entries.filter { ownerMatches(it.owner) }.map { entry ->
            key(entry.owner) {
                entry to entry.session.browserPresentation()
            }
        }.filter { (entry, _) -> entry.session.isActiveHost(entry.host) }
            .maxWithOrNull(compareBy({ it.second.handoff != null }, { it.second.takeoverSheetOpen },
                { it.second.agentDriving }, { it.second.lastAgentActivityTs }))
    }
    val presenting = selected?.second?.let { it.agentDriving || it.handoff != null || it.takeoverSheetOpen } == true
    if (includeSharedPreview) AgentBrowserInlinePreviewHost(visible = visible && !presenting, cardPadding = cardPadding)
    val (entry, state) = selected ?: return
    val reduced = AgclioDesign.reducedMotion
    key(entry.owner) {
        if (state.takeoverSheetOpen) {
            if (renderTakeoverSheet) {
                AgentBrowserTakeoverSheet(state, entry.host, entry.session) {
                    entry.session.closeTakeoverSheet(entry.host)
                }
            }
        } else {
            AnimatedVisibility(
                visible = presenting && (state.url.isNotBlank() || state.tabs.isNotEmpty() || state.handoff != null),
                enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reduced)),
                exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST, reduced)),
                modifier = modifier,
            ) {
                AgentBrowserInlinePreviewCard(
                    state = state,
                    host = entry.host,
                    onOpenTakeover = { entry.session.openTakeoverSheet(entry.host, state.activeTabId) },
                    modifier = Modifier.fillMaxWidth().padding(cardPadding),
                )
            }
        }
    }
}

/**
 * Top-level takeover sheet host for screens (such as Dot) that allow opening the owned browser
 * from multiple sub-pages (Chat composer menu or Profile header) without coupling to Chat footer.
 */
@Composable
fun OwnedAgentBrowserTakeoverHost(
    visible: Boolean,
    ownerMatches: (BrowserSessionOwner) -> Boolean,
    requestedOwner: BrowserSessionOwner? = null,
    onRequestShown: (BrowserSessionOwner) -> Unit = {},
) {
    if (!visible) return
    val entries by NativeBrowserSessions.entries.collectAsStateWithLifecycle()
    val projected = entries.filter { ownerMatches(it.owner) }.map { entry ->
        key(entry.owner) {
            entry to entry.session.browserPresentation(sheetOnly = true)
        }
    }
    val opened = projected.filter { (entry, state) -> state.takeoverSheetOpen && entry.session.isActiveHost(entry.host) }
    var presentingOwner by remember { mutableStateOf<BrowserSessionOwner?>(null) }
    val selected = opened.singleOrNull { it.first.owner == requestedOwner }
        ?: opened.singleOrNull { it.first.owner == presentingOwner }
        ?: opened.singleOrNull() ?: return
    LaunchedEffect(selected.first.owner, requestedOwner) {
        presentingOwner = selected.first.owner
        if (selected.first.owner == requestedOwner) onRequestShown(selected.first.owner)
    }
    val (entry, state) = selected
    key(entry.owner) {
        DisposableEffect(entry) {
            onDispose { entry.session.closeTakeoverSheet(entry.host) }
        }
        AgentBrowserTakeoverSheet(state, entry.host, entry.session) {
            entry.session.closeTakeoverSheet(entry.host)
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
    session: WebPreviewSession,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val sheetContainer = remember(context) { FrameLayout(context) }
    var showTabGrid by remember { mutableStateOf(false) }
    var showSecondaryMenu by remember { mutableStateOf(false) }
    var editingAddress by remember { mutableStateOf(false) }
    var addressDraft by remember { mutableStateOf("") }
    val addressFocusRequester = remember { FocusRequester() }
    val startAddressEdit = {
        addressDraft = state.url
        editingAddress = true
    }
    val submitAddress = {
        val query = addressDraft.trim()
        if (query.isNotEmpty()) {
            showTabGrid = false
            scope.launch {
                val result = session.navigateByUser(query, host)
                if (addressDraft.trim() == query) {
                    if (result.optBoolean("ok", false)) editingAddress = false
                    else AppToastHelper.showToast(context.getString(R.string.agent_browser_navigation_failed), ChatToastType.INFO)
                }
            }
        }
    }
    LaunchedEffect(editingAddress) {
        if (editingAddress) runCatching { addressFocusRequester.requestFocus() }
    }

    DisposableEffect(host, sheetContainer, showTabGrid) {
        if (!showTabGrid) {
            host.bindSheetSurface(sheetContainer)
        } else {
            host.unbindSheetSurface(sheetContainer)
        }
        onDispose { host.unbindSheetSurface(sheetContainer) }
    }

    val focusMotion = rememberDsFocusOverlayState(host)
    val latestDismiss by rememberUpdatedState(onDismiss)
    val reducedMotion = AgclioDesign.reducedMotion
    var transitionSnapshot by remember(host) {
        mutableStateOf<Bitmap?>(if (reducedMotion) null else host.captureQuickTransitionBitmap())
    }
    DisposableEffect(host) {
        onDispose { transitionSnapshot = null }
    }
    val bodySettled by remember(focusMotion, reducedMotion) {
        derivedStateOf { reducedMotion || focusMotion.isBodySettled }
    }
    val dismissSheet = {
        if (!reducedMotion && !showTabGrid) {
            host.captureQuickTransitionBitmap()?.let { transitionSnapshot = it }
        }
        focusMotion.dismiss { latestDismiss() }
    }

    DsFullScreenDialog(
        onDismissRequest = { latestDismiss() },
        systemBarSurfaceColor = scheme.surface,
        focusOverlayMotion = focusMotion,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .dsFocusOverlayLayer(focusMotion, DsFocusOverlayLayer.BACKDROP)
                    .background(scheme.surface),
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding(),
            ) {
                // Minimal single topbar (solid surface, zero glass) animated via Animation A TOP_BAR.
                val hostLabel = remember(state.url, state.title) {
                    extractDisplayHost(state.url).ifBlank { state.title.trim() }
                }.ifBlank { stringResource(R.string.agent_browser_title) }
                val showScanner = state.loading || (state.agentDriving && !state.agentPaused && state.handoff == null)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .dsFocusOverlayLayer(focusMotion, DsFocusOverlayLayer.TOP_BAR)
                        .statusBarsPadding(),
                ) {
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

                AgentBrowserAddressField(editingAddress, addressDraft, { addressDraft = it },
                    state.url, hostLabel, addressFocusRequester, startAddressEdit, submitAddress)

                if (state.handoff == null && state.agentDriving) {
                    val paused = state.agentPaused
                    val pillBg = if (paused) scheme.primary else scheme.primaryContainer
                    val pillFg = if (paused) scheme.onPrimary else scheme.primary
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(pillBg)
                            .clickable(role = Role.Button) {
                                session.setAgentPaused(!paused, host)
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

            // Quiet single-line handoff hint when waiting for user action.
            state.handoff?.let { handoff ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(scheme.primary),
                    )
                    Text(
                        text = handoff.reason,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Normal,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            DsHairlineDivider()
                }

            // Main content: live interactive WebView (kept free of graphicsLayer alpha/scale) + Compose snapshot veil for full Animation A BODY motion, or 2-column tab switcher grid.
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
                            scope.launch { session.manageTabs("select", tabId = tabId, byUser = true) }
                        },
                        onCloseTab = { tabId ->
                            scope.launch { session.manageTabs("close", tabId = tabId, byUser = true) }
                        },
                        onNewTab = {
                            showTabGrid = false
                            scope.launch { session.manageTabs("new", byUser = true) }
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .dsFocusOverlayLayer(focusMotion, DsFocusOverlayLayer.BODY),
                    )
                } else {
                    AndroidView(
                        factory = {
                            sheetContainer.apply {
                                visibility = if (bodySettled) View.VISIBLE else View.INVISIBLE
                            }
                        },
                        update = { container ->
                            val targetVis = if (bodySettled) View.VISIBLE else View.INVISIBLE
                            if (container.visibility != targetVis) container.visibility = targetVis
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (!bodySettled) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .dsFocusOverlayLayer(focusMotion, DsFocusOverlayLayer.BODY)
                                .background(scheme.surface),
                        ) {
                            val snapshot = transitionSnapshot
                            if (snapshot != null && !snapshot.isRecycled) {
                                val imageBitmap = remember(snapshot) { snapshot.asImageBitmap() }
                                Image(
                                    bitmap = imageBitmap,
                                    contentDescription = null,
                                    contentScale = ContentScale.FillWidth,
                                    alignment = Alignment.TopCenter,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    } else {
                        AgentBrowserEmptyAddress(state.url, state.loading, host.storageIsolated == true, startAddressEdit)
                        state.agentAction?.let { action ->
                            if (!state.agentPaused && state.handoff == null) {
                                AgentBrowserActionOverlay(
                                    action = action,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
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
                            scope.launch { session.setViewport(next) }
                        },
                        onTogglePause = {
                            session.setAgentPaused(!state.agentPaused, host)
                            showSecondaryMenu = false
                        },
                        onDismissPreview = {
                            showSecondaryMenu = false
                            session.dismissLivePreview(host)
                            dismissSheet()
                        },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .navigationBarsPadding()
                            .padding(end = 16.dp, bottom = 76.dp),
                    )
                }

                // True floating bottom capsule over scrolling WebView content (hidden while typing URL).
                val handoff = state.handoff
                val bottomCapsuleFill = if (dsMaterialHasBackdrop()) Color.Transparent else scheme.surfaceContainerHigh
                if (!editingAddress && handoff != null) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .dsFocusOverlayLayer(focusMotion, DsFocusOverlayLayer.BOTTOM_DOCK)
                            .navigationBarsPadding()
                            .padding(bottom = 14.dp)
                            .background(bottomCapsuleFill, CircleShape)
                            .dsFloatingSurfaceChrome(
                                shape = CircleShape,
                                isDark = isDark,
                                backdropBase = scheme.surfaceContainerHigh,
                            )
                            .clip(CircleShape)
                            .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.agent_browser_handoff_cancel_button),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable(role = Role.Button) {
                                    session.completeHandoff(resume = false, expectedId = handoff.id, expectedHost = host)
                                }
                                .padding(horizontal = 4.dp, vertical = 6.dp),
                        )
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(14.dp)
                                .background(scheme.outlineVariant.copy(alpha = 0.7f)),
                        )
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(scheme.primary)
                                .clickable(role = Role.Button) {
                                    if (session.completeHandoff(resume = true, expectedId = handoff.id, expectedHost = host)) dismissSheet()
                                }
                                .padding(horizontal = 14.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Check,
                                contentDescription = null,
                                tint = scheme.onPrimary,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = stringResource(R.string.agent_browser_handoff_complete_button),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = scheme.onPrimary,
                                maxLines = 1,
                            )
                        }
                    }
                } else if (!editingAddress) {
                    val hasLoadedUrl = state.url.isNotBlank() && state.url != "about:blank"
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .dsFocusOverlayLayer(focusMotion, DsFocusOverlayLayer.BOTTOM_DOCK)
                            .navigationBarsPadding()
                            .padding(bottom = 14.dp)
                            .background(bottomCapsuleFill, CircleShape)
                            .dsFloatingSurfaceChrome(
                                shape = CircleShape,
                                isDark = isDark,
                                backdropBase = scheme.surfaceContainerHigh,
                            )
                            .clip(CircleShape)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        DsIconButton(
                            icon = DsRoundedIcons.Back,
                            label = stringResource(R.string.agent_browser_back),
                            enabled = state.canGoBack && !showTabGrid,
                            onClick = { scope.launch { session.goBack() } },
                            iconSize = 18.dp,
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Forward,
                            label = stringResource(R.string.agent_browser_forward),
                            enabled = state.canGoForward && !showTabGrid,
                            onClick = { scope.launch { session.goForward() } },
                            iconSize = 18.dp,
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Refresh,
                            label = stringResource(R.string.agent_browser_refresh),
                            enabled = !showTabGrid && hasLoadedUrl,
                            onClick = { scope.launch { if (session.isActiveHost(host)) host.reload() } },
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
                val displayHost = remember(tab.url) { extractDisplayHost(tab.url) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = tab.title.ifBlank {
                            displayHost.ifBlank { stringResource(R.string.agent_browser_blank_tab) }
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
                    text = displayHost.ifBlank { tab.url.ifBlank { "about:blank" } },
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

