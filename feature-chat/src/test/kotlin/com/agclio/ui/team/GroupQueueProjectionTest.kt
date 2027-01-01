package com.agclio.ui.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class GroupQueueProjectionTest {
    private fun presence(member: String) = GroupRoomPresence(
        running = true,
        readingMemberIds = setOf(member),
        receipts = mapOf("user" to mapOf(member to GroupReadStatus.SPEAKING)),
    )

    @Test fun newestQueueRevisionOwnsThePresenceAndPendingSnapshot() {
        val host = Any()
        val projection = GroupQueueProjection { host }
        val latest = presence("new")
        assertTrue(projection.updatePending("room", host, 12, true, latest))
        assertFalse(projection.updatePending("room", host, 11, false, presence("old")))
        assertEquals(latest, projection.presenceOf("room"))
        assertTrue(projection.hasPending("room"))

        assertTrue(projection.updatePending("room", host, 13, false))
        // An equal-revision response can fill in the previously missing presence.
        val finished = GroupRoomPresence(receipts = latest.receipts)
        assertFalse(projection.updatePending("room", host, 13, true, finished))
        assertFalse(projection.hasPending("room"))
        assertEquals(finished, projection.roomPresence.value["room"])
    }

    @Test fun outOfOrderConcurrentNativeUpdatesCannotRollBackPresence() {
        val host = Any()
        val projection = GroupQueueProjection { host }
        val old = presence("old")
        val latest = presence("new")
        val ready = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val older = executor.submit {
                repeat(64) { index ->
                    ready.await(5, TimeUnit.SECONDS)
                    projection.updatePending("room-$index", host, 11, false, old)
                }
            }
            val newer = executor.submit {
                repeat(64) { index ->
                    ready.await(5, TimeUnit.SECONDS)
                    projection.updatePending("room-$index", host, 12, true, latest)
                }
            }
            older.get(10, TimeUnit.SECONDS)
            newer.get(10, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
        repeat(64) { index ->
            assertEquals(latest, projection.presenceOf("room-$index"))
            assertTrue(projection.hasPending("room-$index"))
        }
    }

    @Test fun hostDisconnectAndReplacementInvalidateOnlyOnlineProjection() {
        val a = Any()
        val b = Any()
        var active: Any? = a
        val projection = GroupQueueProjection { active }
        projection.updatePending("room", a, 99, true, presence("a"))
        projection.acknowledged("room", a, true, "intent")
        assertTrue(projection.syncedWith("room", a))

        active = null
        // Reads already reject the departed host before the observer runs.
        assertEquals(GroupRoomPresence(), projection.presenceOf("room"))
        assertFalse(projection.hasPending("room"))
        assertFalse(projection.syncedWith("room", a))
        projection.hostChanged()
        assertTrue(projection.roomPresence.value.isEmpty())
        assertEquals("intent", projection.committedMessage("room"))

        // A replacement may start with a lower revision for the same room.
        active = b
        val latest = presence("b")
        assertTrue(projection.updatePending("room", b, 1, true, latest))
        projection.acknowledged("room", b, true, null)
        // Delayed host observer emissions and stale old-host receipts cannot roll it back.
        projection.hostChanged()
        assertFalse(projection.updatePending("room", a, 100, false, presence("a")))
        projection.acknowledged("room", a, false, null)
        assertEquals(latest, projection.roomPresence.value["room"])
        assertTrue(projection.hasPending("room"))
        assertTrue(projection.syncedWith("room", b))
        assertFalse(projection.syncedWith("room", a))
        assertEquals("intent", projection.committedMessage("room"))
    }

    @Test fun interruptedCleanupOnlyPublishesNewEvidenceOrMissingTerminalCleanup() {
        val updates = mutableListOf<GroupReadStatus?>()
        // A final read/speak/pass or admitted supplement is already published.
        publishInterruptedGroupPresence(true, true, true, { updates += it })
        // Rust terminal settle cleared reading; no new reply evidence exists.
        publishInterruptedGroupPresence(false, true, false, { updates += it })
        assertTrue(updates.isEmpty())
        // Missing settle confirmation still needs reading-only cleanup.
        publishInterruptedGroupPresence(false, false, false, { updates += it })
        // Native observation merits a READ receipt even if reading was already cleared.
        publishInterruptedGroupPresence(false, true, true, { updates += it })
        publishInterruptedGroupPresence(false, false, true, { updates += it })
        assertEquals(listOf(null, GroupReadStatus.READ, GroupReadStatus.READ), updates)
    }

    @Test fun runningRoomIdentityChangesWithoutBorrowingAnotherRoomsPresence() {
        val idle = GroupRoomPresence()
        assertTrue(idle.isRunningFor("a", "a") { error("Native drain already owns the room") })
        // Same running boolean, different real host room: A stops, B starts.
        assertFalse(idle.isRunningFor("a", "b") { false })
        assertTrue(idle.isRunningFor("b", "b") { false })
        val online = GroupRoomPresence(running = true)
        assertTrue(online.isRunningFor("a", null) { false })
        assertFalse(online.isRunningFor("a", null) { true })
        assertTrue(online.isRunningFor("a", "a") { true })
    }

    @Test fun receiptProjectionPreservesOrderAndFiltersInOneTimelinePass() {
        val member = mapOf("member" to GroupReadStatus.READ)
        val receipts = linkedMapOf("old" to member, "missing" to member, "new" to member)
        val items = List(120) { index ->
            val id = when (index) { 0 -> "old"; 118, 119 -> "new"; else -> "message-$index" }
            TeamDotThreadItem.SystemNotice(id, index.toLong(), "")
        }
        var reads = 0
        val timeline = object : AbstractList<TeamDotThreadItem>() {
            override val size: Int get() = items.size
            override fun get(index: Int): TeamDotThreadItem {
                reads++
                return items[index]
            }
        }
        val visible = visibleGroupReceipts(receipts, timeline)
        assertEquals(listOf("old", "new"), visible.keys.toList())
        assertEquals(items.size, reads)
        reads = 0
        val latest = mapOf("new" to member)
        assertSame(latest, visibleGroupReceipts(latest, timeline))
        assertEquals(1, reads)
    }
}
