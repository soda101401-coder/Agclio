package ai.antigem.data.preferences

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerGlowPrefsTest {

    @Test
    fun config_resolvesPresetsAndDisabledState() {
        val defaultCfg = ComposerGlowConfig()
        assertTrue(defaultCfg.isEnabled)
        assertEquals(ComposerGlowPrefs.defaultPalette.argbColors, defaultCfg.resolvedArgbColors())

        val auroraCfg = ComposerGlowConfig(presetId = ComposerGlowPrefs.PRESET_AURORA)
        assertTrue(auroraCfg.isEnabled)
        assertEquals(4, auroraCfg.resolvedArgbColors().size)

        val offCfg = ComposerGlowConfig(presetId = ComposerGlowPrefs.PRESET_OFF)
        assertFalse(offCfg.isEnabled)
        assertTrue(offCfg.resolvedArgbColors().isEmpty())
    }

    @Test
    fun config_supportsCustomMultiColorStopsAndRoundTripEncoding() {
        val custom = listOf(0xFFFF6B6BL, 0xFF4ECDC4L, 0xFF45B7D1L)
        val encoded = ComposerGlowPrefs.encodeCustomColors(custom)
        assertEquals(custom, ComposerGlowPrefs.parseCustomColors(encoded))

        val customCfg = ComposerGlowConfig(
            presetId = ComposerGlowPrefs.PRESET_CUSTOM,
            customArgbColors = custom
        )
        assertTrue(customCfg.isEnabled)
        assertEquals(custom, customCfg.resolvedArgbColors())
    }
}
