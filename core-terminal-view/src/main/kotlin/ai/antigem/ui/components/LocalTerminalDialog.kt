package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeHostClient
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.LocalMaterialPageActive
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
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
    backgroundColor: Color = ai.antigem.theme.AppColors.terminalBg,
    isMaximized: Boolean = true,
    onToggleMaximize: (() -> Unit)? = null,
    onDragDelta: ((Float) -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    /** The title / retry / close bar above a [customSession]; off where the screen shows its own (the Run screen). */
    showSessionHeader: Boolean = true,
    /** The screen whose keyboard focus this terminal takes; null = none (the Run screen's terminal). */
    focusScreenMode: ai.antigem.AppViewMode? = ai.antigem.AppViewMode.TERMINAL,
    /** Focus the terminal and open the keyboard when it appears; off for the Run screen (a build log, maybe off screen). */
    showKeyboardOnOpen: Boolean = true,
    /** Whether this terminal container is currently the visible active screen (releases native TerminalView focus when false). */
    isVisible: Boolean = true,
    /** Apply IME animation target padding directly; disable when hosted inside a parent that already applies IME insets (e.g. IdeScreen). */
    applyImePadding: Boolean = true,
    onInstallRuntime: (() -> Unit)? = null,
) = ai.antigem.theme.DarkWorkspaceTheme {
    val context = LocalContext.current

    val sessions by LocalTerminalManager.sessions.collectAsState()
    val restoreStatus by LocalTerminalManager.restoreStatus.collectAsState()
    val restoreScope = rememberCoroutineScope()
    val activeSessionId by LocalTerminalManager.activeSessionId.collectAsState()

    val isSyncingTmux by LocalTerminalManager.isSyncingTmux.collectAsState()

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
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(backgroundColor),
            contentAlignment = Alignment.Center
        ) {
            if (onInstallRuntime != null && customSession == null && !isSyncingTmux) {
                DsActionItem(
                    text = { Text(stringResource(R.string.agclio_chat_connection_runtime_install)) },
                    onClick = onInstallRuntime
                )
            } else if (restoreStatus == null) {
                ai.antigem.ui.designsystem.DsLoadingRow(
                    label = stringResource(R.string.local_terminal_dialog_restoring_active_terminal_sessions)
                )
            } else {
                DsActionItem(
                    text = { Text("${restoreStatus.orEmpty()} · 重试") },
                    onClick = { restoreScope.launch { LocalTerminalManager.getOrCreateOrRestoreSessions(context) } }
                )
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

    val authPreferences = remember { AuthPreferences.getInstance(context) }
    val initialFontSizeSp = remember { authPreferences.getTerminalFontSizeSync() }
    val savedFontSize by authPreferences.terminalFontSize.collectAsState(initial = initialFontSizeSp)
    val savedCursorStyleState = authPreferences.terminalCursorStyle.collectAsState(initial = "BAR")
    val savedCursorStyle by savedCursorStyleState
    val savedBufferSizeState = authPreferences.terminalBufferSize.collectAsState(initial = 5000)
    val savedBufferSize by savedBufferSizeState

    val density = androidx.compose.ui.platform.LocalDensity.current
    val coroutineScope = rememberCoroutineScope()

    val isExited by activeSession.isExited.collectAsState()
    val title by activeSession.title.collectAsState()
    val hostStatus by activeSession.hostStatus.collectAsState()
    val exitCode by activeSession.exitCode.collectAsState()
    val terminalConnected by RuntimeHostClient.connected.collectAsState()
    val activeSessionTone = terminalSessionTone(isExited, exitCode, activeSession.serviceOwned, terminalConnected, hostStatus != null)

    val terminalTextSizeState = remember {
        mutableIntStateOf((initialFontSizeSp * density.density).roundToInt().coerceIn(16, 60))
    }
    var terminalTextSize by terminalTextSizeState

    val currentTerminalViewState = remember { mutableStateOf<TerminalView?>(null) }
    var currentTerminalView by currentTerminalViewState
    // a theme change repaints the terminal in its new colors
    val terminalThemeVersion = ai.antigem.theme.ThemeTerminal.version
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
    var isTabsMenuExpanded by remember { mutableStateOf(false) }
    var showAdvancedTerminals by remember { mutableStateOf(false) }
    var showLegacyTerminals by remember { mutableStateOf(false) }
    LaunchedEffect(isTabsMenuExpanded) {
        if (!isTabsMenuExpanded) {
            showAdvancedTerminals = false
            showLegacyTerminals = false
        }
    }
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
                savedCursorStyleState = savedCursorStyleState,
                savedBufferSizeState = savedBufferSizeState,
                density = density,
                authPreferences = authPreferences,
                coroutineScope = coroutineScope,
                showKeyboardOnOpen = showKeyboardOnOpen,
                onClose = onClose,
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

            // EXTRA-KEYS TOOLBAR (Physical visual click feedback, auto-repeat for arrows, one-shot/lock modifiers)
            LocalTerminalExtraKeysBar(
                ctrlState = ctrlState,
                altState = altState,
                onCtrlStateChange = { ctrlState = it },
                onAltStateChange = { altState = it },
                onSendKey = sendKeyToTerminal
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
                            0.0f to ai.antigem.theme.AppColors.terminalBg.copy(alpha = 0.85f),
                            0.7f to ai.antigem.theme.AppColors.terminalBg.copy(alpha = 0.53f),
                            1.0f to ai.antigem.theme.AppColors.terminalBg.copy(alpha = 0f)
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
                isTabsMenuExpanded = isTabsMenuExpanded,
                onTabsMenuExpandedChange = { isTabsMenuExpanded = it },
                showAdvancedTerminals = showAdvancedTerminals,
                onShowAdvancedTerminalsChange = { showAdvancedTerminals = it },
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
