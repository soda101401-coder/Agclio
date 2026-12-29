package com.agclio.core.voice

/** One stop intent per dictation, including offline preparation and AUTO provider replacement.
 * Once listening is submitted, wait for Android's ready callback before calling stopListening. */
internal class OfflineSpeechStopGate {
    private var ready = false
    private var stopRequested = false
    private var ended = false
    private var listeningStarted = false

    /** The caller records Stop before posting to Android's main looper. */
    @Synchronized fun recordStop() { stopRequested = true }

    @Synchronized fun stopWasRequested(): Boolean = stopRequested

    @Synchronized fun stoppedBeforeListening(): Boolean = stopRequested && !listeningStarted

    /** Submit only if Stop has not already won. This is a single native start, not a probe. */
    @Synchronized fun startListening(start: () -> Unit): Boolean {
        if (stopRequested || ended || listeningStarted) return false
        listeningStarted = true
        start()
        return true
    }

    /** Reset the service-specific state, never the user's stop intent. */
    @Synchronized fun prepareReplacement(): Boolean {
        if (stopRequested || ended) return false
        ready = false
        listeningStarted = false
        return true
    }

    @Synchronized fun requestStop(): Boolean {
        stopRequested = true
        return shouldStop()
    }

    @Synchronized fun ready(): Boolean {
        if (!listeningStarted) return false
        ready = true
        return shouldStop()
    }

    @Synchronized fun ended() {
        ended = true
    }

    private fun shouldStop(): Boolean {
        if (!listeningStarted || !ready || !stopRequested || ended) return false
        ended = true
        return true
    }
}
