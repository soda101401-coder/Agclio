package com.agclio.core.video

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class VideoTranscriptCacheTest {

    @Test
    fun computeFingerprint_isStableAndSensitiveToMetadataAndLanguage() {
        val a = VideoTranscriptCache.computeFingerprint("content://media/1", 1024L, 999L, 12_000L, "zh")
        val b = VideoTranscriptCache.computeFingerprint("content://media/1", 1024L, 999L, 12_000L, "ZH")
        val diffLang = VideoTranscriptCache.computeFingerprint("content://media/1", 1024L, 999L, 12_000L, "en")
        val diffSize = VideoTranscriptCache.computeFingerprint("content://media/1", 2048L, 999L, 12_000L, "zh")

        assertEquals(24, a.length)
        assertEquals(a, b)
        assertNotEquals(a, diffLang)
        assertNotEquals(a, diffSize)
    }

    @Test
    fun writeAndRead_roundTripsTranscriptAndExpiresPastTtl() {
        val dir = Files.createTempDirectory("agclio_cache_test_").toFile()
        try {
            val fp = VideoTranscriptCache.computeFingerprint("file:///tmp/demo.mp4", 4096L, 100L, 5_000L, "zh")
            val entry = CachedMediaTranscript(
                fingerprint = fp,
                language = "zh",
                durationMs = 5_000L,
                peakDbfs = -6.5,
                engine = "local_sensevoice",
                transcript = Transcript(
                    language = "zh",
                    tokens = listOf(Token(id = 0, text = "你好", startMs = 100L, endMs = 450L)),
                ),
                audioProfile = AudioProfile(bpm = 120f, beatTimesMs = listOf(500L, 1000L)),
                cachedAtMs = 1_000L,
            )

            VideoTranscriptCache.write(dir, entry)

            val hit = VideoTranscriptCache.read(dir, fp, nowMs = 2_000L)
            assertNotNull(hit)
            assertEquals("你好", hit!!.transcript.tokens.single().text)
            assertEquals(120f, hit.audioProfile?.bpm)

            // Past 14-day TTL -> expired and evicted
            val expired = VideoTranscriptCache.read(dir, fp, nowMs = 1_000L + 15L * 24L * 60L * 60L * 1000L)
            assertNull(expired)
            assertEquals(0, dir.listFiles()?.size ?: 0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun getOrCompute_deduplicatesConcurrentInFlightCallers() = runBlocking {
        val dir = Files.createTempDirectory("agclio_singleflight_test_").toFile()
        try {
            val fp = VideoTranscriptCache.computeFingerprint("file:///tmp/flight.mp4", 8192L, 200L, 8_000L, "zh")
            val invocations = AtomicInteger(0)

            val job1 = async {
                VideoTranscriptCache.getOrCompute(dir, fp) {
                    invocations.incrementAndGet()
                    delay(80L)
                    CachedMediaTranscript(
                        fingerprint = fp,
                        language = "zh",
                        durationMs = 8_000L,
                        peakDbfs = -8.0,
                        engine = "local_sensevoice",
                        transcript = Transcript(
                            language = "zh",
                            tokens = listOf(Token(id = 0, text = "加速", startMs = 0L, endMs = 300L)),
                        ),
                    )
                }
            }
            val job2 = async {
                VideoTranscriptCache.getOrCompute(dir, fp) {
                    invocations.incrementAndGet()
                    error("Second concurrent caller should join in-flight computation")
                }
            }

            val r1 = job1.await()
            val r2 = job2.await()
            assertEquals(1, invocations.get())
            assertEquals("加速", r1?.transcript?.tokens?.single()?.text)
            assertEquals(r1?.transcript, r2?.transcript)

            // Subsequent call hits disk cache directly
            val r3 = VideoTranscriptCache.getOrCompute(dir, fp) {
                invocations.incrementAndGet()
                error("Disk cache hit should not recompute")
            }
            assertEquals(1, invocations.get())
            assertEquals("加速", r3?.transcript?.tokens?.single()?.text)
        } finally {
            dir.deleteRecursively()
        }
    }
}
