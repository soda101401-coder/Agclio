package ai.antigem.data.agent.acp

import org.junit.Assert.*
import org.junit.Test

class AcpTerminalByteTailTest {
    @Test fun preservesSplitUtf8AndTruncatesOnCharacterBoundary() {
        val tail = AcpTerminalByteTail(5)
        val bytes = "甲😀乙".toByteArray(Charsets.UTF_8)
        for (byte in bytes) tail.append(byteArrayOf(byte), 1)
        assertEquals("乙", tail.snapshot(true).output)
        assertTrue(tail.snapshot(true).truncated)
    }
    @Test fun partialCharacterIsNotPublishedBeforeCompletion() {
        val tail = AcpTerminalByteTail(10)
        val bytes = "中".toByteArray(Charsets.UTF_8)
        tail.append(bytes, 1)
        assertEquals("", tail.snapshot(false).output)
        tail.append(bytes.copyOfRange(1, 3), 2)
        assertEquals("中", tail.snapshot(false).output)
        assertFalse(tail.snapshot(false).truncated)
    }
    @Test fun zeroLimitAndMalformedInputStayBounded() {
        val zero = AcpTerminalByteTail(0)
        zero.append(byteArrayOf(1), 1)
        assertEquals("", zero.snapshot(true).output)
        assertTrue(zero.snapshot(true).truncated)
        val tail = AcpTerminalByteTail(2)
        tail.append(byteArrayOf(-1, -1), 2)
        assertTrue(tail.snapshot(true).output.toByteArray(Charsets.UTF_8).size <= 2)
    }
}
