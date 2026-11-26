package ai.antigem.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp

/**
 * 独立设计系统视觉预览与调试画廊（支持浅色/深色主题色板、排版、圆角与语义色验证）。
 */
@Composable
fun DesignSystemShowcase() {
    val spacing = AntiGemDesign.spacing
    val radii = AntiGemDesign.radii
    val borders = AntiGemDesign.borders
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(spacing.lg),
            verticalArrangement = Arrangement.spacedBy(spacing.md)
        ) {
            Text("AntiGem CN 设计系统", style = MaterialTheme.typography.titleLarge)
            Text("语义色板 · 排版层级 · 圆角与边框令牌", style = MaterialTheme.typography.bodySmall, color = AppColors.textSecondary)

            Row(horizontalArrangement = Arrangement.spacedBy(spacing.sm)) {
                SwatchChip("Primary", AppColors.primary)
                SwatchChip("Success", AppColors.success)
                SwatchChip("Warning", AppColors.warning)
                SwatchChip("Danger", AppColors.danger)
                SwatchChip("Info", AppColors.info)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(radii.md))
                    .background(AppColors.card)
                    .border(borders.thin, AppColors.border, RoundedCornerShape(radii.md))
                    .padding(spacing.cardPadding),
                verticalArrangement = Arrangement.spacedBy(spacing.xs)
            ) {
                Text("Title Medium", style = MaterialTheme.typography.titleMedium)
                Text("Body Large — 对话正文与长文阅读排版基准", style = MaterialTheme.typography.bodyLarge)
                Text("val token = AntiGemDesign.radii.md", style = AntiGemDesign.typography.codeInline, color = AppColors.primary)
            }
        }
    }
}

@Composable
private fun SwatchChip(label: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(AntiGemDesign.radii.sm))
                .background(color)
        )
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Preview(name = "DesignSystem - Light", showBackground = true)
@Composable
private fun DesignSystemShowcaseLightPreview() {
    GeminiTheme(darkTheme = false) { DesignSystemShowcase() }
}

@Preview(name = "DesignSystem - Dark", showBackground = true)
@Composable
private fun DesignSystemShowcaseDarkPreview() {
    GeminiTheme(darkTheme = true) { DesignSystemShowcase() }
}
