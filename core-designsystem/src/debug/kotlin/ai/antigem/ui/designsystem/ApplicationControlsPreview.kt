package ai.antigem.ui.designsystem

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.GeminiTheme
import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.tooling.preview.Preview

@Preview(name = "Actions and metrics · Light", widthDp = 400, heightDp = 760, showBackground = true)
@Preview(name = "Actions and metrics · Dark", widthDp = 400, heightDp = 760, uiMode = Configuration.UI_MODE_NIGHT_YES, showBackground = true)
@Composable
private fun ApplicationControlsPreview() {
    val dark = LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    GeminiTheme(darkTheme = dark) {
        var pending by remember { mutableStateOf(false) }
        DsPageFrame(header = {
            DsTopBar("执行统计", DsIconKind.Back.vector, "返回", {})
        }, footer = {
            DsActionPair("取消", if (pending) "处理中" else "保存", { pending = false }, { pending = true },
                modifier = Modifier.padding(AntiGemDesign.spacing.lg), primaryLoading = pending)
        }) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(AntiGemDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                DsGroupedCard {
                    Column(Modifier.padding(AntiGemDesign.spacing.lg),
                        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                            DsMetricTile("总 Token", "32,684", Modifier.weight(1f))
                            DsMetricTile("执行时间", "48.2 秒", Modifier.weight(1f))
                        }
                        DsMetricBar("上下文窗口", "32K / 128K", 0.25f)
                        DsMetricBar("每周额度", "28% 剩余", 0.28f)
                        DsMetricBar("缓存命中", "未知", null)
                    }
                }
                DsJoinedActionPair(
                    DsAction("充值", {}, leadingIcon = DsRoundedIcons.CircleAdd),
                    DsAction("明细", {}, leadingIcon = DsRoundedIcons.Receipt)
                )
                DsJoinedActionPair(
                    DsAction("充值", {}, enabled = false, leadingIcon = DsRoundedIcons.CircleAdd),
                    DsAction("明细", {}, leadingIcon = DsRoundedIcons.Receipt)
                )
                DsButton("主要操作", {}, Modifier.fillMaxWidth())
                DsButton("次级操作", {}, Modifier.fillMaxWidth(), DsButtonKind.SECONDARY)
                DsButton("连接测试", {}, Modifier.fillMaxWidth(), DsButtonKind.OUTLINE)
                DsButton("查看详情", {}, Modifier.fillMaxWidth(), DsButtonKind.TEXT)
                DsButton("删除", {}, Modifier.fillMaxWidth(), DsButtonKind.DANGER)
                DsButton("不可用", {}, Modifier.fillMaxWidth(), enabled = false)
            }
        }
    }
}
