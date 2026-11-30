package ai.antigem.ui.designsystem

import ai.antigem.theme.AppColors
import ai.antigem.theme.GeminiTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp

@Preview(name = "DsPrimitives - Light", showBackground = true)
@Composable
private fun DsPrimitivesLightPreview() {
    GeminiTheme(darkTheme = false) {
        Column(
            Modifier
                .background(dsGroupedCanvasColor())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            DsSectionHeader("基础原语预览", "独立设计系统组件，0 业务依赖")
            DsGroupedCard {
                DsSettingsRow(title = "标准设置项", subtitle = "58dp 行高与柔和分组表面", showChevron = true, onClick = {})
                DsInsetDivider()
                DsSettingsRow(title = "退出登录", destructive = true, onClick = {})
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsStatusPill("运行中", AppColors.success)
                DsPrimaryPillButton("保存", onClick = {})
            }
        }
    }
}

@Preview(name = "DsPrimitives - Dark", showBackground = true)
@Composable
private fun DsPrimitivesDarkPreview() {
    GeminiTheme(darkTheme = true) {
        DsPrimitivesLightPreview()
    }
}
