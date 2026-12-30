package com.agclio.ui.opencode

import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.ui.designsystem.dsPopupMenuTrigger
import androidx.compose.material3.MaterialTheme
import com.agclio.core.resources.R
import com.agclio.data.agent.opencode.OpenCodeBridgeClient
import com.agclio.data.agent.opencode.OpenCodePtyInfo
import com.agclio.data.agent.opencode.OpenCodePtyManager
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.data.local.LocalPtySession
import com.agclio.ui.components.LocalTerminalContent
import androidx.compose.foundation.background
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import com.agclio.ui.designsystem.*
import com.agclio.ui.settings.SettingsContentCard
import com.agclio.ui.settings.SettingsSection
import com.agclio.ui.settings.rememberSettingsOperation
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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

    SettingsSection(
        title = stringResource(R.string.open_code_pty_title),
        footer = stringResource(R.string.open_code_pty_boundary),
        action = {
            DsIconButton(
                icon = DsRoundedIcons.Refresh,
                label = stringResource(R.string.agent_sheet_ui_refresh),
                enabled = !loading && (directory.isBlank() || directory.trim().startsWith("/")),
                loading = loading,
                onClick = { operation { load() } }
            )
        }
    ) {
    SettingsContentCard {
        DsTextField(value = directory, onValueChange = {
            if (!loading) {
                directory = it
                manager = null
                entries = null
                error = false
            }
        }, label = stringResource(R.string.open_code_pty_directory), singleLine = true,
            placeholder = stringResource(R.string.open_code_pty_directory_example))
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
                        val popupTrigger = rememberDsPopupTriggerState()
                        DsIconButton(
                            icon = DsRoundedIcons.More,
                            label = stringResource(R.string.open_code_saved_rules_more),
                            enabled = !loading && manager != null,
                            onClick = { ptyMenuOpen = true },
                            modifier = Modifier.dsPopupMenuTrigger(expanded = ptyMenuOpen, trigger = popupTrigger, onOpen = { ptyMenuOpen = true }, enabled = !loading && manager != null),
                        )
                        DsAnchoredPopup(
                            expanded = ptyMenuOpen, trigger = popupTrigger,
                            onDismissRequest = { ptyMenuOpen = false },
                            fitContent = true
                        ) {
                            DsActionItem(
                                text = { Text(stringResource(R.string.open_code_pty_rename)) },
                                leadingIcon = { Icon(DsRoundedIcons.Edit, contentDescription = null) },
                                onClick = {
                                    ptyMenuOpen = false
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
        val resources = LocalResources.current
        DsInputDialog(
            title = stringResource(R.string.open_code_pty_rename),
            initialValue = item.title,
            confirmLabel = stringResource(R.string.open_code_pty_rename),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            label = stringResource(R.string.open_code_pty_rename),
            showFieldLabel = false,
            placeholder = stringResource(R.string.open_code_pty_name_hint),
            singleLine = true,
            validator = { nextTitle ->
                when {
                    loading || manager == null -> failed
                    nextTitle.isBlank() -> resources.getString(R.string.open_code_pty_name_blank)
                    nextTitle.length > 128 -> resources.getString(R.string.open_code_pty_name_too_long)
                    nextTitle.any(Char::isISOControl) -> resources.getString(R.string.open_code_pty_name_control_characters)
                    else -> null
                }
            },
            onDismiss = { renaming = null },
            onConfirm = { nextTitle ->
                val current = manager
                renaming = null
                if (current != null) operation {
                    current.rename(item, nextTitle)
                    entries = current.list()
                }
            }
        )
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
    com.agclio.theme.DarkWorkspaceTheme {
        val status by session.hostStatus.collectAsStateWithLifecycle()
        val title by session.title.collectAsStateWithLifecycle()
        val exited by session.isExited.collectAsStateWithLifecycle()
        val exitCode by session.exitCode.collectAsStateWithLifecycle()
        DsFullScreenDialog(
            onDismissRequest = onDetach,
            systemBarSurfaceColor = AppColors.current.editorBg
        ) {
            Column(Modifier.fillMaxSize().background(AppColors.current.terminalBg).imePadding()) {
                Column(Modifier.fillMaxWidth().background(AppColors.current.editorBg)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(title, style = AgclioDesign.typography.rowTitle,
                            color = AppColors.current.editorText, modifier = Modifier.weight(1f))
                        DsButton(text = stringResource(R.string.open_code_pty_detach),
                            kind = DsButtonKind.TEXT, onClick = onDetach)
                    }
                    Text(listOfNotNull(
                        if (exited) stringResource(R.string.runtime_local_execution_exited) else null,
                        status, exitCode?.let { "exit=$it" }
                    ).joinToString(" · ").ifBlank { stringResource(R.string.open_code_pty_attached) },
                        style = AgclioDesign.typography.rowSubtitle, color = AppColors.current.editorText)
                }
                DsHairlineDivider()
                Box(Modifier.weight(1f).fillMaxWidth()
                    .consumeWindowInsets(WindowInsets.displayCutout.only(WindowInsetsSides.Top))) {
                    LocalTerminalContent(onClose = onDetach, customSession = session,
                        showFloatingPill = false, backgroundColor = AppColors.current.terminalBg,
                        showSessionHeader = false, focusScreenMode = null, showKeyboardOnOpen = true)
                }
            }
        }
    }
