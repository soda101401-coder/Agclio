package com.agclio.ui.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DotHistoryCacheTest {
    @Test fun diskReadDoesNotBlockUnrelatedRoomAndLateReadCannotOverwriteNewMessages() {
        val lock = Any()
        val cache = mutableMapOf<String, List<String>>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val written = CountDownLatch(1)
        val reader = thread {
            loadMissingDotHistory(lock, cache, "a", { true }) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                listOf("old")
            }
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val writer = thread {
            synchronized(lock) {
                cache["b"] = listOf("other room")
                cache["a"] = listOf("newer local message")
            }
            written.countDown()
        }
        try {
            assertTrue("Other room must remain usable during disk read", written.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            reader.join(5000)
            writer.join(5000)
        }
        assertFalse(reader.isAlive)
        assertEquals(listOf("newer local message"), cache["a"])
        assertEquals(listOf("other room"), cache["b"])
    }

    @Test fun manyCachedRoomsNeverReadAgainAndRemovedOwnerCannotBePublished() {
        val lock = Any()
        val rooms = (0 until 1000).toMutableSet()
        val cache = rooms.associateWith { listOf(it) }.toMutableMap()
        var reads = 0
        rooms.forEach { id ->
            loadMissingDotHistory(lock, cache, id, { id in rooms }) {
                reads++
                emptyList()
            }
        }
        assertEquals(0, reads)
        cache.remove(12)
        loadMissingDotHistory(lock, cache, 12, { 12 in rooms }) {
            synchronized(lock) { rooms.remove(12) }
            listOf(12)
        }
        assertFalse(12 in cache)
    }
}
