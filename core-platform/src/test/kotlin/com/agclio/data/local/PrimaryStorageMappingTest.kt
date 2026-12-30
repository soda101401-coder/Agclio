package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PrimaryStorageMappingTest {
    @Test fun deniedAndroidGrantDoesNotEvenResolvePrimaryRoot() {
        assertNull(RuntimePrimaryStorage.mappingIfGranted(false) {
            error("No storage root should be inspected without permission")
        })
    }

    @Test fun mapsPrimaryRootAndSiblingDirectoriesWithoutWorkspaceSelection() {
        val temp = Files.createTempDirectory("storage-mapping").toFile()
        try {
            val root = File(temp, "public").also { assertTrue(it.mkdir()) }.canonicalFile
            val project = File(root, "work").also { assertTrue(it.mkdir()) }
            val media = File(root, "media").also { assertTrue(it.mkdir()) }
            val mapping = PrimaryStorageMapping(root)
            assertEquals("${root.path}:/mnt/android/sdcard", mapping.binding)
            assertEquals("/mnt/android/sdcard", mapping.guestPath(root.path))
            assertEquals("/mnt/android/sdcard/work", mapping.guestPath(project.path))
            assertEquals(media, mapping.hostPath("/mnt/android/sdcard/media"))
            assertNull(mapping.guestPath(temp.path))
            assertNull(mapping.hostPath("/mnt/android/sdcard/../private"))
            assertNull(mapping.hostPath("/mnt/android/sdcard2/media"))
            Files.createSymbolicLink(File(root, "escape").toPath(), temp.toPath())
            assertNull(mapping.hostPath("/mnt/android/sdcard/escape"))
            Files.delete(File(root, "escape").toPath())
        } finally {
            Files.deleteIfExists(File(temp, "public/escape").toPath())
            temp.deleteRecursively()
        }
    }
}
