package ai.antigem.ui.components

import org.junit.Assert.*
import org.junit.Test

class TerminalFindTest {
    @Test fun matchesWrappedPhysicalRowsButNotSeparateLines() {
        val data = mapOf(-2 to "build FAIL", -1 to "ED here", 0 to "failed twice failed", 1 to "failure")
        val snapshot = TerminalFindSnapshot.capture(2, 2) { row -> data.getValue(row) to (row == -2) }
        val result = snapshot.find("failed")
        assertEquals(listOf(0, 0, -2), result.hits.map { it.row })
        assertEquals("FAIL" + "ED", result.hits.last().snippet.substring(
            result.hits.last().start, result.hits.last().end
        ))
        assertTrue(snapshot.find("herefailed").hits.isEmpty())
    }

    @Test fun aMatchLaterInWrappedOutputJumpsToItsPhysicalRow() {
        val snapshot = TerminalFindSnapshot.capture(3, 1) { row ->
            when (row) {
                -3 -> "" to true
                -2 -> "a line " to true
                -1 -> "that has " to true
                else -> "the match" to false
            }
        }
        val hit = snapshot.find("the match").hits.single()
        assertEquals(0, hit.row)
        assertEquals(0, snapshot.verifiedRow(hit, 3, 1) { start, end ->
            assertEquals(-3, start); assertEquals(0, end); "a line that has the match"
        })
    }

    @Test fun readsOnlyBoundedRecentRowsAndDoesNotSearchPastHitCap() {
        var reads = 0
        val snapshot = TerminalFindSnapshot.capture(50_000, 25) { row ->
            reads++
            "[$row] repeated repeated" to false
        }
        assertTrue(snapshot.limited)
        assertEquals(TerminalFindSnapshot.MAX_ROWS, reads)
        assertEquals(24, snapshot.find("[24] repeated").hits.single().row)
        assertTrue(snapshot.find("-49999").hits.isEmpty())
        val many = snapshot.find("repeated")
        assertEquals(TerminalFindSnapshot.MAX_HITS, many.hits.size)
        assertTrue(many.limited)
    }

    @Test fun rowJumpNeverUsesAChangedOrExpiredRow() {
        val snapshot = TerminalFindSnapshot.capture(4, 1) { row -> "line $row" to false }
        val hit = snapshot.find("line -2").hits.single()
        assertNull(snapshot.verifiedRow(hit, 1, 1) { _, _ -> fail("expired row was read"); "" })
        assertNull(snapshot.verifiedRow(hit, 4, 1) { _, _ -> "new line there" })
        assertEquals(-2, snapshot.verifiedRow(hit, 4, 1) { start, end ->
            assertEquals(-2, start); assertEquals(-2, end); "line -2"
        })
    }
}
