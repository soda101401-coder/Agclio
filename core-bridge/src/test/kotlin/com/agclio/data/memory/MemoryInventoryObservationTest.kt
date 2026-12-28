package com.agclio.data.memory

import android.os.FileObserver
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class MemoryInventoryObservationTest {
    @Test fun watchesOnlyExactNamespaceAndNewProjectDirectories() {
        val home = Files.createTempDirectory("memory-inventory").toFile().canonicalFile
        try {
            val default = File(home, ".antigem/memory").apply { mkdirs() }
            val dot = File(home, ".antigem/memory-dot").apply { mkdirs() }
            val paths = MemoryWatchPaths(home, "dot")
            assertTrue(dot in paths.directories())
            assertFalse(default in paths.directories())
            val project = File(dot, "projects/work-1").apply { mkdirs() }
            assertTrue(project in paths.directories())
            assertFalse(paths.isMutation(dot.parentFile!!, FileObserver.CREATE, "memory"))
            assertTrue(paths.isMutation(dot.parentFile!!, FileObserver.CREATE, "memory-dot"))
            assertTrue(paths.isMutation(project.parentFile!!, FileObserver.MOVED_TO, "work-2"))
            assertTrue(paths.isMutation(project, FileObserver.MOVE_SELF, null))
        } finally { home.deleteRecursively() }
    }

    @Test fun completedWritesAndAtomicRenamesInvalidateButCreationDoesNot() {
        val home = Files.createTempDirectory("memory-inventory").toFile().canonicalFile
        try {
            val root = File(home, ".antigem/memory")
            val global = File(root, "global")
            val receipts = File(home, ".antigem_bridge/memory")
            val paths = MemoryWatchPaths(home, "default")
            assertFalse(paths.isMutation(global, FileObserver.CREATE, "note.md"))
            assertTrue(paths.isMutation(global, FileObserver.CLOSE_WRITE, "note.md"))
            assertTrue(paths.isMutation(root, FileObserver.MOVED_TO, "direct-note.md"))
            assertTrue(paths.isMutation(global, FileObserver.DELETE, "note.md"))
            assertFalse(paths.isMutation(global, FileObserver.CLOSE_WRITE, ".tmp"))
            assertFalse(paths.isMutation(receipts, FileObserver.CLOSE_WRITE, "temporary"))
            assertTrue(paths.isMutation(receipts, FileObserver.MOVED_TO, "state.json"))
        } finally { home.deleteRecursively() }
    }
}
