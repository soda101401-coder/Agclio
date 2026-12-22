package ai.antigem.ui.designsystem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DsSurfaceRimAndSegmentedTest {
    @Test
    fun surfaceRimTiersKeepFloatingFullAndTactileRestrained() {
        val floating = dsSurfaceRimAlphaScale(DsSurfaceRimTier.FLOATING)
        val tactile = dsSurfaceRimAlphaScale(DsSurfaceRimTier.TACTILE)

        assertEquals(1f, floating, 0.0001f)
        assertTrue("TACTILE tier should be strictly lighter than FLOATING", tactile < floating)
        assertTrue("TACTILE tier should stay in a subtle 0.40..0.55 range (got $tactile)", tactile in 0.40f..0.55f)
    }

    @Test
    fun prismHairlineAlphasStayContinuousOnLightAndLitOnDark() {
        val lightFloating = dsPrismHairlineAlphas(isDark = false, isSolid = false, tier = DsSurfaceRimTier.FLOATING)
        assertEquals(0.25f, lightFloating.side, 0.0001f)
        assertEquals(0.15f, lightFloating.corner, 0.0001f)
        assertEquals(0.09f, lightFloating.flat, 0.0001f)

        val lightTactile = dsPrismHairlineAlphas(isDark = false, isSolid = true, tier = DsSurfaceRimTier.TACTILE)
        assertTrue("Light tactile flat hairline should remain legible (> 0.03)", lightTactile.flat > 0.03f)
        assertTrue("Light tactile side should stay lighter than floating", lightTactile.side < lightFloating.side)

        val darkFloating = dsPrismHairlineAlphas(isDark = true, isSolid = false, tier = DsSurfaceRimTier.FLOATING)
        assertTrue("Dark floating corners should catch specular light", darkFloating.corner > darkFloating.side)
        assertTrue("Dark floating flat edge should remain visible", darkFloating.flat >= 0.08f)
    }

    @Test
    fun grabOffsetOnlyAppliesWhenPressingSelectedIndicator() {
        val offCenterGrab = dsSegmentedGrabOffsetX(
            downX = 132f,
            pillCenterX = 100f,
            pressedIndicator = true,
        )
        assertEquals(32f, offCenterGrab, 0.0001f)

        val unselectedPress = dsSegmentedGrabOffsetX(
            downX = 240f,
            pillCenterX = 100f,
            pressedIndicator = false,
        )
        assertEquals(0f, unselectedPress, 0.0001f)
    }

    @Test
    fun grabDragPreservesFingerOffsetWithoutSnappingToFingerCenter() {
        val startInsetPx = 12f
        val pillCenterX = 100f
        val downPointerX = startInsetPx + 130f // pressed 30px to the right of pill center
        val grabOffsetX = dsSegmentedGrabOffsetX(
            downX = downPointerX - startInsetPx,
            pillCenterX = pillCenterX,
            pressedIndicator = true,
        )

        // At touch-down, pill center remains at 100f (no jump)
        assertEquals(
            100f,
            dsSegmentedGrabDragX(downPointerX, startInsetPx, grabOffsetX),
            0.0001f,
        )
        // Moving pointer +15px moves pill center by exactly +15px to 115f
        assertEquals(
            115f,
            dsSegmentedGrabDragX(downPointerX + 15f, startInsetPx, grabOffsetX),
            0.0001f,
        )
    }
}
