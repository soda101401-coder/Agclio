package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.core.resources.R
import androidx.activity.compose.BackHandler
import androidx.compose.ui.platform.LocalResources
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSpacedColumn
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsMorphingContent
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Settings → Chat → Agent memory & history: read/manage preserved historical memories and saved chats
 * Native Agents own learning; explicitly distributed shared notes are read on demand.
 */
@Composable
fun AgentMemoryScreen(
    onOpenClaudeMemory: (() -> Unit)? = null,
    onOpenCodexMemory: (() -> Unit)? = null,
    namespace: String = MemoryBridgeClient.DEFAULT_NAMESPACE,
) {
    val storageScope = ai.antigem.ui.components.observedPersistenceStorageScope()
    val cleanNs = MemoryBridgeClient.normalizeNamespace(namespace)
    val context = androidx.compose.ui.platform.LocalContext.current
    val epoch = observedSettingsReadEpoch(context)
    val owner = remember(context, storageScope, cleanNs, epoch) { MemorySettingsRead.owner(context, storageScope, cleanNs) }
    key(owner) {
        AgentMemoryScopedScreen(owner, onOpenClaudeMemory, onOpenCodexMemory)
    }
}

@Composable
private fun AgentMemoryScopedScreen(
    owner: MemorySettingsRead.Owner,
    onOpenClaudeMemory: (() -> Unit)?,
    onOpenCodexMemory: (() -> Unit)?
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val storageScope = owner.storageScope
    val namespace = owner.namespace
    val isDotNamespace = namespace == MemoryBridgeClient.DOT_NAMESPACE
    val resources = LocalResources.current
    val changes by AgentMemory.changes.collectAsStateWithLifecycle()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    var reload by remember { mutableIntStateOf(0) }
    val readState = settingsReadDisplay(MemorySettingsRead.projection, owner)
    val loading = readState?.refreshing ?: true
    val loadError = readState?.error?.let { it.message ?: resources.getString(R.string.agclio_memory_ui_bridge_unreachable) }
    val memories = readState?.snapshot.orEmpty()
    val initialLoading = loading && readState?.snapshot == null
    var inventoryRevision by remember { mutableIntStateOf(0) }
    var requestedRevision by remember { mutableStateOf<Triple<Int, Int, Int>?>(null) }
    LaunchedEffect(owner) {
        ai.antigem.data.memory.MemoryInventoryObservation.observe(storageScope, namespace).collect {
            inventoryRevision++
        }
    }

    var search by remember { mutableStateOf(AgentMemorySearch<MemoryBridgeClient.SearchResult>()) }
    val query = search.query

    var publishProject by remember { mutableStateOf<String?>(null) }

    // A memory with a blank id is a new one.
    var editing by remember { mutableStateOf<MemoryBridgeClient.Memory?>(null) }

    LaunchedEffect(owner, changes, reload, inventoryRevision) {
        val revision = Triple(changes, reload, inventoryRevision)
        val force = requestedRevision != null && requestedRevision != revision
        requestedRevision = revision
        if (force || isDotNamespace || MemorySettingsRead.projection.states.value[owner]?.snapshot == null) {
            MemorySettingsRead.refresh(context, owner, force)
        }
    }

    LaunchedEffect(query, changes, inventoryRevision) {
        if (query.isEmpty() || search.query != query) return@LaunchedEffect
        search = search.copy(response = null)
        delay(300)
        val response = MemoryBridgeClient.search(query, scope = storageScope, namespace = namespace)
        ensureActive()
        search = search.finish(query, response)
    }

    val activeProject by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val knownProjects = remember(memories, activeProject?.path) {
        (memories.filter { it.isProject && it.project.isNotBlank() }.map { it.project } +
            listOfNotNull(activeProject?.path?.takeIf { it.startsWith("/") && it != "/" })).distinct()
            .sortedBy { it.trimEnd('/').substringAfterLast('/').lowercase() }
    }

    val publishing = publishProject
    BackHandler(enabled = publishing != null && (loading || loadError != null)) { publishProject = null }
    if (publishing != null) {
        if (loading || loadError != null) {
            DsSettingsSubPage {
                DsSettingsGroup(1) { DsSettingsRow(title = stringResource(R.string.agclio_memory_ui_back_shared), onClick = { publishProject = null }) }
                if (loading) DsLoadingRow(stringResource(R.string.agclio_memory_ui_reading_all))
                else {
                    DsHintBanner(
                        text = loadError.orEmpty(),
                        tone = DsStatusTone.DANGER,
                        actionLabel = stringResource(R.string.agclio_memory_ui_reload),
                        onAction = { reload++ }
                    )
                }
            }
        } else {
            key(publishing, storageScope) {
                ProjectMemoryIndexPanel(publishing, memories, storageScope) { publishProject = null }
            }
        }
        return
    }

    val memEnabled by AgentMemory.enabled.collectAsStateWithLifecycle()
    val memAgents by AgentMemory.agents.collectAsStateWithLifecycle()
    val memWriteAgents by AgentMemory.writeAgents.collectAsStateWithLifecycle()
    val memLimit by AgentMemory.listLimit.collectAsStateWithLifecycle()
    var showPermissions by remember { mutableStateOf(false) }
    LaunchedEffect(memEnabled) {
        if (!memEnabled) showPermissions = false
    }
    var showPreview by remember { mutableStateOf(false) }
    var previewLoading by remember { mutableStateOf(false) }
    var previewContext by remember { mutableStateOf<MemoryBridgeClient.MemoryContext?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }
    val uiScope = rememberCoroutineScope()

    val createMemory = { editing = MemoryBridgeClient.Memory() }
    val hasTopBarHost = LocalSettingsTopBarActions.current != null
    if (hasTopBarHost) {
        SettingsTopBarActions {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Add,
                contentDescription = stringResource(R.string.browser_screen_add),
                onClick = createMemory,
            )
        }
    }

    DsSettingsSubPage {
        DsSpacedColumn(verticalSpacing = AgclioDesign.spacing.sm) {
        val headerRowCount = when {
            !memEnabled -> 1
            isDotNamespace -> 2
            else -> 3
        }
        DsSettingsGroup(headerRowCount, dividerStartIndent = 54.dp) { index ->
            val previewRow: @Composable () -> Unit = {
                DsSettingsRow(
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
                                limit = memLimit, scope = storageScope, namespace = namespace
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
            when {
                index == 0 -> DsSettingsRow(
                    title = stringResource(R.string.memory_manage_enabled),
                    subtitle = stringResource(R.string.memory_manage_enabled_detail),
                    icon = DsRoundedIcons.Memory,
                    trailing = { DsSwitch(checked = memEnabled, onCheckedChange = AgentMemory::setEnabled) }
                )
                !isDotNamespace && index == 1 -> DsSettingsRow(
                    title = stringResource(R.string.memory_manage_agent_access),
                    icon = DsRoundedIcons.Security,
                    showChevron = true,
                    onClick = { showPermissions = true },
                )
                else -> previewRow()
            }
        }
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(
            title = stringResource(R.string.agent_memory_screen_memories),
            trailingAction = if (!hasTopBarHost) {
                {
                    DsButton(
                        text = stringResource(R.string.browser_screen_add),
                        onClick = createMemory,
                        kind = DsButtonKind.TEXT,
                        leadingIcon = DsRoundedIcons.Add
                    )
                }
            } else null
        )
        if (if (query.isEmpty()) initialLoading else search.pending) {
            DsLoadingRow(stringResource(R.string.bridge_ui_checking))
        }
        if (memories.isNotEmpty() || search.input.isNotEmpty()) {
            DsSearchField(
                value = search.input,
                onValueChange = { search = search.withInput(it) },
                placeholder = stringResource(R.string.agent_memory_screen_search_memories_and_past_chats),
                clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(AgclioDesign.spacing.xs))
        }

        if (query.isNotEmpty()) {
            val response = search.response
            response?.exceptionOrNull()?.let { error ->
                ErrorText(error.message ?: resources.getString(R.string.agclio_memory_ui_search_failed))
            }
            response?.getOrNull()?.let { r ->
                if (r.memories.isEmpty()) {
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
                DsHintBanner(
                    text = err,
                    tone = DsStatusTone.DANGER,
                    actionLabel = stringResource(R.string.checkpoint_restore_sheet_try_again),
                    onAction = { reload++ }
                )
            }
            if (memories.isEmpty() && !loading && loadError == null) {
                DsEmptyState(
                    icon = DsRoundedIcons.Memory,
                    title = stringResource(R.string.agclio_chat_no_memories),
                    subtitle = stringResource(R.string.memory_manage_empty_hint),
                )
            }

            val (always, global, projects) = remember(memories) {
                val always = memories.filter { it.isAlways }.sortedByDescending { it.updated }
                val global = memories.filter { !it.isAlways && !it.isProject }.sortedByDescending { it.updated }
                val projects = memories.filter { !it.isAlways && it.isProject }
                    .groupBy { it.projectDir.ifBlank { it.project } }
                    .values
                    .map { group -> group.sortedByDescending { it.updated } }
                    .sortedBy { it.first().projectName.lowercase() }
                Triple(always, global, projects)
            }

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

        }

        if (!isDotNamespace) {
            AgentMemoryAdvancedSection(
                memEnabled = memEnabled,
                memLimit = memLimit,
                loading = loading,
                loadError = loadError,
                knownProjects = knownProjects,
                onOpenClaudeMemory = onOpenClaudeMemory,
                onOpenCodexMemory = onOpenCodexMemory,
                onPublishProject = { publishProject = it }
            )
        }
    }

    if (!isDotNamespace && memEnabled && showPermissions) {
        SettingsSheet(
            title = stringResource(R.string.memory_manage_agent_access),
            onDismiss = { showPermissions = false },
        ) {
            val options = listOf(
                DsSegmentOption(AgentMemory.Permission.READ_WRITE, stringResource(R.string.memory_manage_allow_read_write)),
                DsSegmentOption(AgentMemory.Permission.READ_ONLY, stringResource(R.string.memory_manage_allow_read)),
                DsSegmentOption(AgentMemory.Permission.OFF, stringResource(R.string.memory_manage_allow_off)),
            )
            AgentKind.entries.forEachIndexed { index, kind ->
                if (index > 0) DsInsetDivider()
                val permission = when {
                    kind !in memAgents -> AgentMemory.Permission.OFF
                    kind in memWriteAgents -> AgentMemory.Permission.READ_WRITE
                    else -> AgentMemory.Permission.READ_ONLY
                }
                DsOptionRow(
                    title = kind.label(),
                    options = options,
                    selected = permission,
                    onSelect = { AgentMemory.setAgentPermission(kind, it) },
                )
            }
            DsSectionFooter(stringResource(R.string.agent_memory_screen_access_does_not_attach))
        }
    }

    if (showPreview) {
        val ctx = previewContext
        val error = previewError
        SettingsSubPage(
            title = stringResource(R.string.agent_memory_screen_preview_title),
            onBack = { showPreview = false },
        ) {
            DsSectionFooter(stringResource(R.string.agent_memory_screen_preview_scope))
            val previewPhase = when {
                previewLoading -> 0
                error != null -> 1
                ctx == null || ctx.text.isBlank() -> 2
                else -> 3
            }
            DsMorphingContent(
                targetState = previewPhase,
                modifier = Modifier.fillMaxWidth(),
                label = "agent_memory_preview"
            ) { phase ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    when (phase) {
                        0 -> DsLoadingRow(stringResource(R.string.agent_memory_screen_preview_loading))
                        1 -> error?.let { ErrorText(it) }
                        2 -> Text(
                            stringResource(R.string.agent_memory_screen_preview_empty),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = muted
                        )
                        else -> ctx?.let { c ->
                            val more = if (c.more > 0) {
                                stringResource(R.string.agent_memory_screen_preview_more, c.more)
                            } else ""
                            Text(
                                stringResource(R.string.agent_memory_screen_preview_summary, c.always, c.listed, c.text.length, more),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = muted
                            )
                            SelectionContainer {
                                Text(
                                    c.text,
                                    style = AgclioDesign.typography.codeBlock
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    editing?.let { m ->
        MemoryEditor(
            storageScope = storageScope,
            memory = m,
            knownProjects = if (isDotNamespace) emptyList() else knownProjects,
            namespace = namespace,
            onDone = { editing = null },
            onOpenDistribution = if (!isDotNamespace && m.id.isNotBlank() && (!m.isProject || m.project.isNotBlank()) &&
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
    Spacer(Modifier.height(AgclioDesign.spacing.xs))
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
        DsSectionHeader(title)
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
    }
}

@Composable
private fun ErrorText(text: String) {
    DsHintBanner(text = text, tone = DsStatusTone.DANGER, modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm))
}

// Presentation only. The editor and project index must keep the exact file stem.
private val generatedSuffix = Regex("""(?:[-_]|^)[0-9a-fA-F]{16,}$""")

internal fun MemoryBridgeClient.Memory.rowTitle(): String {
    val summary = description.trim().lineSequence().first().trim()
    val label = summary.ifBlank {
        val readable = name.replace(generatedSuffix, "").trim()
        readable.ifBlank { nativeOrigin?.label.orEmpty() }
    }
    if (label.codePointCount(0, label.length) <= 32) return label
    val prefix = label.substring(0, label.offsetByCodePoints(0, 31))
    val split = prefix.indexOfAny(charArrayOf('。', '！', '？', ';', '；', '\n'))
    return if (split > 0) prefix.substring(0, split) else prefix.trimEnd() + "…"
}

internal fun MemoryBridgeClient.Memory.rowSubtitle(): String? {
    val filename = when {
        generatedSuffix.containsMatchIn(name) -> "…" + name.takeLast(6)
        description.isBlank() || name == description.trim() -> ""
        name.length <= 32 -> name
        else -> "…" + name.substring(name.offsetByCodePoints(name.length, -8))
    }
    return listOfNotNull(projectName.takeIf { isProject && it.isNotBlank() }, filename.takeIf { it.isNotBlank() })
        .joinToString(" · ").ifBlank { null }
}

@Composable
private fun MemoryCard(m: MemoryBridgeClient.Memory, onClick: () -> Unit) {
    val iconTint = if (m.isAlways) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val iconBg = if (m.isAlways) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
        else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
    DsSettingsRow(
        title = m.rowTitle().ifBlank { stringResource(R.string.agclio_chat_untitled) },
        subtitle = listOfNotNull(m.rowSubtitle(),
            m.nativeOrigin?.let { origin -> stringResource(R.string.agclio_memory_ui_native_origin, origin.label) + if (origin.isEdited(m.text)) stringResource(R.string.agclio_memory_ui_edited) else "" })
            .joinToString(" · ").takeIf { it.isNotBlank() },
        leading = {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(iconBg),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Memory,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(18.dp)
                )
            }
        },
        trailing = if (m.isAlways) {
            { DsStatusPill(label = stringResource(R.string.agclio_chat_memory_always), tone = DsStatusTone.SUCCESS) }
        } else null,
        showChevron = true,
        onClick = onClick
    )
}
