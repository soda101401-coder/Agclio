package ai.antigem.ui.chat

import java.util.Locale

internal fun formatTokensCompact(
    tokens: Long,
    upperK: Boolean = false,
    millionDecimals: Int = 1,
): String = when {
    tokens >= 1_000_000L -> String.format(Locale.US, "%.${millionDecimals}fM", tokens / 1_000_000.0)
    tokens >= 1_000L -> String.format(Locale.US, if (upperK) "%.1fK" else "%.1fk", tokens / 1_000.0)
    else -> tokens.toString()
}

internal fun formatDurationCompact(ms: Long): String {
    if (ms <= 0L) return "0ms"
    if (ms < 1_000L) return "${ms}ms"
    val secs = ms / 1000.0
    if (secs < 60.0) return String.format(Locale.US, "%.1fs", secs)
    val mins = ms / 60_000L
    val remSec = (ms % 60_000L) / 1000L
    return "${mins}m${remSec}s"
}
