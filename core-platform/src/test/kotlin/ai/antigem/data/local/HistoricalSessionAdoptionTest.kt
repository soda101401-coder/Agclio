package ai.antigem.data.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoricalSessionAdoptionTest {
    @Test
    fun independentLinuxDistrosCanAdoptEachOthersIdleSessions() {
        assertTrue(AgentPersistentStorage.canAdoptHistoricalSession("app:linux:debian", "app:linux:alpine"))
        assertTrue(AgentPersistentStorage.canAdoptHistoricalSession("app:linux:ubuntu-24.04", "app:linux:debian"))
        assertTrue(AgentPersistentStorage.canAdoptHistoricalSession("app:linux:debian", "app:linux:debian"))
    }

    @Test
    fun unknownRecordedRuntimeCanBeAdoptedByAnyValidTarget() {
        assertTrue(AgentPersistentStorage.canAdoptHistoricalSession(null, "app:linux:debian"))
        assertTrue(AgentPersistentStorage.canAdoptHistoricalSession("", "app:termux"))
        assertFalse(AgentPersistentStorage.canAdoptHistoricalSession("app:linux:debian", null))
        assertFalse(AgentPersistentStorage.canAdoptHistoricalSession("app:linux:debian", ""))
    }

    @Test
    fun neverCrossAdoptBetweenTermuxAndroidNativeOrCloudAndIndependentLinux() {
        assertFalse(AgentPersistentStorage.canAdoptHistoricalSession("app:termux", "app:linux:debian"))
        assertFalse(AgentPersistentStorage.canAdoptHistoricalSession("app:linux:debian", "app:termux"))
        assertFalse(AgentPersistentStorage.canAdoptHistoricalSession("app:android", "app:linux:debian"))
        assertFalse(AgentPersistentStorage.canAdoptHistoricalSession("cloud", "app:linux:debian"))
        assertTrue(AgentPersistentStorage.canAdoptHistoricalSession("app:termux", "app:termux"))
    }
}
