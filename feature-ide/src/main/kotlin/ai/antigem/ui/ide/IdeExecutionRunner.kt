package ai.antigem.ui.ide

import ai.antigem.ui.designsystem.DsIconButton

import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.ui.designsystem.dsElasticPress
import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import ai.antigem.ui.designsystem.dsReadableForeground

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import ai.antigem.data.local.LocalPtySession
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

data class IdeExecutionRequest(
    val id: String = UUID.randomUUID().toString(),
    val profileName: String,
    val command: String,
    val workingDir: String? = null
)

private enum class IdeKeyModifierState { OFF, ONE_SHOT, LOCKED }

@Composable
fun IdeExecutionRunnerSheet(
    request: IdeExecutionRequest,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current

    var sessionKey by remember(request.id) { mutableStateOf(request.id) }
    var terminalTextSize by remember { mutableIntStateOf((13 * density.density).toInt().coerceIn(16, 60)) }
    var currentTerminalView by remember(sessionKey) { mutableStateOf<TerminalView?>(null) }
    var ctrlState by remember { mutableStateOf(IdeKeyModifierState.OFF) }
    var altState by remember { mutableStateOf(IdeKeyModifierState.OFF) }

    // Remote mode: the command runs on the server, in its own tmux session reached over SSH (a PC in use only when it
    // allows a shell for this phone; otherwise here)
    val remoteRun = remember(sessionKey) { ai.antigem.data.preferences.AuthPreferences.remoteShell }
    val runSessionName = remember(sessionKey) { "antigem-run-" + UUID.randomUUID().toString().take(8) }

    val sessionState = remember(sessionKey) { mutableStateOf<LocalPtySession?>(null) }
    LaunchedEffect(sessionKey) {
        val displayCmd = request.command
        val escapedCmd = displayCmd.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
        val wrappedCmd = "echo -e \"\\033[1;32m▶ $escapedCmd\\033[0m\"; $displayCmd"
        val session = if (remoteRun) {
            val prefs = ai.antigem.data.preferences.AuthPreferences.getInstance(context)
            val (host, port, user, pass) = withContext(Dispatchers.IO) {
                prefs.sshSettings.first()
            }
            ensureActive()
            val dir = request.workingDir?.takeIf { it.isNotBlank() }
            val cdPart = if (dir != null) "cd '" + dir.replace("'", "'\\''") + "' 2>/dev/null; " else ""
            LocalPtySession(
                id = "ide_run_${UUID.randomUUID()}",
                initialTitle = request.profileName,
                context = context,
                isSsh = true,
                sshHost = host,
                sshPort = port,
                sshUser = user,
                sshPass = pass,
                tmuxSessionName = runSessionName,
                initialCommand = cdPart + wrappedCmd
            )
        } else {
            ensureActive()
            LocalPtySession(
                id = "ide_run_${UUID.randomUUID()}",
                initialTitle = request.profileName,
                context = context,
                forceShell = "bash",
                initialWorkingDir = request.workingDir,
                initialCommand = wrappedCmd
            )
        }
        try {
            sessionState.value = session
            awaitCancellation()
        } finally {
            if (remoteRun) {
                session.close()
                ai.antigem.data.remote.RemoteServerManager.killTmuxSession(runSessionName)
            } else {
                closeWithChildren(session)
            }
        }
    }
    val ptySession = sessionState.value
    val isExited = ptySession?.isExited?.collectAsStateWithLifecycle()?.value ?: false

    // The session is its own TerminalSessionClient, so the view only repaints when told to
    DisposableEffect(ptySession, currentTerminalView) {
        val tv = currentTerminalView
        if (tv == null || ptySession == null) return@DisposableEffect onDispose {}
        val listener: () -> Unit = { tv.post { tv.onScreenUpdated(); tv.invalidate() } }
        ptySession.addTextChangedListener(listener)
        onDispose { ptySession.removeTextChangedListener(listener) }
    }

    fun sendKeyToTerminal(keyCode: Int, fallbackString: String) {
        val tv = currentTerminalView ?: return
        val session = ptySession ?: return
        val currentSession = session.terminalSession

        val isCtrl = ctrlState != IdeKeyModifierState.OFF
        val isAlt = altState != IdeKeyModifierState.OFF

        val event = KeyEvent(
            0L, 0L, KeyEvent.ACTION_DOWN, keyCode, 0,
            (if (isCtrl) KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON else 0) or
                    (if (isAlt) KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON else 0)
        )

        val handled = tv.mClient?.onKeyDown(keyCode, event, currentSession) == true
        if (!handled) {
            session.write(fallbackString)
        }

        if (ctrlState == IdeKeyModifierState.ONE_SHOT) ctrlState = IdeKeyModifierState.OFF
        if (altState == IdeKeyModifierState.ONE_SHOT) altState = IdeKeyModifierState.OFF
    }

    Surface(
        color = ai.antigem.theme.AppColors.current.editorBg,
        modifier = modifier.fillMaxSize()
    ) {
        Column(
            modifier = Modifier.fillMaxSize()
        ) {
            // Header Bar
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ai.antigem.theme.AppColors.current.editorPanel)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (!isExited) ai.antigem.theme.AppColors.current.success else ai.antigem.theme.AppColors.current.danger)
                    )

                    Column {
                        Text(
                            text = request.profileName,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = AppColors.current.editorText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = when {
                                ptySession == null -> request.command
                                !isExited -> stringResource(R.string.ide_execution_runner_running, request.command)
                                else -> stringResource(R.string.ide_execution_runner_finished_exited)
                            },
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (!isExited) ai.antigem.theme.AppColors.current.success else ai.antigem.theme.AppColors.current.danger
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // Re-run / Restart
                    DsIconButton(
                        icon = DsRoundedIcons.Refresh,
                        label = stringResource(R.string.codex_settings_screen_restart),
                        enabled = ptySession != null,
                        loading = ptySession == null,
                        onClick = {
                            sessionKey = UUID.randomUUID().toString()
                        },
                        modifier = Modifier.size(32.dp),
                        tint = ai.antigem.theme.AppColors.current.terminalFg,
                        iconSize = 18.dp
                    )

                    // Stop / Interrupt (Ctrl+C)
                    DsIconButton(
                        icon = DsRoundedIcons.Stop,
                        label = stringResource(R.string.chat_input_bar_stop),
                        enabled = ptySession != null,
                        onClick = {
                            if (ptySession == null) return@DsIconButton
                            if (!isExited) {
                                ptySession.write("\u0003")
                            } else {
                                ptySession.close()
                            }
                        },
                        modifier = Modifier.size(32.dp),
                        tint = if (!isExited) ai.antigem.theme.AppColors.current.danger else ai.antigem.theme.AppColors.current.terminalFg.copy(alpha = 0.45f),
                        iconSize = 18.dp
                    )

                    // Clear Screen
                    DsIconButton(
                        icon = DsRoundedIcons.ClearList,
                        label = stringResource(R.string.custom_system_prompt_dialog_clear),
                        onClick = {
                            try {
                                ptySession?.terminalSession?.reset()
                                ptySession?.write("\u000c")
                            } catch (_: Exception) {}
                        },
                        modifier = Modifier.size(32.dp),
                        tint = ai.antigem.theme.AppColors.current.terminalFg,
                        iconSize = 18.dp
                    )

                    // Close
                    DsIconButton(
                        icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = onClose,
                        modifier = Modifier.size(32.dp),
                        tint = ai.antigem.theme.AppColors.current.terminalFg,
                        iconSize = 19.dp
                    )
                }
            }
            DsHairlineDivider(color = ai.antigem.theme.AppColors.current.editorBorder.copy(alpha = 0.6f))

            // Interactive Native Termux Terminal View
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(ai.antigem.theme.AppColors.current.terminalBg)
                    .padding(horizontal = 4.dp, vertical = 2.dp)
            ) {
                if (ptySession != null) key(sessionKey) {
                    AndroidView(
                        factory = { ctx ->
                            TerminalView(ctx, null).apply {
                                setTextSize(terminalTextSize)
                                isFocusable = true
                                isFocusableInTouchMode = true

                                setTerminalViewClient(object : TerminalViewClient {
                                    override fun onScale(scale: Float): Float {
                                        if (scale < 0.92f || scale > 1.08f) {
                                            val doIncrease = scale > 1.0f
                                            val newSize = if (doIncrease) terminalTextSize + 1 else terminalTextSize - 1
                                            if (newSize in 16..60) {
                                                terminalTextSize = newSize
                                                this@apply.setTextSize(terminalTextSize)
                                            }
                                            return 1.0f
                                        }
                                        return scale
                                    }

                                    override fun onSingleTapUp(e: MotionEvent) {
                                        this@apply.requestFocus()
                                        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                                        imm.showSoftInput(this@apply, 0)
                                    }

                                    override fun shouldBackButtonBeMappedToEscape(): Boolean = false
                                    override fun shouldEnforceCharBasedInput(): Boolean = false
                                    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
                                    override fun isTerminalViewSelected(): Boolean = true
                                    override fun copyModeChanged(copyMode: Boolean) {}

                                    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean {
                                        val isCtrl = e.isCtrlPressed || ctrlState != IdeKeyModifierState.OFF
                                        val isAlt = e.isAltPressed || altState != IdeKeyModifierState.OFF

                                        if (isCtrl && keyCode == KeyEvent.KEYCODE_C) {
                                            ptySession.write("\u0003")
                                            if (ctrlState == IdeKeyModifierState.ONE_SHOT) ctrlState = IdeKeyModifierState.OFF
                                            return true
                                        }
                                        return false
                                    }

                                    override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
                                    override fun onLongPress(event: MotionEvent): Boolean = false
                                    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false

                                    override fun readControlKey(): Boolean = ctrlState != IdeKeyModifierState.OFF
                                    override fun readAltKey(): Boolean = altState != IdeKeyModifierState.OFF
                                    override fun readShiftKey(): Boolean = false
                                    override fun readFnKey(): Boolean = false

                                    override fun onEmulatorSet() {
                                        post {
                                            onScreenUpdated()
                                            invalidate()
                                        }
                                    }

                                    override fun logError(tag: String, message: String) {}
                                    override fun logWarn(tag: String, message: String) {}
                                    override fun logInfo(tag: String, message: String) {}
                                    override fun logDebug(tag: String, message: String) {}
                                    override fun logVerbose(tag: String, message: String) {}
                                    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {}
                                    override fun logStackTrace(tag: String, e: Exception) {}
                                })

                                setTerminalInputListener(object : TerminalView.TerminalInputListener {
                                    override fun onTerminalInput(text: String) {
                                        ptySession.write(text)
                                    }
                                    override fun onTerminalInputCodePoint(prependEscape: Boolean, codePoint: Int) {
                                        ptySession.writeCodePoint(prependEscape, codePoint)
                                    }
                                })

                                setTerminalSizeListener { cols, rows, widthPx, heightPx ->
                                    ptySession.updateSize(cols, rows, widthPx, heightPx)
                                }

                                attachSession(ptySession.terminalSession)
                                currentTerminalView = this

                                post {
                                    requestFocus()
                                    val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                                    imm.showSoftInput(this, 0)
                                }
                            }
                        },
                        update = { tv ->
                            currentTerminalView = tv
                            tv.setTextSize(terminalTextSize)
                            tv.setTerminalInputListener(object : TerminalView.TerminalInputListener {
                                override fun onTerminalInput(text: String) {
                                    ptySession.write(text)
                                }
                                override fun onTerminalInputCodePoint(prependEscape: Boolean, codePoint: Int) {
                                    ptySession.writeCodePoint(prependEscape, codePoint)
                                }
                            })
                            tv.setTerminalSizeListener { cols, rows, widthPx, heightPx ->
                                ptySession.updateSize(cols, rows, widthPx, heightPx)
                            }
                            if (tv.currentSession != ptySession.terminalSession) {
                                tv.attachSession(ptySession.terminalSession)
                            }
                            tv.post {
                                tv.onScreenUpdated()
                                tv.invalidate()
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            // Bottom Extra Keys Bar (Quick access to terminal navigation)
            DsHairlineDivider(color = ai.antigem.theme.AppColors.current.editorBorder.copy(alpha = 0.6f))
            Surface(
                color = ai.antigem.theme.AppColors.current.editorBg,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    IdeTermKey(label = "ESC", modifier = Modifier.weight(1f)) {
                        sendKeyToTerminal(KeyEvent.KEYCODE_ESCAPE, "\u001B")
                    }
                    IdeTermKey(label = "TAB", modifier = Modifier.weight(1f)) {
                        sendKeyToTerminal(KeyEvent.KEYCODE_TAB, "\t")
                    }
                    IdeTermKey(
                        label = "CTRL",
                        isActive = ctrlState != IdeKeyModifierState.OFF,
                        isLocked = ctrlState == IdeKeyModifierState.LOCKED,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            ctrlState = if (ctrlState == IdeKeyModifierState.OFF) IdeKeyModifierState.ONE_SHOT else IdeKeyModifierState.OFF
                        },
                        onLongClick = {
                            ctrlState = if (ctrlState == IdeKeyModifierState.LOCKED) IdeKeyModifierState.OFF else IdeKeyModifierState.LOCKED
                        }
                    )
                    IdeTermKey(
                        label = "ALT",
                        isActive = altState != IdeKeyModifierState.OFF,
                        isLocked = altState == IdeKeyModifierState.LOCKED,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            altState = if (altState == IdeKeyModifierState.OFF) IdeKeyModifierState.ONE_SHOT else IdeKeyModifierState.OFF
                        },
                        onLongClick = {
                            altState = if (altState == IdeKeyModifierState.LOCKED) IdeKeyModifierState.OFF else IdeKeyModifierState.LOCKED
                        }
                    )
                    IdeTermKey(label = "↑", modifier = Modifier.weight(1f)) {
                        sendKeyToTerminal(KeyEvent.KEYCODE_DPAD_UP, "\u001B[A")
                    }
                    IdeTermKey(label = "↓", modifier = Modifier.weight(1f)) {
                        sendKeyToTerminal(KeyEvent.KEYCODE_DPAD_DOWN, "\u001B[B")
                    }
                    IdeTermKey(label = "←", modifier = Modifier.weight(1f)) {
                        sendKeyToTerminal(KeyEvent.KEYCODE_DPAD_LEFT, "\u001B[D")
                    }
                    IdeTermKey(label = "→", modifier = Modifier.weight(1f)) {
                        sendKeyToTerminal(KeyEvent.KEYCODE_DPAD_RIGHT, "\u001B[C")
                    }
                }
            }
        }
    }
}

