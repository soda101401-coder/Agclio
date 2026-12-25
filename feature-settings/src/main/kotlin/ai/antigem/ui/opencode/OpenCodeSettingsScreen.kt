package ai.antigem.ui.opencode

import ai.antigem.core.resources.R
import ai.antigem.data.agent.opencode.OpenCodeSessionFacade
import ai.antigem.data.agent.opencode.OpenCodeCustomProvider
import ai.antigem.data.agent.opencode.OpenCodeState
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.agents.agentStatusColor
import ai.antigem.ui.agents.openCodeStatusLabelRes
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarks
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.SettingsRowItem
import ai.antigem.ui.designsystem.SettingsRowList
import ai.antigem.ui.settings.AgentCliPath
import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.settings.AgentSettingsStatusHeader
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

internal fun openCodeSettingsToast(msg: String, ok: Boolean = true) =
    AppToastHelper.showToast(msg, if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)

/** The pages of Settings → OpenCode (each opens from the OpenCode row list). */
enum class OpenCodeSettingsPage(val titleRes: Int, val subtitleRes: Int) {
    SERVER(R.string.codex_settings_screen_server_install, R.string.agent_settings_install_update_and_restart_opencode),
    DEFAULTS(R.string.app_permissions_dialog_permissions, R.string.agent_settings_what_opencode_asks_before_acting_and_the_agent_of_new_chats),
    PROVIDERS(R.string.agent_settings_custom_providers, R.string.agent_settings_sign_in_or_add_an_api_key_or_add_any_openai_or_anthropic_com),
    MCP(R.string.agent_settings_mcp_servers, R.string.agent_settings_tools_opencode_can_call_presets_and_your_own_servers),
    SKILLS(R.string.settings_section_skills_plugins_title, R.string.agent_settings_add_skills_from_github_update_or_remove_them),
    INSTRUCTIONS(R.string.agent_settings_native_instructions, R.string.agent_settings_native_instructions_subtitle)
}

