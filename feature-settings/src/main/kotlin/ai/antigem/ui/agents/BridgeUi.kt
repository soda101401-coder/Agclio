package ai.antigem.ui.agents

import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.settings.AgentCliPath
import ai.antigem.ui.settings.AgentModeSetting
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Logout

import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.theme.AntiGemDesign
import androidx.compose.material.icons.outlined.Terminal

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsIconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.BridgeInfo
import ai.antigem.data.remote.RemoteServerManager

private val Ok: androidx.compose.ui.graphics.Color get() = ai.antigem.theme.AppColors.success
private val Warn: androidx.compose.ui.graphics.Color get() = ai.antigem.theme.AppColors.warning

/** Asks to update the IDE bridge when its version is not the app's. Shown once per version pair unless "Later". */
@Composable
fun BridgeVersionDialog() {
    if (!AuthPreferences.isRemoteEndpoint()) return
    val context = LocalContext.current
    val bridge by BridgeInfo.version.collectAsState()
    val snoozed by BridgeInfo.snoozedFor.collectAsState()
    val b = bridge ?: return
    val cmp = BridgeInfo.compareBridgeToApp(b)
    // "Later" hides it until the app is opened again: an outdated bridge must not be forgotten
    if (cmp == 0 || snoozed == b) return

    val remote = AuthPreferences.currentRemoteMode
    val where = if (remote) stringResource(R.string.main_ui_on_your_server) else stringResource(R.string.main_ui_on_this_phone)
    val text = when {
        cmp > 0 -> stringResource(R.string.main_ui_the_ide_bridge_is_version_newer_than, where, b, BridgeInfo.appVersion)
        remote -> stringResource(R.string.main_ui_the_ide_bridge_is_version_but_this, where, b, BridgeInfo.appVersion, RemoteServerManager.bridgeBinaryPath(context))
        else -> stringResource(R.string.main_ui_the_ide_bridge_is_version_but_this_2, where, b, BridgeInfo.appVersion)
    }
    DsConfirmDialog(
        title = stringResource(R.string.bridge_ui_update_the_ide_bridge),
        message = text,
        confirmLabel = if (cmp < 0) stringResource(R.string.agent_status_ui_restart_server) else stringResource(R.string.bridge_ui_later),
        dismissLabel = if (cmp < 0) stringResource(R.string.bridge_ui_later) else stringResource(R.string.accounts_ui_close),
        onConfirm = {
            BridgeInfo.snooze(b)
            if (cmp < 0) {
                BridgeInfo.reset()
                LocalServerManager.restartServer(context)
            }
        },
        onDismiss = { BridgeInfo.snooze(b) }
    )
}

/** One line for the Servers screen: the connected bridge's version and whether it matches the app. */
@Composable
fun BridgeVersionLine(modifier: Modifier = Modifier) {
    val bridge by BridgeInfo.version.collectAsState()
    val hostStatus by LocalServerManager.rustHostStatus.collectAsState()
    val remote = AuthPreferences.isRemoteEndpoint()
    LaunchedEffect(remote, hostStatus) {
        if (!remote) {
            if (hostStatus is ai.antigem.data.local.LocalServerStatus.Running) BridgeInfo.refreshVersion()
            else BridgeInfo.reset()
        } else {
            BridgeInfo.refreshVersionIfUnknown()
        }
    }
    val b = bridge
    val (text, color) = when {
        b == null -> stringResource(R.string.main_ui_bridge_version_not_connected) to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
        BridgeInfo.compareBridgeToApp(b) == 0 -> stringResource(R.string.main_ui_bridge_version_matches_the_app, b) to Ok
        BridgeInfo.compareBridgeToApp(b) < 0 -> stringResource(R.string.main_ui_bridge_version_the_app_is_update_the, b, BridgeInfo.appVersion) to Warn
        else -> stringResource(R.string.main_ui_bridge_version_newer_than_the_app_update, b, BridgeInfo.appVersion) to Warn
    }
    Text(text, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = color, modifier = modifier)
}

