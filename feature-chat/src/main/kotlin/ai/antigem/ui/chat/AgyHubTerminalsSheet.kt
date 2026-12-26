package ai.antigem.ui.chat

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.services.AgyHubTerminals
import ai.antigem.ui.designsystem.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AgyHubTerminalsSheet(conversationId: String, onDismiss: () -> Unit) {
    val endpoint = AuthPreferences.currentHubUrl
    val owner by LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
    key(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision) {
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        var snapshot by remember { mutableStateOf<AgyHubTerminals.Snapshot?>(null) }
        var detailTerminal by remember { mutableStateOf<AgyHubTerminals.Terminal?>(null) }
        var selected by remember { mutableStateOf<AgyHubTerminals.Terminal?>(null) }
        var busy by remember { mutableStateOf(false) }
        var notice by remember { mutableStateOf<String?>(null) }
        var noticeTone by remember { mutableStateOf(DsStatusTone.WARNING) }
        suspend fun reload() {
            snapshot = null
            try { snapshot = AgyHubTerminals.list(conversationId, endpoint).getOrThrow() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { noticeTone = DsStatusTone.WARNING; notice = context.getString(R.string.agy_native_terminals_unavailable) }
        }
        fun operation(action: suspend () -> Unit) {
            if (busy) return
            busy = true
            scope.launch {
                try { notice = null; action() }
                finally { busy = false }
            }
        }
        LaunchedEffect(Unit) { operation { reload() } }
        ChatNativeTerminalPanel(
            title = stringResource(R.string.agy_native_terminals_title),
            terminal = detailTerminal,
            terminalKey = { it.id },
            busy = busy,
            notice = notice,
            noticeTone = noticeTone,
            onShowList = { detailTerminal = null },
            onRefresh = { operation { reload() } },
            onDismiss = onDismiss,
            listContent = {
                if (busy) DsLoadingRow(label = stringResource(R.string.agy_native_terminal_waiting))
                snapshot?.let { state ->
                    if (state.omitted > 0) {
                        DsHintBanner(
                            text = stringResource(R.string.agy_native_terminal_omitted, state.omitted),
                            tone = DsStatusTone.WARNING,
                        )
                    }
                    if (!busy && state.terminals.isEmpty()) {
                        DsEmptyState(
                            icon = DsRoundedIcons.Terminal,
                            title = stringResource(R.string.agy_native_terminals_empty),
                            kind = DsEmptyStateKind.INLINE,
                        )
                    }
                    state.terminals.forEachIndexed { index, terminal ->
                        if (index > 0) DsInsetDivider()
                        DsSettingsRow(
                            title = terminal.title.ifBlank { stringResource(R.string.agy_native_terminal_fallback) },
                            subtitle = if (terminal.pid == null || terminal.createdAt == null) {
                                stringResource(R.string.agy_native_terminal_identity_missing)
                            } else null,
                            icon = DsRoundedIcons.Terminal,
                            showChevron = true,
                            enabled = !busy,
                            onClick = { detailTerminal = terminal },
                        )
                    }
                }
                DsSectionFooter(text = stringResource(R.string.agy_native_terminal_scope))
            },
            detailContent = { terminal ->
                val validIdentity = terminal.pid != null && terminal.createdAt != null
                SelectionContainer {
                    Text(
                        terminal.title.ifBlank { stringResource(R.string.agy_native_terminal_fallback) },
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
                DsSectionFooter(text = terminal.pid?.let { "PID: $it" }
                    ?: stringResource(R.string.agy_native_terminal_pid_missing))
                if (validIdentity) {
                    DsDangerRow(
                        label = stringResource(R.string.agy_native_terminal_close),
                        enabled = !busy,
                        standalone = false,
                        onClick = { selected = terminal },
                    )
                } else {
                    DsSectionFooter(text = stringResource(R.string.agy_native_terminal_cannot_close))
                }
            },
        )
        selected?.let { terminal ->
            DsConfirmDialog(title = stringResource(R.string.agy_native_terminal_close_title),
                message = stringResource(R.string.agy_native_terminal_close_message, terminal.title.ifBlank { context.getString(R.string.agy_native_terminal_fallback) }),
                confirmLabel = stringResource(R.string.native_terminal_close_confirm), dismissLabel = stringResource(R.string.native_terminal_cancel), destructive = true,
                confirmEnabled = !busy, onDismiss = { selected = null }, onConfirm = {
                    selected = null
                    val current = snapshot
                    if (current != null) operation {
                        try {
                            val result = AgyHubTerminals.close(current, terminal).getOrThrow()
                            snapshot = result.snapshot
                            if (terminal !in result.snapshot.terminals) detailTerminal = null
                            noticeTone = if (result.stillListed) DsStatusTone.WARNING else DsStatusTone.SUCCESS
                            notice = if (result.stillListed) context.getString(R.string.agy_native_terminal_still_listed)
                                else context.getString(R.string.agy_native_terminal_no_longer_listed)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) {
                            // Close may already have committed. Refresh, never retry automatically.
                            reload()
                            detailTerminal = null
                            noticeTone = DsStatusTone.WARNING
                            notice = context.getString(R.string.agy_native_terminal_close_unconfirmed)
                        }
                    }
                })
        }
    }
}
