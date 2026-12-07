package ai.antigem.ui.settings

import ai.antigem.data.agent.agy.AgyNativeConfigKind as Kind
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

@Composable
internal fun AgyNativeExtensionsScreen() {
    var tab by remember { mutableStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        DsSlidingSelector(
            options = listOf(DsSegmentOption(0, "扩展"), DsSegmentOption(1, "插件"), DsSegmentOption(2, "Agent")),
            selected = tab, onSelect = { tab = it }, equalWidth = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsDesign.PageGutter, vertical = 8.dp)
        )
        Box(Modifier.weight(1f)) {
            when (tab) {
                0 -> AgyNativeCustomizationsScreen()
                1 -> AgyNativePluginsScreen()
                else -> AgyNativeAgentDefinitionsScreen()
            }
        }
    }
}

@Composable
private fun AgyNativeCustomizationsScreen() {
    val context = LocalContext.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    val project by IdeDaemonManager.activeProject.collectAsState()
    val projectPath = project?.path?.takeIf { it.isNotBlank() }
    key(runtime.id, projectPath) {
        var workspaceScope by remember { mutableStateOf(false) }
        val workspace = if (workspaceScope) projectPath else null
        var selected by remember(workspace) { mutableStateOf<AgyNativeConfigTarget?>(null) }
        var adding by remember(workspace) { mutableStateOf<Kind?>(null) }
        var name by remember(workspace) { mutableStateOf("") }
        var revision by remember(workspace) { mutableIntStateOf(0) }
        var inventory by remember(workspace) { mutableStateOf<Map<Kind, List<String>>>(emptyMap()) }
        var errors by remember(workspace) { mutableStateOf<Map<Kind, String>>(emptyMap()) }
        var busy by remember(workspace) { mutableStateOf(true) }
        val namedKinds = if (workspace != null) listOf(Kind.SKILL, Kind.RULE, Kind.AGENT_MD, Kind.AGENT_DIR_MD)
            else listOf(Kind.SKILL, Kind.CLI_SKILL, Kind.LEGACY_SKILL, Kind.RULE, Kind.CLI_RULE, Kind.AGENT_MD, Kind.AGENT_DIR_MD)
        val fixedKinds = if (workspace != null) listOf(Kind.AGENTS_MD, Kind.GEMINI_MD, Kind.HOOKS,
            Kind.SKILLS_MANIFEST, Kind.RULES_MANIFEST, Kind.MCP)
            else listOf(Kind.AGENTS_MD, Kind.GEMINI_MD, Kind.CONFIG_AGENTS_MD, Kind.CONFIG_GEMINI_MD,
                Kind.HOOKS, Kind.SKILLS_MANIFEST, Kind.RULES_MANIFEST)
        LaunchedEffect(workspace, revision, selected) {
            if (selected != null) return@LaunchedEffect
            busy = true
            inventory = emptyMap()
            errors = emptyMap()
            try {
                for (kind in namedKinds) {
                    try {
                        inventory = inventory + (kind to manager.listNames(kind, workspace))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        errors = errors + (kind to (failure.message ?: "读取失败"))
                    }
                }
            } finally { busy = false }
        }
        val target = selected
        if (target != null) {
            Column(Modifier.fillMaxSize()) {
                DsSettingsGroup(1) {
                    DsSettingsRow(title = target.name ?: target.kind.title, subtitle = "返回原生扩展列表",
                        onClick = { selected = null })
                }
                Box(Modifier.weight(1f)) { AgyNativeConfigScreen(target.kind, target) }
            }
        } else {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
                verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
                DsSlidingSelector(
                    options = listOf(DsSegmentOption(false, "全局"), DsSegmentOption(true, "当前工作区", enabled = projectPath != null)),
                    selected = workspaceScope, onSelect = { if (!it || projectPath != null) workspaceScope = it },
                    equalWidth = true, modifier = Modifier.fillMaxWidth()
                )
                if (workspace != null) Text(workspace, style = MaterialTheme.typography.bodySmall)
                else if (projectPath == null) DsHintBanner(text = "未选择工作区")
                DsHintBanner(text = "仅展示官方标准目录内的直接文件。内置组件、插件、父目录和额外发现清单的实际加载结果由 AGY 决定。可在原生终端使用 /skills 和 /hooks 核查。")
                DsSettingsGroup(1) {
                    DsSettingsRow(title = "刷新原生目录", icon = DsRoundedIcons.Refresh,
                        enabled = !busy, onClick = { revision++ })
                }
                if (busy) DsLoadingRow(label = "正在读取原生目录…")
                for (kind in namedKinds) {
                    DsSectionHeader(kind.title)
                    val names = inventory[kind]
                    errors[kind]?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    if (names != null) {
                        if (!busy && names.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Folder, title = "该目录暂无文件", kind = DsEmptyStateKind.INLINE)
                        DsSettingsGroup(names.size + 1) { index ->
                            if (index == names.size) DsSettingsRow(title = when { kind.skill -> "新建 Skill"; kind.agentDefinition -> "新建 Agent"; else -> "新建 Rule" },
                                icon = DsRoundedIcons.Add, enabled = !busy, onClick = { adding = kind; name = "" })
                            else DsSettingsRow(title = names[index], showChevron = true,
                                onClick = { selected = AgyNativeConfigTarget(kind, names[index], workspace) })
                        }
                    }
                }
                DsSectionHeader("原生配置文件")
                DsSettingsGroup(fixedKinds.size) { index ->
                    val kind = fixedKinds[index]
                    DsSettingsRow(title = kind.title, showChevron = true,
                        onClick = { selected = AgyNativeConfigTarget(kind, workspace = workspace) })
                }
            }
        }
        adding?.let { kind ->
            val value = name.trim()
            val valid = AgyNativeConfigTarget.validName(value) &&
                (!kind.skill || value.matches(Regex("[a-z0-9][a-z0-9-]{0,127}"))) &&
                inventory[kind]?.contains(value) == false
            DsConfirmDialog(title = when { kind.skill -> "新建 Skill"; kind.agentDefinition -> "新建 Agent"; else -> "新建 Rule" },
                message = "只在选定官方目录创建文件，实际保存前可以编辑内容。",
                confirmLabel = "编辑", dismissLabel = "取消", confirmEnabled = valid,
                onDismiss = { adding = null }, onConfirm = {
                    adding = null
                    selected = AgyNativeConfigTarget(kind, value, workspace)
                }, content = { DsTextField(value = name, onValueChange = { name = it }, label = "名称（不含文件扩展名）", placeholder = "例如 code-review", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())) })
        }
    }
}


