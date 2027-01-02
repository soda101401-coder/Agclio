package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test

class LinuxTerminalRuntimeTest {
    @Test fun officialArm64SourcesArePinnedAndDistinct() {
        val runtimes = LinuxTerminalRuntime.entries
        assertEquals(5, runtimes.size)
        assertEquals(runtimes.size, runtimes.map { it.container }.toSet().size)
        runtimes.forEach { runtime ->
            assertTrue(runtime.image.matches(Regex("(ubuntu|debian|alpine|fedora|rockylinux):[a-z0-9.-]+@sha256:[0-9a-f]{64}")))
            val result = runCatching {
                runtime.launchCommand(LinuxExecutor.CREST, "/native/libcrest_chroot.so")
            }
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()!!.message!!.contains("retired"))
        }
    }
}
