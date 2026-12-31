package com.agclio.data.agent.team

/** UTF-16 ranges of independently rendered, bounded history in the Rust room prompt. */
data class DotGroupHistorySpan(val key: String, val start: Int, val end: Int, val fullKey: String = key)

data class DotGroupHistory(val prompt: String, val spans: List<DotGroupHistorySpan>, val triggerKey: String) {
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

    @Synchronized
    fun prepare(history: DotGroupHistory?, fallback: String, actualOwner: TeamNativeOwner?): Payload {
        if (history == null || history.prompt != fallback || !history.valid()) {
            return Payload(fallback, emptySet(), actualOwner)
        }
        val known = if (actualOwner != null && actualOwner == owner) seen else emptySet()
        val keys = linkedSetOf(history.triggerKey)
        val prompt = buildString {
            var end = 0
            for (span in history.spans) {
                append(history.prompt, end, span.start)
                if (span.key !in known && span.fullKey !in known) {
                    append(history.prompt, span.start, span.end)
                    keys += span.key
                }
                end = span.end
            }
            append(history.prompt, end, history.prompt.length)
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
