package ai.antigem.ui.components

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.GeminiTheme
import ai.antigem.ui.designsystem.*
import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.tooling.preview.Preview

@Preview(name = "Agent execution · Light", widthDp = 400, heightDp = 820, showBackground = true)
@Preview(name = "Agent execution · Dark", widthDp = 400, heightDp = 820, uiMode = Configuration.UI_MODE_NIGHT_YES, showBackground = true)
@Composable
private fun AgentExecutionPreview() {
    val dark = LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    GeminiTheme(darkTheme = dark) {
        val stages = listOf("思考中", "执行工具", "生成回复", "后台运行", "等待确认", "已完成", "执行失败")
        var stage by remember { mutableIntStateOf(1) }
        var thinking by remember { mutableStateOf(false) }
        var tools by remember { mutableStateOf(true) }
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().padding(AntiGemDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                Text("Codex", style = AntiGemDesign.typography.pageTitle)
                DsAnchoredChoiceRow("执行阶段", stages.map { DsSegmentOption(it, it) }, stages[stage],
                    { stage = stages.indexOf(it).coerceAtLeast(0) })
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                    DsGroupedCard {
                        Text("检查公共组件，找出重复实现并统一处理。",
                            modifier = Modifier.padding(AntiGemDesign.spacing.md))
                    }
                    AgentThinkingDisclosure(if (stage == 0) "正在思考" else "已思考 12 秒", thinking, { thinking = !thinking }, isStreaming = stage == 0) {
                        Text("先核对设计系统和业务调用关系。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (stage != 0) {
                        Text("我先检查公共组件及各业务模块的调用情况。")
                        AgentExecutionGroup("工具调用", tools, { tools = !tools }, summary = if (stage == 1) "2 / 3" else "3 项") {
                            listOf("检查设计系统", "扫描重复组件", "验证组件依赖").forEachIndexed { index, title ->
                                AgentExecutionStepRow(title, if (index == 2 && stage == 1) "正在执行" else "检查结束", status = {
                                    if (index == 2 && stage == 1 && !AntiGemDesign.reducedMotion) {
                                        CircularProgressIndicator(Modifier.size(AntiGemDesign.iconSizes.sm),
                                            strokeWidth = AntiGemDesign.borders.strong)
                                    } else Icon(DsRoundedIcons.Check, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                })
                            }
                        }
                    }
                    if (stage == 2 || stage == 5) Text("检查结果：统一设置行、菜单和页面动画。")
                    if (stage == 6) DsHintBanner("构建环境连接失败", tone = DsStatusTone.DANGER,
                        actionLabel = "重试", onAction = { stage = 1 })
                }
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (stage != 6) TurnStatusPill(when (stage) {
                        4 -> ai.antigem.domain.model.AgentRunSnapshot(phase = ai.antigem.domain.model.AgentRunPhase.WAITING_APPROVAL)
                        5 -> ai.antigem.domain.model.AgentRunSnapshot(phase = ai.antigem.domain.model.AgentRunPhase.COMPLETED)
                        else -> ai.antigem.domain.model.AgentRunSnapshot(phase = ai.antigem.domain.model.AgentRunPhase.RUNNING_COMMAND)
                    })
                }
                DsGroupedCard {
                    Text("继续交代任务…", modifier = Modifier.padding(AntiGemDesign.spacing.lg),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
