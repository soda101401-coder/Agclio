package com.agclio.ui.designsystem

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.isAppInDarkTheme
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal val LocalDsSheetContainerColor = compositionLocalOf<Color?> { null }
internal val LocalDsSheetDismiss = compositionLocalOf<(() -> Unit)?> { null }

/** Limit a sheet body relative to the screen height, without double-shrinking at medium detent. */
@Composable
fun Modifier.dsSheetHeightCap(fraction: Float): Modifier {
    val windowHeight = LocalConfiguration.current.screenHeightDp.dp
    return layout { measurable, constraints ->
        val fullCap = (windowHeight.roundToPx() * fraction).roundToInt()
        val cap = fullCap.coerceIn(constraints.minHeight, constraints.maxHeight)
        val child = measurable.measure(constraints.copy(maxHeight = cap))
        layout(child.width, child.height) { child.placeRelative(0, 0) }
    }
}

/** Neutral grouped bottom sheet surface color matching page/canvas hierarchy. */
@Composable
fun dsSheetContainerColor(): Color {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    return if (isDark) colors.surfaceContainer else dsGroupedCanvasColor()
}

/** A title opts into fixed page navigation. The body owns its scrolling and the optional footer stays outside it. */
@Suppress("UNUSED_PARAMETER")
@Composable
fun DsBottomSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    skipPartiallyExpanded: Boolean = true,
    sheetMaxWidth: Dp = 640.dp,
    containerColor: Color = dsSheetContainerColor(),
    contentColor: Color = contentColorFor(containerColor),
    shape: Shape = DsSquircleShape(topStart = AgclioDesign.radii.sheet, topEnd = AgclioDesign.radii.sheet, bottomEnd = 0.dp, bottomStart = 0.dp),
    contentWindowInsets: (@Composable () -> WindowInsets)? = null,
    imePadding: Boolean = true,
    dismissible: Boolean = true,
    animateContentSize: Boolean = false,
    title: String? = null,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    headerActions: (@Composable RowScope.() -> Unit)? = null,
    onConfirm: (() -> Unit)? = null,
    confirmEnabled: Boolean = true,
    confirmContentDescription: String? = null,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    DsSnapBottomSheet(
        onDismiss = onDismiss,
        modifier = modifier,
        sheetMaxWidth = sheetMaxWidth,
        containerColor = containerColor,
        contentColor = contentColor,
        imePadding = imePadding,
        dismissible = dismissible,
        animateContentSize = animateContentSize,
    ) { dismissSheet ->
        if (title != null) {
            DsSheetHeader(
                title = title,
                subtitle = subtitle,
                modifier = Modifier.padding(
                    start = AgclioDesign.spacing.screenHorizontal,
                    end = AgclioDesign.spacing.screenHorizontal,
                    bottom = AgclioDesign.spacing.md,
                ),
                leading = leading,
                actions = headerActions,
                showDefaultClose = dismissible,
                onConfirm = onConfirm,
                confirmEnabled = confirmEnabled,
                confirmContentDescription = confirmContentDescription,
            )
        }
        if (footer == null) {
            content()
        } else {
            Column(if (imePadding) Modifier.imePadding() else Modifier) {
                Column(Modifier.fillMaxWidth().weight(1f, fill = false), content = content)
                footer()
            }
        }
    }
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
    // The edge fades are painted gradients. The body cannot sample a local backdrop,
    // so do not record its draw commands into an unused offscreen layer.
    Box(modifier.fillMaxWidth()) {
        DsClearMaterialBackdrop {
            Column(
                modifier = Modifier.fillMaxWidth()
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

/** Compact visual strip only; the whole snap-sheet surface owns the vertical drag and dismissal. */
@Composable
internal fun DsSheetDragHandle(color: Color) {
    val sizes = AgclioDesign.sizes
    val description = stringResource(R.string.ds_sheet_drag_handle_description)
    Box(
        modifier = Modifier.fillMaxWidth()
            .height(sizes.sheetDragHandleStripHeight)
            .semantics { contentDescription = description }
            .padding(top = sizes.sheetDragHandleTopInset, bottom = sizes.sheetDragHandleBottomInset),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.width(sizes.sheetDragHandleWidth)
                .height(sizes.sheetDragHandleHeight)
                .background(color, CircleShape)
        )
    }
}

/**
 * Unified header for [DsBottomSheet]: leading close/back button, centered title, optional short
 * subtitle, and trailing actions (either custom [actions]—e.g. a grouped [DsTopBarCapsuleSurface]—
 * or a symmetric circular confirm `✓` button when [onConfirm] is provided).
 */
@Composable
fun DsSheetHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    showDefaultClose: Boolean = true,
    onConfirm: (() -> Unit)? = null,
    confirmEnabled: Boolean = true,
    confirmContentDescription: String? = null,
    actions: (@Composable RowScope.() -> Unit)? = null
) {
    val sheetDismiss = LocalDsSheetDismiss.current
    val resolvedLeading: (@Composable () -> Unit)? = leading ?: if (showDefaultClose && sheetDismiss != null) {
        { DsTopBarIconButton(DsRoundedIcons.Close, stringResource(R.string.accounts_ui_close), sheetDismiss) }
    } else {
        null
    }
    val resolvedConfirmLabel = confirmContentDescription ?: stringResource(R.string.agclio_native_chat_confirm)
    DsCenteredBarLayout(
        modifier = modifier.fillMaxWidth(),
        minRowHeight = AgclioDesign.sizes.sheetHeaderMinHeight,
    ) {
        Box(Modifier.layoutId("nav")) { resolvedLeading?.invoke() }
        Column(
            modifier = Modifier.layoutId("center").padding(vertical = AgclioDesign.spacing.xxs),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
        ) {
            Text(
                text = title,
                modifier = Modifier.semantics { heading() },
                textAlign = TextAlign.Center,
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
        Row(
            modifier = Modifier.layoutId("actions"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        ) {
            when {
                actions != null -> actions()
                onConfirm != null -> DsTopBarIconButton(
                    icon = DsRoundedIcons.Check,
                    contentDescription = resolvedConfirmLabel,
                    onClick = onConfirm,
                    enabled = confirmEnabled,
                )
            }
        }
    }
}