/** Read-only native inventory; never selects a custom primary agent. */
@Composable
private fun AgyNativeAgentDefinitionsScreen() {
    val context = LocalContext.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    val project by IdeDaemonManager.activeProject.collectAsState()
    val projectPath = project?.path?.takeIf { it.isNotBlank() }
    key(runtime.id, projectPath) {
        var workspaceScope by remember { mutableStateOf(projectPath != null) }
        val workspace = if (workspaceScope) projectPath else null
        var revision by remember { mutableIntStateOf(0) }
        var busy by remember(workspace) { mutableStateOf(true) }
        var output by remember(workspace) { mutableStateOf<String?>(null) }
        var error by remember(workspace) { mutableStateOf<String?>(null) }
        LaunchedEffect(workspace, revision) {
            busy = true
            output = null
            error = null
            try {
                output = manager.listAgentDefinitions(workspace)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "无法读取官方 Agent 定义。"
            } finally {
                busy = false
            }
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
            DsSlidingSelector(
                options = listOf(DsSegmentOption(false, "主目录"), DsSegmentOption(true, "当前工作区", enabled = projectPath != null)),
                selected = workspaceScope, onSelect = { if (!it || projectPath != null) workspaceScope = it },
                equalWidth = true, modifier = Modifier.fillMaxWidth()
            )
            DsHintBanner(text = "由官方 agy agents 命令返回可用 Agent 定义。不调用模型，不启动自定义 Agent；运行中的子 Agent 由当前会话事件和原生 /agents 面板管理。")
            DsSettingsGroup(1) {
                DsSettingsRow(title = "刷新官方 Agent 列表", icon = DsRoundedIcons.Refresh,
                    enabled = !busy, onClick = { revision++ })
            }
            if (busy) DsLoadingRow(label = "正在读取 AGY CLI…")
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            output?.let { value ->
                if (value.isBlank()) {
                    if (!busy) DsEmptyState(icon = DsRoundedIcons.Account, title = "CLI 未返回定义内容", kind = DsEmptyStateKind.INLINE)
                } else DsGroupedCard {
                    Text(value, modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
