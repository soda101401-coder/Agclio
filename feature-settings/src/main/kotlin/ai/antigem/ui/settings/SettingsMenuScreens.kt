@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.SettingsRowItem
import ai.antigem.ui.designsystem.SettingsRowList

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsIconKind
import android.content.Context
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import android.provider.Settings
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import ai.antigem.data.automation.AutomationControl
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.SettingsGlyphTone


/** Settings root: summaries describe the actual selected runtime and app preferences. */
@Composable
internal fun MainSettingsMenuScreen(
    authPrefs: AuthPreferences,
    cardBg: Color,
    scrollState: androidx.compose.foundation.ScrollState,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind>,
    paseo: ai.antigem.data.agent.paseo.PaseoV2Controller? = null,
    onNavigate: (SettingsSection) -> Unit
) {
    val useSshTerminal by authPrefs.useSshTerminal.collectAsStateWithLifecycle(initialValue = false)
    val initialThemeMode = remember(authPrefs) { authPrefs.getThemeModeSync() }
    val themeMode by authPrefs.themeMode.collectAsStateWithLifecycle(initialValue = initialThemeMode)
    MainSettingsMenu(
        themeMode = themeMode,
        useSshTerminal = useSshTerminal,
        cardBg = cardBg,
        scrollState = scrollState,
        enabledAgents = enabledAgents,
        paseo = paseo,
        onNavigate = onNavigate
    )
}

/** Both runtime and terminal summaries use the selected environment, not AGY connection state. */
@Composable
internal fun currentSettingsRuntimeLabel(): String {
    val context = LocalContext.current
    val runtime by remember(context) {
        ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context)
            .flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = null)
    return if (runtime != null) currentSettingsRuntimeLabel(runtime!!) else ""
}

