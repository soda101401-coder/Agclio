package com.agclio.core.video

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class PreviewRevision(val planId: String, val version: Int)
internal data class PreviewCaptureSlot(val revision: PreviewRevision, val job: Job)

/** Only a real edited-output visual receipt supersedes the optional live preview. */
internal fun publishesEditedPreview(sampling: String, exportUri: String?): Boolean =
    sampling == "composition" || sampling == "guided" || exportUri != null

/** Coalesce the existing host fallback job per plan. Replacements await decoder release. */
internal fun CoroutineScope.scheduleFallbackCapture(
    jobs: ConcurrentHashMap<String, PreviewCaptureSlot>,
    revision: PreviewRevision,
    isAlreadyCovered: () -> Boolean,
    capture: suspend () -> Unit,
): Job? = synchronized(jobs) {
    if (isAlreadyCovered()) return@synchronized null
    val prior = jobs[revision.planId]
    if (prior?.revision == revision && !prior.job.isCompleted) return@synchronized null
    prior?.job?.cancel()
    val task = launch(start = CoroutineStart.UNDISPATCHED) {
        // Enter the join before returning the slot, even if the next event immediately cancels it.
        // If this successor is itself superseded, wait through the entire predecessor
        // chain before completing. A rapid edit must not open overlapping fallback decoders.
        withContext(NonCancellable) { prior?.job?.join() }
        currentCoroutineContext().ensureActive()
        capture()
    }
    val slot = PreviewCaptureSlot(revision, task)
    jobs[revision.planId] = slot
    task.invokeOnCompletion { jobs.remove(revision.planId, slot) }
    task
}

/** An actual frame claim is published before this call; concurrent events see it and skip. */
internal suspend fun retireMatchingFallbackCapture(
    jobs: ConcurrentHashMap<String, PreviewCaptureSlot>,
    revision: PreviewRevision,
) {
    val prior = synchronized(jobs) { jobs[revision.planId]?.takeIf { it.revision == revision } }
    prior?.job?.cancelAndJoin()
}
