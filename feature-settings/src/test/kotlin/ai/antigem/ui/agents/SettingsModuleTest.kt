package ai.antigem.ui.agents

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsModuleTest {
    @Test
    fun parseProfileAvatarModel_handlesBlankAndHttpUrls() {
        assertNull(parseProfileAvatarModel(null))
        assertNull(parseProfileAvatarModel("   "))
        assertEquals(
            "https://example.com/avatar.png",
            parseProfileAvatarModel("https://example.com/avatar.png")
        )
    }
}
