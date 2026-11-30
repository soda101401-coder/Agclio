package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class LinuxProbeHintTest {
    @Test fun priorSuccessfulCandidateIsTriedFirstWithoutRemovingAlternatives() {
        val candidates = listOf(0, 1, 2, 3)
        assertEquals(listOf(2, 0, 1, 3), LinuxCompatibility.preferredFirst(candidates, 2))
        assertEquals(candidates, LinuxCompatibility.preferredFirst(candidates, 0))
        assertEquals(candidates, LinuxCompatibility.preferredFirst(candidates, 4))
        assertEquals(candidates, LinuxCompatibility.preferredFirst(candidates, null))
        assertEquals(listOf(true, false), LinuxCompatibility.preferredFirst(listOf(false, true), true))
    }
}
