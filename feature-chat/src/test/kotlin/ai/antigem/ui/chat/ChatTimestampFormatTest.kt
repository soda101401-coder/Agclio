package ai.antigem.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class ChatTimestampFormatTest {
    private val tz = TimeZone.getTimeZone("Asia/Shanghai")

    private fun epoch(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance(tz, Locale.US).apply {
            clear()
            set(year, month - 1, day, hour, minute, 0)
        }.timeInMillis

    @Test
    fun formatsGeminiStyleInChineseLocale() {
        val now = epoch(2026, 12, 20, 10, 30)
        assertEquals(
            "今天 · 09:15",
            ChatFeedCache.formatGeminiDayLabel(epoch(2026, 12, 20, 9, 15), now, Locale.SIMPLIFIED_CHINESE, tz)
        )
        assertEquals(
            "昨天 · 23:43",
            ChatFeedCache.formatGeminiDayLabel(epoch(2026, 12, 19, 23, 43), now, Locale.SIMPLIFIED_CHINESE, tz)
        )
        assertEquals(
            "12月18日 · 23:29",
            ChatFeedCache.formatGeminiDayLabel(epoch(2026, 12, 18, 23, 29), now, Locale.SIMPLIFIED_CHINESE, tz)
        )
        assertEquals(
            "2025年12月19日 · 23:29",
            ChatFeedCache.formatGeminiDayLabel(epoch(2025, 12, 19, 23, 29), now, Locale.SIMPLIFIED_CHINESE, tz)
        )
    }

    @Test
    fun formatsGeminiStyleInEnglishLocale() {
        val now = epoch(2026, 12, 20, 10, 30)
        assertEquals(
            "Today · 09:15",
            ChatFeedCache.formatGeminiDayLabel(epoch(2026, 12, 20, 9, 15), now, Locale.US, tz)
        )
        assertEquals(
            "Yesterday · 23:43",
            ChatFeedCache.formatGeminiDayLabel(epoch(2026, 12, 19, 23, 43), now, Locale.US, tz)
        )
        assertEquals(
            "Dec 18 · 23:29",
            ChatFeedCache.formatGeminiDayLabel(epoch(2026, 12, 18, 23, 29), now, Locale.US, tz)
        )
        assertEquals(
            "Dec 19, 2025 · 23:29",
            ChatFeedCache.formatGeminiDayLabel(epoch(2025, 12, 19, 23, 29), now, Locale.US, tz)
        )
    }
}
