package ai.antigem.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HubMediaResolverTest {

    @Test
    fun normalizeKey_trimsWhitespaceAndStripsFileScheme() {
        assertEquals("/tmp/output/image.png", HubMediaResolver.normalizeKey("  file:///tmp/output/image.png  "))
        assertEquals("/tmp/output/image.png", HubMediaResolver.normalizeKey("/tmp/output/image.png"))
        assertEquals("https://example.com/a.png", HubMediaResolver.normalizeKey("  https://example.com/a.png\n"))
        assertEquals("", HubMediaResolver.normalizeKey("   "))
    }

    @Test
    fun stableDiskCacheKey_blankReturnsEmpty() {
        assertEquals("", HubMediaResolver.stableDiskCacheKey(""))
        assertEquals("", HubMediaResolver.stableDiskCacheKey("   \t\n "))
    }

    @Test
    fun stableDiskCacheKey_isDeterministicAndNormalizesFileScheme() {
        val rawPath = "/workspace/artifacts/render.png"
        val fileUri = "  file:///workspace/artifacts/render.png  "

        val keyFromPath = HubMediaResolver.scopedDiskCacheKey(rawPath, "local")
        val keyFromUri = HubMediaResolver.scopedDiskCacheKey(fileUri, "local")

        assertTrue(keyFromPath.startsWith("media|"))
        assertNotEquals(keyFromPath, HubMediaResolver.scopedDiskCacheKey(rawPath, "remote"))
        assertEquals(keyFromPath, keyFromUri)
        assertEquals(keyFromPath, HubMediaResolver.scopedDiskCacheKey(rawPath, "local"))
        assertNotEquals(keyFromPath, HubMediaResolver.scopedDiskCacheKey("/workspace/artifacts/other.png", "local"))
    }

    @Test
    fun stableDiskCacheKey_hashesDataUrisCaseInsensitively() {
        val payloadA = "data:image/png;base64," + "A".repeat(4096)
        val payloadB = "data:image/png;base64," + "B".repeat(4096)
        val upperData = "DATA:image/png;base64,abc123"

        val keyA1 = HubMediaResolver.stableDiskCacheKey(payloadA)
        val keyA2 = HubMediaResolver.stableDiskCacheKey("  $payloadA  ")
        val keyB = HubMediaResolver.stableDiskCacheKey(payloadB)
        val keyUpper = HubMediaResolver.stableDiskCacheKey(upperData)

        assertTrue(keyA1.startsWith("data|"))
        assertEquals("data|".length + 64, keyA1.length)
        assertEquals(keyA1, keyA2)
        assertNotEquals(keyA1, keyB)
        assertTrue(keyUpper.startsWith("data|"))
        assertEquals("data|".length + 64, keyUpper.length)
    }

    @Test
    fun displayNameOf_extractsDecodedFileNameOrFallsBackToVideo() {
        assertEquals("photo.png", HubMediaResolver.displayNameOf("/home/user/pics/photo.png"))
        assertEquals("clip.mp4", HubMediaResolver.displayNameOf("file:///home/user/clip.mp4"))
        assertEquals("banner.webp", HubMediaResolver.displayNameOf("https://cdn.example.com/assets/banner.webp?w=800#preview"))
        assertEquals("my report 01.png", HubMediaResolver.displayNameOf("/tmp/my%20report%2001.png"))
        assertEquals("video", HubMediaResolver.displayNameOf("   "))
        assertEquals("video", HubMediaResolver.displayNameOf("/"))
    }
}
