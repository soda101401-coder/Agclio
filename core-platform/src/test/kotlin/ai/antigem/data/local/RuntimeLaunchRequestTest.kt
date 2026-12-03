package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class RuntimeLaunchRequestTest {
    @Test fun guestPathLookupPreservesLiteralArguments() {
        val command = listOf("node", "-e", "one two\n'*'")
        assertEquals(listOf("/bin/sh", "-c", "exec \"${'$'}@\"", "sh") + command,
            LinuxEnvironmentManager.guestArgv(command))
        val absolute = listOf("/usr/bin/node", "--version")
        assertEquals(absolute, LinuxEnvironmentManager.guestArgv(absolute))
    }

    @Test fun requestRejectsInvalidEnvironmentAndDirectory() {
        assertTrue(runCatching { RuntimeLaunchRequest(listOf("sh"), environment = mapOf("A=B" to "x")) }.isFailure)
        assertTrue(runCatching { RuntimeLaunchRequest(listOf("sh"), "relative") }.isFailure)
        assertEquals("first\nsecond", RuntimeLaunchRequest(listOf("sh"), "/workspace",
            mapOf("TOKEN" to "first\nsecond")).environment["TOKEN"])
        assertEquals(RuntimeLibc.MUSL, LinuxTerminalRuntime.ALPINE.libc)
        assertEquals(RuntimeLibc.GLIBC, LinuxTerminalRuntime.DEBIAN.libc)
    }
}
