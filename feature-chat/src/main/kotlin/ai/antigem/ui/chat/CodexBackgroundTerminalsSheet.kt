package ai.antigem.ui.chat

import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.theme.AgclioDesign
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch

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
        var detailTerminal by remember { mutableStateOf<CodexSessionFacade.NativeBackgroundTerminal?>(null) }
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
        ChatNativeTerminalPanel(
            title = stringResource(R.string.codex_background_terminal_list_title),
            terminal = detailTerminal,
            terminalKey = { it.processId },
            busy = busy,
            notice = notice,
            noticeTone = noticeTone,
            onShowList = { detailTerminal = null },
            onRefresh = { operation { reload() } },
            onDismiss = onDismiss,
            listContent = {
                if (!busy && terminals?.isEmpty() == true) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Terminal,
                        title = stringResource(R.string.codex_background_terminals_empty),
                        kind = DsEmptyStateKind.INLINE,
                    )
                }
                terminals.orEmpty().forEachIndexed { index, terminal ->
                    if (index > 0) DsInsetDivider()
                    DsSettingsRow(
                        title = terminal.command,
                        trailingText = terminal.osPid?.let { "PID $it" },
                        icon = DsRoundedIcons.Terminal,
                        showChevron = true,
                        enabled = !busy,
                        onClick = { detailTerminal = terminal },
                    )
                }
                if (terminals?.isNotEmpty() == true) {
                    DsInsetDivider()
                    DsDangerRow(
                        label = stringResource(R.string.codex_background_terminal_clean_all),
                        enabled = !busy,
                        standalone = false,
                        onClick = { confirmAll = true },
                    )
                }
                DsSectionFooter(text = stringResource(R.string.codex_background_terminal_scope))
            },
            detailContent = { terminal ->
                SelectionContainer {
                    Text(
                        terminal.command,
                        style = AgclioDesign.typography.rowTitle,
                        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
                    )
                }
                SelectionContainer {
                    Text(
                        terminal.cwd,
                        style = AgclioDesign.typography.rowSubtitle,
                        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
                    )
                }
                DsSectionFooter(text = listOfNotNull(
                    "Codex ID: ${terminal.processId}",
                    terminal.osPid?.let { "PID: $it" },
                    terminal.cpuPercent?.let { "CPU: $it%" },
                    terminal.rssKb?.let { "RSS: $it KB" },
                ).joinToString(" · "))
                DsDangerRow(
                    label = stringResource(R.string.codex_background_terminal_stop),
                    enabled = !busy,
                    standalone = false,
                    onClick = { selected = terminal },
                )
            },
        )
        selected?.let { terminal ->
            DsConfirmDialog(title = stringResource(R.string.codex_background_terminal_stop_title), message = terminal.command, confirmLabel = stringResource(R.string.codex_background_terminal_stop_confirm), dismissLabel = stringResource(R.string.native_terminal_cancel),
                destructive = true, confirmEnabled = !busy, onDismiss = { selected = null }, onConfirm = {
                    selected = null
                    operation {
                        onTerminateTerminal(conversationId, terminal).onSuccess { terminated ->
                            reload()
                            detailTerminal = null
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
