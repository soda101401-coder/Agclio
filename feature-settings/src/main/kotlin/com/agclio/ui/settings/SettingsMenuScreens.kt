@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.settings

import com.agclio.data.local.sharedBridgeScope
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import com.agclio.ui.designsystem.SettingsRowItem
import com.agclio.ui.designsystem.SettingsRowList

import com.agclio.ui.designsystem.DsRoundedIcons

import com.agclio.ui.designsystem.DsIconKind
import android.content.Context
import com.agclio.theme.AppColors
import com.agclio.core.resources.R
import com.agclio.ui.agents.ProviderAccountHeroState
import com.agclio.ui.agents.ProviderSettingsHeroHeader
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import android.provider.Settings
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.agclio.data.automation.AutomationControl
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.theme.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import com.agclio.theme.AgclioDesign
import com.agclio.theme.SettingsGlyphTone


/** Settings root: summaries describe the actual selected runtime and app preferences. */
@Composable
internal fun MainSettingsMenuScreen(
    authPrefs: AuthPreferences,
    cardBg: Color,
    scrollState: androidx.compose.foundation.ScrollState,
    enabledAgents: Set<com.agclio.domain.model.AgentKind>,
    onNavigate: (SettingsSection) -> Unit
) {
    val useSshTerminal by authPrefs.useSshTerminal.collectAsStateWithLifecycle(initialValue = false)
    val remoteMode by authPrefs.observeRemoteMode().collectAsStateWithLifecycle(initialValue = AuthPreferences.currentRemoteMode)
    val initialThemeMode = remember(authPrefs) { authPrefs.getThemeModeSync() }
    val themeMode by authPrefs.themeMode.collectAsStateWithLifecycle(initialValue = initialThemeMode)
    MainSettingsMenu(
        themeMode = themeMode,
        useSshTerminal = useSshTerminal,
        remoteMode = remoteMode,
        cardBg = cardBg,
        scrollState = scrollState,
        enabledAgents = enabledAgents,
        onNavigate = onNavigate
    )
}

/** Both runtime and terminal summaries use the selected environment, not AGY connection state. */
@Composable
internal fun currentSettingsRuntimeLabel(): String {
    val context = LocalContext.current
    val runtime by remember(context) {
        com.agclio.data.local.RuntimeEnvironments.observeCurrent(context)
            .flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = null)
    return if (runtime != null) currentSettingsRuntimeLabel(runtime!!) else ""
}

@Composable
private fun currentSettingsRuntimeLabel(runtime: RuntimeEnvironment): String {
    val context = LocalContext.current
    val linuxStates by com.agclio.data.local.LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    return when {
        AuthPreferences.currentRemoteMode && AuthPreferences.currentRemoteTunnel -> stringResource(R.string.agclio_ui_runtime_tunnel)
        AuthPreferences.currentRemoteMode -> stringResource(R.string.agclio_ui_runtime_server)
        runtime.identity.type == com.agclio.data.local.RuntimeEnvironmentType.TERMUX -> "Termux"
        runtime.identity.type == com.agclio.data.local.RuntimeEnvironmentType.INDEPENDENT_LINUX -> {
            val distro = com.agclio.data.local.RuntimeEnvironments.independentDistro(runtime)
            if (distro != null) {
                val pref = remember(context, distro, linuxStates) {
                    com.agclio.data.local.LinuxEnvironmentManager.executorPreference(context, distro)
                }
                "${distro.title} · ${linuxExecutorShortLabel(pref)}"
            } else {
                runtime.id.substringAfterLast(':')
            }
        }
        else -> "Android"
    }
}

/**
 * Settings → Where agents run (Servers): connects [ServersSubScreen] directly to [AuthPreferences].
 */
@Composable
internal fun ServersSettingsRoute(
    authPrefs: AuthPreferences,
    isServerOnlineFlow: kotlinx.coroutines.flow.StateFlow<Boolean?>,
    isBridgeOnlineFlow: kotlinx.coroutines.flow.StateFlow<Boolean?>,
    onClearCsrfToken: () -> Unit,
    cardBg: Color,
    cardBorder: BorderStroke?,
    onOpenLocalTerminal: () -> Unit = {},
    backRequest: Int = 0,
    onNavigateBack: () -> Unit = {},
    onContinueToAgents: (() -> Unit)? = null,
    initialPage: RuntimePage? = null,
    lockToInitialPage: Boolean = false,
) {
    val agyHubUrl by authPrefs.agyHubUrl.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentHubUrl)
    val agyBridgeHttpUrl by authPrefs.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentBridgeHttpUrl)
    val isServerOnline by isServerOnlineFlow.collectAsStateWithLifecycle()
    val isBridgeOnline by isBridgeOnlineFlow.collectAsStateWithLifecycle()

    ServersSubScreen(
        currentHubUrl = agyHubUrl,
        currentBridgeUrl = agyBridgeHttpUrl,
        isServerOnline = isServerOnline == true,
        isBridgeOnline = isBridgeOnline == true,
        cardBg = cardBg,
        cardBorder = cardBorder,
        onSaveServerUrls = { hubUrl, bridgeUrl ->
            if (hubUrl.isNotBlank()) {
                authPrefs.saveAgyHubUrl(hubUrl.trim())
                onClearCsrfToken()
            }
            if (bridgeUrl.isNotBlank()) authPrefs.saveAgyBridgeHttpUrl(bridgeUrl.trim())
        },
        onOpenLocalTerminal = onOpenLocalTerminal,
        backRequest = backRequest,
        onNavigateBack = onNavigateBack,
        onContinueToAgents = onContinueToAgents,
        initialPage = initialPage,
        lockToInitialPage = lockToInitialPage,
    )
}

