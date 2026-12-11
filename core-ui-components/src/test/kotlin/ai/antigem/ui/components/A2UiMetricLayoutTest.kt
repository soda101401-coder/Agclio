package ai.antigem.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class A2UiMetricLayoutTest {
    @Test fun wideCardPreservesExistingColumnPreference() {
        assertEquals(3, a2UiMetricColumns(3, 360f, 1f))
        assertEquals(2, a2UiMetricColumns(4, 360f, 1f))
        assertEquals(1, a2UiMetricColumns(1, 360f, 1f))
    }

    @Test fun narrowCardsAndLargeTextUseFewerColumns() {
        assertEquals(2, a2UiMetricColumns(3, 262f, 1f))
        assertEquals(1, a2UiMetricColumns(3, 262f, 2f))
    }
}
