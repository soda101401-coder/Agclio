package ai.antigem.ui.components

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.GeminiTheme
import ai.antigem.ui.designsystem.*
import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.tooling.preview.Preview

@Preview(name = "Agent requests · Light", widthDp = 400, heightDp = 760, showBackground = true)
@Preview(name = "Agent requests · Dark", widthDp = 400, heightDp = 760, uiMode = Configuration.UI_MODE_NIGHT_YES, showBackground = true)
@Composable
private fun AgentRequestPreview() {
    val dark = LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    GeminiTheme(darkTheme = dark) {
        var question by remember { mutableStateOf(false) }
        var decision by remember { mutableStateOf<String?>(null) }
        var expanded by remember { mutableStateOf(false) }
        var answer by remember { mutableStateOf("原生导航") }
        val options = listOf("原生导航", "自定义导航", "其他方案")
        var other by remember { mutableStateOf("") }
        DsPageFrame(header = { DsTopBar("Codex", DsIconKind.Back.vector, "返回", {}) }) {
            Column(Modifier.fillMaxSize().padding(AntiGemDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                DsAnchoredChoiceRow("演示场景",
                    listOf(DsSegmentOption(false, "权限审批"), DsSegmentOption(true, "Agent 提问")),
                    question, { question = it; decision = null })
                Text("我已经完成基础检查，需要确认以下操作。")
                Spacer(Modifier.weight(1f))
                val resolved = decision
                if (resolved != null) {
                    DsHintBanner(resolved, actionLabel = "重置", onAction = { decision = null })
                } else if (!question) {
                    AgentRequestFrame("执行权限请求", subtitle = "Codex 请求执行终端命令。",
                        counter = "1 / 1", icon = Icons.Outlined.Security, tone = DsStatusTone.WARNING,
                        actions = {
                            DsActionPair("拒绝", "允许本次", { decision = "已拒绝" }, { decision = "已允许本次" })
                            DsButton("始终允许此类操作（示例）", { decision = "已选择长期授权（演示）" },
                                Modifier.fillMaxWidth(), DsButtonKind.TEXT)
                        }) {
                        Surface(color = dsGroupedCanvasColor(), shape = androidx.compose.foundation.shape.RoundedCornerShape(AntiGemDesign.radii.md)) {
                            Text("./gradlew assembleDebug", Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.md),
                                style = AntiGemDesign.typography.codeBlock)
                        }
                        DsDisclosureHeader("操作详情", expanded, { expanded = !expanded }, compact = true)
                        DsExpandableContent(expanded) { Text("~/projects/Agclio") }
                    }
                } else {
                    AgentRequestFrame("请选择实现方式", subtitle = "你希望使用哪一种导航实现？", counter = "1 / 2",
                        actions = {
                            DsActionPair("跳过", "继续", { decision = "已跳过问题" }, { decision = "已提交选择（演示）" },
                                primaryEnabled = answer != "其他方案" || other.isNotBlank())
                        }) {
                        DsSettingsGroup(options.size, modifier = Modifier.selectableGroup(), containerColor = dsGroupedCanvasColor()) { index ->
                            val option = options[index]
                            DsSettingsRow(option, modifier = Modifier.selectable(answer == option, role = Role.RadioButton, onClick = { answer = option }),
                                trailing = { DsRadioButton(answer == option, null) })
                        }
                        if (answer == "其他方案") DsTextField(other, { other = it }, placeholder = "输入其他方案")
                    }
                }
                DsGroupedCard {
                    Text("继续交代任务…", Modifier.padding(AntiGemDesign.spacing.lg), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
