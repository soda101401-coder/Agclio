package com.agclio.core.video

import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class VideoExportFileWorkTest {
    @Test fun graphAndOutputPreparationRunOffTheCallerThread() = runBlocking {
        val folder = Files.createTempDirectory("video-export-prepare-").toFile()
        try {
            val old = File(folder, "old.mp4").apply { writeText("old") }
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { owner ->
                withContext(owner) {
                    val caller = Thread.currentThread()
                    val result = prepareExportGraph(old) {
                        assertNotSame(caller, Thread.currentThread())
                        assertFalse(old.exists())
                        "graph"
                    }
                    assertEquals("graph", result)
                }
            }
        } finally { folder.deleteRecursively() }
    }

    @Test fun terminalFilesRequireValidVideoAndCompletedUtf8Sidecar() = runBlocking {
        val folder = Files.createTempDirectory("video-export-complete-").toFile()
        try {
            val video = File(folder, "out.mp4")
            try {
                finalizeExportFiles(video, "字幕") { fail("missing video published completion") }
                fail("missing video cannot produce a completion")
            } catch (_: IllegalStateException) { }
            assertFalse(File(folder, "out.srt").exists())
            video.writeBytes(byteArrayOf(1))
            var publishes = 0
            finalizeExportFiles(video, null) { assertNull(it); publishes++ }
            finalizeExportFiles(video, "字幕") { result ->
                val srt = requireNotNull(result)
                // The actual production publish callback can only run after the verified file is written.
                assertEquals("字幕", srt.readText(Charsets.UTF_8))
                assertEquals("out.srt", srt.name)
                publishes++
            }
            assertEquals(2, publishes)
        } finally { folder.deleteRecursively() }
    }

    @Test fun alreadyCancelledCompletionDoesNotWriteSidecar() = runBlocking {
        val folder = Files.createTempDirectory("video-export-cancel-").toFile()
        try {
            val video = File(folder, "out.mp4").apply { writeBytes(byteArrayOf(1)) }
            try {
                withTimeout(0L) { finalizeExportFiles(video, "字幕") { fail("cancelled completion published") } }
                fail("cancelled completion unexpectedly returned")
            } catch (_: CancellationException) { }
            assertFalse(File(folder, "out.srt").exists())
        } finally { folder.deleteRecursively() }
    }
}
