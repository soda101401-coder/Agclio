@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.annotation.StringRes
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelQuota
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ai.antigem.data.updater.AppUpdateManager
import ai.antigem.data.updater.AppUpdateInfo
import ai.antigem.ui.updater.AppUpdateDialog
import ai.antigem.data.local.LocalServerManager
import android.app.DownloadManager
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import android.util.Log
import ai.antigem.data.admin.AntiGemDeviceAdminReceiver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipFile
import org.json.JSONObject
import org.json.JSONArray
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.IdeApiClient


/**
 * Settings → Backups & Restore: self-contained slice backed directly by
 * [ai.antigem.data.agent.agy.AgyChatBackend] connection status and [LocalServerManager].
 */
@Composable
internal fun BackupsSettingsScreen(
    agyBackend: ai.antigem.data.agent.agy.AgyChatBackend,
    cardBg: Color,
    cardBorder: BorderStroke
) {
    val isServerOnline by agyBackend.isServerOnline.collectAsState()
    val isBridgeOnline by agyBackend.isBridgeOnline.collectAsState()

    BackupsSubScreen(
        isServerOnline = isServerOnline == true,
        isBridgeOnline = isBridgeOnline == true,
        cardBg = cardBg,
        cardBorder = cardBorder,
        onStopServer = { LocalServerManager.stopServer() }
    )
}

/**
 * "Delete all app data": a warning, the typed confirmation, a countdown, then Android wipes AntiGem's data (the app
 * closes). [show] opens it; [onShown] resets the caller's flag.
 */
