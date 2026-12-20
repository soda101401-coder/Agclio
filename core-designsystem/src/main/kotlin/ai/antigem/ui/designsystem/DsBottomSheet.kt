package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val LocalDsSheetContainerColor = compositionLocalOf<Color?> { null }

/** Limit a sheet body after window insets and the handle, without stretching short content. */
@Composable
fun Modifier.dsSheetHeightCap(fraction: Float): Modifier {
    val windowHeight = LocalConfiguration.current.screenHeightDp.dp
    return layout { measurable, constraints ->
        val available = if (constraints.hasBoundedHeight) constraints.maxHeight else windowHeight.roundToPx()
        val cap = (available * fraction).toInt().coerceIn(constraints.minHeight, constraints.maxHeight)
        val child = measurable.measure(constraints.copy(maxHeight = cap))
        layout(child.width, child.height) { child.placeRelative(0, 0) }
    }
}

/** Theme-harmonized bottom sheet surface color with a subtle primary tonal tint. */
@Composable
fun dsSheetContainerColor(): Color {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val base = if (isDark) colors.surfaceContainer else dsGroupedCanvasColor()
    return lerp(base, colors.primary, if (isDark) 0.025f else 0.018f)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DsBottomSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    skipPartiallyExpanded: Boolean = true,
    sheetState: SheetState? = null,
    sheetMaxWidth: Dp = 640.dp,
    containerColor: Color = dsSheetContainerColor(),
    contentColor: Color = contentColorFor(containerColor),
    shape: Shape = RoundedCornerShape(topStart = AgclioDesign.radii.sheet, topEnd = AgclioDesign.radii.sheet),
    contentWindowInsets: (@Composable () -> WindowInsets)? = null,
    imePadding: Boolean = true,
    dismissible: Boolean = true,
    animateContentSize: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val currentDismissible by rememberUpdatedState(dismissible)
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val resolvedSheetState = sheetState ?: rememberModalBottomSheetState(
        skipPartiallyExpanded = skipPartiallyExpanded,
        confirmValueChange = { value -> currentDismissible || value != SheetValue.Hidden }
    )
    if (!dismissible) {
        LaunchedEffect(resolvedSheetState) {
            snapshotFlow { resolvedSheetState.currentValue }.collect { value ->
                if (value == SheetValue.Hidden) {
                    runCatching { resolvedSheetState.show() }
                }
            }
        }
    }
    var sheetHasFocus by remember { mutableStateOf(false) }
    val resolvedInsets: @Composable () -> WindowInsets = remember(contentWindowInsets, imePadding) {
        contentWindowInsets ?: {
            if (imePadding) {
                val departureBottomPx = rememberDsKeyboardDepartureBottomPx(
                    hasFocus = sheetHasFocus,
                    enabled = !AgclioDesign.reducedMotion,
                )
                val imeInsets = if (departureBottomPx != null) {
                    WindowInsets(bottom = departureBottomPx)
                } else {
                    WindowInsets.ime
                }
                BottomSheetDefaults.windowInsets.union(imeInsets)
            } else {
                BottomSheetDefaults.windowInsets
            }
        }
    }
    val isDark = isAppInDarkTheme()
    val lightNavBars = containerColor.luminance() > 0.179f
    val scrimColor = Color.Black.copy(
        alpha = if (isDark) AppMotion.Sheet.SCRIM_MAX_ALPHA_DARK else AppMotion.Sheet.SCRIM_MAX_ALPHA_LIGHT
    )
    val sheetProperties = remember(dismissible, isDark, lightNavBars) {
        ModalBottomSheetProperties(
            shouldDismissOnBackPress = dismissible,
            isAppearanceLightStatusBars = !isDark,
            isAppearanceLightNavigationBars = lightNavBars
        )
    }
    val dragHandleColor = lerp(
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.44f),
        MaterialTheme.colorScheme.primary,
        if (isDark) 0.42f else 0.30f
    )
    val dragHandleSlot: (@Composable () -> Unit)? = remember(dismissible, dragHandleColor) {
        if (dismissible) {
            { BottomSheetDefaults.DragHandle(color = dragHandleColor) }
        } else null
    }
    ModalBottomSheet(
        onDismissRequest = { if (currentDismissible) currentOnDismiss() },
        modifier = modifier.onFocusChanged { sheetHasFocus = it.hasFocus },
        sheetState = resolvedSheetState,
        sheetMaxWidth = sheetMaxWidth,
        sheetGesturesEnabled = dismissible,
        shape = shape,
        containerColor = containerColor,
        contentColor = contentColor,
        scrimColor = scrimColor,
        dragHandle = dragHandleSlot,
        contentWindowInsets = resolvedInsets,
        tonalElevation = AgclioDesign.elevation.flat,
        properties = sheetProperties,
        content = {
            // Block cross-window backdrop inheritance from the parent Activity window.
            DsClearMaterialBackdrop {
                // Material owns the edge-to-edge sheet window, cutout insets, and drag/IME behaviour.
                ai.antigem.theme.ApplyDialogSystemBarContrast(containerColor)
                val sheetSnackbarState = remember { SnackbarHostState() }
                val hostToken = remember { Any() }
                DsToastCollector(state = sheetSnackbarState, hostToken = hostToken)
                // Disable BouncyOverscroll inside bottom sheets so inner verticalScroll/LazyColumn
                // never swallow downward drags before ModalBottomSheet's NestedScrollConnection.
                ai.antigem.theme.DsElevatedSurfaceTheme {
                    CompositionLocalProvider(
                        LocalOverscrollFactory provides null,
                        LocalDsSheetContainerColor provides containerColor,
                    ) {
                        if (animateContentSize) {
                            val reducedMotion = AgclioDesign.reducedMotion
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .animateContentSize(
                                        animationSpec = AppMotion.Springs.disclosureSize(reducedMotion),
                                        alignment = Alignment.TopCenter,
                                    ),
                                content = content,
                            )
                        } else {
                            content()
                        }
                    }
                }
                DsWindowNotificationOverlay(
                    state = sheetSnackbarState,
                    topOffsetDp = 64.dp,
                    useStatusBarsInset = true,
                    backdrop = true
                )
            }
        }
    )
}