/**
 * Settings → Antigravity → Account & CLI.
 */
@Composable
internal fun AgyCliSettingsRoute(
    useAcp: Boolean? = null,
    agyAuthInfo: kotlinx.coroutines.flow.StateFlow<com.agclio.data.remote.AgyHubClient.AgyAuthInfo>,
    onCancelSignIn: () -> Unit,
    onSignOut: () -> Unit,
    agyStatus: com.agclio.ui.agents.AgentStatusEntry?
) {
    val agyAuth by agyAuthInfo.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val acpMode = !com.agclio.data.preferences.AuthPreferences.currentRemoteMode &&
        (useAcp ?: (com.agclio.data.agent.acp.AcpPreferences.get(context).selection(com.agclio.domain.model.AgentKind.AGY) == "acp"))
    var confirmSignOut by remember { mutableStateOf(false) }
    SettingsPageBody {
        if (acpMode) {
            com.agclio.ui.agents.AgyAcpAccountPage(embedded = true)
        } else {
            SettingsSection(title = stringResource(R.string.claude_settings_screen_account)) {
                com.agclio.ui.agents.AgyAccountCard(
                    agyStatus,
                    agyAuth,
                    onSignOut = { confirmSignOut = true },
                    onCancelSignIn = onCancelSignIn
                )
                com.agclio.ui.agents.RustProviderAuthControlsCard(
                    kind = com.agclio.domain.model.AgentKind.AGY,
                    runtimeId = if (com.agclio.data.local.LocalServerManager.ownsAgyHub()) com.agclio.data.local.RuntimeEnvironments.current(context).id else null,
                    showAccountCard = false,
                )
            }
            com.agclio.ui.agents.AgyCliCard()
            if (agyStatus?.isReady == true) {
                com.agclio.ui.designsystem.DsDangerRow(
                    label = stringResource(R.string.accounts_ui_sign_out),
                    icon = com.agclio.ui.designsystem.DsRoundedIcons.Logout,
                    onClick = { confirmSignOut = true }
                )
            }
        }
    }
    if (confirmSignOut) {
        com.agclio.ui.designsystem.DsConfirmDialog(
            title = stringResource(R.string.accounts_ui_sign_out),
            message = stringResource(R.string.agclio_settings_agy_signout_error),
            confirmLabel = stringResource(R.string.accounts_ui_sign_out),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                confirmSignOut = false
                onSignOut()
            },
            onDismiss = { confirmSignOut = false }
        )
    }
}

/**
 * The main settings page: grouped rows with concise self-explanatory subtitles.
 * Agent Management opens the one provider directory; native details remain linked there.
 */
