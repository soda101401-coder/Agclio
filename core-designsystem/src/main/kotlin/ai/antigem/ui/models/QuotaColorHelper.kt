package ai.antigem.ui.models

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaAmber
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed

/** Green / amber / red by the share left. */
fun quotaLeftColor(remaining: Float): Color = when {
    remaining > 0.5f -> QuotaGreen
    remaining > 0.2f -> QuotaAmber
    else -> QuotaRed
}

/** Grok-aligned quota indicator color: neutral gray when healthy, warning/danger only when low. */
@Composable
fun quotaIndicatorColor(remaining: Float): Color = when {
    remaining > 0.5f -> MaterialTheme.colorScheme.onSurfaceVariant
    remaining > 0.2f -> AppColors.warning
    else -> AppColors.danger
}
