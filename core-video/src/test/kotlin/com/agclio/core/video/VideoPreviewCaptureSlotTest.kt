package com.agclio.core.video

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class VideoPreviewCaptureSlotTest {
    private val version = PreviewRevision("project", 1)

    @Test fun repeatedEventsReuseSameCaptureAndRetireCompletedSlot() = runBlocking {
        val jobs = ConcurrentHashMap<String, PreviewCaptureSlot>()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val first = requireNotNull(scheduleFallbackCapture(jobs, version, { false }) {
            entered.complete(Unit)
            finish.await()
        })
        entered.await()
        assertNull(scheduleFallbackCapture(jobs, version, { false }) { error("duplicate") })
        assertSame(first, jobs.getValue("project").job)
        finish.complete(Unit)
        first.join()
        assertTrue(jobs.isEmpty())
    }

    @Test fun newRevisionWaitsForPriorDecoderReleaseEvenAfterRapidReplacement() = runBlocking {
        val jobs = ConcurrentHashMap<String, PreviewCaptureSlot>()
        val entered = CompletableDeferred<Unit>()
        val releasing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val newest = CompletableDeferred<Unit>()
        val first = requireNotNull(scheduleFallbackCapture(jobs, version, { false }) {
            entered.complete(Unit)
            try { awaitCancellation() } finally {
                releasing.complete(Unit)
                withContext(NonCancellable) { release.await() }
            }
        })
        entered.await()
        val second = requireNotNull(scheduleFallbackCapture(jobs, version.copy(version = 2), { false }) {
            error("superseded revision captured")
        })
        releasing.await()
        // Replace immediately: even an un-dispatched successor must not break the release chain.
        val third = requireNotNull(scheduleFallbackCapture(jobs, version.copy(version = 3), { false }) {
            newest.complete(Unit)
        })
        yield()
        assertFalse(newest.isCompleted)
        release.complete(Unit)
        third.join()
        first.join(); second.join()
        assertTrue(newest.isCompleted)
        assertTrue(jobs.isEmpty())
    }

    @Test fun actualEditedFrameClaimCancelsOnlyMatchingFallback() = runBlocking {
        val jobs = ConcurrentHashMap<String, PreviewCaptureSlot>()
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val first = requireNotNull(scheduleFallbackCapture(jobs, version, { false }) {
            entered.complete(Unit)
            try { awaitCancellation() } finally { stopped.complete(Unit) }
        })
        entered.await()
        retireMatchingFallbackCapture(jobs, version.copy(version = 2))
        assertTrue(first.isActive)
        retireMatchingFallbackCapture(jobs, version)
        assertTrue(stopped.isCompleted)
        assertTrue(jobs.isEmpty())
        assertNull(scheduleFallbackCapture(jobs, version, { true }) { error("explicit claim already covers revision") })
        assertTrue(publishesEditedPreview("composition", null))
        assertTrue(publishesEditedPreview("guided", null))
        assertTrue(publishesEditedPreview("nearest", "content://export"))
        assertFalse(publishesEditedPreview("nearest", null))
        assertFalse(publishesEditedPreview("scene", null))
    }
}
