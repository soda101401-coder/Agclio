package ai.antigem.data.local

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class TerminalRecordPolicyTest {
    private val id = "a".repeat(32)
    private fun state(phase: RuntimeExecutionPhase, sessionId: String = id) =
        PersistedRuntimeExecution(sessionId, phase, 1, null)

    @Test fun unknownOrActiveRecordsAreNeverPruned() {
        assertFalse(RustTerminalRuntime.canPrune(null, id))
        for (phase in listOf(RuntimeExecutionPhase.LAUNCHING, RuntimeExecutionPhase.RUNNING,
            RuntimeExecutionPhase.STOPPING)) {
            assertFalse(RustTerminalRuntime.canPrune(state(phase), id))
        }
        assertFalse(RustTerminalRuntime.canPrune(state(RuntimeExecutionPhase.EXITED, "b".repeat(32)), id))
        assertTrue(RustTerminalRuntime.canPrune(state(RuntimeExecutionPhase.LOST), id))
        assertTrue(RustTerminalRuntime.canPrune(state(RuntimeExecutionPhase.EXITED), id))
    }

    @Test fun recordsCannotBeDiscoveredThroughSymbolicLinks() {
        val base = Files.createTempDirectory("agclio-records").toFile()
        try {
            val actual = base.resolve("actual").apply { mkdir() }
            actual.resolve("status.json").writeText("{}")
            val linked = base.resolve(id)
            Files.createSymbolicLink(linked.toPath(), actual.toPath())
            assertFalse(RustTerminalRuntime.validRecord(linked))
            Files.delete(linked.toPath())
            linked.mkdir()
            Files.createSymbolicLink(linked.resolve("status.json").toPath(), actual.resolve("status.json").toPath())
            assertFalse(RustTerminalRuntime.validRecord(linked))
            Files.delete(linked.resolve("status.json").toPath())
            linked.resolve("status.json").writeText("{}")
            assertTrue(RustTerminalRuntime.validRecord(linked))
        } finally { base.deleteRecursively() }
    }
}
