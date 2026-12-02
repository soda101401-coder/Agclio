package ai.antigem.ui.components

import ai.antigem.core.resources.R
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/** Compatibility entry for both native structured events and legacy Markdown thoughts. */
@Composable
fun ThinkingAccordion(
    thoughtText: String,
    durationMs: Long?,
    isStreaming: Boolean,
    modifier: Modifier = Modifier
) {
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    var expanded by rememberSaveable(detailed) { mutableStateOf(detailed) }
    val title = when {
        isStreaming -> stringResource(R.string.thinking_accordion_thinking)
        durationMs != null && durationMs > 0 ->
            stringResource(R.string.thinking_accordion_thought_for, formatDuration(durationMs).toString())
        else -> stringResource(R.string.agclio_execution_thinking)
    }
    AgentThinkingDisclosure(title, expanded, { expanded = !expanded }, modifier, isStreaming = isStreaming) {
        CompositionLocalProvider(LocalChatVisualStyle provides null, LocalChatContentMuted provides true) {
            SelectionContainer {
                FormattedInlineText(
                    text = thoughtText,
                    style = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurfaceVariant),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
