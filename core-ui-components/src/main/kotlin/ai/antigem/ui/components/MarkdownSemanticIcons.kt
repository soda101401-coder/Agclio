package ai.antigem.ui.components

import ai.antigem.theme.AppColors
import ai.antigem.theme.chatContentColors
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Chat message hosts opt in; shared Markdown outside the conversation keeps theme status colors. */
val LocalChatMarkdownStatusPalette = compositionLocalOf { false }

private enum class SemanticEmojiTone { SUCCESS, DANGER, WARNING, HINT, ACCENT, MUTED }

private data class SemanticEmojiSpec(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val tone: SemanticEmojiTone
)

internal val SEMANTIC_EMOJI_REGEX = Regex(
    "(?:\u2705|\u2611\uFE0F?|\u2714\uFE0F?|\u274C|\u2716\uFE0F?|\u26A0\uFE0F?|\u2139\uFE0F?|\uD83D\uDCA1|\u2728|\uD83D\uDCCC|\uD83D\uDCCD|\uD83D\uDD12|\uD83D\uDD10|\uD83D\uDD13|\uD83D\uDD0D|\uD83D\uDD0E)"
)

private fun resolveSemanticEmoji(raw: String): SemanticEmojiSpec? = when (raw.replace("\uFE0F", "")) {
    "\u2705", "\u2611" -> SemanticEmojiSpec(PhosphorDuotoneIcons.CheckCircle, SemanticEmojiTone.SUCCESS)
    "\u2714" -> SemanticEmojiSpec(PhosphorDuotoneIcons.Check, SemanticEmojiTone.SUCCESS)
    "\u274C", "\u2716" -> SemanticEmojiSpec(PhosphorDuotoneIcons.XCircle, SemanticEmojiTone.DANGER)
    "\u26A0" -> SemanticEmojiSpec(PhosphorDuotoneIcons.Warning, SemanticEmojiTone.WARNING)
    "\u2139" -> SemanticEmojiSpec(PhosphorDuotoneIcons.Info, SemanticEmojiTone.ACCENT)
    "\uD83D\uDCA1" -> SemanticEmojiSpec(PhosphorDuotoneIcons.Lightbulb, SemanticEmojiTone.HINT)
    "\u2728" -> SemanticEmojiSpec(PhosphorDuotoneIcons.Sparkle, SemanticEmojiTone.ACCENT)
    "\uD83D\uDCCC", "\uD83D\uDCCD" -> SemanticEmojiSpec(PhosphorDuotoneIcons.PushPin, SemanticEmojiTone.MUTED)
    "\uD83D\uDD12", "\uD83D\uDD10" -> SemanticEmojiSpec(PhosphorDuotoneIcons.LockSimple, SemanticEmojiTone.MUTED)
    "\uD83D\uDD13" -> SemanticEmojiSpec(PhosphorDuotoneIcons.LockSimpleOpen, SemanticEmojiTone.MUTED)
    "\uD83D\uDD0D", "\uD83D\uDD0E" -> SemanticEmojiSpec(PhosphorDuotoneIcons.MagnifyingGlass, SemanticEmojiTone.MUTED)
    else -> null
}

/**
 * Appends plain Markdown text (outside code spans/blocks), replacing common status/cue
 * emojis with vector glyphs via [InlineTextContent]
 * while preserving the original characters in `alternateText` for copy/accessibility.
 */
internal fun appendPlainTextWithSemanticIcons(
    builder: AnnotatedString.Builder,
    text: String,
    inlineContentMap: MutableMap<String, InlineTextContent>,
    muted: Boolean
) {
    if (text.isEmpty()) return
    var cursor = 0
    for (match in SEMANTIC_EMOJI_REGEX.findAll(text)) {
        val start = match.range.first
        if (start > cursor) {
            builder.append(text.substring(cursor, start))
        }
        val raw = match.value
        val spec = resolveSemanticEmoji(raw)
        if (spec != null) {
            // 递归嵌套（加粗/斜体里的 emoji）会合并各自的 inlineContentMap，
            // 用 size 生成 id 会与外层撞号，导致两个不同 emoji 渲染成同一个图标。
            val iconId = "sem_emoji_${raw.hashCode()}_$start"
            builder.appendInlineContent(iconId, alternateText = raw)
            inlineContentMap[iconId] = InlineTextContent(
                placeholder = Placeholder(
                    width = 17.sp,
                    height = 17.sp,
                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter
                )
            ) {
                // Inline content can come from a shared text cache. Read the scope and current
                // palette at composition time, not where the cached text is parsed.
                val useChatPalette = LocalChatMarkdownStatusPalette.current
                val baseTint = when (spec.tone) {
                    SemanticEmojiTone.SUCCESS -> if (useChatPalette) chatContentColors().success else AppColors.success
                    SemanticEmojiTone.DANGER -> if (useChatPalette) chatContentColors().error else AppColors.danger
                    SemanticEmojiTone.WARNING -> if (useChatPalette) chatContentColors().warning else AppColors.warning
                    SemanticEmojiTone.HINT -> AppColors.warning
                    SemanticEmojiTone.ACCENT -> MaterialTheme.colorScheme.primary
                    SemanticEmojiTone.MUTED -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                val tint = if (muted) baseTint.copy(alpha = 0.65f) else baseTint
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = spec.icon,
                        contentDescription = raw,
                        tint = tint,
                        modifier = Modifier.size(15.5.dp)
                    )
                }
            }
        } else {
            builder.append(raw)
        }
        cursor = match.range.last + 1
    }
    if (cursor < text.length) {
        builder.append(text.substring(cursor))
    }
}
