package ai.antigem.theme

import ai.antigem.ui.designsystem.DsElasticPressPhysics
import ai.antigem.ui.designsystem.DsPopupSlideController
import ai.antigem.ui.designsystem.DsPopupCarryState
import ai.antigem.ui.designsystem.DsPopupSlideItem
import ai.antigem.ui.designsystem.resolveHeldImeBottomPx
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class Ios27MotionTest {
    @Test
    fun pagePushEasingStartsFastAndLandsCleanlyWithoutOvershoot() {
        val easing = Ios27Motion.PagePushEasing
        assertEquals(0f, easing.transform(0f), 0.0001f)
        assertEquals(1f, easing.transform(1f), 0.0001f)
        var prev = 0f
        for (i in 1..40) {
            val v = easing.transform(i / 40f)
            assertTrue("PagePushEasing must be monotonic (prev=$prev, cur=$v at step $i)", v >= prev)
            assertTrue("PagePushEasing must not exceed 1.0 (got $v)", v <= 1f)
            prev = v
        }
        assertTrue("PagePushEasing should cover > 40% in the first 25% of duration", easing.transform(0.25f) > 0.40f)
    }

    @Test
    fun bannerDropSpringHasGentleOvershootAndRubberBandIsBounded() {
        val drop = TargetBasedAnimation(
            animationSpec = Ios27Motion.bannerDropSpring(reducedMotion = false),
            typeConverter = Float.VectorConverter,
            initialValue = -100f,
            targetValue = 0f,
        )
        var maxVal = -100f
        for (step in 1..40) {
            val v = drop.getValueFromNanos(drop.durationNanos * step / 40)
            if (v > maxVal) maxVal = v
        }
        assertTrue("Banner drop spring should gently overshoot 0 (got $maxVal)", maxVal > 0.2f && maxVal < 8f)

        val reduced = TargetBasedAnimation(
            animationSpec = Ios27Motion.bannerDropSpring<Float>(reducedMotion = true),
            typeConverter = Float.VectorConverter,
            initialValue = -100f,
            targetValue = 0f,
        )
        assertEquals(0L, reduced.durationNanos)

        val r1 = Ios27Motion.rubberBand(overshoot = 20f, limit = 40f)
        val r2 = Ios27Motion.rubberBand(overshoot = 5000f, limit = 40f)
        assertTrue(r1 > 0f && r1 < r2 && r2 < 40f)
        assertEquals(-r1, Ios27Motion.rubberBand(overshoot = -20f, limit = 40f), 0.0001f)
        assertEquals(20f, Ios27Motion.inverseRubberBand(displaced = r1, limit = 40f), 0.001f)
        assertEquals(-20f, Ios27Motion.inverseRubberBand(displaced = -r1, limit = 40f), 0.001f)
    }

    @Test
    fun keyboardInsetHoldFreezesOnlyWhenInactiveAndWithoutFocus() {
        assertNull(resolveHeldImeBottomPx(liveBottomPx = 300, previousHeldPx = null, lastShownPx = 0, isActive = true, hasFocusInside = false))
        assertEquals(0, resolveHeldImeBottomPx(liveBottomPx = 300, previousHeldPx = null, lastShownPx = 0, isActive = false, hasFocusInside = false))
        assertEquals(0, resolveHeldImeBottomPx(liveBottomPx = 600, previousHeldPx = 0, lastShownPx = 0, isActive = false, hasFocusInside = false))
        assertNull(resolveHeldImeBottomPx(liveBottomPx = 300, previousHeldPx = 0, lastShownPx = 0, isActive = false, hasFocusInside = true))
        assertNull(resolveHeldImeBottomPx(liveBottomPx = 0, previousHeldPx = 0, lastShownPx = 0, isActive = true, hasFocusInside = false))
    }

    @Test
    fun alertSpringIsCriticallyDampedAndRespectsReducedMotion() {
        val enter = TargetBasedAnimation(
            animationSpec = Ios27Motion.alertSpring(reducedMotion = false),
            typeConverter = Float.VectorConverter,
            initialValue = 0f,
            targetValue = 1f,
        )
        assertTrue(enter.durationNanos > 200_000_000L)
        // Critically damped spring must never overshoot 1.0.
        for (step in 1..20) {
            val t = enter.durationNanos * step / 20
            val v = enter.getValueFromNanos(t)
            assertTrue("Alert spring overshot at step $step: $v", v <= 1.0005f)
        }
        val reduced = TargetBasedAnimation(
            animationSpec = Ios27Motion.alertSpring(reducedMotion = true),
            typeConverter = Float.VectorConverter,
            initialValue = 0f,
            targetValue = 1f,
        )
        assertEquals(0L, reduced.durationNanos)
    }

    @Test
    fun popupOpenSpringHasSubtleIos27OvershootAndCloseIsInterruptible() {
        val open = TargetBasedAnimation(
            animationSpec = Ios27Motion.popupOpenSpring(reducedMotion = false),
            typeConverter = Float.VectorConverter,
            initialValue = 0.72f,
            targetValue = 1f,
        )
        var maxVal = 0f
        for (step in 1..40) {
            val v = open.getValueFromNanos(open.durationNanos * step / 40)
            if (v > maxVal) maxVal = v
        }
        assertTrue("Popup open spring should gently overshoot 1.0 (got $maxVal)", maxVal > 1.002f && maxVal < 1.06f)

        val close = TargetBasedAnimation(
            animationSpec = Ios27Motion.popupCloseSpring(reducedMotion = false),
            typeConverter = Float.VectorConverter,
            initialValue = 1f,
            targetValue = 0.72f,
        )
        assertEquals(1f, close.getValueFromNanos(0L), 0.0001f)
        assertEquals(0.72f, close.getValueFromNanos(close.durationNanos), 0.002f)
    }

    @Test
    fun elasticPressPhysicsStaysBoundedAndMonotonic() {
        val scale = DsElasticPressPhysics.growthScale(sizePx = 400f, maxGrowthPx = 8f, progress = 1f)
        assertEquals(1.02f, scale, 0.0001f)
        assertEquals(1f, DsElasticPressPhysics.growthScale(sizePx = 0f, maxGrowthPx = 8f, progress = 1f), 0.0001f)

        val (x1, y1) = DsElasticPressPhysics.rubberBandPull(deltaX = 20f, deltaY = 0f, maxPullPx = 6f, resistancePx = 48f)
        val (x2, y2) = DsElasticPressPhysics.rubberBandPull(deltaX = 500f, deltaY = 500f, maxPullPx = 6f, resistancePx = 48f)
        assertTrue(x1 > 0f && y1 == 0f)
        val dist2 = hypot(x2.toDouble(), y2.toDouble()).toFloat()
        assertTrue("Rubber band pull must never exceed maxPullPx (got $dist2)", dist2 <= 6.0001f)
    }

    @Test
    fun popupSlideControllerHitTestsDwellAndPreventsDoubleCommit() {
        val controller = DsPopupSlideController()
        var clicked = 0
        var dwelled = 0
        val row1 = DsPopupSlideItem(
            id = "r1",
            boundsInHost = Rect(0f, 0f, 200f, 48f),
            enabled = true,
            onClick = { clicked++ },
        )
        val row2 = DsPopupSlideItem(
            id = "r2",
            boundsInHost = Rect(0f, 48f, 200f, 96f),
            enabled = true,
            onClick = {},
            onDwell = { dwelled++ },
        )
        controller.register(row1)
        controller.register(row2)

        assertEquals("r1", controller.findItemAt(Offset(50f, 20f))?.id)
        assertEquals("r2", controller.findItemAt(Offset(50f, 70f))?.id)
        assertNull(controller.findItemAt(Offset(50f, 120f)))

        assertTrue(controller.updateHover(row2, sliding = true))
        controller.activeDwellAction()?.invoke()
        assertEquals(1, dwelled)

        assertTrue(controller.updateHover(row1, sliding = true))
        assertTrue(controller.commitHovered())
        assertEquals(1, clicked)
        assertTrue(controller.consumeIfRecentlyCommitted("r1"))
        assertFalse(controller.consumeIfRecentlyCommitted("r1"))
    }

    @Test
    fun popupCarryStateAttachesCommitsOnSlideAndLeavesOpenOnCancel() {
        val carry = DsPopupCarryState()
        val controller = DsPopupSlideController()
        var haptics = 0
        var clicked = 0
        val row = DsPopupSlideItem(
            id = "opt1",
            boundsInHost = Rect(0f, 0f, 180f, 44f),
            enabled = true,
            onClick = { clicked++ },
        )
        controller.register(row)
        carry.attach(controller) { haptics++ }

        // Tap release without sliding leaves popup open and commits nothing.
        assertTrue(controller.updateHover(row, sliding = true))
        carry.onCarryRelease(commitHovered = false)
        assertEquals(0, clicked)
        assertNull(controller.hoveredId)

        // Slide release commits the hovered item once.
        assertTrue(controller.updateHover(row, sliding = true))
        carry.onCarryRelease(commitHovered = true)
        assertEquals(1, clicked)

        carry.detach(controller)
        carry.onCarryRelease(commitHovered = true)
        assertEquals(1, clicked)
    }
}
