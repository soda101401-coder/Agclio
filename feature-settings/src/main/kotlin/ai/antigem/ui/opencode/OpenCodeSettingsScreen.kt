package ai.antigem.ui.opencode

import ai.antigem.ui.settings.AgentSettingsStatusHeader
import androidx.compose.foundation.layout.navigationBarsPadding
import ai.antigem.ui.designsystem.DsSectionHeader

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.settings.AgentCliPath
import ai.antigem.ui.settings.AgentModeSetting
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.designsystem.DsConfirmDialog
import androidx.compose.material.icons.outlined.Download
import ai.antigem.theme.AgclioDesign

import ai.antigem.ui.agents.agentStatusColor
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.SettingsRowItem
import ai.antigem.ui.designsystem.SettingsRowList



import ai.antigem.core.resources.R
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.rememberSettingsOperation
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.agent.opencode.OpenCodeCustomModel
import ai.antigem.data.agent.opencode.OpenCodeCustomProvider
import ai.antigem.data.agent.opencode.OpenCodeState
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarks
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import androidx.compose.foundation.layout.Box

/** A built-inn OpenCode provider (integration) and the saved connections the user made for it. */
private data class Integration(val id: String, val name: String, val keyLogin: Boolean, val envNames: List<String>, val connections: List<Pair<String, String>>)

private fun toast(msg: String, ok: Boolean = true) =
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
fun OpenCodeSettingsGroup(backend: OpenCodeChatBackend, cardBg: Color, header: (@Composable () -> Unit)? = null, onOpen: (OpenCodeSettingsPage) -> Unit) {
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val connected by backend.connectedProviders.collectAsState()
    val models by backend.availableModels.collectAsState()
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
    SettingsRowList(
        cardBg = cardBg,
        header = header,
        groupLabels = listOf(
            stringResource(R.string.settings_group_account_service),
            "权限与扩展"
        ),
        groups = listOf(
            listOf(
                row(OpenCodeSettingsPage.SERVER, DsRoundedIcons.Server,
                    if (state == OpenCodeState.READY) status?.version ?: state.label else state.label,
                    agentStatusColor(state)),
                row(OpenCodeSettingsPage.PROVIDERS, DsRoundedIcons.Model,
                    connected.size.takeIf { it > 0 }?.let { "已连接 $it 个" } ?: endpoints?.takeIf { it > 0 }?.let { "已配置 $it 个自定义服务" } ?: models.size.takeIf { it > 0 }?.let { "$it 个可选模型" })
            ),
            listOf(
                row(OpenCodeSettingsPage.DEFAULTS, DsRoundedIcons.Settings),
                row(OpenCodeSettingsPage.MCP, DsRoundedIcons.Mcp, mcp?.takeIf { it > 0 }?.let { "$it 个服务" }),
                row(OpenCodeSettingsPage.SKILLS, DsRoundedIcons.Skills),
                row(OpenCodeSettingsPage.INSTRUCTIONS, DsRoundedIcons.File)
            )
        )
    )
}

/** The runtime catalogue is distinct from the installed SKILL.md file inventory. */
@Composable
private fun OpenCodeRegisteredSkills(backend: OpenCodeChatBackend, inventoryRevision: Int) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val project by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsState()
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val remote = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    val endpoint = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl
    val directory = project?.path?.removePrefix("file://")?.takeIf { it.startsWith("/") }?.let {
        if (remote) it else ai.antigem.data.local.RuntimeEnvironments.projectPathForCurrent(context, it)
    }
    val state by backend.state.collectAsState()
    var expanded by remember(backend, runtime.id, endpoint, directory) { mutableStateOf(false) }
    var skills by remember(backend, runtime.id, endpoint, directory) { mutableStateOf<List<Pair<String, String>>?>(null) }
    var failure by remember(backend, runtime.id, endpoint, directory) { mutableStateOf<String?>(null) }
    var loading by remember(backend, runtime.id, endpoint, directory) { mutableStateOf(true) }

    LaunchedEffect(backend, runtime.id, endpoint, directory, state, inventoryRevision) {
        loading = true
        failure = null
        skills = null
        try {
            val location = backend.client.mcpLocation(directory)
            val registered = backend.client.get("/skill", location).getOrThrow().obj()?.a("data")
                ?: error("OpenCode 未返回技能目录。")
            skills = registered.mapNotNull { entry ->
                val item = entry.obj() ?: return@mapNotNull null
                val id = item.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                id to item.str("description").orEmpty()
            }.sortedBy { it.first.lowercase() }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            failure = e.message ?: "无法读取原生技能。"
        } finally {
            loading = false
        }
    }
    SettingsContentCard {
        DsSectionHeader("OpenCode 已注册技能", subtitle = directory ?: "服务默认工作区")
        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        if (loading) Text("正在读取 OpenCode 技能目录…", style = AgclioDesign.typography.rowSubtitle)
        skills?.let { entries ->
            if (entries.isEmpty()) Text("当前未返回已注册技能。", style = AgclioDesign.typography.rowSubtitle)
            else {
                DsButton(text = if (expanded) "收起技能（${entries.size}）" else "查看技能（${entries.size}）",
                    kind = DsButtonKind.TEXT, onClick = { expanded = !expanded })
                if (expanded) entries.forEachIndexed { index, (id, description) ->
                    if (index > 0) DsHairlineDivider()
                    Text(id, style = AgclioDesign.typography.rowTitle)
                    if (description.isNotBlank()) Text(description, style = AgclioDesign.typography.rowSubtitle)
                }
            }
        }
        Text("此处显示 OpenCode 原生注册结果；实际加载仍由当前 Agent 的权限和策略决定。下方仅管理已导入的技能文件。",
            style = AgclioDesign.typography.rowSubtitle)
    }
}

