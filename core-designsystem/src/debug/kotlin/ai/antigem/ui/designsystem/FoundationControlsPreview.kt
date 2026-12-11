package ai.antigem.ui.designsystem

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.GeminiTheme
import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.tooling.preview.Preview

@Preview(name = "Foundation controls · Light", widthDp = 400, heightDp = 900, showBackground = true)
@Preview(name = "Foundation controls · Dark", widthDp = 400, heightDp = 900, uiMode = Configuration.UI_MODE_NIGHT_YES, showBackground = true)
@Composable
private fun FoundationControlsPreview() {
    val dark = LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    GeminiTheme(darkTheme = dark) {
        var search by remember { mutableStateOf("") }
        var provider by remember { mutableStateOf("OpenCode") }
        var secret by remember { mutableStateOf("demo-value") }
        var notice by remember { mutableStateOf(true) }
        var vibration by remember { mutableStateOf(false) }
        var keepHistory by remember { mutableStateOf(true) }
        var exportLogs by remember { mutableStateOf(false) }
        var fontSize by remember { mutableFloatStateOf(100f) }
        var selectedMode by remember { mutableStateOf("跟随系统") }
        var dialog by remember { mutableStateOf<String?>(null) }
        var draft by remember { mutableStateOf("Paseo Agent") }

        Surface(color = dsGroupedCanvasColor()) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(AntiGemDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
            ) {
                Text("基础控件", style = AntiGemDesign.typography.pageTitle)
                DsSectionHeader("输入与搜索")
                DsSearchField(search, { search = it }, "搜索设置", "清空搜索")
                DsGroupedCard {
                    Column(Modifier.padding(AntiGemDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                        DsTextField(provider, { provider = it }, label = "Provider 名称", isError = provider.isBlank(),
                            supportingText = if (provider.isBlank()) "请输入名称" else null)
                        DsPasswordField(secret, { secret = it }, "API Key", "显示密钥", "隐藏密钥")
                    }
                }
                DsSectionHeader("开关与滑块")
                DsSettingsGroup(count = 3) { index ->
                    when (index) {
                        0 -> DsSettingsRow("任务完成通知", trailing = { DsSwitch(notice, { notice = it }) })
                        1 -> DsSettingsRow("振动反馈", trailing = { DsSwitch(vibration, { vibration = it }) })
                        else -> Column(Modifier.padding(AntiGemDesign.spacing.lg)) {
                            Text("聊天字号 · ${fontSize.toInt()}%", style = AntiGemDesign.typography.rowTitle)
                            DsSlider(fontSize, { fontSize = it }, valueRange = 75f..150f, steps = 14)
                        }
                    }
                }
                DsSectionHeader("单选与多选")
                val modes = listOf("跟随系统", "浅色模式", "深色模式")
                DsSettingsGroup(count = modes.size, modifier = Modifier.selectableGroup()) { index ->
                    val mode = modes[index]
                    DsSettingsRow(
                        mode,
                        modifier = Modifier.selectable(selected = selectedMode == mode, role = Role.RadioButton, onClick = { selectedMode = mode }),
                        trailing = { DsRadioButton(selectedMode == mode, null) }
                    )
                }
                DsSettingsGroup(count = 2) { index ->
                    if (index == 0) DsSettingsRow("保留对话历史", trailing = { DsCheckbox(keepHistory, { keepHistory = it }) })
                    else DsSettingsRow("同时导出日志", trailing = { DsCheckbox(exportLogs, { exportLogs = it }) })
                }
                DsSectionHeader("操作按钮")
                DsButton("保存配置", onClick = {}, kind = DsButtonKind.PRIMARY)
                Row(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    DsButton("随机化", onClick = {}, kind = DsButtonKind.SECONDARY, modifier = Modifier.weight(1f))
                    DsButton("复制标题", onClick = {}, kind = DsButtonKind.OUTLINE, leadingIcon = DsRoundedIcons.Copy, modifier = Modifier.weight(1f))
                }
                DsButton("复制", onClick = {}, kind = DsButtonKind.TEXT, leadingIcon = DsRoundedIcons.Copy)
                DsButton("不可用", onClick = {}, kind = DsButtonKind.SECONDARY, enabled = false)
                DsSectionHeader("弹窗")
                DsPrimaryPillButton("重命名对话", onClick = { dialog = "rename" })
                DsPrimaryPillButton("删除对话", onClick = { dialog = "delete" })
                DsPrimaryPillButton("项目指令", onClick = { dialog = "content" })
                DsPrimaryPillButton("记忆预览", onClick = { dialog = "reader" })
            }
            when (dialog) {
                "content" -> DsContentDialog(
                    title = "项目指令", closeLabel = "关闭", onDismiss = { dialog = null }
                ) {
                    DsSettingsGroup(count = 2) { index ->
                        DsSettingsRow(if (index == 0) "AGENTS.md" else "CLAUDE.md", icon = DsRoundedIcons.File)
                    }
                }
                "reader" -> DsContentSheet(
                    title = "记忆预览", closeLabel = "关闭", onDismiss = { dialog = null }
                ) {
                    Text("常驻 0 条 · 索引 1 条", style = AntiGemDesign.typography.rowSubtitle)
                    DsGroupedCard(containerColor = dsGroupedCanvasColor()) {
                        Text("global/preferences.md", Modifier.padding(AntiGemDesign.spacing.md),
                            style = AntiGemDesign.typography.codeBlock)
                    }
                }
                "rename" -> DsConfirmDialog(
                    title = "重命名对话", confirmLabel = "保存", dismissLabel = "取消",
                    onConfirm = { dialog = null }, onDismiss = { dialog = null }, confirmEnabled = draft.isNotBlank()
                ) { DsTextField(draft, { draft = it }) }
                "delete" -> DsConfirmDialog(
                    title = "删除对话？", message = "删除后无法恢复此对话。",
                    confirmLabel = "删除", dismissLabel = "取消", destructive = true,
                    onConfirm = { dialog = null }, onDismiss = { dialog = null }
                )
            }
        }
    }
}
