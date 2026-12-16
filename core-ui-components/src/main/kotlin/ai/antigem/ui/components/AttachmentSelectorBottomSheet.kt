package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import android.view.Gravity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import ai.antigem.ui.designsystem.ApplyPlainPopoverWindow
import ai.antigem.ui.designsystem.DsButtonAnchoredPopup
import ai.antigem.ui.designsystem.DsCompactPopoverMotion
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.IntRect
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsSelectionCheck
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
    onRetainBackgroundTurn: (() -> Unit)? = null,
    showCamera: Boolean = true,
    showWorkspace: Boolean = true,
    codexPersistentModeEnabled: Boolean? = null,
    onSetCodexPersistentMode: ((Boolean) -> Unit)? = null,
    onOpenCodexGoal: (() -> Unit)? = null,
    onOpenCodexBackgroundTerminals: (() -> Unit)? = null,
    paseoFoldLabel: String? = null,
    onTogglePaseoFold: (() -> Unit)? = null,
    onDelegatePaseoTask: (() -> Unit)? = null,
    onOpenDshSessionRef: (() -> Unit)? = null,
    onOpenDshTrajectory: (() -> Unit)? = null,
    onOpenDshGoal: (() -> Unit)? = null,
    anchor: IntRect? = null
) {
    val menuPadding = AgclioDesign.spacing.sm
    val maxWidth = (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp - menuPadding * 2).coerceAtLeast(1.dp).coerceAtMost(220.dp)
    var afterClose by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun close(action: () -> Unit = {}) {
        if (afterClose == null) afterClose = action
    }

    val menu: @Composable () -> Unit = {
        DsCompactPopoverMotion(
            closing = afterClose != null,
            onClosed = {
                val action = afterClose
                onDismiss()
                action?.invoke()
            }
        ) {
            DsFloatingPopover(
                modifier = Modifier.widthIn(min = minOf(132.dp, maxWidth), max = maxWidth).width(IntrinsicSize.Max),
                contentPadding = PaddingValues(horizontal = AgclioDesign.spacing.xs, vertical = AgclioDesign.spacing.sm),
                backdrop = true
            ) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (showCamera) AttachmentAction(stringResource(R.string.agclio_attachment_menu_camera), DsRoundedIcons.Camera, afterClose == null) { close { onTakePhoto() } }
                    AttachmentAction(stringResource(R.string.agclio_attachment_menu_gallery), DsRoundedIcons.Image, afterClose == null) { close { onPickImage() } }
                    AttachmentAction(stringResource(R.string.agclio_attachment_menu_file), DsRoundedIcons.File, afterClose == null) { close { onPickFile() } }
                    if (showWorkspace) AttachmentAction(stringResource(R.string.agclio_attachment_menu_workspace), DsRoundedIcons.Folder, afterClose == null) { close { (onOpenWorkspace ?: onPickFromFiles).invoke() } }
                    if (onOpenSkills != null || onOpenMcp != null || onOpenNativeCli != null || onOpenNativeChildren != null ||
                        (codexPersistentModeEnabled != null && onSetCodexPersistentMode != null) ||
                        onOpenCodexGoal != null || onOpenCodexBackgroundTerminals != null || onRetainBackgroundTurn != null ||
                        (paseoFoldLabel != null && onTogglePaseoFold != null) || onDelegatePaseoTask != null ||
                        onOpenDshSessionRef != null || onOpenDshTrajectory != null || onOpenDshGoal != null) {
                        DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs))
                    }
                    if (onOpenSkills != null) {
                        AttachmentAction(stringResource(R.string.agclio_attachment_menu_skills), DsRoundedIcons.Skills, afterClose == null) { close { onOpenSkills() } }
                    }
                    if (onOpenMcp != null) {
                        AttachmentAction("MCP", DsRoundedIcons.Mcp, afterClose == null) { close { onOpenMcp() } }
                    }
                    if (codexPersistentModeEnabled != null && onSetCodexPersistentMode != null) {
                        DsActionItem(
                            text = { Text(stringResource(R.string.agclio_attachment_menu_codex_persistent)) },
                            leadingIcon = { Icon(DsRoundedIcons.Bolt, null, modifier = Modifier.size(DsRoundedIcons.popoverSize)) },
                            trailingIcon = if (codexPersistentModeEnabled) { { DsSelectionCheck() } } else null,
                            selected = codexPersistentModeEnabled,
                            enabled = afterClose == null,
                            onClick = { close { onSetCodexPersistentMode(!codexPersistentModeEnabled) } }
                        )
                    }
                    if (onOpenCodexGoal != null) {
                        AttachmentAction(stringResource(R.string.slash_goal_label), DsRoundedIcons.Lightbulb, afterClose == null) { close { onOpenCodexGoal() } }
                    }
                    if (onRetainBackgroundTurn != null) {
                        AttachmentAction(stringResource(R.string.chat_background_start), DsRoundedIcons.Bolt,
                            afterClose == null) { close { onRetainBackgroundTurn() } }
                    }
                    if (onOpenCodexBackgroundTerminals != null) {
                        AttachmentAction(stringResource(R.string.slash_ps_label), DsRoundedIcons.Terminal, afterClose == null) { close { onOpenCodexBackgroundTerminals() } }
                    }
                    if (onOpenNativeChildren != null) {
                        AttachmentAction(stringResource(R.string.slash_subagents_label), DsRoundedIcons.Hub, afterClose == null) { close { onOpenNativeChildren() } }
                    }
                    if (paseoFoldLabel != null && onTogglePaseoFold != null) {
                        AttachmentAction(paseoFoldLabel, DsRoundedIcons.Code, afterClose == null) { close { onTogglePaseoFold() } }
                    }
                    if (onDelegatePaseoTask != null) {
                        AttachmentAction(stringResource(R.string.paseo_composer_delegate), DsRoundedIcons.Hub, afterClose == null) { close { onDelegatePaseoTask() } }
                    }
                    if (onOpenDshSessionRef != null) {
                        AttachmentAction(stringResource(R.string.agclio_attachment_menu_dsh_session_ref), DsRoundedIcons.Link, afterClose == null) { close { onOpenDshSessionRef() } }
                    }
                    if (onOpenDshTrajectory != null) {
                        AttachmentAction(stringResource(R.string.agclio_attachment_menu_dsh_trajectory), DsRoundedIcons.Bolt, afterClose == null) { close { onOpenDshTrajectory() } }
                    }
                    if (onOpenDshGoal != null) {
                        AttachmentAction(stringResource(R.string.agclio_attachment_menu_dsh_goal), DsRoundedIcons.Plan, afterClose == null) { close { onOpenDshGoal() } }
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
        BackHandler(enabled = afterClose == null) { close() }
        DsButtonAnchoredPopup(
            anchor = anchor,
            waitForFirstPlacement = true,
            onDismissRequest = { close() },
            horizontalAlignment = Alignment.Start,
            focusable = true
        ) {
            menu()
        }
    } else {
        // Other screens without a composer trigger retain their existing presentation.
        ai.antigem.ui.designsystem.DsModalDialog(
            onDismissRequest = { close() },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = true),
            useModalWindowMotion = false
        ) {
            ApplyPlainPopoverWindow(gravity = Gravity.BOTTOM or Gravity.START, xOffsetDp = 8.dp, yOffsetDp = 76.dp)
            Box(Modifier.padding(18.dp)) { menu() }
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