@Composable
private fun currentSettingsRuntimeLabel(runtime: RuntimeEnvironment): String {
    val context = LocalContext.current
    val linuxStates by ai.antigem.data.local.LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    return when {
        AuthPreferences.currentRemoteMode && AuthPreferences.currentRemoteTunnel -> stringResource(R.string.agclio_ui_runtime_tunnel)
        AuthPreferences.currentRemoteMode -> stringResource(R.string.agclio_ui_runtime_server)
        runtime.identity.type == ai.antigem.data.local.RuntimeEnvironmentType.TERMUX -> "Termux"
        runtime.identity.type == ai.antigem.data.local.RuntimeEnvironmentType.INDEPENDENT_LINUX -> {
            val distro = ai.antigem.data.local.RuntimeEnvironments.independentDistro(runtime)
            if (distro != null) {
                val pref = remember(context, distro, linuxStates) {
                    ai.antigem.data.local.LinuxEnvironmentManager.executorPreference(context, distro)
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
    onNavigateBack: () -> Unit = {}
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
        onNavigateBack = onNavigateBack
    )
}

/**
 * Settings → Antigravity → Account & CLI.
 */
@Composable
internal fun AgyCliSettingsRoute(
    useAcp: Boolean? = null,
    agyAuthInfo: kotlinx.coroutines.flow.StateFlow<ai.antigem.data.remote.AgyHubClient.AgyAuthInfo>,
    onCancelSignIn: () -> Unit,
    onSignOut: () -> Unit,
    agyStatus: ai.antigem.ui.agents.AgentStatusEntry?
) {
    val agyAuth by agyAuthInfo.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val acpMode = !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
        (useAcp ?: (ai.antigem.data.agent.acp.AcpPreferences.get(context).selection(ai.antigem.domain.model.AgentKind.AGY) == "acp"))
    var confirmSignOut by remember { mutableStateOf(false) }
    SettingsPageBody {
        if (!acpMode) ai.antigem.ui.agents.AgyCliCard()
        if (acpMode) {
            ai.antigem.ui.agents.AgyAcpAccountPage(embedded = true)
        } else {
            SettingsSection(title = stringResource(R.string.claude_settings_screen_account)) {
                ai.antigem.ui.agents.AgyAccountCard(
                    agyStatus,
                    agyAuth,
                    onSignOut = { confirmSignOut = true },
                    onCancelSignIn = onCancelSignIn
                )
                ai.antigem.ui.agents.AgyAccountsCard(agyStatus, agyAuth)
            }
            if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                SettingsSection(title = "AGY Hub") {
                    AgyHubOwnerControls()
                }
            }
            if (agyStatus?.isReady == true) {
                ai.antigem.ui.designsystem.DsDangerRow(
                    label = stringResource(R.string.accounts_ui_sign_out),
                    icon = ai.antigem.ui.designsystem.DsRoundedIcons.Logout,
                    onClick = { confirmSignOut = true }
                )
            }
        }
    }
    if (confirmSignOut) {
        ai.antigem.ui.designsystem.DsConfirmDialog(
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
 * Antigravity and Claude Code are one row each that open their own page.
 */
@Composable
private fun MainSettingsMenu(
    themeMode: String,
    useSshTerminal: Boolean,
    cardBg: Color,
    scrollState: androidx.compose.foundation.ScrollState,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind>,
    paseo: ai.antigem.data.agent.paseo.PaseoV2Controller? = null,
    onNavigate: (SettingsSection) -> Unit
) {
    val c = ai.antigem.theme.AppColors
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

    val agentRowTint = MaterialTheme.colorScheme.primary
    val rustHostStatus by ai.antigem.data.local.LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val rustAuthStatuses by ai.antigem.data.session.RustBridgeControlStore.authStatuses.collectAsStateWithLifecycle()
    val rustPreflight by ai.antigem.data.session.RustBridgeControlStore.preflight.collectAsStateWithLifecycle()
    LaunchedEffect(rustHostStatus, AuthPreferences.currentRemoteMode, AuthPreferences.currentBridgeHttpUrl) {
        if (AuthPreferences.isRemoteEndpoint() || rustHostStatus is ai.antigem.data.local.LocalServerStatus.Running) {
            ai.antigem.data.session.RustBridgeControlStore.refreshAll()
        }
    }
    val vaultReady = remember(context) {
        mapOf(
            ai.antigem.domain.model.AgentKind.CODEX to ai.antigem.data.local.AgentAccountVault.hasLiveCredentials(context, ai.antigem.data.local.AgentAccountVault.VaultProvider.CODEX),
            ai.antigem.domain.model.AgentKind.CLAUDE to ai.antigem.data.local.AgentAccountVault.hasLiveCredentials(context, ai.antigem.data.local.AgentAccountVault.VaultProvider.CLAUDE),
            ai.antigem.domain.model.AgentKind.DSH to ai.antigem.data.local.AgentAccountVault.hasLiveCredentials(context, ai.antigem.data.local.AgentAccountVault.VaultProvider.DSH),
            ai.antigem.domain.model.AgentKind.OPENCODE to ai.antigem.data.local.AgentAccountVault.hasLiveCredentials(context, ai.antigem.data.local.AgentAccountVault.VaultProvider.OPENCODE),
        )
    }
    val agyAccountState by ai.antigem.data.remote.AgyAccounts.state.collectAsStateWithLifecycle()
    val agySignedIn = agyAccountState?.accounts?.any { it.active } == true
    val signedInLabel = stringResource(R.string.claude_settings_screen_signed_in)
    val signingInLabel = stringResource(R.string.agclio_acp_dialog_checking)
    val errorColor = MaterialTheme.colorScheme.error
    fun agentRow(kind: ai.antigem.domain.model.AgentKind, section: SettingsSection): SettingsRowItem {
        val providerId = ai.antigem.data.session.RustBridgeControlStore.providerIdFor(kind)
        val rustAuth = rustAuthStatuses[providerId]
        val preflightProvider = rustPreflight?.providers?.firstOrNull { it.provider.equals(providerId.wire, ignoreCase = true) }
        val phase = rustAuth?.phase?.takeUnless { it == ai.antigem.data.session.AuthPhase.UNKNOWN }
            ?: preflightProvider?.authPhase
        val fallbackSignedIn = when (kind) {
            ai.antigem.domain.model.AgentKind.AGY -> agySignedIn
            else -> vaultReady[kind] == true
        }
        val (valueText, valueTint) = when (phase) {
            ai.antigem.data.session.AuthPhase.SIGNED_IN ->
                (rustAuth?.email?.takeIf { it.isNotBlank() } ?: signedInLabel) to QuotaGreen
            ai.antigem.data.session.AuthPhase.SIGNING_IN -> signingInLabel to null
            ai.antigem.data.session.AuthPhase.EXPIRED,
            ai.antigem.data.session.AuthPhase.ERROR -> "!" to errorColor
            ai.antigem.data.session.AuthPhase.SIGNED_OUT -> null to null
            else -> if (fallbackSignedIn) signedInLabel to QuotaGreen else null to null
        }
        return SettingsRowItem(
            icon = DsIconKind.Agent.vector,
            tint = agentRowTint,
            title = resources.getString(section.titleRes),
            value = valueText,
            valueColor = valueTint,
            glyphTone = SettingsGlyphTone.CONNECTION,
            leading = { ai.antigem.ui.components.AgentBrandLogo(kind, size = 24.dp) }
        ) { onNavigate(section) }
    }

    LaunchedEffect(context) {
        withContext(Dispatchers.IO) {
            ai.antigem.core.voice.VoicePreferences.init(context)
            ai.antigem.data.preferences.TokenUsageStatsStore.init(context)
            ai.antigem.data.render.RenderBundle.init(context)
        }
    }
    val tokenLedger by ai.antigem.data.preferences.TokenUsageStatsStore.ledger.collectAsStateWithLifecycle()
    val todayTokens = remember(tokenLedger.buckets) { ai.antigem.data.preferences.TokenUsageStatsStore.todayTotalTokens(tokenLedger.buckets) }
    val tokenStatsSummary = if (todayTokens > 0L) {
        ai.antigem.data.preferences.TokenUsageStatsStore.formatCompactTokensString(todayTokens)
    } else {
        resources.getString(R.string.token_stats_summary_empty)
    }
    val voiceSettings by ai.antigem.core.voice.VoicePreferences.settings.collectAsStateWithLifecycle()
    val voiceSummary = if (!voiceSettings.voiceEnabled) {
        stringResource(R.string.voice_settings_status_off)
    } else {
        stringResource(when (voiceSettings.voiceModeEngine) {
            ai.antigem.core.voice.VoiceModeEngine.AUTO -> R.string.voice_engine_auto
            ai.antigem.core.voice.VoiceModeEngine.AGENT_CASCADED -> R.string.voice_engine_cascaded
            ai.antigem.core.voice.VoiceModeEngine.AGY_NATIVE -> R.string.voice_engine_agy_native
            ai.antigem.core.voice.VoiceModeEngine.CODEX_NATIVE -> R.string.voice_engine_codex_native
            ai.antigem.core.voice.VoiceModeEngine.OPENAI_REALTIME -> R.string.voice_engine_openai_realtime
            ai.antigem.core.voice.VoiceModeEngine.GEMINI_LIVE -> R.string.voice_engine_gemini_live
        })
    }
    val renderActive by ai.antigem.data.render.RenderBundle.active.collectAsStateWithLifecycle()
    val renderTellAgents by ai.antigem.data.render.RenderBundle.tellAgents.collectAsStateWithLifecycle()
    val renderEnabledCount = if (renderTellAgents) {
        renderActive.size
    } else if (ai.antigem.data.render.RenderComponent.CHEM in renderActive) {
        1
    } else {
        0
    }
    val renderValue = if (renderEnabledCount == 0) {
        resources.getString(R.string.settings_off)
    } else {
        "$renderEnabledCount/${ai.antigem.data.render.RenderComponent.entries.size}"
    }

    val themeModeLabel = when {
        themeMode.equals("LIGHT", ignoreCase = true) -> stringResource(R.string.review_ui_theme_light)
        themeMode.equals("DARK", ignoreCase = true) -> stringResource(R.string.review_ui_theme_dark)
        else -> stringResource(R.string.review_ui_theme_system)
    }

    val acpProviders by remember(context) { ai.antigem.data.agent.acp.AcpPreferences.get(context).providers }.collectAsStateWithLifecycle()
    val paseoConfigState = paseo?.connectionConfig?.collectAsStateWithLifecycle()
    var fallbackPaseoEnabled by remember(context) { mutableStateOf(false) }
    LaunchedEffect(context, paseo) {
        if (paseo == null) {
            fallbackPaseoEnabled = withContext(Dispatchers.IO) {
                ai.antigem.data.agent.paseo.PaseoConnectionPreferences(context).load().enabled
            }
        }
    }
    val paseoEnabled = paseoConfigState?.value?.enabled ?: fallbackPaseoEnabled
    val memoryEnabled by ai.antigem.data.memory.AgentMemory.enabled.collectAsStateWithLifecycle()
    LaunchedEffect(context) { ai.antigem.data.preferences.WebPreviewPrefs.ensureInit(context) }
    val webPreviewSettings by ai.antigem.data.preferences.WebPreviewPrefs.settings.collectAsStateWithLifecycle()
    val webPreviewEnabledCount = listOf(
        webPreviewSettings.agentActionOverlay,
        webPreviewSettings.hmrPulseAndFlash,
        webPreviewSettings.autoErrorBanner,
        webPreviewSettings.boxModelOverlay,
        webPreviewSettings.diagnosticBadge,
        webPreviewSettings.beforeAfterCompare,
        webPreviewSettings.autoDetectDevUrls,
    ).count { it }
    val checkpointSettings by ai.antigem.data.checkpoint.ProjectCheckpoints.settings.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { ai.antigem.data.checkpoint.ProjectCheckpoints.refreshSettings() }
    val (runtime, isLocalToolsInstalled) = remember(context) {
        RuntimeEnvironments.observeCurrent(context)
            .map<RuntimeEnvironment, Pair<RuntimeEnvironment?, Boolean>> { it to it.isInstalled }
            .flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = null to false).value
    val runtimeLabel = if (runtime != null) currentSettingsRuntimeLabel(runtime) else ""
    val storageScope = ai.antigem.ui.components.observedPersistenceStorageScope()
    val historyChanges by ai.antigem.data.memory.AgentMemory.changes.collectAsStateWithLifecycle()
    var hasLegacyHistory by remember(storageScope) { mutableStateOf(false) }
    LaunchedEffect(storageScope, historyChanges) {
        hasLegacyHistory = ai.antigem.data.memory.MemoryBridgeClient.historyList(storageScope)
            .getOrNull()
            ?.isNotEmpty() == true
    }

    val deviceTools = rememberDeviceToolRows(onNavigate)
    val githubRow = rememberGitHubRow(onNavigate)

    // Only show currently enabled agents in main menu; all agents & ACP toggles live unified inside SettingsSection.AGENTS
    val builtInAgentPairs = listOf(
        ai.antigem.domain.model.AgentKind.AGY to SettingsSection.ANTIGRAVITY,
        ai.antigem.domain.model.AgentKind.CLAUDE to SettingsSection.CLAUDE,
        ai.antigem.domain.model.AgentKind.CODEX to SettingsSection.CODEX,
        ai.antigem.domain.model.AgentKind.OPENCODE to SettingsSection.OPENCODE,
        ai.antigem.domain.model.AgentKind.DSH to SettingsSection.DSH
    )
    val activeAgentRows = buildList {
        builtInAgentPairs.forEach { (kind, section) ->
            if (kind in enabledAgents) add(agentRow(kind, section))
        }
        if (paseoEnabled) {
            add(
                SettingsRowItem(
                    icon = DsRoundedIcons.Hub,
                    tint = c.info,
                    title = "Paseo",
                    glyphTone = SettingsGlyphTone.CONNECTION,
                    leading = { ai.antigem.ui.components.BrandLogo(ai.antigem.ui.components.BrandMarks.PASEO, size = 24.dp) }
                ) { onNavigate(SettingsSection.PASEO) }
            )
        }
        val manageSummary = buildList {
            add(resources.getString(R.string.settings_active_count, enabledAgents.size + if (paseoEnabled) 1 else 0))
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
                resources.getString(R.string.settings_section_agent_team_subtitle),
                glyphTone = SettingsGlyphTone.CONNECTION
            ) { onNavigate(SettingsSection.AGENT_TEAM) }
        )
    }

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
            stringResource(R.string.settings_group_personal),
            stringResource(R.string.settings_group_agents),
            stringResource(R.string.settings_group_shared_defaults),
            stringResource(R.string.settings_group_web_dev),
            stringResource(R.string.settings_group_environment),
            stringResource(R.string.settings_group_tools),
            stringResource(R.string.settings_group_system)
        ),
        groups = listOf(
            // 1. Experience: Appearance, Chat & Notifications, Content Rendering (promoted to L1)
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
            // 2. Agents: active agents + unified Agent & ACP management hub
            activeAgentRows,
            // 3. Shared capabilities (strictly cross-agent public capabilities)
            listOf(
                row(SettingsSection.EXTENSIONS, DsIconKind.Extensions.vector, c.accentAlt, SettingsGlyphTone.SETTINGS),
                row(SettingsSection.GLOBAL_CONTEXT, DsRoundedIcons.Context, c.accentAlt, SettingsGlyphTone.SETTINGS),
                row(
                    SettingsSection.AGENT_MEMORY, DsRoundedIcons.Memory, c.accentAlt,
                    SettingsGlyphTone.DATA,
                    value = resources.getString(if (memoryEnabled) R.string.agclio_agent_enabled else R.string.agclio_agent_disabled)
                ),
                row(SettingsSection.SLASH_COMMANDS, DsRoundedIcons.Slash, c.accentAlt, SettingsGlyphTone.SETTINGS)
            ),
            // Standalone top-level Web Development entry
            listOf(
                row(
                    SettingsSection.WEB_PREVIEW,
                    DsRoundedIcons.Globe,
                    c.accentTeal,
                    SettingsGlyphTone.SETTINGS,
                    value = if (webPreviewSettings.agentMcpEnabled) "$webPreviewEnabledCount/7"
                    else resources.getString(R.string.agclio_agent_disabled),
                    valueColor = if (webPreviewSettings.agentMcpEnabled && webPreviewEnabledCount > 0) QuotaGreen else null
                )
            ),
            // 4. Runtime & Linux: Runtime/Executor/Distro download, Background Strategy, Terminal, Dev Toolchains, GitHub
            listOfNotNull(
                row(SettingsSection.SERVERS, DsIconKind.Runtime.vector, c.info, SettingsGlyphTone.CONNECTION, value = runtimeLabel),
                row(SettingsSection.APP_RUNTIME_STRATEGY, DsIconKind.Runtime.vector, c.accentAlt, SettingsGlyphTone.SYSTEM),
                row(
                    SettingsSection.TERMINAL,
                    DsIconKind.Terminal.vector,
                    c.accentIndigo,
                    SettingsGlyphTone.SETTINGS,
                    value = if (useSshTerminal || ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) "SSH" else stringResource(R.string.settings_local)
                ),
                row(SettingsSection.SHARED_TOOLS, DsRoundedIcons.Download, c.accentTeal, SettingsGlyphTone.SYSTEM),
                githubRow
            ),
            // 5. Device & Automation: Scheduled tasks, Android Automation, ADB & Shizuku
            listOfNotNull(
                deviceTools.localAutomations,
                deviceTools.automation,
                deviceTools.adb
            ),
            // 6. Storage & System
            listOfNotNull(
                row(
                    SettingsSection.PROJECT_CHECKPOINTS,
                    DsRoundedIcons.History,
                    c.info,
                    SettingsGlyphTone.DATA,
                    value = when (checkpointSettings?.mode) {
                        ai.antigem.data.checkpoint.CheckpointSettings.MODE_SELECTED -> resources.getString(R.string.settings_chosen_projects)
                        ai.antigem.data.checkpoint.CheckpointSettings.MODE_ALL -> resources.getString(R.string.claude_settings_screen_all_projects)
                        null -> null
                        else -> resources.getString(R.string.settings_off)
                    },
                    valueColor = if (checkpointSettings?.isOn == true) QuotaGreen else null
                ),
                row(SettingsSection.TOKEN_STATS, DsRoundedIcons.Usage, c.accentIndigo, SettingsGlyphTone.DATA, value = tokenStatsSummary),
                row(SettingsSection.STORAGE_MANAGEMENT, DsRoundedIcons.Storage, c.info, SettingsGlyphTone.DATA),
                if (isLocalToolsInstalled && !AuthPreferences.currentRemoteMode) {
                    row(SettingsSection.BACKUPS, DsRoundedIcons.BackupRestore, c.info, SettingsGlyphTone.DATA)
                } else null,
                row(SettingsSection.DATA_PROTECTION, DsRoundedIcons.Security, c.success, SettingsGlyphTone.SYSTEM),
                if (hasLegacyHistory) {
                    row(SettingsSection.AGENT_HISTORY, DsRoundedIcons.History, c.accentAlt, SettingsGlyphTone.DATA)
                } else null,
                SettingsRowItem(
                    DsIconKind.About.vector, c.accentAlt, resources.getString(SettingsSection.ABOUT.titleRes),
                    "v${ai.antigem.data.preferences.AppBuildConfig.versionName}",
                    glyphTone = SettingsGlyphTone.SYSTEM,
                    leading = { ai.antigem.ui.components.AppIconImage(contentDescription = null,
                        modifier = Modifier.size(24.dp).clip(RoundedCornerShape(AgclioDesign.radii.xs))) }
                ) { onNavigate(SettingsSection.ABOUT) }
            )
        )
    )
}

/** Antigravity's own page: its MCP servers, skills & plugins, and commands & permissions. */
@Composable
internal fun AntigravitySettingsMenu(
    securityManager: ai.antigem.data.agent.agy.AgySecuritySettingsManager,
    mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    cardBg: Color,
    header: (@Composable () -> Unit)? = null,
    onNavigate: (SettingsSection) -> Unit
) {
    val context = LocalContext.current
    val nativeSettings = usesNativeAgySettings()
    val acpPreferences = remember(context) { ai.antigem.data.agent.acp.AcpPreferences.get(context) }
    val fullAccess by acpPreferences.agyFullAccessState.collectAsStateWithLifecycle()
    LaunchedEffect(nativeSettings, securityManager) {
        if (!nativeSettings) securityManager.loadSecurityAndProjectSettings()
    }
    val hubSettings by securityManager.globalSecuritySettings.collectAsStateWithLifecycle()
    val commandAutoExecutionPolicy = hubSettings?.autoExecutionPolicy.orEmpty()
    val mcpServers = if (nativeSettings) emptyList() else mcpManager.mcpServers.collectAsStateWithLifecycle().value
    val mcpOrigin = if (nativeSettings) null else mcpManager.mcpReadOrigin.collectAsStateWithLifecycle().value
    val c = ai.antigem.theme.AppColors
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
    // the CLI row shows the installed version (like Claude Code's Account & CLI row)
    val cli by ai.antigem.data.remote.BridgeInfo.agyCli.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { if (cli == null) ai.antigem.data.remote.BridgeInfo.refreshAgyCli() }
    val (cliValue, cliColor) = when {
        cli == null -> null to null
        cli!!.installed -> cli!!.version.ifBlank { stringResource(R.string.claude_settings_screen_installed) } to QuotaGreen
        else -> stringResource(R.string.android_dev_screen_not_installed) to c.warning
    }
    val agyAccountState by ai.antigem.data.remote.AgyAccounts.state.collectAsStateWithLifecycle()
    val activeAgy = agyAccountState?.accounts?.firstOrNull { it.active }
    val agyHeroHeader: (@Composable () -> Unit) = {
        header?.invoke()
        ai.antigem.ui.agents.ProviderAccountHeroCard(
            agent = ai.antigem.domain.model.AgentKind.AGY,
            title = activeAgy?.name?.takeIf { it.isNotBlank() }
                ?: activeAgy?.email?.takeIf { it.isNotBlank() }
                ?: "Antigravity",
            subtitle = activeAgy?.email?.takeIf { it.isNotBlank() }
                ?: cliValue
                ?: stringResource(R.string.agclio_settings_not_connected),
            statusBadge = if (activeAgy != null) stringResource(R.string.claude_settings_screen_signed_in) else stringResource(R.string.agclio_settings_not_connected),
            statusTone = if (activeAgy != null) ai.antigem.ui.designsystem.DsStatusTone.SUCCESS else ai.antigem.ui.designsystem.DsStatusTone.WARNING,
            cardBg = cardBg,
            signedIn = activeAgy != null,
            showVerifiedBadge = activeAgy != null,
            avatarUrl = activeAgy?.avatarUrl,
            avatarEmail = activeAgy?.email.orEmpty(),
            avatarName = activeAgy?.name.orEmpty(),
            actionLabel = if (activeAgy == null) stringResource(SettingsSection.AGY_CLI.titleRes) else null,
            onAction = if (activeAgy == null) ({ onNavigate(SettingsSection.AGY_CLI) }) else null,
        )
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
                SettingsRowItem(DsRoundedIcons.Terminal, AppColors.info, stringResource(SettingsSection.AGY_CLI.titleRes), cliValue, cliColor,
                    glyphTone = SettingsGlyphTone.CONNECTION,
                    leading = { ai.antigem.ui.components.AgentBrandLogo(ai.antigem.domain.model.AgentKind.AGY, size = 24.dp) }
                ) { onNavigate(SettingsSection.AGY_CLI) }
            ),
            listOfNotNull(
                SettingsRowItem(DsRoundedIcons.Security, c.warning, stringResource(SettingsSection.COMMANDS.titleRes), policyValue, policyColor,
                    glyphTone = SettingsGlyphTone.SYSTEM
                ) {
                    onNavigate(SettingsSection.COMMANDS)
                },
                if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode && !nativeSettings) {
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
                if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode && !nativeSettings) {
                    SettingsRowItem(DsRoundedIcons.Code, c.accentTeal, stringResource(SettingsSection.AGY_HOOKS_RULES.titleRes),
                        glyphTone = SettingsGlyphTone.SYSTEM
                    ) { onNavigate(SettingsSection.AGY_HOOKS_RULES) }
                } else null,
                if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode && !nativeSettings) {
                    SettingsRowItem(DsRoundedIcons.Account, c.accentAlt, stringResource(SettingsSection.AGY_AGENTS.titleRes),
                        glyphTone = SettingsGlyphTone.SETTINGS
                    ) { onNavigate(SettingsSection.AGY_AGENTS) }
                } else null,
            )
        ),
        footer = {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                ai.antigem.ui.designsystem.DsSectionHeader(stringResource(R.string.settings_group_cloud))
                ai.antigem.ui.cloud.AgyCloudSettingsCard()
            }
        }
    )
}

