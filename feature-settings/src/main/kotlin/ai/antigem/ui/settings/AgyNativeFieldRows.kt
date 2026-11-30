package ai.antigem.ui.settings

import ai.antigem.data.agent.agy.*
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonElement

@Composable
internal fun AgyNativeFieldRows(fields: List<AgyNativeField>, enabled: Boolean, onEdit: (AgyNativeField) -> Unit) {
    fields.forEach { field ->
        DsSettingsRow(title = field.label, subtitle = field.summary, showChevron = true,
            enabled = enabled && field.structuredEditable, onClick = { onEdit(field) })
    }
}

@Composable
internal fun AgyNativeMcpFieldRows(snapshot: AgyNativeConfigSnapshot, server: String, enabled: Boolean,
    onEdit: (AgyNativeField) -> Unit) {
    val fields = remember(snapshot, server) { runCatching { nativeAgyMcpFields(snapshot.text, server) }.getOrDefault(emptyList()) }
    val names = remember(snapshot, server) { runCatching { nativeAgyConfiguredTools(snapshot.text, server) }.getOrDefault(emptyList()) }
    var tool by remember(snapshot, server) { mutableStateOf<String?>(null) }
    var specify by remember(snapshot, server) { mutableStateOf(false) }
    var name by remember(snapshot, server) { mutableStateOf("") }
    AgyNativeFieldRows(fields, enabled, onEdit)
    DsSectionHeader("逐工具设置")
    names.forEach { item ->
        DsSettingsRow(title = item, expanded = tool == item, onClick = { tool = if (tool == item) null else item })
        DsExpandableContent(expanded = tool == item) {
            AgyNativeFieldRows(nativeAgyToolFields(snapshot.text, server, item), enabled, onEdit)
        }
    }
    DsSettingsRow(title = "指定原生工具名称", icon = DsRoundedIcons.Add, enabled = enabled,
        onClick = { name = ""; specify = true })
    if (specify) DsConfirmDialog(title = "逐工具加载配置",
        message = "输入官方工具名称。设置不代表已连接或可调用。",
        confirmLabel = "设置 Eager", dismissLabel = "取消",
        confirmEnabled = name.isNotBlank() && name.length <= 256 && name.none(Char::isISOControl),
        onDismiss = { specify = false }, onConfirm = {
            specify = false
            nativeAgyToolFields(snapshot.text, server, name.trim()).firstOrNull()?.let(onEdit)
        }, content = { DsTextField(value = name, onValueChange = { name = it }, label = "工具名称") })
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!field.required) DsSettingsRow(title = "移除字段 / 恢复 CLI 默认", trailing = {
                    DsSwitch(checked = unset, onCheckedChange = { unset = it })
                })
                if (!unset) when (field.type) {
                    AgyFieldType.BOOLEAN -> DsSettingsRow(title = "启用此值", trailing = {
                        DsSwitch(checked = text == "true", onCheckedChange = { text = it.toString() })
                    })
                    AgyFieldType.CHOICE -> field.choices.forEach { option ->
                        DsSettingsRow(title = option.ifBlank { "default" }, trailing = {
                            DsSwitch(checked = text == option, onCheckedChange = { if (it) text = option })
                        })
                    }
                    else -> DsTextField(value = text, onValueChange = { text = it }, singleLine = false,
                        minLines = 1, maxLines = 8, label = when (field.type) {
                            AgyFieldType.LIST -> "JSON 字符串数组"
                            AgyFieldType.MAP -> "JSON 字符串映射"
                            AgyFieldType.RULES -> "每行一条原生规则"
                            else -> "原生值"
                        })
                }
                if (permission) DsHintBanner(text = "修改或删除规则可能改变访问范围。确认目标与作用域；应用不执行权限裁决。")
                if (field.path.last() == "eager" && !unset && text == "true")
                    DsHintBanner(text = "Eager 会增加每轮 Schema 上下文，请按实际需要启用。")
                if (field.sensitive) DsHintBanner(text = "可能包含认证信息，请勿共享。")
            }
        })
}
