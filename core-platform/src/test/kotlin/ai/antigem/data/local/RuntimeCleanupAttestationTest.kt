package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class RuntimeCleanupAttestationTest {
    private val record = PersistedRuntimeExecution("execution", RuntimeExecutionPhase.EXITED,
        3, 130, "stdio-v1", cleanupConfirmed = true, leaseInactive = true)

    @Test fun highExitCodeDoesNotInvalidateAttestedCleanup() {
        for (code in listOf(0, 1, 127, 128, 130, 137, 143, 255)) {
            assertTrue(record.copy(exitCode = code).confirmsCleanup(record.id, code, true))
        }
    }

    @Test fun ambiguousOrUnattestedExitCannotReleaseEnvironment() {
        val failed = record.copy(phase = RuntimeExecutionPhase.FAILED, exitCode = 125)
        assertTrue(failed.confirmsCleanup(record.id, 125, true))
        assertFalse(failed.copy(cleanupConfirmed = false).confirmsCleanup(record.id, 125, true))
        assertFalse(record.copy(cleanupConfirmed = false).confirmsCleanup(record.id, 130, true))
        assertFalse(record.copy(leaseInactive = false).confirmsCleanup(record.id, 130, true))
        assertFalse(record.copy(revision = 2).confirmsCleanup(record.id, 130, true))
        assertFalse(record.confirmsCleanup("other", 130, true))
        assertFalse(record.confirmsCleanup(record.id, 137, true))
        assertFalse(record.confirmsCleanup(record.id, 130, false))
        assertFalse(record.copy(phase = RuntimeExecutionPhase.CANCELLED).confirmsCleanup(record.id, 130, true))
        assertTrue(record.copy(phase = RuntimeExecutionPhase.CANCELLED, exitCode = 143)
            .confirmsCleanup(record.id, 143, true))
    }
}
