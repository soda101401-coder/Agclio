package ai.antigem.ui.components

/** A queued native callback belongs to one actual document and one mounted preview host. */
internal class PreviewCallbackLease {
    data class Ticket(val document: String, val hostEpoch: Long, val active: Boolean)

    @Volatile private var current = Ticket("", 0, false)
    val document: String get() = current.document

    // Host/document changes are main-thread-owned. JS bridge reads one immutable snapshot.
    fun bindDocument(document: String) {
        val old = current
        if (old.document != document || !old.active) current = Ticket(document, old.hostEpoch + 1, true)
    }

    fun invalidateHost() {
        val old = current
        current = old.copy(hostEpoch = old.hostEpoch + 1, active = false)
    }

    fun capture(document: String): Ticket? = current.takeIf { it.active && it.document == document }
    fun isCurrent(ticket: Ticket): Boolean = ticket == current
}
