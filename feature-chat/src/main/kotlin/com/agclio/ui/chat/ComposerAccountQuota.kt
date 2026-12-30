package com.agclio.ui.chat

import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.QuotaWindow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The default native account bucket is identified by the CLI, not list order. */
internal fun codexDefaultQuotaWindows(auth: ProviderAuthStatus): List<QuotaWindow> {
    val buckets = auth.quotas.groupBy { it.id.substringBeforeLast(':') }
    val nativeDefault = ((auth.nativeExt as? JsonObject)?.get("codexQuotaDefaultLimitId") as? JsonPrimitive)
        ?.contentOrNull?.takeIf(String::isNotBlank)
    return if (nativeDefault != null) buckets[nativeDefault].orEmpty()
    else buckets["default"] ?: buckets.values.singleOrNull().orEmpty()
}

internal fun QuotaWindow.remainingQuotaFraction(): Float? =
    remainingPercent?.takeIf { it.isFinite() && it in 0.0..100.0 }?.let { (it / 100.0).toFloat() }
        ?: usedPercent?.takeIf { it.isFinite() && it in 0.0..100.0 }?.let { (1.0 - it / 100.0).toFloat() }
