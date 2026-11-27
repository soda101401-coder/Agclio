package ai.antigem.ui.settings

import ai.antigem.ui.components.ChatToastType

import ai.antigem.ui.components.AppToastHelper

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AppBuildConfig
import ai.antigem.data.remote.BridgeInfo
import ai.antigem.data.updater.AppUpdateInfo
import ai.antigem.data.updater.AppUpdateManager
import ai.antigem.data.updater.UpdateCheckWorker
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.AppIconImage
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.updater.AppUpdateDialog
import android.app.DownloadManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val PROJECT_URL = "https://github.com/Soda14615/Agclio"
private const val UPSTREAM_URL = "https://github.com/santoshkurmi/antigem"

@Composable
internal fun AboutSubScreen(
    cardBg: Color,
    @Suppress("UNUSED_PARAMETER") cardBorder: BorderStroke
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var interval by remember { mutableStateOf(UpdateCheckWorker.intervalHours(context)) }
    var checking by remember { mutableStateOf(false) }
    var updateInfo by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var updateStatus by remember { mutableStateOf<String?>(null) }
    var updateError by remember { mutableStateOf<String?>(null) }
    var showBuild by remember { mutableStateOf(false) }
    var showLicense by remember { mutableStateOf(false) }
    var confirmClearBridgeLogs by remember { mutableStateOf(false) }
    var bridgeLogSummary by remember { mutableStateOf(ai.antigem.data.local.LocalEnvironmentManager.legacyBridgeLogSummary(context)) }
    val buildTitle = stringResource(R.string.agclio_about_build)
    val licenseTitle = stringResource(R.string.agclio_about_license)
    fun openUrl(url: String) {
        try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        catch (e: Exception) { AppToastHelper.showToast(context.getString(R.string.settings_system_settings_failed, e.message), ChatToastType.ERROR) }
    }
    updateInfo?.let { AppUpdateDialog(updateInfo = it, onDismiss = { updateInfo = null }) }
    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)
        ) {
            AppIconImage(contentDescription = null, modifier = Modifier.size(76.dp).clip(RoundedCornerShape(AntiGemDesign.radii.md)))
            Text(stringResource(R.string.app_name), style = AntiGemDesign.typography.pageTitle)
            Text(stringResource(R.string.settings_dialog_antigravity_mobile_hub_ai_pair_programmer),
                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("v${AppBuildConfig.versionName} (${AppBuildConfig.versionCode})",
                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DsSectionHeader(stringResource(R.string.settings_dialog_software_updates))
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.settings_dialog_check_for_updates),
                    icon = Icons.Outlined.Refresh, enabled = !checking,
                    trailing = {
                        if (checking) DsLoadingRow(stringResource(R.string.settings_dialog_checking_github))
                        else updateStatus?.let { Text(it, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    },
                    onClick = {
                        checking = true
                        updateStatus = null
                        updateError = null
                        scope.launch {
                            try {
                                AppUpdateManager(context).checkForUpdates(forceCheck = true).onSuccess { info ->
                                    if (info != null) updateInfo = info
                                    else updateStatus = context.getString(R.string.settings_up_to_date)
                                }.onFailure { error -> updateError = error.localizedMessage ?: error.toString() }
                            } finally { checking = false }
                        }
                    }
                )
                else -> SettingsNumberMenu(
                    title = stringResource(R.string.agclio_about_auto_check),
                    selected = interval, values = listOf(0, 6, 12, 24, 72),
                    label = { if (it == 0) context.getString(R.string.agclio_about_off) else context.getString(R.string.agclio_about_hours, it) },
                    onSelect = { interval = it; UpdateCheckWorker.setIntervalHours(context, it) }
                )
            }
        }
        updateError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER, icon = Icons.Outlined.ErrorOutline) }
        DsSectionHeader(stringResource(R.string.agclio_about_project))
        DsSettingsGroup(4, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(buildTitle, icon = Icons.Outlined.Info, showChevron = true, onClick = { showBuild = true })
                1 -> DsSettingsRow(stringResource(R.string.settings_dialog_github_repository), icon = Icons.Outlined.Code, showChevron = true, onClick = { openUrl(PROJECT_URL) })
                2 -> DsSettingsRow(stringResource(R.string.settings_dialog_release_changelogs), icon = DsRoundedIcons.History, showChevron = true, onClick = { openUrl("$PROJECT_URL/releases") })
                else -> DsSettingsRow(licenseTitle, icon = Icons.Outlined.Description, showChevron = true, onClick = { showLicense = true })
            }
        }
        DsSectionHeader("隐私与诊断")
        DsSettingsGroup(1, containerColor = cardBg) {
            val (logCount, logBytes) = bridgeLogSummary
            val subtitle = if (logCount > 0) {
                val kb = (logBytes + 1023L) / 1024L
                val sizeText = if (kb >= 1024L) String.format(Locale.US, "%.1f MB", logBytes / (1024.0 * 1024.0)) else "$kb KB"
                "发现 $logCount 个旧版 Bridge 日志文件（$sizeText），点击立即清理"
            } else {
                "当前无旧版 Bridge 敏感日志残留（诊断日志默认关闭）"
            }
            DsSettingsRow(
                title = "清理旧 Bridge 敏感日志",
                subtitle = subtitle,
                icon = DsRoundedIcons.Delete,
                enabled = logCount > 0,
                onClick = { confirmClearBridgeLogs = true }
            )
        }
    }
    if (confirmClearBridgeLogs) {
        ai.antigem.ui.designsystem.DsConfirmDialog(
            title = "清理旧 Bridge 敏感日志",
            message = "将删除本机 ~/logs/agy-ide-bridge_*.log 中的全部历史日志文件（共 ${bridgeLogSummary.first} 个），不影响聊天记录与记忆数据。",
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                confirmClearBridgeLogs = false
                scope.launch {
                    val removed = withContext(Dispatchers.IO) {
                        ai.antigem.data.local.LocalEnvironmentManager.clearLegacyBridgeLogs(context)
                    }
                    bridgeLogSummary = withContext(Dispatchers.IO) {
                        ai.antigem.data.local.LocalEnvironmentManager.legacyBridgeLogSummary(context)
                    }
                    AppToastHelper.showToast("已清理 $removed 个旧版 Bridge 日志文件", ChatToastType.SUCCESS)
                }
            },
            onDismiss = { confirmClearBridgeLogs = false }
        )
    }
    if (showBuild) SettingsSubPage(title = buildTitle, onBack = { showBuild = false }) {
        val bridgeVersion by BridgeInfo.version.collectAsState()
        val bv = bridgeVersion
        val values = listOf(
            stringResource(R.string.agclio_about_version) to AppBuildConfig.versionName,
            stringResource(R.string.agclio_about_build_number) to AppBuildConfig.versionCode.toString(),
            stringResource(R.string.settings_dialog_ide_bridge_connected) to when {
                bv == null -> stringResource(R.string.settings_dialog_not_connected)
                BridgeInfo.compareBridgeToApp(bv) == 0 -> "v$bv"
                else -> stringResource(R.string.settings_dialog_v_app_is_v, bv.toString(), AppBuildConfig.versionName)
            },
            stringResource(R.string.settings_dialog_application_id) to AppBuildConfig.applicationId,
            stringResource(R.string.settings_dialog_build_type) to if (AppBuildConfig.isDebug) "DEBUG" else "RELEASE",
            stringResource(R.string.settings_dialog_native_architecture) to (Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a")
        )
        DsSettingsGroup(values.size, containerColor = cardBg) { index ->
            DsSettingsRow(values[index].first, trailingText = values[index].second)
        }
    }
    if (showLicense) SettingsSubPage(title = licenseTitle, onBack = { showLicense = false }) {
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow("GNU GPL v3", subtitle = "GNU General Public License, version 3", icon = Icons.Outlined.Description, showChevron = true,
                    onClick = { openUrl("https://www.gnu.org/licenses/gpl-3.0.html") })
                else -> DsSettingsRow("AntiGem", subtitle = "santoshkurmi/antigem", icon = Icons.Outlined.Code, showChevron = true, onClick = { openUrl(UPSTREAM_URL) })
            }
        }
        DsSectionHeader(stringResource(R.string.agclio_about_third_party))
        DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow("Lobe Icons", icon = Icons.Outlined.Description, showChevron = true, onClick = { openUrl("$PROJECT_URL/blob/main/third_party/lobe-icons/LICENSE") })
        }
    }
}

