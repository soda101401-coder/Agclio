@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.local.RustPublicServices.ArchiveOperation
import com.agclio.data.local.AppStoragePermissionManager
import com.agclio.data.local.LocalServerManager
import com.agclio.theme.*
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsPasswordFormFieldRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSettingsSubPage
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTopBarIconButton
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private enum class ChatArchiveForm { BACKUP, RESTORE }

data class ScriptExecutionInfo(
    val title: String,
    val operation: ArchiveOperation,
    val args: List<String> = emptyList()
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackupsSettingsScreen(
    cardBg: Color,
    cardBorder: BorderStroke?
) {
    val context = LocalContext.current
    val systemConnectionState by com.agclio.data.remote.AgyBridgeService.instance.systemConnectionState.collectAsStateWithLifecycle()
    val isAnyServerRunning = systemConnectionState !is com.agclio.data.remote.SystemConnectionState.Offline

    var activeScriptExecution by remember { mutableStateOf<ScriptExecutionInfo?>(null) }
    var showServerRunningAlert by remember { mutableStateOf<String?>(null) }
    var showStopServerDialog by remember { mutableStateOf(false) }

    var chatArchiveForm by remember { mutableStateOf<ChatArchiveForm?>(null) }
    var pendingChatsRestore by remember { mutableStateOf<ScriptExecutionInfo?>(null) }
    var showProjectsBackupRestoreDialog by remember { mutableStateOf(false) }

    LaunchedEffect(isAnyServerRunning) {
        if (isAnyServerRunning) {
            chatArchiveForm = null
            pendingChatsRestore = null
        }
    }

    val requestStoragePermission = { onGranted: () -> Unit ->
        if (!AppStoragePermissionManager.hasStoragePermission(context)) {
            AppStoragePermissionManager.requestStoragePermission(context)
        } else {
            onGranted()
        }
    }

    DsSettingsSubPage {
        DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow(
                title = stringResource(R.string.agclio_ui_backup_server),
                icon = DsRoundedIcons.Terminal,
                trailing = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                    ) {
                        Box(Modifier.size(8.dp).background(
                            if (isAnyServerRunning) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                            CircleShape
                        ))
                        Text(
                            stringResource(if (isAnyServerRunning) R.string.agclio_ui_backup_server_running
                                else R.string.agclio_ui_backup_server_stopped),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                showChevron = isAnyServerRunning,
                onClick = if (isAnyServerRunning) ({ showStopServerDialog = true }) else null
            )
        }

        SettingsSection(footer = stringResource(R.string.agclio_ui_backup_agy_summary)) {
            DsSettingsGroup(2, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
                val backup = index == 0
                DsSettingsRow(
                    title = stringResource(
                        if (backup) R.string.agclio_ui_backup_chats_title
                        else R.string.agclio_ui_backup_restore_chats_title
                    ),
                    icon = if (backup) DsRoundedIcons.Chat else DsRoundedIcons.BackupRestore,
                    showChevron = true,
                    onClick = {
                        if (isAnyServerRunning) {
                            showServerRunningAlert = context.getString(
                                if (backup) R.string.settings_backup_chats_action
                                else R.string.settings_restore_chats_action
                            )
                        } else {
                            chatArchiveForm = if (backup) ChatArchiveForm.BACKUP else ChatArchiveForm.RESTORE
                        }
                    }
                )
            }
        }

        DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow(
                title = stringResource(R.string.agclio_ui_backup_projects),
                icon = DsRoundedIcons.Workspace,
                showChevron = true,
                onClick = { showProjectsBackupRestoreDialog = true }
            )
        }

        RemoteBackupSettingsSection(cardBg = cardBg)
    }

    when (chatArchiveForm?.takeUnless { isAnyServerRunning }) {
        ChatArchiveForm.BACKUP -> {
            val passwordLabel = stringResource(R.string.settings_dialog_encryption_password_optional)
            DsInputDialog(
                title = stringResource(R.string.agclio_ui_backup_chats_title),
                label = passwordLabel,
                supportingText = stringResource(R.string.agclio_ui_backup_credential_warning),
                initialValue = "",
                secret = true,
                showPasswordDescription = stringResource(R.string.agclio_show_password),
                hidePasswordDescription = stringResource(R.string.agclio_hide_password),
                confirmLabel = stringResource(R.string.settings_dialog_start_backup),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                onDismiss = { chatArchiveForm = null },
                onConfirm = { password ->
                    val pass = password.trim()
                    chatArchiveForm = null
                    if (!isAnyServerRunning) requestStoragePermission {
                        activeScriptExecution = ScriptExecutionInfo(
                            title = context.getString(R.string.settings_agy_backup_script),
                            operation = ArchiveOperation.BACKUP_CHATS,
                            args = if (pass.isNotEmpty()) listOf("", pass) else emptyList()
                        )
                    }
                }
            )
        }
        ChatArchiveForm.RESTORE -> RestoreChatsSheet(
            onDismiss = { chatArchiveForm = null },
            onReview = { path, pass ->
                chatArchiveForm = null
                if (!isAnyServerRunning) {
                    pendingChatsRestore = ScriptExecutionInfo(
                        title = context.getString(R.string.settings_agy_restore_script),
                        operation = ArchiveOperation.RESTORE_CHATS,
                        args = if (pass.isNotEmpty()) listOf(path, pass) else listOf(path)
                    )
                }
            }
        )
        null -> Unit
    }

    pendingChatsRestore?.let { info ->
        if (!isAnyServerRunning) {
            DsConfirmDialog(
                title = stringResource(R.string.agclio_ui_backup_restore_chats_title),
                message = stringResource(R.string.agclio_ui_backup_restore_summary),
                confirmLabel = stringResource(R.string.settings_dialog_start_restore),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                destructive = true,
                onConfirm = {
                    pendingChatsRestore = null
                    if (!isAnyServerRunning) activeScriptExecution = info
                },
                onDismiss = { pendingChatsRestore = null }
            )
        }
    }

    if (showStopServerDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.settings_dialog_stop_server),
            message = stringResource(R.string.agclio_ui_backup_stop_message),
            confirmLabel = stringResource(R.string.agclio_ui_backup_stop),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                showStopServerDialog = false
                LocalServerManager.stopRustHost()
            },
            onDismiss = { showStopServerDialog = false }
        )
    }

    // 1. Server Running Alert Dialog
    showServerRunningAlert?.let { actionName ->
        DsConfirmDialog(
            title = stringResource(R.string.settings_dialog_stop_the_server_first),
            message = stringResource(R.string.settings_dialog_the_agy_ide_bridge_and_hub_server, actionName.toString()),
            confirmLabel = stringResource(R.string.settings_dialog_stop_server),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                LocalServerManager.stopRustHost()
                showServerRunningAlert = null
                AppToastHelper.showToast(context.getString(R.string.settings_stop_and_rerun, actionName))
            },
            onDismiss = { showServerRunningAlert = null }
        )
    }

    // 2. Live Script Execution Dialog
    activeScriptExecution?.let { executionInfo ->
        ScriptExecutionDialog(
            info = executionInfo,
            onDismiss = { activeScriptExecution = null }
        )
    }

    // 3. Projects Backup & Restore Dialog
    if (showProjectsBackupRestoreDialog) {
        ProjectsBackupRestorePage(
            onDismiss = { showProjectsBackupRestoreDialog = false },
            onRequestStoragePermission = requestStoragePermission,
            onExecuteScript = { executionInfo ->
                activeScriptExecution = executionInfo
            }
        )
    }
}

