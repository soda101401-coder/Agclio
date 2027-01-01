package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.theme.ThemeManager
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.components.bouncyVerticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.vector.ImageVector

/** Measured height of an overlaid page header; scroll content pads itself by this amount. */
val LocalPageHeaderHeight = compositionLocalOf { 0.dp }

/** Measured height of an overlaid page footer; scroll content pads its bottom by this amount. */
val LocalPageFooterHeight = compositionLocalOf { 0.dp }

/**
 * Fixed header and optional footer around a bounded content area. Use the host's original
 * renderer and scroll state. Apply safe drawing/IME insets once at the outermost owner.
 *
 * [overlayHeader] lets the content run underneath the header so it fades into the shared top
 * gradient instead of stopping at a hard edge; the header height is published through
 * [LocalPageHeaderHeight] for the scroll content to offset itself.
 */
@Composable
fun DsPageFrame(
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCanvasColor(),
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    insets: WindowInsets = WindowInsets.safeDrawing,
    header: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
    overlayHeader: Boolean = false,
    overlayHeaderSolidFraction: Float = 0.56f,
    overlayHeaderBackdrop: Boolean = true,
    overlayHeaderPreferCanvasFadeInLight: Boolean = false,
    focusOverlayMotion: DsFocusOverlayState? = null,
    focusOverlayBodyEnabled: Boolean = true,
    content: @Composable BoxScope.() -> Unit
) {
    val deepChroma = isAppInDarkTheme() && ThemeManager.deepChromaEnabled
    val surfaceModifier = if (deepChroma && focusOverlayMotion == null) {
        modifier.fillMaxSize().dsDeepChromaSurfaceBackdrop()
    } else {
        modifier.fillMaxSize()
    }
    Surface(
        modifier = surfaceModifier,
        color = if (deepChroma || focusOverlayMotion != null) Color.Transparent else containerColor,
        contentColor = contentColor
    ) {
        if (focusOverlayMotion != null) {
            Box(
                Modifier.fillMaxSize()
                    .dsFocusOverlayLayer(focusOverlayMotion, DsFocusOverlayLayer.BACKDROP)
                    .then(if (deepChroma) Modifier.dsDeepChromaSurfaceBackdrop() else Modifier.background(containerColor)),
            )
        }
        if (overlayHeader) {
            DsMaterialHost(sourceFill = containerColor, useDeepChromaBackground = deepChroma) {
                SubcomposeLayout(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(insets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                ) { constraints ->
                    val layoutWidth = constraints.maxWidth
                    val layoutHeight = constraints.maxHeight
                    val looseConstraints = constraints.copy(minWidth = 0, minHeight = 0)

                    val headerPlaceables = if (header != null) {
                        subcompose(DsPageFrameSlot.Header) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .dsFocusOverlayLayer(focusOverlayMotion, DsFocusOverlayLayer.TOP_BAR)
                                    .dsEdgeMaterial(
                                        base = containerColor,
                                        edge = DsEdge.Top,
                                        backdrop = overlayHeaderBackdrop,
                                        solidFraction = overlayHeaderSolidFraction,
                                        preferCanvasFadeInLight = overlayHeaderPreferCanvasFadeInLight,
                                    )
                                    .windowInsetsPadding(insets.only(WindowInsetsSides.Top))
                            ) {
                                CompositionLocalProvider(LocalDsTopBarEdgeMaterialProvided provides true) {
                                    header()
                                }
                            }
                        }.map { it.measure(looseConstraints) }
                    } else {
                        emptyList()
                    }
                    val headerHeightDp = (headerPlaceables.maxOfOrNull { it.height } ?: 0).toDp()

                    val footerPlaceables = if (footer != null) {
                        subcompose(DsPageFrameSlot.Footer) {
                            if (focusOverlayMotion == null) footer()
                            else Box(Modifier.dsFocusOverlayLayer(focusOverlayMotion, DsFocusOverlayLayer.BOTTOM_DOCK)) { footer() }
                        }.map { it.measure(looseConstraints) }
                    } else {
                        emptyList()
                    }

                    val footerHeightDp = (footerPlaceables.maxOfOrNull { it.height } ?: 0).toDp()

                    val contentPlaceables = subcompose(DsPageFrameSlot.Content) {
                        CompositionLocalProvider(
                            LocalPageHeaderHeight provides headerHeightDp,
                            LocalPageFooterHeight provides footerHeightDp,
                        ) {
                            Box(Modifier.fillMaxSize().dsFocusOverlayLayer(focusOverlayMotion.takeIf { focusOverlayBodyEnabled }, DsFocusOverlayLayer.BODY).dsMaterialSource(visible = true)) {
                                DsClearMaterialBackdrop {
                                    content()
                                }
                            }
                        }
                    }.map { it.measure(constraints) }

                    layout(layoutWidth, layoutHeight) {
                        contentPlaceables.forEach { it.placeRelative(0, 0) }
                        headerPlaceables.forEach { it.placeRelative((layoutWidth - it.width) / 2, 0) }
                        footerPlaceables.forEach {
                            it.placeRelative((layoutWidth - it.width) / 2, layoutHeight - it.height)
                        }
                    }
                }
            }
        } else {
            DsMaterialHost(sourceFill = containerColor, useDeepChromaBackground = deepChroma) {
                val columnInsets = if (header != null) {
                    insets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
                } else {
                    insets
                }
                Column(Modifier.fillMaxSize().windowInsetsPadding(columnInsets)) {
                    if (header != null) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .dsFocusOverlayLayer(focusOverlayMotion, DsFocusOverlayLayer.TOP_BAR)
                                .dsTopEdgeMaterial(base = containerColor, backdrop = deepChroma)
                                .windowInsetsPadding(insets.only(WindowInsetsSides.Top))
                        ) {
                            CompositionLocalProvider(LocalDsTopBarEdgeMaterialProvided provides true) {
                                header()
                            }
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth().dsFocusOverlayLayer(focusOverlayMotion.takeIf { focusOverlayBodyEnabled }, DsFocusOverlayLayer.BODY).dsMaterialSource(visible = true)) {
                        DsClearMaterialBackdrop {
                            content()
                        }
                    }
                    DsClearMaterialBackdrop {
                        if (focusOverlayMotion == null) footer?.invoke()
                        else if (footer != null) Box(Modifier.dsFocusOverlayLayer(focusOverlayMotion, DsFocusOverlayLayer.BOTTOM_DOCK)) { footer() }
                    }
                }
            }
        }
    }
}

