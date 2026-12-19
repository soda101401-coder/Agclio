package ai.antigem.ui.drawer

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryRecentDayTest {
    private val zone = ZoneId.of("America/New_York")
    private val now = Instant.parse("2026-03-09T05:30:00Z")

    @Test
    fun groupsByLocalCalendarDayAcrossDaylightSaving() {
        assertEquals(HistoryRecentDay.TODAY, day("2026-03-09T04:00:00Z"))
        assertEquals(HistoryRecentDay.YESTERDAY, day("2026-03-09T03:59:59Z"))
        assertEquals(HistoryRecentDay.YESTERDAY, day("2026-03-08T05:00:00Z"))
        assertEquals(HistoryRecentDay.EARLIER, day("2026-03-08T04:59:59Z"))
    }

    @Test
    fun unknownTimestampDoesNotAppearAsToday() {
        assertEquals(HistoryRecentDay.EARLIER, historyRecentDay(0, now, zone))
        assertEquals(HistoryRecentDay.EARLIER, historyRecentDay(-1, now, zone))
    }

    private fun day(time: String) = historyRecentDay(Instant.parse(time).toEpochMilli(), now, zone)
}