@Composable
private fun RestoreChatsSheet(
    onDismiss: () -> Unit,
    onReview: (path: String, password: String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var restoreFilePath by remember { mutableStateOf("") }
    var restorePassword by remember { mutableStateOf("") }
    var isCopyingArchive by remember { mutableStateOf(false) }
    var archiveReadFailed by remember { mutableStateOf(false) }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            isCopyingArchive = true
            archiveReadFailed = false
            scope.launch {
                try {
                    val path = withContext(Dispatchers.IO) {
                        val input = context.contentResolver.openInputStream(uri)
                            ?: throw IOException("No stream for the selected backup archive")
                        input.use {
                            val destFile = File(context.cacheDir, "restore_payload_${System.currentTimeMillis()}.zip")
                            destFile.outputStream().use { output -> input.copyTo(output) }
                            destFile.absolutePath
                        }
                    }
                    restoreFilePath = path
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.e("BackupsSubScreen", "Failed copying selected backup file", failure)
                    archiveReadFailed = true
                } finally {
                    isCopyingArchive = false
                }
            }
        }
    }

    SettingsSheet(
        title = stringResource(R.string.agclio_ui_backup_restore_chats_title),
        onDismiss = onDismiss,
        leading = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Close,
                contentDescription = stringResource(R.string.accounts_ui_cancel),
                onClick = onDismiss
            )
        },
        headerActions = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Check,
                contentDescription = stringResource(R.string.browser_screen_done),
                enabled = restoreFilePath.isNotBlank() && !isCopyingArchive && !archiveReadFailed,
                onClick = { onReview(restoreFilePath.trim(), restorePassword.trim()) }
            )
        }
    ) {
        if (archiveReadFailed) {
            DsHintBanner(
                text = stringResource(R.string.agclio_ui_backup_archive_read_failed),
                tone = DsStatusTone.DANGER
            )
        }
        if (isCopyingArchive) {
            DsLoadingRow(stringResource(R.string.linux_backup_importing))
        }
        DsFormFieldRow(
            label = stringResource(R.string.settings_dialog_backup_archive_path),
            value = restoreFilePath,
            onValueChange = {
                restoreFilePath = it
                archiveReadFailed = false
            },
            placeholder = "/sdcard/Download/backup.tar.gz",
            enabled = !isCopyingArchive,
            imeAction = ImeAction.Next,
            trailingIcon = {
                if (!isCopyingArchive) {
                    DsIconButton(
                        icon = DsRoundedIcons.FolderOpen,
                        label = stringResource(R.string.settings_dialog_choose_file),
                        onClick = { filePickerLauncher.launch("*/*") }
                    )
                }
            }
        )
        val passwordLabel = stringResource(R.string.settings_dialog_archive_password_if_encrypted)
        DsPasswordFormFieldRow(
            label = passwordLabel,
            value = restorePassword,
            onValueChange = { restorePassword = it },
            showDescription = stringResource(R.string.agclio_show_password),
            hideDescription = stringResource(R.string.agclio_hide_password),
            showDivider = false,
            imeAction = ImeAction.Done
        )
    }
}

/** Small neutral note row (lock icon + text) used for the "keep this file private" hint. */
@Composable
internal fun BackupNote(text: String) {
    DsHintBanner(text = text, icon = DsRoundedIcons.Lock, tone = DsStatusTone.WARNING, preserveIcon = true)
}
