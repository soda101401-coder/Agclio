package ai.antigem.data.agent.paseo

import ai.antigem.data.local.LinuxTerminalRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PaseoGuestPortTest {
    @Test fun eachGuestHasAStableDistinctDefault() {
        val ports = LinuxTerminalRuntime.entries.map(::paseoGuestPort)
        assertEquals(ports.size, ports.distinct().size)
        assertFalse(6799 in ports)
        assertEquals(6800, paseoGuestPort(LinuxTerminalRuntime.UBUNTU))
    }
}
