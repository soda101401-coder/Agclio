package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsEmptyState

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.data.context.GlobalContext
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigSnapshot
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.data.agent.agy.OpenCodeInstructionField
import ai.antigem.data.agent.agy.nativeOpenCodeInstructionFields
import ai.antigem.data.agent.agy.editNativeOpenCodeInstruction
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.data.memory.NativeGlobalContextPublisher
import ai.antigem.data.memory.NativeGlobalContextTarget
import ai.antigem.data.memory.NativeGlobalContextObservation
import ai.antigem.data.memory.NativeGlobalContextState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsSoftSelectedFill

/**
 * Settings → Agents → Global context: the app's editable built-in context and the user's own
 * entries, each sent in the first message of a chat or with every message.
 */
@Composable
fun GlobalContextScreen(codex: ai.antigem.data.agent.codex.CodexChatBackend? = null) {
    val builtInOn by GlobalContext.builtInEnabled.collectAsState()
    val entries by GlobalContext.entries.collectAsState()
    val tellAgents by ai.antigem.data.render.RenderBundle.tellAgents.collectAsState()
    val renderActive by ai.antigem.data.render.RenderBundle.active.collectAsState()
    val a2uiOn = ai.antigem.data.render.RenderComponent.A2UI in renderActive
    var showBuiltIn by remember { mutableStateOf(false) }
    var showDeliveryPreview by remember { mutableStateOf(false) }
    var nativeFile by remember { mutableStateOf<Pair<String, AgyNativeConfigTarget>?>(null) }
    var editing by remember { mutableStateOf<GlobalContext.Entry?>(null) }
    var nativePage by remember { mutableStateOf(false) }
    var codexConfig by remember { mutableStateOf(false) }
    if (codexConfig && codex != null) {
        CodexInstructionSettingsPage(codex, onDismiss = { codexConfig = false })
        return
    }
    if (nativePage) {
        NativeGlobalContextPage(onBack = { nativePage = false })
        return
    }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(AgclioDesign.spacing.screenHorizontal),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg)
    ) {
        DsSettingsGroup(5) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.global_context_screen_built_in_context),
                    subtitle = GlobalContext.runtimeDisplayName.takeIf { it.isNotBlank() },
                    trailing = { DsSwitch(builtInOn, { GlobalContext.setBuiltInEnabled(it) }) }
                )
                4 -> DsSettingsRow(title = "图形渲染能力说明",
                    subtitle = "向模型说明已启用的图形及结构化输出格式",
                    trailing = { DsSwitch(tellAgents, { ai.antigem.data.render.RenderBundle.setTellAgents(it) }) })
                3 -> DsSettingsRow(title = "A2UI 结构化界面输出",
                    subtitle = "开启后引导模型以原生卡片、状态图标、进度条与柱状图输出",
                    trailing = { DsSwitch(a2uiOn, { ai.antigem.data.render.RenderBundle.setEnabled(ai.antigem.data.render.RenderComponent.A2UI, it) }) })
                2 -> DsSettingsRow(title = "应用实际注入预览",
                    subtitle = "查看新会话拼接的应用与用户指令",
                    icon = DsRoundedIcons.Context, showChevron = true,
                    onClick = { showDeliveryPreview = true })
                1 -> Column {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_chat_view_prompt),
                        icon = DsRoundedIcons.File,
                        showChevron = true,
                        onClick = { showBuiltIn = true }
                    )
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            DsSectionHeader(stringResource(R.string.agclio_chat_custom_context), modifier = Modifier.weight(1f))
            DsButton(text = stringResource(R.string.browser_screen_add),
                onClick = { editing = GlobalContext.Entry(title = "", text = "") },
                kind = DsButtonKind.TEXT, leadingIcon = DsRoundedIcons.Add)
        }
        Text(
            "优先级：工作区原生指令（AGENTS.md / CLAUDE.md，由各 CLI 自己读取） > 指定 Agent / 模型 > App 全局",
            style = AgclioDesign.typography.rowSubtitle,
            color = muted
        )
        val globalEntries = remember(entries) { entries.filter { !it.isProjectScoped } }
        if (globalEntries.isEmpty()) {
            DsEmptyState(icon = DsRoundedIcons.Context, title = stringResource(R.string.agclio_chat_no_context))
        } else {
            DsSettingsGroup(globalEntries.size) { index ->
                val e = globalEntries[index]
                val scopeLabel = when {
                    e.targetModels.isNotEmpty() -> "模型: ${e.targetModels.joinToString(", ")}"
                    e.targetAgents.isNotEmpty() -> e.targetAgents.joinToString(" / ") { code ->
                        when (code.uppercase()) {
                            "AGY" -> "Antigravity"
                            "CLAUDE" -> "Claude Code"
                            "CODEX" -> "Codex"
                            "OPENCODE" -> "OpenCode"
                            else -> code
                        }
                    }
                    else -> "全部通用"
                }
                val freqLabel = if (e.everyMessage) stringResource(R.string.agclio_chat_every_message)
                    else stringResource(R.string.agclio_chat_first_message)
                DsSettingsRow(
                    title = e.title.ifBlank { stringResource(R.string.agclio_chat_untitled) },
                    subtitle = "$scopeLabel · $freqLabel",
                    trailing = { DsSwitch(e.enabled, { GlobalContext.upsert(e.copy(enabled = it)) }) },
                    showChevron = true,
                    onClick = { editing = e }
                )
            }
        }
    }

    if (showBuiltIn) BuiltInContextEditor(onDismiss = { showBuiltIn = false })
    if (showDeliveryPreview) DeliveryContextPreview(onDismiss = { showDeliveryPreview = false })
    nativeFile?.let { (label, target) ->
        NativeContextFileEditor(label, target, onDismiss = { nativeFile = null })
    }

    editing?.let { e ->
        EntryEditor(
            entry = e,
            isNew = entries.none { it.id == e.id },
            onSave = { GlobalContext.upsert(it); editing = null },
            onDelete = { GlobalContext.delete(e.id); editing = null },
            onDismiss = { editing = null }
        )
    }
}