/** Export belongs to runtime management, not the application identity page. */
@Composable
internal fun BridgeExportContent(cardBg: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val file = remember { File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "agy_ide_bridge") }
    var exists by remember { mutableStateOf(file.exists() && file.length() > 0) }
    var size by remember { mutableLongStateOf(file.length()) }
    var modified by remember { mutableLongStateOf(file.lastModified()) }
    var exporting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, file) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                exists = file.exists() && file.length() > 0
                size = file.length()
                modified = file.lastModified()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DsSettingsGroup(if (exists) 3 else 2, containerColor = cardBg) { index ->
        when (index) {
            0 -> DsSettingsRow(stringResource(R.string.settings_dialog_agy_ide_bridge_binary),
                trailingText = stringResource(if (exists) R.string.settings_dialog_in_downloads else R.string.settings_dialog_not_exported))
            1 -> DsSettingsRow(stringResource(R.string.agclio_about_export_path), subtitle = file.absolutePath)
            else -> DsSettingsRow(stringResource(R.string.agclio_about_export_info),
                subtitle = stringResource(R.string.settings_dialog_size_kb_modified, (size / 1024).toString(),
                    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(modified))))
        }
    }
    DsSettingsGroup(if (exists) 2 else 1, containerColor = cardBg) { index ->
        when (index) {
            0 -> DsSettingsRow(stringResource(R.string.settings_dialog_export_to_downloads), icon = Icons.Outlined.Download,
                enabled = !exporting,
                trailing = { if (exporting) DsLoadingRow(stringResource(R.string.agclio_about_exporting)) },
                onClick = {
                    exporting = true
                    error = null
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) { LocalServerManager.saveBridgeToDownloads(context) }
                            exists = file.exists() && file.length() > 0
                            size = file.length()
                            modified = file.lastModified()
                            if (result == null || !result.exists()) error = context.getString(R.string.settings_bridge_export_failed)
                            else AppToastHelper.showToast(context.getString(R.string.settings_bridge_saved), ChatToastType.SUCCESS)
                        } catch (e: Exception) { error = e.localizedMessage ?: context.getString(R.string.settings_bridge_export_failed) }
                        finally { exporting = false }
                    }
                })
            else -> DsSettingsRow(stringResource(R.string.settings_dialog_view_file), icon = Icons.Outlined.FolderOpen, showChevron = true,
                onClick = {
                    try { context.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
                    catch (e: Exception) { AppToastHelper.showToast(context.getString(R.string.settings_bridge_download_path, file.absolutePath), longDuration = true) }
                })
        }
    }
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER, icon = Icons.Outlined.ErrorOutline) }
    Hint(stringResource(R.string.settings_dialog_export_the_compiled_agy_ide_bridge_daemon))
}
