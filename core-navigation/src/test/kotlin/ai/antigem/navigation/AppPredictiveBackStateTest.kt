package ai.antigem.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPredictiveBackStateTest {
    @Test
    fun heldGestureCanReverseAcrossHandoffAndRestartWithoutUnmountingPreview() {
        val state = AppPredictiveBackState()
        state.seek(0f)
        assertFalse(state.isPreviewActive)
        for (fraction in listOf(0.15f, 0.58f, 0.95f, 1f, 0.72f, 0.32f, 0f, 0.24f, 0.8f, 0f)) {
            state.seek(fraction)
            assertEquals(fraction, state.value, 0.0001f)
            assertTrue(state.isPreviewActive)
        }
        state.reset()
        assertEquals(0f, state.value, 0.0001f)
        assertFalse(state.isPreviewActive)
    }
}
