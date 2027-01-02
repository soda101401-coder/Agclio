package com.agclio.data.files

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheJanitorAndAttachmentsTest {

    @Test fun saveBlobToDirDeduplicatesIdenticalContentAndEnforcesMaxBytes() {
        val dir = Files.createTempDirectory("agclio-blobs").toFile()
        try {
            val payload = "hello-agclio-attachment".toByteArray(Charsets.UTF_8)
            val first = AttachedFiles.saveBlobToDir(dir, ByteArrayInputStream(payload), "notes.txt")
            val second = AttachedFiles.saveBlobToDir(dir, ByteArrayInputStream(payload), "copy.txt")

            assertEquals(first.absolutePath, second.absolutePath)
            assertEquals(1, dir.listFiles().orEmpty().size)
            assertTrue(AttachedFiles.BLOB_NAME.matches(first.name))
            assertTrue(first.name.endsWith(".txt"))
            assertEquals("hello-agclio-attachment", first.readText())

            val tooLarge = runCatching {
                AttachedFiles.saveBlobToDir(dir, ByteArrayInputStream(ByteArray(32)), "big.bin", maxBytes = 16)
            }
            assertTrue(tooLarge.isFailure)
            // Failed write must not leave stray .part files behind.
            assertEquals(1, dir.listFiles().orEmpty().size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun scanOrphansRespectsReferencesAndGracePeriod() {
        val root = Files.createTempDirectory("agclio-orphans").toFile()
        try {
            val now = System.currentTimeMillis()
            val oldTime = now - AttachedFiles.ORPHAN_GRACE_PERIOD_MS - 60_000L

            val blobs = File(root, AttachedFiles.BLOBS_SUBDIR).apply { mkdirs() }
            val keptBlob = AttachedFiles.saveBlobToDir(blobs, ByteArrayInputStream("keep".toByteArray()), "keep.png")
            val orphanBlob = AttachedFiles.saveBlobToDir(blobs, ByteArrayInputStream("orphan".toByteArray()), "old.png")
            val freshDraftBlob = AttachedFiles.saveBlobToDir(blobs, ByteArrayInputStream("draft".toByteArray()), "draft.png")
            keptBlob.setLastModified(oldTime)
            orphanBlob.setLastModified(oldTime)
            freshDraftBlob.setLastModified(now)

            val legacyId = "att_11111111-2222-3333-4444-555555555555"
            val legacyDir = File(root, legacyId).apply { mkdirs() }
            val legacyFile = File(legacyDir, "old.pdf").apply { writeText("legacy") }
            legacyFile.setLastModified(oldTime)
            legacyDir.setLastModified(oldTime)

            val referenced = setOf(AttachedFiles.BLOB_PREFIX + keptBlob.name)
            val report = AttachedFiles.scanOrphansInDirectory(root, referenced, nowMs = now)

            assertEquals(2, report.fileCount)
            val names = report.targets.map { it.name }.toSet()
            assertTrue(orphanBlob.name in names)
            assertTrue(legacyId in names)
            assertFalse(keptBlob.name in names)
            assertFalse(freshDraftBlob.name in names)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun clearSafeCachePreservesRuntimeTokensAndLinuxScratch() {
        val base = Files.createTempDirectory("agclio-cache").toFile()
        try {
            val cacheDir = File(base, "cache").apply { mkdirs() }
            val codeCache = File(base, "code_cache").apply { mkdirs() }
            val extCache = File(base, "ext_cache").apply { mkdirs() }

            // Protected runtime entries
            val lxScratch = File(cacheDir, "lx/ubuntu").apply { mkdirs() }.resolve("state").apply { writeText("live") }
            val imageCache = File(cacheDir, "linux-image-cache-v1/ubuntu.tar").apply { parentFile!!.mkdirs(); writeText("img") }
            val token = File(cacheDir, "rust-bridge-1234.token").apply { writeText("secret") }

            // Clearable entries
            val preview = File(cacheDir, "attachment-preview/abc/pic.png").apply { parentFile!!.mkdirs(); writeText("preview") }
            val transfer = File(cacheDir, "bridge-media/clip.mp4").apply { parentFile!!.mkdirs(); writeText("video") }
            val xdgCacheRoot = File(cacheDir, "agent-xdg-cache").apply { mkdirs() }
            val xdgChild = File(xdgCacheRoot, "npm/cache.bin").apply { parentFile!!.mkdirs(); writeText("npm") }
            val cameraTmp = File(cacheDir, "camera_12345.jpg").apply { writeText("cam") }
            val codeFile = File(codeCache, "jit.bin").apply { writeText("jit") }
            val apkFile = File(extCache, "update.apk").apply { writeText("apk") }

            val reclaimed = CacheJanitor.clearSafeCacheDirs(cacheDir, codeCache, extCache)
            assertTrue(reclaimed > 0L)

            // Protected files MUST survive
            assertTrue(lxScratch.isFile)
            assertTrue(imageCache.isFile)
            assertTrue(token.isFile)
            // agent-xdg-cache root dir stays intact (may be bind-mounted), children are cleared
            assertTrue(xdgCacheRoot.isDirectory)
            assertFalse(xdgChild.exists())

            // Clearable files are removed
            assertFalse(preview.exists())
            assertFalse(transfer.exists())
            assertFalse(cameraTmp.exists())
            assertFalse(codeFile.exists())
            assertFalse(apkFile.exists())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test fun draftHoldsPreventDuplicateMisDeletionAndProtectLiveDraftsFromOrphanGc() {
        val root = Files.createTempDirectory("agclio-draft-holds").toFile()
        AttachedFiles.clearDraftHoldsForTest()
        try {
            val now = System.currentTimeMillis()
            val oldTime = now - AttachedFiles.ORPHAN_GRACE_PERIOD_MS - 120_000L
            val blobs = File(root, AttachedFiles.BLOBS_SUBDIR).apply { mkdirs() }
            val blob = AttachedFiles.saveBlobToDir(blobs, ByteArrayInputStream("shared-draft".toByteArray()), "doc.txt")
            blob.setLastModified(oldTime)
            val key = AttachedFiles.BLOB_PREFIX + blob.name

            AttachedFiles.acquireDraftHold(key, "draft-1")
            AttachedFiles.acquireDraftHold(key, "draft-2")
            assertTrue(AttachedFiles.hasDraftHold(key))

            // Discarding draft-1 must keep the hold alive for draft-2.
            assertFalse(AttachedFiles.releaseDraftHold(key, "draft-1"))
            assertTrue(AttachedFiles.hasDraftHold(key))

            // Live draft must not be reported as an orphan even past grace period.
            val whileHeld = AttachedFiles.scanOrphansInDirectory(root, AttachedFiles.activeDraftKeys(), nowMs = now)
            assertEquals(0, whileHeld.fileCount)

            // Releasing the last draft hold allows orphan GC past grace period.
            assertTrue(AttachedFiles.releaseDraftHold(key, "draft-2"))
            assertFalse(AttachedFiles.hasDraftHold(key))
            val afterRelease = AttachedFiles.scanOrphansInDirectory(root, AttachedFiles.activeDraftKeys(), nowMs = now)
            assertEquals(1, afterRelease.fileCount)
        } finally {
            AttachedFiles.clearDraftHoldsForTest()
            root.deleteRecursively()
        }
    }

    @Test fun clearSafeCacheProtectsActiveCliCacheAndRecentTransfers() {
        val base = Files.createTempDirectory("agclio-active-cli-cache").toFile()
        try {
            val now = System.currentTimeMillis()
            val cacheDir = File(base, "cache").apply { mkdirs() }
            val preview = File(cacheDir, "attachment-preview/abc/pic.png").apply { parentFile!!.mkdirs(); writeText("preview") }
            val recentTransfer = File(cacheDir, "bridge-media/in-flight.bin").apply { parentFile!!.mkdirs(); writeText("live") }
            recentTransfer.setLastModified(now - 5_000L)
            val staleTransfer = File(cacheDir, "bridge-media/stale.bin").apply { parentFile!!.mkdirs(); writeText("stale") }
            staleTransfer.setLastModified(now - CacheJanitor.ACTIVE_TRANSFER_GRACE_MS - 30_000L)
            val xdgChild = File(cacheDir, "agent-xdg-cache/node-compile/a.bin").apply { parentFile!!.mkdirs(); writeText("jit") }
            assertTrue(xdgChild.setLastModified(now + 1_000L))

            CacheJanitor.clearSafeCacheDirs(
                cacheDir = cacheDir,
                codeCacheDir = null,
                externalCacheDir = null,
                skipActiveCliCache = true,
                now = now,
            )

            // Active CLI cache and in-flight transfer must survive; previews and stale transfers are reclaimed.
            assertTrue(xdgChild.isFile)
            assertTrue(recentTransfer.isFile)
            assertFalse(preview.exists())
            assertFalse(staleTransfer.exists())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test fun dotPartUserFileIsStoredAsBinAndNotMistakenForAbandonedPartial() {
        val root = Files.createTempDirectory("agclio-dot-part-protection").toFile()
        try {
            val now = System.currentTimeMillis()
            val oldTime = now - AttachedFiles.ORPHAN_GRACE_PERIOD_MS - 60_000L
            val blobs = File(root, AttachedFiles.BLOBS_SUBDIR).apply { mkdirs() }
            val saved = AttachedFiles.saveBlobToDir(blobs, ByteArrayInputStream("user-part-payload".toByteArray()), "archive.part")
            saved.setLastModified(oldTime)
            assertTrue(saved.name.endsWith(".bin"))
            val referenced = setOf(AttachedFiles.BLOB_PREFIX + saved.name)
            val report = AttachedFiles.scanOrphansInDirectory(root, referenced, nowMs = now)
            assertEquals(0, report.fileCount)
        } finally {
            root.deleteRecursively()
        }
    }
}
