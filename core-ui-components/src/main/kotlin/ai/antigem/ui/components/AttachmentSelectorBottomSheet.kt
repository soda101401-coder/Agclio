package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import android.view.Gravity
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.text.font.FontWeight
import ai.antigem.ui.designsystem.ApplyPlainPopoverWindow
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.dsAdaptivePopoverWidth
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource

/**
 * Grok-inspired narrow anchored floating quick-action popover above the composer's [+] button.
 * Zero background dimming, adaptive width, shared menu material.
 */
@Composable
fun AttachmentSelectorBottomSheet(
    onPickImage: () -> Unit,
    onTakePhoto: () -> Unit,
    onPickFile: () -> Unit,
    onPickFromFiles: () -> Unit,
    onDismiss: () -> Unit,
    onOpenWorkspace: (() -> Unit)? = null,
    onOpenSkills: (() -> Unit)? = null,
    onOpenMcp: (() -> Unit)? = null
) {
    val reducedMotion = AntiGemDesign.reducedMotion
    val visibility = remember { Animatable(if (reducedMotion) 1f else 0f) }
    var afterClose by remember { mutableStateOf<(() -> Unit)?>(null) }
    val dismiss by rememberUpdatedState(onDismiss)
    fun close(action: () -> Unit = {}) {
        if (afterClose == null) afterClose = action
    }

    LaunchedEffect(afterClose, reducedMotion) {
        val action = afterClose
        if (action == null) {
            if (reducedMotion) visibility.snapTo(1f)
            else visibility.animateTo(1f, AppMotion.standardTween(AppMotion.Durations.FAST))
        } else {
            if (!reducedMotion) {
                visibility.animateTo(0f, tween(durationMillis = 95, easing = AppMotion.Easings.Standard))
            }
            dismiss()
            action()
        }
    }

    Dialog(
        onDismissRequest = { close() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = true
        )
    ) {
        ApplyPlainPopoverWindow(
            gravity = Gravity.BOTTOM or Gravity.START,
            xOffsetDp = 8.dp,
            yOffsetDp = 76.dp
        )
        // Animate the padded parent, so the surface and its shadow share one layer.
        Box(
            Modifier.graphicsLayer {
                val progress = visibility.value
                alpha = progress
                translationY = if (reducedMotion) 0f else 8.dp.toPx() * (1f - progress)
            }.padding(8.dp)
        ) {
            DsFloatingPopover(
                modifier = Modifier.dsAdaptivePopoverWidth(260.dp),
                contentPadding = PaddingValues(AntiGemDesign.spacing.sm),
                backdrop = true
            ) {
            DsChoiceRow(
                title = stringResource(R.string.agclio_attachment_menu_camera),
                selected = false,
                titleFontWeight = FontWeight.SemiBold,
                icon = Icons.Outlined.PhotoCamera,
                enabled = afterClose == null,
                onClick = { close { onTakePhoto() } }
            )
            DsChoiceRow(
                title = stringResource(R.string.agclio_attachment_menu_gallery),
                selected = false,
                titleFontWeight = FontWeight.SemiBold,
                icon = DsRoundedIcons.Image,
                enabled = afterClose == null,
                onClick = { close { onPickImage() } }
            )
            DsChoiceRow(
                title = stringResource(R.string.agclio_attachment_menu_file),
                selected = false,
                titleFontWeight = FontWeight.SemiBold,
                icon = DsRoundedIcons.File,
                enabled = afterClose == null,
                onClick = { close { onPickFile() } }
            )
            DsChoiceRow(
                title = stringResource(R.string.agclio_attachment_menu_workspace),
                selected = false,
                titleFontWeight = FontWeight.SemiBold,
                icon = DsRoundedIcons.Folder,
                enabled = afterClose == null,
                onClick = { close { (onOpenWorkspace ?: onPickFromFiles).invoke() } }
            )

            if (onOpenSkills != null || onOpenMcp != null) {
                DsHairlineDivider(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
            }

            if (onOpenSkills != null) {
                DsChoiceRow(
                    title = stringResource(R.string.agclio_attachment_menu_skills),
                    selected = false,
                titleFontWeight = FontWeight.SemiBold,
                    icon = DsRoundedIcons.Skills,
                    enabled = afterClose == null,
                    onClick = { close { onOpenSkills() } }
                )
            }

            if (onOpenMcp != null) {
                DsChoiceRow(
                    title = "MCP",
                    selected = false,
                titleFontWeight = FontWeight.SemiBold,
                    icon = DsRoundedIcons.Mcp,
                    enabled = afterClose == null,
                    onClick = { close { onOpenMcp() } }
                )
            }
            }
        }
    }
}
