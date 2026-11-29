package ai.antigem.data.agent.agy

import org.junit.Assert.*
import org.junit.Test

class AgyNativePluginManagerTest {
    @Test
    fun officialInventoryRetainsNativeComponents() {
        val plugins = parseNativePlugins("""
            [{"name":"firebase","enabled":true,"version":"1.0.3",
              "source":"antigravity-plugins-official","path":"/home/user/.gemini/config/plugins/firebase",
              "skills":["firebase-basics"],"agents":["firebase"],"rules":["example"],
              "mcpServers":["firebase"],"hooks":["post-tool"]}]
        """)
        val plugin = plugins.single()
        assertEquals("firebase", plugin.name)
        assertEquals(true, plugin.enabled)
        assertEquals("antigravity-plugins-official", plugin.source)
        assertEquals(listOf("firebase-basics"), plugin.components["skills"])
        assertEquals(listOf("post-tool"), plugin.components["hooks"])
    }

    @Test
    fun absentStateIsNotInventedAndBadInventoryFails() {
        assertNull(parseNativePlugins("""[{"name":"sample"}]""").single().enabled)
        assertTrue(parseNativePlugins("[]").isEmpty())
        assertTrue(runCatching { parseNativePlugins("CLI failed") }.isFailure)
        assertTrue(runCatching { parseNativePlugins("""[{"name":"sample"},{"name":"sample"}]""") }.isFailure)
        assertFalse(AgyNativePluginManager.validName("--help"))
        assertFalse(AgyNativePluginManager.validName("https://example.com/plugin"))
        assertFalse(AgyNativePluginManager.validName("sample@third-party"))
    }
}
