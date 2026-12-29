package com.agclio.data.files

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ShareDeliveryTest {
    @Test fun batchSurvivesBothSizeTrimsAndClearUntilHandoffAgeExpires() {
        val root = Files.createTempDirectory("share-cache").toFile()
        val explorer = File(root, "explorer_open").apply { mkdirs() }
        val now = System.currentTimeMillis()
        val batch = CacheJanitor.beginShareBatch(explorer)
        try {
            fun staged(name: String, size: Long): File = File(batch, name).apply {
                RandomAccessFile(this, "rw").use { it.setLength(size) }
                setLastModified(now)
            }
            val a = staged("A", 300L * 1024 * 1024)
            val b = staged("B", 300L * 1024 * 1024)
            CacheJanitor.trim(explorer, now = now)
            val c = staged("C", 1024L * 1024)
            CacheJanitor.trimRootCache(root, now = now)
            CacheJanitor.clearSafeCacheDirs(root, null, null, now = now)
            assertTrue(listOf(a,b,c).all { it.isFile })
            CacheJanitor.finishShareBatch(batch, true, now)
            CacheJanitor.trimRootCache(root, now = now + 60_000L)
            CacheJanitor.clearSafeCacheDirs(root, null, null, now = now + 60_000L)
            assertTrue(listOf(a,b,c).all { it.isFile })
            CacheJanitor.trimRootCache(root, now = now + 25L * 60 * 60 * 1000)
            assertFalse(batch.exists())
        } finally {
            CacheJanitor.finishShareBatch(batch, false)
            root.deleteRecursively()
        }
    }

    @Test fun failedOrCancelledBatchReleasesOnlyItsOwnStaging() {
        val root = Files.createTempDirectory("share-cache-cancel").toFile()
        val explorer = File(root, "explorer_open").apply { mkdirs() }
        val a = CacheJanitor.beginShareBatch(explorer)
        val b = CacheJanitor.beginShareBatch(explorer)
        try {
            File(a, "partial").writeText("partial")
            File(b, "valid").writeText("valid")
            CacheJanitor.finishShareBatch(a, false)
            assertFalse(a.exists())
            assertTrue(File(b, "valid").isFile)
            CacheJanitor.finishShareBatch(b, true)
            assertTrue(File(b, "valid").isFile)
        } finally {
            CacheJanitor.finishShareBatch(a, false)
            CacheJanitor.finishShareBatch(b, false)
            root.deleteRecursively()
        }
    }

    @Test fun newerIdenticalShareWaitsForActiveBatchAndStaleDismissCannotConsumeIt() {
        val queue = IncomingShareQueue()
        val items = listOf(IncomingItem(null, "message.txt", "text/plain", 1, "a"))
        queue.enqueue(items)
        val a = requireNotNull(queue.pending.value)
        queue.enqueue(items)
        assertEquals(a.id, queue.pending.value?.id)
        queue.consume(a.id)
        val b = requireNotNull(queue.pending.value)
        assertNotEquals(a.id, b.id)
        assertEquals(items, b.items)
        queue.consume(a.id)
        assertEquals(b.id, queue.pending.value?.id)
        queue.consume(b.id)
        assertNull(queue.pending.value)
    }
}