@Composable
private fun MainSettingsMenu(
    themeMode: String,
    useSshTerminal: Boolean,
    remoteMode: Boolean,
    cardBg: Color,
    scrollState: androidx.compose.foundation.ScrollState,
    enabledAgents: Set<com.agclio.domain.model.AgentKind>,
    onNavigate: (SettingsSection) -> Unit
) {
    val c = com.agclio.theme.AppColors
    val context = LocalContext.current
    val resources = LocalResources.current
    fun row(
        section: SettingsSection,
        icon: ImageVector,
        tint: Color,
        glyphTone: SettingsGlyphTone,
        value: String? = null,
        valueColor: Color? = null
    ) = SettingsRowItem(
        icon = icon,
        tint = tint,
        title = resources.getString(section.titleRes),
        value = value,
        valueColor = valueColor,
        glyphTone = glyphTone
    ) { onNavigate(section) }

    LaunchedEffect(context) {
        withContext(Dispatchers.IO) {
            com.agclio.core.voice.VoicePreferences.init(context)
            com.agclio.data.render.RenderBundle.init(context)
        }
    }
    val tokenStatsSummary by androidx.compose.runtime.produceState<String?>(null, context) {
        try {
            val stats = com.agclio.data.local.DeviceTokenUsage.openIfRunning(context)
            if (stats != null) {
                val window = usageWindow(com.agclio.data.preferences.TokenStatsPeriod.DAY, 0, java.time.LocalDate.now(), java.time.ZoneId.systemDefault())
                value = stats.period(window.boundariesMs).total.grossTotal.value?.let {
                    com.agclio.data.preferences.TokenUsageStatsStore.formatCompactTokensString(it)
                }
            }
        } catch (failure: kotlinx.coroutines.CancellationException) {
            throw failure
        } catch (_: Exception) { value = null }
    }
    val voiceSettings by com.agclio.core.voice.VoicePreferences.settings.collectAsStateWithLifecycle()
    val voiceSummary = stringResource(if (voiceSettings.voiceEnabled) R.string.voice_settings_status_on
        else R.string.voice_settings_status_off)
    val renderActive by com.agclio.data.render.RenderBundle.active.collectAsStateWithLifecycle()
    val renderTellAgents by com.agclio.data.render.RenderBundle.tellAgents.collectAsStateWithLifecycle()
    val renderEnabledCount = if (renderTellAgents) {
        renderActive.size
    } else if (com.agclio.data.render.RenderComponent.CHEM in renderActive) {
        1
    } else {
        0
    }
    val renderValue = if (renderEnabledCount == 0) {
        resources.getString(R.string.settings_off)
    } else {
        "$renderEnabledCount/${com.agclio.data.render.RenderComponent.entries.size}"
    }

    val themeModeLabel = when {
        themeMode.equals("LIGHT", ignoreCase = true) -> stringResource(R.string.review_ui_theme_light)
        themeMode.equals("DARK", ignoreCase = true) -> stringResource(R.string.review_ui_theme_dark)
        else -> stringResource(R.string.review_ui_theme_system)
    }

    val acpProviders by remember(context) { com.agclio.data.agent.acp.AcpPreferences.get(context).providers }.collectAsStateWithLifecycle()
    val memoryEnabled by com.agclio.data.memory.AgentMemory.enabled.collectAsStateWithLifecycle()
    LaunchedEffect(context) { com.agclio.data.preferences.WebPreviewPrefs.ensureInit(context) }
    val webPreviewSettings by com.agclio.data.preferences.WebPreviewPrefs.settings.collectAsStateWithLifecycle()
    val webPreviewEnabledCount = listOf(
        webPreviewSettings.agentActionOverlay,
        webPreviewSettings.hmrPulseAndFlash,
        webPreviewSettings.autoErrorBanner,
        webPreviewSettings.boxModelOverlay,
        webPreviewSettings.diagnosticBadge,
        webPreviewSettings.beforeAfterCompare,
        webPreviewSettings.autoDetectDevUrls,
    ).count { it }
    val checkpointSettings by com.agclio.data.checkpoint.ProjectCheckpoints.settings.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { com.agclio.data.checkpoint.ProjectCheckpoints.refreshSettings() }
    val (runtime, isLocalToolsInstalled) = remember(context) {
        RuntimeEnvironments.observeCurrent(context)
            .map<RuntimeEnvironment, Pair<RuntimeEnvironment?, Boolean>> { it to it.isInstalled }
            .flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = null to false).value
    val runtimeLabel = if (runtime != null && ((isLocalToolsInstalled && runtime.supportsStdio) || AuthPreferences.isRemoteEndpoint())) currentSettingsRuntimeLabel(runtime)
        else if (runtime != null) stringResource(R.string.agclio_chat_connection_runtime_install) else ""
    val storageScope = com.agclio.ui.components.observedPersistenceStorageScope()
    val historyChanges by com.agclio.data.memory.AgentMemory.changes.collectAsStateWithLifecycle()
    var hasLegacyHistory by remember(storageScope) { mutableStateOf(false) }
    LaunchedEffect(storageScope, historyChanges) {
        hasLegacyHistory = com.agclio.data.memory.MemoryBridgeClient.historyList(storageScope)
            .getOrNull()?.isNotEmpty() == true
    }
    val deviceTools = rememberDeviceToolRows(onNavigate)
    val githubRow = rememberGitHubRow(onNavigate)

    val activeAgentRows = buildList {
        val manageSummary = buildList {
            add(resources.getString(R.string.settings_active_count, enabledAgents.size))
            if (acpProviders.isNotEmpty()) {
                add(resources.getQuantityString(R.plurals.agclio_settings_acp_provider_count, acpProviders.size, acpProviders.size))
            }
        }.joinToString(" · ")
        add(
            SettingsRowItem(
                DsRoundedIcons.Hub,
                MaterialTheme.colorScheme.primary,
                resources.getString(SettingsSection.AGENTS.titleRes),
                manageSummary,
                glyphTone = SettingsGlyphTone.CONNECTION
            ) { onNavigate(SettingsSection.AGENTS) }
        )
        add(
            SettingsRowItem(
                DsRoundedIcons.Agent,
                c.accentTeal,
                resources.getString(SettingsSection.AGENT_TEAM.titleRes),
                glyphTone = SettingsGlyphTone.CONNECTION
            ) { onNavigate(SettingsSection.AGENT_TEAM) }
        )
    }

    val rustHostStatus by com.agclio.data.local.LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val liveBridge = rustHostStatus is com.agclio.data.local.LocalServerStatus.Running
    val externalMcpState by com.agclio.data.remote.ExternalMcpGateway.state.collectAsStateWithLifecycle()
    val externalMcpValue = when {
        externalMcpState.url != null -> stringResource(
            if (externalMcpState.allowLanAccess) R.string.external_mcp_listening_lan
            else R.string.external_mcp_listening
        )
        externalMcpState.starting -> stringResource(R.string.external_mcp_starting)
        externalMcpState.failed -> stringResource(R.string.external_mcp_failed)
        else -> stringResource(R.string.external_mcp_off)
    }
    var paseoHosts by remember { mutableStateOf<List<com.agclio.data.session.PaseoHostSummary>>(emptyList()) }
    LaunchedEffect(liveBridge) {
        if (liveBridge) {
            com.agclio.data.session.PaseoHostsClient.forSharedBridge().listHosts()
                .onSuccess { paseoHosts = it }
        }
    }
    val paseoConnectedCount = paseoHosts.count { it.phase == com.agclio.data.session.PaseoHostPhase.CONNECTED }
    val paseoSummary = when {
        paseoConnectedCount > 0 -> stringResource(R.string.paseo_hosts_summary_connected, paseoConnectedCount)
        paseoHosts.isNotEmpty() -> stringResource(R.string.paseo_hosts_summary_paired_count, paseoHosts.size)
        else -> stringResource(R.string.paseo_hosts_summary_none)
    }
    val serviceConnectionValue = stringResource(
        if (liveBridge) R.string.linux_guide_host_connected else R.string.linux_guide_host_disconnected
    )

    val headerHeight = LocalPageHeaderHeight.current
    val groupSpacing = SettingsDesign.GroupSpacing
    SettingsRowList(
        scrollState = scrollState,
        cardBg = cardBg,
        horizontalPadding = AgclioDesign.spacing.screenHorizontal,
        verticalPadding = AgclioDesign.spacing.md,
        groupSpacing = groupSpacing,
        edgeToEdgeBottom = true,
        header = if (headerHeight > 0.dp) {
            { Spacer(Modifier.height((headerHeight - groupSpacing).coerceAtLeast(0.dp))) }
        } else null,
        groupLabels = listOf(
            stringResource(R.string.settings_group_agents),
            stringResource(R.string.settings_group_connections),
            stringResource(R.string.settings_group_personal),
            stringResource(R.string.settings_group_agent_tools),
            stringResource(R.string.settings_group_instructions_memory),
            stringResource(R.string.settings_group_environment),
            stringResource(R.string.settings_group_tools),
            stringResource(R.string.settings_group_system)
        ),
        groups = listOf(
            // 1. Agents & runtime
            listOf(row(SettingsSection.SERVERS, DsIconKind.Runtime.vector, c.info, SettingsGlyphTone.CONNECTION, value = runtimeLabel)) + activeAgentRows,
            // 2. Connections: Service connection, External MCP gateway, Paseo desktop hosts
            listOf(
                row(
                    SettingsSection.SERVICE_CONNECTION,
                    DsRoundedIcons.Ethernet,
                    c.info,
                    SettingsGlyphTone.CONNECTION,
                    value = serviceConnectionValue,
                    valueColor = if (liveBridge) QuotaGreen else null,
                ),
                row(
                    SettingsSection.EXTERNAL_MCP_GATEWAY,
                    DsRoundedIcons.Mcp,
                    c.accentTeal,
                    SettingsGlyphTone.CONNECTION,
                    value = externalMcpValue,
                    valueColor = if (externalMcpState.url != null) QuotaGreen else null,
                ),
                row(
                    SettingsSection.PASEO_HOSTS,
                    DsRoundedIcons.Server,
                    c.info,
                    SettingsGlyphTone.CONNECTION,
                    value = paseoSummary,
                    valueColor = if (paseoConnectedCount > 0) QuotaGreen else null,
                ),
            ),
            // 3. Experience: Appearance, Chat, Voice, Content Rendering
            listOf(
                row(SettingsSection.APPEARANCE, DsIconKind.Appearance.vector, c.accentIndigo, SettingsGlyphTone.SETTINGS, value = themeModeLabel),
                row(SettingsSection.CHAT, DsIconKind.Chat.vector, c.accentAlt, SettingsGlyphTone.SETTINGS),
                row(SettingsSection.VOICE, DsRoundedIcons.AudioWave, c.accentTeal, SettingsGlyphTone.SETTINGS, value = voiceSummary),
                row(
                    SettingsSection.STEM_RENDERING,
                    DsRoundedIcons.Code,
                    c.accentTeal,
                    SettingsGlyphTone.SETTINGS,
                    value = renderValue,
                    valueColor = if (renderEnabledCount > 0) QuotaGreen else null
                )
            ),
            // 3. Shared MCP and Skills are independent destinations; each embeds its own Discover tab.
            listOf(
                row(SettingsSection.SHARED_MCP, DsRoundedIcons.Mcp, c.info, SettingsGlyphTone.CONNECTION),
                row(SettingsSection.SHARED_SKILLS, DsRoundedIcons.Skills, c.accentAlt, SettingsGlyphTone.SETTINGS),
            ),
            // 4. Instructions & memory
            listOf(
                row(SettingsSection.GLOBAL_CONTEXT, DsRoundedIcons.Context, c.accentAlt, SettingsGlyphTone.SETTINGS),
                row(
                    SettingsSection.AGENT_MEMORY,
                    DsRoundedIcons.Memory,
                    c.accentAlt,
                    SettingsGlyphTone.DATA,
                    value = resources.getString(if (memoryEnabled) R.string.agclio_agent_enabled else R.string.agclio_agent_disabled),
                    valueColor = if (memoryEnabled) QuotaGreen else null
                ),
                row(SettingsSection.SLASH_COMMANDS, DsRoundedIcons.Slash, c.accentAlt, SettingsGlyphTone.SETTINGS),
            ),
            // 5. Development
            listOfNotNull(
                row(
                    SettingsSection.TERMINAL,
                    DsIconKind.Terminal.vector,
                    c.accentIndigo,
                    SettingsGlyphTone.SETTINGS,
                    value = if (useSshTerminal || com.agclio.data.preferences.AuthPreferences.currentRemoteMode) "SSH" else stringResource(R.string.settings_local)
                ),
                row(
                    SettingsSection.WEB_PREVIEW,
                    DsRoundedIcons.Globe,
                    c.accentTeal,
                    SettingsGlyphTone.SETTINGS,
                    value = "$webPreviewEnabledCount/7",
                    valueColor = if (webPreviewEnabledCount > 0) QuotaGreen else null
                ),
                githubRow,
                row(SettingsSection.SHARED_TOOLS, DsRoundedIcons.Download, c.accentTeal, SettingsGlyphTone.SYSTEM),
            ),
            // 6. Device & automation
            deviceTools,
            // 7. Storage & system
            listOfNotNull(
                row(SettingsSection.TOKEN_STATS, DsRoundedIcons.Usage, c.accentIndigo, SettingsGlyphTone.DATA, value = tokenStatsSummary),
                row(SettingsSection.STORAGE_MANAGEMENT, DsRoundedIcons.Storage, c.info, SettingsGlyphTone.DATA),
                row(
                    SettingsSection.PROJECT_CHECKPOINTS,
                    DsRoundedIcons.History,
                    c.info,
                    SettingsGlyphTone.DATA,
                    value = when (checkpointSettings?.mode) {
                        com.agclio.data.checkpoint.CheckpointSettings.MODE_SELECTED -> resources.getString(R.string.settings_chosen_projects)
                        com.agclio.data.checkpoint.CheckpointSettings.MODE_ALL -> resources.getString(R.string.claude_settings_screen_all_projects)
                        else -> null
                    },
                    valueColor = if (checkpointSettings?.isOn == true) QuotaGreen else null
                ),
                if (isLocalToolsInstalled && !remoteMode) {
                    row(SettingsSection.BACKUPS, DsRoundedIcons.BackupRestore, c.info, SettingsGlyphTone.DATA)
                } else null,
                if (hasLegacyHistory) {
                    row(SettingsSection.AGENT_HISTORY, DsRoundedIcons.History, c.accentAlt, SettingsGlyphTone.DATA)
                } else null,
                row(SettingsSection.DATA_PROTECTION, DsRoundedIcons.Security, c.success, SettingsGlyphTone.SYSTEM),
                SettingsRowItem(
                    DsIconKind.About.vector, c.accentAlt, resources.getString(SettingsSection.ABOUT.titleRes),
                    "v${com.agclio.data.preferences.AppBuildConfig.versionName}",
                    glyphTone = SettingsGlyphTone.SYSTEM,
                    leading = { com.agclio.ui.components.AppIconImage(contentDescription = null,
                        modifier = Modifier.size(24.dp).clip(RoundedCornerShape(AgclioDesign.radii.xs))) }
                ) { onNavigate(SettingsSection.ABOUT) }
            )
        )
    )
}

