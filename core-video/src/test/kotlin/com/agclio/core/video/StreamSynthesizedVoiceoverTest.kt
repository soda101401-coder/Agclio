package com.agclio.core.video

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

class StreamSynthesizedVoiceoverTest {
    @Test fun chunksAndPausesPreserveExactPcmAndCompletedHeader() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("offline-voiceover").toFile()
        try {
            val output = File(dir, "result.wav")
            val a = ByteArray(4_800) { (it % 127).toByte() }
            val pause = ByteArray(7_680)
            val b = ByteArray(9_600) { (it % 93).toByte() }
            val expected = a + pause + b
            val (result, length) = writeSynthesizedVoiceoverWav(output, 24_000) { append ->
                append(a)
                assertFalse(output.exists())
                append(pause)
                append(b)
                "timing"
            }
            assertEquals("timing", result)
            assertEquals(expected.size.toLong(), length)
            assertArrayEquals(buildWavHeader(24_000, length) + expected, output.readBytes())
            assertEquals(listOf("result.wav"), dir.list()!!.toList())
        } finally { dir.deleteRecursively() }
    }

    @Test fun cancellationOrGenerationFailureLeavesPreviousOutputUntouched() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("offline-voiceover-fail").toFile()
        try {
            val old = ByteArray(200) { 7 }
            val output = File(dir, "result.wav").apply { writeBytes(old) }
            for (failure in listOf(IllegalStateException("inference failed"), CancellationException("cancelled"))) {
                assertTrue(runCatching {
                    writeSynthesizedVoiceoverWav(output, 24_000) { append ->
                        append(ByteArray(480))
                        throw failure
                    }
                }.isFailure)
                assertArrayEquals(old, output.readBytes())
                assertEquals(listOf("result.wav"), dir.list()!!.toList())
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun rejectsEmptyOrMalformedAudioWithoutPublishing() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("offline-voiceover-invalid").toFile()
        try {
            val output = File(dir, "result.wav")
            assertTrue(runCatching { writeSynthesizedVoiceoverWav(output, 24_000) {} }.isFailure)
            assertTrue(runCatching { writeSynthesizedVoiceoverWav(output, 24_000) { it(byteArrayOf(1)) } }.isFailure)
            assertFalse(output.exists())
            assertTrue(dir.list()!!.isEmpty())
        } finally { dir.deleteRecursively() }
    }
    @Test fun stoppingInFlightSynthesisDoesNotPublishPartialWav() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("offline-voiceover-stop").toFile()
        try {
            val ready = CompletableDeferred<Unit>()
            val output = File(dir, "result.wav")
            val job = launch {
                writeSynthesizedVoiceoverWav(output, 24_000) {
                    it(ByteArray(480))
                    ready.complete(Unit)
                    awaitCancellation()
                }
            }
            ready.await()
            assertFalse(output.exists())
            job.cancelAndJoin()
            assertTrue(dir.list()!!.isEmpty())
        } finally { dir.deleteRecursively() }
    }
}
