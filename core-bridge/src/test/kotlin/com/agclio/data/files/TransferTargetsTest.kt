package com.agclio.data.files

import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferTargetsTest {
    @Test fun overwriteCanConsumeAnExistingNameOnlyOnce() {
        val names = TransferTargetNames(setOf("x.txt"), setOf("x.txt", "x (2).txt"), overwriteNames = setOf("x.txt"))
        assertEquals(TransferTargetNames.Target("x.txt", true), names.allocate("x.txt", ConflictPolicy.OVERWRITE))
        assertEquals(TransferTargetNames.Target("x (3).txt", false), names.allocate("x.txt", ConflictPolicy.OVERWRITE))
        assertEquals(TransferTargetNames.Target("x (2).txt", false), names.allocate("x (2).txt", ConflictPolicy.OVERWRITE))
    }

    @Test fun newlyPresentAndSelectedSourcesAreNotReplacementTargets() {
        val names = TransferTargetNames(setOf("x", "y"), setOf("x", "y"), setOf("y"), setOf("y"))
        assertEquals(TransferTargetNames.Target("x (2)", false), names.allocate("x", ConflictPolicy.OVERWRITE))
        assertEquals(TransferTargetNames.Target("y (2)", false), names.allocate("y", ConflictPolicy.OVERWRITE))
    }

    @Test fun partialCopyFailureAndLateCollisionPreserveOldFiles() {
        val dir = Files.createTempDirectory("agclio-file-publish").toFile()
        try {
            val destination = dir.resolve("x")
            destination.writeText("old")
            val failed = runCatching {
                publishPhoneFile(destination, true) { temp ->
                    temp.writeText("partial")
                    throw IOException("copy failed")
                }
            }
            assertTrue(failed.isFailure)
            assertEquals("old", destination.readText())
            assertEquals(listOf("x"), dir.list()!!.toList())

            destination.delete()
            val collision = runCatching {
                publishPhoneFile(destination, false) { temp ->
                    temp.writeText("new")
                    destination.writeText("late")
                }
            }
            assertTrue(collision.isFailure)
            assertEquals("late", destination.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