/** Antigravity's own page: its MCP servers, skills & plugins, and commands & permissions. */
@Composable
internal fun AntigravitySettingsMenu(
    securityManager: com.agclio.data.agent.agy.AgySecuritySettingsManager,
    mcpManager: com.agclio.data.agent.agy.AgyMcpManager,
    agyAuthInfo: kotlinx.coroutines.flow.StateFlow<com.agclio.data.remote.AgyHubClient.AgyAuthInfo>,
    agyStatus: com.agclio.ui.agents.AgentStatusEntry?,
    cardBg: Color,
    header: (@Composable () -> Unit)? = null,
    onNavigate: (SettingsSection) -> Unit
) {
    val context = LocalContext.current
    val nativeSettings = usesNativeAgySettings()
    val acpPreferences = remember(context) { com.agclio.data.agent.acp.AcpPreferences.get(context) }
    val fullAccess by acpPreferences.agyFullAccessState.collectAsStateWithLifecycle()
    LaunchedEffect(nativeSettings, securityManager) {
        if (!nativeSettings) securityManager.loadSecurityAndProjectSettings()
    }
    val hubSettings by securityManager.globalSecuritySettings.collectAsStateWithLifecycle()
    val commandAutoExecutionPolicy = hubSettings?.autoExecutionPolicy.orEmpty()
    val mcpServers = if (nativeSettings) emptyList() else mcpManager.mcpServers.collectAsStateWithLifecycle().value
    val mcpOrigin = if (nativeSettings) null else mcpManager.mcpReadOrigin.collectAsStateWithLifecycle().value
    val c = com.agclio.theme.AppColors
    val activeMcp = mcpServers.count { it.isEnabled }
    val (mcpValue, mcpColor) = when {
        nativeSettings || mcpOrigin != mcpManager.readOrigin() -> null to null
        mcpServers.isEmpty() -> stringResource(R.string.claude_providers_page_none) to null
        activeMcp > 0 -> stringResource(R.string.settings_active_count, activeMcp) to QuotaGreen
        else -> stringResource(R.string.open_code_providers_page_all_off) to c.warning
    }
    val (policyValue, policyColor) = when {
        nativeSettings && fullAccess -> stringResource(R.string.agclio_settings_tool_approvals_skipped) to c.warning
        nativeSettings -> stringResource(R.string.agclio_settings_default_policy) to null
        hubSettings == null -> stringResource(R.string.agclio_settings_not_connected) to null
        commandAutoExecutionPolicy == "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER" -> stringResource(R.string.settings_auto_run) to QuotaGreen
        commandAutoExecutionPolicy == "CASCADE_COMMANDS_AUTO_EXECUTION_AUTO" -> stringResource(R.string.settings_smart_safety) to c.accentTeal
        commandAutoExecutionPolicy == "CASCADE_COMMANDS_AUTO_EXECUTION_OFF" -> stringResource(R.string.settings_ask_first) to c.warning
        else -> stringResource(R.string.agclio_settings_unknown_policy) to null
    }
    // The hero uses the same selected runtime/profile and Hub account entry as the account page.
    val cli by com.agclio.data.remote.BridgeInfo.agyCli.collectAsStateWithLifecycle()
    val runtime by remember(context) { com.agclio.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.RuntimeEnvironments.current(context))
    val activeProfile by remember(context) { com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(context) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.AgentPersistentStorage.activeProfileOrNull(context))
    val remoteMode by remember(context) { AuthPreferences.getInstance(context).observeRemoteMode() }
        .collectAsStateWithLifecycle(initialValue = AuthPreferences.currentRemoteMode)
    val remote = AuthPreferences.isRemoteEndpoint(remoteMode, AuthPreferences.currentBridgeHttpUrl, AuthPreferences.currentHubUrl)
    val profile = activeProfile.takeUnless { remote }
    val authStore = com.agclio.data.session.RustBridgeControlStore
    val rustAuthCatalog by authStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val refreshingAuth by authStore.refreshing.collectAsStateWithLifecycle()
    val agyAuth by agyAuthInfo.collectAsStateWithLifecycle()
    val agyAuthStatus = if (remote || profile != null) {
        authStore.currentAuthRow(
            rustAuthCatalog, com.agclio.data.session.ProviderId.AGY, profile, runtime.id.takeUnless { remote },
        )
    } else null
    LaunchedEffect(runtime.id, profile, remote, nativeSettings) {
        com.agclio.data.remote.BridgeInfo.refreshAgyCli()
        if (remote) authStore.refreshAuthStatuses()
        else if (profile != null) authStore.readScopedAuthStatus(com.agclio.data.session.ProviderId.AGY, runtime.id, profile)
    }
    val cliValue = cli?.takeIf { it.installed }?.version?.takeIf { it.isNotBlank() }
    val hubEntry = agyStatus.takeUnless { nativeSettings }
    val hubAuthenticated = !nativeSettings && (hubEntry?.isReady == true ||
        (agyAuth.status == com.agclio.data.remote.AgyHubClient.AgyAuthStatus.AUTHENTICATED &&
            agyAuth.isLoggedIn && hubEntry?.isSignedOut != true))
    val heroState = projectAgyAccountHero(
        phase = agyAuthStatus?.phase,
        hubReady = hubAuthenticated,
        hubSignedOut = hubEntry?.isSignedOut == true,
        hubPending = hubEntry?.pending == true || refreshingAuth,
        needsInstall = hubEntry?.needsInstall == true,
    )
    val agySignedIn = heroState == ProviderAccountHeroState.SIGNED_IN
    val accountName = if (agySignedIn) {
        agyAuth.displayName.takeIf { hubAuthenticated && it.isNotBlank() } ?: agyAuthStatus?.accountLabel.orEmpty()
    } else ""
    val accountEmail = if (agySignedIn) {
        agyAuth.email.takeIf { hubAuthenticated && it.isNotBlank() } ?: agyAuthStatus?.email.orEmpty()
    } else ""
    val accountAvatar = agyAuth.profilePictureUrl.takeIf { hubAuthenticated && agySignedIn }
    val agyHeroHeader: (@Composable () -> Unit) = {
        ProviderSettingsHeroHeader(header) {
            com.agclio.ui.agents.ProviderAccountHeroCard(
                agent = com.agclio.domain.model.AgentKind.AGY,
                brand = "Antigravity",
                state = heroState,
                cardBg = cardBg,
                detail = cliValue,
                avatarUrl = accountAvatar,
                avatarEmail = accountEmail,
                avatarName = accountName,
                onAction = if (heroState.hasPrimaryAction) ({
                    val nativeAction = hubEntry?.takeIf { it.isSignedOut || it.needsInstall }?.action
                    if (nativeAction != null) nativeAction.onClick() else onNavigate(SettingsSection.AGY_CLI)
                }) else null,
            )
        }
    }
    SettingsRowList(
        cardBg = cardBg,
        horizontalPadding = AgclioDesign.spacing.screenHorizontal,
        verticalPadding = AgclioDesign.spacing.md,
        groupSpacing = SettingsDesign.GroupSpacing,
        header = agyHeroHeader,
        groupLabels = listOf(stringResource(R.string.settings_group_account_service), stringResource(R.string.settings_group_execution), stringResource(R.string.settings_group_extensions)),
        groups = listOf(
            listOf(
                SettingsRowItem(DsRoundedIcons.Terminal, AppColors.info, stringResource(SettingsSection.AGY_CLI.titleRes), stringResource(heroState.labelRes),
                    com.agclio.ui.designsystem.dsStatusContentColor(heroState.tone),
                    glyphTone = SettingsGlyphTone.CONNECTION,
                    leading = { com.agclio.ui.components.AgentBrandLogo(com.agclio.domain.model.AgentKind.AGY, size = 24.dp) }
                ) { onNavigate(SettingsSection.AGY_CLI) }
            ),
            listOfNotNull(
                SettingsRowItem(DsRoundedIcons.Security, c.warning, stringResource(SettingsSection.COMMANDS.titleRes), policyValue, policyColor,
                    glyphTone = SettingsGlyphTone.SYSTEM
                ) {
                    onNavigate(SettingsSection.COMMANDS)
                },
                if (!com.agclio.data.preferences.AuthPreferences.currentRemoteMode && !nativeSettings) {
                    SettingsRowItem(DsRoundedIcons.Settings, AppColors.info, stringResource(SettingsSection.AGY_CLI_SETTINGS.titleRes),
                        glyphTone = SettingsGlyphTone.SETTINGS
                    ) { onNavigate(SettingsSection.AGY_CLI_SETTINGS) }
                } else null,
            ),
            listOfNotNull(
                SettingsRowItem(DsRoundedIcons.Mcp, AppColors.info, stringResource(SettingsSection.MCP.titleRes), mcpValue, mcpColor,
                    glyphTone = SettingsGlyphTone.CONNECTION
                ) { onNavigate(SettingsSection.MCP) },
                SettingsRowItem(DsRoundedIcons.Skills, c.accentAlt, stringResource(SettingsSection.SKILLS_PLUGINS.titleRes),
                    glyphTone = SettingsGlyphTone.SETTINGS
                ) { onNavigate(SettingsSection.SKILLS_PLUGINS) },
                if (!com.agclio.data.preferences.AuthPreferences.currentRemoteMode && !nativeSettings) {
                    SettingsRowItem(DsRoundedIcons.Code, c.accentTeal, stringResource(SettingsSection.AGY_HOOKS_RULES.titleRes),
                        glyphTone = SettingsGlyphTone.SYSTEM
                    ) { onNavigate(SettingsSection.AGY_HOOKS_RULES) }
                } else null,
            )
        ),
        footer = {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                com.agclio.ui.designsystem.DsSectionHeader(stringResource(R.string.settings_group_cloud))
                com.agclio.ui.cloud.RustAgyCloudSettingsCard()
            }
        }
    )
}

