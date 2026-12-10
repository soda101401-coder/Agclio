package ai.antigem.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ComponentTransferProgressTest {
    @Test fun reportsOnlyRealProgress() {
        assertEquals(0.25f, componentTransferFraction(5, 20)!!, 0.001f)
        assertEquals(1f, componentTransferFraction(20, 20)!!, 0.001f)
    }

    @Test fun unknownOrInvalidTotalsNeverBecomePercentages() {
        assertNull(componentTransferFraction(null, null))
        assertNull(componentTransferFraction(100, null))
        assertNull(componentTransferFraction(0, 100))
        assertNull(componentTransferFraction(100, 0))
        assertNull(componentTransferFraction(200, 100))
        assertNull(componentTransferFraction(-1, 100))
    }
}