/** One page of Settings → OpenCode. */
@Composable
fun OpenCodeSettingsScreen(
    backend: OpenCodeChatBackend,
    page: OpenCodeSettingsPage = OpenCodeSettingsPage.SERVER,
    mcpConversation: ai.antigem.domain.model.Conversation? = null
) {
    if (page == OpenCodeSettingsPage.SKILLS) {
        var skillRevision by remember(backend) { mutableStateOf(0) }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OpenCodeNativePluginsPanel(backend)
            OpenCodeRegisteredSkills(backend, skillRevision)
            ai.antigem.ui.settings.AgentSkillsPanel(ai.antigem.domain.model.AgentKind.OPENCODE, AppColors.primary,
                onChanged = { skillRevision++ })
        }
        return
    }
    val scope = rememberCoroutineScope()
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val settingsContext = androidx.compose.ui.platform.LocalContext.current
    val activeProject by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsState()
    val settingsRuntime by remember(settingsContext) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(settingsContext) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(settingsContext))
    val settingsAuth = remember(settingsContext) { ai.antigem.data.preferences.AuthPreferences.getInstance(settingsContext) }
    val settingsRemote by remember(settingsAuth) { settingsAuth.observeRemoteMode() }.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val settingsEndpoint by settingsAuth.agyBridgeHttpUrl.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    val permissionDirectory = activeProject?.path?.removePrefix("file://")?.takeIf { it.isNotBlank() }?.let {
        if (settingsRemote) it else ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(settingsContext, settingsRuntime, it)
    }
    val models by backend.availableModels.collectAsState()
    var customs by remember { mutableStateOf<List<OpenCodeCustomProvider>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var restarting by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<OpenCodeCustomProvider?>(null) }

    suspend fun reload() {
        loading = true
        try {
            when (page) {
                OpenCodeSettingsPage.SERVER -> backend.refreshStatus()
                OpenCodeSettingsPage.DEFAULTS -> backend.refreshModels()
                OpenCodeSettingsPage.PROVIDERS -> backend.client.customProviders()
                    .onSuccess { customs = it }
                    .onFailure { customs = emptyList(); toast(it.message ?: "无法读取自定义 Provider", ok = false) }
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
    val observedJob by backend.cliJob.collectAsState()
    val job = observedJob?.takeIf { ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() }
    val context = androidx.compose.ui.platform.LocalContext.current
    val selectedJob by remember(settingsRuntime.id) { ai.antigem.data.local.LocalCliJobs.observeJob(settingsRuntime.id, "opencode") }.collectAsState(initial = null)
    val nativeJobsAvailable = ai.antigem.data.local.LocalCliJobs.available(androidx.compose.ui.platform.LocalContext.current)
    val nativeJob = selectedJob?.takeIf { it.runtimeId == settingsRuntime.id && nativeJobsAvailable }
    val jobRunning = nativeJob?.running ?: (job?.running == true)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        // ---- server
        if (page == OpenCodeSettingsPage.SERVER) {
            SettingsContentCard {
                AgentSettingsStatusHeader(
                    agent = ai.antigem.domain.model.AgentKind.OPENCODE,
                    title = "OpenCode",
                    status = listOfNotNull(
                        if (status?.running == true) stringResource(R.string.agent_secondary_running) else state.label,
                        status?.version
                    ).joinToString(" · "),
                    statusColor = agentStatusColor(state)
                )
            }
            ai.antigem.ui.designsystem.DsSectionHeader(stringResource(R.string.agent_secondary_service_actions))
            SettingsContentCard {
                if (nativeJobsAvailable || state == OpenCodeState.NOT_INSTALLED || state == OpenCodeState.READY) {
                    Spacer(Modifier.height(10.dp))
                    val managedVersion = if (nativeJobsAvailable) ai.antigem.ui.settings.managedCliVersion("opencode", settingsRuntime.id,
                        nativeJob?.inventoryRevision ?: 0L) else null
                    val installed = status?.installed == true || managedVersion != null
                    if (installed) {
                        ai.antigem.ui.settings.AgentCliUpdateAction("opencode", settingsRuntime, managedVersion?.takeUnless { it == "已安装" } ?: status?.version,
                            enabled = !jobRunning && !restarting && status?.starting != true, busy = jobRunning, revision = nativeJob?.inventoryRevision ?: job?.exit_code) {
                            backend.startCliJob("update")
                        }
                    } else {
                        AgentSettingAction(stringResource(R.string.open_code_settings_screen_install_opencode), DsRoundedIcons.Download,
                            enabled = !jobRunning && !restarting && status?.starting != true, busy = jobRunning) {
                            backend.startCliJob("install")
                        }
                    }
                }
                ai.antigem.ui.settings.AgentCliJobFeedback(job?.kind, jobRunning, job?.exit_code, job?.log.orEmpty(), agent = "opencode", local = nativeJob)
                status?.error?.takeIf { state != OpenCodeState.READY || status?.running == false }?.let {
                    Spacer(Modifier.height(6.dp))
                    DsHintBanner(text = it, tone = DsStatusTone.DANGER)
                }
                if (state == OpenCodeState.READY ||
                    (nativeJobsAvailable && status?.installed == true &&
                        state in setOf(OpenCodeState.INACTIVE, OpenCodeState.OFFLINE, OpenCodeState.ERROR))) {
                    var confirmRestart by remember(settingsRuntime.id, settingsEndpoint) { mutableStateOf(false) }
                    val action = stringResource(if (status?.running == true) R.string.open_code_settings_screen_restart_opencode else R.string.open_code_settings_screen_start_opencode)
                    val restart = {
                        restarting = true
                        backend.restartServer { err ->
                            restarting = false
                            if (err == null) toast("OpenCode 已重启") else toast("无法重启：$err", ok = false)
                        }
                        Unit
                    }
                    AgentSettingAction(action, DsRoundedIcons.Refresh, enabled = !restarting && !jobRunning, busy = restarting) {
                        if (status?.running == true) confirmRestart = true else restart()
                    }
                    if (confirmRestart) DsConfirmDialog(title = action,
                        message = stringResource(R.string.open_code_settings_screen_running_replies_stop_when_opencode_restarts),
                        confirmLabel = action, dismissLabel = stringResource(R.string.accounts_ui_cancel),
                        onConfirm = { confirmRestart = false; restart() }, onDismiss = { confirmRestart = false })
                }
            }
            AgentCliPath(status?.binary, popup = true)
        }

        if (page == OpenCodeSettingsPage.SERVER) {
            OpenCodeDefaultShellPanel(backend.client, serviceReady = state == OpenCodeState.READY || status?.running == true)
            OpenCodeNativePtyPanel(backend.client)
            OpenCodeNativeImportPanel(backend)
        }

        // ---- defaults
        if (page == OpenCodeSettingsPage.DEFAULTS) {
            val optionsFlow = remember(backend, settingsRuntime.id, settingsRemote, settingsEndpoint) {
                backend.observeDefaultChatOptions()
            }
            val options by optionsFlow.collectAsState(initial = emptyList())
            ai.antigem.ui.components.AgentCapabilitySettings(options, backend::selectDefaultChatOption)
            androidx.compose.runtime.key(settingsRuntime.id, settingsRemote, settingsEndpoint, permissionDirectory) {
                OpenCodeSavedPermissionsPanel(backend, permissionDirectory)
            }
        }

        // ---- built-in providers: accounts and signing in
        if (page == OpenCodeSettingsPage.PROVIDERS) OpenCodeProvidersPage(backend)

        // ---- custom endpoints
        // ---- manual: any OpenAI- / Anthropic-compatible API by its address (on the same page as the providers)
        if (page == OpenCodeSettingsPage.PROVIDERS) SettingsContentCard {
            var menuCustomId by remember { mutableStateOf<String?>(null) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.open_code_settings_screen_manual), style = AgclioDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                DsButton(
                    text = stringResource(R.string.open_code_settings_screen_add_manually),
                    onClick = { editing = OpenCodeCustomProvider() },
                    kind = DsButtonKind.SECONDARY,
                    leadingIcon = DsRoundedIcons.Add,
                    minHeight = 34.dp
                )
            }
            customs.forEach { p ->
                val customMark = remember(p.name, p.base_url) { BrandMarks.forProvider(p.name, p.base_url) }
                DsHairlineDivider(Modifier.padding(vertical = 8.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (customMark != null) {
                        BrandLogo(spec = customMark, size = 22.dp, tone = BrandLogoTone.BrandColor)
                    } else {
                        Icon(DsRoundedIcons.Cloud, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(p.name, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${if (p.kind == "anthropic") "Anthropic" else "OpenAI"} 兼容 · ${p.models.size} 个模型" +
                                (p.api_key_hint?.let { " · 密钥 $it" } ?: if (p.has_api_key) " · 已设密钥" else ""),
                            style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Text(p.base_url, style = AgclioDesign.typography.codeInline, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Box {
                        DsIconButton(
                            icon = DsRoundedIcons.More,
                            label = "${p.name} 更多操作",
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
                                text = { Text(stringResource(R.string.browser_screen_remove), color = AppColors.danger) },
                                leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                onClick = {
                                    menuCustomId = null
                                    scope.launch {
                                        backend.client.deleteCustomProvider(p.id)
                                            .onSuccess { toast("${p.name} 已移除"); backend.refreshModels() }
                                            .onFailure { toast("无法移除：${it.message}", ok = false) }
                                        reload()
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
        if (page == OpenCodeSettingsPage.INSTRUCTIONS) {
            ai.antigem.ui.settings.NativeInstructionsSection(
                agent = ai.antigem.domain.model.AgentKind.OPENCODE,
                workspace = activeProject?.path,
            )
        }
        if (page == OpenCodeSettingsPage.MCP) OpenCodeMcpPage(backend, mcpConversation, permissionDirectory)
        Spacer(Modifier.height(24.dp))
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


/** Which of a provider's models the list shows. */
private enum class ModelFilter(val label: String) { ALL("全部"), ADDED("已添加"), IMAGES("图片"), REASONING("推理") }

/**
 * Adding or editing a custom provider. Nearly full screen: an endpoint can list hundreds of models (OpenRouter has over
 * 400), so they sit in a lazy list with search, filters and select all / none, and each added model has its chips.
 */
@Composable
private fun CustomProviderDialog(backend: OpenCodeChatBackend, initial: OpenCodeCustomProvider, onDismiss: () -> Unit, onSaved: () -> Unit) {
    val scope = rememberCoroutineScope()
    val isNew = initial.id.isBlank()
    var name by remember { mutableStateOf(initial.name) }
    var kind by remember { mutableStateOf(initial.kind.ifBlank { "openai" }) }
    var baseUrl by remember { mutableStateOf(initial.base_url) }
    var apiKey by remember { mutableStateOf("") }
    // the models that will be saved, by id
    val models = remember { mutableStateMapOf<String, OpenCodeCustomModel>().apply { initial.models.forEach { put(it.id, it) } } }
    var fetched by remember { mutableStateOf<List<OpenCodeCustomModel>>(emptyList()) }
    var newModel by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ModelFilter.ALL) }
    var fetching by remember { mutableStateOf(false) }
    var hasFetched by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // every model the list can show: the endpoint's, then the saved or hand-added ones it does not list
    val rows by remember {
        derivedStateOf {
            val fetchedIds = fetched.mapTo(HashSet()) { it.id }
            fetched + models.values.filter { it.id !in fetchedIds }.sortedBy { it.id.lowercase() }
        }
    }
    val shown by remember {
        derivedStateOf {
            val q = query.trim()
            rows.filter { m ->
                val cur = models[m.id] ?: m
                (q.isEmpty() || m.id.contains(q, true) || m.name?.contains(q, true) == true) && when (filter) {
                    ModelFilter.ALL -> true
                    ModelFilter.ADDED -> models.containsKey(m.id)
                    ModelFilter.IMAGES -> cur.images
                    ModelFilter.REASONING -> cur.reasoning
                }
            }
        }
    }

    fun fetch() {
        fetching = true
        error = null
        scope.launch {
            backend.client.fetchModels(kind, baseUrl.trim(), apiKey.trim(), initial.id)
                .onSuccess { list ->
                    fetched = list.distinctBy { it.id }
                    when {
                        list.isEmpty() -> error = "该端点没有列出任何模型。"
                        // nothing chosen yet (a new provider): every model the endpoint lists is on; untick the unwanted ones
                        isNew && models.isEmpty() && !hasFetched -> fetched.forEach { models[it.id] = it }
                        // Saved and manually edited capabilities remain authoritative on refresh.
                        else -> fetched.forEach { f ->
                            models[f.id]?.let { o ->
                                models[f.id] = o.copy(
                                    context_length = o.context_length?.takeIf { it > 0 } ?: f.context_length,
                                    max_output_tokens = o.max_output_tokens?.takeIf { it > 0 } ?: f.max_output_tokens,
                                    detected = f.detected ?: o.detected
                                )
                            }
                        }
                    }
                    if (list.isNotEmpty()) hasFetched = true
                }
                .onFailure { error = it.message }
            fetching = false
        }
    }

    fun save() {
        saving = true
        error = null
        scope.launch {
            backend.client.saveCustomProvider(
                initial.copy(
                    name = name.trim(), kind = kind, base_url = baseUrl.trim(), api_key = apiKey.trim().ifBlank { null },
                    models = models.values.sortedBy { it.id.lowercase() }
                )
            ).onSuccess { toast("已保存 ${it.name}"); onSaved() }
                .onFailure { error = it.message }
            saving = false
        }
    }

    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    ai.antigem.ui.settings.SettingsSubPage(
        title = if (isNew) "添加自定义服务商" else "编辑 ${initial.name}",
        onBack = { if (!saving) onDismiss() },
        onSave = { save() },
        canSave = !saving && name.isNotBlank() && baseUrl.isNotBlank() && models.isNotEmpty(),
        scrollContent = false
    ) {
                error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                    contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg)
                ) {
                    item(key = "fields") {
                        val detectedMark = remember(name, baseUrl) { BrandMarks.forProvider(name, baseUrl) }
                        SettingsContentCard {
                            if (detectedMark != null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    BrandLogo(spec = detectedMark, size = 20.dp, tone = BrandLogoTone.BrandColor)
                                    Text(
                                        text = name.ifBlank { "自定义服务商" },
                                        style = AgclioDesign.typography.rowTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            DsTextField(
                                value = name,
                                onValueChange = { name = it },
                                label = "服务商名称",
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = "例如 Ollama / DeepSeek / 自建网关",
                                colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                            )
                            ai.antigem.ui.designsystem.DsSlidingSelector(
                                options = remember {
                                    listOf(
                                        ai.antigem.ui.designsystem.DsSegmentOption("openai", "OpenAI 兼容"),
                                        ai.antigem.ui.designsystem.DsSegmentOption("anthropic", "Anthropic")
                                    )
                                },
                                selected = kind,
                                onSelect = { kind = it },
                                equalWidth = true,
                                contentPadding = PaddingValues(3.dp),
                                itemSpacing = 4.dp,
                                itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                                minItemHeight = 36.dp,
                                textStyle = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            )
                            DsTextField(
                                value = baseUrl,
                                onValueChange = { baseUrl = it },
                                label = stringResource(R.string.claude_providers_page_base_url),
                                placeholder = if (kind == "anthropic") "https://api.example.com/v1" else "http://localhost:11434/v1",
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                modifier = Modifier.fillMaxWidth()
                            )
                            DsPasswordField(
                                value = apiKey,
                                onValueChange = { apiKey = it },
                                label = if (!isNew && initial.has_api_key) "API 密钥（留空保留${initial.api_key_hint ?: "已保存的密钥"}）" else "API 密钥（本地服务可留空）",
                                showDescription = "显示",
                                hideDescription = "隐藏",
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    item(key = "models-header") {
                        SettingsContentCard {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = if (models.isEmpty()) "模型" else "模型 · 已选 ${models.size}",
                                    style = AgclioDesign.typography.rowTitle,
                                    modifier = Modifier.weight(1f)
                                )
                                DsButton(
                                    text = if (fetching) "获取中…" else "拉取模型",
                                    onClick = { fetch() },
                                    kind = DsButtonKind.SECONDARY,
                                    enabled = baseUrl.isNotBlank() && !fetching,
                                    loading = fetching,
                                    leadingIcon = DsRoundedIcons.Refresh,
                                    minHeight = 34.dp
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                DsTextField(
                                    value = newModel,
                                    onValueChange = { newModel = it },
                                    placeholder = "手动输入模型 ID，例如 deepseek-chat",
                                    modifier = Modifier.weight(1f)
                                )
                                DsButton(
                                    text = "添加",
                                    kind = DsButtonKind.PRIMARY,
                                    enabled = newModel.trim().isNotBlank(),
                                    minHeight = 40.dp,
                                    onClick = {
                                        val id = newModel.trim()
                                        if (id.isNotBlank() && !models.containsKey(id)) models[id] = OpenCodeCustomModel(id)
                                        newModel = ""
                                    }
                                )
                            }
                            if (rows.isNotEmpty()) {
                                if (rows.size > 8) {
                                    DsSearchField(
                                        value = query,
                                        onValueChange = { query = it },
                                        placeholder = "搜索 ${rows.size} 个模型",
                                        clearDescription = "清除",
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                Row(
                                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    ModelFilter.entries.forEach { f ->
                                        val n = when (f) {
                                            ModelFilter.ALL -> rows.size
                                            ModelFilter.ADDED -> models.size
                                            ModelFilter.IMAGES -> rows.count { (models[it.id] ?: it).images }
                                            ModelFilter.REASONING -> rows.count { (models[it.id] ?: it).reasoning }
                                        }
                                        DsPresetChip(selected = filter == f, onClick = { filter = f }, label = "${f.label} · $n")
                                    }
                                }
                                val allShownAdded = shown.isNotEmpty() && shown.all { models.containsKey(it.id) }
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        if (shown.size != rows.size) "筛选结果 ${shown.size} / ${rows.size}" else "共 ${rows.size} 个模型",
                                        style = AgclioDesign.typography.rowSubtitle, color = dim, modifier = Modifier.weight(1f)
                                    )
                                    DsButton(
                                        text = if (allShownAdded) "取消全选" else "全选当前",
                                        kind = DsButtonKind.TEXT,
                                        enabled = shown.isNotEmpty(),
                                        onClick = {
                                            if (allShownAdded) shown.forEach { models.remove(it.id) }
                                            else shown.forEach { if (!models.containsKey(it.id)) models[it.id] = it }
                                        }
                                    )
                                }
                            }
                        }
                    }
                    items(shown, key = { it.id }) { m ->
                        ProviderModelRow(
                            model = m,
                            added = models[m.id],
                            onToggle = { if (models.containsKey(m.id)) models.remove(m.id) else models[m.id] = m },
                            onChange = { models[it.id] = it }
                        )
                    }
                    if (rows.isNotEmpty() && shown.isEmpty()) item(key = "none") {
                        Text("没有匹配的模型", style = AgclioDesign.typography.rowSubtitle, color = dim, modifier = Modifier.padding(vertical = 12.dp))
                    }
                }
    }
}

/** One model of a custom provider: ticked = added; an added one shows its capability chips. */
@Composable
private fun ProviderModelRow(model: OpenCodeCustomModel, added: OpenCodeCustomModel?, onToggle: () -> Unit, onChange: (OpenCodeCustomModel) -> Unit) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val cur = added ?: model
    val modelMark = remember(model.id, model.name) { BrandMarks.forModel(model.id, model.name.orEmpty()) }
    SettingsContentCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                .clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            DsCheckbox(checked = added != null, onCheckedChange = { onToggle() })
            if (modelMark != null) {
                BrandLogo(spec = modelMark, size = 20.dp, tone = BrandLogoTone.BrandColor)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val title = model.name?.takeIf { it.isNotBlank() && it != model.id }
                Text(title ?: model.id, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val facts = listOfNotNull(
                    model.id.takeIf { title != null },
                    cur.context_length?.takeIf { it > 0 }?.let { "${it / 1000}K" },
                    if (added == null) "图片".takeIf { cur.images } else null,
                    if (added == null) "推理".takeIf { cur.reasoning } else null,
                    if (added == null) "无工具".takeIf { cur.no_tools } else null
                )
                if (facts.isNotEmpty()) {
                    Text(facts.joinToString(" · "), style = AgclioDesign.typography.rowSubtitle, color = dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (added != null) {
            ModelCapabilityChips(added, onChange, Modifier.padding(start = 34.dp))
        }
    }
}

/** What a custom model can do, as chips the user turns on and off; [onChange] gets the changed model. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelCapabilityChips(model: OpenCodeCustomModel, onChange: (OpenCodeCustomModel) -> Unit, modifier: Modifier = Modifier) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CapabilityChip("图片", DsRoundedIcons.Image, model.images) { onChange(model.copy(images = it)) }
        CapabilityChip("推理", DsRoundedIcons.Reasoning, model.reasoning) { onChange(model.copy(reasoning = it)) }
        CapabilityChip("工具", DsRoundedIcons.Wrench, !model.no_tools) { onChange(model.copy(no_tools = !it)) }
    }
}

@Composable
private fun CapabilityChip(label: String, icon: ImageVector, on: Boolean, onToggle: (Boolean) -> Unit) {
    DsPresetChip(
        label = label,
        selected = on,
        onClick = { onToggle(!on) },
        leadingIcon = icon
    )
}


/** OpenCode owns shell selection. Read and mutate only the current authenticated server. */
private data class OpenCodeShellChoice(val path: String, val name: String, val acceptable: Boolean)
private data class OpenCodeShellSettings(val selected: String?, val options: List<OpenCodeShellChoice>)

private suspend fun readOpenCodeShellSettings(
    client: ai.antigem.data.agent.opencode.OpenCodeBridgeClient,
    location: ai.antigem.data.agent.opencode.OpenCodeBridgeClient.McpLocation
): OpenCodeShellSettings {
    fun rows(response: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonArray {
        val payload = (response as? kotlinx.serialization.json.JsonObject)?.get("data") ?: response
        return payload as? kotlinx.serialization.json.JsonArray ?: error("OpenCode 未返回有效的 Shell 配置。")
    }
    val options = rows(client.get("/config/shell", location).getOrThrow()).map { row ->
        val option = row as? kotlinx.serialization.json.JsonObject ?: error("无效的 Shell 条目。")
        val path = (option["path"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() } ?: error("Shell 路径缺失。")
        val name = (option["name"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content ?: path
        val acceptable = (option["acceptable"] as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeUnless { it.isString }?.content == "true"
        OpenCodeShellChoice(path, name, acceptable)
    }.distinctBy { it.path }
    val layers = rows(client.get("/config", location).getOrThrow())
    // OpenCode 2 returns config layers from lowest to highest priority.
    val selected = layers.mapNotNull { row ->
        val info = (row as? kotlinx.serialization.json.JsonObject)?.get("info") as? kotlinx.serialization.json.JsonObject
        (info?.get("shell") as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    }.lastOrNull()
    return OpenCodeShellSettings(selected, options)
}

@Composable
private fun OpenCodeDefaultShellPanel(
    client: ai.antigem.data.agent.opencode.OpenCodeBridgeClient,
    serviceReady: Boolean = true
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }
        .collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    val scope = rememberCoroutineScope()
    var location by remember(client, runtime.id, remote, endpoint) {
        mutableStateOf<ai.antigem.data.agent.opencode.OpenCodeBridgeClient.McpLocation?>(null)
    }
    var settings by remember(client, runtime.id, remote, endpoint) { mutableStateOf<OpenCodeShellSettings?>(null) }
    val pageOperation = rememberSettingsOperation(client, runtime.id, remote, endpoint)
    val busy by pageOperation.busy
    var failure by remember(client, runtime.id, remote, endpoint) { mutableStateOf<String?>(null) }

    fun runSelection(value: String?, change: Boolean) {
        val previous = location
        val previousSettings = settings
        pageOperation.launch(scope, onStart = { failure = null }) {
            try {
                val target = client.mcpLocation(null)
                if (target.isNative && !target.isNativeConnected) error("请先启动当前环境的 OpenCode 服务。")
                if (change) {
                    check(previous == target && previousSettings != null) { "OpenCode 连接已变化，请刷新后重试。" }
                    check(value == null || previousSettings.options.any { it.path == value && it.acceptable }) {
                        "当前 Shell 不可用，请刷新后重试。"
                    }
                    client.api("PATCH", "/experimental/config", buildJsonObject {
                        put("shell", value?.let { kotlinx.serialization.json.JsonPrimitive(it) }
                            ?: kotlinx.serialization.json.JsonNull)
                    }, target).getOrThrow()
                }
                val confirmed = readOpenCodeShellSettings(client, target)
                check(client.mcpLocation(null) == target) { "OpenCode 连接已变化，请刷新。" }
                location = target
                settings = confirmed
                if (change && confirmed.selected != value) {
                    failure = "Shell 配置已提交，但生效值与选择不同，请检查 OpenCode 配置优先级。"
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                location = null
                settings = null
                failure = if (change) "无法确认 Shell 修改结果，请刷新：${error.message.orEmpty()}"
                    else error.message ?: "当前 OpenCode 版本未提供可读取的 Shell 设置。"
            }
        }
    }

    LaunchedEffect(client, runtime.id, remote, endpoint, serviceReady) {
        if (serviceReady) {
            runSelection(null, false)
        } else {
            location = null
            settings = null
            failure = null
        }
    }

    SettingsContentCard {
        Text("默认 Shell", style = AgclioDesign.typography.rowTitle)
        Text("OpenCode 命令使用的 Shell · 由当前服务管理", style = AgclioDesign.typography.rowSubtitle)
        if (busy && settings == null) DsLoadingRow(label = "正在读取默认 Shell…")
        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
        settings?.let { current ->
            Text("当前：${current.selected ?: "自动"}", style = AgclioDesign.typography.rowSubtitle)
            DsButton(text = "自动选择", kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth(), enabled = !busy && current.selected != null,
                onClick = { runSelection(null, true) })
            current.options.forEach { option ->
                DsButton(text = "${option.name} · ${option.path}",
                    kind = DsButtonKind.SECONDARY, modifier = Modifier.fillMaxWidth(),
                    enabled = !busy && option.acceptable && current.selected != option.path,
                    onClick = { runSelection(option.path, true) })
            }
        }
        if (settings == null && failure == null && !busy) {
            Text("读取当前服务实际支持的 Shell，不改变 Agclio 终端或其他 Agent 的配置。",
                style = AgclioDesign.typography.rowSubtitle)
        }
    }
}

@Composable
private fun OpenCodeNativeImportPanel(backend: OpenCodeChatBackend) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var nativeImportReview by remember(backend) {
        mutableStateOf<OpenCodeChatBackend.NativeImportReview?>(null)
    }
    var nativeImportBusy by remember(backend) { mutableStateOf(false) }
    val nativeImportPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !nativeImportBusy) {
            nativeImportBusy = true
            scope.launch {
                try {
                    val text = withContext(Dispatchers.IO) {
                        val limit = 16 * 1024 * 1024
                        val stream = context.contentResolver.openInputStream(uri) ?: error("无法打开归档文件。")
                        stream.use { input ->
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                require(output.size() + count <= limit) { "归档超过 16 MiB 上限。" }
                                output.write(buffer, 0, count)
                            }
                            output.toByteArray().toString(Charsets.UTF_8)
                        }
                    }
                    nativeImportReview = backend.prepareNativeImport(text).getOrThrow()
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    toast(failure.message ?: "无法读取 OpenCode 归档。", ok = false)
                } finally {
                    nativeImportBusy = false
                }
            }
        }
    }

    nativeImportReview?.let { review ->
        DsConfirmDialog(
            title = "导入 OpenCode 原生会话",
            message = "目标项目：${review.directory}\n会话：${review.title.ifBlank { review.id }}\n消息记录：${review.messageCount}" +
                (review.parentId?.let { "\n需要先导入父会话：$it" } ?: "") +
                (if (review.carriesPermissions) "\n归档含会话权限配置，仅导入可信来源。" else "") +
                "\n脱敏文本无法还原，工作区文件及快照不随会话恢复。已有同 ID 会话不会覆盖。",
            confirmLabel = "导入",
            dismissLabel = "取消",
            confirmEnabled = !nativeImportBusy,
            onDismiss = { nativeImportReview = null },
            onConfirm = {
                nativeImportReview = null
                if (!nativeImportBusy) {
                    nativeImportBusy = true
                    scope.launch {
                        try {
                            backend.confirmNativeImport(review).getOrThrow()
                            toast("原生会话已导入，正在刷新历史。")
                        } catch (failure: Exception) {
                            if (failure is kotlinx.coroutines.CancellationException) throw failure
                            toast("导入未确认：${failure.message}。请检查历史，不会自动重试。", ok = false)
                        } finally {
                            nativeImportBusy = false
                        }
                    }
                }
            }
        )
    }

    SettingsContentCard {
        Text("导入原生会话", style = AgclioDesign.typography.rowTitle)
        Text(
            "从 OpenCode 导出的 JSON 归档文件导入历史会话，不覆盖已有同 ID 会话。",
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        AgentSettingAction(
            title = "导入 OpenCode 会话",
            icon = DsRoundedIcons.Upload,
            enabled = !nativeImportBusy && nativeImportReview == null,
            busy = nativeImportBusy
        ) {
            nativeImportPicker.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
        }
    }
}