/** The GitHub row, with the sign-in state. */
@Composable
internal fun rememberGitHubRow(onNavigate: (SettingsSection) -> Unit): SettingsRowItem? {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        com.agclio.data.github.GitHubManager.init(context)
        if (com.agclio.data.local.RuntimeEnvironments.current(context).isInstalled ||
            com.agclio.data.preferences.AuthPreferences.currentRemoteMode
        ) {
            com.agclio.data.github.GitHubManager.refreshIfStale()
        }
    }
    val gh by com.agclio.data.github.GitHubManager.state.collectAsStateWithLifecycle()
    val c = com.agclio.theme.AppColors
    val (value, color) = when {
        gh.signedIn -> (gh.account?.login ?: stringResource(R.string.claude_settings_screen_signed_in)) to QuotaGreen
        gh.ghInstalled == false -> stringResource(R.string.android_dev_screen_not_installed) to c.warning
        gh.ghInstalled == true -> stringResource(R.string.settings_signed_out) to null
        else -> null to null
    }
    return SettingsRowItem(
        DsRoundedIcons.Branch,
        c.accentAlt,
        stringResource(SettingsSection.GITHUB.titleRes),
        value,
        color,
        glyphTone = SettingsGlyphTone.CONNECTION,
        leading = {
            com.agclio.ui.components.BrandLogo(
                spec = com.agclio.ui.components.BrandMarks.forProvider("github", "GitHub"),
                size = 22.dp,
                tone = com.agclio.ui.components.BrandLogoTone.BrandColor
            )
        }
    ) {
        onNavigate(SettingsSection.GITHUB)
    }
}

