package com.agclio.ui.chat

import com.agclio.data.session.ProviderAuthStatus
import com.agclio.domain.model.AgyQuotaGroups
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.QuotaGroup
import com.agclio.domain.model.QuotaSummaryResponse
import com.agclio.domain.model.QuotaWindowUi
/** Rust verifies finite remainingFraction in [0, 1] and omits unobserved windows. */
internal fun confirmedAgyQuickSummary(status: ProviderAuthStatus?, generation: String?): QuotaSummaryResponse? {
    if (status?.canonicalMeta?.confirmedAgyQuotaSummary == null) return null
    return projectScopedAgyQuotaSummary(status, generation, null, null)
}

private val QuotaTokenSplitRegex = Regex("[^a-z0-9]+")

/** This is a presentation preference, not a change to AGY native quota inventory. */
internal fun agyQuickQuotaGroups(summary: QuotaSummaryResponse?): List<QuotaGroup> =
    AgyQuotaGroups.groups(summary).filterNot { group ->
        // Includes the native historical Claude/GPT shared bucket, not unrelated
        // groups merely mentioning Claude in descriptive text.
        (group.id + " " + group.title).lowercase().split(QuotaTokenSplitRegex).contains("claude")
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
