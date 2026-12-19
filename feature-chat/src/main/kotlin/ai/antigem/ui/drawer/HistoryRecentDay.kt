package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import java.time.Instant
import java.time.ZoneId

internal enum class HistoryRecentDay(val titleRes: Int) {
    TODAY(R.string.chat_history_drawer_day_today),
    YESTERDAY(R.string.chat_history_drawer_day_yesterday),
    EARLIER(R.string.chat_history_drawer_day_earlier),
}

internal fun historyRecentDay(updatedAt: Long, now: Instant, zone: ZoneId): HistoryRecentDay {
    if (updatedAt <= 0L) return HistoryRecentDay.EARLIER
    val day = Instant.ofEpochMilli(updatedAt).atZone(zone).toLocalDate()
    val today = now.atZone(zone).toLocalDate()
    return when {
        day == today -> HistoryRecentDay.TODAY
        day == today.minusDays(1) -> HistoryRecentDay.YESTERDAY
        else -> HistoryRecentDay.EARLIER
    }
}
