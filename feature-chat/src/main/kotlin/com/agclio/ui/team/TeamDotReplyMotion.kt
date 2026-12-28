package com.agclio.ui.team

import com.agclio.ui.chat.SwipeQuoteContent
import androidx.compose.runtime.Composable

private val HORIZONTAL_MARKDOWN_BLOCK = Regex(
    """(?m)^[ \t]*(?:`{3,}|~{3,}|\|?[ :]*-{3,}[- :]*\|)""",
)

internal fun hasTeamDotHorizontalContent(text: String): Boolean =
    HORIZONTAL_MARKDOWN_BLOCK.containsMatchIn(text)

/** Keep the common chat swipe's touch slop, haptics and rebound. */
@Composable
internal fun TeamDotSwipeReply(
    text: String,
    enabled: Boolean,
    onReply: (String) -> Unit,
    bubble: @Composable () -> Unit,
) {
    if (enabled && text.isNotBlank()) SwipeQuoteContent(text, onReply, content = bubble) else bubble()
}

