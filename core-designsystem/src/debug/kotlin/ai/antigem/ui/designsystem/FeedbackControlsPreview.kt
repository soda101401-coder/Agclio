package ai.antigem.ui.designsystem

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.GeminiTheme
import ai.antigem.ui.components.ChatToast
import ai.antigem.ui.components.ChatToastType
import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp

@Preview(name = "Feedback · Light", widthDp = 400, heightDp = 780, showBackground = true)
@Preview(name = "Feedback · Dark", widthDp = 400, heightDp = 780, uiMode = Configuration.UI_MODE_NIGHT_YES, showBackground = true)
@Composable
private fun FeedbackControlsPreview() {
    val dark = LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    GeminiTheme(darkTheme = dark) {
        var expanded by remember { mutableStateOf(true) }
        var failed by remember { mutableStateOf(true) }
        var progress by remember { mutableFloatStateOf(0.65f) }
        Surface(color = dsGroupedCanvasColor()) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(AntiGemDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg)) {
                Text("反馈与动效", style = AntiGemDesign.typography.pageTitle)
                DsToastNotice(ChatToast(message = "保存成功", type = ChatToastType.SUCCESS))
                if (failed) DsHintBanner("连接失败", icon = Icons.Outlined.ErrorOutline,
                    tone = DsStatusTone.DANGER, actionLabel = "重试", onAction = { failed = false })
                else DsToastNotice(ChatToast(message = "连接已恢复", type = ChatToastType.SUCCESS))
                DsGroupedCard {
                    Column(Modifier.padding(AntiGemDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                        DsProgress(progress, label = "正在下载 · ${(progress * 100).toInt()}%")
                        DsSlider(progress, { progress = it })
                        DsLoadingRow("正在读取文件")
                    }
                }
                DsGroupedCard {
                    DsDisclosureHeader("加载占位", expanded, { expanded = !expanded })
                    DsExpandableContent(expanded) {
                        Column(Modifier.padding(AntiGemDesign.spacing.lg),
                            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                            val brush = dsSkeletonBrush()
                            DsSkeletonLine(brush, 14.dp, Modifier.fillMaxWidth())
                            DsSkeletonLine(brush, 14.dp, Modifier.fillMaxWidth(0.8f))
                            DsSkeletonLine(brush, 14.dp, Modifier.fillMaxWidth(0.55f))
                        }
                    }
                }
            }
        }
    }
}
