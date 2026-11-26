package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.theme.AntiGemDesign

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The row on Settings → Agents that opens [AgentMemoryScreen]. */
@Composable
fun AgentMemoryEntryRow(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val enabled by AgentMemory.enabled.collectAsState()
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = dsGroupedCardColor(),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Outlined.Memory, null, tint = MaterialTheme.colorScheme.primary) }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.agent_memory_screen_agent_memory_history), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    stringResource(R.string.agent_memory_screen_memories_and_past_chats_every_agent_can, (if (enabled) "On" else "Off").toString()),
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * Settings → Agents → Agent memory & history: the switches of [AgentMemory] and the memories the bridge keeps
 * (list, search, add, edit, delete), plus a read-only look at the past chats a search finds. Chat history only
 * exists with memory on; [onOpenHistory] opens the saved chats ([AgentHistoryScreen]).
 */
@Composable
fun AgentMemoryScreen(onOpenHistory: (() -> Unit)? = null) {
    val enabled by AgentMemory.enabled.collectAsState()
    val agents by AgentMemory.agents.collectAsState()
    val listLimit by AgentMemory.listLimit.collectAsState()
    val saveHistory by AgentMemory.saveHistory.collectAsState()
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

    // A memory with a blank id is a new one.
    var editing by remember { mutableStateOf<MemoryBridgeClient.Memory?>(null) }

    LaunchedEffect(changes, reload) {
        loading = true
        val r = MemoryBridgeClient.list()
        ensureActive()
        r.onSuccess { (_, list) -> memories = list; loadError = null }
            .onFailure { loadError = it.message ?: "连不上桥接服务。" }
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
        val r = MemoryBridgeClient.search(q)
        ensureActive()
        r.onSuccess { results = it; searchError = null }
            .onFailure { searchError = it.message ?: "搜索失败。" }
        searching = false
    }

    val knownProjects = remember(memories) {
        memories.filter { it.isProject && it.project.isNotBlank() }.map { it.project }.distinct()
            .sortedBy { it.trimEnd('/').substringAfterLast('/').lowercase() }
    }

    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(AntiGemDesign.spacing.screenHorizontal)) {
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.agent_memory_screen_agent_memory),
                subtitle = stringResource(R.string.agclio_chat_memory_scope),
                trailing = { DsSwitch(enabled, { AgentMemory.setEnabled(it) }) }
            )
        }

        if (enabled) {
            Spacer(Modifier.height(AntiGemDesign.spacing.lg))
            DsSectionHeader(stringResource(R.string.agclio_chat_memory_agents))
            Spacer(Modifier.height(AntiGemDesign.spacing.sm))
            DsSettingsGroup(AgentKind.entries.size) { index ->
                val agent = AgentKind.entries[index]
                DsSettingsRow(
                    title = agent.label(),
                    leading = { AgentBrandLogo(agent = agent, size = 22.dp, tone = BrandLogoTone.BrandColor) },
                    trailing = { DsSwitch(agent in agents, { AgentMemory.setAgent(agent, it) }) }
                )
            }
            Spacer(Modifier.height(AntiGemDesign.spacing.lg))
            DsSettingsGroup(1) {
                Column(Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.lg),
                    verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.agclio_chat_memory_limit), style = AntiGemDesign.typography.rowTitle,
                            modifier = Modifier.weight(1f))
                        Text(listLimit.toString(), style = AntiGemDesign.typography.rowSubtitle, color = muted)
                    }
                    DsSlider(value = listLimit.toFloat(),
                        onValueChange = { AgentMemory.setListLimit(kotlin.math.round(it).toInt()) },
                        valueRange = 0f..AgentMemory.MAX_LIST_LIMIT.toFloat(), modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.agent_memory_screen_memories_set_to_always_are_always_included),
                        style = AntiGemDesign.typography.rowSubtitle, color = muted)
                }
            }
            Spacer(Modifier.height(AntiGemDesign.spacing.lg))
            DsSettingsGroup(if (onOpenHistory != null) 2 else 1) { index ->
                if (index == 0) {
                    DsSettingsRow(
                        title = stringResource(R.string.agent_memory_screen_save_chat_history),
                        subtitle = stringResource(R.string.agclio_chat_saved_scope),
                        trailing = { DsSwitch(saveHistory, { AgentMemory.setSaveHistory(it) }) }
                    )
                } else {
                    DsSettingsRow(
                        title = stringResource(R.string.agent_memory_screen_saved_chats),
                        icon = Icons.Outlined.Memory, showChevron = true, onClick = onOpenHistory
                    )
                }
            }
        }

        // ----- the memories -----
        Spacer(Modifier.height(22.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.agent_memory_screen_memories), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                if (!enabled) Text(stringResource(R.string.agent_memory_screen_kept_while_memory_is_off_agents_do),
                    style = AntiGemDesign.typography.rowSubtitle, color = muted)
            }
            if (loading || searching) CircularProgressIndicator(Modifier.padding(end = 12.dp).size(18.dp), strokeWidth = 2.dp)
            DsButton(
                text = stringResource(R.string.browser_screen_add),
                onClick = { editing = MemoryBridgeClient.Memory() },
                kind = DsButtonKind.TEXT,
                leadingIcon = Icons.Outlined.Add,
                minHeight = 36.dp
            )
        }
        Spacer(Modifier.height(10.dp))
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
                // no memory, no history: past chats only show while memory is on
                val chats = if (enabled) r.history else emptyList()
                if (r.memories.isEmpty() && chats.isEmpty() && !searching) {
                    Text(stringResource(R.string.agent_memory_screen_nothing_found), fontSize = 12.5.sp, color = muted, modifier = Modifier.padding(vertical = 8.dp))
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
                DsEmptyState(icon = Icons.Outlined.Memory, title = stringResource(R.string.agclio_chat_no_memories))
            }

            val always = memories.filter { it.isAlways }.sortedByDescending { it.updated }
            val global = memories.filter { !it.isAlways && !it.isProject }.sortedByDescending { it.updated }
            val projects = memories.filter { !it.isAlways && it.isProject }
                .groupBy { it.projectDir.ifBlank { it.project } }
                .values
                .map { group -> group.sortedByDescending { it.updated } }
                .sortedBy { it.first().projectName.lowercase() }

            if (always.isNotEmpty()) {
                GroupHeader("始终", "每个聊天都会完整带上这些")
                DsSettingsGroup(always.size) { index ->
                    val m = always[index]
                    MemoryCard(m, onClick = { editing = m })
                }
            }
            if (global.isNotEmpty()) {
                GroupHeader("全局", "相关时会在任何项目中列出")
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
        MemoryEditor(
            memory = m,
            knownProjects = knownProjects,
            onDone = { editing = null },
            onDismiss = { editing = null }
        )
    }
}

