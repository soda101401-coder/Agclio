package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalPtySession
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.dsReadableForeground
import ai.antigem.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import com.termux.terminal.TerminalBuffer
import com.termux.view.TerminalView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Holds only one in-memory terminal, and refuses to navigate if it changed while the sheet was open. */
internal class TerminalFindRequest private constructor(
    private val owner: LocalPtySession,
    private val view: TerminalView,
    private val buffer: TerminalBuffer,
    private val columns: Int,
    val snapshot: TerminalFindSnapshot,
) {
    fun reveal(hit: TerminalFindSnapshot.Hit, current: TerminalView?): Boolean {
        val emulator = owner.terminalSession.emulator ?: return false
        if (current !== view || view.currentSession !== owner.terminalSession ||
            buffer !== emulator.screen || columns != emulator.mColumns
        ) return false
        val row = snapshot.verifiedRow(hit, buffer.activeTranscriptRows, emulator.mRows) { first, last ->
            buffer.getSelectedText(0, first, columns - 1, last)
        } ?: return false
        view.revealScrollbackRow(row)
        return true
    }

    companion object {
        /** Terminal emulator rows are read on the UI thread, only when the user opens Find. */
        fun capture(owner: LocalPtySession, view: TerminalView?): TerminalFindRequest? {
            if (view == null || view.currentSession !== owner.terminalSession) return null
            val emulator = owner.terminalSession.emulator ?: return null
            val buffer = emulator.screen
            val columns = emulator.mColumns
            if (columns <= 0 || emulator.mRows <= 0) return null
            val snapshot = TerminalFindSnapshot.capture(buffer.activeTranscriptRows, emulator.mRows) { row ->
                buffer.getSelectedText(0, row, columns - 1, row) to buffer.getLineWrap(row)
            }
            return TerminalFindRequest(owner, view, buffer, columns, snapshot)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocalTerminalFind(
    request: TerminalFindRequest,
    onReveal: (TerminalFindSnapshot.Hit) -> Boolean,
    onDismiss: () -> Unit,
) {
    var query by remember(request) { mutableStateOf("") }
    var index by remember(query) { mutableIntStateOf(0) }
    var moved by remember(query) { mutableStateOf(false) }
    // Results carry their originating query; old matches are never clickable for a new edit.
    val searched by produceState<Pair<String, TerminalFindSnapshot.Results>?>(null, request, query) {
        value = if (query.isBlank()) null else query to withContext(Dispatchers.Default) { request.snapshot.find(query) }
    }
    val matches = searched?.takeIf { it.first == query }?.second
    val hit = matches?.hits?.getOrNull(index)
    val colors = MaterialTheme.colorScheme
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        val spacing = AgclioDesign.spacing
        Column(
            modifier = Modifier.fillMaxWidth().dsSheetHeightCap(0.82f)
                .padding(horizontal = spacing.lg).padding(bottom = spacing.lg),
            verticalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            DsSheetHeader(title = stringResource(R.string.terminal_find_title))
            DsSearchField(
                value = query,
                onValueChange = { query = it.take(TerminalFindSnapshot.MAX_QUERY) },
                placeholder = stringResource(R.string.terminal_find_placeholder),
                clearDescription = stringResource(R.string.terminal_find_clear),
                modifier = Modifier.fillMaxWidth(),
            )
            if (hit != null && matches != null) {
                val count = matches.hits.size
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(
                            if (matches.limited) R.string.terminal_find_more_count else R.string.terminal_find_count,
                            index + 1, count
                        ),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    DsIconButton(
                        icon = DsRoundedIcons.ArrowUp,
                        label = stringResource(R.string.terminal_find_previous),
                        onClick = { index--; moved = false },
                        enabled = index > 0,
                    )
                    DsIconButton(
                        icon = DsRoundedIcons.ArrowDown,
                        label = stringResource(R.string.terminal_find_next),
                        onClick = { index++; moved = false },
                        enabled = index < count - 1,
                    )
                }
                DsSheetScrollColumn(modifier = Modifier.weight(1f, fill = false)) {
                    val markColor = dsReadableForeground(colors.surface, colors.primary)
                    Text(
                        buildAnnotatedString {
                            append(hit.snippet.substring(0, hit.start))
                            withStyle(SpanStyle(color = markColor, fontWeight = FontWeight.Bold)) {
                                append(hit.snippet.substring(hit.start, hit.end))
                            }
                            append(hit.snippet.substring(hit.end))
                        },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                DsButton(
                    text = stringResource(R.string.terminal_find_reveal),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { if (onReveal(hit)) onDismiss() else moved = true },
                )
            } else if (matches != null) {
                Text(
                    stringResource(R.string.terminal_find_no_matches),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                )
            }
            if (moved || request.snapshot.limited) {
                Text(
                    stringResource(if (moved) R.string.terminal_find_changed else R.string.terminal_find_limited),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                )
            }
        }
    }
}
