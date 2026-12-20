package ai.antigem.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Icon
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsPresetChip
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsEmptyState

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.data.skills.AgentSkillDto
import ai.antigem.data.agent.agy.AgyNativePluginManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import ai.antigem.data.skills.AgentSkillsClient
import ai.antigem.data.skills.RepoSkillsInspectResponse
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.dsStatusContentColor
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsTextField
import kotlinx.coroutines.launch

private fun toast(msg: String, ok: Boolean = true) =
    AppToastHelper.showToast(msg, if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)

@Composable
private fun PanelTitle(text: String) {
    DsSectionHeader(title = text)
}

@Composable
private fun PanelHint(text: String, modifier: Modifier = Modifier) {
    Text(text, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier)
}

/** What the plugin formats a repository holds mean for [agent], when it has no skills to add. */
private fun pluginHint(agent: AgentKind?, kinds: List<String>): String? {
    if (kinds.isEmpty()) return null
    return when (agent) {
        AgentKind.CLAUDE -> if ("claude-marketplace" in kinds) "此仓库是 Claude Code 插件市场：请在「插件 → 市场」中添加。" else null
        AgentKind.CODEX -> if ("codex-plugin" in kinds || "claude-marketplace" in kinds) "此仓库是插件市场：请在「插件 → 市场」中添加。" else null
        AgentKind.AGY -> if ("agy-plugin" in kinds || "claude-plugin" in kinds || "claude-marketplace" in kinds) "此仓库是一个插件：请在「插件」标签页中（从 GitHub）安装。" else null
        AgentKind.OPENCODE, AgentKind.DSH, null -> null
    }
}

/**
 * The skills of one agent's own skills folder: add skills from a GitHub repository (pick which ones), update the
 * ones that came from GitHub, remove any. The same for every agent; only the folder differs (the bridge knows it).
 * Not scrollable itself: put it in a scrolling column.
 */
@Composable
fun AgentSkillsPanel(agent: AgentKind, accent: Color, onChanged: () -> Unit = {}) {
    AgentSkillsContent(agent, accent, showAdd = true, showInstalled = true, onChanged = onChanged)
}

