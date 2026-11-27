package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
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

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = running == null,
            usePlatformDefaultWidth = false
        )
    ) {
        if (running != null) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = ai.antigem.theme.AppColors.editorBg,
                border = BorderStroke(1.dp, ai.antigem.theme.AppColors.editorBorder),
                modifier = Modifier
                    .fillMaxWidth(0.97f)
                    .fillMaxHeight(0.92f)
                    .imePadding()
                    .clip(RoundedCornerShape(16.dp))
            ) {
                IdeExecutionRunnerSheet(request = running, onClose = onDismiss)
            }
        } else {
            CommandConfirmCard(
                initial = command,
                onCancel = onDismiss,
                onRun = { cmd -> request = IdeExecutionRequest(profileName = "Chat command", command = cmd) }
            )
        }
    }
}

@Composable
private fun CommandConfirmCard(initial: String, onCancel: () -> Unit, onRun: (String) -> Unit) {
    var value by remember { mutableStateOf(TextFieldValue(initial, selection = TextRange(initial.length))) }
    val focusRequester = remember { FocusRequester() }
    val canRun = value.text.isNotBlank()
    // A one-line command runs on Enter; a multi-line one (heredocs, scripts) needs Enter for new lines, so Shift+Enter / the button run it
    val singleLine = !initial.contains('\n')
    val run = { if (canRun) onRun(value.text.trim()) }

    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = ai.antigem.theme.AppColors.editorBg,
        border = BorderStroke(1.dp, ai.antigem.theme.AppColors.editorBorder),
        shadowElevation = 16.dp,
        modifier = Modifier.fillMaxWidth(0.94f).imePadding()
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(AppColors.primary.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(DsRoundedIcons.Terminal, null, tint = AppColors.primary, modifier = Modifier.size(19.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(stringResource(R.string.chat_command_run_dialog_run_in_terminal), fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(stringResource(R.string.chat_command_run_dialog_opens_a_new_terminal_session_edit_the), fontSize = 12.sp, color = ai.antigem.theme.AppColors.editorMuted)
                }
            }

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = ai.antigem.theme.AppColors.terminalBg,
                border = BorderStroke(1.dp, AppColors.primary.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Text("$ ", fontFamily = FontFamily.Monospace, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AppColors.primary)
                    androidx.compose.foundation.text.BasicTextField(
                        value = value,
                        onValueChange = { value = it },
                        singleLine = singleLine,
                        maxLines = if (singleLine) 1 else 12,
                        textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp, color = ai.antigem.theme.AppColors.editorText),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(AppColors.primary),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            imeAction = if (singleLine) ImeAction.Go else ImeAction.Default
                        ),
                        keyboardActions = KeyboardActions(onGo = { run() }),
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(focusRequester)
                            .onPreviewKeyEvent { e ->
                                val enter = e.key == Key.Enter || e.key == Key.NumPadEnter
                                if (enter && e.type == KeyEventType.KeyDown && (singleLine || e.isShiftPressed)) { run(); true } else false
                            }
                    )
                }
            }

            Text(
                if (singleLine) stringResource(R.string.chat_command_run_dialog_press_enter_to_run_closing_the_terminal)
                else stringResource(R.string.chat_command_run_dialog_shift_enter_or_run_to_start_closing),
                fontSize = 11.sp,
                color = ai.antigem.theme.AppColors.editorMuted
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                DsButton(
                    text = stringResource(R.string.accounts_ui_cancel),
                    onClick = onCancel,
                    kind = DsButtonKind.TEXT,
                    contentColor = ai.antigem.theme.AppColors.editorMuted
                )
                DsButton(
                    text = stringResource(R.string.agy_cloud_ui_run),
                    onClick = run,
                    enabled = canRun,
                    leadingIcon = DsRoundedIcons.Play,
                    containerColor = AppColors.primary,
                    contentColor = Color.White
                )
            }
        }
    }
}
