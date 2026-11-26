package ai.antigem.ui.components

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.dsGroupedCanvasColor

/**
 * Grok-inspired narrow anchored floating quick-action popover above the composer's [+] button.
 * Zero background dimming (clear backdrop), compact 176dp width, crisp monochrome items.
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
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val density = LocalDensity.current
        val xOffset = with(density) { 16.dp.roundToPx() }
        val yOffset = with(density) { 84.dp.roundToPx() }
        DisposableEffect(window, xOffset, yOffset) {
            window?.apply {
                setDimAmount(0f)
                setWindowAnimations(0)
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setLayout(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT)
                setGravity(Gravity.BOTTOM or Gravity.START)
                attributes = attributes.apply {
                    x = xOffset
                    y = yOffset
                }
            }
            onDispose { }
        }

        DsFloatingPopover(
            modifier = Modifier.width(176.dp).graphicsLayer {
                val progress = visibility.value
                alpha = progress
                translationY = if (reducedMotion) 0f else 8.dp.toPx() * (1f - progress)
            },
            contentPadding = PaddingValues(6.dp),
            containerColor = dsGroupedCanvasColor().copy(alpha = 1f)
        ) {
            DsChoiceRow(
                title = "摄像头",
                selected = false,
                icon = Icons.Outlined.PhotoCamera,
                enabled = afterClose == null,
                onClick = { close { onTakePhoto() } }
            )
            DsChoiceRow(
                title = "图库",
                selected = false,
                icon = Icons.Outlined.Image,
                enabled = afterClose == null,
                onClick = { close { onPickImage() } }
            )
            DsChoiceRow(
                title = "文件",
                selected = false,
                icon = Icons.Outlined.Description,
                enabled = afterClose == null,
                onClick = { close { onPickFile() } }
            )
            DsChoiceRow(
                title = "工作空间",
                selected = false,
                icon = Icons.Outlined.Folder,
                enabled = afterClose == null,
                onClick = { close { (onOpenWorkspace ?: onPickFromFiles).invoke() } }
            )

            if (onOpenSkills != null || onOpenMcp != null) {
                DsHairlineDivider(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
            }

            if (onOpenSkills != null) {
                DsChoiceRow(
                    title = "技能",
                    selected = false,
                    icon = Icons.Outlined.AutoAwesome,
                    enabled = afterClose == null,
                    onClick = { close { onOpenSkills() } }
                )
            }

            if (onOpenMcp != null) {
                DsChoiceRow(
                    title = "MCP",
                    selected = false,
                    icon = Icons.Outlined.Hub,
                    enabled = afterClose == null,
                    onClick = { close { onOpenMcp() } }
                )
            }
        }
    }
}
