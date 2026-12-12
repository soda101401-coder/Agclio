package ai.antigem.ui.opencode

import androidx.compose.material3.MaterialTheme
import ai.antigem.core.resources.R
import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodePtyInfo
import ai.antigem.data.agent.opencode.OpenCodePtyManager
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.data.local.LocalPtySession
import ai.antigem.ui.components.LocalTerminalContent
import androidx.compose.foundation.background
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.rememberSettingsOperation
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Icon

/** Explicit inventory of one server/location. Never start a CLI just to open settings. */
@Composable
internal fun OpenCodeNativePtyPanel(client: OpenCodeBridgeClient) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var terminal by remember { mutableStateOf<LocalPtySession?>(null) }
    var directory by remember { mutableStateOf("") }
    var manager by remember { mutableStateOf<OpenCodePtyManager?>(null) }
    var entries by remember { mutableStateOf<List<OpenCodePtyInfo>?>(null) }
    val pageOperation = rememberSettingsOperation()
    val loading by pageOperation.busy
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
        pageOperation.launch(scope, onStart = { error = false }) {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                error = true
                manager = null
                entries = null
            }
        }
    }

    fun open(current: OpenCodePtyManager, item: OpenCodePtyInfo) {
        check(terminal == null)
        terminal = LocalPtySession(
            id = "opencode-" + current.generation + "-" + item.id,
            initialTitle = item.title, context = context,
            initialWorkingDir = item.cwd, showExitNotice = false,
            externalTransport = current.transport(item)
        )
    }

    SettingsContentCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.open_code_pty_title),
                style = AgclioDesign.typography.rowTitle, modifier = Modifier.weight(1f))
            DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh),
                enabled = !loading && (directory.isBlank() || directory.trim().startsWith("/")),
                loading = loading, onClick = { operation { load() } })
        }
        Text(stringResource(R.string.open_code_pty_boundary), style = AgclioDesign.typography.rowSubtitle)
        Spacer(Modifier.height(8.dp))
        DsTextField(value = directory, onValueChange = {
            if (!loading) {
                directory = it
                manager = null
                entries = null
                error = false
            }
        }, label = stringResource(R.string.open_code_pty_directory), singleLine = true,
            placeholder = "例如 /sdcard/Projects")
        manager?.let { current ->
            Text(current.directory, style = AgclioDesign.typography.rowSubtitle)
            DsButton(text = stringResource(R.string.open_code_pty_create), kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth(), enabled = !loading && terminal == null,
                onClick = { operation {
                    val created = current.create()
                    // Open the confirmed ID, not a guessed session from the list.
                    entries = current.list()
                    open(current, created)
                } })
        }
        if (error) DsHintBanner(text = failed, tone = DsStatusTone.WARNING)
        if (entries?.isEmpty() == true) Text(stringResource(R.string.open_code_pty_empty),
            style = AgclioDesign.typography.rowSubtitle)
        entries.orEmpty().forEach { item ->
            key(item.id) {
                DsHairlineDivider(Modifier.padding(vertical = 8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(item.title, style = AgclioDesign.typography.rowTitle)
                        Text(item.cwd, style = AgclioDesign.typography.rowSubtitle)
                        Text(listOfNotNull(
                            stringResource(if (item.running) R.string.runtime_host_running else R.string.runtime_local_execution_exited),
                            item.id, "PID " + item.pid, item.exitCode?.let { "exit=$it" }
                        ).joinToString(" · "), style = AgclioDesign.typography.rowSubtitle)
                    }
                    var ptyMenuOpen by remember(item.id) { mutableStateOf(false) }
                    Box {
                        DsIconButton(
                            icon = DsRoundedIcons.More,
                            label = "更多操作",
                            enabled = !loading && manager != null,
                            onClick = { ptyMenuOpen = true }
                        )
                        DsAnchoredPopup(
                            expanded = ptyMenuOpen,
                            onDismissRequest = { ptyMenuOpen = false },
                            fitContent = true
                        ) {
                            DsActionItem(
                                text = { Text(stringResource(R.string.open_code_pty_rename)) },
                                leadingIcon = { Icon(DsRoundedIcons.Edit, contentDescription = null) },
                                onClick = {
                                    ptyMenuOpen = false
                                    title = item.title
                                    renaming = item
                                }
                            )
                            DsActionItem(
                                text = { Text(stringResource(R.string.open_code_pty_remove), color = MaterialTheme.colorScheme.error) },
                                leadingIcon = { Icon(DsRoundedIcons.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                                onClick = {
                                    ptyMenuOpen = false
                                    selected = item
                                }
                            )
                        }
                    }
                }
                if (item.running) DsButton(text = stringResource(R.string.open_code_pty_open), kind = DsButtonKind.SECONDARY,
                    modifier = Modifier.fillMaxWidth(), enabled = !loading && manager != null && terminal == null,
                    onClick = {
                        val current = manager
                        if (current != null) operation { open(current, item) }
                    })
            }
        }
    }

    terminal?.let { session ->
        // LocalPtySession.close() cancels the attachment only. Explicit native
        // remove remains the sole destructive operation in the inventory.
        DisposableEffect(session) { onDispose { session.close() } }
        val detach: () -> Unit = {
            session.close()
            terminal = null
            val current = manager
            if (current != null) operation { entries = current.list() }
        }
        OpenCodeAttachedTerminal(session, detach)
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
                    label = stringResource(R.string.open_code_pty_rename), singleLine = true,
                        placeholder = "输入终端会话名称",
                        colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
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

@Composable
private fun OpenCodeAttachedTerminal(session: LocalPtySession, onDetach: () -> Unit) =
    ai.antigem.theme.DarkWorkspaceTheme {
        val status by session.hostStatus.collectAsState()
        val title by session.title.collectAsState()
        val exited by session.isExited.collectAsState()
        val exitCode by session.exitCode.collectAsState()
        // ui-native: full-screen PTY terminal modal window
        Dialog(onDismissRequest = onDetach, properties = DialogProperties(
            usePlatformDefaultWidth = false, decorFitsSystemWindows = false
        )) {
            Column(Modifier.fillMaxSize().background(AppColors.terminalBg)) {
                Column(Modifier.fillMaxWidth().background(AppColors.editorBg)
                    .statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(title, style = AgclioDesign.typography.rowTitle,
                            color = AppColors.editorText, modifier = Modifier.weight(1f))
                        DsButton(text = stringResource(R.string.open_code_pty_detach),
                            kind = DsButtonKind.TEXT, onClick = onDetach)
                    }
                    Text(listOfNotNull(
                        if (exited) stringResource(R.string.runtime_local_execution_exited) else null,
                        status, exitCode?.let { "exit=$it" }
                    ).joinToString(" · ").ifBlank { stringResource(R.string.open_code_pty_attached) },
                        style = AgclioDesign.typography.rowSubtitle, color = AppColors.editorText)
                }
                DsHairlineDivider()
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LocalTerminalContent(onClose = onDetach, customSession = session,
                        showFloatingPill = false, backgroundColor = AppColors.terminalBg,
                        showSessionHeader = false, focusScreenMode = null, showKeyboardOnOpen = true)
                }
            }
        }
    }
