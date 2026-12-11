package ai.antigem.ui.components

internal fun a2UiMetricColumns(count: Int, widthDp: Float, fontScale: Float, gapDp: Float = 16f): Int {
    val preferred = when (count) {
        0, 1 -> 1
        2, 4 -> 2
        else -> 3
    }
    val minimumCellWidth = 100f * fontScale.coerceAtLeast(1f)
    return (preferred downTo 2).firstOrNull { columns ->
        widthDp >= minimumCellWidth * columns + gapDp * (columns - 1)
    } ?: 1
}
