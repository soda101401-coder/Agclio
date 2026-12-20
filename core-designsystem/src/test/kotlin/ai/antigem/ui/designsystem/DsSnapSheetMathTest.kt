package ai.antigem.ui.designsystem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DsSnapSheetMathTest {
    @Test
    fun computeLaunch_dropsVelocityAwayFromTarget() {
        val launch = DsSnapSheetMath.computeLaunch(distance = 300f, velocity = -800f, overshoots = true)
        assertEquals(0f, launch.velocity, 0.001f)
        assertEquals(1f, launch.dampingRatio, 0.001f)
    }

    @Test
    fun computeLaunch_overshootsOnFastThrowTowardTarget() {
        val launch = DsSnapSheetMath.computeLaunch(distance = 200f, velocity = 2500f, overshoots = true)
        assertTrue(launch.velocity > 0f)
        assertEquals(DsSnapSheetMath.THROWN_DAMPING_RATIO, launch.dampingRatio, 0.001f)
    }

    @Test
    fun computeLaunch_presentationNeverOvershoots() {
        val launch = DsSnapSheetMath.computeLaunch(distance = 1f, velocity = 50f, overshoots = false)
        assertEquals(1f, launch.dampingRatio, 0.001f)
        assertEquals(DsSnapSheetMath.SPRING_OMEGA, launch.velocity, 0.01f)
    }

    @Test
    fun scaleAndCompensatedHeight_produceExactEqualThreeSideInset() {
        val widthPx = 1200f
        val sheetPx = 1400f
        val insetPx = 24f // 8dp at 3x density
        val floatFactor = 1f
        val scale = DsSnapSheetMath.scaleAt(floatFactor, widthPx, insetPx)
        // Left & right inset = widthPx * (1 - scale) / 2 = 24px
        assertEquals(insetPx, widthPx * (1f - scale) / 2f, 0.01f)
        // Rendered bottom inset = sheetPx - (compensatedHeight * scale) = 24px
        val layoutH = DsSnapSheetMath.compensatedHeight(
            sheetPx = sheetPx,
            belowPx = 0f,
            stackedPeekPx = 30f,
            cover = 0f,
            floatInsetPx = insetPx,
            floatFactor = floatFactor,
            totalScale = scale,
        )
        assertEquals(insetPx, sheetPx - layoutH * scale, 0.01f)
    }

    @Test
    fun adaptiveCorners_handlesRoundedAndSquareDisplays() {
        // Rounded phone (display corner 44dp > 38dp max)
        val roundedFloat = DsSnapSheetMath.adaptiveCornerRadiiPx(132f, 132f, 132f, 132f, 114f, 84f, 1f)
        assertEquals(114f, roundedFloat.topStart, 0.01f)
        assertEquals(114f, roundedFloat.bottomStart, 0.01f)

        val roundedFull = DsSnapSheetMath.adaptiveCornerRadiiPx(132f, 132f, 132f, 132f, 114f, 84f, 0f)
        assertEquals(114f, roundedFull.bottomStart, 0.01f)

        // Square phone (display corner 0dp)
        val squareFloat = DsSnapSheetMath.adaptiveCornerRadiiPx(0f, 0f, 0f, 0f, 114f, 84f, 1f)
        assertEquals(84f, squareFloat.topStart, 0.01f)
        assertEquals(84f, squareFloat.bottomStart, 0.01f)

        val squareFull = DsSnapSheetMath.adaptiveCornerRadiiPx(0f, 0f, 0f, 0f, 114f, 84f, 0f)
        assertEquals(84f, squareFull.topStart, 0.01f)
        assertEquals(0f, squareFull.bottomStart, 0.01f)
    }

    @Test
    fun projectedTargetIndex_respectsFastFlingAndDismissible() {
        val stops = listOf(1000f, 1800f)
        // Upward flick from 1100px at +4000px/s -> projected 1496px -> nearest 1800f (index 1)
        assertEquals(1, DsSnapSheetMath.projectedTargetIndex(1100f, 4000f, stops, 0f, true))
        // Downward flick from 600px at -3000px/s -> projected 303px -> nearest 0 (dismiss = -1)
        assertEquals(-1, DsSnapSheetMath.projectedTargetIndex(600f, -3000f, stops, 0f, true))
        // Same downward flick when not dismissible -> snaps back to detent 0
        assertEquals(0, DsSnapSheetMath.projectedTargetIndex(600f, -3000f, stops, 0f, false))
    }

    @Test
    fun rubberBand_roundTripAndAsymptote() {
        val extent = 300f
        val stretched = DsSnapSheetMath.rubberBand(200f, extent)
        assertTrue(stretched in 0f..extent)
        val back = DsSnapSheetMath.overshootOf(stretched, extent)
        assertEquals(200f, back, 0.1f)
    }

    @Test
    fun computeStopsPx_enforcesFlClashDetentFloorAndTiers() {
        val available = 1000f
        val medium = available * DsSnapSheetMath.DETENT_MEDIUM
        val large = available * DsSnapSheetMath.DETENT_LARGE

        assertEquals(listOf(medium), DsSnapSheetMath.computeStopsPx(250f, available))
        assertEquals(listOf(medium), DsSnapSheetMath.computeStopsPx(0f, available))
        assertEquals(listOf(medium, 700f), DsSnapSheetMath.computeStopsPx(700f, available))
        assertEquals(listOf(medium, large), DsSnapSheetMath.computeStopsPx(1200f, available))
    }

    @Test
    fun computeStopsPx_absorbsBlankSpaceOnKeyboardOpen() {
        val available = 1000f
        val stackedPeek = 30f
        val peakEase = 360f
        val fit = 250f

        val smallImeStops = DsSnapSheetMath.computeStopsPx(
            measuredContentPx = fit,
            availablePx = available,
            stackedPeekPx = stackedPeek,
            imePx = 100f,
            peakEasePx = peakEase,
        )
        assertEquals(1, smallImeStops.size)
        assertEquals(562.5f - 100f, smallImeStops[0], 0.5f)

        val largeImeStops = DsSnapSheetMath.computeStopsPx(
            measuredContentPx = fit,
            availablePx = available,
            stackedPeekPx = stackedPeek,
            imePx = 400f,
            peakEasePx = peakEase,
        )
        assertEquals(1, largeImeStops.size)
        assertTrue(largeImeStops[0] >= fit)
    }

    @Test
    fun reachAndFloatFactor_alwaysMeasuredAgainstMediumAndTallest() {
        val medium = 562.5f
        val tallest = 900f
        val shortReach = DsSnapSheetMath.reach(medium, medium, tallest)
        assertEquals(0f, shortReach, 0.001f)
        assertEquals(1f, DsSnapSheetMath.floatFactor(shortReach, imePx = 0f, keyboardUnfloatPx = 360f), 0.001f)

        val midReach = DsSnapSheetMath.reach(700f, medium, tallest)
        assertTrue(midReach in 0.35f..0.45f)
        assertTrue(DsSnapSheetMath.floatFactor(midReach, imePx = 0f, keyboardUnfloatPx = 360f) > 0.5f)

        assertEquals(0f, DsSnapSheetMath.floatFactor(1f, imePx = 0f, keyboardUnfloatPx = 360f), 0.001f)
        assertEquals(0f, DsSnapSheetMath.floatFactor(shortReach, imePx = 360f, keyboardUnfloatPx = 360f), 0.001f)
    }
}
