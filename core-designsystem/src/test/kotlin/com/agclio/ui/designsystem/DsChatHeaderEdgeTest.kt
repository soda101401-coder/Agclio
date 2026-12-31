package com.agclio.ui.designsystem

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DsChatHeaderEdgeTest {
    @Test fun lightChatUsesOnlyCanvasFadeEvenWithLiveBackdrop() {
        assertFalse(dsUseSampledEdgeBackdrop(DsEdge.Top, isDark = false, preferCanvasFadeInLight = true))
    }

    @Test fun darkChatKeepsProgressiveFrostedBackdrop() {
        assertTrue(dsUseSampledEdgeBackdrop(DsEdge.Top, isDark = true, preferCanvasFadeInLight = true))
    }

    @Test fun ordinaryHeadersAndBottomEdgeRetainExistingMaterial() {
        assertTrue(dsUseSampledEdgeBackdrop(DsEdge.Top, isDark = false, preferCanvasFadeInLight = false))
        assertTrue(dsUseSampledEdgeBackdrop(DsEdge.Bottom, isDark = false, preferCanvasFadeInLight = true))
    }
}
