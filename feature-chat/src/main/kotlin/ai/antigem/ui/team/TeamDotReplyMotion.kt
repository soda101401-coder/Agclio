package ai.antigem.ui.team

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.chat.SwipeQuoteContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer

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

@Composable
internal fun Modifier.teamDotReplyBackdrop(active: Boolean): Modifier {
    val dim by animateFloatAsState(
        targetValue = if (active) 0.55f else 1f,
        animationSpec = AppMotion.Springs.gentle(AgclioDesign.reducedMotion),
        label = "team_dot_reply_backdrop",
    )
    return graphicsLayer { alpha = dim.coerceIn(0f, 1f) }
}
