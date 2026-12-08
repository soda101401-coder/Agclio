package ai.antigem.ui.settings

import androidx.compose.ui.Alignment
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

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
internal fun CodexInstructionSettingsPage(backend: CodexChatBackend, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val target = remember(backend) { backend.mcpSettingsTarget() }
    var snapshot by remember { mutableStateOf<CodexChatBackend.NativeInstructionSettings?>(null) }
    var selectedKey by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var tone by remember { mutableStateOf(DsStatusTone.WARNING) }
    var discard by remember { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    val selected = snapshot?.fields?.firstOrNull { it.key == selectedKey }
    val dirty = selected?.let { draft != it.userValue.orEmpty() } == true
    val canEdit = selected?.let { !it.flag || it.reported } == true

    fun select(field: CodexChatBackend.NativeInstructionField) {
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
                    notice = if (result.overridden) "用户配置已保存，但有效值不同或尚未由 CLI 返回。"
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
        DsHintBanner(text = "直接读写 Codex 用户配置。仅影响 CLI 实际支持的配置；项目、管理策略及已建立会话可能保留其他值。模型默认提示词正文和服务端系统指令并非此配置接口返回的内容。")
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
        }
        selected?.let { field ->
            SettingsContentCard {
                Text(instructionTitles[field.key] ?: field.key, style = AntiGemDesign.typography.rowTitle)
                Text(field.key, style = AntiGemDesign.typography.rowSubtitle)
                Text("有效值", style = AntiGemDesign.typography.rowTitle)
                SelectionContainer {
                    Text(field.effective ?: "CLI 未返回具体值", style = AntiGemDesign.typography.rowSubtitle)
                }
                Text("用户配置" + if (field.userValue == null) " · 未显式设置" else "",
                    style = AntiGemDesign.typography.rowTitle)
                if (field.flag) {
                    if (field.reported) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DsButton(text = if (draft == "true") "开启 ✓" else "开启", kind = DsButtonKind.SECONDARY,
                            enabled = !busy, onClick = { draft = "true" })
                        DsButton(text = if (draft == "false") "关闭 ✓" else "关闭", kind = DsButtonKind.SECONDARY,
                            enabled = !busy, onClick = { draft = "false" })
                    } else Text("此版本未声明原生状态，暂不提供开关。", style = AntiGemDesign.typography.rowSubtitle)
                } else {
                    if (field.key.endsWith("_file")) DsHintBanner(text = "填写当前 CLI 环境中的原生文件路径。基础提示词覆盖可能改变模型行为；默认建议保留原生指令。")
                    DsTextField(value = draft, onValueChange = { draft = it }, enabled = !busy,
                        placeholder = "未设置", singleLine = field.key.endsWith("_file"),
                        minLines = if (field.key.endsWith("_file")) 1 else 5,
                        maxLines = if (field.key.endsWith("_file")) 1 else 18, modifier = Modifier.fillMaxWidth())
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DsButton(text = "撤销编辑", kind = DsButtonKind.TEXT, enabled = !busy && dirty,
                        size = ai.antigem.ui.designsystem.DsButtonSize.STANDARD,
                        onClick = { draft = field.userValue.orEmpty() })
                    DsButton(text = "恢复原生默认", kind = DsButtonKind.SECONDARY,
                        enabled = !busy && canEdit && field.userValue != null, onClick = { reset = true })
                }
            }
        }
        if (busy) DsLoadingRow("正在读取原生配置…")
        notice?.let { DsHintBanner(text = it, tone = tone) }
        DsSettingsGroup(1) {
            DsSettingsRow(title = "刷新配置", icon = DsRoundedIcons.Refresh, enabled = !busy && !dirty,
                onClick = { scope.launch { reload() } })
        }
    }
    if (discard) DsConfirmDialog(title = "放弃未保存修改？", message = "当前编辑尚未写入原生配置。",
        confirmLabel = "放弃", dismissLabel = "继续编辑", onDismiss = { discard = false },
        onConfirm = { discard = false; onDismiss() })
    if (reset) DsConfirmDialog(title = "恢复原生默认？", message = "移除当前用户层的设置；原生默认值或其他配置层仍可能生效。",
        confirmLabel = "恢复", dismissLabel = "取消", onDismiss = { reset = false },
        onConfirm = { reset = false; write(null) })
}
