package com.agclio.ui.components

import com.agclio.theme.isAppInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import kotlin.math.ceil

/**
 * Unified high-contrast data & diagram palette shared by A2UI charts and Mermaid diagrams.
 * Intentionally decoupled from the user's app theme accent so semantic series hues stay stable.
 */
internal fun sharedVisualPalette(dark: Boolean): List<Color> = if (dark) {
    listOf(
        Color(0xFF60A5FA), // chart1: Crisp Blue
        Color(0xFF34D399), // chart2: Emerald
        Color(0xFFA78BFA), // chart3: Violet
        Color(0xFFFBBF24), // chart4: Amber
        Color(0xFFF87171), // chart5: Coral
        Color(0xFF2DD4BF)  // chart6: Teal
    )
} else {
    listOf(
        Color(0xFF2563EB), // chart1: Crisp Blue
        Color(0xFF10B981), // chart2: Emerald
        Color(0xFF7C3AED), // chart3: Violet
        Color(0xFFD97706), // chart4: Amber
        Color(0xFFE11D48), // chart5: Coral
        Color(0xFF0D9488)  // chart6: Teal
    )
}

@Composable
internal fun chartPalette(): List<Color> = sharedVisualPalette(isAppInDarkTheme())

@Composable
internal fun A2UiChartView(chart: A2UiNode.BarChart) {
    when (chart.chartType) {
        A2UiChartType.PIE, A2UiChartType.DONUT -> A2UiPieDonutChartView(chart)
        A2UiChartType.HORIZONTAL_BAR -> A2UiHorizontalBarChartView(chart)
        A2UiChartType.STACKED_BAR -> A2UiStackedBarChartView(chart)
        A2UiChartType.RADAR -> A2UiRadarChartView(chart)
        A2UiChartType.LINE, A2UiChartType.AREA -> A2UiCartesianChartView(chart, isLineOrArea = true)
        A2UiChartType.BAR -> A2UiCartesianChartView(chart, isLineOrArea = false)
    }
}

internal fun chartSeriesColor(tone: A2UiTone?, index: Int, palette: List<Color>): Color = when (tone) {
    A2UiTone.SUCCESS -> palette[1]
    A2UiTone.WARNING -> palette[3]
    A2UiTone.ERROR -> palette[4]
    null, A2UiTone.DEFAULT, A2UiTone.INFO -> palette[index % palette.size]
}

internal fun computeNiceCeiling(raw: Double): Double {
    if (raw <= 4.0) return ceil(raw).coerceAtLeast(4.0)
    val exp = kotlin.math.floor(kotlin.math.log10(raw))
    val base = Math.pow(10.0, exp)
    val norm = raw / base
    val nice = when {
        norm <= 1.2 -> 1.2
        norm <= 1.6 -> 1.6
        norm <= 2.0 -> 2.0
        norm <= 2.4 -> 2.4
        norm <= 3.0 -> 3.0
        norm <= 4.0 -> 4.0
        norm <= 6.0 -> 6.0
        norm <= 8.0 -> 8.0
        else -> 10.0
    }
    return nice * base
}
