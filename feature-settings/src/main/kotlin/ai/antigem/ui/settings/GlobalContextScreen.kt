package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsEmptyState
import androidx.compose.material.icons.outlined.Description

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Psychology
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
import ai.antigem.theme.AntiGemDesign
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

/** The row on Settings → Agents that opens [GlobalContextScreen]. */
@Composable
fun GlobalContextEntryRow(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val builtInOn by GlobalContext.builtInEnabled.collectAsState()
    val entries by GlobalContext.entries.collectAsState()
    val own = entries.count { it.enabled }
    DsGroupedCard(modifier = modifier) {
        DsSettingsRow(
            title = stringResource(R.string.global_context_screen_global_context),
            subtitle = stringResource(
                R.string.global_context_screen_built_in_of_yours_on,
                (if (builtInOn) "on" else "off").toString(),
                own.toString()
            ),
            icon = DsRoundedIcons.Context,
            showChevron = true,
            onClick = onClick
        )
    }
}

/**
 * Settings → Agents → Global context: the app's editable built-in context and the user's own
 * entries, each sent in the first message of a chat or with every message.
 */
@Composable
fun GlobalContextScreen(codex: ai.antigem.data.agent.codex.CodexChatBackend? = null) {
    val builtInOn by GlobalContext.builtInEnabled.collectAsState()
    val entries by GlobalContext.entries.collectAsState()
    val tellAgents by ai.antigem.data.render.RenderBundle.tellAgents.collectAsState()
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
    val project by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsState()

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(AntiGemDesign.spacing.screenHorizontal),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg)
    ) {
        Text(stringResource(R.string.agclio_chat_global_scope),
            style = AntiGemDesign.typography.rowSubtitle, color = muted)

        DsSettingsGroup(4) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.global_context_screen_built_in_context),
                    subtitle = GlobalContext.runtimeDisplayName.takeIf { it.isNotBlank() },
                    trailing = { DsSwitch(builtInOn, { GlobalContext.setBuiltInEnabled(it) }) }
                )
                3 -> DsSettingsRow(title = "图形渲染能力说明",
                    subtitle = "向模型说明已启用的图形及结构化输出格式",
                    trailing = { DsSwitch(tellAgents, { ai.antigem.data.render.RenderBundle.setTellAgents(it) }) })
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
        if (entries.isEmpty()) {
            DsEmptyState(icon = DsRoundedIcons.Context, title = stringResource(R.string.agclio_chat_no_context))
        } else {
            DsSettingsGroup(entries.size) { index ->
                val e = entries[index]
                DsSettingsRow(
                    title = e.title.ifBlank { stringResource(R.string.agclio_chat_untitled) },
                    subtitle = if (e.nativeOnly) "原生文件 · 不拼接消息" else if (e.everyMessage) stringResource(R.string.agclio_chat_every_message) else stringResource(R.string.agclio_chat_first_message),
                    trailing = { DsSwitch(e.enabled, { GlobalContext.upsert(e.copy(enabled = it)) }) },
                    showChevron = true,
                    onClick = { editing = e }
                )
            }
        }
        DsSectionHeader("CLI 原生指令")
        val nativeTargets = NativeGlobalContextTarget.entries.map { it.label to it.kind } +
            listOf("Claude 用户指令" to AgyNativeConfigKind.CLAUDE_USER_MD,
                "Codex 覆盖指令" to AgyNativeConfigKind.CODEX_USER_OVERRIDE,
                "AGY GEMINI.md" to AgyNativeConfigKind.GEMINI_MD,
                "AGY config/AGENTS.md" to AgyNativeConfigKind.CONFIG_AGENTS_MD,
                "AGY config/GEMINI.md" to AgyNativeConfigKind.CONFIG_GEMINI_MD,
                "OpenCode 用户配置（默认 JSON 路径）" to AgyNativeConfigKind.OPENCODE_USER_JSON,
                "OpenCode 用户配置（默认 JSONC 路径）" to AgyNativeConfigKind.OPENCODE_USER_JSONC)
        DsSettingsGroup(nativeTargets.size) { index ->
            val item = nativeTargets[index]
            DsSettingsRow(title = item.first, subtitle = "~/" + item.second.relativePath,
                icon = DsRoundedIcons.File, showChevron = true, onClick = { nativeFile = item.first to AgyNativeConfigTarget(item.second) })
        }
        DsSectionHeader("项目原生指令")
        val workspace = project?.path?.takeIf { it.isNotBlank() }
        if (workspace != null) {
            val projectKinds = listOf("AGENTS.md · Codex / AGY / OpenCode" to AgyNativeConfigKind.AGENTS_MD,
                "AGENTS.override.md · Codex" to AgyNativeConfigKind.CODEX_PROJECT_OVERRIDE,
                "GEMINI.md · AGY" to AgyNativeConfigKind.GEMINI_MD,
                "CLAUDE.md · Claude" to AgyNativeConfigKind.CLAUDE_PROJECT_MD,
                ".claude/CLAUDE.md · Claude" to AgyNativeConfigKind.CLAUDE_PROJECT_DIR_MD,
                "opencode.json" to AgyNativeConfigKind.OPENCODE_PROJECT_JSON,
                "opencode.jsonc" to AgyNativeConfigKind.OPENCODE_PROJECT_JSONC,
                ".opencode/opencode.json" to AgyNativeConfigKind.OPENCODE_DIR_JSON,
                ".opencode/opencode.jsonc" to AgyNativeConfigKind.OPENCODE_DIR_JSONC)
            Text(workspace, style = AntiGemDesign.typography.rowSubtitle, color = muted)
            DsSettingsGroup(projectKinds.size) { index ->
                val item = projectKinds[index]
                DsSettingsRow(title = item.first, icon = DsRoundedIcons.File, showChevron = true,
                    onClick = { nativeFile = item.first to AgyNativeConfigTarget(item.second, workspace = workspace) })
            }
        } else DsHintBanner(text = "打开项目后可编辑其原生指令文件。")
        SettingsSection(title = "高级与同步") {
            DsSettingsGroup(if (codex != null) 2 else 1) { index ->
                if (codex != null && index == 0) {
                    DsSettingsRow(
                        title = "Codex 原生上下文配置",
                        subtitle = "开发者指令、基础提示词文件及动态上下文",
                        icon = DsRoundedIcons.Context,
                        showChevron = true,
                        onClick = { codexConfig = true }
                    )
                } else {
                    DsSettingsRow(
                        title = "原生全局指令同步",
                        subtitle = "预览、发布及撤销各 CLI 用户级指令",
                        icon = DsRoundedIcons.Context,
                        showChevron = true,
                        onClick = { nativePage = true }
                    )
                }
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
        DsHintBanner(text = "这是当前环境新会话的应用消息前缀预览，不包含 CLI 自行加载的原生指令、历史或模型服务端指令。旧会话只发送需要更新的部分。")
        if (preview.isBlank()) DsEmptyState(icon = DsRoundedIcons.File, title = "没有应用注入内容")
        else SettingsContentCard { SelectionContainer { Text(preview, style = AntiGemDesign.typography.rowSubtitle) } }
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
            DsHintBanner(text = "保留 {{runtime_notes}} 可动态填入接收会话的运行环境说明。保存后，新消息将使用更新后的指令。")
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
private fun NativeContextFileEditor(label: String, target: AgyNativeConfigTarget, onDismiss: () -> Unit) {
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
            DsHintBanner(text = "直接编辑当前环境所选作用域的原生文件。CLI 自定义路径和加载结果以 CLI 为准；全局同步操作仅重建 Agclio 管理区块。")
            SettingsSegments(listOf(true to "预览", false to "编辑"), previewMode) { previewMode = it }
            if (!state.kind.markdown) {
                DsHintBanner(text = "OpenCode 原生配置：instructions 为额外指令文件，agents 的 system（旧版 agent 的 prompt）为 Agent 提示词。字段编辑保留其他原生设置；原始配置可能含密钥。")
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
                else DsHintBanner(text = "选择上方字段进行编辑，或切换到编辑查看原始配置。")
            } else DsTextField(value = draft, onValueChange = { draft = it },
                placeholder = if (state.kind.markdown) "输入原生指令文件内容…" else "编辑原生 JSON / JSONC 配置…",
                enabled = !busy && sameRuntime, singleLine = false, minLines = 10, maxLines = 24,
                modifier = Modifier.fillMaxWidth())
        }
        if (busy) DsLoadingRow("正在处理原生文件…")
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        DsSettingsGroup(1) {
            DsSettingsRow(title = "重新读取", icon = DsRoundedIcons.Refresh, enabled = !busy && sameRuntime,
                onClick = { if (dirty) confirmReload = true else reload++ })
        }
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
private fun EntryEditor(
    entry: GlobalContext.Entry,
    isNew: Boolean,
    onSave: (GlobalContext.Entry) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    var title by remember { mutableStateOf(entry.title) }
    var text by remember { mutableStateOf(entry.text) }
    var everyMessage by remember { mutableStateOf(entry.everyMessage) }
    var nativeOnly by remember { mutableStateOf(entry.nativeOnly) }
    var confirmDelete by remember { mutableStateOf(false) }
    SettingsEditor(
        title = stringResource(if (isNew) R.string.global_context_screen_new_context else R.string.global_context_screen_edit_context),
        onBack = onDismiss,
        canSave = text.isNotBlank(),
        onSave = { onSave(entry.copy(title = title.trim(), text = text.trim(), everyMessage = everyMessage && !nativeOnly, nativeOnly = nativeOnly)) }
    ) {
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
            placeholder = "输入全局指令或背景信息…",
            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
        )
        Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            Text(stringResource(R.string.global_context_screen_when_to_send), style = MaterialTheme.typography.titleSmall)
            if (isNew || !entry.nativeOnly) {
                val options = listOf("first" to stringResource(R.string.agclio_context_first),
                    "every" to stringResource(R.string.agclio_context_every)) +
                    if (isNew) listOf("native" to "原生文件") else emptyList()
                SettingsSegments(options, if (nativeOnly) "native" else if (everyMessage) "every" else "first",
                    { nativeOnly = it == "native"; everyMessage = it == "every" })
            }
            Text(if (nativeOnly) "只通过用户确认后发布到原生文件，不拼接到聊天消息。修改、停用或删除后需重新同步所有已发布的目标。"
                else stringResource(if (everyMessage) R.string.agclio_context_every_desc else R.string.agclio_context_first_desc),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!isNew) {
            DsButton(
                text = stringResource(R.string.browser_screen_delete),
                onClick = { confirmDelete = true },
                kind = DsButtonKind.OUTLINE,
                minHeight = 36.dp,
                modifier = Modifier.fillMaxWidth(),
                contentColor = MaterialTheme.colorScheme.error
            )
        }
    }

    if (confirmDelete) {
        DsConfirmDialog(
            title = stringResource(R.string.run_screen_delete, (entry.title.ifBlank { "无标题" }).toString()),
            message = if (entry.nativeOnly) "删除应用条目不会自动修改已发布的原生文件；请重新同步或撤销对应 CLI 的管理区块。" else stringResource(R.string.global_context_screen_new_messages_will_no_longer_carry_it),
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
    var busy by remember { mutableStateOf(false) }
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
        if (busy) return
        busy = true
        preview = null
        message = null
        scope.launch {
            try { preview = publisher.preview(target, remove, expectedRuntimeId = runtimeId) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { messageTone = DsStatusTone.DANGER; message = failure.message ?: "读取失败。" }
            finally { busy = false }
        }
    }
    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(AntiGemDesign.spacing.screenHorizontal),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg)) {
        DsSettingsGroup(1) {
            DsSettingsRow(title = "返回全局上下文", enabled = !busy, onClick = onBack)
        }
        ai.antigem.ui.designsystem.DsHintBanner(text = "仅同步标记为原生文件的启用指令，当前 ${entries.count { it.nativeOnly && it.enabled && it.text.isNotBlank() }} 条。不包含应用内置提示、每轮指令或历史。原生文件可被同一运行环境的其他 CLI 使用，不能视为账户隔离。")
        ai.antigem.ui.designsystem.DsHintBanner(text = "此处管理默认用户级路径；自定义配置、CLI 启动参数及真实加载状态以原生客户端为准。每个目标独立发布；停用、修改、删除指令后请重新同步已发布目标。")
        DsSectionHeader("原生指令同步状态", subtitle = "当前运行环境 · 按实际文件核验，不代表 CLI 已加载")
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
                        item.path?.let { SelectionContainer { Text(it, style = AntiGemDesign.typography.rowSubtitle) } }
                        item.diagnostic?.let { ai.antigem.ui.designsystem.DsHintBanner(text = it,
                            tone = if (state == NativeGlobalContextState.UNAVAILABLE) DsStatusTone.DANGER else DsStatusTone.WARNING) }
                    }
                }
            }
        }
        DsButton(text = if (checking && !busy) "重新核验全部" else "刷新同步状态",
            kind = DsButtonKind.TEXT, enabled = !busy, onClick = { revision++ })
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
                busy = true
                scope.launch {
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
                    } finally { busy = false }
                }
            }
        })
}
