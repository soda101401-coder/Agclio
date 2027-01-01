package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSolidFloatingSurface
import com.agclio.ui.designsystem.dsAgentStatusEnter
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** A view of the newly appended Markdown quote span, never a second copy of the draft or send payload. */
class ChatComposerSwipeQuote(
    private val start: Int,
    private val insertion: String,
    val snippet: String,
    val originalSnippet: String = snippet,
) {
    private val end = start + insertion.length
    private var requestFocus = true

    val isModified: Boolean
        get() = snippet.trim() != originalSnippet.trim()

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

    /**
     * Replaces only the quoted Markdown span inside [state] while preserving all user text
     * before and after the quote, returning a fresh [ChatComposerSwipeQuote] pointing at the new span.
     */
    fun updateSnippet(state: TextFieldState, newSnippet: String): ChatComposerSwipeQuote? {
        val cleaned = newSnippet.trim()
        if (cleaned.isEmpty()) return null
        val currentText = state.text
        if (!matches(currentText)) return null
        val leading = if (insertion.startsWith("\n\n")) "\n\n" else ""
        val newInsertion = leading + cleaned.lines().joinToString("\n") { "> $it" } + "\n\n"
        state.edit {
            if (matches(asCharSequence())) {
                replace(start, end, newInsertion)
            }
        }
        return ChatComposerSwipeQuote(
            start = start,
            insertion = newInsertion,
            snippet = cleaned,
            originalSnippet = originalSnippet,
        ).also { it.requestFocus = false }
    }

    internal fun consumeFocusRequest(): Boolean = requestFocus.also { requestFocus = false }
}

@Composable
internal fun SwipeQuoteComposerPreview(
    quote: ChatComposerSwipeQuote,
    textFieldState: TextFieldState,
    focusRequester: FocusRequester,
    onUpdateQuote: ((ChatComposerSwipeQuote) -> Unit)? = null,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(quote) {
        if (quote.consumeFocusRequest() &&
            runCatching { focusRequester.requestFocus() }.getOrDefault(false)
        ) {
            keyboard?.show()
        }
    }
    SwipeQuoteEditableCard(
        quote = quote,
        onCommitEdit = { updatedText ->
            val updated = quote.updateSnippet(textFieldState, updatedText)
            if (updated != null) {
                onUpdateQuote?.invoke(updated)
            }
            if (runCatching { focusRequester.requestFocus() }.getOrDefault(false)) {
                keyboard?.show()
            }
        },
        onRestoreOriginal = {
            val restored = quote.updateSnippet(textFieldState, quote.originalSnippet)
            if (restored != null) {
                onUpdateQuote?.invoke(restored)
            }
        },
        onClear = { quote.clear(textFieldState) },
        canEdit = onUpdateQuote != null,
        modifier = Modifier
            .padding(bottom = 8.dp)
            .dsAgentStatusEnter(animate = true, enterKey = quote.originalSnippet),
    )
}

@Composable
internal fun SwipeQuoteEditableCard(
    quote: ChatComposerSwipeQuote,
    onCommitEdit: (String) -> Unit,
    onRestoreOriginal: () -> Unit,
    onClear: () -> Unit,
    canEdit: Boolean,
    modifier: Modifier = Modifier,
) {
    var isEditing by remember(quote.originalSnippet) { mutableStateOf(false) }
    var draftText by remember(quote.snippet, quote.originalSnippet) { mutableStateOf(quote.snippet) }
    val editorFocus = remember { FocusRequester() }
    val accent = MaterialTheme.colorScheme.primary

    LaunchedEffect(isEditing) {
        if (isEditing) {
            runCatching { editorFocus.requestFocus() }
        }
    }

    DsSolidFloatingSurface(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(),
        shape = RoundedCornerShape(AgclioDesign.radii.lg),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
        ) {
            Box(
                modifier = Modifier
                    .width(3.5.dp)
                    .fillMaxHeight()
                    .background(accent),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(
                        start = AgclioDesign.spacing.md,
                        end = AgclioDesign.spacing.xs,
                        top = 6.dp,
                        bottom = 10.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // Header row: quote badge + optional restore / edit-done / close controls
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Reply,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = accent,
                        )
                        Text(
                            text = stringResource(
                                if (quote.isModified) {
                                    R.string.agclio_gesture_quote_card_edited
                                } else {
                                    R.string.agclio_gesture_quote_card_title
                                },
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = accent,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (canEdit && quote.isModified) {
                            DsCircleIconButton(
                                icon = DsRoundedIcons.Undo,
                                contentDescription = stringResource(R.string.agclio_gesture_quote_restore),
                                onClick = {
                                    isEditing = false
                                    onRestoreOriginal()
                                },
                                size = 30.dp,
                                iconSize = 15.dp,
                                containerColor = Color.Transparent,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (canEdit) {
                            DsCircleIconButton(
                                icon = if (isEditing) DsRoundedIcons.Check else DsRoundedIcons.Edit,
                                contentDescription = stringResource(
                                    if (isEditing) R.string.agclio_gesture_quote_done
                                    else R.string.agclio_gesture_quote_edit,
                                ),
                                onClick = {
                                    if (isEditing) {
                                        isEditing = false
                                        if (draftText.isNotBlank() && draftText.trim() != quote.snippet.trim()) {
                                            onCommitEdit(draftText)
                                        }
                                    } else {
                                        draftText = quote.snippet
                                        isEditing = true
                                    }
                                },
                                size = 30.dp,
                                iconSize = 15.dp,
                                containerColor = if (isEditing) accent.copy(alpha = 0.14f) else Color.Transparent,
                                contentColor = if (isEditing) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Close,
                            contentDescription = stringResource(R.string.team_dot_clear_history_cancel),
                            onClick = {
                                isEditing = false
                                onClear()
                            },
                            size = 30.dp,
                            iconSize = 15.dp,
                            containerColor = Color.Transparent,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Body: either directly editable text field or tap-to-edit multi-line excerpt
                if (isEditing) {
                    val scrollState = rememberScrollState()
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(end = 6.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                            .heightIn(min = 44.dp, max = 140.dp)
                            .verticalScroll(scrollState),
                    ) {
                        BasicTextField(
                            value = draftText,
                            onValueChange = { draftText = it },
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(accent),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(editorFocus),
                        )
                    }
                } else {
                    Text(
                        text = quote.snippet.trim(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.88f),
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(end = 8.dp)
                            .then(
                                if (canEdit) {
                                    Modifier
                                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                        .clickable {
                                            draftText = quote.snippet
                                            isEditing = true
                                        }
                                } else {
                                    Modifier
                                },
                            ),
                    )
                }
            }
        }
    }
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
