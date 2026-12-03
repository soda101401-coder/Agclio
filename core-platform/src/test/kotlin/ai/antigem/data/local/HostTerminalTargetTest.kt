package ai.antigem.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostTerminalTargetTest {
    @Test fun nativeAndGuestTargetsHaveDistinctIdentity() {
        val native: HostTerminalTarget = HostTerminalTarget.Android
        val guest: HostTerminalTarget = HostTerminalTarget.Linux(LinuxTerminalRuntime.UBUNTU)
        assertTrue(native != guest)
        assertEquals(guest, HostTerminalTarget.Linux(LinuxTerminalRuntime.UBUNTU))
        val kernel = HostTerminalTarget.Linux(LinuxTerminalRuntime.UBUNTU, policy = LinuxExecPolicy.KERNEL_EXEC)
        assertTrue(guest != kernel)
        assertEquals(LinuxTerminalRuntime.UBUNTU, kernel.distro)
    }
}
