package ai.antigem.ui.designsystem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DsBottomNoticeTest {
    @Test fun shortMeasuredCardHasOneStopAndNoFirstHalfSheetWhileUnmeasured() {
        val measured = 100f
        val width = 400f
        val inset = 8f
        val scale = DsSnapSheetMath.scaleAt(1f, width, inset)
        assertTrue(DsSnapSheetMath.contentFitPlan(0f, 800f, width, inset).stops.isEmpty())
        val plan = DsSnapSheetMath.contentFitPlan(measured, 800f, width, inset)
        assertFalse(plan.promote)
        assertEquals(1, plan.stops.size)
        assertEquals(104f, plan.stops.single(), .001f)
        assertEquals(measured, DsSnapSheetMath.compensatedHeight(plan.stops.single(), 0f, 0f, 0f, inset, 1f, scale), .001f)
        assertEquals(0f, DsSnapSheetMath.reach(plan.stops.single(), 450f, 720f), 0f)
    }

    @Test fun tallOrKeyboardConstrainedContentUsesExactlyTheExistingPolicy() {
        val overflow = DsSnapSheetMath.contentFitPlan(510f, 800f, 400f, 8f)
        assertTrue(overflow.promote)
        assertEquals(DsSnapSheetMath.computeStopsPx(510f, 800f), overflow.stops)
        val constrained = DsSnapSheetMath.contentFitPlan(
            410f, 800f, 400f, 8f, imePx = 480f, peakEasePx = 120f, keyboardUnfloatPx = 120f,
        )
        assertTrue(constrained.promote)
        assertEquals(DsSnapSheetMath.computeStopsPx(410f,800f,imePx=480f,peakEasePx=120f), constrained.stops)
        val keyboardFit = DsSnapSheetMath.contentFitPlan(
            180f, 800f, 400f, 8f, imePx=250f, peakEasePx=120f, keyboardUnfloatPx=120f,
        )
        assertFalse(keyboardFit.promote)
        assertEquals(listOf(180f), keyboardFit.stops)
    }

    @Test fun compactReleaseHasNoUpperDetentAndCanDismissDownward() {
        val stops = DsSnapSheetMath.contentFitPlan(170f, 800f, 400f, 8f).stops
        val h = stops.single()
        assertEquals(0, DsSnapSheetMath.projectedTargetIndex(h, 1200f, stops, 0f, true))
        assertEquals(-1, DsSnapSheetMath.projectedTargetIndex(h, -1600f, stops, 0f, true))
    }

    @Test fun previewIsBoundedByActualLinesAndExplicitlyTruncated() {
        assertEquals("real one\nreal two", bottomNoticePreview(listOf("real one", "real two")))
        assertEquals("a\nb\nc…", bottomNoticePreview(listOf("a\nb", "c", "d", "e")))
        assertEquals("", bottomNoticePreview(emptyList()))
    }

    @Test fun oneActionOnlyAfterLandingOwnerDismissalAndNoDoubleFire() {
        val exit = DsBottomNoticeExit()
        val events = mutableListOf<String>()
        exit.request({ events.add("details") }, { events.add("start") })
        exit.request({ events.add("other") }, { events.add("start2") })
        assertTrue(exit.closing)
        assertEquals(listOf("start"), events)
        exit.started()
        exit.complete { events.add("removed") }
        exit.complete { events.add("removed2") }
        assertEquals(listOf("start", "removed", "details"), events)
    }

    @Test fun outsideOrBackCloseCannotTakeALaterAction() {
        val exit = DsBottomNoticeExit()
        val events = mutableListOf<String>()
        exit.started()
        exit.request({ events.add("details") }, { events.add("start") })
        exit.complete { events.add("removed") }
        assertEquals(listOf("removed"), events)
    }
}
