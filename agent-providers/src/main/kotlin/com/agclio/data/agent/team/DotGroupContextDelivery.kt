package com.agclio.data.agent.team

/** UTF-16 ranges of independently rendered, bounded history in the Rust room prompt. */
data class DotGroupHistorySpan(val key: String, val start: Int, val end: Int, val fullKey: String = key)

data class DotGroupConfirmedContext(val owner: TeamNativeOwner, val keys: Set<String>)

data class DotGroupIncrementalHistory(val receipt: DotGroupConfirmedContext, val history: DotGroupHistory)

data class DotGroupHistory(
    val prompt: String, val spans: List<DotGroupHistorySpan>, val triggerKey: String,
    val incremental: DotGroupIncrementalHistory? = null,
) {
    fun valid(): Boolean = triggerKey.isNotBlank() && spans.withIndex().all { (index, span) ->
        span.key.isNotBlank() && span.fullKey.isNotBlank() && span.start >= (spans.getOrNull(index - 1)?.end ?: 0) &&
            span.start < span.end && span.end <= prompt.length
    }
}

/** A delivery cursor belongs to one live native member, not the shared room history.
 * New/rotated sessions receive the full bounded projection; unknown delivery never advances it.
 */
internal class DotGroupContextDelivery {
    data class Payload(val prompt: String, val keys: Set<String>, val owner: TeamNativeOwner?)
    private var owner: TeamNativeOwner? = null
    private val seen = linkedSetOf<String>()

    /** A snapshot of positive delivery receipts, never attempted sends. */
    @Synchronized
    fun confirmed(actualOwner: TeamNativeOwner?): DotGroupConfirmedContext? =
        if (actualOwner != null && actualOwner == owner && seen.isNotEmpty())
            DotGroupConfirmedContext(actualOwner, seen.toSet()) else null

    @Synchronized
    fun prepare(history: DotGroupHistory?, fallback: String, actualOwner: TeamNativeOwner?): Payload {
        if (history == null || history.prompt != fallback || !history.valid()) {
            return Payload(fallback, emptySet(), actualOwner)
        }
        val known = if (actualOwner != null && actualOwner == owner) seen else emptySet()
        // The renderer reserved its 8000-unit budget for unseen rows. Use
        // that sibling only while the exact owner and all its omission
        // receipts still hold. A replaced/rotated owner gets the full sibling.
        val projected = history.incremental?.takeIf { alternate ->
            actualOwner == alternate.receipt.owner && alternate.receipt.keys.isNotEmpty() &&
                known.containsAll(alternate.receipt.keys) &&
                alternate.history.triggerKey == history.triggerKey && alternate.history.valid()
        }?.history ?: history
        val keys = linkedSetOf(projected.triggerKey)
        val prompt = buildString {
            var end = 0
            for (span in projected.spans) {
                append(projected.prompt, end, span.start)
                if (span.key !in known && span.fullKey !in known) {
                    append(projected.prompt, span.start, span.end)
                    keys += span.key
                }
                end = span.end
            }
            append(projected.prompt, end, projected.prompt.length)
        }
        return Payload(prompt, keys, actualOwner)
    }

    @Synchronized
    fun completed(payload: Payload?, actualOwner: TeamNativeOwner?) {
        if (payload == null || actualOwner == null || payload.owner != actualOwner) return
        if (owner != actualOwner) {
            owner = actualOwner
            seen.clear()
        }
        seen.addAll(payload.keys)
        // An ordinary Dot member rotates at 20 turns; bound held evidence even if a Team
        // root stays alive longer. Eviction is conservative: a row can be sent again.
        while (seen.size > 512) seen.remove(seen.first())
    }
}


/** Estimate the real UTF-16 native prompt, including the existing Work wrapper. */
internal fun DotGroupContextDelivery.Payload.exceedsContextBudget(
    estimatedChars: Int, pureChat: Boolean, budget: Int,
): Boolean = estimatedChars.toLong() + dotWorkConversationPrompt(prompt, pureChat).length > budget
