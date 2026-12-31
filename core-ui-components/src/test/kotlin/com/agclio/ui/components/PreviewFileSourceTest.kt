package com.agclio.ui.components

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test

class PreviewFileSourceTest {
    @Test fun sameCanonicalDirectoryHasOneWatcherAndStopsWhenLastCardLeaves() = runBlocking {
        val directory = kotlin.io.path.createTempDirectory().toFile()
        val starts = AtomicInteger()
        val stops = AtomicInteger()
        val source = PreviewFileSource(directoryWatch = { _, _ ->
            flow { starts.incrementAndGet(); try { emit("revision-one"); awaitCancellation() } finally { stops.incrementAndGet() } }
        })
        val results = Channel<String>(Channel.UNLIMITED)
        try {
            val a = launch { source.watch(File(directory, "a.html")).collect { results.send(it) } }
            val b = launch { source.watch(File(directory, "./b.html")).collect { results.send(it) } }
            withTimeout(2000) { assertEquals("revision-one", results.receive()); assertEquals("revision-one", results.receive()) }
            assertEquals(1, starts.get())
            a.cancelAndJoin()
            assertEquals(0, stops.get())
            b.cancelAndJoin()
            withTimeout(2000) { while (stops.get() == 0) delay(10) }
            assertEquals(1, stops.get())
        } finally { source.close(); directory.deleteRecursively() }
    }

    @Test fun matchingFileRevisionDeduplicatesReadAndActualChangeOrManualRefreshReadsAgain() = runBlocking {
        val count = AtomicInteger()
        val file = File("/tmp/agclio-preview-read-fixture.html")
        val source = PreviewFileSource(readFile = { delay(30); "v" + count.incrementAndGet() })
        try {
            val a = async { source.read(file, "one") }
            val b = async { source.read(file, "one") }
            assertEquals(a.await(), b.await())
            assertEquals(1, count.get())
            assertEquals("v2", source.read(file, "two"))
            assertEquals("v3", source.read(file, "two", force = true))
            assertEquals("v3", source.read(file, "two"))
        } finally { source.close() }
    }

    @Test fun directoryStampIsOrderIndependentButIncludesNamesAndRealChanges() {
        val a = PreviewAssetStamp("a.html", 10, 20, true)
        val b = PreviewAssetStamp("b.css", 20, 30, true)
        assertEquals(previewDirectoryStamp(listOf(a,b)), previewDirectoryStamp(listOf(b,a)))
        assertNotEquals(previewDirectoryStamp(listOf(a,b)), previewDirectoryStamp(listOf(a,b.copy(name="c.css"))))
        assertNotEquals(previewDirectoryStamp(listOf(a,b)), previewDirectoryStamp(listOf(a,b.copy(modified=21))))
    }

    @Test fun preparedDocumentIsReusedForSameOwnerAndRevisionButChangedRevisionIsNew() = runBlocking {
        val source = PreviewFileSource()
        try {
            val a = source.prepare("<div>state</div>", false, "https://localhost", "one")
            val b = source.prepare("<div>state</div>", false, "https://localhost", "one")
            assertSame(a,b)
            val c = source.prepare("<div>state</div>", false, "https://localhost", "two")
            assertNotEquals(a.lease, c.lease)
            assertTrue(c.html.contains(c.lease))
        } finally { source.close() }
    }
    @Test fun fullscreenKeepsItsOwnerAcrossActualTruncateMissingAndAtomicReplace() = runBlocking {
        val directory = kotlin.io.path.createTempDirectory().toFile()
        val file = File(directory, "report-preview.html")
        val source = PreviewFileSource()
        suspend fun readRevision(revision: String, open: Boolean = true): InteractiveUiPresentation {
            val raw = source.read(file, revision)
            val document = raw?.takeIf { it.isNotBlank() }?.let {
                source.prepare(it, false, "https://localhost", revision)
            }
            return interactiveUiPresentation(open, document, missing = raw == null)
        }
        try {
            file.writeText("<html><title>Initial report</title><body>1</body></html>")
            val initial = readRevision("initial")
            assertTrue(initial.showFullscreen)
            assertEquals(InteractiveUiBodyState.CANVAS, initial.bodyState)
            val initialDocument = checkNotNull(initial.document)

            java.io.RandomAccessFile(file, "rw").use { it.setLength(0) }
            val truncated = readRevision("truncated")
            assertTrue(truncated.showFullscreen)
            assertEquals(InteractiveUiBodyState.LOADING, truncated.bodyState)
            assertNull(truncated.document)

            file.writeText("<html><title>Updated report</title><body>2</body></html>")
            val rewritten = readRevision("rewritten")
            assertTrue(rewritten.showFullscreen)
            assertEquals(InteractiveUiBodyState.CANVAS, rewritten.bodyState)
            val rewrittenDocument = checkNotNull(rewritten.document)
            assertNotEquals(initialDocument.lease, rewrittenDocument.lease)
            assertTrue(rewrittenDocument.raw.contains("Updated report"))

            val parked = File(directory, "old-preview.html")
            java.nio.file.Files.move(file.toPath(), parked.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            val missing = readRevision("missing")
            assertTrue(missing.showFullscreen)
            assertEquals(InteractiveUiBodyState.MISSING, missing.bodyState)
            assertNull(missing.document)
            assertFalse(readRevision("missing", open = false).showFullscreen)
            // A stale completed preparation must not be displayed as the missing file.
            assertNull(interactiveUiPresentation(true, rewrittenDocument, missing = true).document)

            val temp = File(directory, "new-preview.tmp").apply {
                writeText("<html><title>Final report</title><body>3</body></html>")
            }
            java.nio.file.Files.move(temp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            val final = readRevision("replacement")
            assertTrue(final.showFullscreen)
            assertEquals(InteractiveUiBodyState.CANVAS, final.bodyState)
            val finalDocument = checkNotNull(final.document)
            assertTrue(finalDocument.raw.contains("Final report"))
            assertNotEquals(rewrittenDocument.lease, finalDocument.lease)
            assertFalse(readRevision("replacement", open = false).showFullscreen)
        } finally { source.close(); directory.deleteRecursively() }
    }

}
