package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsContentSheet
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
            Column(Modifier.fillMaxSize().padding(AgclioDesign.spacing.screenHorizontal)) {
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

    val memEnabled by AgentMemory.enabled.collectAsState()
    val memAgents by AgentMemory.agents.collectAsState()
    val memWriteAgents by AgentMemory.writeAgents.collectAsState()
    val memLimit by AgentMemory.listLimit.collectAsState()
    var showPermissions by rememberSaveable { mutableStateOf(false) }
    var showPreview by remember { mutableStateOf(false) }
    var previewLoading by remember { mutableStateOf(false) }
    var previewContext by remember { mutableStateOf<MemoryBridgeClient.MemoryContext?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }
    val uiScope = rememberCoroutineScope()

    SettingsPageBody(verticalSpacing = 0.dp) {
        val permissionToggle = { showPermissions = !showPermissions }
        DsSettingsGroup(if (memEnabled) 3 else 1) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.memory_manage_enabled),
                    subtitle = stringResource(R.string.memory_manage_enabled_detail),
                    icon = DsRoundedIcons.Memory,
                    trailing = { DsSwitch(checked = memEnabled, onCheckedChange = AgentMemory::setEnabled) }
                )
                1 -> DsSettingsRow(
                    title = stringResource(R.string.memory_manage_agent_access),
                    subtitle = stringResource(R.string.agent_memory_screen_access_does_not_attach),
                    icon = DsRoundedIcons.Security,
                    expanded = showPermissions,
                    onClick = permissionToggle
                )
                else -> DsSettingsRow(
                    title = stringResource(R.string.agent_memory_screen_preview_title),
                    icon = DsRoundedIcons.Eye,
                    showChevron = true,
                    onClick = {
                        showPreview = true
                        previewLoading = true
                        previewError = null
                        previewContext = null
                        uiScope.launch {
                            MemoryBridgeClient.context(
                                project = null, agent = "preview", message = "",
                                limit = memLimit, scope = storageScope
                            ).onSuccess {
                                previewContext = it
                            }.onFailure {
                                previewError = it.message ?: context.getString(R.string.agent_memory_screen_preview_error)
                            }
                            previewLoading = false
                        }
                    }
                )
            }
        }
        DsExpandableContent(expanded = memEnabled && showPermissions) {
            Spacer(Modifier.height(AgclioDesign.spacing.sm))
            val options = listOf(
                DsSegmentOption(AgentMemory.Permission.READ_WRITE, stringResource(R.string.memory_manage_allow_read_write)),
                DsSegmentOption(AgentMemory.Permission.READ_ONLY, stringResource(R.string.memory_manage_allow_read)),
                DsSegmentOption(AgentMemory.Permission.OFF, stringResource(R.string.memory_manage_allow_off))
            )
            DsSettingsGroup(AgentKind.entries.size) { index ->
                val kind = AgentKind.entries[index]
                val permission = when {
                    kind !in memAgents -> AgentMemory.Permission.OFF
                    kind in memWriteAgents -> AgentMemory.Permission.READ_WRITE
                    else -> AgentMemory.Permission.READ_ONLY
                }
                DsAnchoredChoiceRow(
                    title = kind.label(),
                    options = options,
                    selected = permission,
                    onSelect = { AgentMemory.setAgentPermission(kind, it) }
                )
            }
        }
        Spacer(Modifier.height(AgclioDesign.spacing.lg))

        val createMemory = { editing = MemoryBridgeClient.Memory() }
        Row(verticalAlignment = Alignment.CenterVertically) {
            DsSectionHeader(stringResource(R.string.agent_memory_screen_memories), modifier = Modifier.weight(1f))
            DsButton(
                text = stringResource(R.string.browser_screen_add),
                onClick = createMemory,
                kind = DsButtonKind.TEXT,
                leadingIcon = DsRoundedIcons.Add
            )
        }
        if (loading || searching) DsLoadingRow(stringResource(R.string.bridge_ui_checking))
        Spacer(Modifier.height(AgclioDesign.spacing.sm))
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
                if (r.memories.isEmpty() && !searching) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Memory,
                        title = stringResource(R.string.memory_manage_no_results),
                        kind = DsEmptyStateKind.SEARCH
                    )
                }
                if (r.memories.isNotEmpty()) {
                    DsSettingsGroup(r.memories.size) { index ->
                        val m = r.memories[index]
                        MemoryCard(m, onClick = { editing = m })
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
                DsSettingsGroup(1) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Memory,
                        title = stringResource(R.string.agclio_chat_no_memories),
                        subtitle = stringResource(R.string.memory_manage_empty_hint),
                        kind = DsEmptyStateKind.INLINE
                    )
                }
            }

            val always = memories.filter { it.isAlways }.sortedByDescending { it.updated }
            val global = memories.filter { !it.isAlways && !it.isProject }.sortedByDescending { it.updated }
            val projects = memories.filter { !it.isAlways && it.isProject }
                .groupBy { it.projectDir.ifBlank { it.project } }
                .values
                .map { group -> group.sortedByDescending { it.updated } }
                .sortedBy { it.first().projectName.lowercase() }

            if (always.isNotEmpty()) {
                GroupHeader(stringResource(R.string.memory_manage_always), stringResource(R.string.memory_manage_always_detail))
                DsSettingsGroup(always.size) { index ->
                    val m = always[index]
                    MemoryCard(m, onClick = { editing = m })
                }
            }
            if (global.isNotEmpty()) {
                GroupHeader(stringResource(R.string.memory_manage_global), stringResource(R.string.memory_manage_global_detail))
                DsSettingsGroup(global.size) { index ->
                    val m = global[index]
                    MemoryCard(m, onClick = { editing = m })
                }
            }
            projects.forEach { group ->
                val first = group.first()
                val name = first.projectName.ifBlank { stringResource(R.string.memory_manage_unknown_project) }
                GroupHeader(stringResource(R.string.memory_manage_project, name), first.project.ifBlank { null })
                DsSettingsGroup(group.size) { index ->
                    val m = group[index]
                    MemoryCard(m, onClick = { editing = m })
                }
            }
        }

        Spacer(Modifier.height(AgclioDesign.spacing.lg))
        AgentMemoryAdvancedSection(
            memEnabled = memEnabled,
            memLimit = memLimit,
            loading = loading,
            loadError = loadError,
            knownProjects = knownProjects,
            onOpenHistory = onOpenHistory,
            onOpenClaudeMemory = onOpenClaudeMemory,
            onOpenCodexMemory = onOpenCodexMemory,
            onPublishProject = { publishProject = it }
        )
        Spacer(Modifier.height(24.dp))
    }

    if (showPreview) {
        val ctx = previewContext
        val error = previewError
        DsContentSheet(
            title = stringResource(R.string.agent_memory_screen_preview_title),
            closeLabel = stringResource(R.string.accounts_ui_close),
            onDismiss = { showPreview = false }
        ) {
            Text(
                stringResource(R.string.agent_memory_screen_preview_scope),
                style = AgclioDesign.typography.rowSubtitle,
                color = muted
            )
            when {
                previewLoading -> DsLoadingRow(stringResource(R.string.agent_memory_screen_preview_loading))
                error != null -> ErrorText(error)
                ctx == null || ctx.text.isBlank() -> Text(
                    stringResource(R.string.agent_memory_screen_preview_empty),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = muted
                )
                else -> {
                    val more = if (ctx.more > 0) {
                        stringResource(R.string.agent_memory_screen_preview_more, ctx.more)
                    } else ""
                    Text(
                        stringResource(R.string.agent_memory_screen_preview_summary, ctx.always, ctx.listed, ctx.text.length, more),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = muted
                    )
                    DsGroupedCard(containerColor = ai.antigem.ui.designsystem.dsGroupedCanvasColor()) {
                        Text(
                            ctx.text,
                            modifier = Modifier.padding(AgclioDesign.spacing.md),
                            style = AgclioDesign.typography.codeBlock
                        )
                    }
                }
            }
        }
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
    Spacer(Modifier.height(AgclioDesign.spacing.md))
    DsSectionHeader(title, subtitle = subtitle)
    Spacer(Modifier.height(AgclioDesign.spacing.sm))
}

@Composable
private fun ErrorText(text: String) {
    DsHintBanner(text = text, tone = DsStatusTone.DANGER, modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm))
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
            Text(h.title.ifBlank { "无标题聊天" }, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val meta = listOfNotNull(
                h.agent.takeIf { it.isNotBlank() }?.let { agentLabel(it) },
                h.project.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() },
                formatDay(h.updated)
            ).joinToString("  ·  ")
            if (meta.isNotEmpty()) Text(meta, style = AgclioDesign.typography.rowSubtitle, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (h.snippet.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(h.snippet.trim(), style = AgclioDesign.typography.rowSubtitle, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** "Claude Code" for "claude", "Antigravity" for "agy", …; the raw name for anything else. */
private fun agentLabel(agent: String): String =
    AgentKind.entries.firstOrNull { it.name.equals(agent, ignoreCase = true) }?.label() ?: agent

/** "18 Nov 2026", or null when the bridge sent no time. */
private fun formatDay(ms: Long): String? =
    if (ms <= 0) null else SimpleDateFormat("yyyy年M月d日", Locale.getDefault()).format(Date(ms))
