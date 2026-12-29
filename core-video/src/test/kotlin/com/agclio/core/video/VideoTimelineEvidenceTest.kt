package com.agclio.core.video

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class VideoTimelineEvidenceTest {
    @Test fun previewJobAcceptsSourceOffsetsAndAnalysisOnly() {
        val job = Json.decodeFromString<ClaimedTranscribeJob>(
            """{"jobId":"audition","transcribeSourceUri":"content://demo/1","transcribeSaveAudio":false,
                "listen":{"startMs":12000,"endMs":18000,"includeAudio":false}}""",
        ).validate()
        assertEquals(ListenRange(12000, 18000, false), job.listen)
        assertThrows(IllegalArgumentException::class.java) {
            job.copy(listen = ListenRange(0, 15001)).validate()
        }
    }

    @Test fun preservesLeadingAndInternalGapsAndTrimsOverlap() {
        val t = AudioPtsTimeline(1000)
        val first = t.append(100_000, 4800, 48_000)
        assertEquals(1600L, first.gap)
        assertEquals(1600L, first.start)
        assertEquals(3200L, first.end)
        val second = t.append(350_000, 4800, 48_000)
        assertEquals(2400L, second.gap)
        assertEquals(5600L, second.start)
        assertEquals(7200L, second.end)
        val overlap = t.append(400_000, 4800, 48_000)
        assertEquals(0L, overlap.gap)
        assertEquals(7200L, overlap.start)
        assertEquals(2400.0, overlap.sourceIndex(overlap.start, 48_000), 0.001)
        assertEquals(8000L, overlap.end)
        assertEquals(8000L, t.trailingFrames())
    }

    @Test fun clipsNegativeAndBeyondVideo() {
        val t = AudioPtsTimeline(100)
        val first = t.append(-50_000, 4800, 48_000)
        assertEquals(0L, first.start)
        assertEquals(800L, first.end)
        assertEquals(2400.0, first.sourceIndex(first.start, 48_000), 0.001)
        val last = t.append(90_000, 4800, 48_000)
        assertEquals(1440L, last.start)
        assertEquals(1600L, last.end)
        assertEquals(0L, t.trailingFrames())
    }

    @Test fun vadDoesNotExtendPartialLastFrame() = runBlocking {
        val f = File.createTempFile("vad-timing-", ".wav")
        try {
            val samples = 16 * 1011
            val pcm = ByteArray(samples * 2)
            for (i in 0 until 16 * 400) { pcm[2*i] = 0; pcm[2*i+1] = 63 }
            f.writeBytes(AudioTrackExtractor.buildMono16BitWavHeader(pcm.size, 16000) + pcm)
            val tokens = LocalSilenceVadFallback.detectSpeechAndSilence(f).tokens
            assertTrue(tokens.isNotEmpty())
            assertTrue(tokens.all { it.timingAccuracy == "vad" })
            assertEquals(1011L, tokens.last().endMs)
        } finally { f.delete() }
    }

    @Test fun cloudWordVersusEstimatedSegmentAndWireCompatibility() {
        val actual = CloudAsrClient.parseVerboseJson("""{"words":[{"word":"test","start":0.1,"end":0.3}]}""").tokens.single()
        assertEquals("observed_word", actual.timingAccuracy)
        val estimated = CloudAsrClient.parseVerboseJson("""{"words":[{"word":"坏"}],"segments":[{"text":"你好","start":1.0,"end":1.2}]}""").tokens
        assertEquals(listOf("你", "好"), estimated.map { it.text })
        assertTrue(estimated.all { it.timingAccuracy == "estimated" })
        assertEquals(1200L, estimated.last().endMs)
        val mixed = CloudAsrClient.parseVerboseJson("""{"words":[{"word":"你","start":1.0,"end":1.1},{"word":"好"}],"segments":[{"text":"你好","start":1.0,"end":1.2}]}""").tokens
        assertEquals(listOf("你", "好"), mixed.map { it.text })
        assertTrue(mixed.all { it.timingAccuracy == "estimated" })
        assertThrows(java.io.IOException::class.java) {
            CloudAsrClient.parseVerboseJson("""{"words":[{"word":"你","start":1.0,"end":1.1},{"word":"好"}]}""")
        }
        val older = Json.decodeFromString<Token>("""{"id":0,"text":"test","startMs":0,"endMs":1}""")
        assertNull(older.timingAccuracy)
        val restored = Json.decodeFromString<Token>(Json.encodeToString(Token.serializer(), actual))
        assertEquals(actual, restored)
    }
}
