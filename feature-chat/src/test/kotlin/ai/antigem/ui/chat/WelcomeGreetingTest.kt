package ai.antigem.ui.chat

import java.time.LocalDate
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class WelcomeGreetingTest {
    @Test
    fun timeOfDayBoundaries() {
        val expected = mapOf(
            "04:59" to WelcomeMoment.NIGHT,
            "05:00" to WelcomeMoment.MORNING,
            "10:59" to WelcomeMoment.MORNING,
            "11:00" to WelcomeMoment.NOON,
            "12:59" to WelcomeMoment.NOON,
            "13:00" to WelcomeMoment.AFTERNOON,
            "17:59" to WelcomeMoment.AFTERNOON,
            "18:00" to WelcomeMoment.EVENING,
            "22:59" to WelcomeMoment.EVENING,
            "23:00" to WelcomeMoment.NIGHT
        )
        expected.forEach { (time, moment) ->
            assertEquals(moment, welcomeMoment(LocalDateTime.parse("2026-12-02T$time")))
        }
    }

    @Test
    fun timeAndCalendarSurprises() {
        val expected = mapOf(
            "2026-12-02T00:00" to WelcomeMoment.MIDNIGHT,
            "2026-12-02T04:04" to WelcomeMoment.NOT_FOUND,
            "2026-12-02T04:05" to WelcomeMoment.NIGHT,
            "2026-12-02T11:11" to WelcomeMoment.WISH,
            "2026-12-02T13:37" to WelcomeMoment.HACKER,
            "2026-12-04T17:00" to WelcomeMoment.FRIDAY,
            "2028-02-29T10:00" to WelcomeMoment.LEAP_DAY,
            "2026-12-31T10:00" to WelcomeMoment.YEAR_END,
            "2026-12-31T13:37" to WelcomeMoment.HACKER
        )
        expected.forEach { (time, moment) ->
            assertEquals(moment, welcomeMoment(LocalDateTime.parse(time)))
        }
    }

    @Test
    fun dailyCopyIsStableAndRotatesByPair() {
        val date = LocalDate.of(2026, 12, 2)
        val first = welcomeCopyIndex(date, 2)
        assertEquals(first, welcomeCopyIndex(date, 2))
        assertEquals(2 - first, welcomeCopyIndex(date.plusDays(1), 2))
        assertEquals(0, welcomeCopyIndex(date, 1))
    }
}
