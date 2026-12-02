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
        // Historical unconfirmed tickets must not block normal execution, while
        // destructive maintenance remains mutually excluded.
        val next = LinuxEnvironmentLease.useDirectory(dir)
        try {
            next.arm("stdio", "6".repeat(32), "proot")
            assertTrue(runCatching { LinuxEnvironmentLease.maintenanceDirectory(dir).close() }.isFailure)
        } finally {
            next.complete(true)
        }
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

    @Test fun publicationDoesNotReplaceAnExistingTicketOrAReservedStage() {
        val dir = temporary.newFolder("lease")
        val lease = LinuxEnvironmentLease.useDirectory(dir)
        val target = java.io.File(dir, lease.ticket)
        val stage = java.io.File(dir, ".pending-" + lease.ticket)
        try {
            stage.writeText("other publisher")
            assertTrue(runCatching { lease.arm("stdio", "5".repeat(32), "termux") }.isFailure)
            assertEquals("other publisher", stage.readText())
            assertTrue(stage.delete())
            target.writeText("previous execution")
            assertTrue(runCatching { lease.arm("stdio", "5".repeat(32), "termux") }.isFailure)
            assertEquals("previous execution", target.readText())
            assertFalse(stage.exists())
        } finally {
            lease.close()
        }
        assertEquals(listOf(target.name), LinuxEnvironmentLease.admissionDirectory(dir).tickets)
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
