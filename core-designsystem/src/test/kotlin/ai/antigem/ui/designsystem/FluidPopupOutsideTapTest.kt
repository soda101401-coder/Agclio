package ai.antigem.ui.designsystem

import androidx.compose.ui.unit.IntOffset
import org.junit.Assert.assertEquals
import org.junit.Test

class FluidPopupOutsideTapTest {
    @Test fun nonFocusablePopupStillDismissesOnOutsideTap() {
        val entry = DsFluidPopupOverlayEntry(Any())
        var dismissed = 0
        entry.focusable = false
        entry.dismissOnOutsideTap = true
        entry.onDismissRequest = { dismissed++ }

        entry.dispatchOutsideTap(IntOffset.Zero)

        assertEquals(1, dismissed)
    }

    @Test fun carriedGestureAndSourceTapDoNotDismiss() {
        val entry = DsFluidPopupOverlayEntry(Any())
        var dismissed = 0
        entry.onDismissRequest = { dismissed++ }
        entry.dismissOnOutsideTap = false
        entry.dispatchOutsideTap(IntOffset.Zero)

        entry.dismissOnOutsideTap = true
        entry.onOutsideTap = { true }
        entry.dispatchOutsideTap(IntOffset.Zero)

        assertEquals(0, dismissed)
    }
}
