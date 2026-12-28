package com.agclio.ui.models

import androidx.compose.ui.graphics.Color
import com.agclio.theme.QuotaAmber
import com.agclio.theme.QuotaGreen
import com.agclio.theme.QuotaRed

/** Green / amber / red by the share left. */
fun quotaLeftColor(remaining: Float): Color = when {
    remaining > 0.5f -> QuotaGreen
    remaining > 0.2f -> QuotaAmber
    else -> QuotaRed
}
