package com.agclio.ui.settings

import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.core.resources.R
import com.agclio.data.agent.claude.ClaudeConfigManager
import com.agclio.data.agent.codex.CodexSessionFacade
import com.agclio.data.agent.dsh.DshChatBackend
import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.opencode.OpenCodeSessionFacade
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.skills.AgentSkillsClient
import com.agclio.domain.model.AgentKind
import com.agclio.ui.codex.CodexPluginEntry
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.settings.marketplace.ExternalPluginSourceSheet
import com.agclio.ui.settings.marketplace.SkillsInstallSheetRequest
import com.agclio.ui.settings.marketplace.SkillsRepoInstallBottomSheet
import com.agclio.ui.settings.marketplace.UnifiedExtensionsPlaza
import com.agclio.ui.settings.marketplace.plazaToast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Discovery backs onto the two existing inventories, not another set of management views. */
@Composable
internal fun ExtensionDiscoveryScreen(
    mcpManager: SharedMcpManager,
    claude: ClaudeConfigManager?,
    codex: CodexSessionFacade?,
    openCode: OpenCodeSessionFacade?,
    enabledAgents: Set<AgentKind>,
    dsh: DshChatBackend?,
    onOpenMcp: () -> Unit,
    onOpenSkills: () -> Unit,
    onOpenPlugins: (AgentKind) -> Unit,
    onOpenCodexSource: (CodexPluginEntry.Source) -> Unit,
) {
    val context = LocalContext.current
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }
        .collectAsStateWithLifecycle(initialValue = AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl
        .collectAsStateWithLifecycle(initialValue = AuthPreferences.currentBridgeHttpUrl)
    val hubUrl by auth.agyHubUrl
        .collectAsStateWithLifecycle(initialValue = AuthPreferences.currentHubUrl)
    val codexRemote = AuthPreferences.isRemoteEndpoint(remote, endpoint, hubUrl)
    val openCodexSource = { source: String ->
        onOpenCodexSource(CodexPluginEntry.Source(source, runtime.id, codexRemote, endpoint))
    }
    val skillsTarget = remember(runtime.id, remote, endpoint) {
        AgentSkillsClient.Target(
            runtimeId = if (remote) null else runtime.id,
            remoteUrl = if (remote) endpoint.trimEnd('/') else null
        )
    }

    key(skillsTarget, enabledAgents) {
        var pluginSourceOpen by rememberSaveable { mutableStateOf(false) }
        var pluginSourceBusy by remember { mutableStateOf(false) }
        var discoveryBusy by remember { mutableStateOf(false) }
        var searchOpen by rememberSaveable { mutableStateOf(false) }
        var skillInstallSheet by remember { mutableStateOf<SkillsInstallSheetRequest?>(null) }
        val pluginSourceAvailable = canAddNativePluginSource(claude != null, codex != null, enabledAgents)

        SettingsTopBarActions {
            DsTopBarIconButton(
                icon = if (searchOpen) DsRoundedIcons.Close else DsRoundedIcons.Search,
                contentDescription = stringResource(R.string.shared_mcp_search_extensions),
                onClick = { searchOpen = !searchOpen },
            )
            if (pluginSourceAvailable) {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Add,
                    contentDescription = stringResource(R.string.ext_plaza_plugins_add_source),
                    enabled = !discoveryBusy && !pluginSourceBusy,
                    onClick = { pluginSourceOpen = true },
                )
            }
        }

        SettingsPageBody {
            UnifiedExtensionsPlaza(
                mcpManager = mcpManager,
                claude = claude,
                codexAvailable = codex != null,
                openCode = openCode,
                enabledAgents = enabledAgents,
                dsh = dsh,
                skillsTarget = skillsTarget,
                onInspectSkillRepo = { skillInstallSheet = it },
                onOpenPlugins = onOpenPlugins,
                onOpenCodexSource = openCodexSource,
                onNavigateToInstalled = onOpenMcp,
                onNavigateToInstalledSkills = onOpenSkills,
                searchOpen = searchOpen,
                onBusyChanged = { discoveryBusy = it },
            )
        }

        if (pluginSourceAvailable && pluginSourceOpen) {
            ExternalPluginSourceSheet(
                skillsTarget = skillsTarget,
                claude = claude,
                codexAvailable = codex != null,
                enabledAgents = enabledAgents,
                onOpenCodexSource = openCodexSource,
                onDismiss = { pluginSourceOpen = false },
                onBusyChanged = { pluginSourceBusy = it },
            )
        }

        skillInstallSheet?.let { req ->
            SkillsRepoInstallBottomSheet(
                request = req,
                skillsTarget = skillsTarget,
                onDismiss = { skillInstallSheet = null },
                onInstalled = { count ->
                    plazaToast(context.getString(R.string.ext_plaza_skills_installed_toast, count), ok = true)
                    skillInstallSheet = null
                    onOpenSkills()
                }
            )
        }
    }
}
