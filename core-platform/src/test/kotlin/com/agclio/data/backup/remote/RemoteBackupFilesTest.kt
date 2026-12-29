package com.agclio.data.backup.remote

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class RemoteBackupFilesTest {
    @Test fun namesAreBasenamesNotPaths() {
        for (bad in listOf("../outside.zip", "/absolute.zip", "folder\\name.zip", ".", "..", "", "a\u0000b")) {
            assertFalse(RemoteBackupFiles.isBasename(bad))
        }
        for (good in listOf("草稿.zip", "backup..zip", " backup.zip ", "AGCLBK.AgClBk")) {
            assertEquals(good, RemoteBackupFiles.requireBasename(good))
        }
        assertTrue(RemoteBackupFiles.expectsEncryption("test.zip.AGCLBK"))
        assertFalse(RemoteBackupFiles.expectsEncryption("test.zip"))
    }

    @Test fun publishDoesNotFollowSymlinksOverwriteOrExposePartialOutput() {
        val root = Files.createTempDirectory("backup-test").toFile()
        try {
            val out = File(root, "out").apply { mkdirs() }
            val existing = File(out, "notes.zip").apply { writeText("original") }
            val outside = File(root, "outside").apply { writeText("outside") }
            Files.createSymbolicLink(File(out, "linked.zip").toPath(), outside.toPath())
            val linked = RemoteBackupFiles.restoreTarget(out, "linked.zip.AGCLBK")
            assertNotEquals("linked.zip", linked.name)
            val target = RemoteBackupFiles.restoreTarget(out, "notes.zip.AGCLBK")
            assertEquals("notes (1).zip", target.name)
            assertFails { RemoteBackupFiles.publishNewFile(existing) { it.writeText("new") } }
            assertEquals("original", existing.readText())
            assertFails { RemoteBackupFiles.publishNewFile(target) { it.writeText("partial"); throw IOException("interrupted") } }
            assertFalse(target.exists())
            RemoteBackupFiles.publishNewFile(target) { it.writeText("restored") }
            assertEquals("restored", target.readText())
            assertEquals("outside", outside.readText())
            assertTrue(out.listFiles().orEmpty().none { it.name.endsWith(".part") })
        } finally { root.deleteRecursively() }
    }

    private fun assertFails(block: () -> Unit) {
        assertTrue(runCatching(block).isFailure)
    }
}
