package com.agclio.ui.designsystem

import com.agclio.theme.LocalDarkWorkspaceUi
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.kyant.backdrop.Backdrop
import kotlin.math.roundToInt

/**
 * Same-window overlay entry hosted at the activity root so fluid popups share the exact same
 * Android Window, Choreographer VSync, and LayerBackdrop as their anchor trigger.
 */
internal class DsFluidPopupOverlayEntry(val id: Any) {
    var positionProvider by mutableStateOf<PopupPositionProvider>(DefaultOverlayPositionProvider)
    var anchorBounds by mutableStateOf(IntRect.Zero)
    var verticalMeasureHeadroom by mutableStateOf(0)
    var focusable by mutableStateOf(true)
    var dismissOnOutsideTap by mutableStateOf(true)
    var onDismissRequest by mutableStateOf<() -> Unit>({})
    var onOutsideTap by mutableStateOf<((IntOffset) -> Boolean)?>(null)
    var backdrop by mutableStateOf<Backdrop?>(null)
    var darkWorkspaceUi by mutableStateOf(false)
    var content by mutableStateOf<@Composable () -> Unit>({})

    fun dispatchOutsideTap(point: IntOffset) {
        if (dismissOnOutsideTap && onOutsideTap?.invoke(point) != true) onDismissRequest()
    }
}

private object DefaultOverlayPositionProvider : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset = IntOffset.Zero
}

class DsFluidPopupOverlayController internal constructor(internal val ownerRootView: View) {
    internal val entries = mutableStateListOf<DsFluidPopupOverlayEntry>()

    internal fun attach(entry: DsFluidPopupOverlayEntry) {
        if (entries.none { it.id == entry.id }) {
            entries.add(entry)
        }
    }

    internal fun detach(entry: DsFluidPopupOverlayEntry) {
        entries.removeAll { it.id == entry.id }
    }
}

internal val LocalFluidPopupOverlayHost = compositionLocalOf<DsFluidPopupOverlayController?> { null }
internal val LocalFluidOverlayBackdrop = compositionLocalOf<Backdrop?> { null }

/** Extra drawing-only source bands may exceed the window, but must never shrink the menu body. */
internal fun popupOverlayMeasureConstraints(constraints: Constraints, verticalMeasureHeadroom: Int): Constraints =
    constraints.copy(
        minWidth = 0,
        minHeight = 0,
        maxHeight = if (constraints.hasBoundedHeight)
            constraints.maxHeight + verticalMeasureHeadroom.coerceAtLeast(0)
        else constraints.maxHeight,
    )

/**
 * Activity-root same-window overlay host for fluid popups.
 * Renders mounted popups above all screens inside the same Window so anchor handoff,
 * frosted backdrop sampling, shadow, and card content commit atomically on the same frame.
 */
@Composable
fun DsFluidPopupOverlayHost(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val rootView = LocalView.current.rootView
    val controller = remember(rootView) { DsFluidPopupOverlayController(rootView) }
    var hostOrigin by remember { mutableStateOf(IntOffset.Zero) }

    CompositionLocalProvider(LocalFluidPopupOverlayHost provides controller) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .onGloballyPositioned { coords ->
                    val pos = coords.positionInWindow()
                    if (pos.x.isFinite() && pos.y.isFinite()) {
                        hostOrigin = IntOffset(pos.x.roundToInt(), pos.y.roundToInt())
                    }
                },
        ) {
            content()
            controller.entries.forEach { entry ->
                key(entry.id) {
                    BackHandler(enabled = entry.focusable) {
                        entry.onDismissRequest()
                    }
                    Box(Modifier.fillMaxSize()) {
                        if (entry.dismissOnOutsideTap) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .pointerInput(entry.id) {
                                        awaitEachGesture {
                                            val down = awaitFirstDown(requireUnconsumed = false)
                                            down.consume()
                                            val screenPoint = IntOffset(
                                                hostOrigin.x + down.position.x.roundToInt(),
                                                hostOrigin.y + down.position.y.roundToInt(),
                                            )
                                            entry.dispatchOutsideTap(screenPoint)
                                        }
                                    },
                            )
                        }
                        CompositionLocalProvider(
                            LocalFluidOverlayBackdrop provides entry.backdrop,
                            LocalDarkWorkspaceUi provides entry.darkWorkspaceUi,
                        ) {
                            Layout(content = entry.content) { measurables, constraints ->
                                val loose = popupOverlayMeasureConstraints(constraints, entry.verticalMeasureHeadroom)
                                val placeables = measurables.map { it.measure(loose) }
                                val width = placeables.maxOfOrNull { it.width } ?: 0
                                val height = placeables.maxOfOrNull { it.height } ?: 0
                                val hostSize = IntSize(constraints.maxWidth, constraints.maxHeight)
                                val windowPos = entry.positionProvider.calculatePosition(
                                    anchorBounds = entry.anchorBounds,
                                    windowSize = hostSize,
                                    layoutDirection = layoutDirection,
                                    popupContentSize = IntSize(width, height),
                                )
                                val localX = windowPos.x - hostOrigin.x
                                val localY = windowPos.y - hostOrigin.y
                                layout(constraints.maxWidth, constraints.maxHeight) {
                                    placeables.forEach { it.place(localX, localY) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Mounts a fluid popup in the same-window [DsFluidPopupOverlayHost] when available in the current
 * window, or gracefully falls back to a Compose [Popup] (e.g. inside Dialogs or standalone previews).
 */
@Composable
internal fun DsFluidPopupHost(
    positionProvider: PopupPositionProvider,
    anchorBounds: IntRect,
    focusable: Boolean,
    onDismissRequest: () -> Unit,
    onOutsideTap: ((IntOffset) -> Boolean)? = null,
    dismissOnOutsideTap: Boolean = focusable,
    verticalMeasureHeadroom: Int = 0,
    content: @Composable (sameWindow: Boolean) -> Unit,
) {
    val currentRootView = LocalView.current.rootView
    val overlayHost = LocalFluidPopupOverlayHost.current?.takeIf { it.ownerRootView === currentRootView }
    if (overlayHost != null) {
        val overlayBackdrop = dsOverlayCardBackdrop()
        val darkWorkspaceUi = LocalDarkWorkspaceUi.current
        val entry = remember { DsFluidPopupOverlayEntry(Any()) }
        SideEffect {
            entry.positionProvider = positionProvider
            entry.anchorBounds = anchorBounds
            entry.verticalMeasureHeadroom = verticalMeasureHeadroom
            entry.focusable = focusable
            entry.dismissOnOutsideTap = dismissOnOutsideTap
            entry.onDismissRequest = onDismissRequest
            entry.onOutsideTap = onOutsideTap
            entry.backdrop = overlayBackdrop
            entry.darkWorkspaceUi = darkWorkspaceUi
            entry.content = { content(true) }
            overlayHost.attach(entry)
        }
        DisposableEffect(overlayHost, entry) {
            overlayHost.attach(entry)
            onDispose { overlayHost.detach(entry) }
        }
    } else {
        Popup(
            popupPositionProvider = positionProvider,
            onDismissRequest = onDismissRequest,
            properties = PopupProperties(focusable = focusable, clippingEnabled = false),
        ) {
            DsClearMaterialBackdrop {
                content(false)
            }
        }
    }
}
