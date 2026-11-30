package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinuxEnvironmentAdmissionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun localActiveTicketIsNotMistakenForUnconfirmedPriorExecution() {
        val dir = temporary.newFolder("lease")
        val lease = LinuxEnvironmentLease.useDirectory(dir)
        try {
            lease.arm("stdio", "1".repeat(32), "proot")
            val active = LinuxEnvironmentLease.admissionDirectory(dir)
            assertEquals("IN_USE", active.state)
            assertTrue(active.tickets.isEmpty())
        } finally {
            lease.complete(false)
        }
        val remaining = LinuxEnvironmentLease.admissionDirectory(dir)
        assertEquals("UNCONFIRMED", remaining.state)
        assertEquals(1, remaining.tickets.size)
        assertTrue(runCatching { LinuxEnvironmentLease.useDirectory(dir).close() }.isFailure)
        assertTrue(runCatching { LinuxEnvironmentLease.maintenanceDirectory(dir).close() }.isFailure)
    }

    @Test fun concurrentLocalOwnersRetainIndependentTickets() {
        val dir = temporary.newFolder("lease")
        val first = LinuxEnvironmentLease.useDirectory(dir)
        val second = LinuxEnvironmentLease.useDirectory(dir)
        try {
            first.arm("stdio", "3".repeat(32), "proot")
            second.arm("pty", "4".repeat(32), "proot")
            assertEquals("IN_USE", LinuxEnvironmentLease.admissionDirectory(dir).state)
            assertTrue(LinuxEnvironmentLease.admissionDirectory(dir).tickets.isEmpty())
            assertTrue(runCatching { LinuxEnvironmentLease.maintenanceDirectory(dir).close() }.isFailure)
            first.complete(true)
            assertEquals("IN_USE", LinuxEnvironmentLease.admissionDirectory(dir).state)
        } finally {
            first.close()
            second.complete(true)
        }
        assertEquals("IDLE", LinuxEnvironmentLease.admissionDirectory(dir).state)
    }

    @Test fun interruptedUnpublishedTicketDoesNotPoisonEnvironment() {
        val dir = temporary.newFolder("lease")
        val stage = java.io.File(dir, ".pending-execution-" + java.util.UUID.randomUUID())
        stage.writeText("incomplete")
        assertEquals("IDLE", LinuxEnvironmentLease.admissionDirectory(dir).state)
        LinuxEnvironmentLease.maintenanceDirectory(dir).use {
            assertFalse(stage.exists())
        }
        val unknown = java.io.File(dir, ".pending-execution-not-a-ticket")
        unknown.writeText("unknown")
        assertEquals("UNCONFIRMED", LinuxEnvironmentLease.admissionDirectory(dir).state)
    }

    @Test fun confirmedCleanupAllowsNewOwnerAndMaintenance() {
        val dir = temporary.newFolder("lease")
        val lease = LinuxEnvironmentLease.useDirectory(dir)
        try {
            lease.arm("pty", "2".repeat(32), "proot")
        } finally { lease.complete(true) }
        assertEquals("IDLE", LinuxEnvironmentLease.admissionDirectory(dir).state)
        LinuxEnvironmentLease.maintenanceDirectory(dir).use {
            assertEquals("MAINTENANCE", LinuxEnvironmentLease.admissionDirectory(dir).state)
        }
        assertEquals("IDLE", LinuxEnvironmentLease.admissionDirectory(dir).state)
    }
}