@Composable
internal fun FactoryResetDialogs(show: Boolean, onShown: () -> Unit) {
    val context = LocalContext.current
    var showResetWarningDialog by remember { mutableStateOf(false) }
    var showResetPasswordDialog by remember { mutableStateOf(false) }
    var resetPasswordInput by remember { mutableStateOf("") }
    var showShutdownCountdownDialog by remember { mutableStateOf(false) }
    var countdownSeconds by remember { mutableIntStateOf(5) }
    LaunchedEffect(show) {
        if (show) {
            showResetWarningDialog = true
            onShown()
        }
    }

    if (showResetWarningDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.settings_dialog_delete_all_factory_reset_2),
            message = stringResource(R.string.settings_dialog_warning_this_will_perform_an_android_os),
            confirmLabel = stringResource(R.string.settings_dialog_yes_continue),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                showResetWarningDialog = false
                resetPasswordInput = ""
                showResetPasswordDialog = true
            },
            onDismiss = { showResetWarningDialog = false },
            destructive = true
        )
    }

    if (showResetPasswordDialog) {
        val isMatch = resetPasswordInput.trim() == "iknowwhatiamdoing"
        DsConfirmDialog(
            title = stringResource(R.string.settings_dialog_confirm_full_app_wipe),
            message = stringResource(R.string.settings_dialog_to_confirm_and_permanently_wipe_all_app),
            confirmLabel = stringResource(R.string.settings_dialog_delete_all_data),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                if (isMatch) {
                    showResetPasswordDialog = false
                    countdownSeconds = 5
                    showShutdownCountdownDialog = true
                }
            },
            onDismiss = { showResetPasswordDialog = false },
            destructive = true,
            confirmEnabled = isMatch
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(6.dp)
            ) {
                Text(
                    text = "iknowwhatiamdoing",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = AppColors.primary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            DsTextField(
                value = resetPasswordInput,
                onValueChange = { resetPasswordInput = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                isError = resetPasswordInput.isNotEmpty() && !isMatch
            )
        }
    }

    if (showShutdownCountdownDialog) {
        LaunchedEffect(Unit) {
            for (i in 5 downTo 1) {
                countdownSeconds = i
                delay(1000)
            }
            countdownSeconds = 0
            delay(300)
            LocalEnvironmentManager.clearAppDataAndReset(context)
        }

        Dialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)
        ) {
            Surface(
                shape = RoundedCornerShape(ai.antigem.theme.AntiGemDesign.radii.sheet),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 0.dp,
                border = BorderStroke(ai.antigem.theme.AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(0.92f)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "${countdownSeconds}s",
                            fontSize = 24.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.error,
                            fontFamily = FontFamily.Monospace
                        )
                    }

                    Text(
                        text = stringResource(R.string.settings_dialog_factory_reset_in_progress),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Text(
                        text = stringResource(R.string.settings_dialog_antigem_is_wiping_all_local_app_data, countdownSeconds.toString()),
                        fontSize = 13.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        lineHeight = 19.sp
                    )

                    CircularProgressIndicator(
                        modifier = Modifier.size(32.dp),
                        strokeWidth = 3.dp,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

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
private fun BackupsSubScreen(
    isServerOnline: Boolean,
    isBridgeOnline: Boolean,
    cardBg: Color,
    cardBorder: BorderStroke,
    onStopServer: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val systemConnectionState by ai.antigem.data.remote.AgyBridgeService.instance.systemConnectionState.collectAsState()
    val isAnyServerRunning = systemConnectionState !is ai.antigem.data.remote.SystemConnectionState.Offline

    var activeScriptExecution by remember { mutableStateOf<ScriptExecutionInfo?>(null) }
    var showServerRunningAlert by remember { mutableStateOf<String?>(null) }
    var showStopServerDialog by remember { mutableStateOf(false) }

    var showBackupChatsPasswordDialog by remember { mutableStateOf(false) }
    // Linux environment backup: asks whether SSH keys and sign-ins go in too (off unless the user ticks it)
    var showEnvBackupDialog by remember { mutableStateOf(false) }
    var envBackupIncludeSecrets by remember { mutableStateOf(false) }
    var backupChatsPassword by remember { mutableStateOf("") }

    var showRestoreChatsDialog by remember { mutableStateOf(false) }
    var restoreFilePath by remember { mutableStateOf("") }
    var restorePassword by remember { mutableStateOf("") }

    var showProjectsBackupRestoreDialog by remember { mutableStateOf(false) }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    val destFile = File(context.cacheDir, "restore_payload_${System.currentTimeMillis()}.zip")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        destFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    withContext(Dispatchers.Main) {
                        restoreFilePath = destFile.absolutePath
                    }
                } catch (e: Exception) {
                    Log.e("BackupsSubScreen", "Failed copying selected backup file", e)
                }
            }
        }
    }

    val requestStoragePermission = { onGranted: () -> Unit ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                        data = Uri.parse("package:${context.packageName}")
                    }
                    context.startActivity(intent)
                } catch (_: Exception) {
                    val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                    context.startActivity(intent)
                }
            } else {
                onGranted()
            }
        } else {
            val permission = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            if (permission != PackageManager.PERMISSION_GRANTED) {
                AppToastHelper.showToast(context.getString(R.string.settings_storage_needed))
            }
            onGranted()
        }
    }

    Column(
        modifier = Modifier.fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(horizontal = AntiGemDesign.spacing.screenHorizontal, vertical = AntiGemDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg)
    ) {
        DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow(
                title = stringResource(R.string.agclio_ui_backup_server),
                icon = DsRoundedIcons.Terminal,
                trailing = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)
                    ) {
                        Box(Modifier.size(8.dp).background(
                            if (isAnyServerRunning) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                            CircleShape
                        ))
                        Text(
                            stringResource(if (isAnyServerRunning) R.string.agclio_ui_backup_server_running
                                else R.string.agclio_ui_backup_server_stopped),
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                showChevron = isAnyServerRunning,
                onClick = if (isAnyServerRunning) ({ showStopServerDialog = true }) else null
            )
        }

        DsSettingsGroup(3, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.settings_dialog_back_up_environment),
                    icon = Icons.Outlined.Inventory2,
                    showChevron = true,
                    onClick = {
                        if (isAnyServerRunning) {
                            showServerRunningAlert = context.getString(R.string.settings_backup_rootfs_action)
                        } else {
                            envBackupIncludeSecrets = false
                            showEnvBackupDialog = true
                        }
                    }
                )
                1 -> DsSettingsRow(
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
                2 -> DsSettingsRow(
                    title = stringResource(R.string.agclio_ui_backup_restore_chats_title),
                    icon = Icons.Outlined.SettingsBackupRestore,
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
                icon = Icons.Outlined.Workspaces,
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
                onStopServer()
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
                onStopServer()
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

    if (showEnvBackupDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.settings_dialog_back_up_environment),
            message = stringResource(R.string.agclio_ui_backup_linux_summary),
            confirmLabel = stringResource(R.string.settings_dialog_start_backup),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                val includeSecrets = envBackupIncludeSecrets
                showEnvBackupDialog = false
                requestStoragePermission {
                    activeScriptExecution = ScriptExecutionInfo(
                        title = context.getString(R.string.settings_rootfs_backup_script),
                        scriptName = "backup_bootstrap",
                        args = if (includeSecrets) listOf("--include-secrets") else emptyList()
                    )
                }
            },
            onDismiss = { showEnvBackupDialog = false }
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
            ) {
                Text(
                    stringResource(R.string.agclio_ui_backup_include_secrets),
                    modifier = Modifier.weight(1f),
                    style = AntiGemDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface
                )
                DsSwitch(envBackupIncludeSecrets, { envBackupIncludeSecrets = it })
            }
            if (envBackupIncludeSecrets) {
                BackupNote(stringResource(R.string.review_ui_backup_secrets_warning))
            }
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
                modifier = Modifier.fillMaxWidth()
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
private fun BackupNote(text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = DsRoundedIcons.Lock,
            contentDescription = null,
            tint = ai.antigem.theme.AppColors.warning,
            modifier = Modifier.size(15.dp).padding(top = 1.dp)
        )
        Text(
            text = text,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
        )
    }
}

