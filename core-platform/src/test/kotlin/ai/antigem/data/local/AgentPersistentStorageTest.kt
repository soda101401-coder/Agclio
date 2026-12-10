package ai.antigem.data.local

import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPersistentStorageTest {

    @Test fun normalizeProfileAcceptsValidAndRejectsTraversal() {
        assertEquals(AgentPersistentStorage.DEFAULT_PROFILE, AgentPersistentStorage.normalizeProfile(null))
        assertEquals(AgentPersistentStorage.DEFAULT_PROFILE, AgentPersistentStorage.normalizeProfile("  "))
        assertEquals("work-1_prod", AgentPersistentStorage.normalizeProfile("Work-1_Prod"))
        assertTrue(runCatching { AgentPersistentStorage.normalizeProfile("../escape") }.isFailure)
        assertTrue(runCatching { AgentPersistentStorage.normalizeProfile("bad/name") }.isFailure)
    }

    @Test fun nonDestructiveMigrationCopiesVerifiesPreservesOriginalsAndNeverOverwritesTarget() {
        val base = Files.createTempDirectory("agclio-persist-mig").toFile().canonicalFile
        try {
            val source = base.resolve("legacy-codex").apply { mkdirs() }
            source.resolve("auth.json").writeText("""{"token":"old-source"}""")
            source.resolve("sessions/2026").apply { mkdirs() }
                .resolve("rollout.jsonl").writeText("""{"id":"sess-1"}""")
            Files.createSymbolicLink(source.resolve("skip-link").toPath(), Paths.get("auth.json"))

            val target = base.resolve("persistent-codex").apply { mkdirs() }
            // Pre-existing newer file in target must NOT be overwritten.
            target.resolve("auth.json").writeText("""{"token":"newer-target"}""")

            val receiptFile = base.resolve("migrations/codex.json")
            val lockFile = base.resolve("locks/codex.lock")

            val receipt = AgentPersistentStorage.migrateTreeNonDestructive(source, target, receiptFile, lockFile)
            assertNotNull(receipt)
            assertTrue(receipt!!.verified)
            assertTrue(receipt.sourcePreserved)
            assertEquals(1, receipt.copiedFiles)
            assertEquals(1, receipt.skippedFiles)

            // Target has migrated rollout and preserved newer auth.json; symlink was skipped.
            assertEquals("""{"token":"newer-target"}""", target.resolve("auth.json").readText())
            assertEquals("""{"id":"sess-1"}""", target.resolve("sessions/2026/rollout.jsonl").readText())
            assertFalse(target.resolve("skip-link").exists())

            // Original source data remains completely intact.
            assertEquals("""{"token":"old-source"}""", source.resolve("auth.json").readText())
            assertEquals("""{"id":"sess-1"}""", source.resolve("sessions/2026/rollout.jsonl").readText())

            // Verified receipt makes subsequent migration calls idempotent no-ops.
            assertTrue(AgentPersistentStorage.isReceiptVerified(receiptFile))
            assertNull(AgentPersistentStorage.migrateTreeNonDestructive(source, target, receiptFile, lockFile))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test fun migrationSkipsSqliteSidecarsWhenTargetDbExistsAndCopiesPairedSidecarsForNewDb() {
        val base = Files.createTempDirectory("agclio-sqlite-mig").toFile().canonicalFile
        try {
            val source = base.resolve("legacy-codex").apply { mkdirs() }
            source.resolve("state_5.sqlite").writeText("old-db")
            source.resolve("state_5.sqlite-wal").writeText("old-wal")
            source.resolve("state_5.sqlite-shm").writeText("old-shm")
            source.resolve("fresh.db").writeText("new-db")
            source.resolve("fresh.db-wal").writeText("new-wal")

            val target = base.resolve("persistent-codex").apply { mkdirs() }
            // Target already has a live state_5.sqlite -> its sidecars must NOT be grafted from legacy source.
            target.resolve("state_5.sqlite").writeText("current-db")

            val receiptFile = base.resolve("migrations/codex-sqlite.json")
            val lockFile = base.resolve("locks/codex-sqlite.lock")

            val receipt = AgentPersistentStorage.migrateTreeNonDestructive(source, target, receiptFile, lockFile)
            assertNotNull(receipt)
            assertTrue(receipt!!.verified)
            assertEquals("current-db", target.resolve("state_5.sqlite").readText())
            assertFalse(target.resolve("state_5.sqlite-wal").exists())
            assertFalse(target.resolve("state_5.sqlite-shm").exists())
            assertEquals("new-db", target.resolve("fresh.db").readText())
            assertEquals("new-wal", target.resolve("fresh.db-wal").readText())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test fun runtimeMigrationDoneMarkerExitsDailyStartupPath() {
        val migrationsDir = Files.createTempDirectory("agclio-mig-done").toFile().canonicalFile
        try {
            val runtimeKey = "linux:agclio-ubuntu-test"
            val profile = "work"
            assertFalse(AgentPersistentStorage.isRuntimeMigrationDone(migrationsDir, runtimeKey, profile))
            AgentPersistentStorage.markRuntimeMigrationDone(migrationsDir, runtimeKey, profile)
            assertTrue(AgentPersistentStorage.isRuntimeMigrationDone(migrationsDir, runtimeKey, profile))
            assertTrue(AgentPersistentStorage.runtimeMigrationDoneFile(migrationsDir, runtimeKey, profile).isFile)
            assertFalse(AgentPersistentStorage.isRuntimeMigrationDone(migrationsDir, runtimeKey, "other"))
        } finally {
            migrationsDir.deleteRecursively()
        }
    }

    @Test fun singleFileMigrationCopiesVerifiesAndNeverOverwritesExistingTarget() {
        val base = Files.createTempDirectory("agclio-single-file-mig").toFile().canonicalFile
        try {
            val source = base.resolve(".gitconfig").apply { writeText("[user]\n\tname = Legacy\n") }
            val target = base.resolve("xdg/config/git/config")
            val receiptFile = base.resolve("migrations/gitconfig.json")
            val lockFile = base.resolve("locks/gitconfig.lock")

            val first = AgentPersistentStorage.migrateFileNonDestructive(source, target, receiptFile, lockFile)
            assertNotNull(first)
            assertTrue(first!!.verified)
            assertEquals(1, first.copiedFiles)
            assertEquals("[user]\n\tname = Legacy\n", target.readText())
            assertEquals("[user]\n\tname = Legacy\n", source.readText())

            // Receipt short-circuits repeated calls and preserves newer target edits.
            target.writeText("[user]\n\tname = Updated\n")
            assertNull(AgentPersistentStorage.migrateFileNonDestructive(source, target, receiptFile, lockFile))
            assertEquals("[user]\n\tname = Updated\n", target.readText())
        } finally {
            base.deleteRecursively()
        }
    }
}
