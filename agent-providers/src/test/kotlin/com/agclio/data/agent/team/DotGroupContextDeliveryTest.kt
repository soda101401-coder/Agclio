package com.agclio.data.agent.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DotGroupContextDeliveryTest {
    private val owner = TeamNativeOwner("default", "codex", "native", "runtime", "1")
    private fun history(vararg rows: Pair<String, String>, trigger: String): DotGroupHistory {
        val text = StringBuilder("Announcement 🍊\n")
        val spans = rows.map { (id, line) ->
            val start = text.length
            text.append(line).append('\n')
            DotGroupHistorySpan(id, start, text.length)
        }
        text.append("Latest user:\n").append(trigger)
        return DotGroupHistory(text.toString(), spans, trigger)
    }

    @Test fun sendsOnlyUnseenRowsAfterCompletedNativeTurn() {
        val delivery = DotGroupContextDelivery()
        val first = history("older" to "old", trigger = "user1")
        val payload = delivery.prepare(first, first.prompt, owner)
        assertEquals(first.prompt, payload.prompt)
        delivery.completed(payload, owner)
        val second = history("older" to "old", "user1" to "first user", "peer1" to "new evidence", trigger = "user2")
        val sent = delivery.prepare(second, second.prompt, owner)
        assertEquals("Announcement 🍊\nnew evidence\nLatest user:\nuser2", sent.prompt)
        assertEquals(setOf("peer1", "user2"), sent.keys)
        // An accepted-but-unconfirmed supplement must not advance history.
        assertEquals(sent, delivery.prepare(second, second.prompt, owner))
        delivery.completed(sent, owner)
        assertTrue(delivery.prepare(second, second.prompt, owner).prompt.endsWith("Latest user:\nuser2"))
    }

    @Test fun newNativeOwnerAndRotatedSlotGetBoundedFullContext() {
        val delivery = DotGroupContextDelivery()
        val first = history("older" to "old", trigger = "user1")
        delivery.completed(delivery.prepare(first, first.prompt, owner), owner)
        assertEquals(first.prompt, delivery.prepare(first, first.prompt, owner.copy(generation = "2")).prompt)
        assertEquals(first.prompt, DotGroupContextDelivery().prepare(first, first.prompt, owner).prompt)
        assertEquals(first.prompt, delivery.prepare(first, first.prompt, null).prompt)
    }

    @Test fun partialHistoryDoesNotHideLargerOrCompleteEvidence() {
        val delivery = DotGroupContextDelivery()
        val excerpt = history("row:partial" to "tail", trigger = "user1")
        val partial = excerpt.copy(spans = excerpt.spans.map { it.copy(fullKey = "row") })
        delivery.completed(delivery.prepare(partial, partial.prompt, owner), owner)
        val full = history("row" to "complete message and tail", trigger = "user2")
        assertEquals(full.prompt, delivery.prepare(full, full.prompt, owner).prompt)
        val sentFull = delivery.prepare(full, full.prompt, owner)
        delivery.completed(sentFull, owner)
        assertTrue("tail" !in delivery.prepare(partial, partial.prompt, owner).prompt)
    }

    @Test fun changedContentAndMalformedProjectionNeverDropText() {
        val delivery = DotGroupContextDelivery()
        val first = history("id:old" to "old", trigger = "user1")
        delivery.completed(delivery.prepare(first, first.prompt, owner), owner)
        val second = history("id:changed" to "changed", trigger = "user2")
        assertEquals(second.prompt, delivery.prepare(second, second.prompt, owner).prompt)
        assertEquals(second.prompt, delivery.prepare(second.copy(spans = listOf(DotGroupHistorySpan("id:old", 1, 999))), second.prompt, owner).prompt)
        assertEquals("fallback", delivery.prepare(second, "fallback", owner).prompt)
    }
}