/**
 * The sole vertical scroller for a plain sheet body. The handle, fixed header/footer and
 * insets stay outside its viewport. Never sample across windows or record the edge into itself.
 */
@Composable
fun DsSheetScrollColumn(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    val overflow by remember(scroll) {
        derivedStateOf { scroll.viewportSize > 0 && scroll.maxValue > 0 }
    }
    val base = LocalDsSheetContainerColor.current ?: dsGroupedCanvasColor()
    // Record the sheet surface for edge blur without painting another fill over the live body.
    DsMaterialHost(sourceFill = base) {
        Box(modifier.fillMaxWidth()) {
            val source = Modifier.dsMaterialSource()
            DsClearMaterialBackdrop {
                Column(
                    modifier = source.fillMaxWidth()
                        .verticalScroll(scroll, enabled = overflow)
                        .padding(contentPadding),
                    verticalArrangement = verticalArrangement,
                    content = content,
                )
            }
            // Match, never measure, the body. Only paint where content continues offscreen.
            if (overflow) {
                Box(Modifier.matchParentSize()) {
                    for (edge in DsEdge.entries) {
                        val top = edge == DsEdge.Top
                        Box(
                            Modifier.align(if (top) Alignment.TopCenter else Alignment.BottomCenter)
                                .fillMaxWidth()
                                .fillMaxHeight(0.25f)
                                .wrapContentHeight(if (top) Alignment.Top else Alignment.Bottom)
                                .height(AgclioDesign.spacing.lg)
                                .graphicsLayer {
                                    val remaining = if (top) scroll.value else scroll.maxValue - scroll.value
                                    alpha = (remaining / size.height.coerceAtLeast(1f)).coerceIn(0f, 1f)
                                }
                                .dsEdgeMaterial(base = base, edge = edge)
                        )
                    }
                }
            }
        }
    }
}

/** Unified header for [DsBottomSheet]: optional leading mark, title, single-line subtitle, and trailing actions. */
@Composable
fun DsSheetHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        if (leading != null) {
            leading()
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                modifier = Modifier.semantics { heading() },
                style = AgclioDesign.typography.pageTitle.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (actions != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                content = actions
            )
        }
    }
}
