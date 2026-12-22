package ai.antigem.ui.designsystem

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PopupOriginTest {
    @Test
    fun jellyDockingAccountsForTheInsetAndForAnAnchorOutsideTheWindowLayer() {
        val target = popupMorphTarget(
            anchor = IntRect(12, 240, 52, 276),
            offset = IntOffset(0, 20),
            size = IntSize(220, 200),
            inset = 10,
        )!!
        assertEquals(0.20f, target.closedScaleX, 0.001f)
        assertEquals(0.20f, target.closedScaleY, 0.001f)
        val pivotX = target.origin.pivotFractionX * 220
        val pivotY = target.origin.pivotFractionY * 200
        assertEquals(32f, pivotX + (110 - pivotX) * target.closedScaleX + target.closedShiftX, 0.001f)
        val dockedCenterY = 20 + pivotY + (100 - pivotY) * target.closedScaleY + target.closedShiftY
        assertEquals(202f, dockedCenterY, 0.001f) // Bottom edge touches the Popup window at 220px.
    }

    @Test
    fun dockingWaitsForMeasuredContentAndNeverGrowsPastThePopupSize() {
        assertNull(popupMorphTarget(IntRect(0, 0, 40, 40), IntOffset.Zero, IntSize(20, 20), 10))
        val target = popupMorphTarget(IntRect(0, 0, 40, 40), IntOffset.Zero, IntSize(30, 30), 5)!!
        assertEquals(1f, target.closedScaleX, 0f)
        assertEquals(1f, target.closedScaleY, 0f)
    }

    @Test fun leftWorkspaceAndRightPlanUseClampedWindowPlacement() {
        val panel = IntSize(400, 520)
        val workspace = popupAnchorOrigin(IntRect(20, 800, 180, 844), IntOffset(0, 298), panel)!!
        val plan = popupAnchorOrigin(IntRect(360, 800, 440, 844), IntOffset(60, 298), panel)!!
        assertEquals(.25f, workspace.pivotFractionX, .0001f)
        assertEquals(1f, workspace.pivotFractionY, .0001f)
        assertEquals(.85f, plan.pivotFractionX, .0001f)
        assertEquals(1f, plan.pivotFractionY, .0001f)
    }

    @Test fun separateButtonsAtSamePlacementHaveDistinctOrigins() {
        val panel = IntSize(400, 520)
        val offset = IntOffset(10, 50)
        val runtime = popupAnchorOrigin(IntRect(30, 552, 62, 584), offset, panel)!!
        val project = popupAnchorOrigin(IntRect(62, 552, 222, 584), offset, panel)!!
        assertEquals(.09f, runtime.pivotFractionX, .0001f)
        assertEquals(.33f, project.pivotFractionX, .0001f)
        assertEquals(518f / 520f, project.pivotFractionY, .0001f)
    }

    @Test fun offscreenAnchorIsProjectedAndZeroSizeWaitsForLayout() {
        val anchor = IntRect(-40, -60, -10, -20)
        val projected = popupAnchorOrigin(anchor, IntOffset.Zero, IntSize(200, 100))!!
        assertEquals(0f, projected.pivotFractionX, 0f)
        assertEquals(0f, projected.pivotFractionY, 0f)
        assertNull(popupAnchorOrigin(anchor, IntOffset.Zero, IntSize(0, 100)))
        assertNull(popupAnchorOrigin(anchor, IntOffset.Zero, IntSize(20, 0)))
    }

    @Test fun containerTransformCoversCornersAndCenteredAnchorsWithoutDrift() {
        val inset = 10
        val size = IntSize(220, 260) // card is 200x240

        // Top-right button: alignX=1, alignY=0
        val topRight = popupContainerBounds(
            anchor = IntRect(168, 10, 210, 52),
            offset = IntOffset(0, 0),
            size = size,
            inset = inset,
        )!!
        assertEquals(1f, topRight.alignX, 0.001f)
        assertEquals(0f, topRight.alignY, 0.001f)
        val trMid = popupContainerFrame(topRight, progress = 0.5f, openRadiusPx = 22f)
        assertEquals(200f, trMid.left + trMid.width, 0.01f) // Right edge stays 100% locked
        assertEquals(0f, trMid.top, 0.01f) // Top edge stays 100% locked

        // Top-center button: alignX=0.5, alignY=0
        val topCenter = popupContainerBounds(
            anchor = IntRect(70, 10, 150, 50),
            offset = IntOffset(0, 0),
            size = size,
            inset = inset,
        )!!
        assertEquals(0.5f, topCenter.alignX, 0.001f)
        assertEquals(0f, topCenter.alignY, 0.001f)
        val tcMid = popupContainerFrame(topCenter, progress = 0.5f, openRadiusPx = 22f)
        assertEquals(100f, tcMid.left + tcMid.width / 2f, 0.01f) // Horizontal center stays 100% locked
        assertEquals(0f, tcMid.top, 0.01f)

        // Dead-center button: alignX=0.5, alignY=0.5
        val deadCenter = popupContainerBounds(
            anchor = IntRect(70, 110, 150, 150),
            offset = IntOffset(0, 0),
            size = size,
            inset = inset,
        )!!
        assertEquals(0.5f, deadCenter.alignX, 0.001f)
        assertEquals(0.5f, deadCenter.alignY, 0.001f)
        val dcMid = popupContainerFrame(deadCenter, progress = 0.5f, openRadiusPx = 22f)
        assertEquals(100f, dcMid.left + dcMid.width / 2f, 0.01f)
        assertEquals(120f, dcMid.top + dcMid.height / 2f, 0.01f)

        // Bottom-center button: alignX=0.5, alignY=1
        val bottomCenter = popupContainerBounds(
            anchor = IntRect(70, 210, 150, 250),
            offset = IntOffset(0, 0),
            size = size,
            inset = inset,
        )!!
        assertEquals(0.5f, bottomCenter.alignX, 0.001f)
        assertEquals(1f, bottomCenter.alignY, 0.001f)
        val bcStart = popupContainerFrame(bottomCenter, progress = 0f, openRadiusPx = 22f)
        assertEquals(80f, bcStart.width, 0.01f)
        assertEquals(40f, bcStart.height, 0.01f)
        assertEquals(20f, bcStart.radius, 0.01f) // Exact pill/circle radius at p=0
        val bcEnd = popupContainerFrame(bottomCenter, progress = 1f, openRadiusPx = 22f)
        assertEquals(200f, bcEnd.width, 0.01f)
        assertEquals(240f, bcEnd.height, 0.01f)
        assertEquals(22f, bcEnd.radius, 0.01f)
    }

    @Test fun dualAxisDropletFrameMorphsIndependentlyAndPreservesOvershoot() {
        val bounds = popupContainerBounds(
            anchor = IntRect(160, 10, 210, 50),
            offset = IntOffset(0, 0),
            size = IntSize(220, 260),
            inset = 10,
        )!!
        val frame = popupContainerFrame(bounds, progressX = 0.8f, progressY = 0.4f, openRadiusPx = 22f)
        // Width leads height when progressX > progressY
        val expectedWidth = bounds.anchorWidth + (bounds.cardWidth - bounds.anchorWidth) * 0.8f
        val expectedHeight = bounds.anchorHeight + (bounds.cardHeight - bounds.anchorHeight) * 0.4f
        assertEquals(expectedWidth, frame.width, 0.01f)
        assertEquals(expectedHeight, frame.height, 0.01f)
        // Underdamped overshoot past 1.0 produces scale > 1.0 instead of clamping flat
        assertEquals(1f, popupContainerOvershootScale(0.95f), 0.0001f)
        assertEquals(1f, popupContainerOvershootScale(1.0f), 0.0001f)
        val over = popupContainerOvershootScale(1.06f)
        org.junit.Assert.assertTrue(over > 1.02f && over <= 1.07f)
    }

    @Test fun dropletMomentumArcsMidFlightAndLandsAtZeroOnEndpoints() {
        val topBounds = popupContainerBounds(
            anchor = IntRect(70, 10, 150, 50),
            offset = IntOffset(0, 0),
            size = IntSize(220, 260),
            inset = 10,
        )!!
        assertEquals(0f, popupDropletMomentumY(topBounds, progressY = 0f, maxDipPx = 48f), 0.0001f)
        assertEquals(0f, popupDropletMomentumY(topBounds, progressY = 1f, maxDipPx = 48f), 0.0001f)
        val topMid = popupDropletMomentumY(topBounds, progressY = 0.5f, maxDipPx = 48f)
        val topOvershoot = popupDropletMomentumY(topBounds, progressY = 1.05f, maxDipPx = 48f)
        org.junit.Assert.assertTrue("Top-anchored popup should surge downward mid-flight", topMid > 0f)
        org.junit.Assert.assertTrue("Top-anchored popup should continue downward on spring overshoot", topOvershoot > 0f)

        val bottomBounds = popupContainerBounds(
            anchor = IntRect(70, 210, 150, 250),
            offset = IntOffset(0, 0),
            size = IntSize(220, 260),
            inset = 10,
        )!!
        val bottomMid = popupDropletMomentumY(bottomBounds, progressY = 0.5f, maxDipPx = 48f)
        org.junit.Assert.assertTrue("Bottom-anchored popup should surge upward mid-flight", bottomMid < 0f)

        val centerBounds = popupContainerBounds(
            anchor = IntRect(70, 110, 150, 150),
            offset = IntOffset(0, 0),
            size = IntSize(220, 260),
            inset = 10,
        )!!
        assertEquals(0f, popupDropletMomentumY(centerBounds, progressY = 0.5f, maxDipPx = 48f), 0.0001f)
    }

    @Test fun riseAndFallPeaksAtOneAtPeakTime() {
        assertEquals(0f, ai.antigem.theme.Ios27Motion.riseAndFall(0f, 0.098f, 3.3f), 0.0001f)
        assertEquals(1f, ai.antigem.theme.Ios27Motion.riseAndFall(0.098f, 0.098f, 3.3f), 0.0001f)
        val after = ai.antigem.theme.Ios27Motion.riseAndFall(0.25f, 0.098f, 3.3f)
        org.junit.Assert.assertTrue(after > 0f && after < 0.5f)
    }
}
