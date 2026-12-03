package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class LinuxTerminalRuntimeTest {
    @Test fun officialArm64SourcesArePinnedAndDistinct() {
        val runtimes = LinuxTerminalRuntime.entries
        assertEquals(5, runtimes.size)
        assertEquals(runtimes.size, runtimes.map { it.container }.toSet().size)
        runtimes.forEach { runtime ->
            assertTrue(runtime.image.matches(Regex("(ubuntu|debian|alpine|fedora|rockylinux):[a-z0-9.-]+@sha256:[0-9a-f]{64}")))
            val command = runtime.launchCommand()
            assertTrue(command.contains("/containers/${runtime.container}/rootfs"))
            assertFalse(command.contains("install --name"))
            assertFalse(command.contains("pkg install"))
            assertTrue(command.contains("login --isolated"))
            assertFalse(command.contains("apt install"))
            assertFalse(command.contains(" reset "))
            assertFalse(command.contains(" remove "))
        }
    }
}
