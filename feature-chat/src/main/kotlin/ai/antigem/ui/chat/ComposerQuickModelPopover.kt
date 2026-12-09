package ai.antigem.ui.chat

import ai.antigem.domain.model.ModelFamily
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarks
import ai.antigem.ui.designsystem.DsButtonAnchoredPopup
import ai.antigem.ui.designsystem.DsCompactPopoverMotion
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp

internal data class QuickModelEntry(
    val id: String,
    val name: String,
    val subtitle: String? = null,
    val family: ModelFamily = ModelFamily.OTHER,
    val isMore: Boolean = false
)

/** The finger belongs to the activity, while menu rows belong to a Popup window.
 * Keep their hit test in screen coordinates and resolve the release synchronously.
 */
internal class QuickModelDragState {
    private val rows = mutableMapOf<String, Pair<QuickModelEntry, () -> Rect?>>()
    var finger by mutableStateOf<Offset?>(null)
        private set
    var hovered by mutableStateOf<QuickModelEntry?>(null)
        private set

    fun register(entry: QuickModelEntry, screenBounds: () -> Rect?) {
        rows[entry.id] = entry to screenBounds
        hovered = pick()
    }

    fun move(position: Offset) {
        finger = position
        hovered = pick()
    }

    fun pick(): QuickModelEntry? {
        val point = finger ?: return null
        return rows.values.firstOrNull { (_, screenBounds) ->
            screenBounds()?.contains(point) == true
        }?.first
    }

    fun clear() {
        rows.clear()
        finger = null
        hovered = null
    }
}

/**
 * Telegram-style press-and-drag quick model picker card.
 * Strictly follows [DsFloatingPopover] + [DsButtonAnchoredPopup] card standards.
 */
@Composable
internal fun ComposerQuickModelPopover(
    entries: List<QuickModelEntry>,
    currentModelId: String,
    composerWidth: Dp,
    anchor: IntRect,
    drag: QuickModelDragState,
    onDismiss: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val isDark = isAppInDarkTheme()
    val colors = MaterialTheme.colorScheme
    val resolvedHover = drag.hovered
    LaunchedEffect(resolvedHover?.id) {
        if (resolvedHover != null) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    DsButtonAnchoredPopup(
        anchor = anchor,
        focusable = false,
        onDismissRequest = onDismiss
    ) {
        DsCompactPopoverMotion(
            closing = false,
            onClosed = onDismiss,
            modifier = Modifier.width(composerWidth),
            contentAlignment = Alignment.Center
        ) {
            DsFloatingPopover(
                modifier = Modifier.width(composerWidth),
                contentPadding = PaddingValues(0.dp),
                cornerRadius = AntiGemDesign.radii.composer,
                backdrop = true
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "滑动选择模型 · 松手即切换",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                        Text(
                            text = when {
                                resolvedHover != null -> resolvedHover.name
                                drag.finger != null -> "松手取消"
                                else -> "上下滑动"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (resolvedHover != null) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (resolvedHover != null) colors.onSurface else colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 150.dp)
                        )
                    }

                    DsHairlineDivider(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        color = colors.onSurface.copy(alpha = 0.08f)
                    )

                    entries.forEach { entry ->
                        key(entry.id) {
                            val isHovered = entry.id == resolvedHover?.id
                            val isCurrent = !entry.isMore && entry.id == currentModelId
                            val scale by animateFloatAsState(
                                targetValue = if (isHovered) 1.015f else 1f,
                                animationSpec = AppMotion.Springs.snappy(AntiGemDesign.reducedMotion),
                                label = "quick_model_row_scale"
                            )
                            val hoverFill = if (isHovered) {
                                colors.onSurface.copy(alpha = if (isDark) 0.14f else 0.09f)
                            } else Color.Transparent

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onGloballyPositioned { coordinates ->
                                        drag.register(entry) { coordinates.gestureScreenBounds() }
                                    }
                                    .graphicsLayer {
                                        scaleX = scale
                                        scaleY = scale
                                    }
                                    .clip(RoundedCornerShape(AntiGemDesign.radii.md))
                                    .background(hoverFill)
                                    .heightIn(min = 44.dp)
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (entry.isMore) {
                                    Icon(
                                        imageVector = DsRoundedIcons.MoreHorizontal,
                                        contentDescription = null,
                                        tint = colors.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                } else {
                                    val mark = remember(entry.id, entry.name, entry.family) {
                                        BrandMarks.forModel(entry.id, entry.name, entry.family)
                                    }
                                    if (mark != null) {
                                        BrandLogo(
                                            spec = mark,
                                            size = BrandLogoSizes.Row,
                                            tone = BrandLogoTone.BrandColor
                                        )
                                    } else {
                                        Icon(
                                            imageVector = DsRoundedIcons.Model,
                                            contentDescription = null,
                                            tint = colors.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = entry.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isCurrent || isHovered) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (isCurrent || isHovered) colors.onSurface else colors.onSurface.copy(alpha = 0.88f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    entry.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                                        Text(
                                            text = sub,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                if (isCurrent) {
                                    Icon(
                                        imageVector = DsRoundedIcons.Check,
                                        contentDescription = null,
                                        tint = colors.onSurface,
                                        modifier = Modifier.size(16.dp)
                                    )
                                } else if (entry.isMore) {
                                    Icon(
                                        imageVector = DsRoundedIcons.Right,
                                        contentDescription = null,
                                        tint = colors.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
