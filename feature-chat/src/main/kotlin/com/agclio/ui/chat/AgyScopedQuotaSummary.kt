package com.agclio.ui.chat

import com.agclio.data.session.AuthPhase
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionRuntimeJson
import com.agclio.domain.model.QuotaSummaryResponse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement

/** The grouped model selector consumes the same account receipt as the composer. */
internal fun projectScopedAgyQuotaSummary(
    status: ProviderAuthStatus?,
    expectedGeneration: String?,
    verifiedLegacy: QuotaSummaryResponse?,
    legacyEmail: String?,
): QuotaSummaryResponse? {
    if (status == null) return verifiedLegacy
    if (status.provider != ProviderId.AGY || status.phase != AuthPhase.SIGNED_IN) return null
    val ext = status.nativeExt as? JsonObject
    val generation = (ext?.get("generation") as? JsonPrimitive)?.contentOrNull
    if (expectedGeneration != null && generation != expectedGeneration) return null
    // The already verified account response may advance before the catalog's next receipt.
    // Do not let its predecessor's account-wide cache override that account.
    if (!legacyEmail.isNullOrBlank() && !status.email.isNullOrBlank() &&
        !status.email.equals(legacyEmail, ignoreCase = true)) return verifiedLegacy
    val summary = ext?.get("agyQuotaSummary")
    if (summary != null) return runCatching {
        SessionRuntimeJson.decodeFromJsonElement<QuotaSummaryResponse>(summary)
    }.getOrNull()
    // Only old catalog revisions may use the already confirmed pre-refresh projection.
    return verifiedLegacy.takeIf {
        !legacyEmail.isNullOrBlank() && status.email?.equals(legacyEmail, ignoreCase = true) == true
    }
}
