package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import ai.antigem.ui.designsystem.DsModalDialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.ide.IdeExecutionRequest
import ai.antigem.ui.ide.IdeExecutionRunnerSheet
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsMorphingContent

/**
 * Runs a chat bash command in a fresh interactive terminal over the chat. The user first sees (and can edit) the command;
 * Enter runs it. Closing the terminal destroys its session and everything still running in it.
 */
@Composable
fun ChatCommandRunDialog(command: String, onDismiss: () -> Unit) {
    var request by remember { mutableStateOf<IdeExecutionRequest?>(null) }
    val running = request

    DsModalDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = running == null,
            usePlatformDefaultWidth = false
        )
    ) {
        DsMorphingContent(
            targetState = running != null,
            direction = { from, to -> if (to && !from) 1 else -1 },
            contentAlignment = Alignment.Center,
            label = "chat_command_run_dialog"
        ) { isRunning ->
            val activeRequest = running
            if (isRunning && activeRequest != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = ai.antigem.theme.AppColors.current.editorBg,
                    border = BorderStroke(1.dp, ai.antigem.theme.AppColors.current.editorBorder),
                    modifier = Modifier
                        .fillMaxWidth(0.97f)
                        .fillMaxHeight(0.92f)
                        .clip(RoundedCornerShape(16.dp))
                ) {
                    IdeExecutionRunnerSheet(request = activeRequest, onClose = onDismiss)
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

    ai.antigem.ui.designsystem.DsCard(
        modifier = Modifier.fillMaxWidth(0.94f),
        cornerRadius = ai.antigem.theme.AgclioDesign.radii.sheet
    ) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(ai.antigem.theme.AgclioDesign.spacing.md)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(34.dp).clip(RoundedCornerShape(ai.antigem.theme.AgclioDesign.radii.sm)).background(AppColors.current.primary.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(DsRoundedIcons.Terminal, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(19.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(stringResource(R.string.chat_command_run_dialog_run_in_terminal), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(stringResource(R.string.chat_command_run_dialog_opens_a_new_terminal_session_edit_the), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            Surface(
                shape = RoundedCornerShape(ai.antigem.theme.AgclioDesign.radii.sm),
                color = ai.antigem.theme.AppColors.current.terminalBg,
                border = BorderStroke(1.dp, AppColors.current.primary.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Text("$ ", fontFamily = FontFamily.Monospace, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AppColors.current.terminalFg)
                    // ui-native: monospace terminal command input with inline '$ ' prompt prefix
                    androidx.compose.foundation.text.BasicTextField(
                        value = value,
                        onValueChange = { value = it },
                        singleLine = singleLine,
                        maxLines = if (singleLine) 1 else 12,
                        textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp, color = ai.antigem.theme.AppColors.current.editorText),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(AppColors.current.terminalFg),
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
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = stringResource(R.string.agy_cloud_ui_run),
                onSecondary = onCancel,
                onPrimary = run,
                primaryEnabled = canRun
            )
        }
    }
}
