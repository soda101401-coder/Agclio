package ai.antigem.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeServiceRecoveryTest {
    @Test fun nativeInventoryIncludesUnprojectedOwnersAndExcludesRetiredOwners() {
        val agent = RuntimeExecutionAgent.CODEX
        val rows = listOf(
            NativeServiceEntry(agent, NativeServicePhase.LIVE, runtimeId = "app:linux:ubuntu"),
            NativeServiceEntry(agent, NativeServicePhase.REAPED, runtimeId = "app:termux"),
            NativeServiceEntry(agent, NativeServicePhase.FAILED, runtimeId = "app:linux:debian"),
            NativeServiceEntry(agent, NativeServicePhase.UNKNOWN, runtimeId = "app:linux:fedora")
        )
        assertEquals(setOf("app:linux:ubuntu", "app:linux:fedora"),
            NativeServiceInventoryReader.recoveryRuntimeIds(rows, agent, setOf("app:termux")))
    }

    @Test fun unavailableInventoryRetainsOnlyPreviousTargets() {
        val agent = RuntimeExecutionAgent.OPENCODE
        val previous = setOf("app:termux")
        assertEquals(previous, NativeServiceInventoryReader.recoveryRuntimeIds(
            listOf(NativeServiceEntry(agent, NativeServicePhase.UNKNOWN)), agent, previous))
        assertEquals(emptySet<String>(), NativeServiceInventoryReader.recoveryRuntimeIds(
            listOf(NativeServiceEntry(agent, NativeServicePhase.UNBOUND)), agent, previous))
    }
}
