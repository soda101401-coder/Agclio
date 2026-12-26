package ai.antigem.ui.agents

import androidx.compose.foundation.layout.Box
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.settings.AgentCliPath
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.material.icons.outlined.Logout

import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.theme.AgclioDesign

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip

private val Ok: androidx.compose.ui.graphics.Color get() = ai.antigem.theme.AppColors.success
private val Warn: androidx.compose.ui.graphics.Color get() = ai.antigem.theme.AppColors.warning

/** Asks to update the IDE bridge when its version is not the app's. Shown once per version pair unless "Later". */
@Composable
fun BridgeVersionDialog() {
    if (!AuthPreferences.isRemoteEndpoint()) return
    val context = LocalContext.current
    val bridge by BridgeInfo.version.collectAsStateWithLifecycle()
    val snoozed by BridgeInfo.snoozedFor.collectAsStateWithLifecycle()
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
    val bridge by BridgeInfo.version.collectAsStateWithLifecycle()
    val hostStatus by LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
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
    val cli by BridgeInfo.agyCli.collectAsStateWithLifecycle()
    val error by BridgeInfo.agyError.collectAsStateWithLifecycle()
    val remoteJob by BridgeInfo.job.collectAsStateWithLifecycle()
    val remote = AuthPreferences.currentRemoteMode
    val subtle = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    val context = LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val selectedJob by remember(runtime.id) { ai.antigem.data.local.LocalCliJobs.observeJob(runtime.id, "agy") }.collectAsStateWithLifecycle(initialValue = null)
    val nativeJob = selectedJob?.takeIf { it.runtimeId == runtime.id && !remote }
    val job = remoteJob.takeIf { remote }
    LaunchedEffect(remote, runtime.id, runtime.isInstalled, nativeJob?.inventoryRevision) { BridgeInfo.refreshAgyCli() }

    val running = nativeJob?.running ?: (job?.running == true)
    val managed = ai.antigem.data.local.LocalCliJobs.available(context)
    val installed = cli?.installed == true
    val hasJobFeedback = nativeJob != null || job != null

    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            ai.antigem.ui.settings.AgentSettingsStatusHeader(
                agent = ai.antigem.domain.model.AgentKind.AGY,
                title = "Antigravity CLI",
                status = when {
                    cli == null -> stringResource(R.string.bridge_ui_checking)
                    installed -> cli?.version.orEmpty().ifBlank { stringResource(R.string.main_ui_installed_version_unknown) }
                    else -> stringResource(
                        R.string.bridge_ui_agy_is_not_installed_on,
                        stringResource(if (remote) R.string.main_ui_the_server else R.string.main_ui_this_device)
                    )
                }
            )
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            if (!installed && (managed || (cli?.installed == false && error == null))) {
                DsButton(
                    text = stringResource(R.string.bridge_ui_install_agy),
                    onClick = { BridgeInfo.installAgy() },
                    modifier = Modifier.fillMaxWidth(),
                    kind = DsButtonKind.PRIMARY,
                    enabled = !running,
                    loading = running
                )
            }
        }
        if (installed) {
            val updatedTo by BridgeInfo.agyUpdatedTo.collectAsStateWithLifecycle()
            DsHairlineDivider()
            ai.antigem.ui.settings.AgentCliUpdateAction(
                "agy", runtime, cli?.version,
                enabled = !running, busy = running, revision = nativeJob?.inventoryRevision ?: job?.exitCode,
                local = nativeJob,
            ) {
                BridgeInfo.updateAgy(context)
            }
            // a newer agy was installed: the server was restarted so the hub runs it
            updatedTo?.takeIf { remote }?.let {
                Box(Modifier.padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.xs)) {
                    DsHintBanner(
                        text = stringResource(R.string.bridge_ui_updated_to_agy_the_server_restarted_to, it.toString()),
                        tone = DsStatusTone.SUCCESS
                    )
                }
            }
        }
        if (hasJobFeedback) {
            ai.antigem.ui.settings.AgentCliJobFeedback(
                job?.kind, running, job?.exitCode,
                job?.log.orEmpty(), local = nativeJob,
                inlineProgressHandled = installed,
                applyHorizontalPadding = true,
            )
        }
        if (installed) DsInsetDivider() else DsHairlineDivider()
        ai.antigem.ui.settings.AgentSettingsDetails(
            title = stringResource(R.string.agclio_agent_cli_details),
            icon = DsRoundedIcons.Terminal,
            standalone = false,
        ) {
            cli?.takeIf { it.installed && it.deployed != null }?.let {
                val state = when {
                    it.executionVerified == true -> "已验证 Hub 运行"
                    it.deployed == true -> "已绑定当前环境"
                    else -> "已安装到组件库"
                }
                Text(state, style = AgclioDesign.typography.rowSubtitle, color = subtle)
            }
            cli?.path?.takeIf { it.isNotBlank() }?.let { Text(it, style = AgclioDesign.typography.codeInline, color = subtle) }
            Text(
                if (!remote && ai.antigem.data.preferences.AppBuildConfig.targetAbi == "x86_64") stringResource(R.string.upgrade_201_agy_x64_install_note)
                else stringResource(R.string.main_ui_installed_with_google_s_official_installer_antigravity, if (remote) stringResource(R.string.main_ui_the_server) else stringResource(R.string.main_ui_this_device)),
                style = AgclioDesign.typography.rowSubtitle, color = subtle
            )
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
    modifier: Modifier = Modifier,
    showSignOutRow: Boolean = false,
) {
    val cli by BridgeInfo.agyCli.collectAsStateWithLifecycle()
    val action = entry?.action
    val subtle = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            when {
                entry == null -> Text(stringResource(R.string.bridge_ui_checking), style = AgclioDesign.typography.rowSubtitle, color = subtle)
                cli?.installed == false -> Text(stringResource(R.string.upgrade_201_install_agy_then_sign_in), style = AgclioDesign.typography.rowSubtitle, color = subtle)
                entry.isReady -> {
                    val primaryName = auth.displayName.ifBlank { auth.email.ifBlank { stringResource(R.string.claude_settings_screen_signed_in) } }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                    ) {
                        AccountAvatar(
                            avatarUrl = auth.profilePictureUrl,
                            email = auth.email,
                            displayName = primaryName,
                            size = 40.dp,
                            showVerifiedBadge = true,
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(primaryName, style = AgclioDesign.typography.rowTitle)
                            listOf(auth.email.takeIf { it != auth.displayName }.orEmpty(), auth.userTier.ifBlank { auth.planName })
                                .filter { it.isNotBlank() }.joinToString(" · ").takeIf { it.isNotBlank() }
                                ?.let { Text(it, style = AgclioDesign.typography.rowSubtitle, color = subtle) }
                        }
                    }
                }
                entry.isSignedOut -> {
                    Text(stringResource(R.string.main_ui_sign_in_with_google_to_chat_with), style = AgclioDesign.typography.rowSubtitle, color = subtle)
                    DsButton(
                        text = stringResource(R.string.upgrade_201_sign_in_google_button),
                        onClick = { entry.action?.onClick?.invoke() },
                        modifier = Modifier.fillMaxWidth(),
                        kind = DsButtonKind.PRIMARY
                    )
                }
                entry.pending && action != null -> {
                    entry.detail?.let { Text(it, style = AgclioDesign.typography.rowSubtitle, color = subtle) }
                    var checking by remember(entry.label) { mutableStateOf(false) }
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                        primaryLabel = if (checking) stringResource(R.string.bridge_ui_checking) else action.label,
                        onSecondary = onCancelSignIn,
                        onPrimary = { checking = true; action.onClick() },
                        primaryEnabled = !checking,
                        primaryLoading = checking
                    )
                }
                else -> {
                    DsStatusPill(label = entry.label, dotColor = entry.color)
                    entry.detail?.let { Text(it, style = AgclioDesign.typography.rowSubtitle, color = subtle, maxLines = 4) }
                    if (!entry.pending && action != null && cli?.installed == true) {
                        DsButton(
                            text = action.label,
                            onClick = action.onClick,
                            modifier = Modifier.fillMaxWidth(),
                            kind = DsButtonKind.PRIMARY,
                        )
                    } else if (!entry.pending) {
                        Text(stringResource(R.string.upgrade_201_signin_when_antigravity_running), style = AgclioDesign.typography.rowSubtitle, color = subtle)
                    }
                }
            }
        }
        if (showSignOutRow && entry?.isReady == true) {
            DsHairlineDivider()
            AgentSettingAction(
                title = stringResource(R.string.accounts_ui_sign_out),
                icon = DsRoundedIcons.Logout,
                destructive = true,
                onClick = onSignOut
            )
        }
    }
}
