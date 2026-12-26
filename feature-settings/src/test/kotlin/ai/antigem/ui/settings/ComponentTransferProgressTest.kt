package ai.antigem.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ComponentTransferProgressTest {
    @Test fun batchContinuesAcrossFilesAndUnknownLengths() {
        assertEquals(0.25f, componentBatchFraction(1, 4, 1f)!!, 0.001f)
        assertEquals(0.25f, componentBatchFraction(2, 4, null)!!, 0.001f)
        assertEquals(0.375f, componentBatchFraction(2, 4, 0.5f)!!, 0.001f)
        assertEquals(1f, componentBatchFraction(4, 4, 1f)!!, 0.001f)
        assertNull(componentBatchFraction(1, 1, 0f))
        assertNull(componentBatchFraction(0, 0, null))
    }

    @Test fun reportsOnlyRealProgress() {
        assertEquals(0f, componentTransferFraction(0, 100)!!, 0.001f)
        assertEquals(0.25f, componentTransferFraction(5, 20)!!, 0.001f)
        assertEquals(1f, componentTransferFraction(20, 20)!!, 0.001f)
    }

    @Test fun unknownOrInvalidTotalsNeverBecomePercentages() {
        assertNull(componentTransferFraction(null, null))
        assertNull(componentTransferFraction(100, null))
        assertNull(componentTransferFraction(0, 0))
        assertNull(componentTransferFraction(100, 0))
        assertNull(componentTransferFraction(200, 100))
        assertNull(componentTransferFraction(-1, 100))
    }
}
