package com.agclio.ui.team

/** Bounded, durable at-most-once alert receipts, not a second message history. The caller serializes writes. */
internal class DotMessageReceiptLedger(
    private val load: () -> List<String>,
    private val persist: (List<String>) -> Boolean,
    private val capacity: Int = 1024,
) {
    private var seen: LinkedHashSet<String>? = null

    fun claim(identity: String): Boolean {
        val previous = seen ?: LinkedHashSet(load().takeLast(capacity)).also { seen = it }
        if (identity in previous) return false
        val next = (previous.toList() + identity).takeLast(capacity)
        // Record consumption before notifying (including viewed/muted messages). Reopening
        // cannot replay an alert the system already displayed/dismissed.
        if (!persist(next)) return false
        seen = LinkedHashSet(next)
        return true
    }
    fun claimForDelivery(identity: String, alreadyPublished: Boolean, viewedAtArrival: Boolean, viewingNow: Boolean): Boolean =
        claim(identity) && !alreadyPublished && !viewedAtArrival && !viewingNow

}
