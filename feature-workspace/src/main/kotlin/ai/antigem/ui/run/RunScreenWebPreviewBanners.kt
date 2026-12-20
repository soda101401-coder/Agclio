package ai.antigem.ui.run

import ai.antigem.core.resources.R
import ai.antigem.data.webpreview.PickedElementInfo
import ai.antigem.data.webpreview.ViteErrorOverlayInfo
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun ViteOverlayBanner(
    overlay: ViteErrorOverlayInfo,
    onFix: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(AppColors.current.danger.copy(alpha = 0.12f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = overlay.file.ifBlank { overlay.plugin.ifBlank { "Build / Runtime Error" } },
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = AppColors.current.danger,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = overlay.message,
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        PreviewActionChip(
            icon = DsRoundedIcons.Send,
            label = stringResource(R.string.run_preview_fix_error),
            selected = false,
            danger = true,
            onClick = onFix,
        )
        DsIconButton(
            icon = DsRoundedIcons.Close,
            label = stringResource(R.string.accounts_ui_close),
            onClick = onDismiss,
            modifier = Modifier.size(28.dp),
            iconSize = 14.dp,
        )
    }
}

@Composable
internal fun PinnedElementsBanner(
    pins: List<PickedElementInfo>,
    onAnnotate: () -> Unit,
    onSend: () -> Unit,
    onDismiss: () -> Unit,
) {
    val latest = pins.last()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(dsSoftSelectedFill())
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val compPart = latest.component?.let { "$it · " }.orEmpty()
            val prefix = if (pins.size > 1) "#${pins.size} " else ""
            val intentPart = latest.intent?.let { " [$it]" }.orEmpty()
            Text(
                text = "$prefix$compPart${latest.selector}$intentPart",
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = listOfNotNull(
                latest.note.takeIf { it.isNotBlank() },
                latest.source,
                latest.text.takeIf { it.isNotBlank() },
                latest.rectSummary.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (sub.isNotBlank()) {
                Text(
                    text = sub,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        PreviewActionChip(
            icon = DsRoundedIcons.Edit,
            label = stringResource(R.string.run_preview_annotate_btn),
            selected = latest.note.isNotBlank() || !latest.intent.isNullOrBlank(),
            onClick = onAnnotate,
        )
        PreviewActionChip(
            icon = DsRoundedIcons.Send,
            label = if (pins.size > 1) {
                stringResource(R.string.run_preview_send_elements, pins.size)
            } else {
                stringResource(R.string.run_preview_send_element)
            },
            selected = true,
            onClick = onSend,
        )
        DsIconButton(
            icon = DsRoundedIcons.Close,
            label = stringResource(R.string.accounts_ui_close),
            onClick = onDismiss,
            modifier = Modifier.size(28.dp),
            iconSize = 14.dp,
        )
    }
}
