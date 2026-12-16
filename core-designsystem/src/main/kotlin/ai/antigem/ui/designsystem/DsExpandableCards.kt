package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.PopupMotionStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.dsCollapseRebound
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 滚动容器（如 SettingsPageBody / SettingsSubPage）向下透传的“回到顶部”挂钩。
 * 当用户在已滚动状态下点击顶栏「+」展开 [DsTopBarExpandCard] 时，自动平滑滚回顶部，避免卡片在视口外展开。
 */
val LocalDsScrollToTop = staticCompositionLocalOf<(suspend () -> Unit)?> { null }

/**
 * Agclio 标志性顶栏 40dp 玻璃胶囊展开按钮：
 * 点击时图标旋转 45°（默认「+」→「×」）并在玻璃态与高对比态之间平滑切换。
 */
@Composable
fun DsTopBarExpandButton(
    expanded: Boolean,
    onToggle: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    icon: ImageVector = DsRoundedIcons.Add,
    expandedRotationDegrees: Float = 45f,
    enabled: Boolean = true
) {
    val reduced = AgclioDesign.reducedMotion
    val rotation = AppMotion.topBarExpandRotation(expanded, expandedRotationDegrees)
    val fill by animateColorAsState(
        targetValue = if (expanded) dsHighContrastFill() else dsMaterialCardColor(dsGroupedCardColor()),
        animationSpec = AppMotion.standardTween(AppMotion.Durations.NORMAL, reduced),
        label = "ds_top_bar_expand_fill"
    )
    val tint by animateColorAsState(
        targetValue = if (expanded) dsOnHighContrastFill() else MaterialTheme.colorScheme.onSurface,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.NORMAL, reduced),
        label = "ds_top_bar_expand_tint"
    )
    val border = if (expanded) BorderStroke(0.dp, Color.Transparent) else dsFloatingControlBorder()

    DsTopBarCapsuleSurface(
        color = fill,
        border = border,
        backdropBase = if (expanded) null else dsGroupedCardColor(),
        modifier = modifier
            .dsCollapseRebound(expanded = expanded)
            .size(40.dp)
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable(enabled = enabled, role = Role.Button, onClick = onToggle),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier
                    .size(20.dp)
                    .graphicsLayer { rotationZ = rotation.value }
            )
        }
    }
}

/**
 * Agclio 标志性顶栏弹簧展开大卡片：
 * 默认以右上角 [TransformOrigin(1f, 0f)] 为原点弹簧展开，并自带 [Modifier.dsCollapsibleGap]
 * 与 [LocalDsScrollToTop] 自动回顶，适用于列表页顶部的紧凑数值/选项新建卡片。
 */
