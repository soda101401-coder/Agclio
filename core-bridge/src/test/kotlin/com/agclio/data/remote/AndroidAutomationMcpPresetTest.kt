package com.agclio.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidAutomationMcpPresetTest {
    @Test fun onlyAnActiveLocalBridgeGetsAnAndroidPreset() {
        assertNull(AndroidAutomationMcpPreset.forListener(null, "fixture-device"))
        assertNull(AndroidAutomationMcpPreset.forListener(0, "fixture-device"))
        assertNull(AndroidAutomationMcpPreset.forListener(20817, ""))
    }

    @Test fun useTheActualPortAndOnlyAndroidDeviceIdentity() {
        val preset = requireNotNull(AndroidAutomationMcpPreset.forListener(20817, "fixture-device"))
        assertEquals("http://127.0.0.1:20817/android", preset.url)
        assertEquals(mapOf("X-Device-Id" to "fixture-device"), preset.headers)
    }
    @Test fun legacyDiscoveryDoesNotAdvertiseIndependentDisplayOrSuggestFallback() {
        val shared = com.agclio.data.automation.AndroidAutomation.INSTRUCTIONS
        val legacy = AndroidAutomationMcpPreset.legacyInstructions(shared)
        assertTrue(legacy.contains("main display only"))
        assertTrue(legacy.contains("does not support the independent display"))
        assertTrue(legacy.contains("Never substitute shell, ADB, Shizuku input, or main-screen actions"))
        assertFalse(legacy.contains("required first when the secondary display is empty"))
        assertTrue(shared.contains("required first when the secondary display is empty"))
        val desc = "Screenshot of the selected display as an image."
        assertEquals("Main-display compatibility only. $desc", AndroidAutomationMcpPreset.legacyToolDescription(desc))
    }

    @Test fun oldPresetMustBelongToThisPhone() {
        val live = requireNotNull(AndroidAutomationMcpPreset.forListener(20817, "fixture-device"))
        val oldUrl = "http://127.0.0.1:20816/android"
        assertTrue(live.hasOldAddress(oldUrl, mapOf("x-device-id" to "fixture-device")))
        assertFalse(live.hasOldAddress(live.url, live.headers))
        assertFalse(live.hasOldAddress(oldUrl, mapOf("X-Device-Id" to "other-device")))
        assertFalse(live.hasOldAddress("https://example.invalid:20816/android", live.headers))
        assertFalse(live.hasOldAddress(oldUrl, live.headers + ("Authorization" to "fixture")))
    }
}
