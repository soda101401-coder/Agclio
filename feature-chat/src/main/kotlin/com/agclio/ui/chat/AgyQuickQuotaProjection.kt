package com.agclio.ui.chat

import com.agclio.data.session.ProviderAuthStatus
import com.agclio.domain.model.AgyQuotaGroups
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.QuotaGroup
import com.agclio.domain.model.QuotaSummaryResponse
import com.agclio.domain.model.QuotaWindowUi
import kotlinx.serialization.json.*

/** The native response must actually contain each fraction. The older account DTO
 * defaults absent fractions to 100%; it is unsafe as a quick-panel observation. */
internal fun confirmedAgyQuickSummary(status: ProviderAuthStatus?, generation: String?): QuotaSummaryResponse? {
    val summary = projectScopedAgyQuotaSummary(status, generation, null, null) ?: return null
    // Rust already verifies finite remainingFraction in [0, 1] and omits unobserved windows.
    if (status?.canonicalMeta?.confirmedAgyQuotaSummary != null) return summary
    // Legacy bridge fallback: QuotaWindowInfo historically has a default of 100%.
    val rawGroups = (status?.canonicalMeta?.agyQuotaSummary as? JsonObject)
        ?.get("groups") as? JsonArray ?: return null
    val confirmed = summary.copy(groups = summary.groups.mapIndexedNotNull { index, group ->
        val raw = rawGroups.getOrNull(index) as? JsonObject ?: return@mapIndexedNotNull null
        fun observed(window: String): Boolean = (((raw[window] as? JsonObject)?.get("remainingFraction") as? JsonPrimitive)
            ?.floatOrNull)?.let { it.isFinite() && it in 0f..1f } == true
        group.copy(fiveHour = group.fiveHour.takeIf { observed("fiveHour") },
            weekly = group.weekly.takeIf { observed("weekly") })
    })
    return confirmed
}

/** This is a presentation preference, not a change to AGY native quota inventory. */
internal fun agyQuickQuotaGroups(summary: QuotaSummaryResponse?): List<QuotaGroup> =
    AgyQuotaGroups.groups(summary).filterNot { group ->
        // Includes the native historical Claude/GPT shared bucket, not unrelated
        // groups merely mentioning Claude in descriptive text.
        (group.id + " " + group.title).lowercase().split(Regex("[^a-z0-9]+")).contains("claude")
    }

internal fun agyQuickModelWindows(
    status: ProviderAuthStatus?, generation: String?, model: AiModel, overrides: Map<String, String>,
): List<QuotaWindowUi> {
    val exact = confirmedAgyQuickSummary(status, generation) ?: return emptyList()
    val all = AgyQuotaGroups.groups(exact)
    // Resolve against all actual groups before filtering. Never reinterpret a
    // hidden Claude bucket as another model's allowance.
    val matching = AgyQuotaGroups.groupOf(model, all, overrides) ?: return emptyList()
    val rustConfirmed = status?.canonicalMeta?.confirmedAgyQuotaSummary
    val hiddenClaudeBucket = if (rustConfirmed != null) {
        rustConfirmed.groups.firstOrNull { it.groupId == matching.id }?.isClaudeSharedBucket == true
    } else {
        agyQuickQuotaGroups(exact).none { it == matching }
    }
    if (hiddenClaudeBucket) return emptyList()
    return matching.headerWindows.map { it.copy(observedAtMs = status?.quotaObservedAtMs ?: 0L) }
}
