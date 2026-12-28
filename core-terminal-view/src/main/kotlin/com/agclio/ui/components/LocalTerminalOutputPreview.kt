package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.data.local.LocalPtySession
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily

// Capture once on the UI thread from the current session's in-memory emulator only.
internal fun LocalPtySession.captureRecentOutput(): String {
    val emulator = terminalSession.emulator ?: return ""
    return TerminalOutputExcerpt.capture(emulator.screen, emulator.mColumns, emulator.mRows)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocalTerminalOutputPreview(output: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val title = stringResource(R.string.terminal_excerpt_title)
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        val spacing = AgclioDesign.spacing
        Column(
            modifier = Modifier.fillMaxWidth().dsSheetHeightCap(0.82f)
                .padding(horizontal = spacing.lg).padding(bottom = spacing.lg),
            verticalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            DsSheetHeader(title = title)
            DsSheetScrollColumn(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                if (output.isBlank()) {
                    Text(
                        text = stringResource(R.string.terminal_excerpt_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.terminal_excerpt_sensitive),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(output, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (output.isNotBlank()) {
                DsButton(
                    text = stringResource(R.string.terminal_excerpt_copy),
                    onClick = {
                        if (copyPlainTextToClipboard(
                                context = context,
                                label = title,
                                text = output,
                                toastMessage = context.getString(R.string.terminal_excerpt_copied),
                                sensitive = true,
                            )
                        ) {
                            onDismiss()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
