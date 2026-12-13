package ai.antigem.ui.settings

import ai.antigem.core.resources.R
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
                Text(
                    text = "${origin.label} 原生导入 · ${origin.kind} · " +
                        (if (origin.isEdited(memory.text)) "公共副本已编辑（不覆盖原生来源）" else "与导入片段一致") +
                        " · 版本 ${origin.revision.take(12)}",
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
            error?.let {
                Spacer(Modifier.height(10.dp))
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }
            if (!isNew) {
                if (onOpenDistribution != null) {
                    Spacer(Modifier.height(12.dp))
                    DsSettingsGroup(1) {
                        DsSettingsRow(
                            title = "查看知识分配",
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

/** Explicit per-project publication; preserve all user-owned instructions. */
@Composable
internal fun ProjectMemoryIndexPanel(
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
    SettingsPageBody {
        DsSettingsGroup(1) {
            DsSettingsRow(title = "返回公共记忆", enabled = !busy, onClick = onClose)
        }
        Text(if (global) "全局知识" else project, style = AgclioDesign.typography.rowSubtitle)
        var showDistGuide by remember(global, destination) { mutableStateOf(false) }
        DsDisclosureHeader(title = "原生索引路径说明", expanded = showDistGuide, onToggle = { showDistGuide = !showDistGuide }, compact = true)
        DsExpandableContent(expanded = showDistGuide) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                Text(
                    text = if (global) "将选中的全局记忆路径写入当前环境的 Agent 全局指令文件，正文按需读取。"
                    else "仅更新工作区 AGENTS.md 的 Agclio 管理区块，对所有模型生效。文件名可能随 Git 公开。",
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (targets.size > 1) {
            ai.antigem.ui.designsystem.DsSlidingSelector(
                options = targets.map {
                    ai.antigem.ui.designsystem.DsSegmentOption(it, it.label, enabled = !busy)
                },
                selected = destination,
                onSelect = { if (!busy) { saved = null; destination = it } },
                enabled = !busy, equalWidth = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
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
        } else if (inventoryError != null) {
            DsHintBanner(text = inventoryError.orEmpty(), tone = DsStatusTone.DANGER)
            DsButton(text = "重试", kind = DsButtonKind.TEXT,
                enabled = !busy, onClick = { loaded = false; preview = null; saved = null; revision++ })
        } else if (!busy) DsLoadingRow("正在核验各目标索引…")
        if (loaded && missingRefs > 0) Text("注：有 $missingRefs 条已发布引用没有匹配现存记忆，再次发布将清除它们。", style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
            Text("目标：${p.target.path}", style = AgclioDesign.typography.rowSubtitle)
            Text("原管理区块", style = AgclioDesign.typography.rowTitle)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(p.beforeBlock ?: "无", style = AgclioDesign.typography.codeBlock)
            }
            Text("新的管理区块", style = AgclioDesign.typography.rowTitle)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(p.afterBlock ?: "移除全部已发布引用", style = AgclioDesign.typography.codeBlock)
            }
            p.registration?.let {
                Text("追加原生 instructions 注册：${it.path}", style = AgclioDesign.typography.rowSubtitle)
                Text(".opencode/agclio-project-memory.md", style = AgclioDesign.typography.codeBlock)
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
