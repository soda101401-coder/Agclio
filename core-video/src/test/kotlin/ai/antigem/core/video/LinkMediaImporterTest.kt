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
    fun classifiesDirectVideoUrlsAccurately() {
        assertTrue(LinkMediaImporter.looksLikeDirectVideoUrl("https://cdn.example.com/clip/demo.mp4?token=1"))
        assertTrue(LinkMediaImporter.looksLikeDirectVideoUrl("https://cdn.example.com/stream?mime_type=video_mp4"))
        assertFalse(LinkMediaImporter.looksLikeDirectVideoUrl("https://example.com/discovery/item/12345"))
    }
}