@Composable
internal fun AgentSkillsContent(agent: AgentKind?, accent: Color, showAdd: Boolean, showInstalled: Boolean, inventoryRevision: Int = 0, onChanged: () -> Unit = {}) {
    val context = LocalContext.current
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsState(initial = AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsState(initial = AuthPreferences.currentBridgeHttpUrl)
    key(agent, runtime.id, remote, endpoint) {
        val target = remember(runtime.id, remote, endpoint) {
            AgentSkillsClient.Target(if (remote) null else runtime.id, if (remote) endpoint.trimEnd('/') else null)
        }
        AgentSkillsScopedContent(agent, accent, showAdd, showInstalled, target, inventoryRevision, onChanged)
    }
}

@Composable
private fun AgentSkillsScopedContent(agent: AgentKind?, accent: Color, showAdd: Boolean, showInstalled: Boolean,
    skillsTarget: AgentSkillsClient.Target, inventoryRevision: Int, onChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    var skillQuery by remember(agent) { mutableStateOf("") }
    var skills by remember { mutableStateOf<List<AgentSkillDto>?>(null) }
    var dir by remember { mutableStateOf("") }
    var loadError by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    val busy = remember { mutableStateMapOf<String, String>() } // skill id → update | remove
    var confirmRemove by remember { mutableStateOf<AgentSkillDto?>(null) }

    var source by remember { mutableStateOf("") }
    var inspecting by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<Pair<String, RepoSkillsInspectResponse>?>(null) }
    var findError by remember { mutableStateOf<String?>(null) }
    // a repository AntiGem can't add by itself: (source, why) for the "Set up with AI" dialog
    var aiSetup by remember { mutableStateOf<Pair<String, String?>?>(null) }
    val picked = remember { mutableStateMapOf<String, Boolean>() } // repository path → add it
    var installing by remember { mutableStateOf(false) }

    suspend fun reload() {
        loading = true
        AgentSkillsClient.list(agent, skillsTarget)
            .onSuccess { skills = it.skills; dir = it.dir; loadError = null }
            .onFailure { loadError = it.message ?: "无法列出技能" }
        loading = false
    }
    LaunchedEffect(agent, inventoryRevision) { reload() }

    fun find() {
        val text = source.trim()
        if (text.isBlank() || inspecting || installing) return
        inspecting = true
        found = null
        findError = null
        scope.launch {
            val result = AgentSkillsClient.inspect(agent, text, skillsTarget)
            ensureActive()
            inspecting = false
            if (source.trim() != text) return@launch
            result
                .onSuccess { res ->
                    found = text to res
                    picked.clear()
                    res.skills.forEach { picked[it.path] = true }
                    // no skills, and no plugin this agent's Plugins page can take: an AI agent can set it up
                    if (res.skills.isEmpty() && pluginHint(agent, res.pluginKinds) == null) aiSetup = text to "它没有技能（没有 SKILL.md 所在文件夹）"
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    val why = it.message ?: "无法读取仓库"
                    findError = why
                    // a typo in the link is fixed by hand; anything else (private repository, GitHub limits…) an agent may manage
                    if (!why.startsWith("Use owner/repo") && !why.startsWith("Invalid")) aiSetup = text to why
                }
        }
    }

    var addSheetOpen by remember(agent) { mutableStateOf(false) }
    var expandedSkills by remember(agent) { mutableStateOf(setOf<String>()) }
    if (showAdd && showInstalled) DsSettingsGroup(1) {
        DsSettingsRow(
            title = "从 GitHub 添加技能",
            icon = DsRoundedIcons.Add,
            showChevron = true,
            onClick = { addSheetOpen = true }
        )
    }
    val addSkillBody: @Composable () -> Unit = {
    SettingsContentCard {
        PanelHint("输入仓库地址，选择包含 SKILL.md 的技能。")
        Spacer(Modifier.height(AgclioDesign.spacing.sm))
        Row(verticalAlignment = Alignment.CenterVertically) {
            DsTextField(
                value = source,
                onValueChange = {
                    if (source.trim() != it.trim()) {
                        found = null
                        picked.clear()
                    }
                    source = it
                    findError = null
                },
                singleLine = true,
                placeholder = "owner/repo 或 GitHub URL",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { find() }),
                modifier = Modifier.weight(1f),
                enabled = !installing
            )
            Spacer(Modifier.width(AgclioDesign.spacing.sm))
            DsButton(
                text = stringResource(R.string.agent_skills_panel_find),
                onClick = { find() },
                kind = DsButtonKind.PRIMARY,
                enabled = source.isNotBlank() && !inspecting && !installing,
                loading = inspecting
            )
        }
        if (inspecting) DsLoadingRow(label = stringResource(R.string.agclio_skills_inspecting))
        findError?.let {
            DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            if (agent != null) SetupWithAiLink(accent) { aiSetup = source.trim() to it }
        }

        found?.let { (inspectedSource, res) ->
            Spacer(Modifier.height(AgclioDesign.spacing.md))
            if (res.skills.isEmpty()) {
                Text("在 ${res.repo}" + (if (res.subpath.isNotBlank()) "/${res.subpath}" else "") + " 中未找到技能（没有包含 SKILL.md 的文件夹）。",
                    style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurface)
                pluginHint(agent, res.pluginKinds)?.let { PanelHint(it, Modifier.padding(top = AgclioDesign.spacing.xs)) }
                if (agent != null) SetupWithAiLink(accent) { aiSetup = inspectedSource to "它没有技能（没有 SKILL.md 所在文件夹）" }
            } else {
                val count = picked.values.count { it }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.agent_skills_panel_skill_in, res.skills.size.toString(), (if (res.skills.size == 1) "" else "s").toString(), res.repo.toString()), style = AgclioDesign.typography.sectionTitle, modifier = Modifier.weight(1f))
                    if (res.skills.size > 1) DsButton(
                        text = if (count < res.skills.size) stringResource(R.string.claude_providers_page_select_all) else stringResource(R.string.open_code_settings_screen_select_none),
                        onClick = {
                            val all = count < res.skills.size
                            res.skills.forEach { picked[it.path] = all }
                        },
                        kind = DsButtonKind.TEXT,
                        enabled = !installing,
                        minHeight = 36.dp
                    )
                }
                res.skills.forEach { s ->
                    DsHairlineDivider(Modifier.padding(vertical = AgclioDesign.spacing.xs))
                    Row(verticalAlignment = Alignment.Top) {
                        DsCheckbox(
                            checked = picked[s.path] == true,
                            onCheckedChange = { picked[s.path] = it },
                            enabled = !installing
                        )
                        Column(Modifier.weight(1f).padding(top = AgclioDesign.spacing.md)) {
                            Text(s.name, style = AgclioDesign.typography.rowTitle)
                            if (s.description.isNotBlank()) Text(s.description, style = AgclioDesign.typography.rowSubtitle, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(s.path.ifBlank { "（整个仓库）" } + if (s.id != s.path.substringAfterLast('/')) "  →  ${s.id}" else "",
                                style = AgclioDesign.typography.codeInline, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            when {
                                s.sameSource -> Text(stringResource(R.string.agent_skills_panel_already_added_adding_it_again_updates_it), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                s.exists -> Text(stringResource(R.string.agent_skills_panel_a_different_skill_named_is_installed_and, s.id.toString()), style = AgclioDesign.typography.rowSubtitle, color = dsStatusContentColor(DsStatusTone.WARNING))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(AgclioDesign.spacing.sm))
                DsActionPair(
                        secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                        onSecondary = { found = null },
                        secondaryEnabled = !installing,
                        primaryLabel = if (installing) stringResource(R.string.agent_skills_panel_adding)
                            else if (count == 1) stringResource(R.string.agent_skills_panel_add_1_skill)
                            else stringResource(R.string.agent_skills_panel_add_skills, count.toString()),
                        onPrimary = submit@{
                            val paths = res.skills.filter { picked[it.path] == true }.map { it.path }
                            if (installing || source.trim() != inspectedSource || paths.isEmpty()) return@submit
                            installing = true
                            scope.launch {
                                AgentSkillsClient.install(agent, inspectedSource, paths, replace = true, target = skillsTarget)
                                    .onSuccess { r ->
                                        val updated = r.replaced.size
                                        toast(buildString {
                                            append("已添加 ${r.installed.size} 个技能")
                                            if (updated > 0) append("（替换了 $updated 个）")
                                            append("。开始新对话即可使用。")
                                        })
                                        found = null
                                        source = ""
                                        reload()
                                        onChanged()
                                    }
                                    .onFailure { e ->
                                    toast(e.message ?: "无法添加技能", ok = false)
                                    aiSetup = inspectedSource to (e.message ?: "添加技能失败")
                                }
                                installing = false
                            }
                        },
                        primaryEnabled = count > 0 && !installing,
                        primaryLoading = installing
                )
            }
        }
    }
    }
    if (showAdd && !showInstalled) {
        addSkillBody()
    }
    if (showAdd && showInstalled && addSheetOpen) {
        SettingsSheet(
            title = "从 GitHub 添加技能",
            onDismiss = { if (!installing) addSheetOpen = false }
        ) {
            addSkillBody()
        }
    }

    // ---- the skills folder
    if (showInstalled) SettingsContentCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                PanelTitle("你的技能" + (skills?.let { "（${it.size}）" } ?: ""))
                // The storage path is secondary to the installed count.
            }
        }
        AgentCliPath(dir, title = "技能目录")
        if (!loading) loadError?.let {
            DsHintBanner(
                text = it,
                tone = DsStatusTone.DANGER
            )
        }
        val list = skills
        when {
            loading || (list == null && loadError == null) ->
                DsLoadingRow(label = stringResource(R.string.agclio_skills_loading))
            list != null && list.isEmpty() -> DsEmptyState(icon = DsRoundedIcons.Skills, title = "暂无已安装技能")
        }
        val query = skillQuery.trim()
        val visibleSkills = list.orEmpty().filter { it.name.contains(query, ignoreCase = true) }
        if (!list.isNullOrEmpty()) {
            DsSearchField(
                value = skillQuery,
                onValueChange = { skillQuery = it },
                placeholder = stringResource(R.string.settings_search_installed_skills),
                clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                modifier = Modifier.fillMaxWidth().padding(top = AgclioDesign.spacing.sm)
            )
            if (visibleSkills.isEmpty()) {
                PanelHint(stringResource(R.string.settings_search_no_skills), Modifier.padding(top = AgclioDesign.spacing.sm))
            }
        }
        visibleSkills.forEachIndexed { index, s ->
            if (index > 0) DsHairlineDivider()
            val op = busy[s.id]
            Column(Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.sm)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = s.name,
                            style = AgclioDesign.typography.rowTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = s.source?.repo ?: if (s.kind == "plugin") "插件" else "本地",
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (op != null) {
                        DsLoadingRow(label = stringResource(
                            when (op) {
                                "update" -> R.string.claude_settings_screen_updating
                                "assign" -> R.string.shared_tools_working
                                else -> R.string.claude_settings_screen_removing
                            }
                        ))
                    } else {
                        Box {
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = s.name,
                                onClick = { expandedSkills = expandedSkills + s.id },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            DsAnchoredPopup(
                                expanded = s.id in expandedSkills,
                                onDismissRequest = { expandedSkills = expandedSkills - s.id },
                                fitContent = true
                            ) {
                                if (s.source != null && !s.shared) {
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.agent_skills_panel_update_from_github)) },
                                        leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                        onClick = {
                                            expandedSkills = expandedSkills - s.id
                                            busy[s.id] = "update"
                                            scope.launch {
                                                AgentSkillsClient.update(agent, s.id, skillsTarget)
                                                    .onSuccess { toast("${s.name} 已更新。开始新对话即可使用。"); reload(); onChanged() }
                                                    .onFailure { toast(it.message ?: "无法更新 ${s.name}", ok = false) }
                                                busy.remove(s.id)
                                            }
                                        }
                                    )
                                    DsHairlineDivider()
                                }
                                DsActionItem(
                                    text = { Text(stringResource(R.string.browser_screen_remove), color = dsStatusContentColor(DsStatusTone.DANGER)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = dsStatusContentColor(DsStatusTone.DANGER)) },
                                    onClick = {
                                        expandedSkills = expandedSkills - s.id
                                        confirmRemove = s
                                    }
                                )
                            }
                        }
                    }
                }
                if (s.description.isNotBlank()) {
                    Text(
                        text = s.description,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                if (agent == null) {
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(top = AgclioDesign.spacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        // The local Skills service does not support assigning to DSH.
                        val targets = AgentKind.entries.filter { skillsTarget.remoteUrl != null || it != AgentKind.DSH }
                        targets.forEach { target ->
                            val enabled = AgentSkillsClient.agentId(target) in s.assigned
                            val label = when (target) {
                                AgentKind.CLAUDE -> "Claude Code"
                                AgentKind.CODEX -> "Codex"
                                AgentKind.AGY -> "Antigravity"
                                AgentKind.OPENCODE -> "OpenCode"
                                AgentKind.DSH -> "DeepSeek Harness"
                            }
                            DsPresetChip(
                                label = label,
                                selected = enabled,
                                enabled = busy[s.id] == null,
                                onClick = {
                                    if (busy[s.id] == null) {
                                        busy[s.id] = "assign"
                                        scope.launch {
                                            AgentSkillsClient.assignShared(target, s.id, !enabled, target = skillsTarget)
                                                .onSuccess { reload(); onChanged() }
                                                .onFailure { toast(it.message ?: "无法修改技能分配", ok = false) }
                                            busy.remove(s.id)
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
        if (!list.isNullOrEmpty()) PanelHint("添加、更新或移除后，新对话生效。")
    }

    if (agent != null) aiSetup?.let { (src, why) -> SetupWithAiDialog(src, agent, why) { aiSetup = null } }

    confirmRemove?.let { s ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_providers_page_remove, s.name.toString()),
            message = "这将删除文件夹 ${s.path}" + if (s.source == null) "。它不是从 GitHub 添加的，无法重新下载。" else "。",
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                confirmRemove = null
                busy[s.id] = "remove"
                scope.launch {
                    AgentSkillsClient.remove(agent, s.id, skillsTarget)
                        .onSuccess { toast("${s.name} 已移除"); reload(); onChanged() }
                        .onFailure { toast(it.message ?: "无法移除 ${s.name}", ok = false) }
                    busy.remove(s.id)
                }
            },
            onDismiss = { confirmRemove = null },
            destructive = true
        )
    }
}

@Composable
internal fun AgentSkillsSubPage(agent: AgentKind?, accent: Color, title: String, addOnly: Boolean = false,
    manageOnly: Boolean = false, onDismiss: () -> Unit) {
    SettingsSubPage(title = title, onBack = onDismiss,
        titleLeading = if (agent != null) { @Composable { ai.antigem.ui.components.AgentBrandLogo(agent, size = 24.dp) } } else null
    ) {
        AgentSkillsContent(agent, accent, showAdd = !manageOnly, showInstalled = !addOnly)
    }
}

/**
 * Install through the documented AGY CLI repository interface for local root URLs.
 * Local branch/subfolder installs stage the exact selection for the same native CLI.
 */
@Composable
fun AgyGitHubPluginDialog(accent: Color, onInstalled: () -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { AgyNativePluginManager(context) }
    var source by remember { mutableStateOf("") }
    var installing by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    fun install() {
        if (source.isBlank() || installing) return
        installing = true
        output = null
        scope.launch {
            val input = source.trim()
            val result = if (AuthPreferences.isRemoteEndpoint()) {
                // Remote Go backend remains compatible.
                // Never retry a native request through another backend after dispatch.
                AgentSkillsClient.installAgyPlugin(input)
            } else {
                runCatching { manager.installRepository(input) }.onSuccess {
                    AgentSkillsClient.notifyChanged(AgentKind.AGY)
                }
            }
            result.onFailure { if (it is CancellationException) throw it }
                .onSuccess {
                    failed = false
                    output = it.ifBlank { "已安装。" }
                    toast("插件已安装。开始新对话即可使用。")
                    onInstalled()
                }
                .onFailure {
                    failed = true
                    output = it.message ?: "agy 无法安装它"
                }
            installing = false
        }
    }
    val finished = output != null && !failed
    DsConfirmDialog(
        title = stringResource(R.string.agent_skills_panel_install_a_plugin_from_github),
        confirmLabel = if (finished) stringResource(R.string.browser_screen_done) else stringResource(R.string.claude_settings_screen_install),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { if (finished) onDismiss() else install() },
        onDismiss = { if (!installing) onDismiss() },
        confirmEnabled = finished || (source.isNotBlank() && !installing)
    ) {
        Column {
            PanelHint("Antigravity 或 Claude Code 插件（或 Claude Code 市场，会安装其中全部插件）：owner/repo 或 github.com 链接。由 agy 自带的安装器添加，等同于 `agy plugin install`。")
            Spacer(Modifier.height(AgclioDesign.spacing.md))
            DsTextField(
                value = source,
                onValueChange = { source = it },
                singleLine = true,
                enabled = !installing,
                placeholder = stringResource(R.string.agent_skills_panel_owner_repo_or_github_com_link),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { install() }),
                modifier = Modifier.fillMaxWidth()
            )
            if (installing) DsLoadingRow(label = stringResource(R.string.agclio_skills_installing))
            output?.let {
                Spacer(Modifier.height(AgclioDesign.spacing.md))
                DsGroupedCard {
                    Text(it, style = AgclioDesign.typography.codeBlock,
                        color = if (failed) dsStatusContentColor(DsStatusTone.DANGER) else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(AgclioDesign.spacing.sm).fillMaxWidth())
                }
            }
        }
    }
}


