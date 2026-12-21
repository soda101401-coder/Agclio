package ai.antigem.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TerminalExecutionTailTest {
    @Test fun preservesCommandBoundaryAndNormalizesLineSeparators() {
        val text = "prior\r\ncommand\rstatus\nresult\r\n"
        assertEquals("status\nresult\n", terminalExecutionTail(text, 100, 2))
        assertEquals("result\n", terminalExecutionTail(text, 2, 2))
        assertEquals("", terminalExecutionTail(text, 100, 4))
    }

    @Test fun invalidOffsetFallsBackToLatestLines() {
        val text = "first\n\n\u001B[32m末尾"
        assertEquals("\n\u001B[32m末尾", terminalExecutionTail(text, 2, 3))
        assertEquals("\n\u001B[32m末尾", terminalExecutionTail(text, 2, -1))
    }

    @Test fun preservesEmptyAndInvalidLineLimits() {
        assertEquals("", terminalExecutionTail("line", 0, 0))
        assertEquals("", terminalExecutionTail("", 100, 0))
        assertThrows(IllegalArgumentException::class.java) {
            terminalExecutionTail("line", -1, 0)
        }
    }
}
