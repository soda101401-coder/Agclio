package ai.antigem.theme

import ai.antigem.ui.designsystem.DsTactilePhysics
import ai.antigem.ui.designsystem.DsPopupSlideController
import ai.antigem.ui.designsystem.DsPopupCarryState
import ai.antigem.ui.designsystem.DsPopupSlideItem
import ai.antigem.ui.designsystem.PopupCarryControllerTest.Frame
import ai.antigem.ui.designsystem.DsDepartureGlide
import ai.antigem.ui.designsystem.DsKeyboardDepartureMath
import ai.antigem.ui.designsystem.DsKeyboardDepartureState
import ai.antigem.ui.designsystem.resolveHeldImeBottomPx
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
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
        val growth = DsTactilePhysics.elasticGrowthOf(longestSidePx = 400f, maxGrowthPx = 8f)
        assertEquals(0.02f, growth, 0.0001f)
        assertEquals(0f, DsTactilePhysics.elasticGrowthOf(longestSidePx = 0f, maxGrowthPx = 8f), 0.0001f)

        val x1 = DsTactilePhysics.elasticRubberBandAxis(overshoot = 20f, limit = 6f)
        val y1 = DsTactilePhysics.elasticRubberBandAxis(overshoot = 0f, limit = 6f)
        val x2 = DsTactilePhysics.elasticRubberBandAxis(overshoot = 500f, limit = 6f)
        assertTrue(x1 > 0f && y1 == 0f)
        assertTrue("Rubber band pull must stay strictly below limit (got $x2)", x2 < 6f)

        val pullLimit = DsTactilePhysics.elasticPullLimit(widthPx = 200f, heightPx = 80f, maxPullPx = 16f)
        // Sized FlClash travel follows the shortest side at the locked 7/32 ratio.
        assertEquals(17.5f, pullLimit, 0.0001f)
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

        // A popup that has not yet been laid out cannot identify a displayed row.
        assertNull(controller.findItemAt(Offset(50f, 20f)))
        controller.outerCoordinates = Frame(Offset(100f, 200f), IntSize(200, 140))
        controller.pillHostCoordinates = controller.outerCoordinates
        assertEquals("r1", controller.findItemAt(Offset(50f, 20f))?.id)
        assertEquals("r2", controller.findItemAt(Offset(50f, 70f))?.id)
        assertNull(controller.findItemAt(Offset(50f, 120f)))

        assertTrue(controller.updateHoverAtScreen(Offset(150f, 270f), sliding = true))
        assertEquals("r2", controller.hoveredId)
        controller.activeDwellAction()?.invoke()
        assertEquals(1, dwelled)

        assertTrue(controller.updateHoverAtScreen(Offset(150f, 220f), sliding = true))
        assertEquals("r1", controller.hoveredId)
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
        var dismissals = 0
        var clicked = 0
        val row = DsPopupSlideItem(
            id = "opt1",
            boundsInHost = Rect(0f, 0f, 180f, 44f),
            enabled = true,
            onClick = { clicked++ },
        )
        controller.register(row)
        carry.attach(controller, onInvalidRelease = { dismissals++ }, mapTouch = null) { haptics++ }

        // Stationary long-press release leaves the popup open and commits nothing.
        carry.begin()
        carry.openedFromLongPress()
        assertTrue(controller.updateHover(row, sliding = true))
        carry.end(sliding = false, cancelled = false)
        assertEquals(0, clicked)
        assertNull(controller.hoveredId)
        assertEquals(0, dismissals)

        // Slide release commits the hovered item once.
        carry.begin()
        carry.openedFromLongPress()
        assertTrue(controller.updateHover(row, sliding = true))
        carry.end(sliding = true, cancelled = false)
        assertEquals(1, clicked)

        assertEquals(0, dismissals)

        // A real cancelled carry dismisses without selecting.
        carry.begin()
        carry.openedFromLongPress()
        assertTrue(controller.updateHover(row, sliding = true))
        carry.end(sliding = true, cancelled = true)
        assertEquals(1, clicked)
        assertEquals(1, dismissals)

        carry.detach(controller)
        carry.end(sliding = true, cancelled = false)
        assertEquals(1, clicked)
        assertEquals(1, dismissals)
    }

    @Test
    fun dragBackPhysicsMatchesIos27ThresholdsAndVelocityRamp() {
        val expectedFollowK = ((2.0 * PI) / 0.08).let { it * it }.toFloat()
        val expectedReleaseK = ((2.0 * PI) / 0.30).let { it * it }.toFloat()
        assertEquals(expectedFollowK, Ios27Motion.DragBackFollowStiffness, 0.05f)
        assertEquals(expectedReleaseK, Ios27Motion.DragBackReleaseStiffness, 0.05f)

        val follow = TargetBasedAnimation(Ios27Motion.dragBackFollowSpring(false), Float.VectorConverter, 0f, 1f)
        val release = TargetBasedAnimation(Ios27Motion.dragBackReleaseSpring(false), Float.VectorConverter, 0f, 1f)
        assertTrue(follow.durationNanos < release.durationNanos)
        assertEquals(0L, TargetBasedAnimation(Ios27Motion.dragBackFollowSpring(true), Float.VectorConverter, 0f, 1f).durationNanos)
        assertEquals(0L, TargetBasedAnimation(Ios27Motion.dragBackReleaseSpring(true), Float.VectorConverter, 0f, 1f).durationNanos)

        assertFalse(Ios27Motion.dragBackShouldPop(466.4f, 0f, 1000f))
        assertTrue(Ios27Motion.dragBackShouldPop(466.5f, 0f, 1000f))
        assertTrue(Ios27Motion.dragBackShouldPop(200f, 800f, 1000f))
        assertFalse(Ios27Motion.dragBackShouldPop(480f, -100f, 1000f))
        assertFalse(Ios27Motion.dragBackShouldPop(500f, 1000f, 0f))

        assertEquals(0.8f, Ios27Motion.dragBackReleaseSpeed(0.8f), 0.0001f)
        assertEquals(1.0f, Ios27Motion.dragBackReleaseSpeed(1.0f), 0.0001f)
        assertEquals(1.25f * 2.625f, Ios27Motion.dragBackReleaseSpeed(1.25f), 0.001f)
        assertEquals(1.5f * 4.25f, Ios27Motion.dragBackReleaseSpeed(1.5f), 0.001f)
        assertEquals(3.0f * 4.25f, Ios27Motion.dragBackReleaseSpeed(3.0f), 0.001f)

        assertEquals(250f, Ios27Motion.dragBackTargetPx(250f, 1000f), 0.001f)
        assertEquals(1000f, Ios27Motion.dragBackTargetPx(1400f, 1000f), 0.001f)
        val rev = Ios27Motion.dragBackTargetPx(-200f, 1000f)
        assertTrue(rev < 0f && rev > -500f)
        assertEquals(-Ios27Motion.rubberBand(200f, 500f, 0.55f), rev, 0.001f)
    }

    @Test
    fun barItemPresenceAndSheetSpringsRespectPhysicsAndReducedMotion() {
        val bar = TargetBasedAnimation(Ios27Motion.barItemPresenceSpring(false), Float.VectorConverter, 1.2f, 1f)
        assertTrue(bar.durationNanos > 250_000_000L)
        assertEquals(0L, TargetBasedAnimation(Ios27Motion.barItemPresenceSpring(true), Float.VectorConverter, 1.2f, 1f).durationNanos)

        val sheet = TargetBasedAnimation(AppMotion.Sheet.presentationSpec(false), Float.VectorConverter, 0f, 1f)
        assertTrue(sheet.durationNanos > 350_000_000L)
        for (step in 1..40) {
            val v = sheet.getValueFromNanos(sheet.durationNanos * step / 40)
            assertTrue("Sheet spring must be critically damped (got $v)", v <= 1.0005f)
        }
        assertEquals(0L, TargetBasedAnimation(AppMotion.Sheet.presentationSpec(true), Float.VectorConverter, 0f, 1f).durationNanos)

        // popoverReveal drives opacity and CRISP reveal: must be critically damped (no overshoot outside [0, 1]).
        val revealOpen = TargetBasedAnimation(AppMotion.popoverReveal(open = true, reducedMotion = false), Float.VectorConverter, 0f, 1f)
        val revealClose = TargetBasedAnimation(AppMotion.popoverReveal(open = false, reducedMotion = false), Float.VectorConverter, 1f, 0f)
        for (step in 1..40) {
            val vo = revealOpen.getValueFromNanos(revealOpen.durationNanos * step / 40)
            val vc = revealClose.getValueFromNanos(revealClose.durationNanos * step / 40)
            assertTrue("popoverReveal open must stay within [0, 1] (got $vo)", vo in -0.0005f..1.0005f)
            assertTrue("popoverReveal close must stay within [0, 1] (got $vc)", vc in -0.0005f..1.0005f)
        }
        assertEquals(0L, TargetBasedAnimation(AppMotion.popoverReveal(open = true, reducedMotion = true), Float.VectorConverter, 0f, 1f).durationNanos)
    }

    @Test
    fun keyboardDepartureStateAndGlideTrackEarlyDismissalAndRetarget() {
        val state = DsKeyboardDepartureState()
        assertFalse(state.isLeaving)
        state.onTypingChanged(true)
        state.onKeyboardInset(600f)
        assertTrue(state.onTypingChanged(false))
        assertTrue(state.isLeaving)
        assertEquals(600f, state.leavingFromPx)

        // Partial IME drop keeps leaving active.
        assertFalse(state.onKeyboardInset(350f))
        assertTrue(state.isLeaving)

        // IME rising above leavingFrom cancels departure.
        assertTrue(state.onKeyboardInset(650f))
        assertFalse(state.isLeaving)

        // Re-enter leaving and finish when IME reaches 0.
        state.onTypingChanged(true)
        state.onTypingChanged(false)
        assertTrue(state.isLeaving)
        assertTrue(state.onKeyboardInset(0f))
        assertFalse(state.isLeaving)

        // Glide math & mid-flight retarget continuity.
        val glide = DsDepartureGlide()
        val t0 = 1_000_000_000L
        glide.begin(600f)
        assertEquals(600f, glide.at(0f, t0), 0.001f)
        val t100 = t0 + 100_000_000L
        val expected100 = (600.0 * (1.0 + DsKeyboardDepartureMath.OMEGA * 0.1) * exp(-DsKeyboardDepartureMath.OMEGA * 0.1)).toFloat()
        val v100 = glide.at(0f, t100)
        assertTrue(abs(v100 - expected100) < 0.01f)
        assertTrue(v100 in 1f..599f)
        // Retarget at t100 must be continuous from v100 with zero jump.
        assertEquals(v100, glide.at(200f, t100), 0.001f)
        // Arrives within tolerance by 600ms.
        glide.at(200f, t100 + 600_000_000L)
        assertTrue(glide.isAt(200f))
    }

    @Test
    fun unifiedSpatialSpringsAndOpticalSpecsRespectPhysicsAndReducedMotion() {
        assertTrue(AppMotion.Springs.pagePush(false) is androidx.compose.animation.core.SpringSpec<*>)
        assertTrue(AppMotion.Springs.listRowEnter(false) is androidx.compose.animation.core.SpringSpec<*>)
        assertTrue(AppMotion.Springs.predictiveBackCommit(false) is androidx.compose.animation.core.SpringSpec<*>)

        assertEquals(0L, TargetBasedAnimation(AppMotion.Springs.pagePush(true), Float.VectorConverter, 0f, 1f).durationNanos)
        assertEquals(0L, TargetBasedAnimation(AppMotion.Springs.listRowEnter(true), Float.VectorConverter, 0f, 1f).durationNanos)
        assertEquals(0L, TargetBasedAnimation(AppMotion.Springs.predictiveBackCommit(true), Float.VectorConverter, 0f, 1f).durationNanos)

        assertEquals(0, AppMotion.Optical.fadeIn<Float>(reducedMotion = true).durationMillis)
        assertEquals(0, AppMotion.Optical.colorTransition<Float>(reducedMotion = true).durationMillis)
        assertEquals(AppMotion.Durations.NORMAL, AppMotion.Optical.themeCrossFade(reducedMotion = false).durationMillis)
    }
}
