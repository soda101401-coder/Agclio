package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import androidx.activity.compose.BackHandler
import androidx.compose.ui.platform.LocalResources
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsMorphingContent

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MemoryEditor(
    storageScope: String,
    memory: MemoryBridgeClient.Memory,
    knownProjects: List<String>,
    namespace: String = MemoryBridgeClient.DEFAULT_NAMESPACE,
    onDone: () -> Unit,
    onOpenDistribution: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val isDotNamespace = namespace == MemoryBridgeClient.DOT_NAMESPACE
    val resources = LocalResources.current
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
        val before = MemoryBridgeClient.list(storageScope, namespace = namespace).getOrThrow().second.singleOrNull { it.id == memory.id }
        check(before == memory) { resources.getString(R.string.agclio_memory_ui_changed_before_read) }
        if (pathChanging && !isDotNamespace) distributor.requireUnpublished(memory, storageScope)
        val after = MemoryBridgeClient.list(storageScope, namespace = namespace).getOrThrow().second.singleOrNull { it.id == memory.id }
        check(after == memory) { resources.getString(R.string.agclio_memory_ui_changed_during_read) }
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
                    error = failure.message ?: resources.getString(R.string.agclio_memory_ui_check_version_failed)
                    saving = false
                    return@launch
                }
                val effectiveProject = !isDotNamespace && oneProject
                MemoryBridgeClient.save(
                    id = memory.id.ifBlank { null },
                    file = name.trim(),
                    scope = if (effectiveProject) "project" else "global",
                    project = if (effectiveProject) project.trim() else null,
                    mode = if (always) "always" else "passive",
                    description = description.trim(),
                    text = text.trim(),
                    storageScope = storageScope,
                    expected = memory.takeUnless { isNew },
                    namespace = namespace,
                ).onSuccess {
                    AgentMemory.changed()
                    onDone()
                }.onFailure {
                    error = it.message ?: resources.getString(R.string.agclio_memory_ui_save_failed)
                    saving = false
                }
            }
        },
        onBack = { if (!saving) onDismiss() },
        canSave = !saving && name.isNotBlank() && text.isNotBlank() && (isDotNamespace || !oneProject || project.isNotBlank())
    ) {
        Column(Modifier.fillMaxWidth()) {
            memory.nativeOrigin?.let { origin ->
                Text(
                    text = stringResource(R.string.agclio_memory_ui_import_summary, stringResource(R.string.agclio_memory_ui_native_origin, origin.label), origin.kind,
                        stringResource(if (origin.isEdited(memory.text)) R.string.agclio_memory_ui_import_edited else R.string.agclio_memory_ui_import_matches), origin.revision.take(12)),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
            }
            DsTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = stringResource(R.string.browser_screen_name),
                placeholder = stringResource(R.string.agclio_memory_ui_name_hint),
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
                placeholder = stringResource(R.string.agclio_memory_ui_memory_hint),
                colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
            )
            Spacer(Modifier.height(14.dp))
            Text(stringResource(R.string.agent_memory_screen_mode), style = MaterialTheme.typography.titleSmall)
            SettingsSegments(
                listOf(true to stringResource(R.string.agclio_memory_always), false to stringResource(R.string.agclio_memory_passive)),
                always, { always = it }
            )
            DsMorphingContent(
                targetState = always,
                modifier = Modifier.fillMaxWidth(),
                direction = { from, to -> (if (to) 0 else 1).compareTo(if (from) 0 else 1) },
                label = "agent_memory_mode_desc"
            ) { isAlways ->
                Text(stringResource(if (isAlways) R.string.agclio_memory_always_desc else R.string.agclio_memory_passive_desc),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(10.dp))
            if (!isDotNamespace) {
                Text(stringResource(R.string.agent_memory_screen_scope), style = MaterialTheme.typography.titleSmall)
                SettingsSegments(
                    listOf(false to stringResource(R.string.agclio_memory_all), true to stringResource(R.string.agclio_memory_project)),
                    oneProject, { oneProject = it }
                )
                DsMorphingContent(
                    targetState = oneProject,
                    modifier = Modifier.fillMaxWidth(),
                    direction = { from, to -> (if (to) 1 else 0).compareTo(if (from) 1 else 0) },
                    label = "agent_memory_scope_desc"
                ) { isOneProject ->
                    Text(stringResource(if (isOneProject) R.string.agclio_memory_project_desc else R.string.agclio_memory_all_desc),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DsExpandableContent(expanded = oneProject) {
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
            }
            error?.let {
                Spacer(Modifier.height(10.dp))
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }
            if (!isNew) {
                if (onOpenDistribution != null) {
                    Spacer(Modifier.height(12.dp))
                    DsSettingsGroup(1) {
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_memory_ui_view_distribution),
                            showChevron = true,
                            enabled = !saving,
                            onClick = onOpenDistribution
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                DsDangerRow(
                    label = stringResource(R.string.browser_screen_delete),
                    icon = DsRoundedIcons.Delete,
                    enabled = !saving,
                    onClick = { confirmDelete = true }
                )
            }
        }
    }

    if (confirmDelete) {
        DsConfirmDialog(
            title = stringResource(R.string.run_screen_delete, (memory.name.ifBlank { stringResource(R.string.agclio_memory_ui_untitled) }).toString()),
            message = if (onOpenDistribution != null) stringResource(R.string.agclio_memory_ui_delete_managed_warning)
                else stringResource(R.string.agclio_memory_ui_delete_normal_warning),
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
                        error = failure.message ?: resources.getString(R.string.agclio_memory_ui_delete_check_failed)
                        saving = false
                        return@launch
                    }
                    MemoryBridgeClient.delete(memory.id, storageScope, expected = memory, namespace = namespace).onSuccess {
                        AgentMemory.changed()
                        onDone()
                    }.onFailure {
                        error = it.message ?: resources.getString(R.string.agclio_memory_ui_delete_failed)
                        saving = false
                    }
                }
            },
            onDismiss = { confirmDelete = false },
            destructive = true
        )
    }
}

/** Explicit per-project publication; preserve all user-owned instructions. */
@Composable
internal fun ProjectMemoryIndexPanel(
    project: String,
    memories: List<MemoryBridgeClient.Memory>,
    storageScope: String,
    onClose: () -> Unit
) {
    val resources = LocalResources.current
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
    BackHandler(enabled = !confirm) { if (!busy) onClose() }
    LaunchedEffect(project, storageScope, memories, revision, busy) {
        if (!busy && inventory == null && inventoryError == null) {
            try {
                val result = distributor.observe(project, storageScope, memories)
                ensureActive()
                inventory = result
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { inventoryError = failure.message ?: resources.getString(R.string.agclio_memory_ui_index_check_failed) }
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
            error = failure.message ?: resources.getString(R.string.agclio_memory_ui_index_read_failed)
        } finally { busy = false }
    }
    SettingsPageBody {
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.agclio_memory_ui_back_shared), enabled = !busy, onClick = onClose)
        }
        Text(if (global) stringResource(R.string.agclio_memory_ui_global) else project, style = AgclioDesign.typography.rowSubtitle)
        var showDistGuide by remember(global, destination) { mutableStateOf(false) }
        DsDisclosureHeader(title = stringResource(R.string.agclio_memory_ui_path_help), expanded = showDistGuide, onToggle = { showDistGuide = !showDistGuide }, compact = true)
        DsExpandableContent(expanded = showDistGuide) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                Text(
                    text = if (global) stringResource(R.string.agclio_memory_ui_global_help)
                    else stringResource(R.string.agclio_memory_ui_project_help),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        DsSectionHeader(stringResource(R.string.agclio_memory_ui_status))
        val observed = inventory
        val observedByTarget = remember(observed) { observed?.associateBy { it.target }.orEmpty() }
        DsSettingsGroup(targets.size) { index ->
            val targetItem = targets[index]
            val item = observedByTarget[targetItem]
            val subtitle = when {
                item != null -> item.error ?: if (item.unresolved.isEmpty()) stringResource(R.string.agclio_memory_ui_assigned, item.references.size)
                    else stringResource(R.string.agclio_memory_ui_assigned_partial, item.references.size, item.unresolved.size)
                inventoryError != null -> null
                else -> stringResource(R.string.agclio_memory_ui_verify_indexes)
            }
            DsSettingsRow(
                title = targetItem.label,
                subtitle = subtitle,
                trailing = if (targets.size > 1) {
                    { ai.antigem.ui.designsystem.DsAnimatedSelectionCheck(selected = destination == targetItem) }
                } else null,
                showChevron = false,
                enabled = !busy,
                onClick = { if (!busy) { saved = null; destination = targetItem } }
            )
        }
        if (inventoryError != null) {
            DsHintBanner(text = inventoryError.orEmpty(), tone = DsStatusTone.DANGER)
            DsButton(text = stringResource(R.string.agclio_memory_ui_retry), kind = DsButtonKind.TEXT,
                enabled = !busy, onClick = { loaded = false; preview = null; saved = null; revision++ })
        }
        if (loaded && missingRefs > 0) Text(stringResource(R.string.agclio_memory_ui_orphaned_refs, missingRefs), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (entries.isNotEmpty()) {
            DsSettingsGroup(entries.size) { index ->
                val memory = entries[index]
                DsSettingsRow(
                    title = memory.rowTitle().ifBlank { stringResource(R.string.agclio_memory_ui_untitled) },
                    subtitle = memory.rowSubtitle(),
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
        DsButton(text = stringResource(R.string.agclio_memory_ui_preview_selected, selected.size), enabled = !busy && loaded, onClick = {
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
                    error = failure.message ?: resources.getString(R.string.agclio_memory_ui_index_preview_failed)
                } finally { busy = false }
            }
        })
        preview?.let { p ->
            Text(stringResource(R.string.agclio_memory_ui_destination, p.target.path), style = AgclioDesign.typography.rowSubtitle)
            Text(stringResource(R.string.agclio_memory_ui_old_block), style = AgclioDesign.typography.rowTitle)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(p.beforeBlock ?: stringResource(R.string.agclio_memory_ui_none), style = AgclioDesign.typography.codeBlock)
            }
            Text(stringResource(R.string.agclio_memory_ui_new_block), style = AgclioDesign.typography.rowTitle)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(p.afterBlock ?: stringResource(R.string.agclio_memory_ui_remove_all), style = AgclioDesign.typography.codeBlock)
            }
            p.registration?.let {
                Text(stringResource(R.string.agclio_memory_ui_append_native, it.path), style = AgclioDesign.typography.rowSubtitle)
                Text(".opencode/agclio-project-memory.md", style = AgclioDesign.typography.codeBlock)
            }
            DsButton(text = stringResource(R.string.agclio_memory_ui_publish_confirm), enabled = !busy && p.hasChanges, onClick = { confirm = true })
        }
        if (busy) DsLoadingRow(stringResource(R.string.agclio_memory_ui_verify_files))
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        saved?.let { DsHintBanner(text = it, tone = DsStatusTone.SUCCESS) }
    }
    if (confirm) {
        DsConfirmDialog(
            title = if (global) stringResource(R.string.agclio_memory_ui_update_global_title) else stringResource(R.string.agclio_memory_ui_update_project_title),
            message = stringResource(R.string.agclio_memory_ui_publish_warning),
            confirmLabel = stringResource(R.string.agclio_memory_ui_publish),
            dismissLabel = stringResource(R.string.accounts_ui_cancel), confirmEnabled = !busy && loaded && preview?.hasChanges == true,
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
                            saved = resources.getString(R.string.agclio_memory_ui_saved_index, result.path)
                            preview = null
                            missingRefs = 0
                            revision++
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = failure.message ?: resources.getString(R.string.agclio_memory_ui_publish_failed)
                            preview = null
                        } finally { busy = false }
                    }
                }
            }
        )
    }
}
