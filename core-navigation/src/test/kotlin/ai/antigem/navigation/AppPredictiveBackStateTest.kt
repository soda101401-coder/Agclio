package ai.antigem.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPredictiveBackStateTest {
    @Test
    fun disablingHostInvalidatesInFlightGestureAndClearsPreview() {
        val state = AppPredictiveBackState()
        val first = state.beginGesture()
        state.seek(0.6f)
        state.completion.floatValue = 0.2f
        state.invalidateGesture()
        assertFalse(state.ownsGesture(first))
        assertFalse(state.isPreviewActive)
        assertEquals(0f, state.value, 0.0001f)
        assertEquals(0f, state.completion.floatValue, 0.0001f)

        val next = state.beginGesture()
        assertTrue(state.ownsGesture(next))
        assertFalse(state.ownsGesture(first))
        state.seek(0.3f)
        val newer = state.beginGesture()
        assertFalse(state.ownsGesture(next))
        assertTrue(state.ownsGesture(newer))
        assertFalse(state.isPreviewActive)
    }

    @Test
    fun heldGestureCanReverseAndRestartWithoutUnmountingPreview() {
        val state = AppPredictiveBackState()
        state.seek(0f)
        assertFalse(state.isPreviewActive)
        for (fraction in listOf(0.15f, 0.58f, 0.95f, 1f, 0.72f, 0.32f, 0f, 0.24f, 0.8f, 0f)) {
            state.seek(fraction)
            assertEquals(fraction, state.value, 0.0001f)
            assertTrue(state.isPreviewActive)
        }
        state.direction.floatValue = -1f
        state.verticalDelta.floatValue = 35f
        state.completion.floatValue = 0.8f
        state.reset()
        assertEquals(1f, state.direction.floatValue, 0.0001f)
        assertEquals(0f, state.verticalDelta.floatValue, 0.0001f)
        assertEquals(0f, state.completion.floatValue, 0.0001f)
        assertEquals(0f, state.value, 0.0001f)
        assertFalse(state.isPreviewActive)
    }
}
