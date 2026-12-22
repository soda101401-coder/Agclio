package ai.antigem.ui.designsystem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DsSurfaceRimAndSegmentedTest {
    @Test
    fun surfaceRimTiersKeepFloatingFullAndTactileCrisp() {
        val floating = dsSurfaceRimAlphaScale(DsSurfaceRimTier.FLOATING)
        val tactile = dsSurfaceRimAlphaScale(DsSurfaceRimTier.TACTILE)

        assertEquals(1f, floating, 0.0001f)
        assertTrue("TACTILE tier should be strictly lighter than FLOATING", tactile < floating)
        assertTrue("TACTILE tier should stay in a crisp 0.65..0.80 range (got $tactile)", tactile in 0.65f..0.80f)
    }

    @Test
    fun prismHairlineAlphasAreUnifiedAcrossMaterialModes() {
        val lightFloating = dsPrismHairlineAlphas(isDark = false, isSolid = false, tier = DsSurfaceRimTier.FLOATING)
        val lightFloatingSolid = dsPrismHairlineAlphas(isDark = false, isSolid = true, tier = DsSurfaceRimTier.FLOATING)
        assertEquals(lightFloating, lightFloatingSolid)
        assertEquals(0.28f, lightFloating.side, 0.0001f)
        assertEquals(0.18f, lightFloating.corner, 0.0001f)
        assertEquals(0.11f, lightFloating.flat, 0.0001f)

        val lightTactile = dsPrismHairlineAlphas(isDark = false, isSolid = true, tier = DsSurfaceRimTier.TACTILE)
        val lightTactileGlass = dsPrismHairlineAlphas(isDark = false, isSolid = false, tier = DsSurfaceRimTier.TACTILE)
        assertEquals(lightTactile, lightTactileGlass)
        assertTrue("Light tactile flat hairline should remain crisp on white (> 0.07)", lightTactile.flat > 0.07f)
        assertTrue("Light tactile side should stay lighter than floating", lightTactile.side < lightFloating.side)

        val darkFloating = dsPrismHairlineAlphas(isDark = true, isSolid = false, tier = DsSurfaceRimTier.FLOATING)
        val darkFloatingSolid = dsPrismHairlineAlphas(isDark = true, isSolid = true, tier = DsSurfaceRimTier.FLOATING)
        assertEquals(darkFloating, darkFloatingSolid)
        assertTrue("Dark floating corners should catch specular light", darkFloating.corner > darkFloating.side)
        assertTrue("Dark floating flat edge should remain visible", darkFloating.flat >= 0.09f)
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
