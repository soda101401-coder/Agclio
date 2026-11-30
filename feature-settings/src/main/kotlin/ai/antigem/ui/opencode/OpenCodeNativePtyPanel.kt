package ai.antigem.ui.opencode

import ai.antigem.core.resources.R
import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodePtyInfo
import ai.antigem.data.agent.opencode.OpenCodePtyManager
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Explicit inventory of one server/location. Never start a CLI just to open settings. */
@Composable
internal fun OpenCodeNativePtyPanel(client: OpenCodeBridgeClient) {
    val scope = rememberCoroutineScope()
    var directory by remember { mutableStateOf("") }
    var manager by remember { mutableStateOf<OpenCodePtyManager?>(null) }
    var entries by remember { mutableStateOf<List<OpenCodePtyInfo>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<OpenCodePtyInfo?>(null) }
    var renaming by remember { mutableStateOf<OpenCodePtyInfo?>(null) }
    var title by remember { mutableStateOf("") }
    val failed = stringResource(R.string.open_code_pty_unconfirmed)

    suspend fun load() {
        val observed = client.nativePtyManager(directory.trim().ifBlank { null })
        val rows = observed.list()
        manager = observed
        entries = rows
    }

    fun operation(action: suspend () -> Unit) {
        if (loading) return
        loading = true
        error = false
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                error = true
                manager = null
                entries = null
            } finally { loading = false }
        }
    }

    SettingsContentCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.open_code_pty_title),
                style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
            DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh),
                enabled = !loading && (directory.isBlank() || directory.trim().startsWith("/")),
                loading = loading, onClick = { operation { load() } })
        }
        Text(stringResource(R.string.open_code_pty_boundary), style = AntiGemDesign.typography.rowSubtitle)
        Spacer(Modifier.height(8.dp))
        DsTextField(value = directory, onValueChange = {
            if (!loading) {
                directory = it
                manager = null
                entries = null
                error = false
            }
        }, label = stringResource(R.string.open_code_pty_directory), singleLine = true)
        manager?.let { current ->
            Text(current.directory, style = AntiGemDesign.typography.rowSubtitle)
        }
        if (error) DsHintBanner(text = failed, tone = DsStatusTone.WARNING)
        if (entries?.isEmpty() == true) Text(stringResource(R.string.open_code_pty_empty),
            style = AntiGemDesign.typography.rowSubtitle)
        entries.orEmpty().forEach { item ->
            key(item.id) {
                DsHairlineDivider(Modifier.padding(vertical = 8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(item.title, style = AntiGemDesign.typography.rowTitle)
                        Text(item.cwd, style = AntiGemDesign.typography.rowSubtitle)
                        Text(listOfNotNull(
                            stringResource(if (item.running) R.string.runtime_host_running else R.string.runtime_local_execution_exited),
                            item.id, "PID " + item.pid, item.exitCode?.let { "exit=$it" }
                        ).joinToString(" · "), style = AntiGemDesign.typography.rowSubtitle)
                    }
                    DsButton(text = stringResource(R.string.open_code_pty_rename), kind = DsButtonKind.OUTLINE,
                        enabled = !loading && manager != null, onClick = { title = item.title; renaming = item })
                }
                DsButton(text = stringResource(R.string.open_code_pty_remove), kind = DsButtonKind.OUTLINE,
                    modifier = Modifier.fillMaxWidth(), enabled = !loading && manager != null,
                    onClick = { selected = item })
            }
        }
    }

    renaming?.let { item ->
        DsConfirmDialog(title = stringResource(R.string.open_code_pty_rename),
            confirmLabel = stringResource(R.string.open_code_pty_rename),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = !loading && manager != null && title.isNotBlank() && title.length <= 128 &&
                title.none(Char::isISOControl),
            onDismiss = { renaming = null }, onConfirm = {
                val current = manager
                val nextTitle = title
                renaming = null
                if (current != null) operation {
                    current.rename(item, nextTitle)
                    entries = current.list()
                }
            }, content = {
                DsTextField(value = title, onValueChange = { title = it },
                    label = stringResource(R.string.open_code_pty_rename), singleLine = true)
            })
    }
    selected?.let { item ->
        DsConfirmDialog(title = stringResource(R.string.open_code_pty_remove),
            message = stringResource(R.string.open_code_pty_remove_hint) + "\n" + item.title,
            confirmLabel = stringResource(R.string.open_code_pty_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel), destructive = true,
            confirmEnabled = !loading && manager != null,
            onDismiss = { selected = null }, onConfirm = {
                val current = manager
                selected = null
                if (current != null) operation {
                    current.remove(item)
                    entries = current.list()
                }
            })
    }
}
