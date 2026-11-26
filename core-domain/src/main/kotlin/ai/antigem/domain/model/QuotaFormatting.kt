package ai.antigem.domain.model

import java.util.Locale
import kotlin.math.roundToInt

fun quotaPercentText(remaining: Float, oneDecimal: Boolean): String {
    val pct = (remaining * 100f).coerceIn(0f, 100f)
    if (!oneDecimal) return "${pct.roundToInt()}%"
    val text = String.format(Locale.US, "%.1f", pct)
    return (if (text == "100.0") "100" else text) + "%"
}
