package ai.antigem.data.agent.opencode

/** Scoped to one attached transcript. OpenCode uses the same id for inbox and stored user messages. */
internal class OpenCodeInboxTracker {
    private val queued = mutableSetOf<String>()
    private val steered = mutableSetOf<String>()
    private val completed = mutableSetOf<String>()
    var shownInQueue: Set<String> = emptySet()
        private set

    fun show(ids: Set<String>): Boolean {
        if (shownInQueue == ids) return false
        shownInQueue = ids
        return true
    }

    fun reset() {
        queued.clear()
        steered.clear()
        completed.clear()
        shownInQueue = emptySet()
    }

    // "steer" is also OpenCode's default for an ordinary opening prompt.
    fun observe(id: String, delivery: String?, explicitChange: Boolean = false) {
        if (id.isBlank()) return
        when (delivery) {
            "queue" -> if (id !in completed) {
                queued += id
                steered -= id
            }
            "steer" -> if (explicitChange || id in queued) steered += id
        }
    }

    fun delivered(id: String) {
        completed += id
        queued -= id
    }

    fun cancel(id: String): Boolean {
        if (id in completed) return false
        queued -= id
        steered -= id
        return true
    }

    fun isDelivered(id: String) = id in completed
    fun isSupplement(id: String) = id in steered

    /** Steered instructions that never reached a native user message. */
    fun pendingSupplements(): Set<String> = steered - completed
}
