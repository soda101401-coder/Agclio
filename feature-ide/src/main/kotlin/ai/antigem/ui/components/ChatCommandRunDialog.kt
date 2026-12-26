package ai.antigem.ui.components


import ai.antigem.theme.AppColors
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.ide.IdeExecutionRequest
import ai.antigem.ui.ide.IdeExecutionRunnerSheet

/**
 * Runs a chat bash command in a fresh interactive terminal over the chat. The user first sees (and can edit) the command;
 * Enter runs it. Closing the terminal destroys its session and everything still running in it.
 */
@Composable
fun ChatCommandRunDialog(command: String, onDismiss: () -> Unit) {
    var request by remember { mutableStateOf<IdeExecutionRequest?>(null) }
    val running = request

    if (running != null) {
        ai.antigem.theme.DarkWorkspaceTheme {
            DsFullScreenDialog(
                onDismissRequest = onDismiss,
                systemBarSurfaceColor = AppColors.current.editorBg
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(AppColors.current.editorBg)
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                        .imePadding()
                ) {
                    IdeExecutionRunnerSheet(request = running, onClose = onDismiss)
                }
            }
        }
    } else {
        CommandConfirmDialog(
            initial = command,
            onCancel = onDismiss,
            onRun = { cmd -> request = IdeExecutionRequest(profileName = "Chat command", command = cmd) },
        )
    }
}

@Composable
private fun CommandConfirmDialog(initial: String, onCancel: () -> Unit, onRun: (String) -> Unit) {
    var value by remember { mutableStateOf(TextFieldValue(initial, selection = TextRange(initial.length))) }
    val focusRequester = remember { FocusRequester() }
    val canRun = value.text.isNotBlank()
    // Enter runs one-line commands; multi-line scripts use Enter for a new line and Shift+Enter to run.
    val singleLine = !initial.contains('\n')
    val run = { if (canRun) onRun(value.text.trim()) }

    DsConfirmDialog(
        title = stringResource(R.string.chat_command_run_dialog_run_in_terminal),
        message = stringResource(R.string.chat_command_run_dialog_opens_a_new_terminal_session_edit_the),
        confirmLabel = stringResource(R.string.agy_cloud_ui_run),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = canRun,
        onConfirm = run,
        onDismiss = onCancel,
    ) {
        LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }
        DsInsetBlock(modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth()
                    .background(AppColors.current.terminalBg)
                    .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
            ) {
                Text("$ ", fontFamily = FontFamily.Monospace, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AppColors.current.terminalFg)
                // ui-native: monospace terminal command input with a '$' prompt, selection and shell-specific keyboard handling.
                androidx.compose.foundation.text.BasicTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = singleLine,
                    maxLines = if (singleLine) 1 else 12,
                    textStyle = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = AppColors.current.editorText,
                    ),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(AppColors.current.terminalFg),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        imeAction = if (singleLine) ImeAction.Go else ImeAction.Default,
                    ),
                    keyboardActions = KeyboardActions(onGo = { run() }),
                    modifier = Modifier.weight(1f)
                        .focusRequester(focusRequester)
                        .onPreviewKeyEvent { event ->
                            val enter = event.key == Key.Enter || event.key == Key.NumPadEnter
                            if (enter && event.type == KeyEventType.KeyDown && (singleLine || event.isShiftPressed)) {
                                run()
                                true
                            } else false
                        },
                )
            }
        }
        Text(
            text = stringResource(
                if (singleLine) R.string.chat_command_run_dialog_press_enter_to_run_closing_the_terminal
                else R.string.chat_command_run_dialog_shift_enter_or_run_to_start_closing,
            ),
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
