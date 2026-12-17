@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.core.resources.R
import ai.antigem.data.local.AppStoragePermissionManager
import ai.antigem.data.local.LocalServerManager
import ai.antigem.theme.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ==========================================
// SUB-SCREEN: BACKUPS & RESTORE
// ==========================================

data class ScriptExecutionInfo(
    val title: String,
    val scriptName: String,
    val args: List<String> = emptyList()
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackupsSettingsScreen(
    cardBg: Color,
    cardBorder: BorderStroke?
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val systemConnectionState by ai.antigem.data.remote.AgyBridgeService.instance.systemConnectionState.collectAsState()
    val isAnyServerRunning = systemConnectionState !is ai.antigem.data.remote.SystemConnectionState.Offline

    var activeScriptExecution by remember { mutableStateOf<ScriptExecutionInfo?>(null) }
    var showServerRunningAlert by remember { mutableStateOf<String?>(null) }
    var showStopServerDialog by remember { mutableStateOf(false) }

    var showBackupChatsPasswordDialog by remember { mutableStateOf(false) }
    var backupChatsPassword by remember { mutableStateOf("") }

    var showRestoreChatsDialog by remember { mutableStateOf(false) }
    var restoreFilePath by remember { mutableStateOf("") }
    var restorePassword by remember { mutableStateOf("") }

    var showProjectsBackupRestoreDialog by remember { mutableStateOf(false) }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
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
                    if (showRestoreChatsDialog) restoreFilePath = path
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.e("BackupsSubScreen", "Failed copying selected backup file", failure)
                    if (showRestoreChatsDialog) {
                        AppToastHelper.showToast(
                            context.getString(R.string.agclio_ui_backup_archive_read_failed),
                            ChatToastType.ERROR
                        )
                    }
                }
            }
        }
    }

    val requestStoragePermission = { onGranted: () -> Unit ->
        if (!AppStoragePermissionManager.hasStoragePermission(context)) {
            AppStoragePermissionManager.requestStoragePermission(context)
        } else {
            onGranted()
        }
    }

    Column(
        modifier = Modifier.fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(top = LocalPageHeaderHeight.current)
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg)
    ) {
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

        DsSettingsGroup(2, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.agclio_ui_backup_chats_title),
                    icon = DsRoundedIcons.Chat,
                    showChevron = true,
                    onClick = {
                        if (isAnyServerRunning) {
                            showServerRunningAlert = context.getString(R.string.settings_backup_chats_action)
                        } else {
                            showBackupChatsPasswordDialog = true
                        }
                    }
                )
                1 -> DsSettingsRow(
                    title = stringResource(R.string.agclio_ui_backup_restore_chats_title),
                    icon = DsRoundedIcons.BackupRestore,
                    showChevron = true,
                    onClick = {
                        if (isAnyServerRunning) {
                            showServerRunningAlert = context.getString(R.string.settings_restore_chats_action)
                        } else {
                            showRestoreChatsDialog = true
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
    }

    if (showStopServerDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.settings_dialog_stop_server),
            message = stringResource(R.string.agclio_ui_backup_stop_message),
            confirmLabel = stringResource(R.string.agclio_ui_backup_stop),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                showStopServerDialog = false
                LocalServerManager.stopServer()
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
                LocalServerManager.stopServer()
                showServerRunningAlert = null
                AppToastHelper.showToast(context.getString(R.string.settings_stop_and_rerun, actionName))
            },
            onDismiss = { showServerRunningAlert = null }
        )
    }

    // 2. Backup Chats Password Dialog
    if (showBackupChatsPasswordDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.agclio_ui_backup_chats_title),
            message = stringResource(R.string.agclio_ui_backup_agy_summary),
            confirmLabel = stringResource(R.string.settings_dialog_start_backup),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                val pass = backupChatsPassword.trim()
                showBackupChatsPasswordDialog = false
                backupChatsPassword = ""
                requestStoragePermission {
                    activeScriptExecution = ScriptExecutionInfo(
                        title = context.getString(R.string.settings_agy_backup_script),
                        scriptName = "backup_chats",
                        args = if (pass.isNotEmpty()) listOf("", pass) else emptyList()
                    )
                }
            },
            onDismiss = {
                showBackupChatsPasswordDialog = false
                backupChatsPassword = ""
            }
        ) {
            BackupNote(stringResource(R.string.agclio_ui_backup_credential_warning))
            DsPasswordField(
                value = backupChatsPassword,
                onValueChange = { backupChatsPassword = it },
                label = stringResource(R.string.settings_dialog_encryption_password_optional),
                showDescription = stringResource(R.string.settings_dialog_encryption_password_optional),
                hideDescription = stringResource(R.string.settings_dialog_encryption_password_optional),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    // 3. Restore Chats Dialog
    if (showRestoreChatsDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.agclio_ui_backup_restore_chats_title),
            message = stringResource(R.string.agclio_ui_backup_restore_summary),
            confirmLabel = stringResource(R.string.settings_dialog_start_restore),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                val path = restoreFilePath.trim()
                val pass = restorePassword.trim()
                showRestoreChatsDialog = false
                restoreFilePath = ""
                restorePassword = ""
                activeScriptExecution = ScriptExecutionInfo(
                    title = context.getString(R.string.settings_agy_restore_script),
                    scriptName = "restore_chats",
                    args = if (pass.isNotEmpty()) listOf(path, pass) else listOf(path)
                )
            },
            onDismiss = {
                showRestoreChatsDialog = false
                restoreFilePath = ""
                restorePassword = ""
            },
            destructive = true,
            confirmEnabled = restoreFilePath.isNotBlank()
        ) {
            DsTextField(
                value = restoreFilePath,
                onValueChange = { restoreFilePath = it },
                label = stringResource(R.string.settings_dialog_backup_archive_path),
                singleLine = true,
                trailingIcon = {
                    DsIconButton(
                        icon = DsRoundedIcons.FolderOpen,
                        label = stringResource(R.string.settings_dialog_choose_file),
                        onClick = { filePickerLauncher.launch("*/*") }
                    )
                },
                modifier = Modifier.fillMaxWidth(),
                placeholder = "/sdcard/Download/backup.tar.gz"
            )
            DsPasswordField(
                value = restorePassword,
                onValueChange = { restorePassword = it },
                label = stringResource(R.string.settings_dialog_archive_password_if_encrypted),
                showDescription = stringResource(R.string.settings_dialog_archive_password_if_encrypted),
                hideDescription = stringResource(R.string.settings_dialog_archive_password_if_encrypted),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    // 4. Live Script Execution Dialog
    activeScriptExecution?.let { executionInfo ->
        ScriptExecutionDialog(
            info = executionInfo,
            onDismiss = { activeScriptExecution = null }
        )
    }

    // 5. Projects Backup & Restore Dialog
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

/** Small neutral note row (lock icon + text) used for the "keep this file private" hint. */
@Composable
internal fun BackupNote(text: String) {
    DsHintBanner(text = text, icon = DsRoundedIcons.Lock, tone = DsStatusTone.WARNING, preserveIcon = true)
}
