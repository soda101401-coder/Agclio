package ai.antigem.ui.claude

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import android.content.Context
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import ai.antigem.theme.AntiGemDesign
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsMetricBar
import ai.antigem.ui.designsystem.DsStatusTone

/** Plain soft 22dp grouped content card. */
@Composable
fun ClaudeCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    DsGroupedCard(modifier = modifier) {
        Column(Modifier.padding(AntiGemDesign.spacing.cardPadding)) { content() }
    }
}

/** One plan-limit bar: label, percent used, reset time. */
@Composable
fun UsageBar(label: String, usedFraction: Double, resetText: String?, modifier: Modifier = Modifier, compact: Boolean = false) {
    val tone = when {
        usedFraction >= 0.9 -> DsStatusTone.DANGER
        usedFraction >= 0.7 -> DsStatusTone.WARNING
        else -> DsStatusTone.SUCCESS
    }
    val percent = (usedFraction * 100).toInt()
    val valueText = if (resetText != null) stringResource(R.string.claude_ui_kit_percent_used_resets, percent, resetText)
    else stringResource(R.string.claude_ui_kit_percent_used, percent)
    DsMetricBar(
        label = label,
        value = valueText,
        fraction = usedFraction.toFloat().takeIf { it.isFinite() }?.coerceIn(0f, 1f),
        modifier = modifier,
        tone = tone
    )
}

/** "in 2h 14m" / "Tue 09:00" for an ISO-8601 or epoch-seconds reset time. */
fun formatReset(context: Context, iso: String?, epochSeconds: Long? = null): String? {
    val millis = epochSeconds?.let { it * 1000 } ?: iso?.let { runCatching { java.time.OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }
    ?: return null
    val diff = millis - System.currentTimeMillis()
    if (diff <= 0) return context.getString(R.string.claude_ui_kit_reset_now)
    val mins = diff / 60_000
    return when {
        mins < 60 -> context.getString(R.string.claude_ui_kit_reset_in_minutes, mins)
        mins < 24 * 60 -> context.getString(R.string.claude_ui_kit_reset_in_hours_minutes, mins / 60, mins % 60)
        else -> java.text.SimpleDateFormat("EEE HH:mm", java.util.Locale.getDefault()).format(java.util.Date(millis))
    }
}

@Composable
fun formatReset(iso: String?, epochSeconds: Long? = null): String? =
    formatReset(LocalContext.current, iso, epochSeconds)

/** Human label for a Claude permission mode. */
fun permissionModeLabel(context: Context, mode: String): String = when (mode) {
    "default" -> context.getString(R.string.claude_ui_kit_mode_manual)
    "acceptEdits" -> context.getString(R.string.claude_ui_kit_mode_accept_edits)
    "plan" -> context.getString(R.string.claude_ui_kit_mode_plan)
    "auto" -> context.getString(R.string.claude_ui_kit_mode_auto)
    "dontAsk" -> context.getString(R.string.claude_ui_kit_mode_dont_ask)
    "bypassPermissions" -> context.getString(R.string.claude_ui_kit_mode_bypass)
    else -> mode
}

@Composable
fun permissionModeLabel(mode: String): String = permissionModeLabel(LocalContext.current, mode)

fun permissionModeDescription(context: Context, mode: String): String = when (mode) {
    "default" -> context.getString(R.string.claude_ui_kit_mode_desc_manual)
    "acceptEdits" -> context.getString(R.string.claude_ui_kit_mode_desc_accept_edits)
    "plan" -> context.getString(R.string.claude_ui_kit_mode_desc_plan)
    "auto" -> context.getString(R.string.claude_ui_kit_mode_desc_auto)
    "dontAsk" -> context.getString(R.string.claude_ui_kit_mode_desc_dont_ask)
    "bypassPermissions" -> context.getString(R.string.claude_ui_kit_mode_desc_bypass)
    else -> ""
}

@Composable
fun permissionModeDescription(mode: String): String = permissionModeDescription(LocalContext.current, mode)

fun effortLabel(context: Context, level: String?): String = when (level) {
    null -> context.getString(R.string.claude_ui_kit_effort_default)
    "none" -> "关闭"
    "low" -> context.getString(R.string.claude_ui_kit_effort_low)
    "medium" -> context.getString(R.string.claude_ui_kit_effort_medium)
    "high" -> context.getString(R.string.claude_ui_kit_effort_high)
    "xhigh" -> context.getString(R.string.claude_ui_kit_effort_xhigh)
    "max" -> context.getString(R.string.claude_ui_kit_effort_max)
    else -> level.replaceFirstChar { it.uppercase() }
}

@Composable
fun effortLabel(level: String?): String = effortLabel(LocalContext.current, level)
