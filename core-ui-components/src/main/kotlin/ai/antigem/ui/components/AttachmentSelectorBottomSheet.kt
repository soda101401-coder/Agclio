package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import android.view.Gravity
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import ai.antigem.ui.designsystem.ApplyPlainPopoverWindow
import ai.antigem.ui.designsystem.DsButtonAnchoredPopup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.IntRect
import androidx.compose.foundation.layout.padding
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
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsHairlineDivider
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.vector.ImageVector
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
    onOpenMcp: (() -> Unit)? = null,
    onOpenNativeCli: (() -> Unit)? = null,
    onOpenNativeChildren: (() -> Unit)? = null,
    showCamera: Boolean = true,
    showWorkspace: Boolean = true,
    onOpenCodexGoal: (() -> Unit)? = null,
    onOpenCodexBackgroundTerminals: (() -> Unit)? = null,
    anchor: IntRect? = null
) {
    val reducedMotion = AntiGemDesign.reducedMotion
    val menuPadding = AntiGemDesign.spacing.sm
    val maxWidth = (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp - menuPadding * 2).coerceAtLeast(1.dp).coerceAtMost(220.dp)
    val visibility = remember { Animatable(if (reducedMotion) 1f else 0f) }
    var afterClose by remember { mutableStateOf<(() -> Unit)?>(null) }
    var closeDelivered by remember { mutableStateOf(false) }
    val dismiss by rememberUpdatedState(onDismiss)
    fun close(action: () -> Unit = {}) {
        if (afterClose == null && !closeDelivered) afterClose = action
    }

    LaunchedEffect(afterClose, reducedMotion) {
        val action = afterClose
        if (action == null) {
            if (reducedMotion) visibility.snapTo(1f)
            else visibility.animateTo(1f, AppMotion.popoverReveal(open = true))
        } else {
            if (!reducedMotion) {
                visibility.animateTo(0f, AppMotion.popoverReveal(open = false))
            }
            if (!closeDelivered) {
                closeDelivered = true
                dismiss()
                action()
            }
        }
    }

    val menu: @Composable () -> Unit = {
        Box(
            Modifier.graphicsLayer {
                val progress = visibility.value
                alpha = progress
                translationY = if (reducedMotion) 0f else AppMotion.PopoverRevealOffsetDp.dp.toPx() * (1f - progress)
            }
        ) {
            DsFloatingPopover(
                modifier = Modifier.widthIn(min = minOf(132.dp, maxWidth), max = maxWidth).width(IntrinsicSize.Max),
                contentPadding = PaddingValues(horizontal = AntiGemDesign.spacing.xs, vertical = AntiGemDesign.spacing.xs),
                backdrop = true
            ) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (showCamera) AttachmentAction(stringResource(R.string.agclio_attachment_menu_camera), DsRoundedIcons.Camera, afterClose == null) { close { onTakePhoto() } }
                    AttachmentAction(stringResource(R.string.agclio_attachment_menu_gallery), DsRoundedIcons.Image, afterClose == null) { close { onPickImage() } }
                    AttachmentAction(stringResource(R.string.agclio_attachment_menu_file), DsRoundedIcons.File, afterClose == null) { close { onPickFile() } }
                    if (showWorkspace) AttachmentAction(stringResource(R.string.agclio_attachment_menu_workspace), DsRoundedIcons.Folder, afterClose == null) { close { (onOpenWorkspace ?: onPickFromFiles).invoke() } }
                    if (onOpenSkills != null || onOpenMcp != null || onOpenNativeCli != null || onOpenNativeChildren != null ||
                        onOpenCodexGoal != null || onOpenCodexBackgroundTerminals != null) {
                        DsHairlineDivider(modifier = Modifier.padding(horizontal = AntiGemDesign.spacing.sm, vertical = AntiGemDesign.spacing.xs))
                    }
                    if (onOpenSkills != null) {
                        AttachmentAction(stringResource(R.string.agclio_attachment_menu_skills), DsRoundedIcons.Skills, afterClose == null) { close { onOpenSkills() } }
                    }
                    if (onOpenMcp != null) {
                        AttachmentAction("MCP", DsRoundedIcons.Mcp, afterClose == null) { close { onOpenMcp() } }
                    }
                    if (onOpenCodexGoal != null) {
                        AttachmentAction("持续目标", DsRoundedIcons.Lightbulb, afterClose == null) { close { onOpenCodexGoal() } }
                    }
                    if (onOpenCodexBackgroundTerminals != null) {
                        AttachmentAction("后台终端", DsRoundedIcons.Terminal, afterClose == null) { close { onOpenCodexBackgroundTerminals() } }
                    }
                    if (onOpenNativeChildren != null) {
                        AttachmentAction("子 Agent", DsRoundedIcons.Hub, afterClose == null) { close { onOpenNativeChildren() } }
                    }
                    if (onOpenNativeCli != null) {
                        AttachmentAction(stringResource(R.string.agclio_session_native_cli), DsRoundedIcons.Terminal, afterClose == null) {
                            close { onOpenNativeCli() }
                        }
                    }
                }
            }
        }
    }
    if (anchor != null) {
        DsButtonAnchoredPopup(anchor, onDismissRequest = { close() }, horizontalAlignment = Alignment.Start) {
            menu()
        }
    } else {
        // Other screens without a composer trigger retain their existing presentation.
        Dialog(
            onDismissRequest = { close() },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = true)
        ) {
            ApplyPlainPopoverWindow(gravity = Gravity.BOTTOM or Gravity.START, xOffsetDp = 8.dp, yOffsetDp = 76.dp)
            Box(Modifier.padding(menuPadding)) { menu() }
        }
    }
}


@Composable
private fun AttachmentAction(title: String, icon: ImageVector, enabled: Boolean, onClick: () -> Unit) {
    DsActionItem(
        text = { Text(title) },
        leadingIcon = { Icon(icon, null, modifier = Modifier.size(DsRoundedIcons.popoverSize)) },
        leadingIconSize = DsRoundedIcons.popoverSize,
        enabled = enabled,
        onClick = onClick
    )
}
