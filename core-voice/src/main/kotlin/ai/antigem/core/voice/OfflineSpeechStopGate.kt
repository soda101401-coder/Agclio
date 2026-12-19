package ai.antigem.core.voice

/** An early stop waits for the offline endpointer instead of hitting an unstarted Android service. */
internal class OfflineSpeechStopGate {
    private var ready = false
    private var stopRequested = false
    private var ended = false

    fun requestStop(): Boolean {
        stopRequested = true
        return shouldStop()
    }

    fun ready(): Boolean {
        ready = true
        return shouldStop()
    }

    fun ended() {
        ended = true
    }

    private fun shouldStop(): Boolean {
        if (!ready || !stopRequested || ended) return false
        ended = true
        return true
    }
}