/** The GitHub row, with the sign-in state. */
@Composable
internal fun rememberGitHubRow(onNavigate: (SettingsSection) -> Unit): SettingsRowItem? {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        ai.antigem.data.github.GitHubManager.init(context)
        if (ai.antigem.data.local.RuntimeEnvironments.current(context).isInstalled ||
            ai.antigem.data.preferences.AuthPreferences.currentRemoteMode
        ) {
            ai.antigem.data.github.GitHubManager.refreshIfStale()
        }
    }
    val gh by ai.antigem.data.github.GitHubManager.state.collectAsStateWithLifecycle()
    val c = ai.antigem.theme.AppColors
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
            ai.antigem.ui.components.BrandLogo(
                spec = ai.antigem.ui.components.BrandMarks.forProvider("github", "GitHub"),
                size = 22.dp,
                tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
            )
        }
    ) {
        onNavigate(SettingsSection.GITHUB)
    }
}

/** The ADB Connect and Android Automation rows of the main settings page, with their live state. */
internal class DeviceToolRows(
    val adb: SettingsRowItem,
    val automation: SettingsRowItem,
    val localAutomations: SettingsRowItem
)

@Composable
internal fun rememberDeviceToolRows(onNavigate: (SettingsSection) -> Unit): DeviceToolRows {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        ai.antigem.data.adb.AdbConnectManager.init(context)
        if (ai.antigem.data.local.RuntimeEnvironments.current(context).isInstalled ||
            ai.antigem.data.preferences.AuthPreferences.currentRemoteMode
        ) {
            ai.antigem.data.adb.AdbConnectManager.refresh()
        }
    }
    val adb by ai.antigem.data.adb.AdbConnectManager.state.collectAsStateWithLifecycle()
    val shellReady by ai.antigem.data.adb.LinuxShizukuBridge.ready.collectAsStateWithLifecycle()
    val connected = adb.connectedDevice
    val automationAllowed by AutomationControl.accessibilityRunning.collectAsStateWithLifecycle()
    val automationTasks by ai.antigem.data.automation.LocalAutomationScheduler.tasks.collectAsStateWithLifecycle()
    val enabledAutomations = automationTasks.count { it.enabled }
    val c = ai.antigem.theme.AppColors
    return DeviceToolRows(
        adb = SettingsRowItem(
            DsRoundedIcons.Device, c.accentTeal, stringResource(SettingsSection.ADB_CONNECT.titleRes),
            when {
                shellReady -> "Shizuku"
                connected != null -> stringResource(R.string.connection_status_connected)
                adb.adbInstalled == false -> stringResource(R.string.android_dev_screen_not_installed)
                else -> null
            },
            if (shellReady || connected != null) QuotaGreen else if (adb.adbInstalled == false) c.warning else null,
            glyphTone = SettingsGlyphTone.CONNECTION
        ) { onNavigate(SettingsSection.ADB_CONNECT) },
        automation = SettingsRowItem(
            DsRoundedIcons.Touch, c.accentAlt, stringResource(SettingsSection.ANDROID_AUTOMATION.titleRes),
            if (automationAllowed) stringResource(R.string.app_permissions_dialog_allowed) else stringResource(R.string.settings_off), if (automationAllowed) QuotaGreen else null,
            glyphTone = SettingsGlyphTone.SYSTEM
        ) { onNavigate(SettingsSection.ANDROID_AUTOMATION) },
        localAutomations = SettingsRowItem(
            DsRoundedIcons.Clock, c.info, stringResource(SettingsSection.LOCAL_AUTOMATIONS.titleRes),
            if (enabledAutomations > 0) "$enabledAutomations" else null,
            if (enabledAutomations > 0) QuotaGreen else null,
            glyphTone = SettingsGlyphTone.SYSTEM
        ) { onNavigate(SettingsSection.LOCAL_AUTOMATIONS) }
    )
}
