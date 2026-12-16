package ai.antigem.ui.chat

/** Confined to Main: cancel and the once-only wire handoff cannot both win. */
internal class AcpFirstSend(private val matchesOrigin: () -> Boolean) {
    private enum class Phase { WAITING, CANCELLED, WRITING, SENT }
    private var phase = Phase.WAITING

    fun beginWire(): Boolean {
        if (phase != Phase.WAITING) return false
        if (!matchesOrigin()) {
            phase = Phase.CANCELLED
            return false
        }
        phase = Phase.WRITING
        return true
    }

    fun cancel(): Boolean {
        if (phase != Phase.WAITING) return false
        phase = Phase.CANCELLED
        return true
    }

    fun confirmWire(): Boolean {
        if (phase != Phase.WRITING) return false
        phase = Phase.SENT
        return true
    }
}
