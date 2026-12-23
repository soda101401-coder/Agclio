package ai.antigem.ui.settings

import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private const val INSTRUCTION_OVERRIDDEN = "用户配置已保存，但有效值不同或尚未由 CLI 返回。"

private val instructionTitles = mapOf(
    "developer_instructions" to "开发者指令",
    "model_instructions_file" to "模型基础提示词文件",
    "experimental_compact_prompt_file" to "上下文压缩提示词文件",
    "include_environment_context" to "环境上下文",
    "include_environment_context_time" to "时间上下文",
    "include_permissions_instructions" to "权限说明",
    "include_apps_instructions" to "应用说明",
    "include_collaboration_mode_instructions" to "协作模式说明"
)

@Composable
internal fun CodexInstructionSettingsPage(backend: CodexSessionFacade, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val target = remember(backend) { backend.mcpSettingsTarget() }
    var snapshot by remember { mutableStateOf<CodexSessionFacade.NativeInstructionSettings?>(null) }
    var selectedKey by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var tone by remember { mutableStateOf(DsStatusTone.WARNING) }
    var discard by remember { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    var builtIn by remember { mutableStateOf<List<CodexSessionFacade.PromptSection>?>(null) }
    var builtInError by remember { mutableStateOf<String?>(null) }
    var builtInLoading by remember { mutableStateOf(false) }
    var expandedSection by remember { mutableStateOf(-1) }
    var instructionDraft by remember { mutableStateOf<String?>(null) }
    var instructionSaving by remember { mutableStateOf(false) }
    var instructionNotice by remember { mutableStateOf<Pair<String, DsStatusTone>?>(null) }
    fun loadBuiltIn() {
        if (builtInLoading) return
        builtInLoading = true
        builtInError = null
        scope.launch {
            backend.promptInputSections(target)
                .onSuccess {
                    builtIn = it
                    instructionDraft = null
                    expandedSection = -1
                }
                .onFailure { builtInError = it.message ?: "无法读取 Codex 内置指令" }
            builtInLoading = false
        }
    }
    fun saveOverride(text: String?) {
        if (instructionSaving) return
        instructionSaving = true
        instructionNotice = null
        scope.launch {
            backend.writeModelInstructions(text, target)
                .onSuccess { result ->
                    instructionNotice = when {
                        result.overridden -> INSTRUCTION_OVERRIDDEN to DsStatusTone.WARNING
                        text == null -> "已移除用户配置层的指令覆盖。" to DsStatusTone.SUCCESS
                        else -> "已保存覆盖，下一次会话生效。" to DsStatusTone.SUCCESS
                    }
                    builtIn = null
                    instructionDraft = null
                    loadBuiltIn()
                }
                .onFailure { instructionNotice = (it.message ?: "保存失败") to DsStatusTone.DANGER }
            instructionSaving = false
        }
    }
    val selected = snapshot?.fields?.firstOrNull { it.key == selectedKey }
    val dirty = selected?.let { draft != it.userValue.orEmpty() } == true
    val canEdit = selected?.let { !it.flag || it.reported } == true

    fun select(field: CodexSessionFacade.NativeInstructionField) {
        selectedKey = field.key
        draft = field.userValue.orEmpty()
    }

    suspend fun reload() {
        busy = true
        notice = null
        try {
            backend.nativeInstructionSettings(target).onSuccess {
                snapshot = it
                selectedKey = null
                draft = ""
            }.onFailure {
                snapshot = null
                tone = DsStatusTone.DANGER
                notice = it.message ?: "无法读取 Codex 原生配置"
            }
        } finally { busy = false }
    }

    fun write(value: String?) {
        val before = snapshot ?: return
        val field = selected ?: return
        if (busy || !canEdit) return
        busy = true
        notice = null
        scope.launch {
            try {
                backend.writeNativeInstruction(before, field.key, value).onSuccess { result ->
                    snapshot = result.settings
                    result.settings.fields.firstOrNull { it.key == field.key }?.let(::select)
                    tone = if (result.overridden) DsStatusTone.WARNING else DsStatusTone.SUCCESS
                    notice = if (result.overridden) INSTRUCTION_OVERRIDDEN
                        else "原生用户配置已保存并重新读取。"
                }.onFailure {
                    tone = DsStatusTone.DANGER
                    notice = (it.message ?: "无法保存") + "；请重新读取后再操作。"
                    snapshot = null
                    selectedKey = null
                }
            } finally { busy = false }
        }
    }

    LaunchedEffect(backend, target) { reload() }
    SettingsEditor(title = "Codex 原生上下文",
        onBack = { if (!busy) { if (dirty) discard = true else onDismiss() } },
        canSave = !busy && canEdit && dirty && (selected?.flag != true || draft in listOf("true", "false")),
        onSave = { write(draft) }) {
        snapshot?.let { state ->
            DsSectionHeader("Codex 配置", subtitle = state.configFile)
            DsSettingsGroup(state.fields.size) { index ->
                val field = state.fields[index]
                val effective = field.effective
                val value = when {
                    !field.reported -> "CLI 未返回该项"
                    field.flag -> when (effective) {
                        "true" -> "原生有效值：开启"
                        "false" -> "原生有效值：关闭"
                        else -> "原生有效值未知"
                    }
                    effective == null -> "未返回具体值"
                    else -> effective.take(80)
                }
                DsSettingsRow(title = instructionTitles[field.key] ?: field.key,
                    subtitle = value, showChevron = true, enabled = !busy && !dirty,
                    onClick = { select(field) })
            }
            SettingsSectionFooter("直接读写 Codex 用户配置。仅影响 CLI 实际支持的配置；项目、管理策略及已建立会话可能保留其他值。模型默认提示词正文和服务端系统指令并非此配置接口返回的内容。")
        }
        selected?.let { field ->
            SettingsContentCard {
                Text(instructionTitles[field.key] ?: field.key, style = AgclioDesign.typography.rowTitle)
                Text(field.key, style = AgclioDesign.typography.rowSubtitle)
                Text("有效值", style = AgclioDesign.typography.rowTitle)
                SelectionContainer {
                    Text(field.effective ?: "CLI 未返回具体值", style = AgclioDesign.typography.rowSubtitle)
                }
                Text("用户配置" + if (field.userValue == null) " · 未显式设置" else "",
                    style = AgclioDesign.typography.rowTitle)
                if (field.flag) {
                    if (field.reported) DsOptionRow(
                        title = instructionTitles[field.key] ?: field.key,
                        options = listOf(
                            DsSegmentOption("true", "开启"),
                            DsSegmentOption("false", "关闭")
                        ),
                        selected = draft,
                        onSelect = { if (!busy) draft = it },
                        enabled = !busy
                    ) else Text("此版本未声明原生状态，暂不提供开关。", style = AgclioDesign.typography.rowSubtitle)
                } else {
                    DsTextField(value = draft, onValueChange = { draft = it }, enabled = !busy,
                        placeholder = "未设置", singleLine = field.key.endsWith("_file"),
                        minLines = if (field.key.endsWith("_file")) 1 else 5,
                        maxLines = if (field.key.endsWith("_file")) 1 else 18, modifier = Modifier.fillMaxWidth())
                }
                DsJoinedActionPair(
                    first = DsAction(
                        label = "撤销编辑",
                        enabled = !busy && dirty,
                        onClick = { draft = field.userValue.orEmpty() }
                    ),
                    second = DsAction(
                        label = "恢复原生默认",
                        enabled = !busy && canEdit && field.userValue != null,
                        onClick = { reset = true }
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (!field.flag && field.key.endsWith("_file")) {
                SettingsSectionFooter("填写当前 CLI 环境中的原生文件路径。基础提示词覆盖可能改变模型行为；默认建议保留原生指令。")
            }
        }
        SettingsSection(
            title = "内置基础指令（可覆盖）",
            footer = "Codex 的基础指令编译在 CLI 二进制里，配置层读不到；读取后可直接查看模型实际收到的提示词，保存编辑将写入 ~/.codex/agclio-model-instructions.md 并以 model_instructions_file 覆盖官方基础提示词（不影响技能、多 Agent 等其余段落）。"
        ) {
            DsGroupedCard {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    DsButton(
                        text = if (builtIn == null) "读取内置指令" else "重新读取",
                        kind = DsButtonKind.SECONDARY,
                        enabled = !builtInLoading,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { loadBuiltIn() }
                    )
                    instructionNotice?.let { (message, noticeTone) -> DsHintBanner(text = message, tone = noticeTone) }
                    if (builtInLoading) DsLoadingRow("正在渲染 Codex 提示词…")
                    builtInError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    if (builtIn != null) {
                        DsHairlineDivider()
                        val current = instructionDraft
                            ?: builtIn!!.firstOrNull()?.text.orEmpty()
                        DsTextField(
                            value = current,
                            onValueChange = { instructionDraft = it },
                            enabled = !instructionSaving,
                            singleLine = false,
                            minLines = 6,
                            maxLines = 18,
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsActionPair(
                            secondaryLabel = "移除用户覆盖",
                            primaryLabel = if (instructionSaving) "保存中…" else "保存覆盖",
                            onSecondary = { saveOverride(null) },
                            onPrimary = { saveOverride(current) },
                            secondaryEnabled = !instructionSaving,
                            primaryEnabled = !instructionSaving && current.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                builtIn?.forEachIndexed { index, section ->
                    if (index == 0) DsHairlineDivider() else DsInsetDivider()
                    val open = expandedSection == index
                    DsSettingsRow(
                        title = "${section.role} · 第 ${index + 1} 段",
                        subtitle = "${section.text.length} 字符",
                        expanded = open,
                        onClick = { expandedSection = if (open) -1 else index }
                    )
                    DsExpandableContent(expanded = open) {
                        Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
                            SelectionContainer {
                                Text(section.text, style = AgclioDesign.typography.rowSubtitle)
                            }
                        }
                    }
                }
            }
        }
        if (busy) DsLoadingRow("正在读取原生配置…")
        notice?.let { DsHintBanner(text = it, tone = tone) }
    }
    if (discard) DsConfirmDialog(title = "放弃未保存修改？", message = "当前编辑尚未写入原生配置。",
        confirmLabel = "放弃", dismissLabel = "继续编辑", onDismiss = { discard = false },
        onConfirm = { discard = false; onDismiss() })
    if (reset) DsConfirmDialog(title = "恢复原生默认？", message = "移除当前用户层的设置；原生默认值或其他配置层仍可能生效。",
        confirmLabel = "恢复", dismissLabel = "取消", onDismiss = { reset = false },
        onConfirm = { reset = false; write(null) })
}
