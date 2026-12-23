package ai.antigem.ui.dsh
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsSettingsSubPage
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardOptions
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.settings.AgentSettingsDetails
import ai.antigem.ui.settings.AgentSettingsStatusHeader
import ai.antigem.core.resources.R
import androidx.annotation.StringRes
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource

import ai.antigem.data.agent.dsh.DshAccountManager
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.agent.dsh.DshWebConsoleSession
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.cloud.OnAppResume
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.SettingsRowItem
import ai.antigem.ui.designsystem.SettingsRowList
import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.settings.AutoOpenAgentSignIn
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ai.antigem.ui.designsystem.rememberRouteMotionSettled
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsPasswordFormFieldRow
import ai.antigem.ui.settings.SettingsSheet

/** The pages of Settings → DeepSeek DSH (each opens from the DSH row list). */
enum class DshSettingsPage(@StringRes val titleRes: Int) {
    ACCOUNT(R.string.agclio_settings_dsh_page_account),
    SERVER(R.string.agclio_settings_dsh_page_server),
    MODELS(R.string.agclio_settings_dsh_page_models),
    ENGINE(R.string.agclio_settings_dsh_page_engine),
    MCP(R.string.agclio_settings_dsh_page_mcp),
    PLUGINS(R.string.agclio_settings_dsh_page_plugins),
    SKILLS(R.string.agclio_settings_dsh_page_skills),
    SCHEDULES(R.string.agclio_settings_dsh_page_schedules),
    INSTRUCTIONS(R.string.agclio_settings_dsh_page_instructions)
}

