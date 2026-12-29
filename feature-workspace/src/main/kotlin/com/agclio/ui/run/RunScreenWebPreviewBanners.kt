package com.agclio.ui.run

import com.agclio.core.resources.R
import com.agclio.data.webpreview.PickedElementInfo
import com.agclio.data.webpreview.WebPreviewBridge
import com.agclio.data.webpreview.WebPreviewHandoffState
import com.agclio.data.webpreview.WebPreviewHost
import com.agclio.data.webpreview.ViteErrorOverlayInfo
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsSoftSelectedFill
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

/** The user continues interacting with the actual developer WebView beneath this banner. */
@Composable
internal fun RunPreviewHandoffBanner(handoff: WebPreviewHandoffState, host: WebPreviewHost) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        DsHintBanner(
            text = handoff.reason,
            tone = DsStatusTone.WARNING,
            actionLabel = stringResource(R.string.agent_browser_handoff_complete_button),
            onAction = {
                if (WebPreviewBridge.completeHandoff(true, handoff.id, host)) {
                    WebPreviewBridge.closeTakeoverSheet(host)
                }
            },
            modifier = Modifier.weight(1f),
        )
        DsIconButton(
            icon = DsRoundedIcons.Close,
            label = stringResource(R.string.agent_browser_handoff_cancel_button),
            onClick = {
                if (WebPreviewBridge.completeHandoff(false, handoff.id, host)) {
                    WebPreviewBridge.closeTakeoverSheet(host)
                }
            },
            modifier = Modifier.size(32.dp),
            iconSize = 16.dp,
        )
    }
}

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
