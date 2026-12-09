package ai.antigem.ui.settings

import ai.antigem.data.agent.agy.*
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonElement
import ai.antigem.theme.AntiGemDesign
import androidx.compose.material3.Text
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun AgyNativeFieldRows(fields: List<AgyNativeField>, enabled: Boolean, onEdit: (AgyNativeField) -> Unit) {
    if (fields.isEmpty()) return
    DsSettingsGroup(fields.size) { index ->
        val field = fields[index]
        DsSettingsRow(title = field.label, subtitle = field.summary,
            enabled = enabled && field.structuredEditable, onClick = { onEdit(field) })
    }
}

@Composable
internal fun AgyNativeMcpFieldRows(snapshot: AgyNativeConfigSnapshot, server: String, enabled: Boolean,
    onEdit: (AgyNativeField) -> Unit) {
    val fields = remember(snapshot, server) { runCatching { nativeAgyMcpFields(snapshot.text, server) }.getOrDefault(emptyList()) }
    val names = remember(snapshot, server) { runCatching { nativeAgyConfiguredTools(snapshot.text, server) }.getOrDefault(emptyList()) }
    var tool by remember(snapshot, server) { mutableStateOf<String?>(null) }
    var manualTool by remember(snapshot, server) { mutableStateOf<String?>(null) }
    var specify by remember(snapshot, server) { mutableStateOf(false) }
    var name by remember(snapshot, server) { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AgyNativeFieldRows(fields, enabled, onEdit)
        DsSectionHeader("逐工具设置")
        val visibleNames = (names + listOfNotNull(manualTool)).distinct().sorted()
        if (visibleNames.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Mcp,
            title = "暂无逐工具配置", kind = DsEmptyStateKind.INLINE)
        if (visibleNames.isNotEmpty()) DsSettingsGroup(visibleNames.size) { index ->
            val item = visibleNames[index]
            DsSettingsRow(title = item, onClick = { tool = item })
        }
        DsSettingsGroup(1) {
            DsSettingsRow(title = "指定原生工具名称", icon = DsRoundedIcons.Add, enabled = enabled,
                onClick = { name = ""; specify = true })
        }
    }
    tool?.let { activeTool ->
        DsContentDialog(
            onDismiss = { tool = null },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(activeTool, style = AntiGemDesign.typography.rowTitle)
                AgyNativeFieldRows(nativeAgyToolFields(snapshot.text, server, activeTool), enabled) { field ->
                    tool = null
                    onEdit(field)
                }
            }
        }
    }
    if (specify) DsConfirmDialog(title = "逐工具加载配置",
        message = "输入官方工具名称。设置不代表已连接或可调用。",
        confirmLabel = "查看设置", dismissLabel = "取消",
        confirmEnabled = name.isNotBlank() && name.length <= 256 && name.none(Char::isISOControl),
        onDismiss = { specify = false }, onConfirm = {
            specify = false
            val target = name.trim()
            manualTool = target
            tool = target
        }, content = { DsTextField(value = name, onValueChange = { name = it }, label = "工具名称", placeholder = "例如 read_file", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())) })
}

@Composable
internal fun AgyNativeFieldDialog(field: AgyNativeField, onDismiss: () -> Unit, onSave: (JsonElement?) -> Unit) {
    var text by remember(field) { mutableStateOf(runCatching { field.editText() }.getOrDefault("")) }
    var unset by remember(field) { mutableStateOf(false) }
    val parsed = remember(field, text) { runCatching { field.parse(text) } }
    val permission = field.path.first() == "permissions" || field.path.first() in
        setOf("agentMode", "toolPermission", "enableTerminalSandbox", "allowNonWorkspaceAccess", "artifactReviewPolicy")
    DsConfirmDialog(title = field.label,
        message = field.detail.ifBlank { "仅修改此原生字段；其他配置保持不变。" },
        confirmLabel = "保存", dismissLabel = "取消",
        confirmEnabled = field.structuredEditable && ((unset && !field.required) || (!unset && parsed.isSuccess)),
        onDismiss = onDismiss, onConfirm = { onSave(if (unset) null else parsed.getOrThrow()) },
        content = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!field.required) DsSettingsRow(title = "移除字段 / 恢复 CLI 默认", trailing = {
                    DsSwitch(checked = unset, onCheckedChange = { unset = it })
                })
                if (!unset) {
                    val control = field.choiceControl(text)
                    if (control != null) {
                        ai.antigem.ui.components.AgentCapabilitySettings(listOf(control)) { _, choice -> text = choice }
                    } else if (field.type == AgyFieldType.BOOLEAN || field.type == AgyFieldType.CHOICE) {
                        DsHintBanner(text = "无法匹配原生配置值，请在原文件中核对。", tone = DsStatusTone.WARNING)
                    } else DsTextField(value = text, onValueChange = { text = it }, singleLine = false,
                        isError = parsed.isFailure, supportingText = if (parsed.isFailure) "输入不符合原生字段格式" else null,
                        minLines = 1, maxLines = 8, label = when (field.type) {
                            AgyFieldType.LIST -> "JSON 字符串数组"
                            AgyFieldType.MAP -> "JSON 字符串映射"
                            AgyFieldType.RULES -> "每行一条原生规则"
                            else -> "原生值"
                        },
                            placeholder = "输入原生配置值",
                            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                }
                if (permission) DsHintBanner(text = "修改或删除规则可能改变访问范围。确认目标与作用域；应用不执行权限裁决。", tone = DsStatusTone.WARNING)
                if (field.path.last() == "eager" && !unset && text == "true")
                    DsHintBanner(text = "Eager 会增加每轮 Schema 上下文，请按实际需要启用。", tone = DsStatusTone.WARNING)
                if (field.path.last() == "useG1Credits" && !unset && text == "true")
                    DsHintBanner(text = "套餐额度耗尽后可能消耗付费 Credits。", tone = DsStatusTone.WARNING)
                if (field.sensitive) DsHintBanner(text = "可能包含认证信息，请勿共享。", tone = DsStatusTone.WARNING)
            }
        })
}