/** Settings → DeepSeek DSH: overview rows for account, local engine, and skills. */
@Composable
fun DshSettingsGroup(
    backend: DshChatBackend,
    cardBg: Color,
    header: (@Composable () -> Unit)? = null,
    onOpen: (DshSettingsPage) -> Unit
) {
    val runtimeStatus by backend.runtimeStatus.collectAsStateWithLifecycle()
    val accountState by backend.accountState.collectAsStateWithLifecycle()
    val connected by backend.connected.collectAsStateWithLifecycle()
    val models by backend.availableModels.collectAsStateWithLifecycle()
    val mcpServers by backend.mcpServers.collectAsStateWithLifecycle()
    val runtimeSkills by backend.runtimeSkills.collectAsStateWithLifecycle()
    val schedules by backend.schedules.collectAsStateWithLifecycle()
    val defaultPerm by backend.defaultPermissionPreset.collectAsStateWithLifecycle()

    val routeSettled by rememberRouteMotionSettled()
    val dshPricing by ai.antigem.data.session.RustBridgeControlStore.dshPricing.collectAsStateWithLifecycle()
    LaunchedEffect(routeSettled, backend) {
        if (!routeSettled) return@LaunchedEffect
        backend.refreshAccountInfo()
        ai.antigem.data.session.RustBridgeControlStore.refreshDshPricing()
    }

    val accountValue: String = when (accountState.phase) {
        DshAccountManager.Phase.SIGNED_IN -> accountState.profile?.displayName ?: stringResource(R.string.agclio_settings_dsh_signed_in)
        DshAccountManager.Phase.SIGNING_IN -> stringResource(R.string.agclio_settings_dsh_signing_in)
        DshAccountManager.Phase.UNSUPPORTED -> stringResource(R.string.agclio_settings_dsh_manual_api_key)
        DshAccountManager.Phase.SIGNED_OUT -> stringResource(R.string.agclio_settings_dsh_signed_out)
        DshAccountManager.Phase.UNKNOWN -> if (connected) stringResource(R.string.bridge_ui_checking) else stringResource(R.string.agclio_settings_not_connected)
    }
    val accountColor: Color? = when (accountState.phase) {
        DshAccountManager.Phase.SIGNED_IN -> QuotaGreen
        DshAccountManager.Phase.SIGNING_IN -> AppColors.warning
        else -> null
    }
    val engineValue: String = when (runtimeStatus.phase) {
        DshLocalRuntime.Phase.RUNNING -> stringResource(R.string.agclio_settings_dsh_running)
        DshLocalRuntime.Phase.INSTALLING -> stringResource(R.string.agclio_settings_dsh_installing)
        DshLocalRuntime.Phase.STARTING -> stringResource(R.string.agclio_settings_dsh_starting)
        DshLocalRuntime.Phase.ERROR -> stringResource(R.string.agclio_settings_dsh_start_failed)
        DshLocalRuntime.Phase.STOPPED -> stringResource(when {
            runtimeStatus.installed -> R.string.agclio_settings_dsh_installed_stopped
            runtimeStatus.missingExecutable -> R.string.agclio_settings_dsh_not_installed
            else -> R.string.agclio_settings_not_connected
        })
    }
    val engineColor: Color? = when (runtimeStatus.phase) {
        DshLocalRuntime.Phase.RUNNING -> QuotaGreen
        DshLocalRuntime.Phase.ERROR -> AppColors.danger
        DshLocalRuntime.Phase.INSTALLING, DshLocalRuntime.Phase.STARTING -> AppColors.warning
        DshLocalRuntime.Phase.STOPPED -> null
    }

    @Composable
    fun row(
        page: DshSettingsPage,
        icon: androidx.compose.ui.graphics.vector.ImageVector,
        value: String? = null,
        valueColor: Color? = null
    ) = SettingsRowItem(
        icon = icon,
        tint = AppColors.primary,
        title = stringResource(page.titleRes),
        value = value,
        valueColor = valueColor,
        leading = if (page == DshSettingsPage.ACCOUNT) {
            @Composable {
                val contact = accountState.profile?.contact.orEmpty()
                val name = accountState.profile?.displayName.orEmpty().ifBlank { contact }
                if (accountState.signedIn && (contact.isNotBlank() || name.isNotBlank())) {
                    ai.antigem.ui.agents.AccountAvatar(
                        email = contact,
                        displayName = name,
                        size = BrandLogoSizes.Settings,
                        showVerifiedBadge = runtimeStatus.phase == DshLocalRuntime.Phase.RUNNING,
                    )
                } else {
                    AgentBrandLogo(
                        agent = AgentKind.DSH,
                        size = BrandLogoSizes.Settings,
                        tone = BrandLogoTone.BrandColor
                    )
                }
            }
        } else null
    ) { onOpen(page) }

    val context = LocalContext.current
    val topUpUrl = accountState.links?.topUpUrl?.takeIf { accountState.signedIn && it.isNotBlank() }
    SettingsRowList(
        cardBg = cardBg,
        horizontalPadding = AgclioDesign.spacing.screenHorizontal,
        groupSpacing = AgclioDesign.spacing.xl,
        header = {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                header?.invoke()
                val pricingLabel = dshPricing?.window?.let { win ->
                    if (win.isPeak) "Peak" else "Off-Peak"
                }
                val combinedBalance = listOfNotNull(
                    formatDshBalance(accountState.balance),
                    pricingLabel,
                ).joinToString(" · ").takeIf { it.isNotBlank() }
                DshSettingsStatusCard(
                    balanceSummary = combinedBalance,
                    phase = runtimeStatus.phase,
                    statusLabel = engineValue,
                    cardBg = cardBg,
                    signedIn = accountState.signedIn,
                    avatarEmail = accountState.profile?.contact.orEmpty(),
                    avatarName = accountState.profile?.displayName.orEmpty(),
                    onTopUp = topUpUrl?.let { url -> { openAgentSignInBrowser(context, url) } }
                )
            }
        },
        groupLabels = listOf(stringResource(R.string.agclio_settings_dsh_account_engine_group), stringResource(R.string.agclio_settings_dsh_extensions_group)),
        groups = listOf(
            listOf(
                row(DshSettingsPage.ACCOUNT, DsRoundedIcons.Account, accountValue, accountColor),
                row(DshSettingsPage.SERVER, DsRoundedIcons.Server, value = if (topUpUrl != null) engineValue else null, valueColor = if (topUpUrl != null) engineColor else null),
                row(
                    DshSettingsPage.MODELS,
                    DsRoundedIcons.Model,
                    value = models.size.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.agclio_dsh_native_available_models, it, it) }
                ),
                row(
                    DshSettingsPage.ENGINE,
                    DsRoundedIcons.Runtime,
                    value = when (defaultPerm.lowercase()) {
                        "danger-full-access" -> stringResource(R.string.agclio_settings_dsh_default_full_access)
                        "workspace-write" -> stringResource(R.string.agclio_settings_dsh_default_workspace)
                        "read-only" -> stringResource(R.string.agclio_settings_dsh_default_readonly)
                        else -> null
                    }
                ),
                row(DshSettingsPage.INSTRUCTIONS, DsRoundedIcons.File)
            ),
            listOf(
                row(
                    DshSettingsPage.MCP,
                    DsRoundedIcons.Mcp,
                    value = if (mcpServers.isNotEmpty()) stringResource(R.string.agclio_settings_dsh_mcp_connected_count, mcpServers.count { it.isConnected }, mcpServers.size) else null,
                    valueColor = if (mcpServers.any { it.isConnected }) QuotaGreen else null
                ),
                row(DshSettingsPage.PLUGINS, DsRoundedIcons.Extensions),
                row(
                    DshSettingsPage.SKILLS,
                    DsRoundedIcons.Skills,
                    value = if (runtimeSkills.isNotEmpty()) pluralStringResource(R.plurals.agclio_settings_dsh_skill_count, runtimeSkills.size, runtimeSkills.size) else null
                ),
                row(
                    DshSettingsPage.SCHEDULES,
                    DsRoundedIcons.Notifications,
                    value = when {
                        schedules.any { it.isActive } -> stringResource(R.string.agclio_settings_dsh_schedules_active, schedules.count { it.isActive })
                        schedules.isNotEmpty() -> pluralStringResource(R.plurals.agclio_settings_dsh_schedule_count, schedules.size, schedules.size)
                        else -> null
                    },
                    valueColor = if (schedules.any { it.isActive }) QuotaGreen else null
                )
            )
        )
    )
}

