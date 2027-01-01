package com.agclio.ui.designsystem

import androidx.compose.runtime.CompositionLocalProvider
import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.theme.AppMotion
import com.agclio.theme.dsCollapseRebound
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedContent
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.remember
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.agclio.theme.AgclioDesign
import com.agclio.theme.isAppInDarkTheme

/** Workspace/chat/editor header: shared slots keep compact content and native system insets. */
@OptIn(ExperimentalMaterial3Api::class)
/** Painted layer for compact top-bar controls; callers retain input, backdrop, and motion. */
@Composable
fun DsTopBarCapsuleSurface(
    color: Color,
    border: BorderStroke? = null,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") shadowElevation: Dp = AgclioDesign.elevation.flat,
    backdropBase: Color? = null,
    content: @Composable () -> Unit = {},
) {
    val isDark = isAppInDarkTheme()
    val hasFloatingSurface = backdropBase != null && backdropBase.alpha > 0f
    val glass = hasFloatingSurface && dsMaterialHasBackdrop()
    val chromeMod = Modifier.dsFloatingSurfaceChrome(
        shape = CircleShape,
        isDark = isDark,
        backdropBase = backdropBase,
        pressedScale = 1.06f,
        elevationEnabled = hasFloatingSurface,
        rimEnabled = hasFloatingSurface, continuousControlRim = true,
    )
    Surface(
        modifier = modifier.then(chromeMod),
        shape = CircleShape,
        color = if (glass) Color.Transparent else color,
        border = if (hasFloatingSurface) null else border,
        shadowElevation = AgclioDesign.elevation.flat,
        content = content,
    )
}
/** One clickable icon slot inside [DsTopBarActionCapsule]. */
@Immutable
data class DsTopBarCapsuleAction(
    val icon: ImageVector,
    val contentDescription: String?,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val tint: Color? = null,
    val menuExpanded: Boolean = false,
    val menuContent: (@Composable () -> Unit)? = null,
    val searchMorphSource: DsJellySearchAnchor? = null,
)
/**
 * Shared 40dp glass pill grouping 2–3 peer top-bar icon actions (e.g. `+` and `⚙`) inside a
 * single capsule surface instead of splitting them into separate pills. Inherits liquid-glass
 * refraction, frosted blur, finger-following glow, and Q-弹 bounce from [DsTopBarCapsuleSurface],
 * while each slot keeps its own hit target, semantics, and finger-anchored press feedback.
 */