/** Settings → OpenCode: one row per page, each with its current state. */
@Composable
fun OpenCodeSettingsGroup(backend: OpenCodeSessionFacade, cardBg: Color, header: (@Composable () -> Unit)? = null, onOpen: (OpenCodeSettingsPage) -> Unit) {
    val state by backend.state.collectAsStateWithLifecycle()
    val status by backend.status.collectAsStateWithLifecycle()
    val connected by backend.connectedProviders.collectAsStateWithLifecycle()
    val models by backend.availableModels.collectAsStateWithLifecycle()
    var endpoints by remember { mutableStateOf<Int?>(null) }
    var mcp by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) {
        backend.refreshStatus()
        backend.refreshModels()
        backend.client.customProviders().onSuccess { endpoints = it.size }
        backend.client.mcpList().onSuccess { mcp = it.size }
    }
    @Composable
    fun row(page: OpenCodeSettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, value: String? = null, valueColor: Color? = null) =
        SettingsRowItem(icon, AppColors.primary, stringResource(page.titleRes), value, valueColor,
            leading = if (page == OpenCodeSettingsPage.SERVER) {
                @Composable { ai.antigem.ui.components.AgentBrandLogo(ai.antigem.domain.model.AgentKind.OPENCODE, size = ai.antigem.ui.components.BrandLogoSizes.Settings) }
            } else null
        ) { onOpen(page) }
    val openCodeTone = when {
        state == OpenCodeState.ERROR || !status?.error.isNullOrBlank() -> ai.antigem.ui.designsystem.DsStatusTone.DANGER
        status?.starting == true || state == OpenCodeState.NOT_INSTALLED -> ai.antigem.ui.designsystem.DsStatusTone.WARNING
        status?.running == true || state == OpenCodeState.READY || state == OpenCodeState.INACTIVE -> ai.antigem.ui.designsystem.DsStatusTone.SUCCESS
        else -> ai.antigem.ui.designsystem.DsStatusTone.NEUTRAL
    }
    val openCodeBadge = if (state == OpenCodeState.READY) {
        status?.version ?: stringResource(openCodeStatusLabelRes(state))
    } else stringResource(openCodeStatusLabelRes(state))
    val openCodeConnectedCount = connected.size + (endpoints ?: 0)
    val openCodeSubtitle = connected.size.takeIf { it > 0 }?.let {
        stringResource(R.string.agclio_opencode_setup_connected_count, it)
    } ?: endpoints?.takeIf { it > 0 }?.let {
        pluralStringResource(R.plurals.agclio_opencode_setup_custom_count, it, it)
    }
    SettingsRowList(
        cardBg = cardBg,
        horizontalPadding = AgclioDesign.spacing.screenHorizontal,
        groupSpacing = AgclioDesign.spacing.xl,
        header = {
            androidx.compose.foundation.layout.Column(
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                header?.invoke()
                ai.antigem.ui.agents.ProviderAccountHeroCard(
                    agent = ai.antigem.domain.model.AgentKind.OPENCODE,
                    title = "OpenCode",
                    subtitle = openCodeSubtitle,
                    statusBadge = openCodeBadge,
                    statusTone = openCodeTone,
                    cardBg = cardBg,
                    signedIn = openCodeConnectedCount > 0,
                    showVerifiedBadge = (state == OpenCodeState.READY || state == OpenCodeState.INACTIVE) && openCodeConnectedCount > 0,
                    avatarName = "OpenCode",
                    lifecycleDot = status?.running == true,
                    errorSummary = status?.error?.takeIf { it.isNotBlank() && state != OpenCodeState.READY },
                )
            }
        },
        groupLabels = listOf(
            stringResource(R.string.settings_group_account_service),
            stringResource(R.string.agclio_opencode_setup_permissions_extensions)
        ),
        groups = listOf(
            listOf(
                row(OpenCodeSettingsPage.SERVER, DsRoundedIcons.Server,
                    if (state == OpenCodeState.READY) status?.version ?: stringResource(openCodeStatusLabelRes(state)) else stringResource(openCodeStatusLabelRes(state)),
                    agentStatusColor(state)),
                row(OpenCodeSettingsPage.PROVIDERS, DsRoundedIcons.Model,
                    connected.size.takeIf { it > 0 }?.let { stringResource(R.string.agclio_opencode_setup_connected_count, it) }
                         ?: endpoints?.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.agclio_opencode_setup_custom_count, it, it) }
                         ?: models.size.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.agclio_opencode_setup_model_count, it, it) })
            ),
            listOf(
                row(OpenCodeSettingsPage.DEFAULTS, DsRoundedIcons.Settings),
                row(OpenCodeSettingsPage.MCP, DsRoundedIcons.Mcp, mcp?.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.agclio_codex_settings_mcp_count, it, it) }),
                row(OpenCodeSettingsPage.SKILLS, DsRoundedIcons.Skills),
                row(OpenCodeSettingsPage.INSTRUCTIONS, DsRoundedIcons.File)
            )
        )
    )
}