/** One page of Settings → DeepSeek DSH. */
@Composable
fun DshSettingsScreen(
    backend: DshChatBackend,
    page: DshSettingsPage = DshSettingsPage.ACCOUNT,
    onOpenServer: () -> Unit = {},
    onBack: () -> Unit = {}
) {
    when (page) {
        DshSettingsPage.ACCOUNT -> DshAccountPage(backend, onOpenServer)
        DshSettingsPage.SERVER -> DshServerPage(backend)
        DshSettingsPage.MODELS -> DshModelsSettingsPage(backend, onBack)
        DshSettingsPage.ENGINE -> DshEngineSettingsPage(backend, onBack)
        DshSettingsPage.MCP -> DshMcpPage(backend)
        DshSettingsPage.PLUGINS -> DshPluginsPage(backend)
        DshSettingsPage.SKILLS -> DshSkillsPage(backend)
        DshSettingsPage.SCHEDULES -> DshSchedulePage(backend)
        DshSettingsPage.INSTRUCTIONS -> DshInstructionsPage(
            workspace = ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path
        )
    }
}

@Composable
private fun DshAccountPage(backend: DshChatBackend, onOpenServer: () -> Unit) {
    val context = LocalContext.current
    val remoteUrl by backend.remoteBaseUrl.collectAsStateWithLifecycle()
    val remote = remoteUrl.isNotBlank()
    val navigator = ai.antigem.navigation.LocalAppNavigator.current
    val installed by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeInstalled(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context).isInstalled)
    val runtimeStatus by backend.runtimeStatus.collectAsStateWithLifecycle()
    val accountState by backend.accountState.collectAsStateWithLifecycle()
    val connected by backend.connected.collectAsStateWithLifecycle()
    val serviceError by backend.conversationError.collectAsStateWithLifecycle()
    val models by backend.availableModels.collectAsStateWithLifecycle()
    val accountNotifications by backend.accountNotifications.collectAsStateWithLifecycle()

    var confirmSignOut by remember { mutableStateOf(false) }
    var apiKeyInput by remember { mutableStateOf("") }
    var apiKeyBusy by remember { mutableStateOf(false) }
    var apiKeyFeedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var confirmClearApiKey by remember { mutableStateOf(false) }

    LaunchedEffect(backend, installed, remote) {
        if (installed || remote) backend.refreshAccountInfo()
    }

    OnAppResume {
        backend.refreshAccountInfo()
    }

    AutoOpenAgentSignIn(
        attempt = accountState.attemptId,
        url = accountState.authorizeUrl,
        enabled = accountState.signingIn
    )

    val engineBusy = runtimeStatus.phase == DshLocalRuntime.Phase.INSTALLING ||
        runtimeStatus.phase == DshLocalRuntime.Phase.STARTING

    DsSettingsSubPage {
        // 1. Official DeepSeek Account OAuth Card
        SettingsContentCard {
            var dshAvatarUrl by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(accountState.signedIn, accountState.profile?.contact, remote) {
                dshAvatarUrl = if (accountState.signedIn && !remote) {
                    ai.antigem.data.local.AgentAccountVault.extractAvatarUrlFromCredentials(
                        context,
                        ai.antigem.data.local.AgentAccountVault.VaultProvider.DSH,
                    )
                } else null
            }
            AgentSettingsStatusHeader(
                agent = AgentKind.DSH,
                title = stringResource(R.string.agent_secondary_dsh_account),
                status = when {
                    accountState.signedIn -> listOfNotNull(
                        accountState.profile?.displayName,
                        accountState.profile?.contact?.takeIf { it != accountState.profile?.displayName }
                    ).joinToString(" · ").ifBlank { stringResource(R.string.agent_secondary_signed_in) }
                    accountState.signingIn -> stringResource(R.string.agent_secondary_dsh_waiting)
                    accountState.phase == DshAccountManager.Phase.UNSUPPORTED -> stringResource(R.string.agent_secondary_dsh_unsupported)
                    !connected && remote -> stringResource(R.string.agclio_setup_remote_dsh)
                    !connected && !installed -> stringResource(R.string.agclio_chat_connection_runtime_missing)
                    !connected && runtimeStatus.missingExecutable -> stringResource(R.string.agent_secondary_dsh_first_login)
                    !connected -> stringResource(R.string.agent_secondary_dsh_auto_connect)
                    accountState.phase == DshAccountManager.Phase.UNKNOWN -> stringResource(R.string.bridge_ui_checking)
                    else -> stringResource(R.string.agent_secondary_signed_out)
                },
                statusColor = if (accountState.signedIn) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                showAvatar = accountState.signedIn,
                avatarUrl = dshAvatarUrl,
                avatarEmail = accountState.profile?.contact.orEmpty(),
                avatarName = accountState.profile?.displayName.orEmpty().ifBlank { accountState.profile?.contact.orEmpty() },
            )

            Spacer(Modifier.height(14.dp))

            when {
                engineBusy -> {
                    val installing = runtimeStatus.phase == DshLocalRuntime.Phase.INSTALLING
                    if (installing) {
                        DshInstallTransfer(runtimeStatus)
                    } else {
                        DsLoadingRow(label = stringResource(R.string.agclio_dsh_native_starting))
                    }
                    val tailLogs = runtimeStatus.recentLogs.takeLast(6)
                    if (tailLogs.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        AgentSettingsDetails(stringResource(R.string.cli_panel_job_details), DsRoundedIcons.Terminal) {
                            SelectionContainer {
                                Text(
                                    text = tailLogs.joinToString("\n"),
                                    style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 8,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                accountState.signingIn -> {
                    val stageText = when (accountState.stage) {
                        DshAccountManager.SignInStage.PREPARING -> stringResource(R.string.agclio_dsh_native_request_link)
                        DshAccountManager.SignInStage.WAITING_BROWSER -> stringResource(R.string.agclio_dsh_native_browser_wait)
                        DshAccountManager.SignInStage.FINISHING -> stringResource(R.string.agclio_dsh_native_authorize_finishing)
                        null -> stringResource(R.string.agclio_dsh_native_signing_in)
                    }
                    DsLoadingRow(label = stageText)
                    accountState.authorizeUrl?.takeIf { it.isNotBlank() }?.let { url ->
                        Spacer(Modifier.height(10.dp))
                        SelectionContainer {
                            Text(
                                text = url,
                                style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    DsButton(
                        text = stringResource(R.string.agclio_dsh_native_refresh_auth),
                        kind = DsButtonKind.PRIMARY,
                        leadingIcon = DsRoundedIcons.Refresh,
                        onClick = { backend.refreshAccountInfo() },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    DsJoinedActionPair(
                        first = DsAction(
                            label = stringResource(R.string.agclio_dsh_native_reopen_auth),
                            leadingIcon = DsRoundedIcons.External,
                            enabled = !accountState.authorizeUrl.isNullOrBlank(),
                            onClick = {
                                accountState.authorizeUrl?.takeIf { it.isNotBlank() }?.let { url ->
                                    openAgentSignInBrowser(context, url)
                                }
                            }
                        ),
                        second = DsAction(
                            label = stringResource(R.string.agclio_dsh_native_cancel_auth),
                            leadingIcon = DsRoundedIcons.Close,
                            onClick = { backend.cancelOfficialSignIn() }
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                accountState.signedIn -> {
                    val balanceSummary = formatDshBalance(accountState.balance)
                    if (balanceSummary != null || models.isNotEmpty()) {
                        Text(
                            text = listOfNotNull(
                                balanceSummary?.let { stringResource(R.string.agclio_dsh_native_balance, it) }
                                    ?: stringResource(R.string.agclio_dsh_native_connected),
                                models.size.takeIf { it > 0 }?.let {
                                    pluralStringResource(R.plurals.agclio_dsh_native_available_models, it, it)
                                },
                            ).joinToString(" · "),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                    }

                }

                accountState.phase == DshAccountManager.Phase.UNSUPPORTED -> {
                    DsHintBanner(
                        text = stringResource(R.string.agclio_dsh_native_remote_oauth_unavailable),
                        tone = DsStatusTone.WARNING
                    )
                }

                else -> {
                    val action = when {
                        remote -> R.string.agclio_codex_settings_open_settings
                        !installed -> R.string.agclio_chat_connection_runtime_install
                        !connected && runtimeStatus.missingExecutable -> R.string.agclio_setup_open_install
                        connected && accountState.phase == DshAccountManager.Phase.SIGNED_OUT -> R.string.agclio_dsh_native_official_sign_in
                        !connected && runtimeStatus.installed -> R.string.servers_settings_screen_start
                        else -> R.string.chat_screen_retry
                    }
                    DsButton(
                        text = stringResource(action),
                        kind = DsButtonKind.PRIMARY,
                        onClick = {
                            when (action) {
                                R.string.agclio_codex_settings_open_settings, R.string.agclio_setup_open_install -> onOpenServer()
                                R.string.agclio_chat_connection_runtime_install -> navigator.openRuntimeSetup()
                                R.string.agclio_dsh_native_official_sign_in -> backend.startOfficialSignIn(autoInstallIfMissing = false)
                                R.string.servers_settings_screen_start -> backend.start(autoInstallIfMissing = false)
                                else -> backend.refreshAccountInfo()
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            val errorText = accountState.error ?: serviceError.takeIf {
                runtimeStatus.installed || runtimeStatus.phase == DshLocalRuntime.Phase.ERROR
            }
            if (!errorText.isNullOrBlank() && !engineBusy) {
                Spacer(Modifier.height(12.dp))
                ai.antigem.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_account), errorText)
            }
        }

        if (accountState.signedIn) {
            accountState.links?.let { links ->
                DsSettingsGroup(count = 2) { idx ->
                    if (idx == 0) {
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_dsh_native_usage),
                            icon = DsRoundedIcons.External,
                            onClick = { openAgentSignInBrowser(context, links.usageUrl) }
                        )
                    } else {
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_dsh_native_top_up),
                            icon = DsRoundedIcons.External,
                            onClick = { openAgentSignInBrowser(context, links.topUpUrl) }
                        )
                    }
                }
            }
        }

        // 1.5 Official DeepSeek Account Notifications (`account/getNotifications`)
        accountNotifications.forEach { notice ->
            val actionButtons = notice.actions.filter { it.targetType != "dismiss" }
            DsGroupedCard {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = notice.title.ifBlank { stringResource(R.string.agclio_dsh_native_notice) },
                            style = AgclioDesign.typography.rowTitle,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Close,
                            label = stringResource(R.string.agclio_dsh_native_dismiss_notice),
                            onClick = { backend.dismissAccountNotification(notice.id) }
                        )
                    }
                    if (notice.body.isNotBlank()) {
                        Text(
                            text = notice.body,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (actionButtons.isNotEmpty()) {
                    DsHairlineDivider()
                    actionButtons.forEachIndexed { idx, act ->
                        if (idx > 0) DsInsetDivider()
                        DsSettingsRow(
                            title = act.label,
                            icon = DsRoundedIcons.External,
                            onClick = {
                                val links = accountState.links
                                val url = act.targetUrl?.takeIf { it.isNotBlank() } ?: if (
                                    act.label.contains("充") || act.label.contains("top", ignoreCase = true)
                                ) {
                                    links?.topUpUrl
                                } else {
                                    links?.usageUrl ?: links?.topUpUrl
                                }
                                if (!url.isNullOrBlank()) {
                                    openAgentSignInBrowser(context, url)
                                }
                                backend.dismissAccountNotification(notice.id)
                            }
                        )
                    }
                }
            }
        }

        if (!remote) {
            ai.antigem.ui.agents.SavedAccountsVaultCard(
                provider = ai.antigem.data.local.AgentAccountVault.VaultProvider.DSH,
                isSignedIn = accountState.signedIn,
                currentLabel = accountState.profile?.displayName.orEmpty().ifBlank { accountState.profile?.contact.orEmpty() },
                currentEmail = accountState.profile?.contact.orEmpty(),
                currentPlan = "",
                refreshKey = accountState.phase,
                onAfterSwitch = { backend.refreshAccountInfo() },
            )
        }

        AgentSettingsDetails(
            title = stringResource(R.string.agent_secondary_dsh_key),
            subtitle = stringResource(if (connected) R.string.agent_secondary_dsh_key_optional else R.string.agent_secondary_dsh_key_connect),
            icon = DsRoundedIcons.Key
        ) {
            DsFormGroup {
                DsPasswordFormFieldRow(
                    label = "DEEPSEEK_API_KEY",
                    value = apiKeyInput,
                    onValueChange = {
                        apiKeyInput = it
                        apiKeyFeedback = null
                    },
                    enabled = !apiKeyBusy,
                    showDescription = stringResource(R.string.memory_manage_api_key_show),
                    hideDescription = stringResource(R.string.memory_manage_api_key_hide),
                    showDivider = false
                )
            }
            Spacer(Modifier.height(12.dp))
            DsActionPair(
                secondaryLabel = stringResource(R.string.agclio_dsh_native_clear),
                primaryLabel = if (apiKeyBusy) stringResource(R.string.agclio_dsh_native_saving) else stringResource(R.string.agclio_dsh_native_save_key),
                secondaryEnabled = !apiKeyBusy && connected,
                primaryEnabled = !apiKeyBusy && apiKeyInput.isNotBlank() && connected,
                onSecondary = { confirmClearApiKey = true },
                onPrimary = {
                    val key = apiKeyInput.trim()
                    apiKeyBusy = true
                    apiKeyFeedback = null
                    backend.setManualApiKey(key) { result ->
                        apiKeyBusy = false
                        apiKeyFeedback = result.fold(
                            onSuccess = {
                                apiKeyInput = ""
                                context.getString(R.string.agclio_dsh_native_key_saved) to true
                            },
                            onFailure = { err -> (err.message ?: context.getString(R.string.agclio_dsh_native_save_failed)) to false }
                        )
                    }
                }
            )
            if (!connected) {
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.agent_secondary_dsh_key_connect),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            apiKeyFeedback?.let { (msg, ok) ->
                Spacer(Modifier.height(10.dp))
                DsHintBanner(text = msg, tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
            }
        }

        if (accountState.signedIn) {
            ai.antigem.ui.designsystem.DsDangerRow(
                label = stringResource(R.string.agclio_dsh_native_sign_out),
                onClick = { confirmSignOut = true },
            )
        }
    }

    if (confirmClearApiKey) {
        DsConfirmDialog(
            title = stringResource(R.string.agclio_dsh_native_clear_key_title),
            message = stringResource(R.string.agclio_dsh_native_clear_key_warning),
            confirmLabel = stringResource(R.string.agclio_dsh_native_clear),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { confirmClearApiKey = false },
            onConfirm = {
                confirmClearApiKey = false
                apiKeyBusy = true
                apiKeyFeedback = null
                backend.clearManualApiKey { result ->
                    apiKeyBusy = false
                    apiKeyFeedback = result.fold(
                        onSuccess = { context.getString(R.string.agclio_dsh_native_key_cleared) to true },
                        onFailure = { err -> (err.message ?: context.getString(R.string.agclio_dsh_native_clear_failed)) to false }
                    )
                }
            }
        )
    }
    if (confirmSignOut) {
        DsConfirmDialog(
            title = stringResource(R.string.agclio_dsh_native_sign_out_title),
            message = stringResource(R.string.agclio_dsh_native_sign_out_warning),
            confirmLabel = stringResource(R.string.agclio_dsh_native_sign_out),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                confirmSignOut = false
                backend.signOutOfficialAccount()
            },
            onDismiss = { confirmSignOut = false }
        )
    }
}

@Composable
private fun DshServerPage(backend: DshChatBackend) {
    val context = LocalContext.current
    val runtimeStatus by backend.runtimeStatus.collectAsStateWithLifecycle()
    val connected by backend.connected.collectAsStateWithLifecycle()
    val models by backend.availableModels.collectAsStateWithLifecycle()
    val remoteBaseUrl by backend.remoteBaseUrl.collectAsStateWithLifecycle()
    val remoteHostHeader by backend.remoteHostHeader.collectAsStateWithLifecycle()
    val serviceError by backend.conversationError.collectAsStateWithLifecycle()

    var showRemoteForm by remember { mutableStateOf(false) }
    var remoteUrlInput by remember(remoteBaseUrl) { mutableStateOf(remoteBaseUrl) }
    var remoteHostInput by remember(remoteHostHeader) { mutableStateOf(remoteHostHeader) }
    var headlessFastBoot by remember { mutableStateOf(DshLocalRuntime.isHeadlessFastBootEnabled(context)) }
    var disabledModules by remember { mutableStateOf(DshLocalRuntime.disabledOptionalModules(context)) }
    val consoleScope = rememberCoroutineScope()
    var webConsoleSession by remember(backend, remoteBaseUrl, remoteHostHeader) {
        mutableStateOf<DshWebConsoleSession?>(null)
    }
    var confirmDisableHeadlessForWeb by remember(backend, remoteBaseUrl, remoteHostHeader) {
        mutableStateOf<DshWebConsoleSession?>(null)
    }
    var pendingOpenWebConsole by remember { mutableStateOf(false) }
    var consoleUnavailable by remember(connected, remoteBaseUrl, remoteHostHeader) { mutableStateOf(false) }

    LaunchedEffect(backend) {
        backend.probeLocalEngine()
    }

    LaunchedEffect(connected, runtimeStatus, webConsoleSession) {
        val current = webConsoleSession ?: return@LaunchedEffect
        if (connected && current.isCurrent()) current.awaitReplacement()
        if (webConsoleSession === current) webConsoleSession = null
    }

    val installing = runtimeStatus.phase == DshLocalRuntime.Phase.INSTALLING
    val starting = runtimeStatus.phase == DshLocalRuntime.Phase.STARTING
    val busy = installing || starting || pendingOpenWebConsole

    DsSettingsSubPage {
        // 1. Local Engine Status Card
        SettingsContentCard {
            AgentSettingsStatusHeader(
                agent = AgentKind.DSH,
                title = stringResource(R.string.agent_secondary_dsh_engine),
                status = when (runtimeStatus.phase) {
                    DshLocalRuntime.Phase.RUNNING -> stringResource(
                        if (connected) R.string.agent_secondary_dsh_connected else R.string.agent_secondary_dsh_waiting_connection
                    )
                    DshLocalRuntime.Phase.INSTALLING -> stringResource(R.string.component_transfer_dsh)
                    DshLocalRuntime.Phase.STARTING -> stringResource(R.string.agent_secondary_dsh_starting)
                    DshLocalRuntime.Phase.ERROR -> stringResource(R.string.agent_secondary_dsh_error)
                    DshLocalRuntime.Phase.STOPPED -> stringResource(
                        when {
                            runtimeStatus.installed -> R.string.agent_secondary_dsh_stopped
                            runtimeStatus.missingExecutable -> R.string.agent_secondary_not_installed
                            else -> R.string.agclio_settings_not_connected
                        }
                    )
                },
                statusColor = when (runtimeStatus.phase) {
                    DshLocalRuntime.Phase.RUNNING -> if (connected) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant
                    DshLocalRuntime.Phase.ERROR -> AppColors.danger
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
            )

            DshEngineWorkStatus(runtimeStatus, busy = busy, showLocalVersion = remoteBaseUrl.isBlank())

            val err = runtimeStatus.error ?: serviceError
            if (!err.isNullOrBlank() && !busy) {
                Spacer(Modifier.height(10.dp))
                ai.antigem.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_service), err)
            }
        }

        val consoleSupported = remember { dshConsoleProfileSupported() }
        val canOpenWebConsole = !busy && connected && consoleSupported
        DsSettingsGroup(count = 1) {
            DsSettingsRow(
                title = stringResource(R.string.agclio_dsh_ui_open_web),
                subtitle = when {
                    pendingOpenWebConsole -> stringResource(R.string.agclio_dsh_ui_web_console_restarting)
                    !connected -> stringResource(R.string.agclio_settings_not_connected)
                    !consoleSupported || consoleUnavailable -> stringResource(R.string.agclio_dsh_ui_web_console_unavailable)
                    remoteBaseUrl.isBlank() && headlessFastBoot -> stringResource(R.string.agclio_dsh_ui_web_console_headless_hint)
                    else -> stringResource(R.string.agclio_dsh_ui_web_console_private)
                },
                icon = DsRoundedIcons.External,
                enabled = canOpenWebConsole,
                showChevron = true,
                onClick = {
                    val session = backend.webConsoleSession()
                    consoleUnavailable = session == null
                    if (session == null) return@DsSettingsRow
                    if (!session.isRemote && headlessFastBoot) {
                        confirmDisableHeadlessForWeb = session
                    } else {
                        webConsoleSession = session
                    }
                }
            )
        }
        confirmDisableHeadlessForWeb?.let { previous ->
            DsConfirmDialog(
                title = stringResource(R.string.agclio_dsh_ui_web_console_headless_title),
                message = stringResource(R.string.agclio_dsh_ui_web_console_headless_message),
                confirmLabel = stringResource(R.string.agclio_dsh_ui_web_console_headless_confirm),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                onDismiss = { confirmDisableHeadlessForWeb = null },
                onConfirm = {
                    confirmDisableHeadlessForWeb = null
                    if (previous.isCurrent() && !previous.isRemote && !pendingOpenWebConsole) {
                        headlessFastBoot = false
                        DshLocalRuntime.setHeadlessFastBootEnabled(context, false)
                        pendingOpenWebConsole = true
                        consoleScope.launch {
                            try {
                                val fresh = backend.restartForConsole(previous)
                                val stillHeadless = fresh == null || DshLocalRuntime.isHeadlessFastBootEnabled(context)
                                consoleUnavailable = fresh == null
                                if (!stillHeadless && fresh?.isCurrent() == true) webConsoleSession = fresh
                            } finally {
                                pendingOpenWebConsole = false
                            }
                        }
                    }
                }
            )
        }
        webConsoleSession?.let { activeSession ->
            DshWebConsoleDialog(
                session = activeSession,
                onDismiss = { webConsoleSession = null }
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(stringResource(R.string.agent_secondary_service_actions))
            DsSettingsGroup(count = 1) {
                AgentSettingAction(
                    title = if (runtimeStatus.installed) stringResource(R.string.agclio_dsh_native_update_engine) else stringResource(R.string.agclio_dsh_native_install_engine),
                    icon = DsRoundedIcons.Download,
                    enabled = !busy,
                    busy = installing,
                    onClick = { backend.installLocalEngine() }
                )
            }
        }

        val metaLines = buildList {
            if (ai.antigem.data.preferences.AppBuildConfig.isDebug) {
                runtimeStatus.runtimeId?.let { add(stringResource(R.string.agclio_dsh_native_environment, it)) }
                runtimeStatus.binaryPath?.let { add(stringResource(R.string.agclio_dsh_native_binary, it)) }
                runtimeStatus.baseUrl?.let { add(stringResource(R.string.agclio_dsh_native_loopback, it)) }
            }
            if (models.isNotEmpty()) add(pluralStringResource(R.plurals.agclio_dsh_native_available_models, models.size, models.size))
        }
        if (metaLines.isNotEmpty()) {
            AgentSettingsDetails(stringResource(R.string.agclio_agent_cli_details), DsRoundedIcons.Terminal) {
                SelectionContainer {
                    Text(metaLines.joinToString("\n"), style = AgclioDesign.typography.codeInline)
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(stringResource(R.string.agent_secondary_advanced))
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = stringResource(R.string.agent_secondary_dsh_fast_boot),
                    subtitle = stringResource(R.string.agent_secondary_dsh_fast_boot_detail),
                    trailing = {
                        DsSwitch(
                            checked = headlessFastBoot,
                            onCheckedChange = { enabled ->
                                headlessFastBoot = enabled
                                DshLocalRuntime.setHeadlessFastBootEnabled(context, enabled)
                                if (remoteBaseUrl.isBlank() && (runtimeStatus.isRunning || connected)) {
                                    backend.restartLocalEngine()
                                }
                            }
                        )
                    }
                )
            }
        }
        AgentSettingsDetails(
            title = stringResource(R.string.agent_secondary_dsh_modules),
            subtitle = if (disabledModules.isEmpty()) stringResource(R.string.agent_secondary_dsh_modules_all)
                else stringResource(R.string.agent_secondary_dsh_modules_disabled, disabledModules.size),
            icon = DsRoundedIcons.Extensions
        ) {
            val modules = DshLocalRuntime.OptionalModule.entries
            DsSettingsGroup(modules.size) { index ->
                val module = modules[index]
                DsSettingsRow(
                    title = module.label,
                    subtitle = module.description,
                    trailing = {
                        DsSwitch(
                            checked = module !in disabledModules,
                            onCheckedChange = { enabled ->
                                DshLocalRuntime.setOptionalModuleDisabled(context, module, disabled = !enabled)
                                disabledModules = DshLocalRuntime.disabledOptionalModules(context)
                                if (remoteBaseUrl.isBlank() && (runtimeStatus.isRunning || connected)) {
                                    backend.restartLocalEngine()
                                }
                            }
                        )
                    }
                )
            }
        }

        DsSettingsGroup(if (remoteBaseUrl.isNotBlank()) 2 else 1) { index ->
            if (index == 0) DsSettingsRow(
                title = stringResource(R.string.settings_form_dsh_remote),
                subtitle = stringResource(
                    if (remoteBaseUrl.isNotBlank()) R.string.settings_form_dsh_remote_configured else R.string.settings_form_dsh_remote_optional
                ),
                icon = DsRoundedIcons.Network,
                showChevron = true,
                onClick = {
                    remoteUrlInput = remoteBaseUrl
                    remoteHostInput = remoteHostHeader
                    showRemoteForm = true
                }
            ) else DsSettingsRow(
                title = stringResource(R.string.settings_form_dsh_use_local),
                icon = DsRoundedIcons.Refresh,
                onClick = {
                    remoteUrlInput = ""
                    remoteHostInput = ""
                    backend.disconnectRemoteAndUseLocal()
                }
            )
        }
        if (showRemoteForm) SettingsSheet(
            title = stringResource(R.string.settings_form_dsh_remote),
            onDismiss = { showRemoteForm = false },
            footer = {
                DsButton(
                    text = stringResource(R.string.agy_cloud_ui_connect),
                    kind = DsButtonKind.PRIMARY,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = remoteUrlInput.isNotBlank(),
                    onClick = {
                        backend.connectRemote(
                            baseUrlOrLaunchUrl = remoteUrlInput.trim(),
                            hostHeader = remoteHostInput.trim().takeIf { it.isNotEmpty() }
                        )
                        showRemoteForm = false
                    }
                )
            }
        ) {
            DsFormGroup {
                DsPasswordFormFieldRow(
                    label = stringResource(R.string.settings_form_dsh_url),
                    value = remoteUrlInput,
                    onValueChange = { remoteUrlInput = it },
                    showDescription = stringResource(R.string.settings_form_show_address),
                    hideDescription = stringResource(R.string.settings_form_hide_address),
                    supportingText = stringResource(R.string.settings_form_dsh_url_hint),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next)
                )
                DsFormFieldRow(
                    label = stringResource(R.string.settings_form_dsh_host_optional),
                    value = remoteHostInput,
                    onValueChange = { remoteHostInput = it },
                    supportingText = stringResource(R.string.settings_form_dsh_host_hint),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    showDivider = false
                )
            }
        }

        // 4. Recent Logs (collapsed by default to keep the settings page scannable)
        if (runtimeStatus.recentLogs.isNotEmpty()) {
            AgentSettingsDetails(
                title = stringResource(R.string.cli_panel_service_detail),
                icon = DsRoundedIcons.Terminal
            ) {
                SelectionContainer {
                    Text(
                        runtimeStatus.recentLogs.takeLast(24).joinToString("\n"),
                        style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
