package ai.antigem.ui.settings

import ai.antigem.ui.components.ChatToastType

import ai.antigem.ui.components.AppToastHelper

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AppBuildConfig
import ai.antigem.data.remote.BridgeInfo
import ai.antigem.data.updater.AppUpdateInfo
import ai.antigem.data.updater.AppUpdateManager
import ai.antigem.data.updater.UpdateCheckWorker
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppIconImage
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.updater.AGCLIO_PROJECT_URL
import ai.antigem.ui.updater.AppUpdateDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.io.File

private const val UPSTREAM_URL = "https://github.com/santoshkurmi/antigem"

@Composable
internal fun AboutSubScreen(
    cardBg: Color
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
    LaunchedEffect(context) { ai.antigem.data.preferences.DeveloperDebugPrefs.ensureInit(context) }
    val devDebug by ai.antigem.data.preferences.DeveloperDebugPrefs.enabled.collectAsState()
    var developerUnlocked by rememberSaveable { mutableStateOf(false) }
    var versionTapCount by remember { mutableIntStateOf(0) }
    var lastVersionTapAt by remember { mutableLongStateOf(0L) }
    val onVersionTap: () -> Unit = {
        if (!AppBuildConfig.isDebug) {
            val now = android.os.SystemClock.elapsedRealtime()
            versionTapCount = if (now - lastVersionTapAt > 2500L) 1 else versionTapCount + 1
            lastVersionTapAt = now
            if (versionTapCount >= 7) {
                versionTapCount = 0
                developerUnlocked = !developerUnlocked
                AppToastHelper.showToast(
                    if (developerUnlocked) "已解锁开发者调试选项" else "已隐藏开发者调试选项",
                    ChatToastType.INFO
                )
            }
        }
    }
    val buildTitle = stringResource(R.string.agclio_about_build)
    val licenseTitle = stringResource(R.string.agclio_about_license)
    fun openUrl(url: String) {
        try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        catch (e: Exception) { AppToastHelper.showToast(context.getString(R.string.settings_system_settings_failed, e.message), ChatToastType.ERROR) }
    }
    updateInfo?.let { AppUpdateDialog(updateInfo = it, onDismiss = { updateInfo = null }) }
    DsSettingsSubPage {
        Column(
            Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.xxl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            AppIconImage(contentDescription = null, modifier = Modifier.size(76.dp).clip(RoundedCornerShape(AgclioDesign.radii.md)))
            Text(stringResource(R.string.app_name), style = AgclioDesign.typography.pageTitle)
            Text(stringResource(R.string.settings_dialog_antigravity_mobile_hub_ai_pair_programmer),
                style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                "v${AppBuildConfig.versionName} (${AppBuildConfig.versionCode})",
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onVersionTap
                )
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.settings_dialog_software_updates))
            DsSettingsGroup(2, containerColor = cardBg) { index ->
                when (index) {
                    0 -> DsSettingsRow(
                        title = stringResource(R.string.settings_dialog_check_for_updates),
                        icon = DsRoundedIcons.Refresh, enabled = !checking,
                        trailing = {
                            if (checking) DsLoadingRow(stringResource(R.string.settings_dialog_checking_github))
                            else updateStatus?.let { Text(it, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant) }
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
            updateError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER, icon = DsRoundedIcons.Error) }
        }
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.agclio_about_project))
            DsSettingsGroup(4, containerColor = cardBg) { index ->
                when (index) {
                    0 -> DsSettingsRow(buildTitle, icon = DsRoundedIcons.About, onClick = { showBuild = true })
                    1 -> DsSettingsRow(stringResource(R.string.settings_dialog_github_repository),
                        leading = { ai.antigem.ui.components.ProviderBrandLogo("github", size = 24.dp) },
                        onClick = { openUrl(AGCLIO_PROJECT_URL) })
                    2 -> DsSettingsRow(stringResource(R.string.settings_dialog_release_changelogs), icon = DsRoundedIcons.History, onClick = { openUrl("$AGCLIO_PROJECT_URL/releases") })
                    else -> DsSettingsRow(licenseTitle, icon = DsRoundedIcons.File, onClick = { showLicense = true })
                }
            }
        }
        if (AppBuildConfig.isDebug || developerUnlocked || devDebug) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(title = stringResource(R.string.settings_group_advanced))
                DsSettingsGroup(1, containerColor = cardBg) {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_about_developer_debug),
                        subtitle = stringResource(R.string.agclio_about_developer_debug_hint),
                        icon = DsRoundedIcons.Code,
                        trailing = {
                            SettingsSwitch(devDebug, onCheckedChange = {
                                ai.antigem.data.preferences.DeveloperDebugPrefs.setEnabled(context, it)
                            })
                        }
                    )
                }
            }
        }
    }
    if (showBuild) {
        SettingsSubPage(title = buildTitle, onBack = { showBuild = false }) {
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
            DsSettingsGroup(values.size + 1, containerColor = cardBg) { index ->
                if (index == values.size) CopyBuildDiagnosticsRow()
                else DsSettingsRow(
                    values[index].first,
                    trailingText = values[index].second,
                    onClick = if (index == 0) onVersionTap else null
                )
            }
        }
    }
    if (showLicense) {
        SettingsSubPage(title = licenseTitle, onBack = { showLicense = false }) {
            DsSettingsGroup(3, containerColor = cardBg) { index ->
                when (index) {
                    0 -> DsSettingsRow("GNU GPL v3", subtitle = "GNU General Public License, version 3", icon = DsRoundedIcons.File, showChevron = true,
                        onClick = { openUrl("https://www.gnu.org/licenses/gpl-3.0.html") })
                    1 -> DsSettingsRow("AntiGem", subtitle = "santoshkurmi/antigem", icon = DsRoundedIcons.Code, showChevron = true, onClick = { openUrl(UPSTREAM_URL) })
                    else -> DsSettingsRow("Lobe Icons", subtitle = stringResource(R.string.agclio_about_third_party), icon = DsRoundedIcons.File, showChevron = true,
                        onClick = { openUrl("$AGCLIO_PROJECT_URL/blob/main/third_party/lobe-icons/LICENSE") })
                }
            }
        }
    }
}