/**
 * One data tile; caller supplies formatted, localized value and provenance.
 * Uses [dsGroupedCardColor] by default so tiles step automatically via [com.agclio.theme.LocalSurfaceLevel],
 * and [DsSquircleShape] (`radii.lg`) for continuous mid-card corners. Set [valueFirst] = true for
 * FlClash-style number-first KPI grids (large bold numeral over muted label).
 */
@Composable
fun DsMetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    containerColor: Color = dsGroupedCardColor(),
    tone: DsStatusTone = DsStatusTone.NEUTRAL,
    valueStyle: TextStyle = MaterialTheme.typography.titleLarge,
    rollingValue: Boolean = false,
    valueFirst: Boolean = false,
) {
    val readableOnSurface = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurface)
    val readableMuted = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurfaceVariant)
    val valueColor = if (tone == DsStatusTone.NEUTRAL) {
        readableOnSurface
    } else {
        dsReadableForeground(containerColor, dsStatusContentColor(tone), 3f)
    }
    val resolvedValueStyle = valueStyle.copy(
        fontFeatureSettings = "tnum",
        fontWeight = if (valueFirst) FontWeight.Bold else FontWeight.SemiBold,
    )
    Surface(
        modifier = modifier,
        color = containerColor,
        contentColor = readableOnSurface,
        shape = DsSquircleShape(AgclioDesign.radii.lg),
        border = null,
        tonalElevation = AgclioDesign.elevation.flat,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        ) {
            val renderLabel: @Composable () -> Unit = {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = readableMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val renderValue: @Composable () -> Unit = {
                if (rollingValue) {
                    DsRollingText(
                        text = value,
                        style = resolvedValueStyle,
                        color = valueColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        text = value,
                        style = resolvedValueStyle,
                        color = valueColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (valueFirst) {
                renderValue()
                renderLabel()
            } else {
                renderLabel()
                renderValue()
            }
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = readableMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Null/invalid fraction is unknown, never a fabricated zero. Tone comes from provider policy. */
@Composable
fun DsMetricBar(
    label: String,
    value: String,
    fraction: Float?,
    modifier: Modifier = Modifier,
    tone: DsStatusTone = DsStatusTone.NEUTRAL
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            Text(
                text = label,
                modifier = Modifier.weight(1f),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = AgclioDesign.typography.rowSubtitle.copy(fontFeatureSettings = "tnum"),
                color = if (tone == DsStatusTone.NEUTRAL) MaterialTheme.colorScheme.onSurface else dsStatusContentColor(tone),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (fraction != null && fraction.isFinite() && fraction in 0f..1f) DsProgress(fraction, tone = tone)
    }
}

private enum class DsPageFrameSlot { Header, Footer, Content }

/**
 * 全应用统一的二级子页面骨架（对标 FlClash 统一 Scaffold 架构，兼顾未来多主题扩展）：
 * 自动统一画布背景色、安全区内边距、滚动态叠层顶栏（[DsTopBar] + `scrolled` 自动联动）、
 * 以及 [LocalDsScrollToTop] 回顶挂钩，供设置、工作区、IDE 等所有非聊天模块共享。
 */
@Composable
fun DsSubPageScaffold(
    title: String,
    onBack: () -> Unit,
    navigationIcon: ImageVector = DsRoundedIcons.Back,
    navigationDescription: String = "",
    fullScreenDialog: Boolean = true,
    scrollContent: Boolean = true,
    containerColor: Color = dsGroupedCanvasColor(),
    titleLeading: (@Composable () -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val body: @Composable () -> Unit = {
        val scrollState = rememberScrollState()
        val scrolled by remember { derivedStateOf { scrollState.value > 0 } }
        DsPageFrame(
            containerColor = containerColor,
            insets = WindowInsets.safeDrawing,
            overlayHeader = true,
            footer = footer,
            header = {
                DsTopBar(
                    title = title,
                    navigationIcon = navigationIcon,
                    navigationDescription = navigationDescription,
                    onNavigateBack = onBack,
                    scrolled = scrolled,
                    titleLeading = titleLeading,
                    containerColor = containerColor,
                    actions = { actions?.invoke(this) }
                )
            }
        ) {
            DsSpacedColumn(
                Modifier
                    .fillMaxWidth()
                    .then(if (scrollContent) Modifier.bouncyVerticalScroll(scrollState) else Modifier.fillMaxSize())
                    .padding(
                        start = AgclioDesign.spacing.screenHorizontal,
                        top = LocalPageHeaderHeight.current + AgclioDesign.spacing.md,
                        end = AgclioDesign.spacing.screenHorizontal,
                        bottom = AgclioDesign.spacing.xxl
                    ),
                verticalSpacing = AgclioDesign.spacing.md
            ) {
                val reducedMotion = AgclioDesign.reducedMotion
                val scrollToTop: suspend () -> Unit = remember(scrollState, reducedMotion) {
                    {
                        if (scrollState.value > 0) {
                            if (reducedMotion) scrollState.scrollTo(0) else scrollState.animateScrollTo(0)
                        }
                    }
                }
                CompositionLocalProvider(LocalDsScrollToTop provides scrollToTop) {
                    content()
                }
            }
        }
    }
    if (fullScreenDialog) {
        DsFullScreenDialog(
            onDismissRequest = onBack,
            systemBarSurfaceColor = containerColor,
            content = body
        )
    } else {
        body()
    }
}
