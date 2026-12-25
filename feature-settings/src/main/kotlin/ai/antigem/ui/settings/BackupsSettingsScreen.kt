@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.RustPublicServices.ArchiveOperation
import ai.antigem.data.local.AppStoragePermissionManager
import ai.antigem.data.local.LocalServerManager
import ai.antigem.theme.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsPasswordFormFieldRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSpacedColumn
import ai.antigem.ui.designsystem.DsStatusTone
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

// ==========================================
// SUB-SCREEN: BACKUPS & RESTORE
// ==========================================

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
    val scope = rememberCoroutineScope()
    val systemConnectionState by ai.antigem.data.remote.AgyBridgeService.instance.systemConnectionState.collectAsStateWithLifecycle()
    val isAnyServerRunning = systemConnectionState !is ai.antigem.data.remote.SystemConnectionState.Offline

    var activeScriptExecution by remember { mutableStateOf<ScriptExecutionInfo?>(null) }
    var showServerRunningAlert by remember { mutableStateOf<String?>(null) }
    var showStopServerDialog by remember { mutableStateOf(false) }

    var expandBackupChats by remember { mutableStateOf(false) }
    var backupChatsPassword by remember { mutableStateOf("") }

    var expandRestoreChats by remember { mutableStateOf(false) }
    var restoreFilePath by remember { mutableStateOf("") }
    var restorePassword by remember { mutableStateOf("") }

    var showProjectsBackupRestoreDialog by remember { mutableStateOf(false) }

    LaunchedEffect(isAnyServerRunning) {
        if (isAnyServerRunning) {
            expandBackupChats = false
            expandRestoreChats = false
        }
    }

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
                    if (expandRestoreChats) restoreFilePath = path
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.e("BackupsSubScreen", "Failed copying selected backup file", failure)
                    if (expandRestoreChats) {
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

        DsSettingsGroup(2, containerColor = cardBg) { index ->
            when (index) {
                0 -> {
                    val backupPasswordSummary = if (backupChatsPassword.isNotBlank()) "••••••" else null
                    Column(modifier = Modifier.fillMaxWidth()) {
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_ui_backup_chats_title),
                            trailingText = backupPasswordSummary,
                            icon = DsRoundedIcons.Chat,
                            expanded = expandBackupChats,
                            onClick = {
                                if (isAnyServerRunning) {
                                    showServerRunningAlert = context.getString(R.string.settings_backup_chats_action)
                                } else {
                                    expandBackupChats = !expandBackupChats
                                    if (expandBackupChats) expandRestoreChats = false
                                }
                            }
                        )
                        DsExpandableContent(expanded = expandBackupChats && !isAnyServerRunning) {
                            DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg))
                            DsSpacedColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        start = AgclioDesign.spacing.lg,
                                        end = AgclioDesign.spacing.lg,
                                        top = AgclioDesign.spacing.md,
                                        bottom = AgclioDesign.spacing.lg
                                    ),
                                verticalSpacing = AgclioDesign.spacing.md
                            ) {
                                Text(
                                    text = stringResource(R.string.agclio_ui_backup_agy_summary),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                BackupNote(stringResource(R.string.agclio_ui_backup_credential_warning))
                                DsFormGroup {
                                    DsPasswordFormFieldRow(
                                        label = stringResource(R.string.settings_dialog_encryption_password_optional),
                                        value = backupChatsPassword,
                                        onValueChange = { backupChatsPassword = it },
                                        showDescription = stringResource(R.string.settings_dialog_encryption_password_optional),
                                        hideDescription = stringResource(R.string.settings_dialog_encryption_password_optional),
                                        showDivider = false,
                                        imeAction = ImeAction.Done
                                    )
                                }
                                DsActionPair(
                                    secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                                    primaryLabel = stringResource(R.string.settings_dialog_start_backup),
                                    onSecondary = {
                                        expandBackupChats = false
                                        backupChatsPassword = ""
                                    },
                                    onPrimary = {
                                        val pass = backupChatsPassword.trim()
                                        expandBackupChats = false
                                        backupChatsPassword = ""
                                        requestStoragePermission {
                                            activeScriptExecution = ScriptExecutionInfo(
                                                title = context.getString(R.string.settings_agy_backup_script),
                                                operation = ArchiveOperation.BACKUP_CHATS,
                                                args = if (pass.isNotEmpty()) listOf("", pass) else emptyList()
                                            )
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
                1 -> {
                    val restorePathSummary = restoreFilePath.trim()
                        .takeIf { it.isNotEmpty() }
                        ?.substringAfterLast('/')
                    Column(modifier = Modifier.fillMaxWidth()) {
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_ui_backup_restore_chats_title),
                            subtitle = restorePathSummary,
                            icon = DsRoundedIcons.BackupRestore,
                            expanded = expandRestoreChats,
                            onClick = {
                                if (isAnyServerRunning) {
                                    showServerRunningAlert = context.getString(R.string.settings_restore_chats_action)
                                } else {
                                    expandRestoreChats = !expandRestoreChats
                                    if (expandRestoreChats) expandBackupChats = false
                                }
                            }
                        )
                        DsExpandableContent(expanded = expandRestoreChats && !isAnyServerRunning) {
                            DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg))
                            DsSpacedColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        start = AgclioDesign.spacing.lg,
                                        end = AgclioDesign.spacing.lg,
                                        top = AgclioDesign.spacing.md,
                                        bottom = AgclioDesign.spacing.lg
                                    ),
                                verticalSpacing = AgclioDesign.spacing.md
                            ) {
                                Text(
                                    text = stringResource(R.string.agclio_ui_backup_restore_summary),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                DsFormGroup {
                                    DsFormFieldRow(
                                        label = stringResource(R.string.settings_dialog_backup_archive_path),
                                        value = restoreFilePath,
                                        onValueChange = { restoreFilePath = it },
                                        placeholder = "/sdcard/Download/backup.tar.gz",
                                        imeAction = ImeAction.Next,
                                        trailingIcon = {
                                            DsIconButton(
                                                icon = DsRoundedIcons.FolderOpen,
                                                label = stringResource(R.string.settings_dialog_choose_file),
                                                onClick = { filePickerLauncher.launch("*/*") }
                                            )
                                        }
                                    )
                                    DsPasswordFormFieldRow(
                                        label = stringResource(R.string.settings_dialog_archive_password_if_encrypted),
                                        value = restorePassword,
                                        onValueChange = { restorePassword = it },
                                        showDescription = stringResource(R.string.settings_dialog_archive_password_if_encrypted),
                                        hideDescription = stringResource(R.string.settings_dialog_archive_password_if_encrypted),
                                        showDivider = false,
                                        imeAction = ImeAction.Done
                                    )
                                }
                                DsActionPair(
                                    secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                                    primaryLabel = stringResource(R.string.settings_dialog_start_restore),
                                    onSecondary = {
                                        expandRestoreChats = false
                                        restoreFilePath = ""
                                        restorePassword = ""
                                    },
                                    onPrimary = {
                                        val path = restoreFilePath.trim()
                                        val pass = restorePassword.trim()
                                        expandRestoreChats = false
                                        restoreFilePath = ""
                                        restorePassword = ""
                                        activeScriptExecution = ScriptExecutionInfo(
                                            title = context.getString(R.string.settings_agy_restore_script),
                                            operation = ArchiveOperation.RESTORE_CHATS,
                                            args = if (pass.isNotEmpty()) listOf(path, pass) else listOf(path)
                                        )
                                    },
                                    primaryEnabled = restoreFilePath.isNotBlank(),
                                    destructive = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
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

/** Small neutral note row (lock icon + text) used for the "keep this file private" hint. */
@Composable
internal fun BackupNote(text: String) {
    DsHintBanner(text = text, icon = DsRoundedIcons.Lock, tone = DsStatusTone.WARNING, preserveIcon = true)
}
