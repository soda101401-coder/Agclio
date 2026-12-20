package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSolidFloatingSurface
import ai.antigem.ui.designsystem.dsAgentStatusEnter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** A view of the newly appended Markdown, never a second copy of the draft or send payload. */
class ChatComposerSwipeQuote(
    private val start: Int,
    private val insertion: String,
    val snippet: String,
) {
    private val end = start + insertion.length
    private var requestFocus = true

    internal fun hasNoVisibleText(text: CharSequence): Boolean = start == 0 && end == text.length && matches(text)

    internal fun matches(text: CharSequence): Boolean =
        start >= 0 && end <= text.length && text.subSequence(start, end).contentEquals(insertion)

    // Keep separated prose on both sides from being joined if the user types after quoting.
    internal fun visibleSeparator(text: CharSequence): String =
        if (start > 0 && end < text.length && text[start - 1] != '\n' && text[end] != '\n') "\n" else ""

    internal fun hideFrom(buffer: TextFieldBuffer): Boolean {
        val text = buffer.asCharSequence()
        if (!matches(text)) return false
        buffer.replace(start, end, visibleSeparator(text))
        return true
    }

    internal fun clear(state: TextFieldState) {
        state.edit {
            val text = asCharSequence()
            if (matches(text)) replace(start, end, visibleSeparator(text))
        }
    }

    internal fun consumeFocusRequest(): Boolean = requestFocus.also { requestFocus = false }
}

@Composable
internal fun SwipeQuoteComposerPreview(
    quote: ChatComposerSwipeQuote,
    textFieldState: TextFieldState,
    focusRequester: FocusRequester,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(quote) {
        if (quote.consumeFocusRequest() &&
            runCatching { focusRequester.requestFocus() }.getOrDefault(false)
        ) {
            keyboard?.show()
        }
    }
    ChatReplyPreviewBar(
        snippet = quote.snippet,
        onClear = { quote.clear(textFieldState) },
        modifier = Modifier.dsAgentStatusEnter(animate = true, enterKey = quote),
    )
}

@Composable
fun ChatReplyPreviewBar(snippet: String, onClear: () -> Unit, modifier: Modifier = Modifier) {
    DsSolidFloatingSurface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AgclioDesign.radii.lg),
    ) {
        Row(
            modifier = Modifier.padding(start = AgclioDesign.spacing.md, end = AgclioDesign.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChatReplyPreviewLine(snippet, Modifier.weight(1f))
            DsCircleIconButton(
                icon = DsRoundedIcons.Close,
                contentDescription = stringResource(R.string.team_dot_clear_history_cancel),
                onClick = onClear,
                size = 34.dp,
                iconSize = AgclioDesign.iconSizes.sm,
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun ChatReplyPreviewLine(snippet: String, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier.widthIn(max = 310.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        Icon(DsRoundedIcons.Reply, null, Modifier.size(AgclioDesign.iconSizes.sm), tint = color)
        Text(
            text = snippet.replace('\n', ' ').replace('\r', ' '),
            style = MaterialTheme.typography.bodySmall,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
