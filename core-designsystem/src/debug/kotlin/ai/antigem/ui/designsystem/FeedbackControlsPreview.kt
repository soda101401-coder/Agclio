package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.GeminiTheme
import ai.antigem.ui.components.ChatToast
import ai.antigem.ui.components.ChatToastType
import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(AgclioDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg)) {
                Text("反馈与动效", style = AgclioDesign.typography.pageTitle)
                DsToastNotice(ChatToast(message = "保存成功", type = ChatToastType.SUCCESS))
                DsHintBanner("当前配置仅在本机生效。")
                DsHintBanner("配置已保存。", tone = DsStatusTone.SUCCESS)
                DsHintBanner("当前 APK 缺少 ARM64 原生执行器。", tone = DsStatusTone.WARNING)
                DsHintBanner("运行环境安装失败，请检查网络连接。", tone = DsStatusTone.DANGER)
                if (failed) DsHintBanner("安装失败：下载连接超时。", tone = DsStatusTone.DANGER,
                    actionLabel = "重试", onAction = { failed = false })
                else DsToastNotice(ChatToast(message = "连接已恢复", type = ChatToastType.SUCCESS))
                DsGroupedCard {
                    Column(Modifier.padding(AgclioDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsProgress(progress, label = "正在下载 · ${(progress * 100).toInt()}%")
                        DsSlider(progress, { progress = it })
                        DsLoadingRow("正在读取文件")
                        Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            DsActivityIndicator(diameter = 14.dp)
                            DsActivityIndicator(diameter = 20.dp)
                            DsActivityIndicator(diameter = 28.dp)
                            DsActivityIndicator(diameter = 36.dp)
                        }
                        DsIndeterminateProgress(label = "加载中…")
                        Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                            DsProgressRing(progress)
                            DsProgressRing(progress, diameter = 68.dp, strokeWidth = 5.dp, showPercent = true)
                        }
                        DsButton("处理中", onClick = {}, loading = true)
                    }
                }
                DsGroupedCard {
                    Column(Modifier.padding(AgclioDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DsStatusPill("本地")
                            DsStatusPill("运行中", tone = DsStatusTone.SUCCESS, lifecycleDot = true)
                            DsStatusPill("12", numeric = true)
                        }
                        DsEmptyState(DsRoundedIcons.Folder, "暂无文件", kind = DsEmptyStateKind.SEARCH)
                        DsEmptyState(DsRoundedIcons.Folder, "暂无记录", kind = DsEmptyStateKind.INLINE)
                    }
                }
                DsGroupedCard {
                    DsSettingsRow(title = "设置展开", expanded = expanded, onClick = { expanded = !expanded })
                    DsDisclosureHeader("加载占位", expanded, { expanded = !expanded })
                    DsExpandableContent(expanded) {
                        Column(Modifier.padding(AgclioDesign.spacing.lg),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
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
