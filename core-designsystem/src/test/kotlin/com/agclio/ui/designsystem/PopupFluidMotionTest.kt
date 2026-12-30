package com.agclio.ui.designsystem

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupFluidMotionTest {
    private val workspace = Rect(54f, 2126f, 495f, 2234f)
    private val workspaceCard = Rect(54f, 780f, 1070f, 2126f)
    private val history = Rect(54f, 190f, 150f, 286f)
    private val historyCard = Rect(54f, 190f, 1090f, 1550f)

    @Test fun returnsToExactRealTriggerAboveAndBelowTheCard() {
        for ((source, pane) in listOf(workspace to workspaceCard, history to historyCard)) {
            val start = popupFluidOpen(source, pane, 66f, 3f, .45f)
            assertEquals(pane, start.platter)
            val end = popupFluidReturn(source, start, 3f, .5f)
            assertEquals(source, end.drop)
            assertEquals(1f, end.sourceAlpha, 0f)
            assertEquals(0f, end.bodyAlpha, 0f)
            assertEquals(0f, end.blend, 0f)
        }
    }

    @Test fun extendedWindowKeepsCardInPlaceAndIncludesEntireActualButton() {
        val pad = PopupFluidSpace(0, 180)
        val measured = IntSize(1030, 1346 + pad.vertical)
        val bodyOffset = IntOffset(54, 780)
        val physical = pad.windowOffset(bodyOffset)
        val end = popupFluidPlacement(IntRect(54, 2126, 495, 2234), physical, pad.bodySize(measured), pad, 0)!!
        assertEquals(1346f, end.body.bottom, 0f)
        assertEquals(1346f, end.control.top, 0f)
        assertEquals(1454f, end.control.bottom, 0f)
        assertTrue(end.control.bottom < measured.height)
        assertEquals(2180f, physical.y + popupFluidClosed(end.control).drop.center.y, 0f)
    }

    @Test fun movingAnchorDoesNotMakeAnInterruptedFrameJumpAndCarryUsesItsVisibleRect() {
        val pose = popupFluidClosed(Rect(20f, 30f, 60f, 64f))
        val screen = PopupFluidSample(pose, IntOffset(140, 800))
        val rebased = screen.at(IntOffset(141, 758))
        assertEquals(pose.drop.center.y + 800f, rebased.drop.center.y + 758f, 0f)
        assertEquals(pose.drop.center.x + 140f, rebased.drop.center.x + 141f, 0f)
        val hit = PopupFluidHitMap(Rect(0f, 160f, 100f, 220f), Rect(0f, 26f, 200f, 146f), Offset(20f, 50f))
        assertEquals(null, hit.map(Offset(55f, 140f)))
        assertEquals(Offset(80f, 116f), hit.map(Offset(50f, 230f)))
    }

    @Test fun returningPlatterDipsAndTheButtonMovesInOppositeDirection() {
        val button = Rect(0f, 0f, 48f, 48f)
        val card = Rect(0f, 0f, 280f, 360f)
        val from = popupFluidOpen(button, card, 22f, 1f, .45f)
        val noDirection = from.copy(platter = Rect(0f, -156f, 280f, 204f))
        val closing = popupFluidReturn(button, from, 1f, .072f)
        val unshifted = popupFluidReturn(button, noDirection, 1f, .072f)
        assertTrue(closing.platter.center.y > unshifted.platter.center.y)
        assertTrue(closing.drop.center.y < unshifted.drop.center.y)
        assertTrue(closing.bodyAlpha < from.bodyAlpha)
    }

    @Test fun closeAndReopenFromInFlightPoseWithoutJumpingToAnchor() {
        val open = popupFluidOpen(workspace, workspaceCard, 66f, 3f, .08f)
        assertEquals(open, popupFluidReturn(workspace, open, 3f, 0f))
        val closing = popupFluidReturn(workspace, open, 3f, .05f)
        assertEquals(closing, popupFluidOpen(workspace, workspaceCard, 66f, 3f, 0f, closing))
        val reopened = popupFluidOpen(workspace, workspaceCard, 66f, 3f, .45f, closing)
        assertEquals(workspaceCard, reopened.platter)
        assertEquals(0f, reopened.sourceAlpha, 0f)
    }

    @Test fun gooConnectsTwoNearbyBodiesRatherThanUnionOfRectangles() {
        val a = Rect(0f, 0f, 90f, 50f)
        val b = Rect(20f, 56f, 70f, 92f)
        val gap = Offset(45f, 53f)
        val pose = PopupFluidPose(a, 12f, b, 28f, 0f, 0f, 0f)
        assertTrue(popupFluidDistance(pose.copy(blend = 0f), gap) > 0f)
        assertTrue(popupFluidDistance(pose, gap) < 0f)
    }

    @Test fun overlapsAnchorDistinguishesCoveringAndAdjacentPopups() {
        assertTrue(popupFluidOverlapsAnchor(history, historyCard))
        assertTrue(!popupFluidOverlapsAnchor(workspace, workspaceCard))
    }

    @Test fun attachedDropReturnsExactAnchorAtEndpointsAndDeformsMidFlight() {
        val openDuration = POPUP_FLUID_OPEN_MS / 1000f
        val closeDuration = POPUP_FLUID_CLOSE_MS / 1000f
        assertEquals(workspace, popupFluidAttachedDrop(workspace, workspaceCard, true, 0f, openDuration, 3f))
        assertEquals(workspace, popupFluidAttachedDrop(workspace, workspaceCard, true, openDuration, openDuration, 3f))
        assertEquals(workspace, popupFluidAttachedDrop(workspace, workspaceCard, false, 0f, closeDuration, 3f))
        assertEquals(workspace, popupFluidAttachedDrop(workspace, workspaceCard, false, closeDuration, closeDuration, 3f))
        val openPull = popupFluidAttachedDrop(workspace, workspaceCard, true, 0.055f, openDuration, 3f)
        assertTrue("Opening pull should tug upward toward the card", openPull.center.y < workspace.center.y)
        val beforeImpact = popupFluidAttachedDrop(workspace, workspaceCard, false, closeDuration * 0.44f, closeDuration, 3f)
        assertEquals("Trigger should wait until droplet approaches impact before recoiling", workspace, beforeImpact)
        val closeRecoil = popupFluidAttachedDrop(workspace, workspaceCard, false, closeDuration * 0.67f, closeDuration, 3f)
        assertTrue("Closing recoil should compress downward away from the card on impact", closeRecoil.center.y > workspace.center.y)
    }

    @Test fun openOvershootScalesTallCardProportionallyWithoutVerticalOverStretch() {
        val peak = popupFluidOpen(workspace, workspaceCard, 66f, 3f, 0.24f)
        val scaleX = peak.platter.width / workspaceCard.width
        val scaleY = peak.platter.height / workspaceCard.height
        assertTrue("Open peak should overshoot past 1.0", scaleX > 1.01f)
        assertEquals("Height overshoot should stay proportional to width overshoot", scaleX, scaleY, 0.002f)
    }

    @Test fun closingContentClearsBeforeShellReturningGlyphAndKeepsGeometryDuration() {
        assertEquals(450, POPUP_FLUID_OPEN_MS)
        assertEquals(500, POPUP_FLUID_CLOSE_MS)
        val open = popupFluidOpen(history, historyCard, 66f, 3f, POPUP_FLUID_OPEN_MS / 1000f)
        val midFade = popupFluidReturn(history, open, 3f, .05f)
        assertTrue("Content exits gently within the first 100ms", midFade.bodyAlpha in .20f.. .35f)
        val handoff = popupFluidReturn(history, open, 3f, .10f)
        assertEquals(0f, handoff.bodyAlpha, 0f)
        assertEquals(6.5f, handoff.bodyBlurDp, .01f)
        assertTrue("Real source appears before the glass finishes shrinking", handoff.sourceAlpha in .40f.. .55f)
        assertTrue(popupFluidReturn(history, open, 3f, .15f).sourceAlpha > .60f)
        assertEquals(1f, popupFluidReturn(history, open, 3f, .40f).sourceAlpha, 0f)
        assertEquals(1f, popupFluidShellAlpha(false, false, .10f, .50f), 0f)
    }

    @Test fun closingFromHalfRevealedBodyPreservesAlphaAndBlurAtInterruption() {
        val interruptedOpen = popupFluidOpen(history, historyCard, 66f, 3f, .045f)
        assertTrue(interruptedOpen.bodyAlpha in .01f.. .99f)
        val instant = popupFluidReturn(history, interruptedOpen, 3f, .00001f)
        assertEquals(interruptedOpen.bodyBlurDp, instant.bodyBlurDp, .01f)
        assertEquals(interruptedOpen.bodyAlpha, instant.bodyAlpha, .001f)
        assertEquals(interruptedOpen.sourceAlpha, instant.sourceAlpha, .001f)
        val reversed = popupFluidReturn(history, interruptedOpen, 3f, .05f)
        assertEquals(reversed, popupFluidOpen(history, historyCard, 66f, 3f, 0f, reversed))
    }

    @Test fun contentKeepsAspectAndCenterForAllSourceKindsDuringReturnAndReopen() {
        val body = Rect(20f, 30f, 300f, 390f)
        val real = Rect(20f, 30f, 64f, 74f)
        val controls = listOf(real, popupFluidBareBounds(real, body, 1f), popupFluidOwnCapsule(body, 40f))
        for (control in controls) {
            val open = popupFluidOpen(control, body, 24f, 1f, .45f)
            assertEquals(body, popupFluidContentBounds(open.platter, body))
            for (i in 0..10) {
                val closing = popupFluidReturn(control, open, 1f, i / 100f)
                val drawn = popupFluidContentBounds(closing.platter, body)
                assertEquals(closing.platter.center.x, drawn.center.x, .001f)
                assertEquals(closing.platter.center.y, drawn.center.y, .001f)
                assertEquals(drawn.width / body.width, drawn.height / body.height, .001f)
                assertTrue(drawn.width <= closing.platter.width + .001f)
                assertTrue(drawn.height <= closing.platter.height + .001f)
                val reopening = popupFluidOpen(control, body, 24f, 1f, 0f, closing)
                assertEquals(drawn, popupFluidContentBounds(reopening.platter, body))
            }
        }
    }

    @Test fun carriedTouchMapsToActualIsotropicContentNotExtraShellWidth() {
        val body = Rect(0f, 0f, 100f, 200f)
        val shell = Rect(20f, 30f, 180f, 150f)
        val content = popupFluidContentBounds(shell, body)
        val screen = Offset(11f, 22f)
        val hitMap = PopupFluidHitMap(content, body, screen)
        assertEquals(null, hitMap.map(screen + Offset(30f, 60f)))
        val center = hitMap.map(screen + content.center)!!
        assertEquals(screen.x + body.center.x, center.x, .001f)
        assertEquals(screen.y + body.center.y, center.y, .001f)
    }

    @Test fun interruptedBeforeFirstFrameNeverJumpsToFullOpen() {
        val placement = PopupFluidPlacement(workspace, workspaceCard, IntOffset(0, 0))
        val earlyCancel = popupFluidResolveStartPose(
            lastDrawn = null,
            settledOpen = false,
            placement = placement,
            radiusPx = 66f,
            density = 3f,
        )
        assertEquals(popupFluidClosed(workspace), earlyCancel.pose)
        assertEquals(0f, earlyCancel.pose.bodyAlpha, 0f)

        val normalClose = popupFluidResolveStartPose(
            lastDrawn = null,
            settledOpen = true,
            placement = placement,
            radiusPx = 66f,
            density = 3f,
        )
        assertEquals(workspaceCard, normalClose.pose.platter)
    }

    @Test fun interruptedReopenKeepsShellOpaqueAndCloseFadesShellAndShadowToZero() {
        val openDuration = POPUP_FLUID_OPEN_MS / 1000f
        val closeDuration = POPUP_FLUID_CLOSE_MS / 1000f

        // Fresh open fades in from 0; interrupted reopen stays 1.0 (zero card flash)
        assertEquals(0f, popupFluidShellAlpha(opening = true, interrupted = false, seconds = 0f, duration = openDuration), 0.001f)
        assertEquals(1f, popupFluidShellAlpha(opening = true, interrupted = true, seconds = 0f, duration = openDuration), 0.001f)

        // Close keeps shell solid mid-flight and dissolves both shell & shadow to 0 before handoff
        assertEquals(1f, popupFluidShellAlpha(opening = false, interrupted = false, seconds = closeDuration * 0.5f, duration = closeDuration), 0.001f)
        assertEquals(0f, popupFluidShellAlpha(opening = false, interrupted = false, seconds = closeDuration, duration = closeDuration), 0.001f)
        assertEquals(0f, popupFluidShadowScale(opening = false, seconds = closeDuration, duration = closeDuration, platterWidth = 100f, bodyWidth = 400f), 0.001f)
    }

    @Test fun settledPoseUsesSingleRendererExactBodyWithZeroBlend() {
        val body = Rect(24f, 64f, 344f, 304f)
        val settled = popupFluidSettled(body, radiusPx = 44f)
        assertEquals(body, settled.platter)
        assertEquals(44f, settled.platterRadius, 0.001f)
        assertEquals(0f, settled.blend, 0.001f)
        assertEquals(1f, settled.bodyAlpha, 0.001f)
        assertEquals(0f, settled.bodyBlurDp, 0.001f)
        assertEquals(0f, settled.sourceAlpha, 0.001f)
        assertTrue(settled.drop.isEmpty)
    }
    @Test fun completeAnchorRetainsExteriorShadowAndSharedSlotDoesNotLeak() {
        val source = Rect(50f, 120f, 180f, 164f)
        val closeDuration = POPUP_FLUID_CLOSE_MS / 1000f
        val start = popupFluidOpen(source, workspaceCard, 24f, 1f, .45f)
        val lastVisible = popupFluidReturn(source, start, 1f, closeDuration * .96f)
        assertEquals(1f, lastVisible.sourceAlpha, 0f)
        assertEquals(0f, popupFluidShadowScale(false, closeDuration * .96f, closeDuration,
            lastVisible.platter.width, workspaceCard.width), 0f)
        val final = popupFluidReturn(source, start, 1f, closeDuration)
        assertEquals(source, final.drop)
        // This area is outside the anchor, and used to be rejected by both saveLayer(drop)
        // and clipPath(mask), leaving no source shadow until the real anchor returned.
        val shadowPoint = Offset(source.center.x, source.bottom + 5f)
        assertTrue(!final.drop.contains(shadowPoint))
        assertTrue(popupFluidSourceLayerBounds(final.drop, true, 42f).contains(shadowPoint))
        assertEquals(final.drop, popupFluidSourceLayerBounds(final.drop, false, 42f))
    }

    @Test fun reopenResumesTheLateCloseVisualEnvelopeAndAttachedSource() {
        val duration = POPUP_FLUID_CLOSE_MS / 1000f
        val previous = PopupFluidHandoff(
            drop = popupFluidAttachedDrop(workspace, workspaceCard, false, .47f, duration, 3f),
            sourceAlpha = 1f,
            shellAlpha = popupFluidShellAlpha(false, false, .47f, duration),
            shadowStrength = popupFluidShadowScale(false, .47f, duration, 140f, workspaceCard.width),
        )
        assertTrue(previous.shellAlpha < 1f)
        assertEquals(0f, previous.shadowStrength, 0f)
        val nominalReopen = PopupFluidHandoff(workspace, 1f, 1f, .2f)
        assertEquals(previous, popupFluidResolveHandoff(nominalReopen, previous, true, true, 0f))
        val early = popupFluidResolveHandoff(nominalReopen, previous, true, true, .02f)
        assertTrue(early.shellAlpha in previous.shellAlpha..1f)
        assertTrue(early.shadowStrength in 0f..nominalReopen.shadowStrength)
        assertEquals(nominalReopen, popupFluidResolveHandoff(nominalReopen, previous, true, true, .11f))
    }

    @Test fun interruptedOpeningClosesFromItsActualFrameWithoutBrightening() {
        val previous = PopupFluidHandoff(history, .8f, .26f, .18f)
        val nominalClose = PopupFluidHandoff(history, .8f, 1f, .24f)
        assertEquals(previous, popupFluidResolveHandoff(nominalClose, previous, false, false, 0f))
        val closing = nominalClose.copy(shellAlpha = .55f, shadowStrength = .05f)
        val result = popupFluidResolveHandoff(closing, previous, false, false, .15f)
        assertEquals(previous.shellAlpha * closing.shellAlpha, result.shellAlpha, 0.001f)
        assertEquals(closing.shadowStrength, result.shadowStrength, 0.001f)
        assertEquals(0f, popupFluidResolveHandoff(closing.copy(shellAlpha=0f,shadowStrength=0f),
            previous, false, false, .5f).shellAlpha, 0f)
    }

    @Test fun lastPaintedSourceFollowsMovingWindowWithoutResettingOpacity() {
        val pose = popupFluidClosed(workspace)
        val handoff = PopupFluidHandoff(workspace.translate(Offset(4f, -9f)), 1f, .13f, 0f)
        val sample = PopupFluidSample(pose, IntOffset(120, 300), handoff)
        val rebased = sample.handoffAt(IntOffset(125, 275))!!
        assertEquals(handoff.drop.translate(Offset(-5f, 25f)), rebased.drop)
        assertEquals(handoff.sourceAlpha, rebased.sourceAlpha, 0f)
        assertEquals(handoff.shellAlpha, rebased.shellAlpha, 0f)
        assertEquals(handoff.shadowStrength, rebased.shadowStrength, 0f)
    }


    @Test fun bareValueHasOneOpticalEnvelopeButLandsOnActualGlyphs() {
        val source = IntRect(300, 100, 408, 132)
        val placement = popupFluidPlacement(source, IntOffset(150, 85), IntSize(304, 200),
            PopupFluidSpace.None, 4, DsPopupSourceKind.BARE, density = 1f)!!
        val actual = placement.sourceBounds!!
        assertTrue(placement.control.width > actual.width)
        assertTrue(placement.control.height > actual.height)
        assertEquals(actual.center, placement.control.center)
        val settled = popupFluidOpen(placement.control, placement.body, 24f, 1f, .45f)
        val landing = popupFluidReturn(placement.control, settled, 1f, .5f)
        assertEquals(actual, popupFluidSourceGlyphBounds(landing.drop, placement.control, actual))
        val during = popupFluidSourceGlyphBounds(
            Rect(0f, 0f, placement.control.width / 2f, placement.control.height / 2f),
            placement.control, actual,
        )!!
        assertEquals(actual.width / 2f, during.width, .01f)
        assertEquals(actual.height / 2f, during.height, .01f)
    }

    @Test fun controlSourceKeepsExactLegacyPlacementAndLandingGlyph() {
        val placement = popupFluidPlacement(IntRect(50, 50, 98, 98), IntOffset(20, 20),
            IntSize(240, 300), PopupFluidSpace.None, 4)!!
        assertEquals(placement.control, placement.sourceBounds)
        assertEquals(placement.control, popupFluidSourceGlyphBounds(
            placement.control, placement.control, placement.sourceBounds))
    }

    @Test fun extraFileAnchorBandsDoNotSpendSmallWindowMenuHeight() {
        val smallWindow = Constraints(maxWidth = 640, maxHeight = 320)
        val normalSpace = floatingActionPopupFluidSpace(23, 6, 0)
        val fileSpace = floatingActionPopupFluidSpace(23, 6, 124)
        val extra = fileSpace.vertical - normalSpace.vertical
        val loose = popupOverlayMeasureConstraints(smallWindow, extra)
        assertEquals(smallWindow.maxHeight - normalSpace.vertical, loose.maxHeight - fileSpace.vertical)
        assertEquals(smallWindow.maxWidth, loose.maxWidth)
        assertEquals(320, popupOverlayMeasureConstraints(smallWindow, 0).maxHeight)
        assertEquals(Constraints.Infinity, popupOverlayMeasureConstraints(Constraints(), extra).maxHeight)
    }

    @Test fun separatedFileActionMenuKeepsWholeSourceInMotionSpaceAndReturnsThere() {
        val file = IntRect(55, 400, 235, 524)
        val bodySize = IntSize(210, 152)
        val shadow = 4
        val gap = 6
        val space = floatingActionPopupFluidSpace(23, gap, file.height)
        for (offset in listOf(
            IntOffset(file.left - shadow, file.bottom + gap - shadow),
            IntOffset(file.left - shadow, file.top - gap - bodySize.height + shadow),
        )) {
            val physical = space.windowOffset(offset)
            val placement = popupFluidPlacement(file, physical, bodySize, space, shadow)!!
            assertTrue(placement.control.top >= 0f)
            assertTrue(placement.control.bottom <= bodySize.height + space.vertical)
            val open = popupFluidOpen(placement.control, placement.body, 24f, 1f, .45f)
            val close = popupFluidReturn(placement.control, open, 1f, .5f)
            assertEquals(file.center.x.toFloat(), close.drop.center.x + physical.x, 0f)
            assertEquals(file.center.y.toFloat(), close.drop.center.y + physical.y, 0f)
        }
        assertEquals(PopupFluidSpace(23, 23), floatingActionPopupFluidSpace(23, gap, 0))
    }

    @Test fun detachedShortMenuContractsIntoOwnCapsuleWithoutInventedSource() {
        val placement = popupFluidPlacement(null, IntOffset(30, 100), IntSize(280, 200),
            PopupFluidSpace.None, 4, DsPopupSourceKind.DETACHED, capsuleHeight = 40f)!!
        val small = popupFluidPlacement(null, IntOffset(30, 100), IntSize(160, 60),
            PopupFluidSpace.None, 4, DsPopupSourceKind.DETACHED, capsuleHeight = 40f)!!
        assertEquals(placement.body.center, placement.control.center)
        assertEquals(40f, placement.control.height, 0f)
        assertTrue(placement.control.width > small.control.width)
        assertTrue(small.body.width > small.control.width)
        assertEquals(null, placement.sourceBounds)
        val open = popupFluidOpen(placement.control, placement.body, 24f, 1f, .45f)
        val close = popupFluidReturn(placement.control, open, 1f, .5f)
        assertEquals(placement.body, open.platter)
        assertEquals(placement.control, close.drop)
        assertEquals(null, popupFluidSourceGlyphBounds(close.drop, placement.control, placement.sourceBounds))
        assertEquals(0f, popupFluidShellAlpha(false, false, .5f, .5f), 0f)
    }

    @Test fun detachedAndBareReopenContinuouslyFromActualInterruptedPose() {
        val body = Rect(0f, 0f, 240f, 180f)
        val bare = popupFluidBareBounds(Rect(150f, 0f, 205f, 30f), body, 1f)
        for (control in listOf(bare, popupFluidOwnCapsule(body, 40f))) {
            val open = popupFluidOpen(control, body, 24f, 1f, .15f)
            val close = popupFluidReturn(control, open, 1f, .17f)
            assertEquals(open, popupFluidReturn(control, open, 1f, 0f))
            assertEquals(close, popupFluidOpen(control, body, 24f, 1f, 0f, close))
            assertEquals(body, popupFluidOpen(control, body, 24f, 1f, .45f, close).platter)
        }
    }
}
