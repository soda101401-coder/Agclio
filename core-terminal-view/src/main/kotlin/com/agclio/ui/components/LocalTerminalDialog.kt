package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.data.local.LocalPtySession
import com.agclio.data.local.LocalTerminalManager
import com.agclio.data.local.RuntimeHostClient
import com.agclio.data.preferences.AuthPreferences
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsDisclosureHeader
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsInsetBlock
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.LocalMaterialPageActive
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.termux.terminal.KeyHandler
import com.termux.view.TerminalView
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Shared terminal-session presentation; consumes the existing session and service state. */
fun terminalSessionTone(
    exited: Boolean,
    exitCode: Int?,
    serviceOwned: Boolean,
    connected: Boolean,
    hasDetail: Boolean
): DsStatusTone = when {
    exited && exitCode != null && exitCode != 0 -> DsStatusTone.DANGER
    exited -> DsStatusTone.NEUTRAL
    serviceOwned && (!connected || hasDetail) -> DsStatusTone.WARNING
    serviceOwned -> DsStatusTone.SUCCESS
    else -> DsStatusTone.NEUTRAL
}

enum class ModifierState {
    OFF,
    ONE_SHOT,
    LOCKED
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LocalTerminalContent(
    onClose: () -> Unit,
    customSession: LocalPtySession? = null,
    showFloatingPill: Boolean = true,
    backgroundColor: Color = com.agclio.theme.AppColors.current.terminalBg,
    isMaximized: Boolean = true,
    onToggleMaximize: (() -> Unit)? = null,
    onDragDelta: ((Float) -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    /** The title / retry / close bar above a [customSession]; off where the screen shows its own (the Run screen). */
    showSessionHeader: Boolean = true,
    /** The screen whose keyboard focus this terminal takes; null = none (the Run screen's terminal). */
    focusScreenMode: com.agclio.AppViewMode? = com.agclio.AppViewMode.TERMINAL,
    /** Focus the terminal and open the keyboard when it appears; off for the Run screen (a build log, maybe off screen). */
    showKeyboardOnOpen: Boolean = true,
    /** Whether this terminal container is currently the visible active screen (releases native TerminalView focus when false). */
    isVisible: Boolean = true,
    /** Apply IME animation target padding directly; disable when hosted inside a parent that already applies IME insets (e.g. IdeScreen). */
    applyImePadding: Boolean = true,
    onInstallRuntime: (() -> Unit)? = null,
    prepareSelectionDraft: (() -> ((String) -> Boolean)?)? = null,
) = com.agclio.theme.DarkWorkspaceTheme {
    val context = LocalContext.current

    val sessions by LocalTerminalManager.sessions.collectAsStateWithLifecycle()
    val restoreStatus by LocalTerminalManager.restoreStatus.collectAsStateWithLifecycle()
    val restoreScope = rememberCoroutineScope()
    val activeSessionId by LocalTerminalManager.activeSessionId.collectAsStateWithLifecycle()

    val isSyncingTmux by LocalTerminalManager.isSyncingTmux.collectAsStateWithLifecycle()

    var hasEverHadSessions by remember { mutableStateOf(false) }

    // Ensure service-owned and legacy terminal sessions are restored or created.
    LaunchedEffect(customSession, onInstallRuntime != null) {
        if (customSession == null && sessions.isEmpty()) {
            LocalTerminalManager.getOrCreateOrRestoreSessions(context)
        }
    }

    // Auto close terminal dialog ONLY when all sessions are closed by the user
    LaunchedEffect(sessions, customSession) {
        if (customSession == null) {
            if (sessions.isNotEmpty()) {
                hasEverHadSessions = true
            } else if (hasEverHadSessions && !isSyncingTmux) {
                onClose()
            }
        }
    }

    val activeSession = customSession
        ?: sessions.find { it.id == activeSessionId }
        ?: sessions.firstOrNull()

    if (activeSession == null) {
        val rawStatus = restoreStatus.orEmpty()
        val lowerStatus = rawStatus.lowercase()
        val missingRuntime = onInstallRuntime != null && (
            !isSyncingTmux && (
                rawStatus.isBlank() ||
                    lowerStatus.contains("not installed") ||
                    lowerStatus.contains("linux environment is missing") ||
                    lowerStatus.contains("unavailable")
                )
            )
        var diagnosticsExpanded by remember(rawStatus) { mutableStateOf(false) }
        val looksLikeRawException = remember(rawStatus) {
            rawStatus.isNotBlank() && (
                rawStatus.contains("Exception") ||
                    rawStatus.contains("Error:") ||
                    rawStatus.contains("errno") ||
                    rawStatus.contains('\n') ||
                    rawStatus.any { it in 'a'..'z' || it in 'A'..'Z' }
                )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(backgroundColor)
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            if (missingRuntime && onInstallRuntime != null) {
                Column(
                    modifier = Modifier.fillMaxWidth().widthIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Terminal,
                        title = stringResource(R.string.workspace_guidance_terminal_runtime_missing_title),
                        subtitle = stringResource(R.string.workspace_guidance_terminal_runtime_missing_body),
                        kind = DsEmptyStateKind.INLINE,
                    )
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.workspace_guidance_retry),
                        primaryLabel = stringResource(R.string.workspace_guidance_install_linux_runtime),
                        onSecondary = { restoreScope.launch { LocalTerminalManager.getOrCreateOrRestoreSessions(context) } },
                        onPrimary = onInstallRuntime,
                    )
                }
            } else if (restoreStatus == null) {
                com.agclio.ui.designsystem.DsLoadingRow(
                    label = stringResource(R.string.local_terminal_dialog_restoring_active_terminal_sessions)
                )
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth().widthIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Terminal,
                        title = stringResource(R.string.workspace_guidance_terminal_restore_failed_title),
                        subtitle = if (looksLikeRawException) {
                            stringResource(R.string.workspace_guidance_terminal_restore_failed_body)
                        } else {
                            stringResource(R.string.workspace_guidance_terminal_retry_suffix, rawStatus)
                        },
                        kind = DsEmptyStateKind.INLINE,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        DsButton(
                            text = stringResource(R.string.workspace_guidance_retry),
                            kind = DsButtonKind.PRIMARY,
                            onClick = { restoreScope.launch { LocalTerminalManager.getOrCreateOrRestoreSessions(context) } },
                        )
                    }
                    if (looksLikeRawException) {
                        DsDisclosureHeader(
                            title = stringResource(R.string.workspace_guidance_view_diagnostics),
                            expanded = diagnosticsExpanded,
                            onToggle = { diagnosticsExpanded = !diagnosticsExpanded },
                            compact = true,
                        )
                        DsExpandableContent(expanded = diagnosticsExpanded) {
                            DsInsetBlock(
                                radius = AgclioDesign.radii.sm,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 160.dp),
                            ) {
                                Text(
                                    text = rawStatus,
                                    fontSize = 11.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp)
                                        .verticalScroll(rememberScrollState()),
                                )
                            }
                        }
                    }
                }
            }
        }
        return@DarkWorkspaceTheme
    }

    val view = androidx.compose.ui.platform.LocalView.current

    DisposableEffect(Unit) {
        val window = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
            ?: (view.context as? android.app.Activity)?.window
        window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        onDispose {}
    }

    val terminalDisplay = remember { AuthPreferences.getInstance(context).terminalDisplay }
    val appearance by terminalDisplay.current.collectAsStateWithLifecycle()
    val initialFontSizeSp = remember { appearance.fontSize }
    val savedFontSize = appearance.fontSize
    val savedCursorStyle = appearance.cursorStyle
    val savedBufferSize = appearance.bufferSize
    val density = androidx.compose.ui.platform.LocalDensity.current

    val isExited by activeSession.isExited.collectAsStateWithLifecycle()
    val hostStatus by activeSession.hostStatus.collectAsStateWithLifecycle()
    val exitCode by activeSession.exitCode.collectAsStateWithLifecycle()
    val commandState by activeSession.commandState.collectAsStateWithLifecycle()
    val terminalConnected by RuntimeHostClient.connected.collectAsStateWithLifecycle()
    val activeSessionTone = terminalSessionTone(isExited, exitCode, activeSession.serviceOwned, terminalConnected, hostStatus != null)

    val terminalTextSizeState = remember {
        mutableIntStateOf((initialFontSizeSp * density.density).roundToInt().coerceIn(16, 60))
    }
    var terminalTextSize by terminalTextSizeState

    val currentTerminalViewState = remember { mutableStateOf<TerminalView?>(null) }
    var currentTerminalView by currentTerminalViewState
    // a theme change repaints the terminal in its new colors
    val terminalThemeVersion = com.agclio.theme.ThemeTerminal.version
    LaunchedEffect(terminalThemeVersion) { currentTerminalView?.onScreenUpdated() }
    val focusCoordinator = LocalAppFocusCoordinator.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current

    LaunchedEffect(isVisible, currentTerminalView) {
        val tv = currentTerminalView ?: return@LaunchedEffect
        tv.isFocusable = isVisible
        tv.isFocusableInTouchMode = isVisible
        if (!isVisible) {
            tv.clearFocus()
        }
    }

    DisposableEffect(focusCoordinator, currentTerminalView, focusScreenMode) {
        if (focusScreenMode == null) return@DisposableEffect onDispose {}
        focusCoordinator.registerScreen(
            mode = focusScreenMode,
            isNativeViewHost = true,
            onRequestFocus = {
                val tv = currentTerminalView
                if (tv != null) {
                    tv.isFocusable = true
                    tv.isFocusableInTouchMode = true
                    val ok = tv.requestFocus()
                    if (ok) {
                        val imm = tv.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                        imm?.showSoftInput(tv, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                    }
                    ok
                } else false
            },
            onClearFocus = {
                currentTerminalView?.clearFocus()
                focusManager.clearFocus(force = true)
            }
        )
        onDispose {
            focusCoordinator.unregisterScreen(focusScreenMode)
        }
    }

    LaunchedEffect(savedFontSize) {
        val currentSp = (terminalTextSize / density.density).roundToInt()
        if (currentSp != savedFontSize) {
            val newPx = (savedFontSize * density.density).roundToInt().coerceIn(16, 60)
            terminalTextSize = newPx
            currentTerminalView?.setTextSize(newPx)
        }
    }
    val ctrlStateHolder = remember { mutableStateOf(ModifierState.OFF) }
    var ctrlState by ctrlStateHolder
    val altStateHolder = remember { mutableStateOf(ModifierState.OFF) }
    var altState by altStateHolder
    var recentOutput by remember(activeSession, isVisible) { mutableStateOf<String?>(null) }
    var findRequest by remember(activeSession, isVisible) { mutableStateOf<TerminalFindRequest?>(null) }
    val isCurrentSearchSession: () -> Boolean = {
        val liveSessions = LocalTerminalManager.sessions.value
        val liveActiveId = LocalTerminalManager.activeSessionId.value
        val liveActive = liveSessions.find { it.id == liveActiveId } ?: liveSessions.firstOrNull()
        isVisible && liveActive === activeSession
    }
    var sessionToClose by remember { mutableStateOf<LocalPtySession?>(null) }

    val dragOffsetXState = remember { mutableFloatStateOf(0f) }
    val dragOffsetYState = remember { mutableFloatStateOf(0f) }

    LaunchedEffect(savedCursorStyle, savedBufferSize) {
        LocalTerminalManager.updatePreferences(savedCursorStyle, savedBufferSize)
        currentTerminalView?.currentSession?.emulator?.setCursorStyle()
        currentTerminalView?.invalidate()
    }

    val sendKeyToTerminal: (Int, String) -> Unit = sendKey@{ keyCode, fallbackString ->
        val currentPty = customSession ?: LocalTerminalManager.sessions.value.find { it.id == LocalTerminalManager.activeSessionId.value } ?: activeSession
        if (currentPty.isExited.value && (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER || fallbackString == "\r" || fallbackString == "\n")) {
            if (customSession != null) {
                onClose()
            } else {
                LocalTerminalManager.closeSession(currentPty.id)
            }
            return@sendKey
        }
        val termView = currentTerminalView
        var handled = false
        val ctrl = ctrlState != ModifierState.OFF
        val alt = altState != ModifierState.OFF
        if (termView != null && keyCode != 0) {
            var keyMod = 0
            if (ctrl) keyMod = keyMod or KeyHandler.KEYMOD_CTRL
            if (alt) keyMod = keyMod or KeyHandler.KEYMOD_ALT
            handled = termView.handleKeyCode(keyCode, keyMod)
        }

        if (!handled) {
            currentPty.write(fallbackString)
        }
        if (ctrlState == ModifierState.ONE_SHOT) {
            ctrlState = ModifierState.OFF
        }
        if (altState == ModifierState.ONE_SHOT) {
            altState = ModifierState.OFF
        }
        termView?.requestFocus()
    }

    // Keep consuming PTY output in the session, but repaint only when this view can be seen
    // (including predictive Back preview). Repaint once from the retained emulator on return.
    val renderOutput = LocalMaterialPageActive.current ?: isVisible
    val terminalView = currentTerminalView
    if (renderOutput && terminalView != null) {
        val lifecycleOwner = LocalLifecycleOwner.current
        LaunchedEffect(activeSession, terminalView, lifecycleOwner) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                callbackFlow {
                    val listener: () -> Unit = { trySend(Unit) }
                    activeSession.addTextChangedListener(listener)
                    trySend(Unit)
                    awaitClose { activeSession.removeTextChangedListener(listener) }
                }.conflate().collect {
                    if (terminalView.currentSession === activeSession.terminalSession) {
                        terminalView.onScreenUpdated()
                    }
                }
            }
        }
    }

    val statusBarHeightPx = WindowInsets.statusBars.getTop(density)
    val statusBarHeightDp = with(density) { statusBarHeightPx.toDp() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
            .displayCutoutPadding()
            .navigationBarsPadding()
            .then(
                if (applyImePadding) {
                    // Final keyboard height at animation start: one resize instead of a per-frame terminal reflow
                    Modifier.windowInsetsPadding(WindowInsets.imeAnimationTarget)
                } else {
                    Modifier
                }
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(backgroundColor)
        ) {
            if (customSession != null && showSessionHeader) {
                LocalTerminalSessionHeader(
                    activeSession = activeSession,
                    activeSessionTone = activeSessionTone,
                    backgroundColor = backgroundColor,
                    isMaximized = isMaximized,
                    onToggleMaximize = onToggleMaximize,
                    onDragDelta = onDragDelta,
                    onRetry = onRetry,
                    onClose = onClose
                )
            }

            // NATIVE TERMUX TERMINAL VIEW (Full Screen, spans from the very top pixel)
            LocalTerminalViewHost(
                activeSession = activeSession,
                customSession = customSession,
                backgroundColor = backgroundColor,
                statusBarHeightPx = statusBarHeightPx,
                terminalTextSizeState = terminalTextSizeState,
                currentTerminalViewState = currentTerminalViewState,
                ctrlStateHolder = ctrlStateHolder,
                altStateHolder = altStateHolder,
                density = density,
                onFontSizeChanged = terminalDisplay::setFontSize,
                showKeyboardOnOpen = showKeyboardOnOpen,
                onClose = onClose,
                prepareSelectionDraft = prepareSelectionDraft.takeIf { isVisible },
                modifier = Modifier.weight(1f)
            )

            // Visible status & one-tap recovery strip when a hosted PTY disconnects, drops input, or exits
            LocalTerminalRecoveryStrip(
                hostStatus = hostStatus,
                isExited = isExited,
                customSession = customSession,
                activeSession = activeSession,
                context = context
            )

            // AGCLIO UI V1 TERMINAL DOCK (4-slot neutral strip + single floating composer capsule)
            LocalTerminalExtraKeysBar(
                ctrlState = ctrlState,
                altState = altState,
                commandState = commandState,
                onCtrlStateChange = { ctrlState = it },
                onAltStateChange = { altState = it },
                onSendKey = sendKeyToTerminal,
                onRunCommand = { cmd ->
                    val currentPty = customSession
                        ?: LocalTerminalManager.sessions.value.find { it.id == LocalTerminalManager.activeSessionId.value }
                        ?: activeSession
                    if (!currentPty.isExited.value) {
                        currentPty.write(cmd + "")
                    }
                },
                onStopCommand = {
                    val currentPty = customSession
                        ?: LocalTerminalManager.sessions.value.find { it.id == LocalTerminalManager.activeSessionId.value }
                        ?: activeSession
                    if (!currentPty.isExited.value) {
                        currentPty.write("")
                    }
                },
                onReadClipboard = {
                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
                }
            )
        }

        // FROSTED GLASS BLUR STATUS BAR OVERLAY (Only for full-screen standalone terminal dialog)
        if (statusBarHeightDp > 0.dp && customSession == null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(statusBarHeightDp + 6.dp)
                    .align(Alignment.TopCenter)
                    .background(
                        Brush.verticalGradient(
                            0.0f to com.agclio.theme.AppColors.current.terminalBg.copy(alpha = 0.85f),
                            0.7f to com.agclio.theme.AppColors.current.terminalBg.copy(alpha = 0.53f),
                            1.0f to com.agclio.theme.AppColors.current.terminalBg.copy(alpha = 0f)
                        )
                    )
            )
        }

        // DRAGGABLE FLOATING TAB PILL (Move anywhere on screen)
        if (showFloatingPill && customSession == null) {
            LocalTerminalFloatingTabPill(
                sessions = sessions,
                activeSession = activeSession,
                hostStatus = hostStatus,
                terminalConnected = terminalConnected,
                isSyncingTmux = isSyncingTmux,
                dragOffsetXState = dragOffsetXState,
                dragOffsetYState = dragOffsetYState,
                onRequestCloseSession = { sessionToClose = it },
                onFindInOutput = {
                    if (isCurrentSearchSession()) {
                        findRequest = TerminalFindRequest.capture(activeSession, currentTerminalView)
                        if (findRequest == null) {
                            AppToastHelper.showToast(
                                context.getString(R.string.terminal_find_not_ready), ChatToastType.INFO
                            )
                        }
                    }
                },
                onPreviewRecentOutput = {
                    // If selection changed before recomposition, do not capture the old tab.
                    if (LocalTerminalManager.activeSessionId.value == activeSession.id) {
                        recentOutput = activeSession.captureRecentOutput()
                    }
                },
                onClose = onClose,
                modifier = Modifier.align(Alignment.TopEnd)
            )
        }

        recentOutput?.let { LocalTerminalOutputPreview(it) { recentOutput = null } }
        findRequest?.let { request ->
            LocalTerminalFind(
                request,
                onReveal = { hit ->
                    isCurrentSearchSession() && request.reveal(hit, currentTerminalView)
                },
                onDismiss = { findRequest = null },
            )
        }

        LocalTerminalCloseSessionDialog(
            sessionToClose = sessionToClose,
            onDismiss = { sessionToClose = null },
            onConfirmClose = { targetSession ->
                val idToClose = targetSession.id
                sessionToClose = null
                LocalTerminalManager.closeSession(idToClose)
            }
        )
    }
}
