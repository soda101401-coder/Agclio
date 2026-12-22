package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.ui.designsystem.dsElasticPress
import ai.antigem.ui.designsystem.dsReadableForeground
import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun LocalTerminalViewHost(
    activeSession: LocalPtySession,
    customSession: LocalPtySession?,
    backgroundColor: Color,
    statusBarHeightPx: Int,
    terminalTextSizeState: MutableIntState,
    currentTerminalViewState: MutableState<TerminalView?>,
    ctrlStateHolder: MutableState<ModifierState>,
    altStateHolder: MutableState<ModifierState>,
    density: Density,
    onFontSizeChanged: (Int) -> Unit,
    showKeyboardOnOpen: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    var terminalTextSize by terminalTextSizeState
    var currentTerminalView by currentTerminalViewState
    var ctrlState by ctrlStateHolder
    var altState by altStateHolder

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clipToBounds()
            .background(backgroundColor)
            .padding(horizontal = 4.dp)
    ) {
        key(activeSession.id) {
            AndroidView(
                factory = { ctx ->
                    TerminalView(ctx, null).apply {
                        setTopPadding(if (customSession != null) 0 else statusBarHeightPx)
                        setTextSize(terminalTextSize)
                        isFocusable = true
                        isFocusableInTouchMode = true

                        val createClient: () -> TerminalViewClient = {
                            object : TerminalViewClient {
                                override fun onScale(scale: Float): Float {
                                    if (scale < 0.92f || scale > 1.08f) {
                                        val doIncrease = scale > 1.0f
                                        val newSize = if (doIncrease) terminalTextSize + 1 else terminalTextSize - 1
                                        if (newSize in 16..60) {
                                            terminalTextSize = newSize
                                            currentTerminalView?.setTextSize(terminalTextSize)
                                            val newSp = (newSize / density.density).roundToInt().coerceIn(8, 28)
                                            onFontSizeChanged(newSp)
                                        }
                                        return 1.0f
                                    }
                                    return scale
                                }
                                override fun onSingleTapUp(e: MotionEvent) {
                                    val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                                    this@apply.requestFocus()
                                    imm.showSoftInput(this@apply, 0)
                                }
                                override fun shouldBackButtonBeMappedToEscape(): Boolean = false
                                override fun shouldEnforceCharBasedInput(): Boolean = true
                                override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
                                override fun isTerminalViewSelected(): Boolean = true
                                override fun copyModeChanged(copyMode: Boolean) {}
                                override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean {
                                    val targetPty = customSession ?: LocalTerminalManager.sessions.value.find { it.terminalSession == session } ?: activeSession
                                    if (targetPty.isExited.value) {
                                        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                                            if (customSession != null) {
                                                onClose()
                                            } else {
                                                LocalTerminalManager.closeSession(targetPty.id)
                                            }
                                            return true
                                        }
                                    }
                                    val isCtrl = e.isCtrlPressed || ctrlState != ModifierState.OFF
                                    if (isCtrl) {
                                        when (keyCode) {
                                            KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> {
                                                LocalTerminalManager.selectPreviousSession(ctx)
                                                if (ctrlState == ModifierState.ONE_SHOT) ctrlState = ModifierState.OFF
                                                return true
                                            }
                                            KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> {
                                                LocalTerminalManager.selectNextSession(ctx)
                                                if (ctrlState == ModifierState.ONE_SHOT) ctrlState = ModifierState.OFF
                                                return true
                                            }
                                            KeyEvent.KEYCODE_T -> {
                                                LocalTerminalManager.createNewSession(ctx)
                                                if (ctrlState == ModifierState.ONE_SHOT) ctrlState = ModifierState.OFF
                                                return true
                                            }
                                        }
                                    }
                                    return false
                                }
                                override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
                                override fun onLongPress(event: MotionEvent): Boolean = false
                                override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean {
                                    val targetPty = customSession ?: LocalTerminalManager.sessions.value.find { it.terminalSession == session } ?: activeSession
                                    if (targetPty.isExited.value) {
                                        if (codePoint == '\n'.code || codePoint == '\r'.code) {
                                            if (customSession != null) {
                                                onClose()
                                            } else {
                                                LocalTerminalManager.closeSession(targetPty.id)
                                            }
                                            return true
                                        }
                                    }
                                    if (ctrlDown) {
                                        when (codePoint.toChar()) {
                                            '1' -> {
                                                LocalTerminalManager.selectPreviousSession(ctx)
                                                if (ctrlState == ModifierState.ONE_SHOT) ctrlState = ModifierState.OFF
                                                return true
                                            }
                                            '2' -> {
                                                LocalTerminalManager.selectNextSession(ctx)
                                                if (ctrlState == ModifierState.ONE_SHOT) ctrlState = ModifierState.OFF
                                                return true
                                            }
                                            't', 'T' -> {
                                                LocalTerminalManager.createNewSession(ctx)
                                                if (ctrlState == ModifierState.ONE_SHOT) ctrlState = ModifierState.OFF
                                                return true
                                            }
                                        }
                                    }
                                    return false
                                }
                                override fun readControlKey(): Boolean {
                                    val active = ctrlState != ModifierState.OFF
                                    if (ctrlState == ModifierState.ONE_SHOT) {
                                        ctrlState = ModifierState.OFF
                                    }
                                    return active
                                }
                                override fun readAltKey(): Boolean {
                                    val active = altState != ModifierState.OFF
                                    if (altState == ModifierState.ONE_SHOT) {
                                        altState = ModifierState.OFF
                                    }
                                    return active
                                }
                                override fun readShiftKey(): Boolean = false
                                override fun readFnKey(): Boolean = false
                                override fun onEmulatorSet() {}
                                override fun logError(tag: String, message: String) { android.util.Log.e("TerminalViewKey", message) }
                                override fun logWarn(tag: String, message: String) { android.util.Log.w("TerminalViewKey", message) }
                                override fun logInfo(tag: String, message: String) {}
                                override fun logDebug(tag: String, message: String) {}
                                override fun logVerbose(tag: String, message: String) {}
                                override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { android.util.Log.e("TerminalViewKey", message, e) }
                                override fun logStackTrace(tag: String, e: Exception) { android.util.Log.e("TerminalViewKey", "stacktrace", e) }
                            }
                        }

                        setTerminalViewClient(createClient())
                        setTerminalInputListener(object : TerminalView.TerminalInputListener {
                            override fun onTerminalInput(text: String) {
                                val targetPty = customSession ?: LocalTerminalManager.sessions.value.find { it.terminalSession == currentSession } ?: activeSession
                                if (targetPty.isExited.value && (text.contains("\n") || text.contains("\r"))) {
                                    if (customSession != null) {
                                        onClose()
                                    } else {
                                        LocalTerminalManager.closeSession(targetPty.id)
                                    }
                                    return
                                }
                                targetPty.write(text)
                            }
                            override fun onTerminalInputCodePoint(prependEscape: Boolean, codePoint: Int) {
                                val targetPty = customSession ?: LocalTerminalManager.sessions.value.find { it.terminalSession == currentSession } ?: activeSession
                                if (targetPty.isExited.value && (codePoint == '\n'.code || codePoint == '\r'.code)) {
                                    if (customSession != null) {
                                        onClose()
                                    } else {
                                        LocalTerminalManager.closeSession(targetPty.id)
                                    }
                                    return
                                }
                                targetPty.writeCodePoint(prependEscape, codePoint)
                            }
                        })
                        setTerminalSizeListener { cols, rows, widthPx, heightPx ->
                            activeSession.updateSize(cols, rows, widthPx, heightPx)
                        }
                        attachSession(activeSession.terminalSession, activeSession.externalEmulator)
                        activeSession.terminalSession.emulator?.setCursorStyle()
                        currentTerminalView = this
                        if (showKeyboardOnOpen) post {
                            requestFocus()
                            val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                            imm.showSoftInput(this, 0)
                        }
                    }
                },
                update = { tv ->
                    tv.setTopPadding(if (customSession != null) 0 else statusBarHeightPx)
                    tv.setTextSize(terminalTextSize)
                    if (tv.currentSession != activeSession.terminalSession) {
                        tv.setTerminalSizeListener(null)
                        tv.attachSession(activeSession.terminalSession, activeSession.externalEmulator)
                        activeSession.terminalSession.emulator?.setCursorStyle()
                    }
                    tv.setTerminalInputListener(object : TerminalView.TerminalInputListener {
                        override fun onTerminalInput(text: String) {
                            val targetPty = customSession ?: LocalTerminalManager.sessions.value.find { it.terminalSession == tv.currentSession } ?: activeSession
                            if (targetPty.isExited.value && (text.contains("\n") || text.contains("\r"))) {
                                if (customSession != null) {
                                    onClose()
                                } else {
                                    LocalTerminalManager.closeSession(targetPty.id)
                                }
                                return
                            }
                            targetPty.write(text)
                        }
                        override fun onTerminalInputCodePoint(prependEscape: Boolean, codePoint: Int) {
                            val targetPty = customSession ?: LocalTerminalManager.sessions.value.find { it.terminalSession == tv.currentSession } ?: activeSession
                            if (targetPty.isExited.value && (codePoint == '\n'.code || codePoint == '\r'.code)) {
                                if (customSession != null) {
                                    onClose()
                                } else {
                                    LocalTerminalManager.closeSession(targetPty.id)
                                }
                                return
                            }
                            targetPty.writeCodePoint(prependEscape, codePoint)
                        }
                    })
                    tv.setTerminalSizeListener { cols, rows, widthPx, heightPx ->
                        activeSession.updateSize(cols, rows, widthPx, heightPx)
                    }
                    currentTerminalView = tv
                },
                onRelease = { tv ->
                    if (currentTerminalView === tv) currentTerminalView = null
                },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
internal fun LocalTerminalExtraKeysBar(
    ctrlState: ModifierState,
    altState: ModifierState,
    onCtrlStateChange: (ModifierState) -> Unit,
    onAltStateChange: (ModifierState) -> Unit,
    onSendKey: (Int, String) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        DsHairlineDivider(color = AppColors.current.editorText.copy(alpha = 0.1f))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 3.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            // ROW 1: ESC | / | - | HOME | ↑ | END | PGUP
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            ExtraKey(label = "ESC", modifier = Modifier.weight(1f)) {
                onSendKey(KeyEvent.KEYCODE_ESCAPE, "\u001B")
            }
            ExtraKey(label = "/", enableRepeat = true, modifier = Modifier.weight(1f)) {
                onSendKey(KeyEvent.KEYCODE_SLASH, "/")
            }
            ExtraKey(label = "-", enableRepeat = true, modifier = Modifier.weight(1f)) {
                onSendKey(KeyEvent.KEYCODE_MINUS, "-")
            }
            ExtraKey(label = "HOME", modifier = Modifier.weight(1f)) {
                onSendKey(KeyEvent.KEYCODE_MOVE_HOME, "\u0001")
            }
            ExtraKey(label = "↑", enableRepeat = true, modifier = Modifier.weight(1f)) {
                onSendKey(KeyEvent.KEYCODE_DPAD_UP, "\u001B[A")
            }
            ExtraKey(label = "END", modifier = Modifier.weight(1f)) {
                onSendKey(KeyEvent.KEYCODE_MOVE_END, "\u0005")
            }
            ExtraKey(label = "PGUP", enableRepeat = true, modifier = Modifier.weight(1f)) {
                onSendKey(KeyEvent.KEYCODE_PAGE_UP, "\u001B[5~")
            }
        }

        // ROW 2: ↹ (TAB) | CTRL | ALT | ← | ↓ | → | PGDN
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            ExtraKey(label = "↹", enableRepeat = true, modifier = Modifier.weight(1f)) {
                onSendKey(KeyEvent.KEYCODE_TAB, "\t")
            }
            ExtraKey(
                label = "CTRL",
                isActive = ctrlState != ModifierState.OFF,
                isLocked = ctrlState == ModifierState.LOCKED,
                modifier = Modifier.weight(1f),
                onClick = {
                    onCtrlStateChange(if (ctrlState == ModifierState.OFF) ModifierState.ONE_SHOT else ModifierState.OFF)
                },
                onLongClick = {
                    onCtrlStateChange(if (ctrlState == ModifierState.LOCKED) ModifierState.OFF else ModifierState.LOCKED)
                }
            )
            ExtraKey(
                label = "ALT",
                isActive = altState != ModifierState.OFF,
                isLocked = altState == ModifierState.LOCKED,
                modifier = Modifier.weight(1f),
                onClick = {
                    onAltStateChange(if (altState == ModifierState.OFF) ModifierState.ONE_SHOT else ModifierState.OFF)
                },
                onLongClick = {
                    onAltStateChange(if (altState == ModifierState.LOCKED) ModifierState.OFF else ModifierState.LOCKED)
                }
            )
            ExtraKey(label = "←", enableRepeat = true, modifier = Modifier.weight(1f)) {
                onSendKey(KeyEvent.KEYCODE_DPAD_LEFT, "\u001B[D")
            }
            ExtraKey(label = "↓", enableRepeat = true, modifier = Modifier.weight(1f)) {
                onSendKey(KeyEvent.KEYCODE_DPAD_DOWN, "\u001B[B")
            }
            ExtraKey(label = "→", enableRepeat = true, modifier = Modifier.weight(1f)) {
                onSendKey(KeyEvent.KEYCODE_DPAD_RIGHT, "\u001B[C")
            }
            ExtraKey(label = "PGDN", enableRepeat = true, modifier = Modifier.weight(1f)) {
                onSendKey(KeyEvent.KEYCODE_PAGE_DOWN, "\u001B[6~")
            }
        }
    }
    }
}

