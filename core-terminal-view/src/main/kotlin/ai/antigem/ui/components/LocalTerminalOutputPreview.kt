package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalPtySession
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsContentSheet
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.layout.fillMaxWidth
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

@Composable
internal fun LocalTerminalOutputPreview(output: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val title = stringResource(R.string.terminal_excerpt_title)
    DsContentSheet(
        title = title,
        closeLabel = stringResource(R.string.accounts_ui_close),
        onDismiss = onDismiss,
    ) {
        if (output.isBlank()) {
            Text(stringResource(R.string.terminal_excerpt_empty))
        } else {
            Text(
                text = stringResource(R.string.terminal_excerpt_sensitive),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(output, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }
    }
}
