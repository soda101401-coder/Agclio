package com.agclio.data.agent.claude

import com.agclio.domain.model.QuotaGroup
import com.agclio.domain.model.QuotaWindowUi
import com.agclio.domain.model.resolveQuotaGroup
import java.util.Locale

/**
 * Claude's plan limits as quota groups. The 5-hour limit and the weekly limit cover every model ("All models"); a
 * model with its own weekly share (Fable on Max: at most half of the weekly limit) gets its own group, which counts
 * against the 5-hour limit, its own share and the all-models weekly limit.
 */
object ClaudeQuotaGroups {
    const val ALL = "all"

    /**
     * The groups for the plan, or none when there are no plan limits (API billing, not loaded yet).
     */
    fun groupsForUsage(usage: ClaudeUsageInfo?): List<QuotaGroup> =
        usage?.quotaGroups?.let(::fromNative).orEmpty().map { group ->
            group.copy(
                fiveHour = group.fiveHour?.copy(observedAtMs = usage?.observedAtMs ?: 0L),
                weekly = group.weekly.map { it.copy(observedAtMs = usage?.observedAtMs ?: 0L) },
            )
        }

    fun fromNative(groups: List<com.agclio.data.session.ClaudeQuotaGroupV2>): List<QuotaGroup> =
        groups.map { group ->
            QuotaGroup(group.id, group.title,
                group.fiveHour?.let { QuotaWindowUi(it.label, it.remaining, it.resetIso) },
                group.weekly.map { QuotaWindowUi(it.label, it.remaining, it.resetIso) })
        }

    /** The group of model [value] ("fable", "claude-fable-5", "opus"…): the user's choice, else by name. */
    fun groupOf(value: String, displayName: String?, groups: List<QuotaGroup>, overrides: Map<String, String>): QuotaGroup? =
        resolveQuotaGroup(groups, value, overrides) { autoGroup(value, displayName, groups) }

    fun autoGroup(value: String, displayName: String?, groups: List<QuotaGroup>): QuotaGroup? {
        val name = "$value ${displayName.orEmpty()}".lowercase(Locale.ROOT)
        return groups.firstOrNull { it.id != ALL && name.contains(it.title.lowercase(Locale.ROOT)) }
            ?: groups.firstOrNull { it.id == ALL }
    }
}
