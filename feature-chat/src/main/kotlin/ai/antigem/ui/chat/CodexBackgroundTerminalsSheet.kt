package ai.antigem.ui.chat

import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.theme.AgclioDesign
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CodexBackgroundTerminalsSheet(
    conversationId: String,
    onListTerminals: suspend (String) -> Result<List<CodexSessionFacade.NativeBackgroundTerminal>>,
    onTerminateTerminal: suspend (String, CodexSessionFacade.NativeBackgroundTerminal) -> Result<Boolean>,
    onCleanTerminals: suspend (String) -> Result<Unit>,
    onDismiss: () -> Unit,
) {
    key(conversationId) {
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        var terminals by remember { mutableStateOf<List<CodexSessionFacade.NativeBackgroundTerminal>?>(null) }
        var busy by remember { mutableStateOf(false) }
        var notice by remember { mutableStateOf<String?>(null) }
        var noticeTone by remember { mutableStateOf(DsStatusTone.DANGER) }
        var selected by remember { mutableStateOf<CodexSessionFacade.NativeBackgroundTerminal?>(null) }
        var confirmAll by remember { mutableStateOf(false) }
        suspend fun reload() {
            onListTerminals(conversationId).onSuccess { terminals = it }.onFailure {
                terminals = null
                notice = it.message ?: context.getString(R.string.codex_background_terminals_unavailable)
            }
        }
        fun operation(action: suspend () -> Unit) {
            if (busy) return
            busy = true
            scope.launch {
                try { notice = null; noticeTone = DsStatusTone.DANGER; action() } finally { busy = false }
            }
        }
        LaunchedEffect(conversationId) { operation { reload() } }
        DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.codex_background_terminal_list_title), style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f).semantics { heading() })
                    DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh), enabled = !busy, loading = busy,
                        onClick = { operation { reload() } })
                }
                Text(stringResource(R.string.codex_background_terminal_scope),
                    style = AgclioDesign.typography.rowSubtitle)
                notice?.let { DsHintBanner(text = it, tone = noticeTone) }
                if (!busy && terminals?.isEmpty() == true) DsEmptyState(icon = DsRoundedIcons.Terminal, title = stringResource(R.string.codex_background_terminals_empty), kind = DsEmptyStateKind.INLINE)
                terminals.orEmpty().forEach { terminal ->
                    var expanded by remember(terminal.processId) { mutableStateOf(false) }
                    ai.antigem.ui.components.AgentExecutionGroup(
                        title = terminal.command, summary = terminal.osPid?.let { "PID $it" },
                        expanded = expanded, onToggle = { expanded = !expanded }, compact = true,
                        leading = { androidx.compose.material3.Icon(DsRoundedIcons.Terminal, null) }
                    ) {
                        SelectionContainer { Text(terminal.command, style = AgclioDesign.typography.rowTitle) }
                        SelectionContainer { Text(terminal.cwd, style = AgclioDesign.typography.rowSubtitle) }
                        Text(listOfNotNull("Codex ID: ${terminal.processId}",
                            terminal.osPid?.let { "PID: $it" }, terminal.cpuPercent?.let { "CPU: $it%" },
                            terminal.rssKb?.let { "RSS: $it KB" }).joinToString(" · "),
                            style = AgclioDesign.typography.rowSubtitle)
                        DsDangerRow(
                            label = stringResource(R.string.codex_background_terminal_stop), detail = stringResource(R.string.choice_questionnaire_card_request_title),
                            enabled = !busy, onClick = { selected = terminal }
                        )
                    }
                }
                DsDangerRow(
                    label = stringResource(R.string.codex_background_terminal_clean_all), detail = stringResource(R.string.choice_questionnaire_card_request_title),
                    enabled = !busy && terminals?.isNotEmpty() == true,
                    onClick = { confirmAll = true }
                )
            }
        }
        selected?.let { terminal ->
            DsConfirmDialog(title = stringResource(R.string.codex_background_terminal_stop_title), message = terminal.command, confirmLabel = stringResource(R.string.codex_background_terminal_stop_confirm), dismissLabel = stringResource(R.string.native_terminal_cancel),
                destructive = true, confirmEnabled = !busy, onDismiss = { selected = null }, onConfirm = {
                    selected = null
                    operation {
                        onTerminateTerminal(conversationId, terminal).onSuccess { terminated ->
                            reload()
                            if (!terminated && notice == null) {
                                noticeTone = DsStatusTone.WARNING
                                notice = context.getString(R.string.codex_background_terminal_not_stopped)
                            }
                        }.onFailure { notice = it.message ?: context.getString(R.string.codex_background_terminal_stop_failed) }
                    }
                })
        }
        if (confirmAll) DsConfirmDialog(title = stringResource(R.string.codex_background_terminal_clean_title),
            message = stringResource(R.string.codex_background_terminal_clean_message),
            confirmLabel = stringResource(R.string.codex_background_terminal_clean_confirm), dismissLabel = stringResource(R.string.native_terminal_cancel), destructive = true, confirmEnabled = !busy,
            onDismiss = { confirmAll = false }, onConfirm = {
                confirmAll = false
                operation {
                    onCleanTerminals(conversationId).onSuccess { reload() }
                        .onFailure { notice = it.message ?: context.getString(R.string.codex_background_terminal_clean_failed) }
                }
            })
    }
}
