package com.agclio.ui.designsystem

import com.agclio.theme.AppMotion
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class SearchMorphGeometryTest {
    private val field = Rect(16f, 0f, 300f, 46f)
    private val circle = Rect(320f, 1f, 364f, 45f)
    private val slot = Rect(278f, 5f, 314f, 41f)

    @Test fun actualStandaloneAndGroupedSearchSourceReturnToTheirExactGlyphAndShell() {
        for (source in listOf(circle, slot)) {
            val closed = searchMorphFrame(0f, source, field, 24f, false)
            assertEquals(source, closed.shell)
            assertEquals(source.center, closed.glyph)
            assertEquals(0f, closed.bodyAlpha, 0f)
            assertEquals(0f, closed.actionAlpha, 0f)
            assertEquals(1f, closed.collapsedAlpha, 0f)
            val open = searchMorphFrame(1f, source, field, 24f, false)
            assertEquals(field, open.shell)
            assertEquals(Offset(40f, 23f), open.glyph)
            assertEquals(1f, open.bodyAlpha, 0f)
            assertEquals(0f, open.collapsedAlpha, 0f)
        }
    }

    @Test fun captureOwnsOnlyClickedSourceUntilSettledAndNoSourceRouteNeverTakesAButton() {
        val anchor = DsJellySearchAnchor()
        anchor.measured = SearchMorphSource(circle, false, Color.Black)
        // A bottom-dock/open-programmatically action has no clicked local source.
        anchor.updateOwnership(true)
        assertNull(anchor.captured)
        assertFalse(anchor.takenOver)
        anchor.updateOwnership(false)
        anchor.capture()
        anchor.updateOwnership(true)
        assertTrue(anchor.takenOver)
        assertEquals(circle, anchor.captured?.bounds)
        anchor.measured = SearchMorphSource(slot, true, Color.Black)
        anchor.capture()
        assertEquals(circle, anchor.captured?.bounds)
        anchor.updateOwnership(false)
        assertNull(anchor.captured)
        assertFalse(anchor.takenOver)
        anchor.capture()
        anchor.updateOwnership(true)
        assertEquals(slot, anchor.captured?.bounds)
        assertTrue(anchor.captured?.grouped == true)
    }

    @Test fun bottomDockHasNoInventedTopbarButtonAndFadesItsSelfContainedGeometry() {
        val closed = searchMorphFrame(0f, null, field, 24f, false)
        assertEquals(field.center, closed.shell.center)
        assertEquals(0f, closed.shellAlpha, 0f)
        assertEquals(0f, closed.bodyAlpha, 0f)
        assertEquals(field, searchMorphFrame(1f, null, field, 24f, false).shell)
    }

    @Test fun flankActionFollowsThePhysicalFieldAndLandsInOriginalSlot() {
        for (onRight in listOf(false, true)) {
            val targets = searchMorphTargets(400f, 46f, 0f, 0f, 0f, 0f, 46f, 44f, 8f, onRight, false)
            val middle = searchMorphFrame(.5f, circle, targets.field, 24f, false)
            val moving = searchMorphActionBounds(middle.shell, targets.action, middle.actionAlpha, 8f, onRight)
            assertTrue(moving != targets.action)
            assertEquals(targets.action, searchMorphActionBounds(targets.field, targets.action, 1f, 8f, onRight))
        }
    }

    @Test fun actualRowDirectionsPreservePaddingForHistoryAndLeadingBackControls() {
        val history = searchMorphTargets(400f, 46f, 0f, 0f, 0f, 0f, 46f, 44f, 8f, true, false)
        assertEquals(Rect(0f, 0f, 348f, 46f), history.field)
        assertEquals(356f, history.action.left, 0f)
        val reader = searchMorphTargets(400f, 62f, 12f, 12f, 8f, 8f, 46f, 44f, 8f, false, false)
        assertEquals(Rect(64f, 8f, 388f, 54f), reader.field)
        assertEquals(12f, reader.action.left, 0f)
        val files = searchMorphTargets(400f, 56f, 12f, 12f, 4f, 4f, 46f, 48f, 4f, false, true)
        assertEquals(12f, files.field.left, 0f)
        assertEquals(340f, files.action.left, 0f)
        assertEquals(files.field.right - 24f, searchMorphFrame(1f, slot, files.field, 24f, true).glyph.x, 0f)
    }

    @Test fun overshootIsVisibleWhileOpticsRemainBoundedAndBodyIsNeverSquashed() {
        val open = searchMorphFrame(1.028f, circle, field, 24f, false)
        val close = searchMorphFrame(-.028f, circle, field, 24f, false)
        assertTrue(open.shell.width > field.width)
        assertTrue(close.shell.width < circle.width)
        assertEquals(1f, open.bodyAlpha, 0f)
        assertEquals(0f, close.bodyAlpha, 0f)
        for (progress in listOf(-.028f, .1f, .4f, .9f, 1.028f)) {
            val frame = searchMorphFrame(progress, circle, field, 24f, false)
            val content = searchMorphBodyBounds(frame.shell, field, false)
            assertEquals(field.width, content.width, .001f)
            assertEquals(field.height, content.height, .001f)
            assertEquals(frame.shell.left, content.left, .001f)
            assertTrue(frame.bodyAlpha in 0f..1f)
        }
    }

    @Test fun reverseUsingCurrentSpringVelocityKeepsGeometryAndGlyphContinuous() {
        val opening = TargetBasedAnimation(AppMotion.Springs.searchCancelLink(), Float.VectorConverter, 0f, 1f)
        val t = 70_000_000L
        val value = opening.getValueFromNanos(t)
        val velocity = opening.getVelocityVectorFromNanos(t)
        assertTrue(velocity.value > 0f)
        val reverse = TargetBasedAnimation(AppMotion.Springs.searchCancelClose(), Float.VectorConverter, value, 0f, velocity)
        assertEquals(velocity.value, reverse.getVelocityVectorFromNanos(0).value, .001f)
        assertEquals(searchMorphFrame(value, circle, field, 24f, false),
            searchMorphFrame(reverse.getValueFromNanos(0), circle, field, 24f, false))
        assertTrue(reverse.getValueFromNanos(5_000_000) > value)
        assertEquals(circle, searchMorphFrame(reverse.getValueFromNanos(reverse.durationNanos), circle, field, 24f, false).shell)
    }

    @Test fun closingRetainsOnlyTheLastVisibleValueWhileNewEditUsesTheLiveValue() {
        assertEquals("prior query", searchMorphDisplayValue("", "prior query", false))
        assertEquals("new query", searchMorphDisplayValue("new query", "prior query", true))
        assertEquals(0f, searchMorphFrame(.2f, circle, field, 24f, false).bodyAlpha, 0f)
    }
}
