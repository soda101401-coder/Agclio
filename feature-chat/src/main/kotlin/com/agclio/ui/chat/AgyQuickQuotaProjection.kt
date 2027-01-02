package com.agclio.ui.chat

import com.agclio.data.session.AuthPhase
import com.agclio.data.session.CanonicalAgyQuotaSummary
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.domain.model.AgyQuotaGroups
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.QuotaGroup
import com.agclio.domain.model.QuotaWindowUi

/** Rust verifies finite remainingFraction in [0, 1] and omits unobserved windows. */
internal fun confirmedAgyCanonicalSummary(
    status: ProviderAuthStatus?,
    generation: String?,
): CanonicalAgyQuotaSummary? {
    if (status == null || status.provider != ProviderId.AGY || status.phase != AuthPhase.SIGNED_IN) return null
    if (generation != null && status.resolvedGeneration != generation) return null
    return status.canonicalMeta?.confirmedAgyQuotaSummary
}

/** This is a presentation preference, not a change to AGY native quota inventory. */
internal fun agyQuickQuotaGroups(summary: CanonicalAgyQuotaSummary?): List<QuotaGroup> {
    if (summary == null) return emptyList()
    val visible = summary.copy(groups = summary.groups.filterNot { it.isClaudeSharedBucket })
    return AgyQuotaGroups.groups(visible.toQuotaSummaryResponse())
}

internal fun agyQuickModelWindows(
    status: ProviderAuthStatus?, generation: String?, model: AiModel, overrides: Map<String, String>,
): List<QuotaWindowUi> {
    val rustConfirmed = confirmedAgyCanonicalSummary(status, generation) ?: return emptyList()
    val all = AgyQuotaGroups.groups(rustConfirmed.toQuotaSummaryResponse())
    // Resolve against all actual groups before filtering. Never reinterpret a
    // hidden Claude bucket as another model's allowance.
    val matching = AgyQuotaGroups.groupOf(model, all, overrides) ?: return emptyList()
    val hiddenClaudeBucket = rustConfirmed.groups.firstOrNull { it.groupId == matching.id }?.isClaudeSharedBucket == true
    if (hiddenClaudeBucket) return emptyList()
    return matching.headerWindows.map { it.copy(observedAtMs = status?.quotaObservedAtMs ?: 0L) }
}