/** Settings > Antigravity > Antigravity CLI: the agy CLI on the bridge's machine (this phone or the server): version and install. */
@Composable
fun AgyCliCard(modifier: Modifier = Modifier) {
    val cli by BridgeInfo.agyCli.collectAsState()
    val error by BridgeInfo.agyError.collectAsState()
    val remoteJob by BridgeInfo.job.collectAsState()
    val checking by BridgeInfo.checking.collectAsState()
    val remote = AuthPreferences.currentRemoteMode
    val subtle = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    var showDetails by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val preferences = remember(context) { AuthPreferences.getInstance(context) }
    val environment by remember(preferences) { preferences.observeEnvironmentType() }
        .collectAsState(initial = preferences.getEnvironmentTypeSync())
    val nativeJobs by remember(context) { ai.antigem.data.local.LocalCliJobs.observe(context) }.collectAsState(initial = emptyMap())
    val nativeJob = nativeJobs["agy"].takeIf { !remote }
    val job = remoteJob.takeIf { remote }
    LaunchedEffect(remote, environment, nativeJob?.inventoryRevision) { BridgeInfo.refreshAgyCli() }

    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ai.antigem.ui.components.AgentBrandLogo(agent = ai.antigem.domain.model.AgentKind.AGY, size = ai.antigem.ui.components.BrandLogoSizes.Detail, tone = ai.antigem.ui.components.BrandLogoTone.BrandColor, contentDescription = "Antigravity")
                Spacer(Modifier.width(12.dp))
                Text("Antigravity CLI", style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh), loading = checking, onClick = { BridgeInfo.refreshAgyCli() })
            }
            val running = nativeJob?.running ?: (job?.running == true)
            val managed = ai.antigem.data.local.LocalCliJobs.available(context)
            val managedVersion = ai.antigem.ui.settings.managedCliVersion("agy", nativeJob?.inventoryRevision ?: 0L)
            when {
                managedVersion != null && cli?.installed != true ->
                    Text(managedVersion, style = AntiGemDesign.typography.rowSubtitle, color = subtle)
                error != null -> DsHintBanner(text = error!!, tone = DsStatusTone.DANGER)
                cli == null -> DsLoadingRow(stringResource(R.string.bridge_ui_checking))
                cli!!.installed -> {
                    Text(cli!!.version.ifBlank { stringResource(R.string.main_ui_installed_version_unknown) }, style = AntiGemDesign.typography.rowSubtitle, color = subtle)
                }
                else -> {
                    Text(
                        stringResource(R.string.bridge_ui_agy_is_not_installed_on, (if (remote) stringResource(R.string.main_ui_the_server) else stringResource(R.string.main_ui_this_device)).toString()),
                        fontSize = 12.5.sp, color = subtle
                    )
                }
            }
            val installed = cli?.installed == true || managedVersion != null
            if (!installed && (managed || (cli?.installed == false && error == null))) {
                Spacer(Modifier.height(8.dp))
                DsButton(
                    text = stringResource(R.string.bridge_ui_install_agy),
                    onClick = { BridgeInfo.installAgy() },
                    kind = DsButtonKind.PRIMARY,
                    enabled = !running,
                    loading = running
                )
            }
            if (installed) {
                val updatedTo by BridgeInfo.agyUpdatedTo.collectAsState()
                Spacer(Modifier.height(8.dp))
                AgentSettingAction(stringResource(R.string.bridge_ui_check_for_updates), DsRoundedIcons.Download,
                    enabled = !running, busy = running) { BridgeInfo.updateAgy(context) }
                // a newer agy was installed: the server was restarted so the hub runs it
                updatedTo?.let {
                    Spacer(Modifier.height(6.dp))
                    DsHintBanner(text = stringResource(R.string.bridge_ui_updated_to_agy_the_server_restarted_to, it.toString()), tone = DsStatusTone.SUCCESS)
                }
            }
            ai.antigem.ui.settings.AgentCliJobFeedback(job?.kind, running, job?.exitCode,
                job?.log.orEmpty(), agent = "agy", local = nativeJob)
            DsSettingsRow(title = stringResource(R.string.agclio_agent_cli_details), showChevron = true,
                onClick = { showDetails = !showDetails })
            DsExpandableContent(expanded = showDetails) {
                Column(Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.sm)) {
                    cli?.takeIf { it.installed && it.deployed != null }?.let {
                        val state = when {
                            it.executionVerified == true -> "已验证 Hub 运行"
                            it.deployed == true -> "已绑定当前环境"
                            else -> "已安装到组件库"
                        }
                        Text(state, style = AntiGemDesign.typography.rowSubtitle, color = subtle)
                    }
                    cli?.path?.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = subtle) }
                    Text(
                        if (!remote && ai.antigem.data.preferences.AppBuildConfig.targetAbi == "x86_64") stringResource(R.string.upgrade_201_agy_x64_install_note)
                        else stringResource(R.string.main_ui_installed_with_google_s_official_installer_antigravity, if (remote) stringResource(R.string.main_ui_the_server) else stringResource(R.string.main_ui_this_device)),
                        style = AntiGemDesign.typography.rowSubtitle, color = subtle
                    )
                }
            }
        }
    }
}

