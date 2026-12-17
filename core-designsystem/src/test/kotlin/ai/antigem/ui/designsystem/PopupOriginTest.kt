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
}
