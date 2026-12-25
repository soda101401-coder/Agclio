package ai.antigem.data.agent.agy

import org.junit.Assert.*
import org.junit.Test

class AgyNativePluginManagerTest {
    @Test
    fun rejectsInvalidCliIdentifiers() {
        assertFalse(AgyNativePluginManager.validName("--help"))
        assertFalse(AgyNativePluginManager.validName("https://example.com/plugin"))
        assertFalse(AgyNativePluginManager.validName("sample@third-party"))
        assertTrue(AgyNativePluginManager.validQualifiedIdentifier("sample@third-party"))
    }

    @Test
    fun marketplaceDtoKeepsNativeIdAndSourceForInstall() {
        val item = ai.antigem.data.session.MarketplaceExtensionV2(
            id = "gcalendar", name = "Google Calendar", source = AgyPluginMarketplace.PARTNER.source,
            author = "Google LLC", logoUrl = "https://www.gstatic.com/a.svg",
            keywords = listOf("calendar", "workspace"),
        ).toAgyPlugin(AgyPluginMarketplace.PARTNER)
        assertEquals("gcalendar", item.name)
        assertEquals("Google Calendar", item.displayName)
        assertEquals("Google LLC", item.author)
        assertEquals(listOf("calendar", "workspace"), item.keywords)
        assertEquals(AgyPluginMarketplace.PARTNER, item.marketplace)
    }
}
