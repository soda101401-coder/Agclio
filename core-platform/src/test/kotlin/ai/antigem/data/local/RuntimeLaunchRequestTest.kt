package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class RuntimeLaunchRequestTest {
    @Test fun guestPathLookupPreservesLiteralArguments() {
        val command = listOf("node", "-e", "one two\n'*'")
        assertEquals(listOf("/bin/sh", "-c", "exec \"${'$'}@\"", "sh") + command,
            LinuxEnvironmentManager.guestArgv(command))
    }

    @Test fun crestBootstrapsShellBeforeAbsoluteExecutableScripts() {
        val shell = listOf("/bin/sh", "-c", ":")
        assertEquals(shell, LinuxEnvironmentManager.guestArgv(shell))
        for (executable in listOf(
            "/opt/agclio/kernel-tools/node/v26.15.0/bin/npm",
            "/root/.agclio/acp/example/node_modules/.bin/agent",
            "/root/.local/bin/dsh",
        )) {
            val command = listOf(executable, "--prefix", "space and '\$literal", "")
            assertEquals(listOf("/bin/sh", "-c", "exec \"${'$'}@\"", "sh") + command,
                LinuxEnvironmentManager.guestArgv(command))
        }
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