data class ProjectBackupManifestItem(
    val name: String,
    val originalPath: String,
    val backupSubpath: String
)

/** Path segment containment, not raw prefix matching (foo must not include foobar). */
internal fun backupPathIncludes(parent: String, path: String): Boolean =
    parent == path || path.startsWith("$parent/")

internal fun backupSelectionRoots(selected: Set<String>): Set<String> =
    selected.filterTo(mutableSetOf()) { key ->
        selected.none { other -> other != key && backupPathIncludes(other, key) }
    }

/** Unchecking a child clears covering ancestors, but keeps other selected branches. */
internal fun toggleBackupSelection(available: Set<String>, selected: Set<String>, key: String): Set<String> {
    if (key !in available) return selected
    return if (key in selected) {
        selected.filterTo(mutableSetOf()) { path ->
            !backupPathIncludes(key, path) && !backupPathIncludes(path, key)
        }
    } else {
        selected + available.filter { path -> backupPathIncludes(key, path) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProjectsBackupRestorePage(
    onDismiss: () -> Unit,
    onRequestStoragePermission: (() -> Unit) -> Unit,
    onExecuteScript: (ScriptExecutionInfo) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Backup, 1 = Restore
    // Projects list from IdeDaemonManager
    val allProjects by IdeDaemonManager.projects.collectAsState()
    var loadingProjects by remember { mutableStateOf(true) }
    val homeDir = remember { RuntimeEnvironments.appRuntime(context).homePath.trimEnd('/') }

    fun normalizeProjectPath(p: String, home: String): String {
        var clean = p.trim().removePrefix("file://").trim()
        if (clean.startsWith("~/")) {
            clean = home + clean.removePrefix("~")
        } else if (clean == "~") {
            clean = home
        }
        if (clean.startsWith("/data/user/0/")) {
            clean = "/data/data/" + clean.removePrefix("/data/user/0/")
        }
        clean = clean.replace(Regex("/+"), "/")
        return clean.trimEnd('/')
    }

    // Filter out root $HOME, root filesystem paths, and duplicates
    val validProjects = remember(allProjects, homeDir) {
        val normHome = normalizeProjectPath(homeDir, homeDir)
        allProjects.filter { proj ->
            val p = normalizeProjectPath(proj.path, normHome)
            p.isNotBlank() && p != normHome && p != "/" && p != "/data/data/${ai.antigem.data.preferences.AppBuildConfig.applicationId}/files" && p != "/data/data/${ai.antigem.data.preferences.AppBuildConfig.applicationId}"
        }.distinctBy { normalizeProjectPath(it.path, normHome) }
    }

    LaunchedEffect(Unit) {
        try {
            IdeDaemonManager.loadProjects()
        } finally {
            loadingProjects = false
        }
    }

    // --- Backup Tab State ---
    val normalizedHome = remember(homeDir) { normalizeProjectPath(homeDir, homeDir) }
    val projectKeys = remember(validProjects, normalizedHome) {
        validProjects.associate { it.path to normalizeProjectPath(it.path, normalizedHome) }
    }
    val availableKeys = remember(projectKeys) { projectKeys.values.toSet() }
    var selectedProjectKeys by remember { mutableStateOf(emptySet<String>()) }
    var hasAutoSelected by remember { mutableStateOf(false) }
    var backupMode by remember { mutableStateOf("git") } // "git" or "full"
    var searchQuery by remember { mutableStateOf("") }

    // Default to all projects once; retain normalized selection across refreshes.
    LaunchedEffect(availableKeys) {
        if (!hasAutoSelected && availableKeys.isNotEmpty()) {
            selectedProjectKeys = availableKeys
            hasAutoSelected = true
        } else if (hasAutoSelected) {
            selectedProjectKeys = availableKeys.filterTo(mutableSetOf()) { key ->
                selectedProjectKeys.any { parent -> backupPathIncludes(parent, key) }
            }
        }
    }

    val filteredProjects = remember(validProjects, searchQuery) {
        if (searchQuery.isBlank()) validProjects
        else validProjects.filter { it.name.contains(searchQuery, ignoreCase = true) || it.path.contains(searchQuery, ignoreCase = true) }
    }

    val selectedKeys = remember(selectedProjectKeys, availableKeys) {
        availableKeys.filterTo(mutableSetOf()) { key ->
            selectedProjectKeys.any { parent -> backupPathIncludes(parent, key) }
        }
    }
    val selectedCount = selectedKeys.size

    // Build nested tree list with path normalization
    val flattenedTree = remember(filteredProjects, homeDir) {
        val normHome = normalizeProjectPath(homeDir, homeDir)
        val normMap = filteredProjects.associateWith { normalizeProjectPath(it.path, normHome) }
        val sorted = filteredProjects.sortedBy { normMap[it]?.length ?: 0 }

        fun findParent(proj: ProjectItem): ProjectItem? {
            val childNorm = normMap[proj] ?: return null
            return sorted.filter { parent ->
                val parentNorm = normMap[parent] ?: ""
                parentNorm.isNotBlank() && parentNorm != childNorm && childNorm.startsWith("$parentNorm/")
            }.maxByOrNull { normMap[it]?.length ?: 0 }
        }

        val parentMap = mutableMapOf<String, ProjectItem?>()
        filteredProjects.forEach { proj ->
            parentMap[proj.path] = findParent(proj)
        }

        val result = mutableListOf<Triple<ProjectItem, Int, ProjectItem?>>() // item, level, parent
        fun addNodeAndChildren(proj: ProjectItem, level: Int) {
            result.add(Triple(proj, level, parentMap[proj.path]))
            val children = filteredProjects.filter { parentMap[it.path]?.path == proj.path }
            children.forEach { child ->
                addNodeAndChildren(child, level + 1)
            }
        }

        val roots = filteredProjects.filter { parentMap[it.path] == null }
        roots.forEach { root ->
            addNodeAndChildren(root, 0)
        }
        result
    }

    val effectiveBackupPaths = remember(selectedKeys, projectKeys) {
        val roots = backupSelectionRoots(selectedKeys)
        validProjects.filter { projectKeys[it.path] in roots }.map { it.path }
    }

    // --- Restore Tab State ---
    var restoreZipPath by remember { mutableStateOf("") }
    var conflictStrategy by remember { mutableStateOf("bak") } // "bak" or "overwrite"
    var customRestoreDir by remember { mutableStateOf("") }
    var useCustomRestoreDir by remember { mutableStateOf(false) }
    var manifestProjects by remember { mutableStateOf<List<ProjectBackupManifestItem>>(emptyList()) }
    var manifestBackupMode by remember { mutableStateOf<String?>(null) }
    var isInspectingArchive by remember { mutableStateOf(false) }
    var archiveError by remember { mutableStateOf<String?>(null) }

    val inspectArchive: (String) -> Unit = { path ->
        if (path.isBlank()) {
            manifestProjects = emptyList()
            manifestBackupMode = null
            archiveError = null
        } else {
            scope.launch(Dispatchers.IO) {
                isInspectingArchive = true
                archiveError = null
                try {
                    val file = File(path)
                    if (!file.exists()) {
                        withContext(Dispatchers.Main) {
                            archiveError = "找不到压缩包：$path"
                            manifestProjects = emptyList()
                            isInspectingArchive = false
                        }
                    } else {
                        val zip = ZipFile(file)
                        val entry = zip.getEntry("antigem_project_manifest.json")
                            ?: zip.getEntry(".antigem_project_manifest.json")
                        if (entry != null) {
                            val stream = zip.getInputStream(entry)
                            val content = stream.bufferedReader().use { it.readText() }
                            val json = JSONObject(content)
                            val projectsArr = json.optJSONArray("projects") ?: JSONArray()
                            val list = mutableListOf<ProjectBackupManifestItem>()
                            for (i in 0 until projectsArr.length()) {
                                val obj = projectsArr.getJSONObject(i)
                                list.add(
                                    ProjectBackupManifestItem(
                                        name = obj.optString("name", "Project"),
                                        originalPath = obj.optString("original_path", ""),
                                        backupSubpath = obj.optString("backup_subpath", "")
                                    )
                                )
                            }
                            val mode = json.optString("backup_mode", "git")
                            zip.close()
                            withContext(Dispatchers.Main) {
                                manifestProjects = list
                                manifestBackupMode = mode
                                isInspectingArchive = false
                            }
                        } else {
                            val entries = zip.entries().asSequence().map { it.name }.toList()
                            zip.close()
                            val roots = entries.map { it.substringBefore('/') }.filter { it.isNotBlank() && !it.startsWith("__") }.distinct()
                            val list = roots.map { ProjectBackupManifestItem(name = it, originalPath = "", backupSubpath = it) }
                            withContext(Dispatchers.Main) {
                                manifestProjects = list
                                manifestBackupMode = "raw"
                                isInspectingArchive = false
                            }
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        archiveError = "读取压缩包出错：${e.message}"
                        manifestProjects = emptyList()
                        isInspectingArchive = false
                    }
                }
            }
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    val destFile = File(context.cacheDir, "project_restore_payload_${System.currentTimeMillis()}.zip")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        destFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    withContext(Dispatchers.Main) {
                        restoreZipPath = destFile.absolutePath
                        inspectArchive(destFile.absolutePath)
                    }
                } catch (e: Exception) {
                    Log.e("ProjectsBackup", "Failed copying selected backup file", e)
                }
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = dsGroupedCanvasColor(),
            modifier = Modifier.fillMaxSize()
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                DsTopBar(
                    title = stringResource(R.string.agclio_ui_backup_projects),
                    navigationIcon = DsRoundedIcons.Back,
                    navigationDescription = stringResource(R.string.accounts_ui_close),
                    onNavigateBack = onDismiss
                )
                Column(
                    modifier = Modifier.fillMaxSize()
                        .padding(horizontal = AntiGemDesign.spacing.screenHorizontal, vertical = AntiGemDesign.spacing.md)
                ) {
                Text(
                    text = stringResource(R.string.agclio_ui_backup_projects_summary),
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = AntiGemDesign.spacing.md)
                )
                val backupTabs = listOf(
                    DsSegmentOption(0, stringResource(R.string.settings_backup_section)),
                    DsSegmentOption(1, stringResource(R.string.settings_restore_section))
                )
                ai.antigem.ui.designsystem.DsSlidingSelector(
                    options = backupTabs,
                    selected = selectedTab,
                    onSelect = { selectedTab = it },
                    equalWidth = true,
                    contentPadding = PaddingValues(4.dp),
                    itemSpacing = 4.dp,
                    itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 9.dp),
                    minItemHeight = 40.dp
                ) { option, _, contentColor ->
                    Text(
                        text = option.label,
                        style = AntiGemDesign.typography.rowTitle,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.lg))

                if (selectedTab == 0) {
                    // ==========================================
                    // TAB 0: BACKUP PROJECTS
                    // ==========================================
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        DsSettingsGroup(1) {
                            DsAnchoredChoiceRow(
                                title = stringResource(R.string.agclio_ui_backup_packaging),
                                options = listOf(
                                    DsSegmentOption("git", stringResource(R.string.agclio_ui_backup_clean)),
                                    DsSegmentOption("full", stringResource(R.string.agclio_ui_backup_full))
                                ),
                                selected = backupMode,
                                onSelect = { backupMode = it }
                            )
                        }

                        // Select All / Deselect Bar + Count
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.settings_dialog_select_projects, selectedCount.toString(), validProjects.size.toString()),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                DsButton(
                                    text = stringResource(R.string.select_all),
                                    onClick = {
                                        selectedProjectKeys = availableKeys
                                    },
                                    kind = DsButtonKind.TEXT,
                                    minHeight = 32.dp
                                )
                                DsButton(
                                    text = stringResource(R.string.settings_dialog_deselect_all),
                                    onClick = { selectedProjectKeys = emptySet() },
                                    kind = DsButtonKind.TEXT,
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    minHeight = 32.dp
                                )
                            }
                        }

                        // Project Items Tree List
                        if (validProjects.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                if (loadingProjects) {
                                    DsLoadingRow(stringResource(R.string.bridge_ui_checking))
                                } else {
                                    Text(
                                        text = stringResource(R.string.settings_dialog_no_open_projects_or_workspaces_detected_in),
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xxs)
                            ) {
                                items(flattenedTree, key = { projectKeys.getValue(it.first.path) }) { (proj, level, _) ->
                                    val key = projectKeys.getValue(proj.path)
                                    val isSelected = key in selectedKeys
                                    val toggleNode: () -> Unit = {
                                        selectedProjectKeys = toggleBackupSelection(availableKeys, selectedKeys, key)
                                    }
                                    val displayPath = if (key.startsWith("$normalizedHome/")) {
                                        "~/" + key.removePrefix("$normalizedHome/")
                                    } else proj.path

                                    Box(
                                        Modifier.fillMaxWidth()
                                            .clip(ai.antigem.ui.designsystem.dsGroupedRowShape(
                                                index = flattenedTree.indexOfFirst { it.first.path == proj.path },
                                                count = flattenedTree.size,
                                                outside = AntiGemDesign.radii.cardGroup,
                                                inside = AntiGemDesign.spacing.xs
                                            ))
                                            .background(ai.antigem.ui.designsystem.dsGroupedCardColor())
                                    ) {
                                        DsSettingsRow(
                                            title = proj.name,
                                            modifier = Modifier.padding(start = (level.coerceAtMost(4) * 14).dp),
                                            subtitle = displayPath,
                                            icon = DsRoundedIcons.Folder,
                                            trailing = {
                                                DsCheckbox(
                                                    checked = isSelected,
                                                    onCheckedChange = { toggleNode() }
                                                )
                                            },
                                            onClick = toggleNode
                                        )
                                    }
                                }
                            }
                        }

                        // Backup Action Button
                        DsButton(
                            text = if (effectiveBackupPaths.size == selectedCount) stringResource(R.string.settings_dialog_backup_selected_projects, selectedCount.toString())
                                   else stringResource(R.string.settings_dialog_backup_selected_projects_workspace_roots, selectedCount.toString(), effectiveBackupPaths.size.toString()),
                            onClick = {
                                if (effectiveBackupPaths.isEmpty()) {
                                    AppToastHelper.showToast(context.getString(R.string.settings_no_backup_projects))
                                    return@DsButton
                                }
                                onRequestStoragePermission {
                                    val targetsFile = File(context.cacheDir, "backup_targets_${System.currentTimeMillis()}.txt")
                                    targetsFile.writeText(effectiveBackupPaths.joinToString("\n"))
                                    onDismiss()
                                    onExecuteScript(
                                        ScriptExecutionInfo(
                                            title = context.getString(R.string.settings_projects_backup_script),
                                            scriptName = "backup_projects",
                                            args = listOf("", backupMode, "--paths-file", targetsFile.absolutePath)
                                        )
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            kind = DsButtonKind.PRIMARY,
                            enabled = selectedCount > 0,
                            leadingIcon = DsRoundedIcons.Archive
                        )
                    }
                } else {
                    // ==========================================
                    // TAB 1: RESTORE PROJECTS
                    // ==========================================
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // File Picker Input
                        DsTextField(
                            value = restoreZipPath,
                            onValueChange = {
                                restoreZipPath = it
                                inspectArchive(it.trim())
                            },
                            label = stringResource(R.string.settings_dialog_projects_archive_file_path),
                            singleLine = true,
                            trailingIcon = {
                                DsIconButton(
                                    icon = DsRoundedIcons.FolderOpen,
                                    label = stringResource(R.string.settings_dialog_choose_file),
                                    onClick = { filePickerLauncher.launch("*/*") }
                                )
                            },
                            modifier = Modifier.fillMaxWidth()
                        )

                        // Archive Inspection Summary
                        if (isInspectingArchive) {
                            DsLoadingRow(label = stringResource(R.string.settings_dialog_inspecting_archive_contents_manifest))
                        }

                        archiveError?.let { err ->
                            Text(text = err, color = ai.antigem.theme.AppColors.danger, fontSize = 11.5.sp)
                        }

                        if (manifestProjects.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = stringResource(R.string.settings_dialog_projects_in_archive, manifestProjects.size.toString()),
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        manifestBackupMode?.let { mode ->
                                            Text(stringResource(R.string.settings_dialog_mode, mode.toString()), fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }

                                    manifestProjects.forEach { item ->
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            modifier = Modifier.padding(vertical = 2.dp)
                                        ) {
                                            Icon(DsRoundedIcons.Folder, contentDescription = null, tint = AppColors.primary, modifier = Modifier.size(16.dp))
                                            Column {
                                                Text(item.name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                                if (item.originalPath.isNotBlank()) {
                                                    Text(
                                                        stringResource(R.string.settings_dialog_target, item.originalPath.toString()),
                                                        fontSize = 10.sp,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        DsSettingsGroup(2) { index ->
                            when (index) {
                                0 -> DsAnchoredChoiceRow(
                                    title = stringResource(R.string.agclio_ui_backup_conflict),
                                    options = listOf(
                                        DsSegmentOption("bak", stringResource(R.string.agclio_ui_backup_keep)),
                                        DsSegmentOption("overwrite", stringResource(R.string.agclio_ui_backup_overwrite))
                                    ),
                                    selected = conflictStrategy,
                                    onSelect = { conflictStrategy = it }
                                )
                                1 -> DsSettingsRow(
                                    title = stringResource(R.string.settings_dialog_restore_to_custom_parent_directory),
                                    trailing = { DsSwitch(useCustomRestoreDir, { useCustomRestoreDir = it }) }
                                )
                            }
                        }

                        if (conflictStrategy == "overwrite") {
                            BackupNote(stringResource(R.string.settings_dialog_overwrites_matching_files_directly_inside_target_direc))
                        }

                        if (useCustomRestoreDir) {
                            DsTextField(
                                value = customRestoreDir,
                                onValueChange = { customRestoreDir = it },
                                label = stringResource(R.string.settings_dialog_custom_restore_directory),
                                placeholder = "/data/data/${ai.antigem.data.preferences.AppBuildConfig.applicationId}/files/home/restored_projects",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        // Restore Action Button
                        DsButton(
                            text = stringResource(R.string.settings_dialog_start_restore_restore_projects),
                            onClick = {
                                val zipPath = restoreZipPath.trim()
                                if (zipPath.isBlank()) {
                                    AppToastHelper.showToast(context.getString(R.string.settings_choose_backup_zip))
                                    return@DsButton
                                }
                                onDismiss()
                                onExecuteScript(
                                    ScriptExecutionInfo(
                                        title = context.getString(R.string.settings_projects_restore_script),
                                        scriptName = "restore_projects",
                                        args = listOf(zipPath, conflictStrategy, if (useCustomRestoreDir) customRestoreDir.trim() else "")
                                    )
                                )
                                scope.launch(Dispatchers.IO) {
                                    delay(1500)
                                    IdeDaemonManager.loadProjects()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            kind = if (conflictStrategy == "overwrite") DsButtonKind.DANGER else DsButtonKind.PRIMARY,
                            enabled = restoreZipPath.isNotBlank(),
                            leadingIcon = Icons.Outlined.SettingsBackupRestore
                        )
                    }
                }
                }
            }
        }
    }
}

@Composable
private fun ScriptExecutionDialog(
    info: ScriptExecutionInfo,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logs = remember { mutableStateListOf<String>() }
    var isRunning by remember { mutableStateOf(true) }
    var exitCode by remember { mutableStateOf<Int?>(null) }
    var durationMs by remember { mutableStateOf(0L) }
    var executionJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    val activity = (context as? android.app.Activity) ?: ((context as? android.content.ContextWrapper)?.baseContext as? android.app.Activity)
    DisposableEffect(isRunning) {
        val window = activity?.window
        if (isRunning) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    LaunchedEffect(info) {
        executionJob?.cancel()
        executionJob = scope.launch {
            isRunning = true
            logs.clear()
            logs.add("⚡ Initializing ${info.scriptName}...")
            val result = RuntimeEnvironments.appRuntime(context).executeScriptLive(
                scriptName = info.scriptName,
                args = info.args
            ) { line ->
                val trimmed = line.trim()
                val isProgressBar = (trimmed.startsWith("[") || trimmed.contains("%")) && trimmed.contains("/")
                val prevIsProgressBar = logs.isNotEmpty() && logs.last().let { (it.trim().startsWith("[") || it.contains("%")) && it.contains("/") }
                if (isProgressBar && prevIsProgressBar) {
                    logs[logs.size - 1] = line
                } else {
                    logs.add(line)
                }
            }
            exitCode = result.exitCode
            durationMs = result.durationMs
            isRunning = false
        }
    }

    ExecutionStatusDialog(
        title = info.title,
        status = if (isRunning) stringResource(R.string.settings_dialog_executing_in_rootfs_environment)
            else if (exitCode == 0) stringResource(R.string.settings_dialog_completed_in_s_exit_0, ((durationMs / 1000.0)).toString())
            else stringResource(R.string.settings_dialog_finished_with_error_exit, exitCode.toString()),
        isRunning = isRunning,
        exitCode = exitCode,
        logs = logs,
        onDismiss = onDismiss,
        onStop = {
            executionJob?.cancel()
            isRunning = false
            exitCode = 130
            logs.add("🛑 Execution cancelled by user.")
        }
    )
}

@Composable
internal fun CommandExecutionDialog(
    title: String,
    command: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logs = remember { mutableStateListOf<String>() }
    var isRunning by remember { mutableStateOf(true) }
    var exitCode by remember { mutableStateOf<Int?>(null) }
    var durationMs by remember { mutableStateOf(0L) }
    var executionJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    val activity = (context as? android.app.Activity) ?: ((context as? android.content.ContextWrapper)?.baseContext as? android.app.Activity)
    DisposableEffect(isRunning) {
        val window = activity?.window
        if (isRunning) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    LaunchedEffect(command) {
        executionJob?.cancel()
        executionJob = scope.launch {
            isRunning = true
            logs.clear()
            logs.add("⚡ Running: $command...")
            val result = RuntimeEnvironments.appRuntime(context).executeCommandLive(
                command = command
            ) { line ->
                val trimmed = line.trim()
                val isProgressBar = (trimmed.startsWith("[") || trimmed.contains("%")) && trimmed.contains("/")
                val prevIsProgressBar = logs.isNotEmpty() && logs.last().let { (it.trim().startsWith("[") || it.contains("%")) && it.contains("/") }
                if (isProgressBar && prevIsProgressBar) {
                    logs[logs.size - 1] = line
                } else {
                    logs.add(line)
                }
            }
            exitCode = result.exitCode
            durationMs = result.durationMs
            isRunning = false
        }
    }

    ExecutionStatusDialog(
        title = title,
        status = if (isRunning) stringResource(R.string.settings_dialog_executing_in_terminal_environment)
            else if (exitCode == 0) stringResource(R.string.settings_dialog_completed_successfully_in_s, ((durationMs / 1000.0)).toString())
            else stringResource(R.string.settings_dialog_finished_with_exit_code, exitCode.toString()),
        isRunning = isRunning,
        exitCode = exitCode,
        logs = logs,
        onDismiss = onDismiss,
        onStop = {
            executionJob?.cancel()
            isRunning = false
            exitCode = 130
            logs.add("🛑 Execution cancelled by user.")
        }
    )
}

@Composable
private fun ExecutionStatusDialog(
    title: String,
    status: String,
    isRunning: Boolean,
    exitCode: Int?,
    logs: List<String>,
    onDismiss: () -> Unit,
    onStop: () -> Unit
) {
    var logsExpanded by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    LaunchedEffect(logsExpanded, logs.size, logs.lastOrNull()) {
        if (logsExpanded && logs.isNotEmpty()) {
            listState.scrollToItem(logs.lastIndex)
        }
    }

    Dialog(
        onDismissRequest = { if (!isRunning) onDismiss() },
        properties = DialogProperties(
            dismissOnBackPress = !isRunning,
            dismissOnClickOutside = !isRunning
        )
    ) {
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(AntiGemDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
            ) {
                Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center)
                Text(
                    status,
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = if (isRunning) MaterialTheme.colorScheme.onSurfaceVariant
                        else if (exitCode == 0) QuotaGreen else AppColors.danger,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
                if (isRunning) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = dsHighContrastFill()
                    )
                }
                DsSettingsRow(
                    title = stringResource(R.string.agclio_ui_backup_logs),
                    trailing = {
                        Icon(
                            if (logsExpanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    onClick = { logsExpanded = !logsExpanded }
                )
                if (logsExpanded) {
                    Surface(
                        shape = RoundedCornerShape(AntiGemDesign.radii.md),
                        color = AppColors.terminalBg,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp)
                                .padding(AntiGemDesign.spacing.sm)
                        ) {
                            items(logs) { line ->
                                val cleanLine = line.replace(Regex("\u001B\\[[;?0-9]*[a-zA-Z]"), "")
                                val lineColor = when {
                                    cleanLine.startsWith("❌") || cleanLine.contains("error", ignoreCase = true) ||
                                        cleanLine.contains("failed", ignoreCase = true) -> AppColors.danger
                                    cleanLine.startsWith("✅") || cleanLine.startsWith("🎉") ||
                                        cleanLine.contains("success", ignoreCase = true) || cleanLine.contains("✓") -> AppColors.success
                                    cleanLine.startsWith("⚠️") || cleanLine.contains("warning:", ignoreCase = true) -> AppColors.warning
                                    else -> AppColors.editorText
                                }
                                Text(
                                    text = cleanLine,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = lineColor,
                                    lineHeight = 15.sp
                                )
                            }
                        }
                    }
                }
                DsButton(
                    text = stringResource(if (isRunning) R.string.settings_dialog_stop_execution else R.string.browser_screen_done),
                    onClick = if (isRunning) onStop else onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                    kind = if (isRunning) DsButtonKind.DANGER else DsButtonKind.PRIMARY
                )
            }
        }
    }
}
