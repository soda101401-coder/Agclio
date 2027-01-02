package com.agclio.data.memory

import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryExtractionModeTest {
    @Test fun retiredCloudAndLegacyMissingModeNeverEnableAutomaticExtraction() {
        // Before the explicit mode was introduced, auto_extract_enabled=true
        // meant cloud. An absent mode and old cloud must both map to basic mode.
        assertEquals("off", normalizeMemoryExtractionMode(null))
        assertEquals("off", normalizeMemoryExtractionMode("cloud"))
        assertEquals("off", normalizeMemoryExtractionMode(""))
        assertEquals("off", normalizeMemoryExtractionMode("unexpected"))
    }

    @Test fun supportedSelectionsKeepTheirExistingMeaning() {
        assertEquals("off", normalizeMemoryExtractionMode("off"))
        assertEquals("opencode", normalizeMemoryExtractionMode("opencode"))
        assertEquals("local", normalizeMemoryExtractionMode("local"))
    }
}
