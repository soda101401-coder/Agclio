package com.agclio.theme

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupMotionTest {
    @Test
    fun freshInstallUsesThePublicJellyRendererByDefault() {
        assertEquals(PopupMotionStyle.JELLY, ThemeManager.popupMotionStyle)
        assertTrue(usesJellyPopupMotion(ThemeManager.popupMotionStyle, reduced = false))
        assertEquals(false, usesJellyPopupMotion(ThemeManager.popupMotionStyle, reduced = true))
    }

    @Test
    fun onlyExplicitJellyUsesMorphAndSystemReducedMotionOverridesIt() {
        for (style in PopupMotionStyle.entries) {
            assertEquals(style == PopupMotionStyle.JELLY, usesJellyPopupMotion(style, reduced = false))
            assertEquals(false, usesJellyPopupMotion(style, reduced = true))
        }
    }

    @Test
    fun restoredTwoChoicePreferenceKeepsExplicitNormalAndMigratesTheLegacyCrispValue() {
        assertEquals(PopupMotionStyle.JELLY, resolvePopupMotionStyle(null))
        assertEquals(PopupMotionStyle.JELLY, resolvePopupMotionStyle("unknown"))
        assertEquals(PopupMotionStyle.JELLY, resolvePopupMotionStyle("JELLY"))
        assertEquals(PopupMotionStyle.BOUNCY, resolvePopupMotionStyle("BOUNCY"))
        assertEquals(PopupMotionStyle.BOUNCY, resolvePopupMotionStyle("CRISP"))
        val original = ThemeManager.popupMotionStyle
        try {
            ThemeManager.updatePopupMotionStyle(PopupMotionStyle.BOUNCY)
            assertEquals(PopupMotionStyle.BOUNCY, ThemeManager.popupMotionStyle)
            assertEquals(false, usesJellyPopupMotion(ThemeManager.popupMotionStyle, reduced = false))
            ThemeManager.updatePopupMotionStyle(PopupMotionStyle.JELLY)
            assertEquals(PopupMotionStyle.JELLY, ThemeManager.popupMotionStyle)
            assertTrue(usesJellyPopupMotion(ThemeManager.popupMotionStyle, reduced = false))
            assertEquals(false, usesJellyPopupMotion(ThemeManager.popupMotionStyle, reduced = true))
        } finally {
            ThemeManager.updatePopupMotionStyle(original)
        }
    }

    private fun FiniteAnimationSpec<Float>.motion(start: Float, end: Float) =
        TargetBasedAnimation(this, Float.VectorConverter, start, end)

    @Test
    fun jellyUsesFlClashOpenAndDropletReturnSprings() {
        with(AppMotion.Transitions) {
            val style = PopupMotionStyle.JELLY
            val end = popoverClosedScale(style)
            val openX = popoverScaleX(true, style).motion(end, 1f)
            val openY = popoverScaleY(true, style).motion(end, 1f)
            assertEquals(openX.durationNanos, openY.durationNanos)

            val closeX = popoverScaleX(false, style).motion(1f, end)
            val closeY = popoverScaleY(false, style).motion(1f, end)
            assertEquals(closeX.durationNanos, closeY.durationNanos)
            assertTrue(closeX.durationNanos > 250_000_000L)

            val alpha = popoverAlpha(false, style).motion(1f, 0f)
            assertEquals(AppPopupLanding.CONTENT_EXIT_DURATION_MS * 1_000_000L, alpha.durationNanos)

            val impact = AppPopupLanding.impact(style).motion(1f, 1.03f)
            assertEquals(1f, impact.getValueFromNanos(0L), 0.0001f)
            assertEquals(1.03f, impact.getValueFromNanos(impact.durationNanos), 0.0001f)
        }
    }

    @Test
    fun dropletAxesUseLatestIndependentSpringsAndRespectReducedMotion() {
        val openX = Ios27Motion.popupDropletOpenXSpring().motion(0f, 1f)
        val openY = Ios27Motion.popupDropletOpenYSpring().motion(0f, 1f)
        val closeX = Ios27Motion.popupDropletCloseXSpring().motion(1f, 0f)
        val closeY = Ios27Motion.popupDropletCloseYSpring().motion(1f, 0f)
        assertTrue(openY.getValueFromNanos(75_000_000L) > openX.getValueFromNanos(75_000_000L))
        assertTrue(closeX.getValueFromNanos(75_000_000L) < closeY.getValueFromNanos(75_000_000L))
        for (spec in listOf(
            Ios27Motion.popupDropletOpenXSpring(true),
            Ios27Motion.popupDropletOpenYSpring(true),
            Ios27Motion.popupDropletCloseXSpring(true),
            Ios27Motion.popupDropletCloseYSpring(true),
        )) assertEquals(0L, spec.motion(0f, 1f).durationNanos)
    }

    @Test
    fun touchEffectUsesMassNormalizedTelegramSprings() {
        val lift = Ios27Motion.touchEffectLiftSpring(true)
        val release = Ios27Motion.touchEffectLiftSpring(false)
        assertEquals(417.64706f, lift.stiffness, 0.001f)
        assertEquals(0.714195f, lift.dampingRatio, 0.0001f)
        assertEquals(230f, release.stiffness, 0.001f)
        assertEquals(0.359362f, release.dampingRatio, 0.0001f)
    }

    @Test
    fun bouncyAndJellyRemainDistinctAndReducedMotionIsImmediate() {
        with(AppMotion.Transitions) {
            val jellyOpen = popoverScaleX(true, PopupMotionStyle.JELLY).motion(0.64f, 1f)
            val bouncyOpen = popoverScaleX(true, PopupMotionStyle.BOUNCY).motion(0.72f, 1f)
            assertTrue(jellyOpen.durationNanos != bouncyOpen.durationNanos)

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
