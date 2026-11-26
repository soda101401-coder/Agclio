package ai.antigem.ui.components

import ai.antigem.core.resources.R
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DataObject
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import ai.antigem.theme.isAppInDarkTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun ReplyUsageLink(
    message: ChatMessage,
    usage: TokenUsage,
    @Suppress("UNUSED_PARAMETER") agent: AgentKind?,
    @Suppress("UNUSED_PARAMETER") displayModel: String?,
    onViewPayload: (() -> Unit)?
) {
    var showDetails by remember(message.id) { mutableStateOf(false) }
    val duration = remember(usage.durationMs) {
        if (usage.durationMs > 0L) durationText(usage.durationMs) else ""
    }
    Text(
        text = duration.ifBlank { stringResource(R.string.reply_usage_short) },
        modifier = Modifier
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.reply_usage_title),
                onClick = { showDetails = true }
            )
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .wrapContentSize(Alignment.CenterEnd)
            .padding(horizontal = 6.dp),
        color = if (isAppInDarkTheme()) Color(0xFF999999) else Color(0xFF888888),
        fontSize = 13.sp
    )
    if (showDetails) {
        TokenUsageDetailsSheet(
            usage = usage,
            onViewPayload = onViewPayload,
            onDismiss = { showDetails = false },
            stepCount = usage.stepCount ?: 0
        )
    }
}

/** The model name as the usage pill shows it (short); the sheet shows the full id. */
fun shortModelName(model: String): String = model.substringAfterLast('/').removePrefix("claude-")

private fun grouped(n: Int): String = String.format(Locale.US, "%,d", n)

private fun durationText(ms: Long): String = when {
    ms < 1000 -> "$ms 毫秒"
    ms < 60_000 -> {
        val sec = ms / 1000.0
        if (sec >= 10.0) "${sec.toInt()} 秒" else String.format(Locale.US, "%.1f 秒", sec)
    }
    else -> "${ms / 60_000} 分 ${(ms % 60_000) / 1000} 秒"
}

private fun formatUpdatedAt(ms: Long): String {
    if (ms <= 0L) return ""
    return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))
}

@Composable
private fun CleanStatRow(
    label: String,
    value: String,
    onClick: (() -> Unit)? = null
) {
    val rowModifier = Modifier
        .fillMaxWidth()
        .then(
            if (onClick != null) Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onClick)
            else Modifier
        )
        .padding(vertical = 8.dp)
    Row(
        modifier = rowModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            fontSize = 14.sp,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Clean grouped key-value sheet for one reply's turn execution statistics (Plan B detail view).
 * Minimal developer-tool hierarchy: left muted label, right aligned monospace value, no decorative icons/cards.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TokenUsageDetailsSheet(
    usage: TokenUsage,
    onViewPayload: (() -> Unit)?,
    onDismiss: () -> Unit,
    stepCount: Int = 0
) {
    val context = LocalContext.current
    val effectiveSource = if (usage.isEstimated && usage.source == MetricSource.EXACT) {
        MetricSource.ESTIMATED
    } else {
        usage.source
    }
    val dividerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "本轮执行统计",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (effectiveSource != MetricSource.EXACT) {
                    MetricSourceBadge(effectiveSource)
                }
            }

            Spacer(Modifier.height(10.dp))

            // Group 1: Model & Timing
            usage.model?.takeIf { it.isNotBlank() }?.let { model ->
                CleanStatRow(
                    label = "模型",
                    value = model.substringAfter('/').takeIf { model.contains('/') } ?: model,
                    onClick = {
                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                            .setPrimaryClip(ClipData.newPlainText("Model", model))
                        Toast.makeText(context, "模型名称已复制", Toast.LENGTH_SHORT).show()
                    }
                )
                if (model.contains('/')) {
                    CleanStatRow(label = "提供商", value = model.substringBefore('/'))
                }
            }
            if (usage.durationMs > 0) {
                CleanStatRow(label = "执行时间", value = durationText(usage.durationMs))
            }
            usage.firstTokenLatencyMs?.takeIf { it > 0 }?.let { ttft ->
                CleanStatRow(label = "首 Token 延迟", value = durationText(ttft))
            }
            usage.tokensPerSecond?.takeIf { it > 0.0 }?.let { tps ->
                CleanStatRow(label = "生成速度", value = String.format(Locale.US, "%.1f tok/s", tps))
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = dividerColor)

            // Group 2: Tokens & Cache
            CleanStatRow(label = "输入", value = "${grouped(usage.promptTokens)} tokens")
            CleanStatRow(label = "输出", value = "${grouped(usage.outputTokens)} tokens")
            if (usage.reasoningTokens > 0) {
                CleanStatRow(label = "推理", value = "${grouped(usage.reasoningTokens)} tokens")
            }
            if (usage.cachedTokens > 0) {
                CleanStatRow(label = "缓存读取", value = "${grouped(usage.cachedTokens)} tokens")
                val denom = usage.promptTokens + usage.cachedTokens
                if (denom > 0) {
                    val pct = ((usage.cachedTokens.toDouble() / denom) * 100.0).toInt().coerceIn(0, 100)
                    CleanStatRow(label = "缓存命中", value = "$pct%")
                }
            }
            if (usage.cacheCreationTokens > 0) {
                CleanStatRow(label = "缓存写入", value = "${grouped(usage.cacheCreationTokens)} tokens")
            }

            // Group 3: Steps, Requests & Cost
            val hasMetaGroup = stepCount > 0 || usage.requestCount > 0 ||
                (usage.costUsd != null && usage.costUsd!! > 0.0) || usage.updatedAtMs > 0L
            if (hasMetaGroup) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = dividerColor)
                if (stepCount > 0) {
                    CleanStatRow(label = "执行步骤", value = stepCount.toString())
                }
                if (usage.requestCount > 0) {
                    CleanStatRow(label = "模型请求", value = "${usage.requestCount} 次")
                }
                usage.costUsd?.takeIf { it > 0.0 }?.let { cost ->
                    CleanStatRow(label = "费用", value = String.format(Locale.US, "$%.4f", cost))
                }
                val updatedStr = formatUpdatedAt(usage.updatedAtMs)
                if (updatedStr.isNotEmpty()) {
                    CleanStatRow(label = "更新时间", value = updatedStr)
                }
            }

            if (onViewPayload != null) {
                Spacer(Modifier.height(14.dp))
                OutlinedButton(
                    onClick = { onDismiss(); onViewPayload() },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Outlined.DataObject, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.token_usage_details_sheet_view_raw_payload))
                }
            }
        }
    }
}
