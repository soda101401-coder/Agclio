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
    fun nativeInventoryToleratesLeadingStderrWarningsAndAnsiCodes() {
        val noisy = "proot warning: can't sanitize binding\n\u001B[33mnotice\u001B[0m\n" +
            "[{\"name\":\"gdocs\",\"enabled\":true,\"version\":\"1.0.0\"}]\n"
        val plugins = parseNativePlugins(noisy)
        assertEquals(1, plugins.size)
        assertEquals("gdocs", plugins.single().name)
        assertEquals(true, plugins.single().enabled)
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

    @Test
    fun mutationsRequireNativeStateForTheExactPlugin() {
        val official = "sample@antigravity-plugins-official"
        val partner = "sample@antigravity-plugins-partners"
        fun confirmed(json: String, target: String, action: String) =
            agyNativePluginChangeConfirmed(parseNativePlugins(json), target, action)
        val twoSources = """[{"name":"$official","enabled":true},{"name":"$partner","enabled":false}]"""
        assertTrue(confirmed(twoSources, official, "enable"))
        assertFalse(confirmed(twoSources, partner, "enable"))
        assertTrue(confirmed(twoSources, partner, "disable"))
        assertFalse(confirmed(twoSources, official, "disable"))
        assertFalse(confirmed(twoSources, "sample", "enable"))

        val unknown = """[{"name":"$official"}]"""
        val admin = """[{"name":"$official","enabled":true,"disabledByAdmin":true}]"""
        assertFalse(confirmed(unknown, official, "enable"))
        assertFalse(confirmed(unknown, official, "disable"))
        assertFalse(confirmed(admin, official, "disable"))
        assertFalse(confirmed(admin, official, "enable"))
        assertFalse(confirmed("[]", official, "disable"))

        assertTrue(confirmed("""[{"name":"$partner"}]""", official, "uninstall"))
        assertFalse(confirmed("""[{"name":"sample"}]""", official, "uninstall"))
        assertFalse(confirmed(twoSources, official, "uninstall"))
        assertFalse(confirmed(twoSources, "sample", "uninstall"))
        assertTrue(confirmed("[]", "sample", "uninstall"))
    }

    @Test
    fun marketplaceCatalogParsesOfficialEntriesAndFiltersInvalidNames() {
        val items = parseMarketplaceCatalog("""
            {"name":"antigravity-plugins-official","plugins":[
              {"name":"gcalendar","displayName":"Google Calendar","version":"1.0.0",
               "description":"Calendar integration","logo":"https://www.gstatic.com/a.svg",
               "author":{"name":"Google LLC"},"keywords":["calendar","workspace"]},
              {"name":"../bad","displayName":"Bad"}
            ]}
        """, AgyPluginMarketplace.GOOGLE)
        val item = items.single()
        assertEquals("gcalendar", item.name)
        assertEquals("Google Calendar", item.displayName)
        assertEquals("Google LLC", item.author)
        assertEquals(listOf("calendar", "workspace"), item.keywords)
        assertEquals(AgyPluginMarketplace.GOOGLE, item.marketplace)
    }
}
