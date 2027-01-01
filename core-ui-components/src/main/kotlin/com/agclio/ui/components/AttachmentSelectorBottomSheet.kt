package com.agclio.ui.components

import androidx.compose.foundation.background
import com.agclio.theme.DsPopupTriggerState
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.dsJellyPopupRebound
import com.agclio.theme.isPopupTriggerVisuallyOpen
import com.agclio.theme.pressScaleFeedback
import com.agclio.ui.designsystem.dsPopupAnchorCarry
import com.agclio.ui.designsystem.dsReportButtonAnchor
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import com.agclio.ui.designsystem.DsRoundedIcons

import android.view.Gravity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import com.agclio.ui.designsystem.ApplyPlainPopoverWindow
import com.agclio.ui.designsystem.DsButtonAnchoredPopup
import com.agclio.ui.designsystem.DsCompactPopoverMotion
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
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsFloatingPopover
import com.agclio.ui.designsystem.DsHairlineDivider
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.vector.ImageVector
import com.agclio.core.resources.R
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
    onOpenVideoStudio: (() -> Unit)? = null,
    onOpenSkills: (() -> Unit)? = null,
    onOpenMcp: (() -> Unit)? = null,
    onRetainTurn: (() -> Unit)? = null,
    deliveryMode: String? = null,
    onDeliveryMode: ((String) -> Unit)? = null,
    onOpenNativeCli: (() -> Unit)? = null,
    onOpenNativeChildren: (() -> Unit)? = null,
    onOpenTeamDispatch: (() -> Unit)? = null,
    showCamera: Boolean = true,
    showWorkspace: Boolean = true,
    onOpenCodexGoal: (() -> Unit)? = null,
    onOpenBackgroundTerminals: (() -> Unit)? = null,
    onOpenSessionChanges: (() -> Unit)? = null,
    onOpenAgyHooksRules: (() -> Unit)? = null,
    onOpenAgyCliSettings: (() -> Unit)? = null,
    onOpenClaudeMemory: (() -> Unit)? = null,
    onOpenClaudeHooks: (() -> Unit)? = null,
    onOpenClaudePlugins: (() -> Unit)? = null,
    onOpenDshSessionRef: (() -> Unit)? = null,
    onOpenDshTrajectory: (() -> Unit)? = null,
    onOpenDshGoal: (() -> Unit)? = null,
    customActions: List<Triple<String, ImageVector, () -> Unit>> = emptyList(),
    anchor: IntRect? = null,
    trigger: DsPopupTriggerState? = null,
) {
    val menuPadding = AgclioDesign.spacing.sm
    val maxWidth = (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp - menuPadding * 2).coerceAtLeast(1.dp).coerceAtMost(220.dp)
    val scroll = rememberScrollState()
    val carry = trigger?.dragSelection?.takeIf { anchor != null }
    var afterClose by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun close(action: () -> Unit = {}) {
        if (afterClose == null) afterClose = action
    }

    val menu: @Composable () -> Unit = {
        DsCompactPopoverMotion(
            closing = afterClose != null,
            trigger = trigger,
            onClosed = {
                val action = afterClose
                onDismiss()
                action?.invoke()
            }
        ) {
            DsFloatingPopover(
                modifier = Modifier.widthIn(min = minOf(132.dp, maxWidth), max = maxWidth).width(IntrinsicSize.Max),
                contentPadding = PaddingValues(horizontal = AgclioDesign.spacing.xs, vertical = AgclioDesign.spacing.sm),
                backdrop = true,
                scrollForSlideSelection = carry != null,
            ) {
                Column(if (carry == null) Modifier.verticalScroll(scroll) else Modifier) {
                    if (showCamera) AttachmentAction(stringResource(R.string.agclio_attachment_menu_camera), DsRoundedIcons.Camera, afterClose == null) { close { onTakePhoto() } }
                    AttachmentAction(stringResource(R.string.agclio_attachment_menu_gallery), DsRoundedIcons.Image, afterClose == null) { close { onPickImage() } }
                    AttachmentAction(stringResource(R.string.agclio_attachment_menu_file), DsRoundedIcons.File, afterClose == null) { close { onPickFile() } }
                    if (showWorkspace) AttachmentAction(stringResource(R.string.agclio_attachment_menu_workspace), DsRoundedIcons.Folder, afterClose == null) { close { (onOpenWorkspace ?: onPickFromFiles).invoke() } }
                    if (onOpenVideoStudio != null) AttachmentAction("视频剪辑", DsRoundedIcons.Video, afterClose == null) { close { onOpenVideoStudio() } }
                    if (onOpenSkills != null || onOpenMcp != null || onOpenNativeCli != null || onOpenNativeChildren != null ||
                        onOpenTeamDispatch != null || onRetainTurn != null || deliveryMode != null || onOpenCodexGoal != null ||
                        onOpenBackgroundTerminals != null || onOpenSessionChanges != null ||
                        onOpenAgyHooksRules != null || onOpenAgyCliSettings != null ||
                        onOpenClaudeMemory != null || onOpenClaudeHooks != null || onOpenClaudePlugins != null ||
                        onOpenDshSessionRef != null || onOpenDshTrajectory != null || onOpenDshGoal != null) {
                        DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs))
                    }
                    if (onOpenTeamDispatch != null) {
                        AttachmentAction(stringResource(R.string.chat_local_team_mention_button), DsRoundedIcons.Account, afterClose == null) {
                            close { onOpenTeamDispatch() }
                        }
                    }
                    if (onOpenSkills != null) {
                        AttachmentAction(stringResource(R.string.agclio_attachment_menu_skills), DsRoundedIcons.Skills, afterClose == null) { close { onOpenSkills() } }
                    }
                    if (onOpenMcp != null) {
                        AttachmentAction("MCP", DsRoundedIcons.Mcp, afterClose == null) { close { onOpenMcp() } }
                    }
                    if (deliveryMode != null && onDeliveryMode != null) {
                        val steer = deliveryMode == "steer"
                        AttachmentAction(stringResource(R.string.composer_delivery_mode_queue),
                            if (!steer) DsRoundedIcons.Check else DsRoundedIcons.Clock, afterClose == null) {
                            close { if (steer) onDeliveryMode("followUp") }
                        }
                        AttachmentAction(stringResource(R.string.composer_delivery_mode_steer),
                            if (steer) DsRoundedIcons.Check else DsRoundedIcons.Right, afterClose == null) {
                            close { if (!steer) onDeliveryMode("steer") }
                        }
                    }
                    if (onRetainTurn != null) {
                        AttachmentAction(stringResource(R.string.chat_background_start), DsRoundedIcons.Play,
                            afterClose == null) { close { onRetainTurn() } }
                    }
                    if (onOpenCodexGoal != null) {
                        AttachmentAction(stringResource(R.string.slash_goal_label), DsRoundedIcons.Lightbulb, afterClose == null) { close { onOpenCodexGoal() } }
                    }
                    if (onOpenSessionChanges != null) {
                        AttachmentAction(stringResource(R.string.agclio_chat_shell_native_session_changes), DsRoundedIcons.Diff, afterClose == null) { close { onOpenSessionChanges() } }
                    }
                    if (onOpenBackgroundTerminals != null) {
                        AttachmentAction(stringResource(R.string.slash_ps_label), DsRoundedIcons.Terminal, afterClose == null) { close { onOpenBackgroundTerminals() } }
                    }
                    if (onOpenAgyHooksRules != null) {
                        AttachmentAction(stringResource(R.string.settings_section_agy_hooks_rules_title), DsRoundedIcons.Extensions, afterClose == null) { close { onOpenAgyHooksRules() } }
                    }
                    if (onOpenAgyCliSettings != null) {
                        AttachmentAction(stringResource(R.string.settings_section_agy_cli_settings_title), DsRoundedIcons.Settings, afterClose == null) { close { onOpenAgyCliSettings() } }
                    }
                    if (onOpenClaudeMemory != null) {
                        AttachmentAction(stringResource(R.string.agent_settings_memory), DsRoundedIcons.Memory, afterClose == null) { close { onOpenClaudeMemory() } }
                    }
                    if (onOpenClaudeHooks != null) {
                        AttachmentAction(stringResource(R.string.slash_hooks_label), DsRoundedIcons.Bolt, afterClose == null) { close { onOpenClaudeHooks() } }
                    }
                    if (onOpenClaudePlugins != null) {
                        AttachmentAction(stringResource(R.string.android_dev_screen_plugins), DsRoundedIcons.Extensions, afterClose == null) { close { onOpenClaudePlugins() } }
                    }
                    if (onOpenNativeChildren != null) {
                        AttachmentAction(stringResource(R.string.slash_subagents_label), DsRoundedIcons.Hub, afterClose == null) { close { onOpenNativeChildren() } }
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
                    customActions.forEach { (title, icon, action) ->
                        AttachmentAction(title, icon, afterClose == null) {
                            close { action() }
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
            focusable = carry?.pointerHeld != true,
            popupTrigger = trigger,
            carryState = carry,
            slideScrollState = scroll,
            fluidExpanded = afterClose == null,
            onFluidClosed = {
                val action = afterClose
                onDismiss()
                action?.invoke()
            },
        ) {
            menu()
        }
    } else {
        // Other screens without a composer trigger retain their existing presentation.
        com.agclio.ui.designsystem.DsModalDialog(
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

/** The composer's + keeps its existing material and rebound; the shared L1 carry owns only drag. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ComposerAttachmentButton(
    expanded: Boolean,
    trigger: DsPopupTriggerState?,
    size: Dp,
    closedFill: Color,
    expandedFill: Color,
    expandedInk: Color,
    onAnchor: ((IntRect) -> Unit)?,
    onClick: () -> Unit,
) {
    val visuallyOpen = isPopupTriggerVisuallyOpen(expanded, trigger)
    val plusRotation = AppMotion.topBarExpandRotation(expanded = visuallyOpen)
    val fill by animateColorAsState(
        targetValue = if (visuallyOpen) expandedFill else closedFill,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
        label = "composer_plus_fill",
    )
    val tint by animateColorAsState(
        targetValue = if (visuallyOpen) expandedInk else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
        label = "composer_plus_tint",
    )
    val interaction = remember { MutableInteractionSource() }
    val carry = trigger?.dragSelection?.takeIf { onAnchor != null }
    val label = stringResource(R.string.chat_input_bar_add_attachments)
    Box(
        modifier = Modifier.size(size)
            .pressScaleFeedback(interaction)
            .dsReportButtonAnchor(onAnchor)
            .dsJellyPopupRebound(expanded = expanded, trigger = trigger)
            .clip(CircleShape)
            .background(fill, CircleShape),
    ) {
        Box(
            modifier = (if (carry != null) Modifier.dsPopupAnchorCarry(carry) else Modifier)
                .minimumInteractiveComponentSize()
                .clip(CircleShape)
                .combinedClickable(
                    interactionSource = interaction,
                    indication = LocalIndication.current,
                    role = Role.Button,
                    onClick = onClick,
                    onLongClickLabel = label,
                    onLongClick = if (carry != null) {
                        {
                            if (!expanded) {
                                carry.openedFromLongPress()
                                onClick()
                            }
                        }
                    } else null,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = DsRoundedIcons.Add,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(20.dp).graphicsLayer { rotationZ = plusRotation.value },
            )
        }
    }
}
