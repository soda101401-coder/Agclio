package com.agclio.ui.team

import com.agclio.data.session.ToolRecord
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class TeamDotNotoAvatarCatalogTest {
    private val catalog = TeamDotNotoAvatarCatalog

    @Test fun manifestKeepsCuratedChineseAndDeduplicatesSkinToneAndVariationSelectors() {
        val fixture = """{"host":"","asset_url_pattern":"","families":["Animated Emoji"],"icons":[
          {"name":"emoji_u2764","version":1,"codepoint":"2764","unsupported_families":[],"categories":["Symbols"],"tags":[":red-heart:"]},
          {"name":"emoji_u2764_fe0f","version":1,"codepoint":"2764_fe0f","categories":["Symbols"],"tags":[":red-heart:"]},
          {"name":"emoji_u1f44b_1f3fd","version":1,"codepoint":"1f44b_1f3fd","categories":["Smileys and emotions"],"tags":[":waving-hand:"]},
          {"name":"emoji_u1f9a9","version":1,"codepoint":"1f9a9","categories":["Animals and nature"],"tags":[":flamingo:"]},
          {"name":"emoji_u1fab4","version":1,"codepoint":"1fab4","categories":["Animals and nature"],"tags":[":potted-plant:"]},
          {"name":"emoji_uffffffff","codepoint":"ffffffff","tags":[":invalid:"]}]}"""
        val merged = requireNotNull(catalog.mergeWithOfficialManifest(fixture))
        assertEquals(merged.size, merged.map { catalog.normalizeKey(it.codepoint) }.distinct().size)
        assertEquals("红心", merged.single { catalog.normalizeKey(it.codepoint) == "2764" }.labelZh)
        assertFalse(merged.any { "1f3fd" in it.codepoint || it.codepoint == "ffffffff" })
        assertEquals(NotoAvatarCategory.ANIMALS, merged.single { it.codepoint == "1f9a9" }.category)
        assertEquals(NotoAvatarCategory.NATURE, merged.single { it.codepoint == "1fab4" }.category)
        assertNull(catalog.mergeWithOfficialManifest("""{"icons":[]}"""))
        assertNull(catalog.mergeWithOfficialManifest("""{"icons":[{}]}"""))
    }

    @Test fun oldAvatarSelectionAndTtlRemainStable() {
        assertTrue(catalog.matchesAvatarToken("noto:2764", "noto:2764_fe0f"))
        assertTrue(catalog.matchesAvatarToken("noto_anim:2764", "noto_anim:2764_fe0f"))
        assertFalse(catalog.matchesAvatarToken("noto:2764", "noto_anim:2764_fe0f"))
        assertTrue(catalog.matchesAvatarToken("img:old-photo", "img:old-photo"))
        val day = 24L * 60 * 60 * 1000
        assertTrue(catalog.isCatalogFresh(day, day + 7 * day - 1))
        assertFalse(catalog.isCatalogFresh(day, day + 7 * day))
        assertFalse(catalog.isCatalogFresh(day, day - 1))
    }

    @Test fun executionOnlyUsesNativeActiveToolOrPendingRequest() {
        fun tool(name: String, status: String) = ToolRecord("fixture", "tool", name, status)
        assertNull(resolveDotTypingNotoCodepoint(false, null))
        assertNull(resolveDotTypingNotoCodepoint(false, tool("browser_open", "COMPLETED")))
        assertEquals("1f30f", resolveDotTypingNotoCodepoint(false, tool("browser_open", "RUNNING")))
        assertEquals("270b", resolveDotTypingNotoCodepoint(true, tool("browser_open", "RUNNING")))
        val first = resolveDotIdleThinkingNotoCodepoint("msg-42", tapOffset = 0, hourOfDay = 14)
        assertEquals(first, resolveDotIdleThinkingNotoCodepoint("msg-42", tapOffset = 0, hourOfDay = 14))
        assertNotEquals(first, resolveDotIdleThinkingNotoCodepoint("msg-42", tapOffset = 1, hourOfDay = 14))
        val nightSet = (0..40).map { resolveDotIdleThinkingNotoCodepoint("night-$it", tapOffset = 0, hourOfDay = 2) }.toSet()
        assertTrue(nightSet.any { it in setOf("1f989", "2615", "1f31d") })
    }

    @Test fun completeWebpRejectsTruncatedOrWrongTypeCache() {
        val bytes = byteArrayOf(82, 73, 70, 70, 8, 0, 0, 0, 87, 69, 66, 80, 0, 0, 0, 0)
        assertTrue(catalog.isCompleteWebpBytes(bytes))
        assertFalse(catalog.isCompleteWebpBytes(bytes.copyOf(15)))
        assertFalse(catalog.isCompleteWebpBytes(ByteArray(200)))
    }

    @Test fun unicodeToCodepointRoundTripsCommonAndZwjReactions() {
        assertEquals("1f44d", catalog.unicodeToCodepoint("\uD83D\uDC4D"))
        assertEquals("2764_fe0f", catalog.unicodeToCodepoint("\u2764\uFE0F"))
        assertEquals("2764", catalog.normalizeKey(catalog.unicodeToCodepoint("\u2764\uFE0F")))
        assertEquals("2764_fe0f_200d_1f525", catalog.unicodeToCodepoint("\u2764\uFE0F\u200D\uD83D\uDD25"))
        assertEquals("", catalog.unicodeToCodepoint("   "))
        assertEquals("\uD83D\uDD25", catalog.codepointToUnicode(catalog.unicodeToCodepoint("\uD83D\uDD25")))
    }

    @Test fun liveOfficialManifestFixtureWhenSupplied() {
        val path = System.getProperty("agclio.noto.manifest") ?: return
        val merged = requireNotNull(catalog.mergeWithOfficialManifest(File(path).readText()))
        assertTrue(merged.size >= 600)
        assertEquals(merged.size, merged.map { catalog.normalizeKey(it.codepoint) }.distinct().size)
        assertTrue(NotoAvatarCategory.entries.all { category -> merged.any { it.category == category } })
    }

    @Test
    fun trimDiskCacheFilesEvictsOldestUntilTarget() {
        val root = java.nio.file.Files.createTempDirectory("noto-cache-test").toFile()
        try {
            val animDir = java.io.File(root, "anim").apply { mkdirs() }
            val oldest = java.io.File(animDir, "1f600.webp").apply {
                writeBytes(ByteArray(60))
                setLastModified(1_000L)
            }
            val middle = java.io.File(animDir, "1f525.webp").apply {
                writeBytes(ByteArray(60))
                setLastModified(2_000L)
            }
            val newest = java.io.File(animDir, "1f680.webp").apply {
                writeBytes(ByteArray(60))
                setLastModified(3_000L)
            }

            val freed = TeamDotNotoAvatarCatalog.trimDiskCacheFiles(
                dirs = listOf(animDir),
                maxBytes = 150L,
                targetBytes = 100L,
            )

            assertEquals(120L, freed)
            assertFalse(oldest.exists())
            assertFalse(middle.exists())
            assertTrue(newest.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