@Composable
private fun ExtraKey(
    label: String,
    isActive: Boolean = false,
    isLocked: Boolean = false,
    modifier: Modifier = Modifier,
    enableRepeat: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnLongClick by rememberUpdatedState(onLongClick)
    val scope = rememberCoroutineScope()
    var isPressed by remember { mutableStateOf(false) }

    val keyModifier = if (enableRepeat) {
        modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                isPressed = true
                currentOnClick()

                val repeatJob = scope.launch {
                    delay(350)
                    while (true) {
                        currentOnClick()
                        delay(55)
                    }
                }

                try {
                    waitForUpOrCancellation()
                } finally {
                    repeatJob.cancel()
                    isPressed = false
                }
            }
        }
    } else {
        modifier.pointerInput(Unit) {
            detectTapGestures(
                onPress = {
                    isPressed = true
                    tryAwaitRelease()
                    isPressed = false
                },
                onTap = {
                    currentOnClick()
                },
                onLongPress = {
                    currentOnLongClick?.invoke()
                }
            )
        }
    }

    val modifierStateLabel = if (onLongClick != null) stringResource(
        when {
            isLocked -> R.string.local_terminal_key_modifier_locked
            isActive -> R.string.local_terminal_key_modifier_one_shot
            else -> R.string.local_terminal_key_modifier_off
        }
    ) else null
    val modifierActionLabel = if (onLongClick != null) stringResource(
        if (isLocked) R.string.local_terminal_key_modifier_unlock else R.string.local_terminal_key_modifier_lock
    ) else null
    val accent = AppColors.current.terminalCursor
    val backgroundColor = when {
        isPressed -> AppColors.current.editorLine
        isLocked -> accent.copy(alpha = 0.5f)
        isActive -> accent.copy(alpha = 0.25f)
        else -> Color.Transparent
    }

    val opaqueFill = backgroundColor.compositeOver(AppColors.current.terminalBg)
    val textColor = when {
        isPressed -> dsReadableForeground(opaqueFill, AppColors.current.terminalFg)
        isLocked -> dsReadableForeground(opaqueFill, AppColors.current.terminalFg)
        isActive -> dsReadableForeground(opaqueFill, accent)
        else -> AppColors.current.editorText
    }

    val keyShape = RoundedCornerShape(10.dp)

    Surface(
        modifier = keyModifier
            .heightIn(min = 34.dp)
            .dsElasticPress(highlightShape = keyShape)
            .dsSurfaceInnerRim(
                shape = keyShape,
                tier = DsSurfaceRimTier.TACTILE,
                enabled = isActive || isLocked || isPressed
            )
            .clip(keyShape)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                this.onClick {
                    currentOnClick()
                    true
                }
                if (modifierStateLabel != null && modifierActionLabel != null) {
                    stateDescription = modifierStateLabel
                    this.onLongClick(label = modifierActionLabel) {
                        currentOnLongClick?.let { action ->
                            action()
                            true
                        } ?: false
                    }
                }
            },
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = label,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = if (isActive || isLocked || isPressed) FontWeight.Bold else FontWeight.SemiBold,
                    color = textColor
                )
                if (isLocked) {
                    Spacer(modifier = Modifier.width(3.dp))
                    Box(
                        modifier = Modifier
                            .size(4.dp)
                            .background(textColor, CircleShape)
                    )
                }
            }
        }
    }
}
