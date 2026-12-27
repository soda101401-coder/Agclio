package ai.antigem.core.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkMediaImporterTest {
    @Test
    fun extractsCleanUrlFromChineseShareCopy() {
        val raw = "复制打开链接查看视频 https://example.com/share/abc123?xsec_token=xyz999，太好看了！"
        assertEquals(
            "https://example.com/share/abc123?xsec_token=xyz999",
            LinkMediaImporter.extractFirstUrl(raw),
        )
        assertNull(LinkMediaImporter.extractFirstUrl("这里没有任何链接"))
    }

    @Test
    fun stopsAtChineseProseWithoutConsumingAdjacentText() {
        val url = "https://example.com/视频?token=1,2&label=甲%EF%BC%8C乙#位置"
        for (separator in listOf('，', '。', '；', '！', '？', '、', '：', '”', '…')) {
            assertEquals(url, LinkMediaImporter.extractFirstUrl("查看视频$url${separator}还有更多内容"))
        }
        assertEquals(url, LinkMediaImporter.extractFirstUrl("打开【$url】查看"))
        assertEquals(url, LinkMediaImporter.extractFirstUrl(url))
    }

    @Test
    fun classifiesDirectVideoUrlsAndRejectsStreamingManifests() {
        assertTrue(LinkMediaImporter.looksLikeDirectVideoUrl("https://cdn.example.com/clip/demo.mp4?token=1"))
        assertTrue(LinkMediaImporter.looksLikeDirectVideoUrl("https://cdn.example.com/stream?mime_type=video_mp4"))
        assertFalse(LinkMediaImporter.looksLikeDirectVideoUrl("https://example.com/discovery/item/12345"))
        assertFalse(LinkMediaImporter.looksLikeDirectVideoUrl("https://cdn.example.com/live/master.m3u8?auth=1"))
        assertTrue(LinkMediaImporter.isUnsupportedStreamingManifest("https://cdn.example.com/live/master.m3u8?auth=1"))
        assertTrue(LinkMediaImporter.isUnsupportedStreamingManifest("https://cdn.example.com/stream.mpd"))
        assertEquals(".webm", LinkMediaImporter.resolveExtension("https://cdn.example.com/v.webm?k=1", "application/octet-stream"))
        assertEquals(".mov", LinkMediaImporter.resolveExtension("https://cdn.example.com/stream", "video/quicktime"))
    }

    @Test
    fun cloudAsrNormalizesEndpointAndSplitsUnspacedCjkFallback() {
        assertEquals(
            "https://api.groq.com/openai/v1/audio/transcriptions",
            CloudAsrClient.normalizeTranscriptionEndpoint("https://api.groq.com/openai/v1/"),
        )
        val tokens = CloudAsrClient.splitRoughTokens("今天用Agclio剪辑，太快了！")
        assertEquals(listOf("今", "天", "用", "Agclio", "剪", "辑，", "太", "快", "了！"), tokens)
    }
}
