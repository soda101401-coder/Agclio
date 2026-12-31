package com.agclio.data.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativePackageCacheTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun onlyNewVerifiedArchivesAreReleasedAndCanBeRestored() {
        val guest = temp.newFolder("guest")
        val store = temp.newFolder("store")
        File(guest, "old.deb").writeText("old package")
        val operation = NativePackageCache.begin(guest, store, "apt")
        File(guest, "new.deb").writeText("new package")
        File(store, "new.deb").writeText("new package")
        File(store, "old.deb").writeText("old package")
        File(guest, "wrong.deb").writeText("good")
        File(store, "wrong.deb").writeText("bad!")
        File(guest, "missing.deb").writeText("only guest")
        File(guest, "partial.deb").createNewFile()
        File(guest, "lock").writeText("lock")
        Files.createSymbolicLink(File(guest, "alias.deb").toPath(), File(store, "new.deb").toPath())

        operation.releaseDuplicates()
        assertFalse(File(guest, "new.deb").exists())
        assertEquals("new package", File(store, "new.deb").readText())
        assertTrue(File(guest, "old.deb").exists())
        assertTrue(File(guest, "wrong.deb").exists())
        assertTrue(File(guest, "missing.deb").exists())
        assertTrue(File(guest, "partial.deb").exists())
        assertTrue(File(guest, "lock").exists())
        assertTrue(Files.isSymbolicLink(File(guest, "alias.deb").toPath()))

        val offline = NativePackageCache.begin(guest, store, "apt")
        Files.copy(File(store, "new.deb").toPath(), File(guest, "new.deb").toPath())
        assertEquals("new package", File(guest, "new.deb").readText())
        offline.releaseDuplicates()
        assertFalse(File(guest, "new.deb").exists())
    }

    @Test fun apkIndexesAndRpmMetadataRemainLocal() {
        for ((family, entries) in listOf(
            "apk" to listOf("tool.apk", "APKINDEX.test.tar.gz"),
            "dnf4" to listOf("repo/packages/tool.rpm", "repo/repodata/index.xml"),
            "dnf5" to listOf("repo/packages/tool.rpm", "repo/repodata/index.xml"),
        )) {
            val guest = temp.newFolder("$family-guest")
            val store = temp.newFolder("$family-store")
            val operation = NativePackageCache.begin(guest, store, family)
            for (entry in entries) {
                for (directory in listOf(guest, store)) {
                    File(directory, entry).apply { parentFile!!.mkdirs(); writeText(entry) }
                }
            }
            operation.releaseDuplicates()
            assertFalse(File(guest, entries.first()).exists())
            assertTrue(File(guest, entries.last()).exists())
        }
    }

    @Test fun redirectedStoreArchiveDoesNotAuthorizeDeletion() {
        val guest = temp.newFolder("guest")
        val store = temp.newFolder("store")
        val outside = temp.newFile("outside.deb").apply { writeText("package") }
        val operation = NativePackageCache.begin(guest, store, "apt")
        File(guest, "same.deb").writeText("package")
        Files.createSymbolicLink(File(store, "same.deb").toPath(), outside.toPath())
        operation.releaseDuplicates()
        assertTrue(File(guest, "same.deb").exists())
        assertTrue(outside.exists())
    }
}