@Composable
private fun GroupHeader(title: String, subtitle: String?) {
    Spacer(Modifier.height(14.dp))
    Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    if (!subtitle.isNullOrBlank()) {
        Text(
            subtitle, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun ErrorText(text: String) {
    Text(
        text, fontSize = 12.5.sp, lineHeight = 17.sp, color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(vertical = 8.dp)
    )
}

@Composable
private fun MemoryCard(m: MemoryBridgeClient.Memory, onClick: () -> Unit) {
    DsSettingsRow(
        title = m.name.ifBlank { stringResource(R.string.agclio_chat_untitled) },
        subtitle = m.description.trim().takeIf { it.isNotBlank() },
        trailingText = if (m.isAlways) stringResource(R.string.agclio_chat_memory_always) else null,
        showChevron = true,
        onClick = onClick
    )
}

@Composable
private fun HistoryCard(h: MemoryBridgeClient.HistoryHit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = dsGroupedCardColor(),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(h.title.ifBlank { "无标题聊天" }, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val meta = listOfNotNull(
                h.agent.takeIf { it.isNotBlank() }?.let { agentLabel(it) },
                h.project.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() },
                formatDay(h.updated)
            ).joinToString("  ·  ")
            if (meta.isNotEmpty()) Text(meta, fontSize = 11.5.sp, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (h.snippet.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(h.snippet.trim(), fontSize = 12.5.sp, lineHeight = 17.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun MemoryChip(label: String, highlight: Boolean) {
    DsStatusPill(
        label = label,
        tone = if (highlight) DsStatusTone.WARNING else DsStatusTone.NEUTRAL
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemoryEditor(
    memory: MemoryBridgeClient.Memory,
    knownProjects: List<String>,
    onDone: () -> Unit,
    onDismiss: () -> Unit
) {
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

    DsConfirmDialog(
        title = if (isNew) stringResource(R.string.agent_memory_screen_new_memory) else stringResource(R.string.agent_memory_screen_edit_memory),
        confirmLabel = if (saving) stringResource(R.string.claude_providers_page_saving) else stringResource(R.string.claude_providers_page_save),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = {
            saving = true
            error = null
            scope.launch {
                MemoryBridgeClient.save(
                    id = memory.id.ifBlank { null },
                    file = name.trim(),
                    scope = if (oneProject) "project" else "global",
                    project = if (oneProject) project.trim() else null,
                    mode = if (always) "always" else "passive",
                    description = description.trim(),
                    text = text.trim()
                ).onSuccess {
                    AgentMemory.changed()
                    onDone()
                }.onFailure {
                    error = it.message ?: "无法保存记忆。"
                    saving = false
                }
            }
        },
        onDismiss = { if (!saving) onDismiss() },
        confirmEnabled = !saving && name.isNotBlank() && text.isNotBlank() && (!oneProject || project.isNotBlank()),
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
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
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(14.dp))
            Text(stringResource(R.string.agent_memory_screen_mode), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            MemoryOption("始终", "每个聊天都会完整带上它。", always) { always = true }
            MemoryOption("被动", "相关时列出；智能体需要时才读取。", !always) { always = false }
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.agent_memory_screen_scope), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            MemoryOption("所有项目", "任何聊天都能用到。", !oneProject) { oneProject = false }
            MemoryOption("单个项目", "只有该项目文件夹里的聊天能用。", oneProject) { oneProject = true }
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
                            FilterChip(
                                selected = p == project.trim(),
                                onClick = { project = p },
                                label = {
                                    Text(
                                        p.trimEnd('/').substringAfterLast('/').ifBlank { p },
                                        fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                                    )
                                }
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
                DsButton(
                    text = stringResource(R.string.browser_screen_delete),
                    onClick = { confirmDelete = true },
                    kind = DsButtonKind.TEXT,
                    enabled = !saving,
                    contentColor = MaterialTheme.colorScheme.error,
                    minHeight = 36.dp
                )
            }
        }
    }

    if (confirmDelete) {
        DsConfirmDialog(
            title = stringResource(R.string.run_screen_delete, (memory.name.ifBlank { "无标题" }).toString()),
            message = stringResource(R.string.agent_memory_screen_agents_will_no_longer_get_it_chats),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                confirmDelete = false
                saving = true
                error = null
                scope.launch {
                    MemoryBridgeClient.delete(memory.id).onSuccess {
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

@Composable
private fun MemoryOption(title: String, subtitle: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .selectable(selected = selected, onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DsRadioButton(selected = selected, onClick = onSelect)
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp)
            Text(subtitle, fontSize = 11.5.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** "Claude Code" for "claude", "Antigravity" for "agy", …; the raw name for anything else. */
private fun agentLabel(agent: String): String =
    AgentKind.entries.firstOrNull { it.name.equals(agent, ignoreCase = true) }?.label() ?: agent

private fun savedBy(agent: String): String? = when {
    agent.isBlank() -> null
    agent.equals("user", ignoreCase = true) -> "由你添加"
    else -> "由 ${agentLabel(agent)} 保存"
}

/** "18 Nov 2026", or null when the bridge sent no time. */
private fun formatDay(ms: Long): String? =
    if (ms <= 0) null else SimpleDateFormat("yyyy年M月d日", Locale.getDefault()).format(Date(ms))
