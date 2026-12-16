package ai.antigem.data.local

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinuxEnvironmentAdmissionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun switchRequestsOnlyTargetTransportsAndStillRequiresCleanup() {
        val target = temporary.newFolder("ubuntu")
        val other = temporary.newFolder("debian")
        val closing = mutableListOf<String>()
        LinuxEnvironmentLease.useDirectory(other).use { keep ->
            keep.onExecutorSwitch { closing += "other" }
            LinuxEnvironmentLease.useDirectory(target).use { gone ->
                gone.onExecutorSwitch { closing += "gone" }
            }
            LinuxEnvironmentLease.useDirectory(target).use { live ->
                live.arm("stdio", "9".repeat(32), "proot")
                live.onExecutorSwitch { closing += "live" }
                LinuxEnvironmentLease.beginExecutorSwitchDirectory(target).use {
                    assertEquals(listOf("live"), closing)
                    assertThrows(LinuxEnvironmentBusyException::class.java) {
                        LinuxEnvironmentLease.maintenanceDirectory(target).close()
                    }
                    assertTrue(File(target, live.ticket).exists())
                    live.complete(true)
                    LinuxEnvironmentLease.maintenanceDirectory(target).close()
                }
            }
            assertEquals("IN_USE", LinuxEnvironmentLease.admissionDirectory(other).state)
        }
    }

    @Test fun transportFinishingSetupDuringSwitchIsNotMissed() {
        val dir = temporary.newFolder("ubuntu")
        val pending = LinuxEnvironmentLease.useDirectory(dir)
        var stopped = 0
        LinuxEnvironmentLease.beginExecutorSwitchDirectory(dir).use {
            pending.onExecutorSwitch { stopped++; pending.close() }
            assertEquals(1, stopped)
            LinuxEnvironmentLease.maintenanceDirectory(dir).close()
        }
        LinuxEnvironmentLease.beginExecutorSwitchDirectory(dir).close()
        assertEquals(1, stopped)
    }

    @Test fun executorSwitchDrainsOnlyTargetEnvironment() {
        val ubuntu = temporary.newFolder("ubuntu")
        val debian = temporary.newFolder("debian")
        val active = LinuxEnvironmentLease.useDirectory(ubuntu)
        LinuxEnvironmentLease.beginExecutorSwitchDirectory(ubuntu).use {
            assertTrue(runCatching { LinuxEnvironmentLease.useDirectory(ubuntu) }
                .exceptionOrNull() is LinuxEnvironmentBusyException)
            LinuxEnvironmentLease.useDirectory(debian).use {
                assertEquals("IN_USE", LinuxEnvironmentLease.admissionDirectory(debian).state)
                active.close()
                LinuxEnvironmentLease.maintenanceDirectory(ubuntu).use {
                    assertEquals("MAINTENANCE", LinuxEnvironmentLease.admissionDirectory(ubuntu).state)
                }
            }
        }
        LinuxEnvironmentLease.useDirectory(ubuntu).use {
            assertEquals("IN_USE", LinuxEnvironmentLease.admissionDirectory(ubuntu).state)
        }
    }

    @Test fun confirmedSwitchRecoversOldBurrowTicketsBeforeConvertingUnderSameLease() {
        val root = temporary.newFolder("no_backup")
        val dir = File(root, "linux-environment-leases-v1/ubuntu").apply { mkdirs() }
        val stale = LinuxEnvironmentLease.useDirectory(dir)
        stale.use { it.arm("stdio", "b".repeat(32), "burrow") }
        val clean = LinuxEnvironmentLease.useDirectory(dir)
        clean.use { it.arm("pty", "c".repeat(32), "burrow") }
        val events = mutableListOf<String>()
        LinuxEnvironmentLease.withSwitchMaintenanceDirectory(dir, { id, stdio ->
            !stdio && id == "c".repeat(32)
        }, { id, stdio ->
            assertEquals("b".repeat(32), id)
            assertTrue(stdio)
            assertEquals("MAINTENANCE", LinuxEnvironmentLease.admissionDirectory(dir).state)
            events += "retire"
            true
        }) {
            assertEquals("MAINTENANCE", LinuxEnvironmentLease.admissionDirectory(dir).state)
            assertTrue(LinuxEnvironmentLease.admissionDirectory(dir).tickets.isEmpty())
            events += "convert"
        }
        assertEquals(listOf("retire", "convert"), events)
        val history = File(root, "linux-environment-lease-history-v1/ubuntu")
        assertEquals(stale.ticket, history.walkTopDown().single { it.isFile }.name)
        assertEquals("IDLE", LinuxEnvironmentLease.admissionDirectory(dir).state)
    }

    @Test fun switchRefusesUnconfirmedOrMalformedRecordsAndNeverRetiresLiveTickets() {
        val dir = temporary.newFolder("ubuntu")
        val live = LinuxEnvironmentLease.useDirectory(dir)
        live.arm("pty", "d".repeat(32), "burrow")
        fun attempt(retire: ((String, Boolean) -> Boolean)?): Unit =
            LinuxEnvironmentLease.withSwitchMaintenanceDirectory(dir, { _, _ -> false }, retire) {
                error("Conversion must not run")
            }
        live.use {
            assertThrows(LinuxEnvironmentBusyException::class.java) { attempt { _, _ -> error("active") } }
        }
        assertThrows(LinuxEnvironmentUnconfirmedException::class.java) { attempt(null) }
        assertThrows(LinuxEnvironmentUnconfirmedException::class.java) { attempt { _, _ -> false } }
        val file = File(dir, live.ticket)
        assertTrue(file.exists())
        file.writeText("malformed")
        assertThrows(LinuxEnvironmentUnconfirmedException::class.java) { attempt { _, _ -> error("invalid") } }
        assertEquals("malformed", file.readText())
        assertEquals("UNCONFIRMED", LinuxEnvironmentLease.admissionDirectory(dir).state)
    }

    @Test fun largeBacklogOfConfirmedTicketsDoesNotBlockMaintenance() {
        val dir = temporary.newFolder("lease")
        val recoverable = (1..70).associate { number ->
            val lease = LinuxEnvironmentLease.useDirectory(dir)
            val id = "%032x".format(number)
            lease.use { it.arm("stdio", id, "proot") }
            id to lease.ticket
        }
        val inspected = mutableSetOf<String>()

        LinuxEnvironmentLease.withRecoveredMaintenanceDirectory(dir, { id, stdio ->
            assertTrue(stdio)
            inspected.add(id)
            id in recoverable
        }) {
            assertEquals("MAINTENANCE", LinuxEnvironmentLease.admissionDirectory(dir).state)
            assertTrue(recoverable.values.none { File(dir, it).exists() })
            assertTrue(runCatching { LinuxEnvironmentLease.useDirectory(dir).close() }.isFailure)
        }

        assertEquals(recoverable.keys, inspected)
        assertEquals("IDLE", LinuxEnvironmentLease.admissionDirectory(dir).state)
    }

    @Test fun recoveryPreservesUnconfirmedTicketsAndRefusesMaintenance() {
        val dir = temporary.newFolder("lease")
        val confirmed = LinuxEnvironmentLease.useDirectory(dir)
        val uncertain = LinuxEnvironmentLease.useDirectory(dir)
        confirmed.use { it.arm("pty", "1".repeat(32), "proot") }
        uncertain.use { it.arm("stdio", "2".repeat(32), "proot") }
        val invalid = File(dir, "unexpected-record").apply { writeText("unrecognized") }

        val failure = runCatching {
            LinuxEnvironmentLease.withRecoveredMaintenanceDirectory(dir, { id, stdio ->
                id == "1".repeat(32) && !stdio
            }) { error("Maintenance cannot begin") }
        }.exceptionOrNull()

        assertTrue(failure is LinuxEnvironmentUnconfirmedException)
        assertFalse(File(dir, confirmed.ticket).exists())
        assertTrue(invalid.exists())
        assertEquals(setOf(uncertain.ticket, invalid.name), LinuxEnvironmentLease.admissionDirectory(dir).tickets.toSet())
    }

    @Test fun explicitRecoveryArchivesHistoricalTicketsButNotActiveExecutions() {
        val root = temporary.newFolder("no_backup")
        val dir = File(root, "linux-environment-leases-v1/ubuntu").apply { mkdirs() }
        val lease = LinuxEnvironmentLease.useDirectory(dir)
        lease.arm("stdio", "8".repeat(32), "proot")
        val archive: (File) -> Unit = { LinuxEnvironmentLease.archiveHistoricalTicket(dir, it) }
        try {
            assertTrue(runCatching {
                LinuxEnvironmentLease.withRecoveredMaintenanceDirectory(dir, { _, _ -> false }, archive) {}
            }.exceptionOrNull() is LinuxEnvironmentBusyException)
        } finally { lease.close() }
        val evidence = File(dir, lease.ticket).readText()
        LinuxEnvironmentLease.withRecoveredMaintenanceDirectory(dir, { _, _ -> false }, archive) {
            assertEquals("MAINTENANCE", LinuxEnvironmentLease.admissionDirectory(dir).state)
        }
        assertEquals("IDLE", LinuxEnvironmentLease.admissionDirectory(dir).state)
        val history = File(root, "linux-environment-lease-history-v1/ubuntu")
        assertEquals(evidence, history.walkTopDown().single { it.name == lease.ticket }.readText())
    }

    @Test fun activeExecutionIsReportedBeforeAttemptingTicketRecovery() {
        val dir = temporary.newFolder("lease")
        LinuxEnvironmentLease.useDirectory(dir).use { lease ->
            lease.arm("pty", "1".repeat(32), "proot")
            val failure = runCatching {
                LinuxEnvironmentLease.withRecoveredMaintenanceDirectory(dir, { _, _ ->
                    error("Cannot inspect tickets while execution is active")
                }) { error("Cannot start maintenance while execution is active") }
            }.exceptionOrNull()
            assertTrue(failure is LinuxEnvironmentBusyException)
        }
    }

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

    @Test fun allIndependentExecutorsCanPublishAndRecoverStdioAndPtyTickets() {
        val dir = temporary.newFolder("executors")
        val expected = mutableMapOf<String, Boolean>()
        val ticketFiles = mutableListOf<File>()
        for (executor in LinuxExecutor.entries) {
            for (transport in listOf("stdio", "pty")) {
                val id = "%032x".format(expected.size + 1)
                LinuxEnvironmentLease.useDirectory(dir).use { lease ->
                    lease.arm(transport, id, executor.id)
                    val ticket = File(dir, lease.ticket)
                    assertEquals(listOf(transport, id, executor.id), ticket.readLines())
                    ticketFiles += ticket
                    expected[id] = transport == "stdio"
                }
            }
        }

        val inspected = mutableMapOf<String, Boolean>()
        assertThrows(LinuxEnvironmentUnconfirmedException::class.java) {
            LinuxEnvironmentLease.withRecoveredMaintenanceDirectory(dir, { id, stdio ->
                inspected[id] = stdio
                false
            }) { error("Cleanup was not confirmed") }
        }
        assertEquals(expected, inspected)
        assertTrue(ticketFiles.all { it.isFile })

        LinuxEnvironmentLease.withRecoveredMaintenanceDirectory(dir, { id, stdio ->
            expected[id] == stdio
        }) {
            assertEquals("MAINTENANCE", LinuxEnvironmentLease.admissionDirectory(dir).state)
        }
        assertTrue(ticketFiles.none { it.exists() })
        assertEquals("IDLE", LinuxEnvironmentLease.admissionDirectory(dir).state)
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