@Composable
private fun DeliveryContextPreview(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    // Subscribe to the actual composition inputs; this preview does not mark a chat as having received context.
    val enabled by GlobalContext.builtInEnabled.collectAsState()
    val template by GlobalContext.builtInTemplate.collectAsState()
    val entries by GlobalContext.entries.collectAsState()
    val active by ai.antigem.data.render.RenderBundle.active.collectAsState()
    val tellAgents by ai.antigem.data.render.RenderBundle.tellAgents.collectAsState()
    val preview = remember(runtime, enabled, template, entries, active, tellAgents) { GlobalContext.previewNewChat() }
    SettingsSubPage(title = "应用实际注入预览", onBack = onDismiss) {
        if (preview.isBlank()) DsEmptyState(icon = DsRoundedIcons.File, title = "没有应用注入内容")
        else SettingsContentCard { SelectionContainer { Text(preview, style = AgclioDesign.typography.rowSubtitle) } }
    }
}

@Composable
private fun BuiltInContextEditor(onDismiss: () -> Unit) {
    val custom by GlobalContext.builtInTemplate.collectAsState()
    val original = custom ?: GlobalContext.defaultBuiltInTemplate()
    var draft by remember { mutableStateOf(original) }
    var previewMode by remember { mutableStateOf(true) }
    var discard by remember { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    val dirty = draft != original
    SettingsEditor(
        title = stringResource(R.string.global_context_screen_built_in_context),
        onBack = { if (dirty) discard = true else onDismiss() },
        canSave = dirty,
        onSave = { GlobalContext.setBuiltInTemplate(draft); onDismiss() }
    ) {
        SettingsSegments(listOf(true to "预览", false to "编辑"), previewMode) { previewMode = it }
        if (previewMode) {
            ContextMarkdownPreview(GlobalContext.renderBuiltInTemplate(draft))
        } else {
            Text("保留 {{runtime_notes}} 可动态填入接收会话的运行环境说明；保存后新消息生效。", style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            DsTextField(value = draft, onValueChange = { draft = it },
                placeholder = "输入全局上下文指令…", singleLine = false,
                minLines = 10, maxLines = 24, modifier = Modifier.fillMaxWidth())
        }
        DsSettingsGroup(1) {
            DsSettingsRow(title = "恢复默认", icon = DsRoundedIcons.Refresh,
                enabled = draft != GlobalContext.defaultBuiltInTemplate(),
                onClick = { reset = true })
        }
    }
    if (discard) DsConfirmDialog(title = "放弃未保存修改？", message = "当前编辑尚未保存。",
        confirmLabel = "放弃", dismissLabel = "继续编辑", onDismiss = { discard = false },
        onConfirm = { discard = false; onDismiss() })
    if (reset) DsConfirmDialog(title = "恢复默认指令？", message = "将编辑内容替换为默认模板，保存后生效。",
        confirmLabel = "恢复", dismissLabel = "取消", onDismiss = { reset = false },
        onConfirm = { draft = GlobalContext.defaultBuiltInTemplate(); reset = false })
}

@Composable
private fun ContextMarkdownPreview(text: String) {
    if (text.isBlank()) {
        DsEmptyState(icon = DsRoundedIcons.File, title = "暂无内容")
    } else {
        SettingsContentCard {
            SelectionContainer { MarkdownContent(content = text) }
        }
    }
}

@Composable
internal fun NativeContextFileEditor(label: String, target: AgyNativeConfigTarget, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<AgyNativeConfigSnapshot?>(null) }
    var draft by remember { mutableStateOf("") }
    var previewMode by remember { mutableStateOf(true) }
    var instructionField by remember { mutableStateOf<OpenCodeInstructionField?>(null) }
    var instructionText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var confirmReload by remember { mutableStateOf(false) }
    val initialRuntimeId = remember { runtime.id }
    val sameRuntime = runtime.id == initialRuntimeId
    val dirty = snapshot?.let { it.text != draft } == true
    LaunchedEffect(reload) {
        if (runtime.id != initialRuntimeId) return@LaunchedEffect
        busy = true
        error = null
        try {
            val result = manager.inspect(target)
            check(result.runtimeId == initialRuntimeId) { "运行环境已切换，请重新打开文件。" }
            snapshot = result
            draft = result.text
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "无法读取原生文件。" }
        finally { busy = false }
    }
    SettingsEditor(title = label,
        onBack = { if (!busy) { if (dirty) discard = true else onDismiss() } },
        canSave = !busy && sameRuntime && dirty,
        onSave = {
            val before = snapshot
            if (!busy && sameRuntime && before != null && dirty) {
                busy = true
                error = null
                val text = draft
                scope.launch {
                    try {
                        manager.save(before, text)
                        onDismiss()
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (failure: Exception) { error = failure.message ?: "保存失败。" }
                    finally { busy = false }
                }
            }
        }) {
        if (!sameRuntime) DsHintBanner(text = "运行环境已切换，请返回后重新打开文件。", tone = DsStatusTone.WARNING)
        snapshot?.let { state ->
            DsSectionHeader(if (state.exists) "原生文件" else "尚无文件 · 保存时创建",
                subtitle = state.path)
            SettingsSegments(listOf(true to "预览", false to "编辑"), previewMode) { previewMode = it }
            if (!state.kind.markdown) {
                var showOpenCodeGuide by remember { mutableStateOf(false) }
                DsDisclosureHeader(title = "OpenCode 配置字段说明", expanded = showOpenCodeGuide, onToggle = { showOpenCodeGuide = !showOpenCodeGuide }, compact = true)
                DsExpandableContent(expanded = showOpenCodeGuide) {
                    Text("instructions 为额外指令文件，agents 的 system（旧版 agent 的 prompt）为 Agent 提示词；字段编辑保留其他原生设置，原始配置可能含密钥。", style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val fields = remember(state.kind, draft) {
                    runCatching { nativeOpenCodeInstructionFields(state.kind, draft) }.getOrNull()
                }
                if (fields != null && fields.isNotEmpty()) {
                    DsSettingsGroup(fields.size) { index ->
                        val field = fields[index]
                        DsSettingsRow(title = field.title,
                            subtitle = if (field.value == null) "继承默认" else "已配置",
                            showChevron = true, enabled = !busy && sameRuntime,
                            onClick = { instructionField = field; instructionText = field.editText() })
                    }
                }
            }
            if (previewMode) {
                if (state.kind.markdown) ContextMarkdownPreview(draft)
            } else DsTextField(value = draft, onValueChange = { draft = it },
                placeholder = if (state.kind.markdown) "输入原生指令文件内容…" else "编辑原生 JSON / JSONC 配置…",
                enabled = !busy && sameRuntime, singleLine = false, minLines = 10, maxLines = 24,
                modifier = Modifier.fillMaxWidth())
        }
        if (busy) DsLoadingRow("正在处理原生文件…")
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

    }
    instructionField?.let { field ->
        DsConfirmDialog(title = field.title, message = if (field.array) "输入 JSON 字符串数组，例如 [\"docs/rules.md\"]。" else "编辑原生 Agent 提示词。",
            confirmLabel = "应用", dismissLabel = "取消", onDismiss = { instructionField = null },
            onConfirm = {
                val before = snapshot
                if (before != null && !busy && sameRuntime) {
                    try {
                        draft = editNativeOpenCodeInstruction(before.kind, draft, field, instructionText)
                        error = null
                        instructionField = null
                    } catch (failure: Exception) { error = failure.message ?: "无法编辑该字段。" }
                }
            }, content = {
                DsTextField(value = instructionText, onValueChange = { instructionText = it },
                    singleLine = false, minLines = 4, maxLines = 12, modifier = Modifier.fillMaxWidth())
            })
    }
    if (discard) DsConfirmDialog(title = "放弃未保存修改？", message = "当前编辑尚未写入原生文件。",
        confirmLabel = "放弃", dismissLabel = "继续编辑", onDismiss = { discard = false },
        onConfirm = { discard = false; onDismiss() })
    if (confirmReload) DsConfirmDialog(title = "重新读取原生文件？", message = "未保存的修改将被丢弃。",
        confirmLabel = "重新读取", dismissLabel = "取消", onDismiss = { confirmReload = false },
        onConfirm = { confirmReload = false; reload++ })
}

@Composable
internal fun EntryEditor(
    entry: GlobalContext.Entry,
    isNew: Boolean,
    onSave: (GlobalContext.Entry) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    var title by remember { mutableStateOf(entry.title) }
    var text by remember { mutableStateOf(entry.text) }
    var everyMessage by remember { mutableStateOf(entry.everyMessage) }
    var scopeMode by remember {
        mutableStateOf(
            when {
                entry.targetModels.isNotEmpty() -> "model"
                entry.targetAgents.isNotEmpty() -> "agent"
                else -> "all"
            }
        )
    }
    var selectedAgents by remember { mutableStateOf(entry.targetAgents) }
    var modelKeywordsText by remember { mutableStateOf(entry.targetModels.joinToString(", ")) }
    var confirmDelete by remember { mutableStateOf(false) }
    val isProject = entry.isProjectScoped
    val parsedModels = remember(modelKeywordsText) {
        modelKeywordsText.split(',', '，', '\n').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }
    val scopeValid = isProject || scopeMode == "all" ||
        (scopeMode == "agent" && selectedAgents.isNotEmpty()) ||
        (scopeMode == "model" && parsedModels.isNotEmpty())

    SettingsEditor(
        title = if (isProject) {
            if (isNew) "新建项目上下文" else "编辑项目上下文"
        } else {
            stringResource(if (isNew) R.string.global_context_screen_new_context else R.string.global_context_screen_edit_context)
        },
        onBack = onDismiss,
        canSave = text.isNotBlank() && scopeValid,
        onSave = {
            onSave(
                entry.copy(
                    title = title.trim(),
                    text = text.trim(),
                    everyMessage = everyMessage,
                    nativeOnly = false,
                    targetAgents = if (!isProject && scopeMode == "agent") selectedAgents else emptySet(),
                    targetModels = if (!isProject && scopeMode == "model") parsedModels else emptySet()
                )
            )
        }
    ) {
        if (isProject) {
            Text(
                text = "项目上下文具有最高优先级，冲突时会覆盖全局通用与 Agent / 模型专属上下文。",
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
        DsTextField(
            value = title,
            onValueChange = { title = it },
            singleLine = true,
            label = stringResource(R.string.global_context_screen_title),
            placeholder = stringResource(R.string.global_context_screen_e_g_language),
            modifier = Modifier.fillMaxWidth()
        )
        DsTextField(
            value = text,
            onValueChange = { text = it },
            label = stringResource(R.string.global_context_screen_what_the_agent_should_know_or_do),
            singleLine = false,
            minLines = 5,
            maxLines = 12,
            modifier = Modifier.fillMaxWidth(),
            placeholder = if (isProject) "输入仅对当前项目生效的规则或背景信息…" else "输入全局指令或背景信息…",
            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
        )
        if (!isProject) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                Text("生效范围", style = MaterialTheme.typography.titleSmall)
                SettingsSegments(
                    options = listOf("all" to "全部通用", "agent" to "指定 Agent", "model" to "指定模型"),
                    selected = scopeMode,
                    onSelect = { scopeMode = it }
                )
                when (scopeMode) {
                    "agent" -> {
                        val agentChoices = listOf(
                            "AGY" to "Antigravity",
                            "CLAUDE" to "Claude Code",
                            "CODEX" to "Codex",
                            "OPENCODE" to "OpenCode"
                        )
                        DsSettingsGroup(agentChoices.size) { index ->
                            val (code, label) = agentChoices[index]
                            val checked = code in selectedAgents
                            DsSettingsRow(
                                title = label,
                                trailing = {
                                    DsSwitch(checked = checked, onCheckedChange = { on ->
                                        selectedAgents = if (on) selectedAgents + code else selectedAgents - code
                                    })
                                },
                                onClick = {
                                    selectedAgents = if (checked) selectedAgents - code else selectedAgents + code
                                }
                            )
                        }
                    }
                    "model" -> {
                        DsTextField(
                            value = modelKeywordsText,
                            onValueChange = { modelKeywordsText = it },
                            singleLine = false,
                            minLines = 2,
                            maxLines = 4,
                            label = "目标模型（逗号分隔）",
                            placeholder = "例如：claude-sonnet-5-5, gpt-5.4, gemini-3",
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            "支持模型 ID 或名称关键词（不区分大小写），命中当前会话模型时自动注入。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    else -> {
                        Text(
                            "对所有 Agent 与所有模型自动生效；若同会话命中专属或项目上下文，后者优先级更高。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            Text(stringResource(R.string.global_context_screen_when_to_send), style = MaterialTheme.typography.titleSmall)
            SettingsSegments(
                listOf("first" to stringResource(R.string.agclio_context_first), "every" to stringResource(R.string.agclio_context_every)),
                if (everyMessage) "every" else "first",
                { everyMessage = it == "every" }
            )
            Text(
                stringResource(if (everyMessage) R.string.agclio_context_every_desc else R.string.agclio_context_first_desc),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!isNew) {
            DsButton(
                text = stringResource(R.string.browser_screen_delete),
                onClick = { confirmDelete = true },
                kind = DsButtonKind.SECONDARY,
                minHeight = 36.dp,
                modifier = Modifier.fillMaxWidth(),
                contentColor = MaterialTheme.colorScheme.error
            )
        }
    }

    if (confirmDelete) {
        DsConfirmDialog(
            title = stringResource(R.string.run_screen_delete, (entry.title.ifBlank { "无标题" }).toString()),
            message = stringResource(R.string.global_context_screen_new_messages_will_no_longer_carry_it),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { confirmDelete = false; onDelete() },
            onDismiss = { confirmDelete = false },
            destructive = true
        )
    }
}


@Composable
private fun NativeGlobalContextPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val publisher = remember(context) { NativeGlobalContextPublisher(context) }
    val entries by GlobalContext.entries.collectAsState()
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    key(runtime.id) {
        NativeGlobalContextRuntimePage(runtime.id, publisher, entries, onBack)
    }
}

@Composable
private fun NativeGlobalContextRuntimePage(
    runtimeId: String,
    publisher: NativeGlobalContextPublisher,
    entries: List<GlobalContext.Entry>,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf(NativeGlobalContextTarget.CODEX) }
    val nativeEntries = remember(entries) { entries.filter { it.enabled && it.nativeOnly && it.text.isNotBlank() } }
    var preview by remember(target, nativeEntries) { mutableStateOf<NativeGlobalContextPublisher.Preview?>(null) }
    val pageOperation = rememberSettingsOperation()
    val busy by pageOperation.busy
    var message by remember(target) { mutableStateOf<String?>(null) }
    var messageTone by remember(target) { mutableStateOf(DsStatusTone.NEUTRAL) }
    var confirm by remember(target, nativeEntries) { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var observations by remember(nativeEntries, revision) { mutableStateOf<Map<NativeGlobalContextTarget, NativeGlobalContextObservation>>(emptyMap()) }
    val checking = observations.size < NativeGlobalContextTarget.entries.size
    LaunchedEffect(runtimeId, nativeEntries, revision, busy) {
        if (!busy) {
            for (destination in NativeGlobalContextTarget.entries) {
                if (observations.containsKey(destination)) continue
                val result = publisher.observe(destination, runtimeId, nativeEntries)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                observations = observations + (destination to result)
            }
        }
    }
    fun inspect(remove: Boolean) {
        pageOperation.launch(scope, onStart = { preview = null; message = null }) {
            try { preview = publisher.preview(target, remove, expectedRuntimeId = runtimeId) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { messageTone = DsStatusTone.DANGER; message = failure.message ?: "读取失败。" }
        }
    }
    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(AgclioDesign.spacing.screenHorizontal),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg)) {
        DsSettingsGroup(1) {
            DsSettingsRow(title = "返回全局上下文", enabled = !busy, onClick = onBack)
        }
        DsSectionHeader("原生指令同步状态", subtitle = "当前运行环境 · 已启用 ${entries.count { it.nativeOnly && it.enabled && it.text.isNotBlank() }} 条原生指令")
        if (checking && !busy) ai.antigem.ui.designsystem.DsLoadingRow("正在核验各目标文件…")
        DsSettingsGroup(NativeGlobalContextTarget.entries.size) { index ->
            val destination = NativeGlobalContextTarget.entries[index]
            val observation = observations[destination]
            val state = observation?.state
            val label = if (observation?.diagnostic != null && state != NativeGlobalContextState.UNAVAILABLE)
                "${state?.label.orEmpty()} · 加载路径待确认" else state?.label ?: "核验中"
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(title = destination.label,
                    subtitle = label, enabled = !busy)
                observation?.let { item ->
                    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        item.path?.let { SelectionContainer { Text(it, style = AgclioDesign.typography.rowSubtitle) } }
                        item.diagnostic?.let { ai.antigem.ui.designsystem.DsHintBanner(text = it,
                            tone = if (state == NativeGlobalContextState.UNAVAILABLE) DsStatusTone.DANGER else DsStatusTone.WARNING) }
                    }
                }
            }
        }
        DsSectionHeader("同步目标")
        ai.antigem.ui.designsystem.DsSlidingSelector(
            options = NativeGlobalContextTarget.entries.map { ai.antigem.ui.designsystem.DsSegmentOption(it, it.label) },
            selected = target, onSelect = { if (!busy) target = it },
            enabled = !busy, modifier = Modifier.fillMaxWidth())
        ai.antigem.ui.designsystem.DsActionPair(
            secondaryLabel = "预览撤销", primaryLabel = "预览同步",
            onSecondary = { inspect(true) }, onPrimary = { inspect(false) },
            primaryEnabled = !busy, secondaryEnabled = !busy)
        preview?.let { p ->
            DsSectionHeader("同步预览", subtitle = p.snapshot.path)
            DsSectionHeader("当前管理区块")
            ContextMarkdownPreview(p.before.orEmpty())
            DsSectionHeader("同步后管理区块")
            ContextMarkdownPreview(p.after.orEmpty())
            DsButton(
                text = "确认写入",
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy && p.changed,
                onClick = { confirm = true }
            )
            if (!p.changed) SettingsSectionFooter("受管内容已一致，无需写入。")
        }
        if (busy) ai.antigem.ui.designsystem.DsLoadingRow("正在核对原生指令…")
        message?.let { ai.antigem.ui.designsystem.DsHintBanner(text = it, tone = messageTone) }
    }
    if (confirm) DsConfirmDialog(title = "同步原生全局指令",
        message = "仅替换目标文件中的 Agclio 管理区块，保留其他用户指令。原生 CLI 可能需要重新启动或新建会话才能生效。",
        confirmLabel = "写入", dismissLabel = "取消", confirmEnabled = !busy && preview?.changed == true, onDismiss = { confirm = false },
        onConfirm = {
            confirm = false
            val p = preview
            if (!busy && p?.changed == true) {
                pageOperation.launch(scope) {
                    try {
                        val result = publisher.publish(p)
                        preview = null
                        messageTone = DsStatusTone.SUCCESS
                        message = "已保存并核对 ${result.path}；实际加载由 CLI 确认。"
                        revision++
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        preview = null
                        messageTone = DsStatusTone.DANGER
                        message = failure.message ?: "同步失败，请重新预览。"
                        revision++
                    }
                }
            }
        })
}
