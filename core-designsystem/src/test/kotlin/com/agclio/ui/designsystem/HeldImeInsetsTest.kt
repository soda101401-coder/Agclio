package com.agclio.ui.designsystem

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Test

class HeldImeInsetsTest {
    private val density = Density(2f)
    private class FakeIme : WindowInsets {
        var bottom = 0
        override fun getBottom(density: Density) = bottom
        override fun getTop(density: Density) = 0
        override fun getLeft(density: Density, layoutDirection: LayoutDirection) = 0
        override fun getRight(density: Density, layoutDirection: LayoutDirection) = 0
    }

    @Test fun activeLayoutReadsCurrentPlatformFrameEvenBeforeHistoryCollectorRuns() {
        val live = FakeIme()
        val held = HeldImeInsets(live)
        held.update(0, isActive = true, hasFocusInside = false)
        for (frame in listOf(30, 80, 300, 180, 20, 0)) {
            live.bottom = frame
            assertEquals(frame, held.getBottom(density))
            held.update(frame, isActive = true, hasFocusInside = false)
        }
    }

    @Test fun coveredPageHoldsPreviousEdgeAndRapidReturnPreservesFocusPolicy() {
        val live = FakeIme()
        val held = HeldImeInsets(live)
        held.update(0, isActive = true, hasFocusInside = false)
        held.update(0, isActive = false, hasFocusInside = false)
        live.bottom = 320
        held.update(320, isActive = false, hasFocusInside = false)
        assertEquals(0, held.getBottom(density))
        held.update(320, isActive = true, hasFocusInside = false)
        assertEquals(0, held.getBottom(density))
        held.update(320, isActive = true, hasFocusInside = true)
        assertEquals(320, held.getBottom(density))
        live.bottom = 180
        held.update(180, isActive = false, hasFocusInside = false)
        live.bottom = 270
        held.update(270, isActive = false, hasFocusInside = false)
        assertEquals(180, held.getBottom(density))
        live.bottom = 0
        held.update(0, isActive = true, hasFocusInside = false)
        assertEquals(0, held.getBottom(density))
    }
}
