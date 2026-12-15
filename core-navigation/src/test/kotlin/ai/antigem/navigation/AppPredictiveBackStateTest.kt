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
        state.seekVisual(0.6f)
        state.completion.floatValue = 0.2f
        state.invalidateGesture()
        assertFalse(state.ownsGesture(first))
        assertFalse(state.isPreviewActive)
        assertEquals(0f, state.value, 0.0001f)
        assertEquals(0f, state.completion.floatValue, 0.0001f)

        val next = state.beginGesture()
        assertTrue(state.ownsGesture(next))
        assertFalse(state.ownsGesture(first))
        state.seekVisual(0.3f)
        val newer = state.beginGesture()
        assertFalse(state.ownsGesture(next))
        assertTrue(state.ownsGesture(newer))
        assertTrue(state.isPreviewActive)
        assertEquals(0.3f, state.value, 0.0001f)
    }

    @Test
    fun heldGestureCanReverseAndRestartWithoutUnmountingPreview() {
        val state = AppPredictiveBackState()
        state.seekVisual(0f)
        assertFalse(state.isPreviewActive)
        for (fraction in listOf(0.15f, 0.58f, 0.95f, 1f, 0.72f, 0.32f, 0f, 0.24f, 0.8f, 0f)) {
            state.seekVisual(fraction)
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

    @Test
    fun releaseOnlyMovesForwardAndNeverDipsAgain() {
        val state = AppPredictiveBackState()
        state.seekVisual(PageBackMotion.visual(0.3f))
        val scale = state.previewScale
        val initial = state.foregroundTravel
        for (speed in listOf(-2f, 0f, 1f, 5f, 40f)) {
            val spec = PageBackMotion.release(initial, speed)
            var last = initial
            for (i in 0..120) {
                state.completion.floatValue = spec.easing.transform(i / 120f)
                assertTrue(state.foregroundTravel >= last - 0.00001f)
                assertEquals(scale, state.previewScale, 0.00001f)
                last = state.foregroundTravel
            }
            assertEquals(1f, last, 0.00001f)
        }
    }

    @Test
    fun noSampleBackMountsPreviewAndHeldCommitCannotFlashBack() {
        val state = AppPredictiveBackState()
        state.beginGesture()
        state.startExit()
        assertTrue(state.isPreviewActive)
        assertEquals(1f, state.previewScale, 0f)
        state.markCommitted()
        state.invalidateGesture(preserveCommitted = true)
        assertEquals(1f, state.foregroundTravel, 0f)
        state.reset()
        assertEquals(0f, state.foregroundTravel, 0f)
    }
}
