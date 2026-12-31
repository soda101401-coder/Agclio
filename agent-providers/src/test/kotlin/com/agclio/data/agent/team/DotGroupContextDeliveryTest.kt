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

    @Test fun onlyConfirmedOwnerGetsPrebudgetIncrementalSibling() {
        val delivery = DotGroupContextDelivery()
        val first = history("old" to "large old content", trigger = "first")
        delivery.completed(delivery.prepare(first, first.prompt, owner), owner)
        val receipt = requireNotNull(delivery.confirmed(owner))
        assertEquals(setOf("old", "first"), receipt.keys)
        val full = history("old" to "large old content", trigger = "next")
        val incremental = history("olderMissed" to "unseen peer evidence 🌱", trigger = "next")
        val both = full.copy(incremental = DotGroupIncrementalHistory(receipt, incremental))
        assertEquals(incremental.prompt, delivery.prepare(both, both.prompt, owner).prompt)
        assertEquals(setOf("olderMissed", "next"), delivery.prepare(both, both.prompt, owner).keys)
        assertEquals(full.prompt, delivery.prepare(both, both.prompt, owner.copy(generation = "2")).prompt)
        assertEquals(full.prompt, DotGroupContextDelivery().prepare(both, both.prompt, owner).prompt)
        assertEquals(null, delivery.confirmed(owner.copy(profile = "other")))
        // A receipt evicted by the existing bounded ledger cannot justify omissions.
        delivery.completed(DotGroupContextDelivery.Payload("", (1..513).map { "other-$it" }.toSet(), owner), owner)
        assertEquals(full.prompt, delivery.prepare(both, both.prompt, owner).prompt)
    }

    @Test fun rotationUsesTheRealIncrementalWorkWrappedPrompt() {
        val delivery = DotGroupContextDelivery()
        val first = history("old" to "旧🌱".repeat(2000), trigger = "first")
        delivery.completed(delivery.prepare(first, first.prompt, owner), owner)
        val full = first.copy(triggerKey = "next")
        val incremental = history("peer" to "Unexpected new evidence", trigger = "next")
        val both = full.copy(incremental = DotGroupIncrementalHistory(requireNotNull(delivery.confirmed(owner)), incremental))
        val actual = delivery.prepare(both, full.prompt, owner)
        assertTrue(full.prompt.length + 117_000 > 120_000)
        assertTrue(!actual.exceedsContextBudget(117_000, pureChat = false, budget = 120_000))
        val wrappedLength = dotWorkConversationPrompt(actual.prompt, pureChat = false).length
        assertTrue(actual.exceedsContextBudget(120_001 - wrappedLength, pureChat = false, budget = 120_000))
        assertTrue(!actual.exceedsContextBudget(120_000 - wrappedLength, pureChat = false, budget = 120_000))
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