/** Kills the command and everything it started (see RunManager.killTree). */
private fun closeWithChildren(session: LocalPtySession) = ai.antigem.data.run.RunManager.killTree(session)

@Composable
private fun IdeTermKey(
    label: String,
    isActive: Boolean = false,
    isLocked: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
    onLongClick: (() -> Unit)? = null
) {
    var isPressed by remember { mutableStateOf(false) }

    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnLongClick by rememberUpdatedState(onLongClick)

    val keyModifier = modifier.pointerInput(Unit) {
        detectTapGestures(
            onPress = {
                isPressed = true
                try {
                    tryAwaitRelease()
                } finally {
                    isPressed = false
                }
            },
            onTap = {
                currentOnClick()
            },
            onLongPress = {
                currentOnLongClick?.invoke()
            }
        )
    }

    val accent = AppColors.current.terminalCursor
    val backgroundColor = when {
        isPressed -> AppColors.current.editorLine
        isLocked -> accent.copy(alpha = 0.5f)
        isActive -> accent.copy(alpha = 0.25f)
        else -> AppColors.current.editorPanel
    }

    val opaqueFill = backgroundColor.compositeOver(AppColors.current.editorBg)
    val textColor = when {
        isPressed -> dsReadableForeground(opaqueFill, AppColors.current.editorText)
        isLocked -> dsReadableForeground(opaqueFill, AppColors.current.editorText)
        isActive -> dsReadableForeground(opaqueFill, accent)
        else -> AppColors.current.editorText
    }

    val keyShape = RoundedCornerShape(10.dp)

    Surface(
        modifier = keyModifier
            .heightIn(min = 32.dp)
            .dsElasticPress(highlightShape = keyShape)
            .dsSurfaceInnerRim(shape = keyShape, tier = DsSurfaceRimTier.TACTILE)
            .clip(keyShape),
        color = backgroundColor,
        border = null,
        shape = keyShape
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = if (isActive || isLocked || isPressed) FontWeight.Bold else FontWeight.SemiBold,
                color = textColor
            )
        }
    }
}