@Composable
fun DsTopBarActionCapsule(
    actions: List<DsTopBarCapsuleAction>,
    modifier: Modifier = Modifier,
    height: Dp = 40.dp,
    containerColor: Color = dsMaterialCardColor(dsGroupedCardColor()),
    backdropBase: Color? = dsGroupedCardColor(),
    border: BorderStroke? = null,
    shadowElevation: Dp = AgclioDesign.elevation.flat,
) {
    if (actions.isEmpty()) return
    val slotSize = (height - 4.dp).coerceAtLeast(32.dp)
    val defaultTint = MaterialTheme.colorScheme.onSurface
    val trigger = rememberDsPopupTriggerState()
    val fluid = com.agclio.theme.isJellyPopupMotionEnabled()
    val capsuleModifier = if (actions.any { it.menuContent != null }) {
        modifier.dsCollapseRebound(expanded = actions.any { it.menuExpanded }, trigger = trigger)
    } else {
        modifier
    }
    DsTopBarCapsuleSurface(
        color = containerColor,
        border = border,
        modifier = capsuleModifier,
        shadowElevation = shadowElevation,
        backdropBase = backdropBase,
    ) {
        Row(
            modifier = Modifier
                .height(height)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            actions.forEach { action ->
                val baseTint = action.tint ?: defaultTint
                val resolvedTint = if (action.enabled) {
                    baseTint
                } else {
                    baseTint.copy(alpha = minOf(baseTint.alpha, AgclioDesign.alpha.disabled))
                }
                val slotInteraction = remember { MutableInteractionSource() }
                val source = if (action.menuContent != null && fluid) rememberDsFluidPopupTrigger() else null
                Box(
                    modifier = Modifier
                        .size(slotSize)
                        .dsJellySearchSource(action.searchMorphSource, resolvedTint, grouped = true)
                        .then(if (source == null) Modifier else Modifier.dsFluidPopupTrigger(source))
                        .clip(CircleShape)
                        .dsOpacityPressFeedback(enabled = action.enabled)
                        .clickable(
                            interactionSource = slotInteraction,
                            indication = null,
                            enabled = action.enabled,
                            role = Role.Button,
                            onClick = { action.searchMorphSource?.capture(); action.onClick() },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = action.icon,
                        contentDescription = action.contentDescription,
                        tint = resolvedTint,
                        modifier = Modifier.size(AgclioDesign.iconSizes.md),
                    )
                    action.menuContent?.let { menu ->
                        CompositionLocalProvider(
                            LocalTopBarPopupTrigger provides trigger,
                            LocalTopBarFluidPopupTrigger provides source,
                            content = menu,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun DsWorkspaceTopBar(
    title: @Composable () -> Unit,
    navigationIcon: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    expandedHeight: Dp = 64.dp,
    containerColor: Color = MaterialTheme.colorScheme.background,
    actions: @Composable RowScope.() -> Unit = {}
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(containerColor)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
            .height(expandedHeight)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(contentAlignment = Alignment.Center) { navigationIcon() }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) { title() }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End,
                content = actions,
            )
        }
    }
}

/** 统一二级页与设置页顶栏（左侧关闭/返回 + 21sp 粗标题 + 右侧主操作插槽）。 */
@Composable
fun DsTopBar(
    title: String,
    navigationIcon: ImageVector,
    navigationDescription: String?,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCanvasColor(),
    applyEdgeMaterial: Boolean = true,
    centerContent: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    DsTopBarLayout(
        title = title,
        navigationIcon = navigationIcon,
        navigationDescription = navigationDescription,
        onNavigateBack = onNavigateBack,
        modifier = modifier,
        scrolled = false,
        actions = actions,
        centerContent = centerContent,
        containerColor = containerColor,
        applyEdgeMaterial = applyEdgeMaterial
    )
}

/** Scroll-aware variant; caller supplies scroll state from its existing list. */
@Composable
fun DsTopBar(
    title: String,
    navigationIcon: ImageVector,
    navigationDescription: String?,
    onNavigateBack: () -> Unit,
    scrolled: Boolean,
    modifier: Modifier = Modifier,
    titleLeading: (@Composable () -> Unit)? = null,
    titleTrailing: (@Composable () -> Unit)? = null,
    onTitleClick: (() -> Unit)? = null,
    titleClickDescription: String? = null,
    titleHorizontalPadding: Dp = 56.dp,
    containerColor: Color = dsGroupedCanvasColor(),
    applyEdgeMaterial: Boolean = true,
    centerContent: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    DsTopBarLayout(
        title = title,
        navigationIcon = navigationIcon,
        navigationDescription = navigationDescription,
        onNavigateBack = onNavigateBack,
        modifier = modifier,
        scrolled = scrolled,
        actions = actions,
        titleLeading = titleLeading,
        titleTrailing = titleTrailing,
        centerContent = centerContent,
        onTitleClick = onTitleClick,
        titleClickDescription = titleClickDescription,
        titleHorizontalPadding = titleHorizontalPadding,
        containerColor = containerColor,
        applyEdgeMaterial = applyEdgeMaterial
    )
}

@Composable
private fun DsTopBarLayout(
    title: String,
    navigationIcon: ImageVector,
    navigationDescription: String?,
    onNavigateBack: () -> Unit,
    modifier: Modifier,
    scrolled: Boolean,
    actions: @Composable RowScope.() -> Unit,
    titleLeading: (@Composable () -> Unit)? = null,
    titleTrailing: (@Composable () -> Unit)? = null,
    centerContent: (@Composable () -> Unit)? = null,
    onTitleClick: (() -> Unit)? = null,
    titleClickDescription: String? = null,
    titleHorizontalPadding: Dp = 56.dp,
    containerColor: Color = dsGroupedCanvasColor(),
    applyEdgeMaterial: Boolean = true
) {
    val reduced = AgclioDesign.reducedMotion
    val hostProvidedScrim = LocalDsTopBarEdgeMaterialProvided.current
    val buttonFill = dsMaterialCardColor(dsGroupedCardColor())
    // 顶部用共享 Telegram 式渐进模糊与柔边渐隐代替实色分隔；当由 DsPageFrame(overlayHeader=true) 统一承载时不再重复叠加。
    val scrimModifier = if (applyEdgeMaterial && !hostProvidedScrim) {
        Modifier.dsTopEdgeMaterial(base = containerColor, backdrop = true)
    } else {
        Modifier
    }
    Column(modifier = modifier.then(scrimModifier).fillMaxWidth()) {
        DsCenteredBarLayout(
            minRowHeight = AgclioDesign.sizes.listRow,
            titleHorizontalPadding = titleHorizontalPadding,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
            content = {
                DsTopBarIconButton(
                    icon = navigationIcon,
                    contentDescription = navigationDescription,
                    onClick = onNavigateBack,
                    modifier = Modifier.layoutId("nav")
                )

                Box(
                    modifier = Modifier.layoutId("center"),
                    contentAlignment = Alignment.Center
                ) {
                    if (centerContent != null) {
                        centerContent()
                    } else {
                        val titleBody: @Composable (Modifier) -> Unit = { rowMod ->
                            Row(
                                modifier = rowMod,
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                            ) {
                                titleLeading?.invoke()
                                AnimatedContent(
                                    targetState = title,
                                    transitionSpec = { AppMotion.Transitions.pageSwitch(reduced) },
                                    modifier = Modifier.weight(1f, fill = false),
                                    label = "top_bar_title"
                                ) { currentTitle ->
                                    Text(
                                        text = currentTitle,
                                        style = AgclioDesign.typography.pageTitle,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center
                                    )
                                }
                                titleTrailing?.invoke()
                            }
                        }
                        if (onTitleClick != null) {
                            val titleInteraction = remember { MutableInteractionSource() }
                            val glassTitleCapsule = dsMaterialHasBackdrop()
                            val titleTactileEnabled = !glassTitleCapsule && !reduced
                            val titleTactile = rememberDsTactileState(DsTactilePreset.CAPSULE)
                            Box(
                                modifier = Modifier
                                    .then(
                                        if (glassTitleCapsule) Modifier
                                        else Modifier.animateContentSize(AppMotion.Springs.snappy(reduced))
                                    )
                                    .zIndex(if (titleTactileEnabled && titleTactile.isActive) 1f else 0f)
                                    .dsTactilePointer(titleTactile, enabled = titleTactileEnabled),
                                contentAlignment = Alignment.Center,
                            ) {
                                DsTopBarCapsuleSurface(
                                    color = buttonFill,
                                    border = null,
                                    backdropBase = dsGroupedCardColor(),
                                    modifier = Modifier
                                        .matchParentSize()
                                        .dsTactileShell(titleTactile, CircleShape, enabled = titleTactileEnabled)
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .clickable(
                                            interactionSource = titleInteraction,
                                            indication = null,
                                            role = Role.Button,
                                            onClick = onTitleClick
                                        )
                                        .dsTactileContent(titleTactile, enabled = titleTactileEnabled)
                                        .semantics {
                                            heading()
                                            titleClickDescription?.let { contentDescription = it }
                                        }
                                ) {
                                    titleBody(
                                        Modifier.padding(
                                            start = AgclioDesign.spacing.md,
                                            end = if (titleTrailing != null) AgclioDesign.spacing.sm else AgclioDesign.spacing.md,
                                            top = AgclioDesign.spacing.xs,
                                            bottom = AgclioDesign.spacing.xs
                                        )
                                    )
                                }
                            }
                        } else {
                            titleBody(Modifier.semantics { heading() })
                        }
                    }
                }

                Row(
                    modifier = Modifier.layoutId("actions"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    content = actions
                )
            }
        )
    }
}

/** Center the title on the bar, clamping it between measured navigation and actions. */
@Composable
internal fun DsCenteredBarLayout(
    modifier: Modifier,
    minRowHeight: Dp,
    titleHorizontalPadding: Dp = 0.dp,
    content: @Composable () -> Unit,
) {
    val slotGap = AgclioDesign.spacing.sm
    Layout(modifier = modifier, content = content) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val navPlaceable = measurables.first { it.layoutId == "nav" }.measure(loose)
        val actionsPlaceable = measurables.first { it.layoutId == "actions" }.measure(loose)
        val gapPx = slotGap.roundToPx()
        val minPadPx = titleHorizontalPadding.roundToPx()
        val totalWidth = constraints.maxWidth
        val availStart = maxOf(navPlaceable.width + gapPx, minPadPx).coerceAtMost(totalWidth)
        val availEnd = (totalWidth - maxOf(actionsPlaceable.width + gapPx, if (actionsPlaceable.width > 0) 0 else minPadPx))
            .coerceAtLeast(availStart)
        val centerMaxWidth = (availEnd - availStart).coerceAtLeast(0)
        val centerPlaceable = measurables.first { it.layoutId == "center" }
            .measure(loose.copy(maxWidth = centerMaxWidth))
        val height = maxOf(
            minRowHeight.roundToPx(),
            navPlaceable.height,
            centerPlaceable.height,
            actionsPlaceable.height
        )
        val idealCenterX = (totalWidth - centerPlaceable.width) / 2
        val maxCenterX = (availEnd - centerPlaceable.width).coerceAtLeast(availStart)
        val centerX = idealCenterX.coerceIn(availStart, maxCenterX)
        layout(totalWidth, height) {
            navPlaceable.placeRelative(0, (height - navPlaceable.height) / 2)
            centerPlaceable.placeRelative(centerX, (height - centerPlaceable.height) / 2)
            actionsPlaceable.placeRelative(
                (totalWidth - actionsPlaceable.width).coerceAtLeast(0),
                (height - actionsPlaceable.height) / 2
            )
        }
    }
}
