package ai.antigem.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentCapsuleWidthsTest {
    @Test fun twoAndThreeAgentsUseNaturalWidth() {
        assertEquals(listOf(49, 86), allocateAgentCapsuleWidths(250, listOf(35, 72), listOf(49, 86)))
        assertEquals(listOf(49, 86, 58), allocateAgentCapsuleWidths(250, listOf(35, 72, 44), listOf(49, 86, 58)))
    }

    @Test fun fourAgentsCompressPaddingBeforeLabels() {
        val minimum = listOf(35, 72, 44, 51)
        val preferred = listOf(49, 86, 58, 65)
        val widths = allocateAgentCapsuleWidths(230, minimum, preferred)
        assertEquals(4, widths.size)
        assertEquals(230, widths.sum())
        assertTrue(widths.indices.all { widths[it] in minimum[it]..preferred[it] })
    }

    @Test fun narrowWindowKeepsEveryAgent() {
        val widths = allocateAgentCapsuleWidths(82, List(4) { 24 }, List(4) { 36 })
        assertEquals(4, widths.size)
        assertEquals(82, widths.sum())
        assertTrue(widths.all { it > 0 })
    }

    @Test fun emptyAndSingleAgent() {
        assertEquals(emptyList<Int>(), allocateAgentCapsuleWidths(0, emptyList(), emptyList()))
        assertEquals(listOf(40), allocateAgentCapsuleWidths(40, listOf(30), listOf(50)))
    }
}
