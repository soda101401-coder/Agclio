package com.agclio.ui.chat

import com.agclio.ui.components.VoiceRecordingControls

/** A specific mounted room and draft; identity changes on navigation even if the room ID repeats. */
internal class DotDictationDestination(
    val isCurrent: () -> Boolean,
    val readDraft: () -> String,
    val writeDraft: (String) -> Unit,
    val mayUseNativeAgy: () -> Boolean = { false },
)

internal class DotDictationBinding(
    val owner: DotDictationDestination?,
    val recording: VoiceRecordingControls?,
    val start: (DotDictationDestination) -> Unit,
    val cancel: (DotDictationDestination) -> Unit,
)

/** Defer sending until terminal recognition; partial callbacks never dispatch messages. */
internal class DraftDictationAttempt(
    val isCurrent: () -> Boolean,
    val readDraft: () -> String,
    val writeDraft: (String) -> Unit,
    val dot: DotDictationDestination? = null,
) {
    private val original = readDraft()
    private var committed = original
    private var latest = original
    private var send: (() -> Unit)? = null
    private var recognized = false

    fun ownsDraft(): Boolean = isCurrent() && readDraft() == latest

    fun partial(text: String, final: Boolean) {
        if (!ownsDraft()) return
        val segment = text.trim()
        if (segment.isEmpty()) return
        if (final) recognized = true
        latest = joinDictationText(committed, segment)
        if (final) committed = latest
        writeDraft(latest)
    }

    fun sendWhenReady(action: () -> Unit) { send = action }

    fun finish(success: Boolean) {
        val action = send
        send = null
        if (success && recognized && ownsDraft()) action?.invoke()
    }

    fun cancel() {
        send = null
        if (ownsDraft()) writeDraft(original)
    }
}

/** Controls the one existing recorder and its one active draft callback owner. */
internal class DraftDictationSession(
    private val controller: com.agclio.core.voice.VoiceDictationController,
    private val active: androidx.compose.runtime.MutableState<DraftDictationAttempt?>,
    private val onBeforeStart: () -> Unit,
    private val onError: (String) -> Unit,
) {
    fun cancel(attempt: DraftDictationAttempt, restore: Boolean = true) {
        if (active.value !== attempt) return
        if (restore) attempt.cancel()
        active.value = null
        controller.cancel()
    }

    fun finish(attempt: DraftDictationAttempt, success: Boolean) {
        if (active.value !== attempt) return
        active.value = null
        attempt.finish(success)
    }

    fun begin(attempt: DraftDictationAttempt) {
        if (!attempt.isCurrent()) return
        onBeforeStart()
        active.value = attempt
        fun apply(text: String, final: Boolean) {
            if (active.value !== attempt) return
            if (!attempt.ownsDraft()) {
                cancel(attempt, restore = false)
                return
            }
            attempt.partial(text, final)
            if (final && !controller.state.value.isRecording && !controller.state.value.isTranscribing) {
                finish(attempt, success = true)
            }
        }
        controller.start({ apply(it, false) }, { apply(it, true) }) {
            if (active.value === attempt) {
                if (attempt.isCurrent() && !controller.state.value.needsVoiceModelSetup) onError(it)
                finish(attempt, success = false)
            }
        }
    }

    fun controls(attempt: DraftDictationAttempt?, finishing: Boolean) = attempt?.let {
        VoiceRecordingControls(
            amplitude = controller.amplitudeFlow,
            finishing = finishing,
            cancel = { cancel(it) },
            stop = { if (active.value === it) controller.stop() },
            stopAndSend = { send ->
                if (active.value === it && it.ownsDraft()) {
                    it.sendWhenReady(send)
                    controller.stop()
                }
            },
        )
    }
}