/** Device tasks stay individually reachable; only their related rows share a section. */
@Composable
private fun rememberDeviceToolRows(onNavigate: (SettingsSection) -> Unit): List<SettingsRowItem> {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        com.agclio.data.adb.AdbConnectManager.init(context)
        if (com.agclio.data.local.RuntimeEnvironments.current(context).isInstalled ||
            com.agclio.data.preferences.AuthPreferences.currentRemoteMode
        ) {
            com.agclio.data.adb.AdbConnectManager.refresh()
        }
    }
    val adb by com.agclio.data.adb.AdbConnectManager.state.collectAsStateWithLifecycle()
    val shellReady by com.agclio.data.adb.LinuxShizukuBridge.ready.collectAsStateWithLifecycle()
    val connected = adb.connectedDevice
    val automationAllowed by AutomationControl.accessibilityRunning.collectAsStateWithLifecycle()
    val controlStatus by AutomationControl.status.collectAsStateWithLifecycle()
    val secondarySelected by com.agclio.data.automation.background.ExperimentalPhoneSession.enabledState.collectAsStateWithLifecycle()
    val secondaryState by com.agclio.data.automation.background.ExperimentalPhoneSession.state.collectAsStateWithLifecycle()
    val phoneStatus = phoneControlPresentation(automationAllowed, controlStatus.state, secondarySelected, secondaryState)
    val automationTasks by com.agclio.data.automation.LocalAutomationScheduler.tasks.collectAsStateWithLifecycle()
    val enabledAutomations = automationTasks.count { it.enabled }
    val linuxStates by com.agclio.data.local.LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    val executorRevision by com.agclio.data.local.LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()
    val rootEnabled = remember(context, linuxStates, executorRevision) {
        com.agclio.data.local.LinuxTerminalRuntime.entries.any { distro ->
            com.agclio.data.local.LinuxEnvironmentManager.installedImage(context, distro) != null &&
                com.agclio.data.local.LinuxEnvironmentManager.executorPreference(context, distro) ==
                    com.agclio.data.local.LinuxExecutorPreference.ROOT
        }
    }
    val c = com.agclio.theme.AppColors
    return listOf(
        SettingsRowItem(
            DsRoundedIcons.Clock, c.info, stringResource(SettingsSection.LOCAL_AUTOMATIONS.titleRes),
            if (enabledAutomations > 0) "$enabledAutomations" else null,
            if (enabledAutomations > 0) QuotaGreen else null,
            glyphTone = SettingsGlyphTone.SYSTEM
        ) { onNavigate(SettingsSection.LOCAL_AUTOMATIONS) },
        SettingsRowItem(
            DsRoundedIcons.Touch, c.accentAlt, stringResource(SettingsSection.ANDROID_AUTOMATION.titleRes),
            stringResource(phoneStatus.labelRes),
            if (phoneStatus.displayReady) c.success else null,
            glyphTone = SettingsGlyphTone.SYSTEM
        ) { onNavigate(SettingsSection.ANDROID_AUTOMATION) },
        SettingsRowItem(
            DsRoundedIcons.Device, c.accentTeal, stringResource(SettingsSection.ADB_CONNECT.titleRes),
            when {
                shellReady -> "Shizuku"
                connected != null -> stringResource(R.string.connection_status_connected)
                adb.adbInstalled == false -> stringResource(R.string.android_dev_screen_not_installed)
                else -> null
            },
            if (shellReady || connected != null) c.success else if (adb.adbInstalled == false) c.warning else null,
            glyphTone = SettingsGlyphTone.CONNECTION
        ) { onNavigate(SettingsSection.ADB_CONNECT) },
        SettingsRowItem(
            DsRoundedIcons.Security, c.warning, stringResource(SettingsSection.ROOT_ACCESS.titleRes),
            if (rootEnabled) stringResource(R.string.agclio_agent_enabled) else null,
            if (rootEnabled) c.success else null,
            glyphTone = SettingsGlyphTone.SYSTEM
        ) { onNavigate(SettingsSection.ROOT_ACCESS) },
    )
}
