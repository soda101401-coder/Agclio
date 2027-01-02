package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.data.local.LocalPtySession
import com.agclio.data.local.LocalTerminalManager
import com.agclio.data.local.TerminalCommandPhase
import com.agclio.data.local.TerminalCommandState
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsButtonAnchoredPopup
import com.agclio.ui.designsystem.DsFloatingPopover
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.ui.designsystem.dsElasticPress
import com.agclio.ui.designsystem.dsReadableForeground
import com.agclio.ui.designsystem.dsReportButtonAnchor
import com.agclio.ui.designsystem.dsSurfaceInnerRim
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntRect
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
    prepareSelectionDraft: (() -> ((String) -> Boolean)?)?,
    modifier: Modifier = Modifier
) {
    var terminalTextSize by terminalTextSizeState
    var currentTerminalView by currentTerminalViewState
    var ctrlState by ctrlStateHolder
    var altState by altStateHolder

    val currentActiveSession by rememberUpdatedState(activeSession)
    val currentCustomSession by rememberUpdatedState(customSession)
    val currentDensity by rememberUpdatedState(density)
    val currentOnFontSizeChanged by rememberUpdatedState(onFontSizeChanged)
    val currentOnClose by rememberUpdatedState(onClose)
    val currentDraftPreparation by rememberUpdatedState(prepareSelectionDraft)
    val draftProvider = remember {
        java.util.function.Supplier<TerminalView.DraftSelectionAction?> {
            val selectionView = currentTerminalViewState.value ?: return@Supplier null
            val selected = currentActiveSession
            val cwd = selected.workingDirectory
            val execution = selected.executionId
            val selectedId = LocalTerminalManager.activeSessionId.value
            val appendDraft = currentDraftPreparation?.invoke() ?: return@Supplier null
            if (selected.id != selectedId || selectionView.currentSession !== selected.terminalSession) return@Supplier null
            object : TerminalView.DraftSelectionAction {
                override fun append(text: String): Boolean =
                    currentDraftPreparation != null &&
                        currentTerminalViewState.value === selectionView &&
                        currentActiveSession === selected &&
                        LocalTerminalManager.activeSessionId.value == selectedId &&
                        LocalTerminalManager.sessions.value.any { it === selected } &&
                        selectionView.currentSession === selected.terminalSession &&
                        selected.workingDirectory == cwd && selected.executionId == execution &&
                        text.isNotBlank() && appendDraft(text)

                override fun rejected(tooLarge: Boolean) {
                    AppToastHelper.showToast(selectionView.context.getString(
                        if (tooLarge) R.string.terminal_selection_draft_too_large
                        else R.string.terminal_selection_draft_unavailable
                    ), ChatToastType.INFO)
                }
            }
        }
    }

    val inputListener = remember {
        object : TerminalView.TerminalInputListener {
            override fun onTerminalInput(text: String) {
                val tv = currentTerminalViewState.value
                val custom = currentCustomSession
                val targetPty = custom
                    ?: LocalTerminalManager.sessions.value.find { it.terminalSession == tv?.currentSession }
                    ?: currentActiveSession
                if (targetPty.isExited.value && (text.contains("\n") || text.contains("\r"))) {
                    if (custom != null) {
                        currentOnClose()
                    } else {
                        LocalTerminalManager.closeSession(targetPty.id)
                    }
                    return
                }
                targetPty.write(text)
            }
            override fun onTerminalInputCodePoint(prependEscape: Boolean, codePoint: Int) {
                val tv = currentTerminalViewState.value
                val custom = currentCustomSession
                val targetPty = custom
                    ?: LocalTerminalManager.sessions.value.find { it.terminalSession == tv?.currentSession }
                    ?: currentActiveSession
                if (targetPty.isExited.value && (codePoint == '\n'.code || codePoint == '\r'.code)) {
                    if (custom != null) {
                        currentOnClose()
                    } else {
                        LocalTerminalManager.closeSession(targetPty.id)
                    }
                    return
                }
                targetPty.writeCodePoint(prependEscape, codePoint)
            }
        }
    }

    val sizeListener = remember {
        TerminalView.TerminalSizeListener { cols, rows, widthPx, heightPx ->
            currentActiveSession.updateSize(cols, rows, widthPx, heightPx)
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clipToBounds()
            .background(backgroundColor)
            .padding(horizontal = 4.dp)
    ) {
        AndroidView(
            factory = { ctx ->
                TerminalView(ctx, null).apply {
                    setTopPadding(if (currentCustomSession != null) 0 else statusBarHeightPx)
                    setTextSize(terminalTextSizeState.intValue)
                    isFocusable = true
                    isFocusableInTouchMode = true

                    val client = object : TerminalViewClient {
                        override fun onScale(scale: Float): Float {
                            if (scale < 0.92f || scale > 1.08f) {
                                val doIncrease = scale > 1.0f
                                val newSize = if (doIncrease) terminalTextSizeState.intValue + 1 else terminalTextSizeState.intValue - 1
                                if (newSize in 16..60) {
                                    terminalTextSizeState.intValue = newSize
                                    currentTerminalViewState.value?.setTextSize(newSize)
                                    val newSp = (newSize / currentDensity.density).roundToInt().coerceIn(8, 28)
                                    currentOnFontSizeChanged(newSp)
                                }
                                return 1.0f
                            }
                            return scale
                        }
                        override fun onSingleTapUp(e: MotionEvent) {
                            val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                            this@apply.requestFocus()
                            imm?.showSoftInput(this@apply, 0)
                        }
                        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
                        override fun shouldEnforceCharBasedInput(): Boolean = true
                        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
                        override fun isTerminalViewSelected(): Boolean = true
                        override fun copyModeChanged(copyMode: Boolean) {}
                        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean {
                            val custom = currentCustomSession
                            val targetPty = custom ?: LocalTerminalManager.sessions.value.find { it.terminalSession == session } ?: currentActiveSession
                            if (targetPty.isExited.value) {
                                if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                                    if (custom != null) {
                                        currentOnClose()
                                    } else {
                                        LocalTerminalManager.closeSession(targetPty.id)
                                    }
                                    return true
                                }
                            }
                            val isCtrl = e.isCtrlPressed || ctrlStateHolder.value != ModifierState.OFF
                            if (isCtrl) {
                                when (keyCode) {
                                    KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> {
                                        LocalTerminalManager.selectPreviousSession(ctx)
                                        if (ctrlStateHolder.value == ModifierState.ONE_SHOT) ctrlStateHolder.value = ModifierState.OFF
                                        return true
                                    }
                                    KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> {
                                        LocalTerminalManager.selectNextSession(ctx)
                                        if (ctrlStateHolder.value == ModifierState.ONE_SHOT) ctrlStateHolder.value = ModifierState.OFF
                                        return true
                                    }
                                    KeyEvent.KEYCODE_T -> {
                                        LocalTerminalManager.createNewSession(ctx)
                                        if (ctrlStateHolder.value == ModifierState.ONE_SHOT) ctrlStateHolder.value = ModifierState.OFF
                                        return true
                                    }
                                }
                            }
                            return false
                        }
                        override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
                        override fun onLongPress(event: MotionEvent): Boolean = false
                        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean {
                            val custom = currentCustomSession
                            val targetPty = custom ?: LocalTerminalManager.sessions.value.find { it.terminalSession == session } ?: currentActiveSession
                            if (targetPty.isExited.value) {
                                if (codePoint == '\n'.code || codePoint == '\r'.code) {
                                    if (custom != null) {
                                        currentOnClose()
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
                                        if (ctrlStateHolder.value == ModifierState.ONE_SHOT) ctrlStateHolder.value = ModifierState.OFF
                                        return true
                                    }
                                    '2' -> {
                                        LocalTerminalManager.selectNextSession(ctx)
                                        if (ctrlStateHolder.value == ModifierState.ONE_SHOT) ctrlStateHolder.value = ModifierState.OFF
                                        return true
                                    }
                                    't', 'T' -> {
                                        LocalTerminalManager.createNewSession(ctx)
                                        if (ctrlStateHolder.value == ModifierState.ONE_SHOT) ctrlStateHolder.value = ModifierState.OFF
                                        return true
                                    }
                                }
                            }
                            return false
                        }
                        override fun readControlKey(): Boolean {
                            val active = ctrlStateHolder.value != ModifierState.OFF
                            if (ctrlStateHolder.value == ModifierState.ONE_SHOT) {
                                ctrlStateHolder.value = ModifierState.OFF
                            }
                            return active
                        }
                        override fun readAltKey(): Boolean {
                            val active = altStateHolder.value != ModifierState.OFF
                            if (altStateHolder.value == ModifierState.ONE_SHOT) {
                                altStateHolder.value = ModifierState.OFF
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

                    setTerminalViewClient(client)
                    setTerminalInputListener(inputListener)
                    setTerminalSizeListener(sizeListener)
                    attachSession(currentActiveSession.terminalSession, currentActiveSession.externalEmulator)
                    currentActiveSession.terminalSession.emulator?.setCursorStyle()
                    currentTerminalView = this
                    if (showKeyboardOnOpen) post {
                        requestFocus()
                        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                        imm?.showSoftInput(this, 0)
                    }
                }
            },
            update = { tv ->
                tv.setTopPadding(if (customSession != null) 0 else statusBarHeightPx)
                tv.setTextSize(terminalTextSize)
                tv.setDraftSelectionProvider(draftProvider.takeIf { prepareSelectionDraft != null })
                if (tv.currentSession !== activeSession.terminalSession) {
                    tv.setTerminalSizeListener(null)
                    tv.attachSession(activeSession.terminalSession, activeSession.externalEmulator)
                    activeSession.terminalSession.emulator?.setCursorStyle()
                    tv.setTerminalSizeListener(sizeListener)
                }
                currentTerminalView = tv
            },
            onRelease = { tv ->
                tv.setDraftSelectionProvider(null)
                tv.setTerminalInputListener(null)
                tv.setTerminalSizeListener(null)
                if (currentTerminalView === tv) currentTerminalView = null
            },
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
internal fun LocalTerminalExtraKeysBar(
    ctrlState: ModifierState,
    altState: ModifierState,
    commandState: TerminalCommandState = TerminalCommandState(),
    onCtrlStateChange: (ModifierState) -> Unit,
    onAltStateChange: (ModifierState) -> Unit,
    onSendKey: (Int, String) -> Unit,
    onRunCommand: (String) -> Unit = { cmd -> onSendKey(0, cmd + "\r") },
    onStopCommand: () -> Unit = { onSendKey(0, "\u0003") },
    onReadClipboard: () -> String? = { null },
) {
    var commandDraft by remember { mutableStateOf("") }
    var plusMenuExpanded by remember { mutableStateOf(false) }
    var ctrlMenuExpanded by remember { mutableStateOf(false) }
    var plusAnchor by remember { mutableStateOf<IntRect?>(null) }
    var ctrlAnchor by remember { mutableStateOf<IntRect?>(null) }

    val isRunning = commandState.phase == TerminalCommandPhase.RUNNING
    val hasDraft = commandDraft.isNotBlank()
    val hasActiveModifier = ctrlState != ModifierState.OFF || altState != ModifierState.OFF

    fun submitDraftOrEnter() {
        val text = commandDraft.trim()
        if (text.isNotEmpty()) {
            commandDraft = ""
            onRunCommand(text)
        } else {
            onSendKey(KeyEvent.KEYCODE_ENTER, "\r")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(AppColors.current.terminalBg)
            .padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 4-slot 36dp neutral borderless strip (DsCategoryStrip grammar, >=48dp touch width)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TerminalStripChip(
                label = "Tab",
                enableRepeat = true,
                modifier = Modifier.weight(1f),
                onClick = { onSendKey(KeyEvent.KEYCODE_TAB, "\t") }
            )
            TerminalStripChip(
                label = "↑",
                enableRepeat = true,
                modifier = Modifier.weight(1f),
                onClick = { onSendKey(KeyEvent.KEYCODE_DPAD_UP, "\u001B[A") }
            )
            TerminalStripChip(
                label = "↓",
                enableRepeat = true,
                modifier = Modifier.weight(1f),
                onClick = { onSendKey(KeyEvent.KEYCODE_DPAD_DOWN, "\u001B[B") }
            )
            TerminalStripChip(
                label = stringResource(R.string.local_terminal_dock_control_keys),
                isActive = ctrlMenuExpanded || hasActiveModifier,
                trailingChevron = true,
                modifier = Modifier
                    .weight(1f)
                    .dsReportButtonAnchor { ctrlAnchor = it },
                onClick = {
                    plusMenuExpanded = false
                    ctrlMenuExpanded = !ctrlMenuExpanded
                }
            )
        }

        // Single floating composer capsule (left borderless '+', center input, right 34dp concentric action)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .clip(CircleShape)
                .background(AppColors.current.editorPanel.copy(alpha = 0.94f), CircleShape)
                .dsSurfaceInnerRim(shape = CircleShape, tier = DsSurfaceRimTier.FLOATING)
                .padding(start = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .dsReportButtonAnchor { plusAnchor = it }
                    .clip(CircleShape)
                    .clickable(role = Role.Button) {
                        ctrlMenuExpanded = false
                        plusMenuExpanded = !plusMenuExpanded
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Add,
                    contentDescription = stringResource(R.string.local_terminal_dock_more_actions),
                    tint = if (plusMenuExpanded) AppColors.current.terminalFg else AppColors.current.editorText,
                    modifier = Modifier.size(20.dp)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (commandDraft.isEmpty()) {
                    Text(
                        text = stringResource(R.string.local_terminal_dock_input_placeholder),
                        fontSize = 13.5.sp,
                        color = AppColors.current.editorText.copy(alpha = 0.52f),
                        maxLines = 1
                    )
                }
                BasicTextField(
                    value = commandDraft,
                    onValueChange = { commandDraft = it },
                    singleLine = true,
                    textStyle = TextStyle(
                        color = AppColors.current.terminalFg,
                        fontSize = 13.5.sp,
                        fontFamily = FontFamily.Monospace
                    ),
                    cursorBrush = SolidColor(AppColors.current.terminalCursor),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            if (!isRunning) submitDraftOrEnter()
                        }
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            val actionBg = when {
                isRunning -> MaterialTheme.colorScheme.error
                hasDraft -> MaterialTheme.colorScheme.primary
                else -> AppColors.current.terminalFg.copy(alpha = 0.12f)
            }
            val actionFg = when {
                isRunning -> MaterialTheme.colorScheme.onError
                hasDraft -> MaterialTheme.colorScheme.onPrimary
                else -> AppColors.current.terminalFg
            }
            val actionLabel = stringResource(
                when {
                    isRunning -> R.string.local_terminal_dock_stop_command
                    hasDraft -> R.string.local_terminal_dock_send_command
                    else -> R.string.local_terminal_dock_send_enter
                }
            )
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .dsElasticPress(highlightShape = CircleShape)
                    .clip(CircleShape)
                    .background(actionBg, CircleShape)
                    .clickable(role = Role.Button) {
                        if (isRunning) {
                            onStopCommand()
                        } else {
                            submitDraftOrEnter()
                        }
                    }
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        this.stateDescription = actionLabel
                    },
                contentAlignment = Alignment.Center
            ) {
                when {
                    isRunning -> Icon(
                        imageVector = DsRoundedIcons.Stop,
                        contentDescription = actionLabel,
                        tint = actionFg,
                        modifier = Modifier.size(14.dp)
                    )
                    hasDraft -> Icon(
                        imageVector = DsRoundedIcons.Send,
                        contentDescription = actionLabel,
                        tint = actionFg,
                        modifier = Modifier.size(17.dp)
                    )
                    else -> Text(
                        text = "↵",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = actionFg
                    )
                }
            }
        }
    }

    // Left '+' anchored popup (snippets, paste, clear)
    val activePlusAnchor = plusAnchor
    if (plusMenuExpanded && activePlusAnchor != null) {
        DsButtonAnchoredPopup(
            anchor = activePlusAnchor,
            onDismissRequest = { plusMenuExpanded = false },
            horizontalAlignment = Alignment.Start,
            focusable = false
        ) {
            DsFloatingPopover(
                modifier = Modifier.widthIn(min = 216.dp, max = 264.dp),
                contentPadding = PaddingValues(vertical = 6.dp),
                cornerRadius = AgclioDesign.radii.popover,
                backdrop = false,
                opaque = true
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.local_terminal_dock_snippets),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
                    )
                    val snippets = listOf(
                        stringResource(R.string.local_terminal_dock_snippet_list_files) to "ls -la",
                        stringResource(R.string.local_terminal_dock_snippet_pwd) to "pwd",
                        stringResource(R.string.local_terminal_dock_snippet_disk) to "df -h",
                        stringResource(R.string.local_terminal_dock_snippet_sysinfo) to "uname -a",
                    )
                    snippets.forEach { (title, cmd) ->
                        DsActionItem(
                            text = { Text(title) },
                            trailingIcon = {
                                Text(
                                    text = cmd,
                                    fontSize = 11.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            onClick = {
                                commandDraft = cmd
                                plusMenuExpanded = false
                            }
                        )
                    }
                    DsHairlineDivider()
                    DsActionItem(
                        text = { Text(stringResource(R.string.local_terminal_dock_paste)) },
                        leadingIcon = {
                            Icon(DsRoundedIcons.Paste, null, modifier = Modifier.size(DsRoundedIcons.popoverSize))
                        },
                        onClick = {
                            val clip = onReadClipboard()
                            if (!clip.isNullOrEmpty()) {
                                commandDraft = if (commandDraft.isEmpty()) clip else commandDraft + clip
                            }
                            plusMenuExpanded = false
                        }
                    )
                    DsActionItem(
                        text = { Text(stringResource(R.string.local_terminal_dock_clear)) },
                        leadingIcon = {
                            Icon(DsRoundedIcons.Delete, null, modifier = Modifier.size(DsRoundedIcons.popoverSize))
                        },
                        onClick = {
                            plusMenuExpanded = false
                            onRunCommand("clear")
                        }
                    )
                }
            }
        }
    }

    // Right '控制键' anchored popup (ESC / CTRL / ALT / arrows / ^D / HOME / END / PGUP / PGDN)
    val activeCtrlAnchor = ctrlAnchor
    if (ctrlMenuExpanded && activeCtrlAnchor != null) {
        DsButtonAnchoredPopup(
            anchor = activeCtrlAnchor,
            onDismissRequest = { ctrlMenuExpanded = false },
            horizontalAlignment = Alignment.End,
            focusable = false
        ) {
            DsFloatingPopover(
                modifier = Modifier.widthIn(min = 240.dp, max = 280.dp),
                contentPadding = PaddingValues(10.dp),
                cornerRadius = AgclioDesign.radii.popover,
                backdrop = false,
                opaque = true
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ExtraKey(label = "ESC", modifier = Modifier.weight(1f)) {
                            onSendKey(KeyEvent.KEYCODE_ESCAPE, "\u001B")
                            ctrlMenuExpanded = false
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
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ExtraKey(label = "←", enableRepeat = true, modifier = Modifier.weight(1f)) {
                            onSendKey(KeyEvent.KEYCODE_DPAD_LEFT, "\u001B[D")
                        }
                        ExtraKey(label = "→", enableRepeat = true, modifier = Modifier.weight(1f)) {
                            onSendKey(KeyEvent.KEYCODE_DPAD_RIGHT, "\u001B[C")
                        }
                        ExtraKey(label = "^D", modifier = Modifier.weight(1f)) {
                            onSendKey(0, "\u0004")
                            ctrlMenuExpanded = false
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ExtraKey(label = "HOME", modifier = Modifier.weight(1f)) {
                            onSendKey(KeyEvent.KEYCODE_MOVE_HOME, "\u0001")
                            ctrlMenuExpanded = false
                        }
                        ExtraKey(label = "END", modifier = Modifier.weight(1f)) {
                            onSendKey(KeyEvent.KEYCODE_MOVE_END, "\u0005")
                            ctrlMenuExpanded = false
                        }
                        ExtraKey(label = "PGUP", enableRepeat = true, modifier = Modifier.weight(1f)) {
                            onSendKey(KeyEvent.KEYCODE_PAGE_UP, "\u001B[5~")
                        }
                        ExtraKey(label = "PGDN", enableRepeat = true, modifier = Modifier.weight(1f)) {
                            onSendKey(KeyEvent.KEYCODE_PAGE_DOWN, "\u001B[6~")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TerminalStripChip(
    label: String,
    isActive: Boolean = false,
    trailingChevron: Boolean = false,
    enableRepeat: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val currentOnClick by rememberUpdatedState(onClick)
    val scope = rememberCoroutineScope()
    var isPressed by remember { mutableStateOf(false) }

    val gestureModifier = if (enableRepeat) {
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
        modifier.clickable(role = Role.Button) { currentOnClick() }
    }

    val accent = AppColors.current.terminalCursor
    val bgColor = when {
        isPressed -> AppColors.current.editorLine
        isActive -> accent.copy(alpha = 0.20f)
        else -> AppColors.current.editorPanel
    }
    val fgColor = when {
        isActive -> accent
        else -> AppColors.current.terminalFg
    }

    Box(
        modifier = gestureModifier
            .height(36.dp)
            .dsElasticPress(highlightShape = CircleShape)
            .clip(CircleShape)
            .background(bgColor, CircleShape)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                this.onClick {
                    currentOnClick()
                    true
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = fgColor,
                maxLines = 1
            )
            if (trailingChevron) {
                Icon(
                    imageVector = DsRoundedIcons.Down,
                    contentDescription = null,
                    tint = fgColor.copy(alpha = 0.72f),
                    modifier = Modifier.size(14.dp)
                )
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
        else -> AppColors.current.terminalFg.copy(alpha = 0.08f)
    }

    val opaqueFill = backgroundColor.compositeOver(AppColors.current.terminalBg)
    val textColor = when {
        isPressed -> dsReadableForeground(opaqueFill, AppColors.current.terminalFg)
        isLocked -> dsReadableForeground(opaqueFill, AppColors.current.terminalFg)
        isActive -> dsReadableForeground(opaqueFill, accent)
        else -> AppColors.current.terminalFg
    }

    val keyShape = RoundedCornerShape(10.dp)

    Box(
        modifier = keyModifier
            .heightIn(min = 36.dp)
            .dsElasticPress(highlightShape = keyShape)
            .clip(keyShape)
            .background(backgroundColor, keyShape)
            .dsSurfaceInnerRim(
                shape = keyShape,
                tier = DsSurfaceRimTier.TACTILE,
                enabled = isActive || isLocked || isPressed
            )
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
            }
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
