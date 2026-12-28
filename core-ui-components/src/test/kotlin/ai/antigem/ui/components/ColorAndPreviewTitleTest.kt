package ai.antigem.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorAndPreviewTitleTest {

    @Test
    fun formatsHexRgbAndHslAccurately() {
        val cobalt = Color(0xFF0064D4)
        assertEquals("#0064D4", formatColorHex(cobalt))
        assertEquals("rgb(0, 100, 212)", formatColorRgb(cobalt))
        assertEquals("hsl(212, 100%, 42%)", formatColorHsl(cobalt))

        val translucent = Color(0x800064D4)
        assertEquals("#800064D4", formatColorHex(translucent))
        assertEquals("rgba(0, 100, 212, 0.50)", formatColorRgb(translucent))
    }

    @Test
    fun computesWcagContrastRatioAndGrades() {
        val blackOnWhite = colorContrastRatio(Color(0xFF000000), Color(0xFFFFFFFF))
        assertTrue(blackOnWhite > 20.9)
        assertEquals("AAA", contrastGradeLabel(blackOnWhite))

        val cobaltOnWhite = colorContrastRatio(Color(0xFF0064D4), Color(0xFFFFFFFF))
        assertTrue(cobaltOnWhite >= 5.0 && cobaltOnWhite < 7.0)
        assertEquals("AA", contrastGradeLabel(cobaltOnWhite))

        val lowContrast = colorContrastRatio(Color(0xFFCCCCCC), Color(0xFFFFFFFF))
        assertEquals("Low contrast", contrastGradeLabel(lowContrast))
        assertEquals("低对比", contrastGradeLabel(lowContrast, "低对比"))
        assertEquals("AA", contrastGradeLabel(cobaltOnWhite, "低对比"))
    }

    @Test
    fun sanitizesPreviewTitlesByStrippingSymbolsTagsAndExcessLength() {
        assertEquals("交互式卡片预览", sanitizePreviewTitle("✨ <b>交互式卡片预览</b> 🚀"))
        assertEquals("色彩对比 & 导出", sanitizePreviewTitle("— 【色彩对比 &amp; 导出】 —"))
        assertEquals("实时数据看板", sanitizePreviewTitle("● · 实时数据看板 •"))
        assertEquals("", sanitizePreviewTitle("🎨 ✨ ---"))
        assertEquals(24, sanitizePreviewTitle("这是一个非常非常非常非常非常非常非常长的交互式应用标题名称").length)
    }

    @Test
    fun resolvesInteractiveUiTitleAcrossPrioritySources() {
        val htmlWithTitle = "<!DOCTYPE html><html><head><title>✨ 渐变配色实验室</title></head><body><h1>忽略我</h1></body></html>"
        val htmlWithHeadingOnly = "<!DOCTYPE html><html><body><h2>📊 预算拆分器</h2></body></html>"

        assertEquals(
            "自定义标题",
            resolveInteractiveUiTitle(htmlWithTitle, preferredTitle = "自定义标题", filePath = "/tmp/demo.html")
        )
        assertEquals(
            "渐变配色实验室",
            resolveInteractiveUiTitle(htmlWithTitle, preferredTitle = "交互式应用")
        )
        assertEquals(
            "渐变配色实验室",
            resolveInteractiveUiTitle(htmlWithTitle, preferredTitle = "demo.html", filePath = "/tmp/demo.html")
        )
        assertEquals(
            "预算拆分器",
            resolveInteractiveUiTitle(htmlWithHeadingOnly, preferredTitle = "交互式应用")
        )
        assertEquals(
            "my color lab",
            resolveInteractiveUiTitle("<div>plain</div>", preferredTitle = "my_color-lab.html", filePath = "/tmp/my_color-lab.html")
        )
        assertEquals(
            "交互式应用",
            resolveInteractiveUiTitle("<div>plain</div>", preferredTitle = "交互式应用")
        )
    }

    @Test
    fun pillWidthEstimateDoesNotDoubleScaleWithFontScale() {
        val normal = estimateColorPillWidthSp("#0064D4", Density(density = 3f, fontScale = 1f))
        val large = estimateColorPillWidthSp("#0064D4", Density(density = 3f, fontScale = 1.3f))
        assertTrue(normal > 75f && normal < 90f)
        assertTrue(large < normal)
    }
}
