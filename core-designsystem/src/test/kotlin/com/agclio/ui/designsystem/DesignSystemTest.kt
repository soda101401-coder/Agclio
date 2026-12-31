package com.agclio.ui.designsystem

import com.agclio.AppViewMode
import com.agclio.ui.components.AppFocusCoordinator
import com.agclio.ui.models.quotaLeftColor
import com.agclio.theme.GlassMaterialStyle
import com.agclio.theme.QuotaAmber
import com.agclio.theme.QuotaGreen
import com.agclio.theme.QuotaRed
import com.agclio.theme.ThemeTokens
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesignSystemTest {
    @Test
    fun filledButtonForeground_repairsLegacyWhiteOnWhiteAndBlackOnBlack() {
        assertEquals(Color(0xFF111111), dsReadableForeground(Color.White, Color.White))
        assertEquals(Color.White, dsReadableForeground(Color.Black, Color.Black))
        assertEquals(Color.White, dsReadableForeground(Color.Black, Color.White))
        assertEquals(Color.Black, dsReadableForeground(Color.White, Color.Black))
        val middle = Color(0xFF777777)
        assertTrue(ThemeTokens.contrast(middle, dsReadableForeground(middle, Color.White)) >= 4.5f)
        // Transparent actions inherit the host surface; do not guess its color here.
        assertEquals(Color.White, dsReadableForeground(Color.Transparent, Color.White))
    }

    @Test
    fun readableForeground_supportsColoredSurfacesAndDisabledFill() {
        val fills = listOf(Color(0xFFFFD54F), Color(0xFF1B5E20), Color(0xFFB39DDB), Color(0xFF777777))
        val candidates = listOf(Color.White, Color.Black, Color(0xFF777777), Color(0x33FFFFFF))
        for (fill in fills) for (preferred in candidates) {
            val resolved = dsReadableForeground(fill, preferred)
            assertTrue(ThemeTokens.contrast(fill, resolved.compositeOver(fill)) >= 4.5f)
        }
        for (surface in listOf(Color.White, Color.Black)) {
            val disabledFill = dsDisabledActionFill(Color(0xFF777777), surface, 0.38f)
            assertEquals(1f, disabledFill.alpha, 0.001f)
            val resolved = dsReadableForeground(disabledFill, surface.copy(alpha = 0.38f), 3f)
            assertTrue(ThemeTokens.contrast(disabledFill, resolved.compositeOver(disabledFill)) >= 3f)
            val mutedDisabled = dsDisabledActionForeground(disabledFill, Color.White, 3f)
            val fullContrast = ThemeTokens.contrast(disabledFill, dsReadableForeground(disabledFill, Color.White))
            val mutedContrast = ThemeTokens.contrast(disabledFill, mutedDisabled)
            assertTrue(mutedContrast >= 3f)
            assertTrue(mutedContrast < fullContrast)
        }
    }

    @Test
    fun tonalButtons_distinguishSecondaryAndLightweightInBothThemes() {
        for ((surface, foreground) in listOf(
            Color(0xFFFFFFFF) to Color(0xFF191919),
            Color(0xFF242424) to Color(0xFFF2F2F2)
        )) {
            val secondary = dsTonalActionFill(surface, foreground, lightweight = false)
            val light = dsTonalActionFill(surface, foreground, lightweight = true)
            assertEquals(1f, secondary.alpha, 0.001f)
            assertEquals(1f, light.alpha, 0.001f)
            assertTrue(ThemeTokens.contrast(surface, secondary) > ThemeTokens.contrast(surface, light))
            assertTrue(ThemeTokens.contrast(surface, light) > 1f)
            for (fill in listOf(secondary, light)) {
                assertTrue(ThemeTokens.contrast(fill, dsReadableForeground(fill, foreground)) >= 4.5f)
            }
        }
    }

    @Test
    fun activityRing_expandsRetractsAndClosesLoop() {
        val start = dsActivityArc(0f)
        val middle = dsActivityArc(0.5f)
        val end = dsActivityArc(1f)
        assertEquals(180f, middle.second, 0.001f)
        assertEquals(90f, dsActivityArc(0.25f).second, 0.001f)
        assertEquals(90f, dsActivityArc(0.75f).second, 0.001f)
        assertEquals(28.125f, dsActivityArc(0.125f).second, 0.001f)
        assertEquals(28.125f, dsActivityArc(0.875f).second, 0.001f)
        assertEquals(start.second, end.second, 0.001f)
        assertEquals(0f, (end.first - start.first) % 360f, 0.001f)
    }

    @Test
    fun adaptiveSegmentsUseSharedPaddingAndSpacing() {
        assertEquals(178.dp, dsEqualSegmentsWidth(3, 40.dp, 8.dp, 3.dp, 2.dp))
        assertEquals(230.dp, dsEqualSegmentsWidth(4, 40.dp, 8.dp, 0.dp, 2.dp))
        assertEquals(62.dp, dsEqualSegmentsWidth(1, 40.dp, 8.dp, 3.dp, 2.dp))
        assertEquals(6.dp, dsEqualSegmentsWidth(0, 0.dp, 8.dp, 3.dp, 2.dp))
    }

    @Test
    fun overflowSelector_revealsSelectedTabWithoutRecenteringVisibleTabs() {
        val end = Rect(205f, 0f, 294f, 48f)
        assertEquals(180, dsRevealSegment(end, 0, 120, 180, 3, rtl = false))
        assertEquals(0, dsRevealSegment(end, 100, 120, 180, 3, rtl = true))
        assertEquals(20, dsRevealSegment(Rect(42f, 0f, 110f, 48f), 20, 120, 180, 3, rtl = false))
        assertEquals(0, dsRevealSegment(Rect(0f, 0f, 165f, 48f), 30, 120, 180, 3, rtl = false))
    }

    @Test
    fun segmentIndicator_interpolatesMeasuredWidthsInPhysicalOrder() {
        val first = Rect(left = 0f, top = 0f, right = 40f, bottom = 48f)
        val second = Rect(left = 44f, top = 0f, right = 124f, bottom = 48f)
        val rightToLeftOrder = listOf(second, first)
        assertEquals(Offset(0f, 40f), segmentIndicatorAt(-10f, rightToLeftOrder))
        assertEquals(Offset(22f, 60f), segmentIndicatorAt(52f, rightToLeftOrder))
        assertEquals(Offset(44f, 80f), segmentIndicatorAt(140f, rightToLeftOrder))
        assertEquals(Offset.Zero, segmentIndicatorAt(10f, emptyList()))
        // Rubber-band overdrag past ends stays damped and bounded by maxOverdragPx
        val leftOverdrag = segmentIndicatorAt(-80f, rightToLeftOrder, maxOverdragPx = 12f)
        assertEquals(-12f, leftOverdrag.x, 0.001f)
        assertEquals(40f, leftOverdrag.y, 0.001f)
        val rightOverdrag = segmentIndicatorAt(240f, rightToLeftOrder, maxOverdragPx = 12f)
        assertEquals(56f, rightOverdrag.x, 0.001f)
        assertEquals(80f, rightOverdrag.y, 0.001f)
    }

    @Test
    fun slidingSelector_roundTripDragTracksBothDirectionsAndFinalPosition() {
        val options = (0..4).map { DsSegmentOption(it, "Tier $it") }
        val bounds = options.associate { option ->
            val left = option.value * 44f
            option.value to Rect(left, 0f, left + 40f, 36f)
        }
        val forward = listOf(20f, 42f, 64f, 108f, 152f, 196f)
        val roundTrip = forward + forward.dropLast(1).asReversed()
        val positions = roundTrip.map { segmentIndicatorAt(it, bounds.values) }
        assertEquals(Offset(0f, 40f), positions.first())
        assertEquals(Offset(176f, 40f), positions[forward.lastIndex])
        assertEquals(positions.first(), positions.last())
        assertEquals(positions.take(forward.size), positions.takeLast(forward.size).asReversed())
        assertEquals(0, nearestEnabledSegment(roundTrip.last(), options, bounds))
        assertEquals(4, nearestEnabledSegment(forward.last(), options, bounds))
    }

    @Test
    fun slidingSelector_resolvesNearestEnabledAndDirectTapSkippingDisabled() {
        val options = listOf(
            DsSegmentOption("agy", "AGY", enabled = true),
            DsSegmentOption("opencode", "OpenCode", enabled = false),
            DsSegmentOption("codex", "Codex", enabled = true)
        )
        val bounds = mapOf(
            "agy" to Rect(left = 0f, top = 0f, right = 60f, bottom = 36f),
            "opencode" to Rect(left = 64f, top = 0f, right = 164f, bottom = 36f),
            "codex" to Rect(left = 168f, top = 0f, right = 248f, bottom = 36f)
        )
        // Dragging over the disabled middle option snaps to the nearest enabled option
        assertEquals("agy", nearestEnabledSegment(80f, options, bounds))
        assertEquals("codex", nearestEnabledSegment(150f, options, bounds))
        // Direct tap on the disabled option returns null (ignored)
        assertEquals(null, segmentAtPoint(100f, options, bounds))
        // Direct tap on an enabled option or gap resolves cleanly
        assertEquals("agy", segmentAtPoint(25f, options, bounds))
        assertEquals("codex", segmentAtPoint(166f, options, bounds))
    }

    @Test
    fun quotaLeftColor_mapsThresholdsConsistently() {
        assertEquals(QuotaGreen, quotaLeftColor(0.8f))
        assertEquals(QuotaAmber, quotaLeftColor(0.35f))
        assertEquals(QuotaRed, quotaLeftColor(0.1f))
    }

    @Test
    fun appFocusCoordinator_transitionWithKeyboardClosedClearsBothScreens() {
        val coordinator = AppFocusCoordinator()
        var chatCleared = false
        var ideCleared = false
        var ideRequested = false

        coordinator.registerScreen(
            mode = AppViewMode.CHAT,
            isNativeViewHost = false,
            onRequestFocus = { true },
            onClearFocus = { chatCleared = true }
        )
        coordinator.registerScreen(
            mode = AppViewMode.IDE,
            isNativeViewHost = true,
            onRequestFocus = { ideRequested = true; true },
            onClearFocus = { ideCleared = true }
        )

        val focused = coordinator.transition(AppViewMode.CHAT, AppViewMode.IDE, isKeyboardOpen = false)
        assertFalse(focused)
        assertTrue(chatCleared)
        assertTrue(ideCleared)
        assertFalse(ideRequested)
    }

    @Test
    fun appFocusCoordinator_transitionClearsNativeViewAndHandlesFocusFailure() {
        val coordinator = AppFocusCoordinator()
        var terminalCleared = false
        var chatFocused = false
        coordinator.registerScreen(
            mode = AppViewMode.TERMINAL,
            isNativeViewHost = true,
            onRequestFocus = { true },
            onClearFocus = { terminalCleared = true }
        )
        coordinator.registerScreen(
            mode = AppViewMode.CHAT,
            isNativeViewHost = false,
            onRequestFocus = { chatFocused = true; true },
            onClearFocus = {}
        )
        // Leaving a native View host always releases its InputConnection even when keyboard is open
        assertTrue(coordinator.transition(AppViewMode.TERMINAL, AppViewMode.CHAT, isKeyboardOpen = true))
        assertTrue(terminalCleared)
        assertTrue(chatFocused)

        // When target screen's focus request fails (returns false), leaving screen must still be cleared
        var chatCleared = false
        coordinator.registerScreen(
            mode = AppViewMode.CHAT,
            isNativeViewHost = false,
            onRequestFocus = { true },
            onClearFocus = { chatCleared = true }
        )
        coordinator.registerScreen(
            mode = AppViewMode.FILES,
            isNativeViewHost = true,
            onRequestFocus = { false },
            onClearFocus = {}
        )
        assertFalse(coordinator.transition(AppViewMode.CHAT, AppViewMode.FILES, isKeyboardOpen = true))
        assertTrue(chatCleared)
    }

    @Test
    fun appFocusCoordinator_deferredMountDeliveryAndRapidSwitchCancellation() {
        val coordinator = AppFocusCoordinator()
        var chatCleared = false
        var ideFocusCount = 0

        coordinator.registerScreen(
            mode = AppViewMode.CHAT,
            isNativeViewHost = false,
            onRequestFocus = { true },
            onClearFocus = { chatCleared = true }
        )

        // First visit to IDE before it mounts: leaving screen clears, pending focus is queued
        assertFalse(coordinator.transition(AppViewMode.CHAT, AppViewMode.IDE, isKeyboardOpen = true))
        assertTrue(chatCleared)

        // Once IDE mounts and registers, pending focus is delivered automatically
        coordinator.registerScreen(
            mode = AppViewMode.IDE,
            isNativeViewHost = true,
            onRequestFocus = { ideFocusCount++; true },
            onClearFocus = {}
        )
        assertEquals(1, ideFocusCount)

        // Rapid switch: IDE -> TERMINAL (unmounted) -> FILES (unmounted)
        // When TERMINAL eventually mounts after user already moved to FILES, it must NOT steal focus
        var ideCleared = false
        var terminalFocusCount = 0
        coordinator.registerScreen(
            mode = AppViewMode.IDE,
            isNativeViewHost = true,
            onRequestFocus = { true },
            onClearFocus = { ideCleared = true }
        )
        assertFalse(coordinator.transition(AppViewMode.IDE, AppViewMode.TERMINAL, isKeyboardOpen = true))
        assertTrue(ideCleared)
        assertFalse(coordinator.transition(AppViewMode.TERMINAL, AppViewMode.FILES, isKeyboardOpen = true))

        coordinator.registerScreen(
            mode = AppViewMode.TERMINAL,
            isNativeViewHost = true,
            onRequestFocus = { terminalFocusCount++; true },
            onClearFocus = {}
        )
        assertEquals(0, terminalFocusCount)
    }

    @Test
    fun frostedSurfaceColor_liftsDarkCanvasAndGuardsPureWhite() {
        val darkCanvas = Color(0xFF121214)
        val darkVeil = Color(0xFF1E1E22).copy(alpha = 0.78f)
        val darkFrosted = dsFrostedSurfaceColor(darkCanvas, darkVeil, isDark = true)
        assertEquals(1f, darkFrosted.alpha, 0.001f)
        assertTrue(darkFrosted.red > darkCanvas.red)
        assertTrue(ThemeTokens.contrast(darkFrosted, dsReadableForeground(darkFrosted, Color(0xFFF2F2F2))) >= 4.5f)

        val lightGrayCanvas = Color(0xFFF2F2F7)
        val lightVeil = Color.White.copy(alpha = 0.86f)
        val lightFrosted = dsFrostedSurfaceColor(lightGrayCanvas, lightVeil, isDark = false)
        assertEquals(1f, lightFrosted.alpha, 0.001f)
        assertTrue(ThemeTokens.contrast(lightFrosted, dsReadableForeground(lightFrosted, Color(0xFF191919))) >= 4.5f)

        // Pure white dialogs must not vanish into #FFFFFF
        val pureWhiteFrosted = dsFrostedSurfaceColor(Color.White, Color.White.copy(alpha = 0.86f), isDark = false)
        assertTrue(pureWhiteFrosted.red < 0.99f && pureWhiteFrosted.green < 0.99f)
        assertTrue(ThemeTokens.contrast(pureWhiteFrosted, dsReadableForeground(pureWhiteFrosted, Color(0xFF191919))) >= 4.5f)
    }

    @Test
    fun frostedAndLiquidOpticalSpecs_separateCleanFrostedSpecularFromCrystallineLiquid() {
        val frostedDark = dsFrostedOpticalSpec(isDark = true)
        val frostedLight = dsFrostedOpticalSpec(isDark = false)
        val liquidDark = dsLiquidOpticalRimSpec(isDark = true)
        val liquidLight = dsLiquidOpticalRimSpec(isDark = false)

        // Airy frosted backdrop with refined 45-degree dual-specular white rim and zero dark inner groove
        assertTrue(frostedDark.backdropSaturation in 1.16f..1.30f)
        assertTrue(frostedLight.backdropSaturation in 1.16f..1.30f)
        assertTrue(frostedDark.veilAlphaScale in 0.80f..0.88f)
        assertTrue(frostedLight.veilAlphaScale in 0.80f..0.88f)
        assertTrue(frostedDark.graphiteLiftAlpha > 0f)
        assertEquals(0f, frostedLight.graphiteLiftAlpha, 0.0001f)
        assertEquals(0.90f, frostedDark.outerRingWidth.value, 0.001f)
        assertEquals(1.1f, frostedLight.outerRingWidth.value, 0.001f)
        assertEquals(0f, frostedDark.innerGrooveOuterAlpha, 0.0001f)
        assertEquals(0f, frostedLight.innerGrooveOuterAlpha, 0.0001f)
        assertTrue(frostedDark.outerRingStop0 in 0.24f..0.34f)
        assertTrue(frostedDark.outerRingStop0 > frostedDark.outerRingStop4 && frostedDark.outerRingStop4 > frostedDark.outerRingStop2)
        assertTrue(frostedLight.outerRingStop0 >= 0.94f && frostedLight.outerRingStop4 >= 0.80f)

        // Liquid glass: zero black outer hairline + restrained corner-focused Kyant SDF normal highlight
        assertEquals(0f, liquidDark.outerHairlineWidth.value, 0.0001f)
        assertEquals(0f, liquidLight.outerHairlineWidth.value, 0.0001f)
        assertEquals(0f, liquidDark.outerHairlineSideAlpha, 0.0001f)
        assertEquals(0f, liquidLight.outerHairlineSideAlpha, 0.0001f)
        assertTrue(liquidDark.luminousTailWidth.value in 1.4f..2.0f && liquidDark.luminousTailPrimaryAlpha in 0.04f..0.10f)
        assertTrue(liquidDark.specularPrimaryAlpha in 0.32f..0.44f)
        assertTrue(liquidDark.specularPrimaryAlpha > liquidDark.specularSecondaryAlpha)
        assertTrue(liquidLight.specularPrimaryAlpha >= 0.85f)
    }

    @Test
    fun exteriorShadowSpec_isolatesFrostedDirectionalDepthFromSolidAndLiquid() {
        val lightFloating = dsFloatingControlShadowSpec(isDark = false, materialStyle = GlassMaterialStyle.LIQUID_GLASS)
        val darkFloating = dsFloatingControlShadowSpec(isDark = true, materialStyle = GlassMaterialStyle.LIQUID_GLASS)
        val lightPopover = dsSoftPopoverShadowSpec(isDark = false, materialStyle = GlassMaterialStyle.LIQUID_GLASS)

        // SOLID / LIQUID_GLASS preserve near-centered airy halo with minimal droop
        assertTrue(lightFloating.ambientOffsetY.value <= 3.0f)
        assertTrue(lightFloating.contactOffsetY.value <= 1.5f)
        assertTrue(lightFloating.ambientBlur.value >= 22f)
        assertTrue(lightFloating.ambientAlpha <= 0.055f && lightFloating.contactAlpha <= 0.05f)
        assertTrue(darkFloating.ambientAlpha > lightFloating.ambientAlpha)
        assertTrue(lightPopover.ambientOffsetY.value <= 4.5f)
        assertTrue(lightPopover.ambientBlur.value >= lightFloating.ambientBlur.value)

        // FROSTED uses directional downward ambient lift for crisp separation on light frosted canvases
        val frostedLightFloating = dsFloatingControlShadowSpec(isDark = false, materialStyle = GlassMaterialStyle.FROSTED)
        val frostedLightPopover = dsSoftPopoverShadowSpec(isDark = false, materialStyle = GlassMaterialStyle.FROSTED)
        assertTrue(frostedLightFloating.ambientOffsetY > lightFloating.ambientOffsetY)
        assertTrue(frostedLightPopover.ambientOffsetY > lightPopover.ambientOffsetY)
        assertTrue(frostedLightPopover.ambientAlpha > lightPopover.ambientAlpha)
    }
}
