package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeHostContractTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun claimCannotBeReplayedWithinGeneration() {
        val claims = RuntimeHostRequests()
        repeat(1024) { assertTrue(claims.claim("request-$it")) }
        repeat(1024) { assertFalse(claims.claim("request-$it")) }
        assertTrue(claims.contains("request-0"))
        assertTrue(claims.claim("next"))
    }

    @Test fun boundedOutputTailDoesNotAccumulateTranscript() {
        val tail = RuntimeHostTail(8)
        tail.append("0123456789")
        assertEquals("23456789", tail.toString())
        tail.append("abc")
        assertEquals("56789abc", tail.toString())
    }

    @Test fun outputTailPreservesSplitUtf8AndDoesNotSplitSurrogates() {
        val tail = RuntimeHostTail(4)
        val encoded = "命令😀完成".toByteArray(Charsets.UTF_8)
        for (byte in encoded) tail.append(byteArrayOf(byte), 1)
        tail.finish()
        assertEquals("😀完成", tail.toString())
        tail.append("!")
        assertEquals("完成!", tail.toString())
    }

    @Test fun incompleteUtf8IsNotRenderedUntilStreamEnds() {
        val tail = RuntimeHostTail()
        val bytes = "中".toByteArray(Charsets.UTF_8)
        tail.append(bytes, 1)
        assertEquals("", tail.toString())
        tail.finish()
        assertEquals("\uFFFD", tail.toString())
        tail.finish()
        assertEquals("\uFFFD", tail.toString())
    }

    @Test fun activePhasesKeepServiceOwnership() {
        assertEquals(setOf(RuntimeHostPhase.STARTING, RuntimeHostPhase.RUNNING, RuntimeHostPhase.STOPPING),
            RuntimeHostPhase.entries.filter { it.active }.toSet())
    }

    @Test fun sharedLifetimeRefusesMaintenanceUntilLastRelease() {
        val dir = temporary.newFolder("env")
        val first = LinuxEnvironmentLease.useDirectory(dir)
        val second = LinuxEnvironmentLease.useDirectory(dir)
        try {
            assertTrue(runCatching { LinuxEnvironmentLease.maintenanceDirectory(dir).close() }.isFailure)
            first.close()
            assertTrue(runCatching { LinuxEnvironmentLease.maintenanceDirectory(dir).close() }.isFailure)
        } finally { first.close(); second.close() }
        LinuxEnvironmentLease.maintenanceDirectory(dir).use {
            assertTrue(runCatching { LinuxEnvironmentLease.useDirectory(dir).close() }.isFailure)
        }
        LinuxEnvironmentLease.useDirectory(dir).close()
    }

    @Test fun uncertainTicketBlocksMaintenanceButAllowsNormalExecution() {
        val dir = temporary.newFolder("env")
        val use = LinuxEnvironmentLease.useDirectory(dir)
        use.arm("stdio", "a".repeat(32), "burrow")
        use.close()
        assertTrue(runCatching { LinuxEnvironmentLease.maintenanceDirectory(dir).close() }.isFailure)
        val next = LinuxEnvironmentLease.useDirectory(dir)
        try {
            next.arm("stdio", "b".repeat(32), "burrow")
        } finally {
            next.complete(true)
        }
        assertTrue(runCatching { LinuxEnvironmentLease.maintenanceDirectory(dir).close() }.isFailure)
    }

    @Test fun confirmedCompletionRemovesOnlyOwnTicket() {
        val dir = temporary.newFolder("env")
        val first = LinuxEnvironmentLease.useDirectory(dir)
        val second = LinuxEnvironmentLease.useDirectory(dir)
        first.arm("stdio", "a".repeat(32), "burrow")
        second.arm("pty", "b".repeat(32), "crest")
        first.complete(true)
        assertTrue(runCatching { LinuxEnvironmentLease.maintenanceDirectory(dir).close() }.isFailure)
        second.complete(true)
        LinuxEnvironmentLease.maintenanceDirectory(dir).close()
    }
}
