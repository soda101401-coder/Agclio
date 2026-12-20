package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow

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
    content: @Composable BoxScope.() -> Unit
) {
    Surface(modifier.fillMaxSize(), color = containerColor, contentColor = contentColor) {
        if (overlayHeader) {
            DsMaterialHost(sourceFill = containerColor) {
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
                                    .dsTopEdgeMaterial(base = containerColor, backdrop = true)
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
                            footer()
                        }.map { it.measure(looseConstraints) }
                    } else {
                        subcompose(DsPageFrameSlot.BottomScrim) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .dsEdgeMaterial(
                                        base = containerColor,
                                        edge = DsEdge.Bottom,
                                        backdrop = false,
                                        solidFraction = 0.35f
                                    )
                                    .windowInsetsPadding(WindowInsets.navigationBars)
                                    .height(16.dp)
                            )
                        }.map { it.measure(looseConstraints) }
                    }

                    val footerHeightDp = (footerPlaceables.maxOfOrNull { it.height } ?: 0).toDp()

                    val contentPlaceables = subcompose(DsPageFrameSlot.Content) {
                        CompositionLocalProvider(
                            LocalPageHeaderHeight provides headerHeightDp,
                            LocalPageFooterHeight provides footerHeightDp,
                        ) {
                            Box(Modifier.fillMaxSize().dsMaterialSource(visible = true)) {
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
            Column(Modifier.fillMaxSize().windowInsetsPadding(insets)) {
                header?.invoke()
                Box(Modifier.weight(1f).fillMaxWidth(), content = content)
                footer?.invoke()
            }
        }
    }
}

/** One data tile; caller supplies formatted, localized value and provenance. */
@Composable
fun DsMetricTile(label: String, value: String, modifier: Modifier = Modifier, detail: String? = null) {
    Surface(modifier = modifier, color = dsGroupedCanvasColor(),
        shape = RoundedCornerShape(AgclioDesign.radii.md)) {
        Column(Modifier.padding(AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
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

private enum class DsPageFrameSlot { Header, Footer, BottomScrim, Content }