/** One page of Settings → OpenCode. */
@Composable
fun OpenCodeSettingsScreen(
    backend: OpenCodeSessionFacade,
    page: OpenCodeSettingsPage = OpenCodeSettingsPage.SERVER,
    mcpConversation: ai.antigem.domain.model.Conversation? = null
) {
    if (page == OpenCodeSettingsPage.SKILLS) {
        var skillRevision by remember(backend) { mutableStateOf(0) }
        SettingsPageBody {
            OpenCodeNativePluginsPanel(backend)
            OpenCodeRegisteredSkills(backend, skillRevision)
            ai.antigem.ui.settings.AgentSkillsPanel(ai.antigem.domain.model.AgentKind.OPENCODE, AppColors.primary,
                onChanged = { skillRevision++ })
        }
        return
    }
    val scope = rememberCoroutineScope()
    val state by backend.state.collectAsStateWithLifecycle()
    val status by backend.status.collectAsStateWithLifecycle()
    val settingsContext = androidx.compose.ui.platform.LocalContext.current
    val activeProject by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val settingsRuntime by remember(settingsContext) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(settingsContext) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(settingsContext))
    val settingsAuth = remember(settingsContext) { ai.antigem.data.preferences.AuthPreferences.getInstance(settingsContext) }
    val settingsRemote by remember(settingsAuth) { settingsAuth.observeRemoteMode() }.collectAsStateWithLifecycle(initialValue = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val settingsEndpoint by settingsAuth.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    val permissionDirectory = activeProject?.path?.removePrefix("file://")?.takeIf { it.isNotBlank() }?.let {
        if (settingsRemote) it else ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(settingsContext, settingsRuntime, it)
    }
    val models by backend.availableModels.collectAsStateWithLifecycle()
    val connectedProviders by backend.connectedProviders.collectAsStateWithLifecycle()
    var customs by remember { mutableStateOf<List<OpenCodeCustomProvider>>(emptyList()) }
    var connectedProviderCount by remember(settingsRuntime.id, settingsRemote, settingsEndpoint) { mutableStateOf(0) }
    val hasConnectedAccount = connectedProviders.isNotEmpty() || connectedProviderCount > 0 || customs.isNotEmpty()
    var loading by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<OpenCodeCustomProvider?>(null) }
    var pendingDeleteCustom by remember { mutableStateOf<Pair<String, String>?>(null) }
    var webConsoleSession by remember { mutableStateOf<OpenCodeWebConsoleSession?>(null) }
    val bindingRevision by ai.antigem.data.local.RustOpenCodeRuntime.bindingRevision.collectAsStateWithLifecycle()

    suspend fun reload() {
        loading = true
        try {
            when (page) {
                OpenCodeSettingsPage.SERVER -> {
                    backend.refreshStatus()

                }
                OpenCodeSettingsPage.DEFAULTS -> backend.refreshModels()
                OpenCodeSettingsPage.PROVIDERS -> backend.client.customProviders()
                    .onSuccess { customs = it }
                    .onFailure { customs = emptyList(); openCodeSettingsToast(it.message ?: settingsContext.getString(R.string.agclio_opencode_setup_read_custom_failed), ok = false) }
                else -> Unit
            }
        } finally {
            loading = false
        }
    }

    LaunchedEffect(page, settingsRuntime.id, settingsRemote, settingsEndpoint) {
        if (page == OpenCodeSettingsPage.SERVER) backend.refreshCliJob()
        reload()
    }
    val observedJob by backend.cliJob.collectAsStateWithLifecycle()
    val job = observedJob?.takeIf { ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() }
    val context = androidx.compose.ui.platform.LocalContext.current
    val selectedJob by remember(settingsRuntime.id) { ai.antigem.data.local.LocalCliJobs.observeJob(settingsRuntime.id, "opencode") }.collectAsStateWithLifecycle(initialValue = null)
    val nativeJobsAvailable = ai.antigem.data.local.LocalCliJobs.available(androidx.compose.ui.platform.LocalContext.current)
    val nativeJob = selectedJob?.takeIf { it.runtimeId == settingsRuntime.id && nativeJobsAvailable }
    val jobRunning = nativeJob?.running ?: (job?.running == true)

    SettingsPageBody {
        // ---- server
        if (page == OpenCodeSettingsPage.SERVER) {
            SettingsContentCard {
                AgentSettingsStatusHeader(
                    agent = ai.antigem.domain.model.AgentKind.OPENCODE,
                    title = "OpenCode",
                    status = listOfNotNull(
                        if (status?.running == true) stringResource(R.string.agent_secondary_running) else stringResource(openCodeStatusLabelRes(state)),
                        status?.version
                    ).joinToString(" · "),
                    statusColor = agentStatusColor(state),
                    showAvatar = hasConnectedAccount,
                    showVerifiedBadge = state == OpenCodeState.READY && hasConnectedAccount,
                    avatarName = "OpenCode",
                )
            }
            SettingsSection(title = stringResource(R.string.agent_secondary_service_actions)) {
                val showInstallOrUpdate = nativeJobsAvailable || state == OpenCodeState.NOT_INSTALLED || state == OpenCodeState.READY
                val hasJobFeedback = nativeJob != null || job != null
                val errorText = status?.error?.takeIf { state != OpenCodeState.READY || status?.running == false }
                val managedVersion = if (showInstallOrUpdate && nativeJobsAvailable) {
                    ai.antigem.ui.settings.managedCliVersion("opencode", settingsRuntime.id, nativeJob?.inventoryRevision ?: 0L)
                } else null
                val installed = showInstallOrUpdate && (status?.installed == true || managedVersion != null)
                DsGroupedCard {
                    if (showInstallOrUpdate) {
                        if (installed) {
                            ai.antigem.ui.settings.AgentCliUpdateAction(
                                "opencode", settingsRuntime, managedVersion?.takeUnless { it == "已安装" } ?: status?.version,
                                enabled = !jobRunning && status?.starting != true, busy = jobRunning,
                                revision = nativeJob?.inventoryRevision ?: job?.exit_code,
                                local = nativeJob,
                            ) {
                                backend.startCliJob("update")
                            }
                        } else {
                            AgentSettingAction(
                                stringResource(R.string.open_code_settings_screen_install_opencode), DsRoundedIcons.Download,
                                enabled = !jobRunning && status?.starting != true, busy = jobRunning
                            ) {
                                backend.startCliJob("install")
                            }
                        }
                    }
                    if (hasJobFeedback) {
                        ai.antigem.ui.settings.AgentCliJobFeedback(
                            job?.kind, jobRunning, job?.exit_code, job?.log.orEmpty(),
                            local = nativeJob,
                            inlineProgressHandled = installed,
                            applyHorizontalPadding = true,
                        )
                    }
                    errorText?.let {
                        Box(Modifier.padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.xs)) {
                            ai.antigem.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_connect), it)
                        }
                    }
                }
            }
            AgentCliPath(status?.binary, popup = true)

            val canOpenWebConsole = !settingsRemote && !jobRunning &&
                (state == OpenCodeState.READY || status?.running == true)
            LaunchedEffect(bindingRevision, settingsRuntime.id, settingsRemote, canOpenWebConsole, webConsoleSession) {
                if (!canOpenWebConsole || webConsoleSession?.isCurrent?.invoke() != true) webConsoleSession = null
            }
            var showAdvancedOps by remember(settingsRuntime.id, settingsRemote) { mutableStateOf(false) }
            DsSettingsGroup(count = 1) {
                DsSettingsRow(
                    title = stringResource(R.string.open_code_settings_advanced_diagnostics),
                    subtitle = listOf(
                        stringResource(R.string.agclio_opencode_ui_open_web),
                        "Shell",
                        "PTY",
                        stringResource(R.string.open_code_native_import_short)
                    ).joinToString(" · "),
                    icon = DsRoundedIcons.Terminal,
                    expanded = showAdvancedOps,
                    onClick = { showAdvancedOps = !showAdvancedOps }
                )
            }
            DsExpandableContent(expanded = showAdvancedOps) {
                Column(verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
                    DsSettingsGroup(count = 1) {
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_opencode_ui_open_web),
                            subtitle = stringResource(
                                if (canOpenWebConsole) R.string.agclio_opencode_ui_web_console_private
                                else R.string.agclio_settings_not_connected
                            ),
                            icon = DsRoundedIcons.External,
                            enabled = canOpenWebConsole,
                            showChevron = true,
                            onClick = {
                                val id = settingsRuntime.id
                                scope.launch {
                                    val candidate = localOpenCodeConsole(settingsContext.applicationContext, id)
                                    if (candidate == null) {
                                        openCodeSettingsToast(settingsContext.getString(R.string.agclio_opencode_ui_web_console_unavailable), ok = false)
                                    } else webConsoleSession = candidate
                                }
                            },
                        )
                    }
                    OpenCodeDefaultShellPanel(backend.client, serviceReady = state == OpenCodeState.READY || status?.running == true)
                    OpenCodeNativePtyPanel(backend.client)
                    OpenCodeNativeImportPanel(backend)
                }
            }
            webConsoleSession?.let { activeSession ->
                OpenCodeWebConsoleDialog(
                    session = activeSession,
                    onDismiss = { webConsoleSession = null }
                )
            }
        }

        // ---- defaults
        if (page == OpenCodeSettingsPage.DEFAULTS) {
            val optionsFlow = remember(backend, settingsRuntime.id, settingsRemote, settingsEndpoint) {
                backend.observeDefaultChatOptions()
            }
            val options by optionsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
            ai.antigem.ui.components.AgentCapabilitySettings(options, backend::selectDefaultChatOption)
            androidx.compose.runtime.key(settingsRuntime.id, settingsRemote, settingsEndpoint, permissionDirectory) {
                OpenCodeSavedPermissionsPanel(backend, permissionDirectory)
            }
        }

        // ---- built-in providers: accounts and signing in
        if (page == OpenCodeSettingsPage.PROVIDERS) {
            OpenCodeProvidersPage(
                backend = backend,
                onCustomProviderSaved = { scope.launch { reload() } },
                onConnectedCountChanged = { connectedProviderCount = it },
            )
            if (!settingsRemote) {
                ai.antigem.ui.agents.RustProviderAuthControlsCard(
                    kind = ai.antigem.domain.model.AgentKind.OPENCODE,
                    refreshKey = settingsRuntime.id,
                    runtimeId = settingsRuntime.id,
                    onAfterSync = { scope.launch { reload() } },
                    showAccountCard = false,
                )
            }
        }

        // ---- custom endpoints
        // ---- manual: any OpenAI- / Anthropic-compatible API by its address (on the same page as the providers)
        if (page == OpenCodeSettingsPage.PROVIDERS) {
            var menuCustomId by remember { mutableStateOf<String?>(null) }
            SettingsSection(
                title = stringResource(R.string.open_code_settings_screen_manual),
                action = {
                    DsButton(
                        text = stringResource(R.string.open_code_settings_screen_add_manually),
                        onClick = { editing = OpenCodeCustomProvider() },
                        kind = DsButtonKind.SECONDARY,
                        leadingIcon = DsRoundedIcons.Add,
                        minHeight = 32.dp
                    )
                }
            ) {
                if (customs.isNotEmpty()) {
                    DsSettingsGroup(count = customs.size) { idx ->
                        val p = customs[idx]
                        val customMark = remember(p.name, p.base_url) { BrandMarks.forProvider(p.name, p.base_url) }
                        val details = listOfNotNull(
                            stringResource(R.string.agclio_opencode_setup_compatible, if (p.kind == "anthropic") "Anthropic" else "OpenAI"),
                            pluralStringResource(R.plurals.agclio_opencode_setup_model_count, p.models.size, p.models.size),
                            p.api_key_hint?.let { stringResource(R.string.agclio_opencode_setup_key_hint, it) } ?: stringResource(R.string.agclio_opencode_setup_key_set).takeIf { p.has_api_key },
                        ).joinToString(" · ")
                        DsSettingsRow(
                            title = p.name,
                            subtitle = listOf(details, p.base_url).filter { it.isNotBlank() }.joinToString("\n"),
                            leading = {
                                if (customMark != null) {
                                    BrandLogo(spec = customMark, size = 22.dp, tone = BrandLogoTone.BrandColor)
                                } else {
                                    Icon(DsRoundedIcons.Cloud, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                                }
                            },
                            onClick = { editing = p },
                            trailing = {
                                Box {
                                    DsIconButton(
                                        icon = DsRoundedIcons.More,
                                        label = stringResource(R.string.agclio_opencode_setup_actions, p.name),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        onClick = { menuCustomId = p.id }
                                    )
                                    DsAnchoredPopup(
                                        expanded = menuCustomId == p.id,
                                        onDismissRequest = { if (menuCustomId == p.id) menuCustomId = null },
                                        fitContent = true
                                    ) {
                                        DsActionItem(
                                            text = { Text(stringResource(R.string.chat_screen_edit)) },
                                            leadingIcon = { Icon(DsRoundedIcons.Edit, null) },
                                            onClick = { menuCustomId = null; editing = p }
                                        )
                                        DsHairlineDivider()
                                        DsActionItem(
                                            text = { Text(stringResource(R.string.browser_screen_remove)) },
                                            leadingIcon = { Icon(DsRoundedIcons.Delete, null) },
                                            destructive = true,
                                            onClick = {
                                                menuCustomId = null
                                                pendingDeleteCustom = p.id to p.name
                                            }
                                        )
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
        pendingDeleteCustom?.let { (id, name) ->
            DsConfirmDialog(
                title = stringResource(R.string.agclio_opencode_setup_remove_title, name),
                message = stringResource(R.string.agclio_opencode_setup_remove_warning),
                confirmLabel = stringResource(R.string.browser_screen_remove),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                destructive = true,
                onDismiss = { pendingDeleteCustom = null },
                onConfirm = {
                    pendingDeleteCustom = null
                    scope.launch {
                        backend.client.deleteCustomProvider(id)
                            .onSuccess { openCodeSettingsToast(settingsContext.getString(R.string.agclio_opencode_setup_removed, name)); backend.refreshModels() }
                            .onFailure { openCodeSettingsToast(settingsContext.getString(R.string.agclio_opencode_setup_remove_failed, it.message.orEmpty()), ok = false) }
                        reload()
                    }
                }
            )
        }
        if (page == OpenCodeSettingsPage.INSTRUCTIONS) {
            ai.antigem.ui.settings.NativeInstructionsSection(
                agent = ai.antigem.domain.model.AgentKind.OPENCODE,
                workspace = activeProject?.path,
            )
        }
        if (page == OpenCodeSettingsPage.MCP) OpenCodeMcpPage(backend, mcpConversation, permissionDirectory)
    }

    editing?.let { p ->
        CustomProviderDialog(
            backend = backend,
            initial = p,
            onDismiss = { editing = null },
            onSaved = {
                editing = null
                backend.refreshModels()
                scope.launch { reload() }
            }
        )
    }
}
