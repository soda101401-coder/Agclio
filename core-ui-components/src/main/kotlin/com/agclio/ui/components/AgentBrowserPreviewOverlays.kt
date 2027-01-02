package com.agclio.ui.components
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.core.resources.R
import com.agclio.data.webpreview.AgentActionVisual
import com.agclio.data.webpreview.WebPreviewBridge
import com.agclio.data.webpreview.WebPreviewState
import com.agclio.data.webpreview.WebPreviewTabSummary
import com.agclio.data.webpreview.WebPreviewViewport
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSheetHeightPolicy
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.dsFloatingSurfaceChrome
import com.agclio.ui.designsystem.dsMaterialHasBackdrop
import com.agclio.ui.designsystem.dsGroupedCardColor
import java.net.URI
import kotlinx.coroutines.launch

@Composable
internal fun AgentBrowserSecondaryMenu(
    state: WebPreviewState,
    isDark: Boolean,
    onCopyUrl: () -> Unit,
    onToggleViewport: () -> Unit,
    onTogglePause: () -> Unit,
    onDismissPreview: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(AgclioDesign.radii.lg)
    val menuFill = if (dsMaterialHasBackdrop()) Color.Transparent else scheme.surfaceContainerHigh
    Column(
        modifier = modifier
            .width(210.dp)
            .clip(shape)
            .background(menuFill, shape)
            .dsFloatingSurfaceChrome(
                shape = shape,
                isDark = isDark,
                backdropBase = scheme.surfaceContainerHigh,
                usePopoverShadow = true,
                popoverCornerRadius = AgclioDesign.radii.lg,
            )
            .padding(vertical = 6.dp),
    ) {
        if (state.url.isNotBlank()) {
            SecondaryMenuItem(
                icon = DsRoundedIcons.Copy,
                label = stringResource(R.string.agent_browser_copy_url),
                onClick = onCopyUrl,
            )
        }
        SecondaryMenuItem(
            icon = DsRoundedIcons.Globe,
            label = stringResource(
                if (state.viewport == WebPreviewViewport.DESKTOP) R.string.agent_browser_viewport_mobile
                else R.string.agent_browser_viewport_desktop
            ),
            onClick = onToggleViewport,
        )
        SecondaryMenuItem(
            icon = if (state.agentPaused) DsRoundedIcons.Play else DsRoundedIcons.Pause,
            label = stringResource(
                if (state.agentPaused) R.string.agent_browser_resume_agent
                else R.string.agent_browser_pause_agent
            ),
            onClick = onTogglePause,
        )
        SecondaryMenuItem(
            icon = DsRoundedIcons.Close,
            label = stringResource(R.string.agent_browser_dismiss_preview),
            onClick = onDismissPreview,
        )
    }
}

@Composable
private fun SecondaryMenuItem(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Medium,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Animated bounding ring + ripple highlighting live agent clicks/typing without mutating DOM. */
@Composable
internal fun AgentBrowserActionOverlay(
    action: AgentActionVisual,
    modifier: Modifier = Modifier,
) {
    val progress = remember(action.ts) { Animatable(0f) }
    val reducedMotion = AgclioDesign.reducedMotion
    val ringColor = MaterialTheme.colorScheme.primary
    LaunchedEffect(action.ts, reducedMotion) {
        progress.snapTo(0f)
        progress.animateTo(1f, animationSpec = AppMotion.Optical.webPreviewActionRipple(reducedMotion))
    }
    Canvas(modifier = modifier.fillMaxSize()) {
        val sx = size.width / action.vw.coerceAtLeast(1f)
        val sy = size.height / action.vh.coerceAtLeast(1f)
        val left = (action.x * sx).coerceIn(0f, size.width)
        val top = (action.y * sy).coerceIn(0f, size.height)
        val rw = (action.w * sx).coerceAtLeast(18f).coerceAtMost((size.width - left).coerceAtLeast(0f))
        val rh = (action.h * sy).coerceAtLeast(18f).coerceAtMost((size.height - top).coerceAtLeast(0f))
        val alpha = (1f - progress.value * 0.45f).coerceIn(0.25f, 1f)
        drawRoundRect(
            color = ringColor.copy(alpha = 0.16f * alpha),
            topLeft = Offset(left, top),
            size = Size(rw, rh),
            cornerRadius = CornerRadius(10f, 10f),
        )
        drawRoundRect(
            color = ringColor.copy(alpha = alpha),
            topLeft = Offset(left, top),
            size = Size(rw, rh),
            cornerRadius = CornerRadius(10f, 10f),
            style = Stroke(width = 2.5.dp.toPx()),
        )
        val cx = left + rw / 2f
        val cy = top + rh / 2f
        val rippleRadius = 10.dp.toPx() + 30.dp.toPx() * progress.value
        drawCircle(
            color = ringColor.copy(alpha = (1f - progress.value).coerceIn(0f, 0.85f)),
            radius = rippleRadius,
            center = Offset(cx, cy),
            style = Stroke(width = 2.dp.toPx()),
        )
    }
}

internal fun extractDisplayHost(rawUrl: String): String {
    if (rawUrl.isBlank()) return ""
    return runCatching {
        val uri = URI(rawUrl)
        val host = uri.host?.removePrefix("www.").orEmpty()
        val port = uri.port
        when {
            host.isBlank() -> rawUrl
            port > 0 && port != 80 && port != 443 -> "$host:$port"
            else -> host
        }
    }.getOrDefault(rawUrl)
}

internal fun copyUrlToClipboard(context: Context, url: String) {
    if (url.isBlank()) return
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("url", url))
    AppToastHelper.showToast(context.getString(R.string.agent_browser_url_copied))
}
