package ai.antigem.ui.models

import androidx.compose.ui.graphics.Color
import ai.antigem.theme.QuotaAmber
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed

/** Green / amber / red by the share left. */
fun quotaLeftColor(remaining: Float): Color = when {
    remaining > 0.5f -> QuotaGreen
    remaining > 0.2f -> QuotaAmber
    else -> QuotaRed
}
