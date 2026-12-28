package ai.antigem.ui.components

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsInsetBlock
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString

/**
 * Shared read-only inspection sheet for formatted payloads, full prompts, and other long monospace text.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DsTextInspectionSheet(
    title: String,
    subtitle: String? = null,
    description: String? = null,
    text: AnnotatedString,
    copyText: String = text.text,
    clipLabel: String = title,
    copyLabel: String,
    copiedMessage: String,
    onDismiss: () -> Unit,
    wrapLines: Boolean = true,
    headerActions: (@Composable RowScope.() -> Unit)? = null,
) {
    val context = LocalContext.current
    val verticalScroll = rememberScrollState()
    val horizontalScroll = rememberScrollState()

    DsBottomSheet(
        onDismiss = onDismiss,
        title = title,
        subtitle = subtitle,
        headerActions = headerActions,
        skipPartiallyExpanded = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.md),
        ) {
            if (!description.isNullOrBlank()) {
                Text(
                    text = description,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                )
                Spacer(Modifier.height(AgclioDesign.spacing.sm))
            }
            DsInsetBlock(
                radius = AgclioDesign.radii.md,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                val contentModifier = if (wrapLines) {
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(verticalScroll)
                        .padding(AgclioDesign.spacing.md)
                } else {
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(verticalScroll)
                        .horizontalScroll(horizontalScroll)
                        .padding(AgclioDesign.spacing.md)
                }
                Box(modifier = contentModifier) {
                    SelectionContainer {
                        Text(
                            text = text,
                            style = AgclioDesign.typography.codeBlock,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            Spacer(Modifier.height(AgclioDesign.spacing.sm))
            DsButton(
                text = copyLabel,
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText(clipLabel, copyText))
                    AppToastHelper.showToast(copiedMessage, ChatToastType.SUCCESS)
                },
                kind = DsButtonKind.PRIMARY,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
