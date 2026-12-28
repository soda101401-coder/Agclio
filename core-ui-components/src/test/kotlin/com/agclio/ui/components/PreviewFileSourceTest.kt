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
}
