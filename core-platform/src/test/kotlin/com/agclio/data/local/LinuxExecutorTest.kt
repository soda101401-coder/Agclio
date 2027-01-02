package com.agclio.data.local

import org.junit.Test
import org.junit.Assert.assertTrue

class LinuxExecutorTest {
    @Test fun legacyExecutorCannotLaunchEvenWithAFormerBinaryPath() {
        val result = runCatching {
            LinuxTerminalRuntime.UBUNTU.launchCommand(LinuxExecutor.CREST, "/native path/libcrest_chroot.so")
        }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("retired"))
    }

}
