package com.agclio.core.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AzureSpeechTtsClientTest {

    @Test
    fun buildsOfficialAzureEndpointUrlsCleanly() {
        assertEquals(
            "https://eastasia.tts.speech.microsoft.com/cognitiveservices/v1",
            AzureSpeechTtsClient.buildEndpointUrl("East Asia"),
        )
        assertEquals(
            "https://southeastasia.tts.speech.microsoft.com/cognitiveservices/v1",
            AzureSpeechTtsClient.buildEndpointUrl("southeastasia"),
        )
        assertEquals(
            "https://custom.example.com/cognitiveservices/v1",
            AzureSpeechTtsClient.buildEndpointUrl("https://custom.example.com/"),
        )
        assertEquals(
            "https://custom.example.com/cognitiveservices/v1",
            AzureSpeechTtsClient.buildEndpointUrl("https://custom.example.com/cognitiveservices/v1"),
        )
    }

    @Test
    fun formatsProsodyRateAndEscapesSsmlSafely() {
        assertEquals("0%", AzureSpeechTtsClient.formatProsodyRate(1.0f))
        assertEquals("+5%", AzureSpeechTtsClient.formatProsodyRate(1.05f))
        assertEquals("-10%", AzureSpeechTtsClient.formatProsodyRate(0.9f))
        assertEquals("+100%", AzureSpeechTtsClient.formatProsodyRate(3.0f))
        assertEquals("-50%", AzureSpeechTtsClient.formatProsodyRate(0.1f))

        val ssml = AzureSpeechTtsClient.buildSsml(
            text = "买1送2 & 满<99>立减\"10元\"!",
            voiceName = "zh-CN-YunxiNeural",
            speed = 1.1f,
        )
        assertTrue(ssml.contains("xml:lang='zh-CN'"))
        assertTrue(ssml.contains("name='zh-CN-YunxiNeural'"))
        assertTrue(ssml.contains("rate='+10%'"))
        assertTrue(ssml.contains("买1送2 &amp; 满&lt;99&gt;立减&quot;10元&quot;!"))
    }

    @Test
    fun distinguishesAzureVoiceIdsFromLocalKokoroIds() {
        assertTrue(AzureSpeechTtsClient.isAzureVoiceId("zh-CN-XiaoxiaoNeural"))
        assertTrue(AzureSpeechTtsClient.isAzureVoiceId("zh-CN-liaoning-XiaobeiNeural"))
        assertTrue(AzureSpeechTtsClient.isAzureVoiceId("en-US-EmmaMultilingualNeural"))
        assertFalse(AzureSpeechTtsClient.isAzureVoiceId("zf_xiaobei"))
        assertFalse(AzureSpeechTtsClient.isAzureVoiceId(""))
        assertFalse(AzureSpeechTtsClient.isAzureVoiceId(null))

        assertEquals("zh-CN", AzureSpeechTtsClient.inferVoiceLocale("zh-CN-liaoning-XiaobeiNeural"))
        assertEquals("en-US", AzureSpeechTtsClient.inferVoiceLocale("en-US-JennyNeural"))
    }

    @Test
    fun batchesLongScriptsAndDistributesSampleLockedTimings() {
        val sentences = (1..22).map { "这是第${it}句短视频配音测试文案。" }
        val batches = AzureSpeechTtsClient.batchSentences(sentences)
        // 22 sentences compressed to 6 HTTP requests (well below Azure F0 20 RPM cap).
        assertEquals(6, batches.size)
        assertEquals(22, batches.sumOf { it.size })

        val batchSsml = AzureSpeechTtsClient.buildBatchSsml(
            sentences = listOf("第一句。", "第二句。"),
            voiceName = "zh-CN-XiaoxiaoNeural",
            speed = 1.05f,
            pauseBetweenSentencesMs = 160L,
        )
        assertTrue(batchSsml.contains("第一句。<break time='160ms'/>第二句。"))

        val timings = AzureSpeechTtsClient.distributeBatchSentenceTimings(
            sentences = listOf("短句。", "这是一句明显长很多的口播测试文案。"),
            batchStartMs = 1_000L,
            batchDurationMs = 4_000L,
            pauseBetweenSentencesMs = 160L,
        )
        assertEquals(2, timings.size)
        assertEquals(1_000L, timings[0].first)
        assertEquals(5_000L, timings[1].second)
        assertTrue(timings[1].second - timings[1].first > timings[0].second - timings[0].first)
    }

    @Test
    fun alignsBatchedSentenceBoundariesToRealPcmSilenceValleys() {
        val sr = 24_000
        // Sentence 1 is short text spoken slowly (1800ms), followed by 200ms silence,
        // then Sentence 2 is long text spoken quickly (600ms). Character-weight estimate would
        // split way too early (~600ms), whereas PCM valley detection locks onto 1800ms..2000ms.
        val seg1Samples = (sr * 1800L / 1000L).toInt()
        val gapSamples = (sr * 200L / 1000L).toInt()
        val seg2Samples = (sr * 600L / 1000L).toInt()
        val totalSamples = seg1Samples + gapSamples + seg2Samples
        val pcm = ByteArray(totalSamples * 2)

        fun writeTone(startSample: Int, count: Int, amp: Int = 8000) {
            for (i in 0 until count) {
                val sample = if ((i / 12) % 2 == 0) amp else -amp
                val byteIdx = (startSample + i) * 2
                pcm[byteIdx] = (sample and 0xFF).toByte()
                pcm[byteIdx + 1] = ((sample ushr 8) and 0xFF).toByte()
            }
        }
        writeTone(0, seg1Samples)
        writeTone(seg1Samples + gapSamples, seg2Samples)

        val aligned = AzureSpeechTtsClient.alignBatchSentenceTimingsFromPcm(
            sentences = listOf("好。", "这是一句字数很多但是语速非常快的测试口播台词。"),
            pcmBytes = pcm,
            batchStartMs = 500L,
            sampleRateHz = sr,
            pauseBetweenSentencesMs = 160L,
        )
        assertTrue(aligned.pcmAligned)
        assertEquals(2, aligned.timings.size)
        // Sentence 1 ends right at ~500 + 1800 = 2300ms (tolerance <= 20ms)
        assertEquals(500L, aligned.timings[0].first)
        assertTrue(aligned.timings[0].second in 2280L..2320L)
        // Sentence 2 starts right after the 200ms silence at ~500 + 2000 = 2500ms
        assertTrue(aligned.timings[1].first in 2480L..2520L)
        assertEquals(3100L, aligned.timings[1].second)

        writeTone(seg1Samples, gapSamples)
        val noValley = AzureSpeechTtsClient.alignBatchSentenceTimingsFromPcm(
            sentences = listOf("好。", "这是一句字数很多但是语速非常快的测试口播台词。"),
            pcmBytes = pcm,
            batchStartMs = 500L,
            sampleRateHz = sr,
        )
        assertFalse(noValley.pcmAligned)
        assertEquals(500L, noValley.timings.first().first)
        assertEquals(3100L, noValley.timings.last().second)
    }

    @Test
    fun formatsAzurePitchAndExpressAsStyleInSsml() {
        assertEquals(null, AzureSpeechTtsClient.formatProsodyPitch(0f))
        assertEquals("+2st", AzureSpeechTtsClient.formatProsodyPitch(2f))
        assertEquals("-1.5st", AzureSpeechTtsClient.formatProsodyPitch(-1.5f))

        val ssml = AzureSpeechTtsClient.buildSsml(
            text = "欢迎来到直播间！",
            voiceName = "zh-CN-XiaoxiaoNeural",
            speed = 1.1f,
            pitchSemitones = 2f,
            style = "excited",
        )
        assertTrue(ssml.contains("xmlns:mstts='http://www.w3.org/2001/mstts'"))
        assertTrue(ssml.contains("<mstts:express-as style='excited'>"))
        assertTrue(ssml.contains("pitch='+2st'"))
    }

    @Test
    fun normalizesOpenAiCompatibleUrlsRequestsAndResamples48kWav() {
        assertEquals(
            "http://127.0.0.1:8000/v1/audio/speech",
            OpenAiCompatibleTtsClient.buildEndpointUrl("http://127.0.0.1:8000/"),
        )
        assertEquals(
            "https://api.openai.com/v1/audio/speech",
            OpenAiCompatibleTtsClient.buildEndpointUrl("https://api.openai.com/v1"),
        )
        val req = OpenAiCompatibleTtsClient.buildRequestJson(
            text = "今天分享三个实用技巧。",
            model = "Qwen/Qwen3-TTS-12Hz-1.7B-VoiceDesign",
            voice = "Vivian",
            speed = 1.1f,
            instructions = "轻快自然的年轻女声",
        )
        assertTrue(req.contains("\"response_format\":\"pcm\""))
        assertTrue(req.contains("轻快自然的年轻女声"))
        val defaultRequest = OpenAiCompatibleTtsClient.buildRequestJson("test", "model", "voice")
        assertTrue(defaultRequest.contains("\"response_format\":\"pcm\""))
        assertTrue(defaultRequest.contains("\"speed\":1.05"))
        assertFalse(defaultRequest.contains("\"instructions\""))

        // Build a synthetic 48 kHz mono 16-bit WAV (480 samples = 10ms) and verify resample to 24 kHz (240 samples = 480 bytes).
        val srcSamples = 480
        val dataBytes = srcSamples * 2
        val wav = java.nio.ByteBuffer.allocate(44 + dataBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(48_000)
            putInt(48_000 * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
            repeat(srcSamples) { putShort(1000) }
        }.array()
        val normalized = OpenAiCompatibleTtsClient.normalizeTo24kMonoPcm(wav)
        assertEquals(240 * 2, normalized.size)
    }
}
