package ai.antigem.theme

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupMotionTest {
    @Test
    fun onlyExplicitJellyUsesMorphAndSystemReducedMotionOverridesIt() {
        for (style in PopupMotionStyle.entries) {
            assertEquals(style == PopupMotionStyle.JELLY, usesJellyPopupMotion(style, reduced = false))
            assertEquals(false, usesJellyPopupMotion(style, reduced = true))
        }
    }

    private fun FiniteAnimationSpec<Float>.motion(start: Float, end: Float) =
        TargetBasedAnimation(this, Float.VectorConverter, start, end)

    @Test
    fun elasticCloseStaysVisibleThroughTheGatherAndLandsWithBothAxes() {
        with(AppMotion.Transitions) {
            for (style in listOf(PopupMotionStyle.BOUNCY, PopupMotionStyle.JELLY)) {
                val end = popoverClosedScale(style)
                val alpha = popoverAlpha(false, style).motion(1f, 0f)
                val half = alpha.durationNanos / 2
                val impact = AppPopupLanding.impact(style).motion(1f, 0.85f)
                assertEquals(alpha.durationNanos, impact.durationNanos)
                assertEquals(1f, impact.getValueFromNanos(half), 0.0001f)
                assertEquals(0.85f, impact.getValueFromNanos(alpha.durationNanos), 0.0001f)
                val x = popoverScaleX(false, style).motion(1f, end)
                val y = popoverScaleY(false, style).motion(1f, end)
                assertTrue(x.getValueFromNanos(half / 3) > 1f)
                assertTrue(y.getValueFromNanos(half) < x.getValueFromNanos(half))
                assertTrue(x.getValueFromNanos(half) < 0.95f)
                assertTrue(alpha.getValueFromNanos(half) > 0.7f)
                for (spec in listOf(
                    popoverScaleX(false, style), popoverScaleY(false, style),
                    compactPopoverScaleX(false, style), compactPopoverScaleY(false, style),
                    topBarExpandCardJellyScaleX(false, style), topBarExpandCardJellyScaleY(false, style)
                )) {
                    assertEquals(alpha.durationNanos, spec.motion(1f, end).durationNanos)
                }
            }
        }
    }

    @Test
    fun reversalUsesActualFrameAndReducedMotionIsImmediate() {
        with(AppMotion.Transitions) {
            val style = PopupMotionStyle.JELLY
            val end = popoverClosedScale(style)
            val enter = popoverScaleX(true, style).motion(end, 1f)
            val partial = enter.getValueFromNanos(55_000_000L)
            val close = popoverScaleX(false, style).motion(partial, end)
            assertEquals(partial, close.getValueFromNanos(0L), 0.0001f)
            val interrupted = close.getValueFromNanos(100_000_000L)
            val reopen = popoverScaleX(true, style).motion(interrupted, 1f)
            assertEquals(interrupted, reopen.getValueFromNanos(0L), 0.0001f)
            assertEquals(1f, reopen.getValueFromNanos(reopen.durationNanos), 0.0001f)
            assertEquals(0L, popoverScaleX(false, style, true).motion(1f, end).durationNanos)
            assertEquals(0L, popoverAlpha(false, style, true).motion(1f, 0f).durationNanos)
            assertEquals(0L, topBarExpandCardJellyScaleX(false, PopupMotionStyle.CRISP).motion(1f, end).durationNanos)
        }
    }
}