/** Settings > Antigravity > Account & CLI: Antigravity's Google account and sign-in state. */
@Composable
fun AgyAccountCard(
    entry: AgentStatusEntry?,
    auth: ai.antigem.data.remote.AgyHubClient.AgyAuthInfo,
    onSignOut: () -> Unit,
    onCancelSignIn: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cli by BridgeInfo.agyCli.collectAsState()
    val subtle = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Text(stringResource(R.string.claude_settings_screen_account), style = AntiGemDesign.typography.rowTitle)
            Spacer(Modifier.height(6.dp))
            when {
                entry == null -> Text(stringResource(R.string.bridge_ui_checking), fontSize = 12.5.sp, color = subtle)
                cli?.installed == false -> Text(stringResource(R.string.upgrade_201_install_agy_then_sign_in), fontSize = 12.5.sp, color = subtle)
                entry.isReady -> Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(auth.displayName.ifBlank { auth.email.ifBlank { stringResource(R.string.claude_settings_screen_signed_in) } }, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                        listOf(auth.email.takeIf { it != auth.displayName }.orEmpty(), auth.userTier.ifBlank { auth.planName })
                            .filter { it.isNotBlank() }.joinToString(" · ").takeIf { it.isNotBlank() }
                            ?.let { Text(it, fontSize = 12.sp, color = subtle) }
                    }
                    }
                    AgentSettingAction(stringResource(R.string.accounts_ui_sign_out), DsRoundedIcons.Logout,
                        destructive = true, onClick = onSignOut)
                }
                entry.isSignedOut -> {
                    Text(stringResource(R.string.main_ui_sign_in_with_google_to_chat_with), fontSize = 12.5.sp, color = subtle)
                    Spacer(Modifier.height(8.dp))
                    DsButton(
                        text = stringResource(R.string.upgrade_201_sign_in_google_button),
                        onClick = { entry.action?.onClick?.invoke() },
                        kind = DsButtonKind.PRIMARY
                    )
                }
                entry.pending && entry.action != null -> {
                    entry.detail?.let { Text(it, fontSize = 12.5.sp, color = subtle) }
                    Spacer(Modifier.height(8.dp))
                    var checking by remember(entry.label) { mutableStateOf(false) }
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                        primaryLabel = if (checking) stringResource(R.string.bridge_ui_checking) else entry.action.label,
                        onSecondary = onCancelSignIn,
                        onPrimary = { checking = true; entry.action.onClick() },
                        primaryEnabled = !checking,
                        primaryLoading = checking
                    )
                }
                else -> {
                    DsStatusPill(label = entry.label, dotColor = entry.color)
                    entry.detail?.let { Text(it, fontSize = 12.sp, color = subtle, maxLines = 4) }
                    Text(stringResource(R.string.upgrade_201_signin_when_antigravity_running), fontSize = 11.5.sp, color = subtle, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}
