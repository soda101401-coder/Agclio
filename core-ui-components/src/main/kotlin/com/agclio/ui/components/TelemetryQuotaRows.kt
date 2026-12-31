package com.agclio.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.agclio.core.resources.R

/** Rust's observed account-quota deltas are not conversation token or cost totals. */
internal data class ObservedQuotaDelta(
    val bucket: String?,
    val duration: Long?,
    val unit: Char?,
    val delta: String
)

private val quotaDeltaPattern = Regex("""^(.+?)\s+([+-][0-9]+(?:\.[0-9]+)?%)$""")
private val quotaWindowPattern = Regex("""^(?:(.*?)\s+)?([0-9]+)([dhm])$""")

/** Preserve the native rounded sign/value, without assigning it to a guessed window. */
internal fun observedQuotaDeltas(label: String?): List<ObservedQuotaDelta> =
    label.orEmpty().split(" · ").mapNotNull { entry ->
        val match = quotaDeltaPattern.matchEntire(entry.trim()) ?: return@mapNotNull null
        val tag = match.groupValues[1]
        val window = quotaWindowPattern.matchEntire(tag)
        val bucket = (window?.groupValues?.get(1) ?: tag).ifBlank { null }
        // AGY emits the native English quota label followed by the same window duration.
        // Localize these protocol labels, retaining any distinct model/pool names.
        val remainingLabel = when {
            bucket.equals("Weekly Limit Remaining", true) -> 7L to 'd'
            bucket.equals("Five Hour Limit Remaining", true) -> 5L to 'h'
            else -> null
        }
        val duration = window?.groupValues?.get(2)?.toLongOrNull() ?: remainingLabel?.first
        val unit = window?.groupValues?.get(3)?.singleOrNull() ?: remainingLabel?.second
        ObservedQuotaDelta(
            bucket = bucket.takeUnless { remainingLabel != null && duration == remainingLabel.first && unit == remainingLabel.second },
            duration = duration,
            unit = unit,
            delta = match.groupValues[2]
        )
    }

@Composable
internal fun ObservedQuotaDeltaRows(label: String?) {
    observedQuotaDeltas(label).forEach { row ->
        val period = row.duration?.let { duration ->
            when (row.unit) {
                'd' -> stringResource(R.string.chat_telemetry_quota_days, duration)
                'h' -> stringResource(R.string.chat_telemetry_quota_hours, duration)
                'm' -> stringResource(R.string.chat_telemetry_quota_minutes, duration)
                else -> null
            }
        }
        val windowName = listOfNotNull(row.bucket, period).joinToString(" · ")
        CleanStatRow(
            label = stringResource(R.string.chat_telemetry_quota_window_change, windowName),
            value = row.delta,
            labelMaxLines = 2,
        )
    }
}
