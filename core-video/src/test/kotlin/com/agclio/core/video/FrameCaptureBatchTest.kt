package com.agclio.core.video

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Test

class FrameCaptureBatchTest {
    @Test fun failedBatchClosesBeforeFallbackAndKeepsOnlyMissingTimestamps() = runBlocking {
        var open = false
        val fallback = mutableListOf<Long>()
        val recycled = mutableListOf<String>()
        val result = collectFrameBatch(listOf(1L, 2L, 3L), recycle = recycled::add, batch = { frames ->
            open = true
            try {
                tryFrameBatch {
                    frames[1L] = "one"
                    throw IllegalStateException("seek stalled")
                }
            } finally { open = false }
        }, single = { time ->
            assertFalse("fallback must not overlap with failed batch decoder", open)
            fallback += time
            "single-$time"
        })
        assertEquals(listOf(2L, 3L), fallback)
        assertEquals(listOf("one", "single-2", "single-3"), result.values.toList())
        assertTrue(recycled.isEmpty())
    }

    @Test fun localSeekTimeoutFallsBackButParentCancellationDoesNot() = runBlocking {
        var fallback = 0
        val local = collectFrameBatch(listOf(1L, 2L), recycle = { _: String -> }, batch = {
            tryFrameBatch { withTimeout(5L) { awaitCancellation() } }
        }, single = { (++fallback).toString() })
        assertEquals(2, local.size)
        try {
            withTimeout(5L) {
                collectFrameBatch(listOf(1L, 2L), recycle = { _: String -> }, batch = {
                    tryFrameBatch { awaitCancellation() }
                }, single = { (++fallback).toString() })
            }
            fail("parent cancellation swallowed")
        } catch (_: CancellationException) { }
        assertEquals(2, fallback)
    }

    @Test fun everyOwnedFrameIsRecycledOnFailureOrCancellation() = runBlocking {
        val recycled = mutableListOf<String>()
        try {
            collectFrameBatch(listOf(1L, 2L, 3L), recycle = recycled::add, batch = { frames ->
                tryFrameBatch {
                    frames[1L] = "one"
                    throw IllegalArgumentException("seek")
                }
            }, single = { time ->
                if (time == 2L) "two" else throw IllegalStateException("single failed")
            })
            fail("failed fallback returned partial receipt")
        } catch (_: IllegalStateException) { }
        assertEquals(listOf("one", "two"), recycled)
        try {
            collectFrameBatch<String>(listOf(1L, 2L), recycle = recycled::add, batch = { frames ->
                frames[1L] = "cancelled"
                throw CancellationException("caller cancelled")
            }, single = { error("cancel must not call fallback") })
            fail("cancel swallowed")
        } catch (_: CancellationException) { }
        assertEquals(listOf("one", "two", "cancelled"), recycled)
    }

    @Test fun decoderReleaseFailureIsNotRetriedWithAnotherDecoder() = runBlocking {
        var fallback = 0
        val recycled = mutableListOf<String>()
        try {
            collectFrameBatch<String>(listOf(1L, 2L), recycle = recycled::add, batch = { frames ->
                frames[1L] = "one"
                throw IllegalStateException("decoder release failed")
            }, single = { (++fallback).toString() })
            fail("resource release failure must propagate")
        } catch (_: IllegalStateException) { }
        assertEquals(0, fallback)
        assertEquals(listOf("one"), recycled)
    }

}
