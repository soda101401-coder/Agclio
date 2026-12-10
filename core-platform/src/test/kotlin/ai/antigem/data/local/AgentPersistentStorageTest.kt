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
}
