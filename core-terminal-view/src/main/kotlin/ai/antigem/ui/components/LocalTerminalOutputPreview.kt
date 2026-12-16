package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalPtySession
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.dsSheetHeightCap
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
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
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        if (clipboard != null) {
                            val clip = ClipData.newPlainText(title, output)
                            clip.description.extras = PersistableBundle().apply {
                                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                            }
                            clipboard.setPrimaryClip(clip)
                            onDismiss()
                            AppToastHelper.showToast(
                                context.getString(R.string.terminal_excerpt_copied), ChatToastType.SUCCESS,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
