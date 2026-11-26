package ai.antigem.ui.voice

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowForward
import androidx.compose.material.icons.rounded.HeadsetMic
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.voice.VoiceChatRecord
import ai.antigem.ui.chat.ChatFeedItem

/** "3m 01s" / "42s", as the Antigravity app writes call lengths. */
fun voiceCallLength(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val m = s / 60
    return if (m > 0) "${m}分 ${(s % 60).toString().padStart(2, '0')}秒" else "${s}秒"
}

private fun clockTime(context: Context, ms: Long): String = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(ms))

/**
 * A voice call in the chat, as a wavy-line divider: "Voice call · 2:11 PM · 3m 01s" (tap: its transcript), or
 * "Voice call started · 2:11 PM" while it goes on (tap: the call).
 */
@Composable
fun VoiceCallMarker(item: ChatFeedItem.VoiceCall, onOpen: () -> Unit) {
    val context = LocalContext.current
    val time = clockTime(context, item.startedAt)
    val label = when {
        item.live -> "语音通话开始 · $time"
        item.durationMs != null -> "语音通话 · $time · ${voiceCallLength(item.durationMs)}"
        else -> "语音通话 · $time"
    }
    ai.antigem.ui.components.WaveDivider(
        label = label,
        icon = Icons.Rounded.HeadsetMic,
        tint = if (item.live) AppColors.info else null,
        onClick = onOpen
    )
}

/** The transcript of a saved voice call: what you said, what the voice said, and when it handed work to the agent. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgyVoiceTranscriptSheet(record: VoiceChatRecord, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val subtle = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    val lines = remember(record) { record.lines.filter { it.isHandoff || it.text.isNotBlank() } }
    val subtitle = listOfNotNull(
        record.startedAtMs?.let { clockTime(context, it) },
        record.durationMs?.let { voiceCallLength(it) }
    ).joinToString(" · ")

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
        Column(Modifier.padding(horizontal = 18.dp).padding(bottom = 18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.HeadsetMic, null, tint = AppColors.info, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.agy_voice_transcript_voice_transcript), fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    if (subtitle.isNotBlank()) Text(subtitle, fontSize = 12.sp, color = subtle)
                }
                TextButton(onClick = {
                    val text = lines.joinToString("\n\n") { l ->
                        val t = l.timeMs?.let { "[${clockTime(context, it)}] " } ?: ""
                        when {
                            l.isHandoff -> "${t}已发送给智能体"
                            l.isUser -> "${t}你：${l.text}"
                            else -> "${t}语音：${l.text}"
                        }
                    }
                    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("Voice transcript", text))
                    ai.antigem.ui.components.AppToastHelper.showToast("转录已复制", ai.antigem.ui.components.ChatToastType.SUCCESS)
                }) { Text(stringResource(R.string.copy_text)) }
            }
            Spacer(Modifier.height(12.dp))
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(lines) { _, l ->
                    val time = l.timeMs?.let { clockTime(context, it) }
                    when {
                        l.isHandoff -> Row(
                            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.ArrowForward, null, tint = subtle, modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("已发送给智能体" + (time?.let { " · $it" } ?: ""), fontSize = 11.5.sp, color = subtle)
                        }
                        l.isUser -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                            Text("你" + (time?.let { " · $it" } ?: ""), fontSize = 10.5.sp, color = subtle)
                            Text(
                                l.text, fontSize = 14.5.sp, lineHeight = 20.sp,
                                modifier = Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(14.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                        else -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
                            Text("语音" + (time?.let { " · $it" } ?: ""), fontSize = 10.5.sp, color = AppColors.info.copy(alpha = 0.85f), fontWeight = FontWeight.SemiBold)
                            Text(l.text, fontSize = 14.5.sp, lineHeight = 20.sp, modifier = Modifier.widthIn(max = 320.dp))
                        }
                    }
                }
            }
        }
    }
}
