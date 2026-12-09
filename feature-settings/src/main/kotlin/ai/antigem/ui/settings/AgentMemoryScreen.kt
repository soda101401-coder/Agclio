package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsLoadingRow

import ai.antigem.ui.designsystem.DsGroupedCard

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.theme.AntiGemDesign

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings → Chat → Agent memory & history: read/manage preserved historical memories and saved chats
 * Native Agents own learning; explicitly distributed shared notes are read on demand.
 */
@Composable
fun AgentMemoryScreen(onOpenHistory: (() -> Unit)? = null, onOpenClaudeMemory: (() -> Unit)? = null, onOpenCodexMemory: (() -> Unit)? = null) {
    val storageScope = ai.antigem.ui.components.observedPersistenceStorageScope()
    key(storageScope) {
        AgentMemoryScopedScreen(storageScope, onOpenHistory, onOpenClaudeMemory, onOpenCodexMemory)
    }
}

@Composable
private fun AgentMemoryScopedScreen(storageScope: String,
    onOpenHistory: (() -> Unit)?, onOpenClaudeMemory: (() -> Unit)?, onOpenCodexMemory: (() -> Unit)?) {
    val changes by AgentMemory.changes.collectAsState()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    var reload by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var memories by remember { mutableStateOf<List<MemoryBridgeClient.Memory>>(emptyList()) }

    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<MemoryBridgeClient.SearchResult?>(null) }

    var publishProject by remember { mutableStateOf<String?>(null) }

    // A memory with a blank id is a new one.
    var editing by remember { mutableStateOf<MemoryBridgeClient.Memory?>(null) }

    LaunchedEffect(changes, reload) {
        loading = true
        val r = MemoryBridgeClient.list(storageScope)
        ensureActive()
        r.onSuccess { (_, list) -> memories = list; loadError = null }
            .onFailure {
                loadError = it.message ?: "连不上桥接服务。"
                // Retain the last display for context, but never treat it as a fresh inventory.
            }
        loading = false
    }

    LaunchedEffect(query, changes) {
        val q = query.trim()
        if (q.isEmpty()) {
            results = null; searchError = null; searching = false
            return@LaunchedEffect
        }
        searching = true
        delay(300)
        val r = MemoryBridgeClient.search(q, scope = storageScope)
        ensureActive()
        r.onSuccess { results = it; searchError = null }
            .onFailure { searchError = it.message ?: "搜索失败。" }
        searching = false
    }

    val activeProject by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsState()
    val knownProjects = remember(memories, activeProject?.path) {
        (memories.filter { it.isProject && it.project.isNotBlank() }.map { it.project } +
            listOfNotNull(activeProject?.path?.takeIf { it.startsWith("/") && it != "/" })).distinct()
            .sortedBy { it.trimEnd('/').substringAfterLast('/').lowercase() }
    }

    val publishing = publishProject
    if (publishing != null) {
        if (loading || loadError != null) {
            Column(Modifier.fillMaxSize().padding(AntiGemDesign.spacing.screenHorizontal)) {
                DsSettingsGroup(1) { DsSettingsRow(title = "返回公共记忆", onClick = { publishProject = null }) }
                if (loading) DsLoadingRow("正在读取完整记忆列表…")
                else {
                    DsHintBanner(text = loadError.orEmpty(), tone = DsStatusTone.DANGER)
                    DsButton(text = "重新读取记忆", onClick = { reload++ })
                }
            }
        } else {
            key(publishing, storageScope) {
                ProjectMemoryIndexPanel(publishing, memories, storageScope) { publishProject = null }
            }
        }
        return
    }

    val context = androidx.compose.ui.platform.LocalContext.current
    val acpPreferences = remember(context) { ai.antigem.data.agent.acp.AcpPreferences.get(context) }
    val autoInjectMemoryMcp by acpPreferences.memoryMcpAutoInjectState.collectAsState()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remoteMode by remember(auth) { auth.observeRemoteMode() }
        .collectAsState(initial = AuthPreferences.currentRemoteMode)
    val bridgeUrl by auth.agyBridgeHttpUrl.collectAsState(initial = AuthPreferences.currentBridgeHttpUrl)
    val hubUrl by auth.agyHubUrl.collectAsState(initial = AuthPreferences.currentHubUrl)
    val remoteEndpoint = AuthPreferences.isRemoteEndpoint(remoteMode, bridgeUrl, hubUrl)
    val mcpEndpoint = bridgeUrl.trimEnd('/') + "/api/mcp/memory"
    var mcpCopied by remember(mcpEndpoint, remoteEndpoint) { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(AntiGemDesign.spacing.screenHorizontal)) {
        DsSettingsGroup(if (remoteEndpoint) 1 else 2) { index ->
            if (index == 0) {
                val toggle: ((Boolean) -> Unit)? = if (remoteEndpoint) null else { checked ->
                    if (!AuthPreferences.isRemoteEndpoint()) acpPreferences.memoryMcpAutoInject = checked
                }
                DsSettingsRow(
                    title = stringResource(R.string.agent_memory_screen_mcp_auto_attach),
                    subtitle = stringResource(
                        if (remoteEndpoint) R.string.agent_memory_screen_mcp_remote_unavailable
                        else R.string.agent_memory_screen_mcp_local_description
                    ),
                    icon = DsRoundedIcons.Hub,
                    showChevron = false,
                    trailing = {
                        DsSwitch(
                            checked = !remoteEndpoint && autoInjectMemoryMcp,
                            onCheckedChange = toggle,
                            enabled = !remoteEndpoint
                        )
                    },
                    onClick = toggle?.let { set -> { set(!autoInjectMemoryMcp) } }
                )
            } else {
                DsSettingsRow(
                    title = stringResource(R.string.agent_memory_screen_mcp_address),
                    subtitle = mcpEndpoint,
                    icon = DsRoundedIcons.Copy,
                    trailingText = stringResource(
                        if (mcpCopied) R.string.agent_memory_screen_mcp_copied else R.string.agent_memory_screen_mcp_copy
                    ),
                    showChevron = false,
                    onClick = {
                        if (!AuthPreferences.isRemoteEndpoint() && AuthPreferences.currentBridgeHttpUrl == bridgeUrl) {
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(mcpEndpoint))
                            mcpCopied = true
                        }
                    }
                )
            }
        }
        Spacer(Modifier.height(AntiGemDesign.spacing.md))
        if (onOpenHistory != null) {
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = stringResource(R.string.agent_memory_screen_saved_chats),
                    icon = DsRoundedIcons.History, showChevron = true, onClick = onOpenHistory
                )
            }
        }

        if (onOpenClaudeMemory != null) {
            Spacer(Modifier.height(AntiGemDesign.spacing.md))
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = "Claude Code 原生记忆",
                    subtitle = "查看原生指令、自动记忆及复制到公共项目记忆",
                    icon = DsRoundedIcons.Memory,
                    showChevron = true,
                    onClick = onOpenClaudeMemory
                )
            }
        }

        if (onOpenCodexMemory != null) {
            Spacer(Modifier.height(AntiGemDesign.spacing.md))
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = "Codex 原生记忆",
                    subtitle = "原生记忆状态与当前会话摘要",
                    icon = DsRoundedIcons.Memory,
                    showChevron = true,
                    onClick = onOpenCodexMemory
                )
            }
        }

        if (!ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() &&
            !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode && !loading && loadError == null) {
            Spacer(Modifier.height(AntiGemDesign.spacing.md))
            DsSettingsGroup(1) {
                DsSettingsRow(title = "全局知识分发", subtitle = "选择记忆，按 Agent 发布原生索引",
                    icon = DsRoundedIcons.Memory, showChevron = true, onClick = { publishProject = "" })
            }
        }
        if (!ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() &&
            !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode && !loading && loadError == null && knownProjects.isNotEmpty()) {
            Spacer(Modifier.height(AntiGemDesign.spacing.md))
            GroupHeader("项目知识分发", "公共及各 Agent 原生索引")
            DsSettingsGroup(knownProjects.size) { index ->
                val project = knownProjects[index]
                DsSettingsRow(title = project, icon = DsRoundedIcons.Memory, showChevron = true,
                    onClick = { publishProject = project })
            }
        }

        // ----- the memories -----
        Spacer(Modifier.height(22.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.agent_memory_screen_memories), style = AntiGemDesign.typography.rowTitle)
            }
            DsButton(
                text = stringResource(R.string.browser_screen_add),
                onClick = { editing = MemoryBridgeClient.Memory() },
                kind = DsButtonKind.TEXT,
                leadingIcon = DsRoundedIcons.Add,
                minHeight = 36.dp
            )
        }
        if (loading || searching) DsLoadingRow(stringResource(R.string.bridge_ui_checking))
        Spacer(Modifier.height(AntiGemDesign.spacing.sm))
        DsSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.agent_memory_screen_search_memories_and_past_chats),
            clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(4.dp))

        if (query.isNotBlank()) {
            searchError?.let { ErrorText(it) }
            results?.let { r ->
                val chats = r.history
                if (r.memories.isEmpty() && chats.isEmpty() && !searching) {
                    Text(stringResource(R.string.agent_memory_screen_nothing_found), style = AntiGemDesign.typography.rowSubtitle, color = muted, modifier = Modifier.padding(vertical = 8.dp))
                }
                if (r.memories.isNotEmpty()) {
                    GroupHeader("记忆", null)
                    DsSettingsGroup(r.memories.size) { index ->
                        val m = r.memories[index]
                        MemoryCard(m, onClick = { editing = m })
                    }
                }
                if (chats.isNotEmpty()) {
                    GroupHeader("过往聊天", "打开「已保存聊天」即可编辑或移除")
                    chats.forEach { h ->
                        HistoryCard(h)
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        } else {
            loadError?.let { err ->
                ErrorText(err)
                DsButton(
                    text = stringResource(R.string.checkpoint_restore_sheet_try_again),
                    onClick = { reload++ },
                    kind = DsButtonKind.TEXT,
                    minHeight = 36.dp
                )
            }
            if (memories.isEmpty() && !loading && loadError == null) {
                DsEmptyState(icon = DsRoundedIcons.Memory, title = stringResource(R.string.agclio_chat_no_memories))
            }

            val always = memories.filter { it.isAlways }.sortedByDescending { it.updated }
            val global = memories.filter { !it.isAlways && !it.isProject }.sortedByDescending { it.updated }
            val projects = memories.filter { !it.isAlways && it.isProject }
                .groupBy { it.projectDir.ifBlank { it.project } }
                .values
                .map { group -> group.sortedByDescending { it.updated } }
                .sortedBy { it.first().projectName.lowercase() }

            if (always.isNotEmpty()) {
                GroupHeader("固定记忆", "旧版自动注入已停用，可手动管理")
                DsSettingsGroup(always.size) { index ->
                    val m = always[index]
                    MemoryCard(m, onClick = { editing = m })
                }
            }
            if (global.isNotEmpty()) {
                GroupHeader("全局", "公共知识 · 不自动发送")
                DsSettingsGroup(global.size) { index ->
                    val m = global[index]
                    MemoryCard(m, onClick = { editing = m })
                }
            }
            projects.forEach { group ->
                val first = group.first()
                GroupHeader("项目：${first.projectName.ifBlank { "未知" }}", first.project.ifBlank { null })
                DsSettingsGroup(group.size) { index ->
                    val m = group[index]
                    MemoryCard(m, onClick = { editing = m })
                }
            }

        }
        Spacer(Modifier.height(24.dp))
    }

    editing?.let { m ->
        MemoryEditor(storageScope = storageScope, 
            memory = m,
            knownProjects = knownProjects,
            onDone = { editing = null },
            onOpenDistribution = if (m.id.isNotBlank() && (!m.isProject || m.project.isNotBlank()) &&
                !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() &&
                !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                { editing = null; publishProject = if (m.isProject) m.project else "" }
            } else null,
            onDismiss = { editing = null }
        )
    }
}

@Composable
private fun GroupHeader(title: String, subtitle: String?) {
    Spacer(Modifier.height(14.dp))
    DsSectionHeader(title)
    if (!subtitle.isNullOrBlank()) {
        Text(
            subtitle, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun ErrorText(text: String) {
    DsHintBanner(text = text, tone = DsStatusTone.DANGER, modifier = Modifier.padding(vertical = AntiGemDesign.spacing.sm))
}

@Composable
private fun MemoryCard(m: MemoryBridgeClient.Memory, onClick: () -> Unit) {
    DsSettingsRow(
        title = m.name.ifBlank { stringResource(R.string.agclio_chat_untitled) },
        subtitle = listOfNotNull(m.description.trim().takeIf { it.isNotBlank() },
            m.nativeOrigin?.let { origin -> origin.label + " 原生导入" + if (origin.isEdited(m.text)) " · 已编辑" else "" })
            .joinToString(" · ").takeIf { it.isNotBlank() },
        trailingText = if (m.isAlways) stringResource(R.string.agclio_chat_memory_always) else null,
        showChevron = true,
        onClick = onClick
    )
}

@Composable
private fun HistoryCard(h: MemoryBridgeClient.HistoryHit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(h.title.ifBlank { "无标题聊天" }, style = AntiGemDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val meta = listOfNotNull(
                h.agent.takeIf { it.isNotBlank() }?.let { agentLabel(it) },
                h.project.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() },
                formatDay(h.updated)
            ).joinToString("  ·  ")
            if (meta.isNotEmpty()) Text(meta, style = AntiGemDesign.typography.rowSubtitle, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (h.snippet.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(h.snippet.trim(), style = AntiGemDesign.typography.rowSubtitle, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemoryEditor(
    storageScope: String,
    memory: MemoryBridgeClient.Memory,
    knownProjects: List<String>,
    onDone: () -> Unit,
    onOpenDistribution: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val distributor = remember(context) { ai.antigem.data.memory.ProjectMemoryDistributor(context) }
    val isNew = memory.id.isBlank()
    var name by remember { mutableStateOf(memory.name) }
    var description by remember { mutableStateOf(memory.description) }
    var text by remember { mutableStateOf(memory.text) }
    var always by remember { mutableStateOf(memory.isAlways) }
    var oneProject by remember { mutableStateOf(memory.isProject) }
    var project by remember { mutableStateOf(memory.project) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun verifyCurrent(pathChanging: Boolean) {
        if (isNew) return
        val before = MemoryBridgeClient.list(storageScope).getOrThrow().second.singleOrNull { it.id == memory.id }
        check(before == memory) { "记忆已被其他操作修改或删除，请关闭编辑器并重新读取。" }
        if (pathChanging) distributor.requireUnpublished(memory, storageScope)
        val after = MemoryBridgeClient.list(storageScope).getOrThrow().second.singleOrNull { it.id == memory.id }
        check(after == memory) { "核验期间记忆发生变化，请重新读取。" }
    }

    SettingsEditor(
        title = if (isNew) stringResource(R.string.agent_memory_screen_new_memory) else stringResource(R.string.agent_memory_screen_edit_memory),
        onSave = {
            saving = true
            error = null
            scope.launch {
                try {
                    verifyCurrent(!isNew && (name.trim() != memory.name || oneProject != memory.isProject ||
                        (oneProject && project.trim().trimEnd('/') != memory.project.trimEnd('/'))))
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "无法核验记忆版本及引用。"
                    saving = false
                    return@launch
                }
                MemoryBridgeClient.save(
                    id = memory.id.ifBlank { null },
                    file = name.trim(),
                    scope = if (oneProject) "project" else "global",
                    project = if (oneProject) project.trim() else null,
                    mode = if (always) "always" else "passive",
                    description = description.trim(),
                    text = text.trim(),
                    storageScope = storageScope,
                    expected = memory.takeUnless { isNew }
                ).onSuccess {
                    AgentMemory.changed()
                    onDone()
                }.onFailure {
                    error = it.message ?: "无法保存记忆。"
                    saving = false
                }
            }
        },
        onBack = { if (!saving) onDismiss() },
        canSave = !saving && name.isNotBlank() && text.isNotBlank() && (!oneProject || project.isNotBlank())
    ) {
        Column(Modifier.fillMaxWidth()) {
            memory.nativeOrigin?.let { origin ->
                DsHintBanner(text = "${origin.label} 原生导入 · ${origin.kind}\n" +
                    (if (origin.isEdited(memory.text)) "公共副本已编辑；不覆盖原生来源。" else "公共副本与导入片段一致。") +
                    "\n来源版本：${origin.revision.take(12)}；并非账户归属证明。")
                Spacer(Modifier.height(10.dp))
            }
            DsTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = stringResource(R.string.browser_screen_name),
                placeholder = "短名称",
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            DsTextField(
                value = description,
                onValueChange = { description = it },
                singleLine = true,
                label = stringResource(R.string.agent_memory_screen_description),
                placeholder = stringResource(R.string.agent_memory_screen_one_line_what_it_is_about),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            DsTextField(
                value = text,
                onValueChange = { text = it },
                label = stringResource(R.string.agent_memory_screen_what_the_agents_should_remember),
                singleLine = false,
                minLines = 6,
                maxLines = 14,
                modifier = Modifier.fillMaxWidth(),
                placeholder = "输入希望智能体长期记住的偏好或项目背景…",
                colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
            )
            Spacer(Modifier.height(14.dp))
            Text(stringResource(R.string.agent_memory_screen_mode), style = MaterialTheme.typography.titleSmall)
            SettingsSegments(
                listOf(true to stringResource(R.string.agclio_memory_always), false to stringResource(R.string.agclio_memory_passive)),
                always, { always = it }
            )
            Text(stringResource(if (always) R.string.agclio_memory_always_desc else R.string.agclio_memory_passive_desc),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.agent_memory_screen_scope), style = MaterialTheme.typography.titleSmall)
            SettingsSegments(
                listOf(false to stringResource(R.string.agclio_memory_all), true to stringResource(R.string.agclio_memory_project)),
                oneProject, { oneProject = it }
            )
            Text(stringResource(if (oneProject) R.string.agclio_memory_project_desc else R.string.agclio_memory_all_desc),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (oneProject) {
                Spacer(Modifier.height(6.dp))
                DsTextField(
                    value = project,
                    onValueChange = { project = it },
                    singleLine = true,
                    label = stringResource(R.string.agent_memory_screen_project_folder),
                    placeholder = "/path/to/project",
                    modifier = Modifier.fillMaxWidth()
                )
                if (knownProjects.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        knownProjects.forEach { p ->
                            ai.antigem.ui.designsystem.DsPresetChip(
                                label = p.trimEnd('/').substringAfterLast('/').ifBlank { p },
                                selected = p == project.trim(),
                                onClick = { project = p }
                            )
                        }
                    }
                }
            }
            error?.let {
                Spacer(Modifier.height(10.dp))
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }
            if (!isNew) {
                Spacer(Modifier.height(8.dp))
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (onOpenDistribution != null) {
                        DsButton(
                            text = "查看知识分配",
                            kind = DsButtonKind.SECONDARY,
                            minHeight = 36.dp,
                            modifier = Modifier.weight(1f),
                            enabled = !saving,
                            onClick = onOpenDistribution
                        )
                    }
                    DsButton(
                        text = stringResource(R.string.browser_screen_delete),
                        onClick = { confirmDelete = true },
                        kind = DsButtonKind.SECONDARY,
                        enabled = !saving,
                        contentColor = MaterialTheme.colorScheme.error,
                        minHeight = 36.dp,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }

    if (confirmDelete) {
        DsConfirmDialog(
            title = stringResource(R.string.run_screen_delete, (memory.name.ifBlank { "无标题" }).toString()),
            message = if (onOpenDistribution != null) "删除前会核对当前运行环境的 Agclio 原生索引。已分配的记忆必须先撤销；不会修改用户自己的指令文件。"
                else "删除公共记忆，不删除原生来源或已有会话。此操作不能撤销；远程及用户手写引用不在本地索引核验范围内。",
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                confirmDelete = false
                saving = true
                error = null
                scope.launch {
                    try {
                        verifyCurrent(true)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = failure.message ?: "无法核验删除条件。"
                        saving = false
                        return@launch
                    }
                    MemoryBridgeClient.delete(memory.id, storageScope, expected = memory).onSuccess {
                        AgentMemory.changed()
                        onDone()
                    }.onFailure {
                        error = it.message ?: "无法删除记忆。"
                        saving = false
                    }
                }
            },
            onDismiss = { confirmDelete = false },
            destructive = true
        )
    }
}

/** "Claude Code" for "claude", "Antigravity" for "agy", …; the raw name for anything else. */
private fun agentLabel(agent: String): String =
    AgentKind.entries.firstOrNull { it.name.equals(agent, ignoreCase = true) }?.label() ?: agent

/** "18 Nov 2026", or null when the bridge sent no time. */
private fun formatDay(ms: Long): String? =
    if (ms <= 0) null else SimpleDateFormat("yyyy年M月d日", Locale.getDefault()).format(Date(ms))

/** Explicit per-project publication; preserve all user-owned instructions. */
@Composable
private fun ProjectMemoryIndexPanel(
    project: String,
    memories: List<MemoryBridgeClient.Memory>,
    storageScope: String,
    onClose: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val distributor = remember(context) { ai.antigem.data.memory.ProjectMemoryDistributor(context) }
    val scope = rememberCoroutineScope()
    val global = project.isEmpty()
    val entries = memories.filter { it.id.isNotBlank() &&
        (if (global) it.scope == "global" else it.isProject && it.project == project) }
    val targets = ai.antigem.data.memory.ProjectMemoryTarget.forScope(project)
    var destination by remember(project, storageScope) { mutableStateOf(targets.first()) }
    var selected by remember(project, storageScope, destination) { mutableStateOf<Set<String>>(emptySet()) }
    var loaded by remember(project, storageScope, destination, memories) { mutableStateOf(false) }
    var missingRefs by remember(project, storageScope, destination, memories) { mutableStateOf(0) }
    var preview by remember(project, storageScope, destination, memories) { mutableStateOf<ai.antigem.data.memory.ProjectMemoryDistributor.Preview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var saved by remember(destination) { mutableStateOf<String?>(null) }
    var confirm by remember(destination, memories) { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var inventory by remember(project, storageScope, memories, revision) {
        mutableStateOf<List<ai.antigem.data.memory.ProjectMemoryIndexObservation>?>(null)
    }
    var inventoryError by remember(project, storageScope, memories, revision) { mutableStateOf<String?>(null) }
    LaunchedEffect(project, storageScope, memories, revision, busy) {
        if (!busy && inventory == null && inventoryError == null) {
            try {
                val result = distributor.observe(project, storageScope, memories)
                ensureActive()
                inventory = result
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { inventoryError = failure.message ?: "无法核验知识索引。" }
        }
    }
    LaunchedEffect(project, storageScope, destination, revision, memories) {
        busy = true
        loaded = false
        preview = null
        error = null
        try {
            val snapshot = distributor.inspect(project, storageScope, destination)
            val refs = ai.antigem.data.memory.ProjectMemoryIndex.references(snapshot.text, global)
            ensureActive()
            selected = entries.filter {
                runCatching { ai.antigem.data.memory.ProjectMemoryIndex.reference(it, project) in refs }.getOrDefault(false)
            }.map { it.id }.toSet()
            missingRefs = refs.size - selected.size
            loaded = true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取现有索引。"
        } finally { busy = false }
    }
    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(AntiGemDesign.spacing.screenHorizontal),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        DsSettingsGroup(1) {
            DsSettingsRow(title = "返回公共记忆", enabled = !busy, onClick = onClose)
        }
        Text(if (global) "全局知识" else project, style = AntiGemDesign.typography.rowSubtitle)
        var showDistGuide by remember(global, destination) { mutableStateOf(false) }
        DsDisclosureHeader(title = "原生索引路径说明", expanded = showDistGuide, onToggle = { showDistGuide = !showDistGuide }, compact = true)
        DsExpandableContent(expanded = showDistGuide) {
            Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
                DsHintBanner(text = if (global) "将选中的全局记忆路径写入当前环境的 Agent 全局指令文件，正文按需读取。"
                    else "仅更新目标原生文件的 Agclio 管理区块：公共 AGENTS.md；AGY GEMINI.md；Claude .claude/rules/agclio-project-memory.md；OpenCode 原生 instructions。文件名可能随 Git 公开。")
                if (!global && destination == ai.antigem.data.memory.ProjectMemoryTarget.CLAUDE) {
                    DsHintBanner(text = "Claude 专属规则不会替换 CLAUDE.md；旧版可在 CLAUDE.md 中使用 @AGENTS.md 引用。")
                }
                if (!global && destination == ai.antigem.data.memory.ProjectMemoryTarget.OPENCODE) {
                    DsHintBanner(text = "追加专属索引路径到官方 instructions，保留用户原有条目。")
                }
            }
        }
        ai.antigem.ui.designsystem.DsSlidingSelector(
            options = targets.map {
                ai.antigem.ui.designsystem.DsSegmentOption(it, it.label, enabled = !busy)
            },
            selected = destination,
            onSelect = { if (!busy) { saved = null; destination = it } },
            enabled = !busy, equalWidth = true,
            modifier = Modifier.fillMaxWidth()
        )
        DsSectionHeader("分配状态")
        val observed = inventory
        if (observed != null) {
            DsSettingsGroup(observed.size) { index ->
                val item = observed[index]
                DsSettingsRow(title = item.target.label,
                    subtitle = item.error ?: if (item.unresolved.isEmpty()) "已分配 ${item.references.size} 条"
                        else "已分配 ${item.references.size} 条 · ${item.unresolved.size} 条未匹配",
                    showChevron = false, enabled = !busy, onClick = { destination = item.target })
            }
        } else if (inventoryError != null) DsHintBanner(text = inventoryError.orEmpty(), tone = DsStatusTone.DANGER)
        else if (!busy) DsLoadingRow("正在核验各目标索引…")
        DsButton(text = if (loaded) "刷新分配状态" else "重新读取索引", kind = DsButtonKind.TEXT,
            enabled = !busy, onClick = { loaded = false; preview = null; saved = null; revision++ })
        if (loaded && missingRefs > 0) DsHintBanner(text = "有 $missingRefs 条已发布引用没有匹配现存记忆；再次发布将清除它们。", tone = DsStatusTone.WARNING)
        if (entries.isNotEmpty()) {
            DsSettingsGroup(entries.size) { index ->
                val memory = entries[index]
                DsSettingsRow(
                    title = memory.name,
                    subtitle = memory.description.take(120),
                    enabled = !busy && loaded,
                    trailing = {
                        DsSwitch(checked = memory.id in selected, enabled = !busy && loaded, onCheckedChange = { enabled ->
                            selected = if (enabled) selected + memory.id else selected - memory.id
                            preview = null
                            saved = null
                        })
                    }
                )
            }
        }
        DsButton(text = "预览选中引用（${selected.size}）", enabled = !busy && loaded, onClick = {
            busy = true
            error = null
            preview = null
            saved = null
            scope.launch {
                try {
                    preview = distributor.preview(project, entries.filter { it.id in selected }, storageScope, destination,
                        expectedInventory = entries)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "无法预览知识索引。"
                } finally { busy = false }
            }
        })
        preview?.let { p ->
            Text("目标：${p.target.path}", style = AntiGemDesign.typography.rowSubtitle)
            Text("原管理区块", style = AntiGemDesign.typography.rowTitle)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(p.beforeBlock ?: "无", style = AntiGemDesign.typography.codeBlock)
            }
            Text("新的管理区块", style = AntiGemDesign.typography.rowTitle)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(p.afterBlock ?: "移除全部已发布引用", style = AntiGemDesign.typography.codeBlock)
            }
            p.registration?.let {
                Text("追加原生 instructions 注册：${it.path}", style = AntiGemDesign.typography.rowSubtitle)
                Text(".opencode/agclio-project-memory.md", style = AntiGemDesign.typography.codeBlock)
            }
            DsButton(text = "确认发布", enabled = !busy && p.hasChanges, onClick = { confirm = true })
        }
        if (busy) DsLoadingRow("正在核对原生索引及记忆文件…")
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        saved?.let { DsHintBanner(text = it, tone = DsStatusTone.SUCCESS) }
    }
    if (confirm) {
        DsConfirmDialog(
            title = if (global) "更新全局知识索引" else "更新项目知识索引",
            message = "以本次选中的引用替换 Agclio 管理区块。原有用户指令和记忆正文不变。空选择将移除已发布的引用；不会自动提交 Git。",
            confirmLabel = "发布",
            dismissLabel = "取消", confirmEnabled = !busy && loaded && preview?.hasChanges == true,
            onDismiss = { confirm = false },
            onConfirm = {
                confirm = false
                val p = preview
                if (!busy && loaded && p?.hasChanges == true) {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            val result = distributor.publish(p)
                            saved = "已更新 ${result.path}；后续原生会话按 CLI 规则加载。"
                            preview = null
                            missingRefs = 0
                            revision++
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = failure.message ?: "发布失败，请重新预览。"
                            preview = null
                        } finally { busy = false }
                    }
                }
            }
        )
    }
}