@Composable
fun DsTopBarExpandCard(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    title: String? = null,
    subtitle: String? = null,
    badge: (@Composable () -> Unit)? = null,
    transformOrigin: TransformOrigin = TransformOrigin(1f, 0f),
    contentPadding: PaddingValues = PaddingValues(AgclioDesign.spacing.lg),
    verticalSpacing: Dp = AgclioDesign.spacing.md,
    autoScrollToTop: Boolean = true,
    onScrollToTop: (suspend () -> Unit)? = LocalDsScrollToTop.current,
    label: String = "ds_top_bar_expand_card",
    content: @Composable ColumnScope.() -> Unit
) {
    val reduced = AgclioDesign.reducedMotion
    val motionStyle = ThemeManager.popupMotionStyle
    val cardOrigin = transformOrigin
    val jellyScaleX = remember { Animatable(1f) }
    val jellyScaleY = remember { Animatable(1f) }
    var wasExpanded by remember { mutableStateOf(expanded) }
    LaunchedEffect(expanded) {
        if (!wasExpanded && expanded && autoScrollToTop) {
            onScrollToTop?.invoke()
        }
        wasExpanded = expanded
    }
    LaunchedEffect(expanded, motionStyle, reduced) {
        if (reduced || motionStyle == PopupMotionStyle.CRISP) {
            jellyScaleX.snapTo(1f)
            jellyScaleY.snapTo(1f)
        } else if (expanded) {
            jellyScaleX.snapTo(AppMotion.Transitions.topBarExpandCardJellyStartX(motionStyle))
            jellyScaleY.snapTo(AppMotion.Transitions.topBarExpandCardJellyStartY(motionStyle))
            coroutineScope {
                launch {
                    jellyScaleX.animateTo(
                        1f,
                        AppMotion.Transitions.topBarExpandCardJellyScaleX(open = true, style = motionStyle)
                    )
                }
                launch {
                    jellyScaleY.animateTo(
                        1f,
                        AppMotion.Transitions.topBarExpandCardJellyScaleY(open = true, style = motionStyle)
                    )
                }
            }
        } else {
            coroutineScope {
                launch {
                    jellyScaleX.animateTo(
                        AppMotion.Transitions.topBarExpandCardJellyStartX(motionStyle),
                        AppMotion.Transitions.topBarExpandCardJellyScaleX(open = false, style = motionStyle)
                    )
                }
                launch {
                    jellyScaleY.animateTo(
                        AppMotion.Transitions.topBarExpandCardJellyStartY(motionStyle),
                        AppMotion.Transitions.topBarExpandCardJellyScaleY(open = false, style = motionStyle)
                    )
                }
            }
        }
    }

    AnimatedVisibility(
        visible = expanded,
        modifier = modifier.dsCollapsibleGap(),
        enter = AppMotion.Transitions.topBarExpandCardEnter(reduced, cardOrigin, motionStyle),
        exit = AppMotion.Transitions.topBarExpandCardExit(reduced, cardOrigin, motionStyle),
        label = label
    ) {
        DsGroupedCard(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    if (!reduced && motionStyle != PopupMotionStyle.CRISP) {
                        this.transformOrigin = cardOrigin
                        scaleX = jellyScaleX.value
                        scaleY = jellyScaleY.value
                    }
                }
        ) {
            DsSpacedColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(contentPadding),
                verticalSpacing = verticalSpacing
            ) {
                if (!title.isNullOrBlank() || badge != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        if (!title.isNullOrBlank()) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                        }
                        if (badge != null) badge()
                    }
                }
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                content()
            }
        }
    }
}

/**
 * 行内弹簧展开设置/数值卡：
 * 点击标准 [DsSettingsRow]（右侧旋转箭头）后，原地丝滑展开紧凑的数值或选项编辑区，
 * 避免为了 1~3 个数值或选项单独推入完整二级页。
 *
 * - [standalone] = false（默认）：直接放进 [DsSettingsGroup] 或 [DsGroupedCard] 的槽位里，展开时该行卡片平滑增高；
 * - [standalone] = true：独立渲染为一张 [DsGroupedCard]。
 */
@Composable
fun DsExpandableSettingsRow(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    value: String? = null,
    icon: ImageVector? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    standalone: Boolean = false,
    showDivider: Boolean = true,
    verticalSpacing: Dp = AgclioDesign.spacing.md,
    editorPadding: PaddingValues = PaddingValues(
        start = AgclioDesign.spacing.lg,
        end = AgclioDesign.spacing.lg,
        top = AgclioDesign.spacing.md,
        bottom = AgclioDesign.spacing.lg
    ),
    editorContent: @Composable ColumnScope.() -> Unit
) {
    val body: @Composable ColumnScope.() -> Unit = {
        DsSettingsRow(
            title = title,
            subtitle = subtitle,
            icon = icon,
            leading = leading,
            trailingText = value,
            trailing = trailing,
            enabled = enabled,
            expanded = expanded,
            onClick = onToggle
        )
        DsExpandableContent(expanded = expanded) {
            if (showDivider) {
                DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg))
            }
            DsSpacedColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(editorPadding),
                verticalSpacing = verticalSpacing,
                content = editorContent
            )
        }
    }
    if (standalone) {
        DsGroupedCard(modifier = modifier.fillMaxWidth(), content = body)
    } else {
        Column(modifier = modifier.fillMaxWidth(), content = body)
    }
}
