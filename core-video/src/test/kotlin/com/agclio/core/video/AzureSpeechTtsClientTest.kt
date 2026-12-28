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
}
