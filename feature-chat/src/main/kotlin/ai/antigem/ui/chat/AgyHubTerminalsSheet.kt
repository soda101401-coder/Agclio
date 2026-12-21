package ai.antigem.ui.chat

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.services.AgyHubTerminals
import ai.antigem.ui.designsystem.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgyHubTerminalsSheet(conversationId: String, onDismiss: () -> Unit) {
    val endpoint = AuthPreferences.currentHubUrl
    val owner by LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
    key(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision) {
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        var snapshot by remember { mutableStateOf<AgyHubTerminals.Snapshot?>(null) }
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
        DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
            DsSpacedColumn(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp), verticalSpacing = 12.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.agy_native_terminals_title), style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f).semantics { heading() })
                    DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh), enabled = !busy,
                        onClick = { operation { reload() } })
                }
                Text(stringResource(R.string.agy_native_terminal_scope),
                    style = AgclioDesign.typography.rowSubtitle)
                if (busy) DsLoadingRow(label = stringResource(R.string.agy_native_terminal_waiting))
                notice?.let { DsHintBanner(text = it, tone = noticeTone) }
                if (!busy && snapshot?.terminals?.isEmpty() == true) {
                    DsEmptyState(icon = DsRoundedIcons.Terminal, title = stringResource(R.string.agy_native_terminals_empty), kind = DsEmptyStateKind.INLINE)
                }
                snapshot?.let { state ->
                    if (state.omitted > 0) DsHintBanner(text = stringResource(R.string.agy_native_terminal_omitted, state.omitted), tone = DsStatusTone.WARNING)
                    state.terminals.forEach { terminal ->
                        val validIdentity = terminal.pid != null && terminal.createdAt != null
                        var expanded by remember(terminal.pid, terminal.createdAt, terminal.title) { mutableStateOf(false) }
                        ai.antigem.ui.components.AgentExecutionGroup(
                            title = terminal.title.ifBlank { context.getString(R.string.agy_native_terminal_fallback) },
                            summary = if (validIdentity) "PID ${terminal.pid}" else stringResource(R.string.agy_native_terminal_identity_missing),
                            expanded = expanded, onToggle = { expanded = !expanded }, compact = true,
                            headerContentColor = if (!validIdentity) MaterialTheme.colorScheme.onSurfaceVariant else null,
                            leading = { androidx.compose.material3.Icon(DsRoundedIcons.Terminal, null) }
                        ) {
                            SelectionContainer { Text(terminal.cwd, style = AgclioDesign.typography.rowSubtitle) }
                            Text(terminal.pid?.let { "PID: $it" } ?: stringResource(R.string.agy_native_terminal_pid_missing), style = AgclioDesign.typography.rowSubtitle)
                            DsDangerRow(
                                label = stringResource(R.string.agy_native_terminal_close), detail = stringResource(R.string.choice_questionnaire_card_request_title),
                                enabled = !busy && validIdentity, onClick = { selected = terminal }
                            )
                            if (!validIdentity) {
                                DsSectionFooter(text = stringResource(R.string.agy_native_terminal_cannot_close))
                            }
                        }
                    }
                }
            }
        }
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
                            noticeTone = if (result.stillListed) DsStatusTone.WARNING else DsStatusTone.SUCCESS
                            notice = if (result.stillListed) context.getString(R.string.agy_native_terminal_still_listed)
                                else context.getString(R.string.agy_native_terminal_no_longer_listed)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) {
                            // Close may already have committed. Refresh, never retry automatically.
                            reload()
                            noticeTone = DsStatusTone.WARNING
                            notice = context.getString(R.string.agy_native_terminal_close_unconfirmed)
                        }
                    }
                })
        }
    }
}
