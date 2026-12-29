package com.agclio.ui.opencode

import kotlinx.coroutines.flow.collect

import com.agclio.core.resources.R
import com.agclio.data.agent.opencode.OpenCodeSessionFacade
import com.agclio.data.agent.opencode.observeNativeSettingsInventoryChanges
import com.agclio.data.agent.opencode.OpenCodeCustomProvider
import com.agclio.data.agent.opencode.OpenCodeState
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.agents.agentStatusColor
import com.agclio.ui.agents.openCodeStatusLabelRes
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.BrandLogo
import com.agclio.ui.components.BrandLogoTone
import com.agclio.ui.components.BrandMarks
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.SettingsRowItem
import com.agclio.ui.designsystem.SettingsRowList
import com.agclio.ui.settings.AgentCliPath
import com.agclio.ui.settings.AgentSettingAction
import com.agclio.ui.settings.AgentSettingsStatusHeader
import com.agclio.ui.settings.SettingsContentCard
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.settings.SettingsDesign
import com.agclio.ui.settings.SettingsPageBody
import com.agclio.ui.settings.SettingsSection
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
    MCP(R.string.settings_section_shared_mcp_title, R.string.agent_mcp_subtitle),
    SKILLS(R.string.agent_settings_skills, R.string.agent_settings_add_skills_from_github_update_or_remove_them),
    PLUGINS(R.string.android_dev_screen_plugins, R.string.agent_settings_installed_plugins_catalog_and_marketplaces),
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
    LaunchedEffect(Unit) {
        backend.refreshStatus()
        backend.refreshModels()
        backend.client.customProviders().onSuccess { endpoints = it.size }
    }
    @Composable
    fun row(page: OpenCodeSettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, value: String? = null, valueColor: Color? = null) =
        SettingsRowItem(icon, AppColors.primary, stringResource(page.titleRes), value, valueColor,
            leading = if (page == OpenCodeSettingsPage.SERVER) {
                @Composable { com.agclio.ui.components.AgentBrandLogo(com.agclio.domain.model.AgentKind.OPENCODE, size = com.agclio.ui.components.BrandLogoSizes.Settings) }
            } else null
        ) { onOpen(page) }
    val openCodeTone = when {
        state == OpenCodeState.ERROR || !status?.error.isNullOrBlank() -> com.agclio.ui.designsystem.DsStatusTone.DANGER
        status?.starting == true || state == OpenCodeState.NOT_INSTALLED -> com.agclio.ui.designsystem.DsStatusTone.WARNING
        status?.running == true || state == OpenCodeState.READY || state == OpenCodeState.INACTIVE -> com.agclio.ui.designsystem.DsStatusTone.SUCCESS
        else -> com.agclio.ui.designsystem.DsStatusTone.NEUTRAL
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
                com.agclio.ui.agents.ProviderAccountHeroCard(
                    agent = com.agclio.domain.model.AgentKind.OPENCODE,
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
                row(OpenCodeSettingsPage.MCP, DsRoundedIcons.Mcp),
                row(OpenCodeSettingsPage.SKILLS, DsRoundedIcons.Skills),
                row(OpenCodeSettingsPage.PLUGINS, DsRoundedIcons.Extensions),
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
    sharedMcpManager: com.agclio.data.agent.extensions.SharedMcpManager? = null,
) {
    if (page == OpenCodeSettingsPage.MCP) {
        com.agclio.ui.settings.AgentNativeMcpPage(com.agclio.domain.model.AgentKind.OPENCODE, sharedMcpManager, backend)
        return
    }
    if (page == OpenCodeSettingsPage.PLUGINS) {
        SettingsPageBody {
            OpenCodeNativePluginsPanel(backend)
        }
        return
    }
    if (page == OpenCodeSettingsPage.SKILLS) {
        var skillRevision by remember(backend) { mutableStateOf(0) }
        SettingsPageBody {
            OpenCodeRegisteredSkills(backend, skillRevision)
            com.agclio.ui.settings.AgentSkillsPanel(com.agclio.domain.model.AgentKind.OPENCODE, AppColors.primary,
                onChanged = { skillRevision++ })
        }
        return
    }
    val scope = rememberCoroutineScope()
    val state by backend.state.collectAsStateWithLifecycle()
    val status by backend.status.collectAsStateWithLifecycle()
    val settingsContext = androidx.compose.ui.platform.LocalContext.current
    val activeProject by com.agclio.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val settingsRuntime by remember(settingsContext) { com.agclio.data.local.RuntimeEnvironments.observeCurrent(settingsContext) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.RuntimeEnvironments.current(settingsContext))
    val settingsAuth = remember(settingsContext) { com.agclio.data.preferences.AuthPreferences.getInstance(settingsContext) }
    val settingsRemote by remember(settingsAuth) { settingsAuth.observeRemoteMode() }.collectAsStateWithLifecycle(initialValue = com.agclio.data.preferences.AuthPreferences.currentRemoteMode)
    val settingsEndpoint by settingsAuth.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = com.agclio.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    val permissionDirectory = activeProject?.path?.removePrefix("file://")?.takeIf { it.isNotBlank() }?.let {
        if (settingsRemote) it else com.agclio.data.local.RuntimeEnvironments.projectPathForRuntime(settingsContext, settingsRuntime, it)
    }
    val models by backend.availableModels.collectAsStateWithLifecycle()
    val connectedProviders by backend.connectedProviders.collectAsStateWithLifecycle()
    var customs by remember { mutableStateOf<List<OpenCodeCustomProvider>>(emptyList()) }
    var connectedProviderCount by remember(settingsRuntime.id, settingsRemote, settingsEndpoint) { mutableStateOf(0) }
    val hasConnectedAccount = connectedProviders.isNotEmpty() || connectedProviderCount > 0 || customs.isNotEmpty()
    var loading by remember { mutableStateOf(false) }
    var addingCustomProvider by remember(page, settingsRuntime.id, settingsRemote, settingsEndpoint) {
        mutableStateOf(false)
    }
    var editing by remember(page, settingsRuntime.id, settingsRemote, settingsEndpoint) {
        mutableStateOf<OpenCodeCustomProvider?>(null)
    }
    fun editProvider(provider: OpenCodeCustomProvider) {
        addingCustomProvider = false
        editing = provider
    }
    var pendingDeleteCustom by remember { mutableStateOf<Pair<String, String>?>(null) }
    var webConsoleSession by remember { mutableStateOf<OpenCodeWebConsoleSession?>(null) }
    val bindingRevision by com.agclio.data.local.RustOpenCodeRuntime.bindingRevision.collectAsStateWithLifecycle()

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

    LaunchedEffect(backend,page,settingsRuntime.id,settingsRemote,settingsEndpoint) {
        if (page==OpenCodeSettingsPage.DEFAULTS) {
            backend.observeNativeSettingsInventoryChanges("openCodeCatalogChange").collect { change ->
                backend.refreshSettingsFromNativeChange(change)
            }
        }
    }
    LaunchedEffect(page, settingsRuntime.id, settingsRemote, settingsEndpoint) {
        if (page == OpenCodeSettingsPage.SERVER) backend.refreshCliJob()
        reload()
    }
    val observedJob by backend.cliJob.collectAsStateWithLifecycle()
    val job = observedJob?.takeIf { com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() }
    val context = androidx.compose.ui.platform.LocalContext.current
    val selectedJob by remember(settingsRuntime.id) { com.agclio.data.local.LocalCliJobs.observeJob(settingsRuntime.id, "opencode") }.collectAsStateWithLifecycle(initialValue = null)
    val nativeJobsAvailable = com.agclio.data.local.LocalCliJobs.available(androidx.compose.ui.platform.LocalContext.current)
    val nativeJob = selectedJob?.takeIf { it.runtimeId == settingsRuntime.id && nativeJobsAvailable }
    val jobRunning = nativeJob?.running ?: (job?.running == true)

    SettingsPageBody {
        // ---- server
        if (page == OpenCodeSettingsPage.SERVER) {
            SettingsContentCard {
                AgentSettingsStatusHeader(
                    agent = com.agclio.domain.model.AgentKind.OPENCODE,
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
                    com.agclio.ui.settings.managedCliVersion("opencode", settingsRuntime.id, nativeJob?.inventoryRevision ?: 0L)
                } else null
                val installed = showInstallOrUpdate && (status?.installed == true || managedVersion != null)
                DsGroupedCard {
                    if (showInstallOrUpdate) {
                        if (installed) {
                            com.agclio.ui.settings.AgentCliUpdateAction(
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
                        com.agclio.ui.settings.AgentCliJobFeedback(
                            job?.kind, jobRunning, job?.exit_code, job?.log.orEmpty(),
                            local = nativeJob,
                            inlineProgressHandled = installed,
                            applyHorizontalPadding = true,
                        )
                    }
                    errorText?.let {
                        Box(Modifier.padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.xs)) {
                            com.agclio.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_connect), it)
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
            com.agclio.ui.components.AgentCapabilitySettings(options, backend::selectDefaultChatOption)
            androidx.compose.runtime.key(settingsRuntime.id, settingsRemote, settingsEndpoint, permissionDirectory) {
                OpenCodeSavedPermissionsPanel(backend, permissionDirectory)
            }
        }

        // ---- built-in providers: accounts and signing in
        if (page == OpenCodeSettingsPage.PROVIDERS) {
            OpenCodeProvidersPage(
                backend = backend,
                addingCustomProvider = addingCustomProvider,
                onToggleCustomProvider = { addingCustomProvider = !addingCustomProvider },
                onCustomProviderSaved = {
                    addingCustomProvider = false
                    scope.launch { reload() }
                },
                onConnectedCountChanged = { connectedProviderCount = it },
            )
            if (!settingsRemote) {
                com.agclio.ui.agents.RustProviderAuthControlsCard(
                    kind = com.agclio.domain.model.AgentKind.OPENCODE,
                    refreshKey = settingsRuntime.id,
                    runtimeId = settingsRuntime.id,
                    onAfterSync = { scope.launch { reload() } },
                    showAccountCard = false,
                )
            }
        }

        if (page == OpenCodeSettingsPage.PROVIDERS && customs.isNotEmpty()) {
            var menuCustomId by remember { mutableStateOf<String?>(null) }
            SettingsSection(title = stringResource(R.string.open_code_settings_screen_manual)) {
                DsSettingsGroup(count = customs.size, dividerStartIndent = 54.dp) { idx ->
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
                        onClick = { editProvider(p) },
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
                                        onClick = { menuCustomId = null; editProvider(p) }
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
            com.agclio.ui.settings.NativeInstructionsSection(
                agent = com.agclio.domain.model.AgentKind.OPENCODE,
                workspace = activeProject?.path,
            )
        }
    }

    editing?.let { p ->
        OpenCodeCustomProviderEditor(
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
