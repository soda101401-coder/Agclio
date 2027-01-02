package com.agclio.ui.chat

import com.agclio.theme.DsPopupTriggerState
import com.agclio.domain.model.ModelFamily
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.BrandLogo
import com.agclio.ui.components.BrandLogoSizes
import com.agclio.ui.components.BrandLogoTone
import com.agclio.ui.components.BrandMarks
import com.agclio.ui.designsystem.DsButtonAnchoredPopup
import com.agclio.ui.designsystem.DsCompactPopoverMotion
import com.agclio.ui.designsystem.DsFloatingPopover
import com.agclio.ui.designsystem.DsGestureMenuActionItem
import com.agclio.ui.designsystem.DsAnimatedSelectionCheck
import com.agclio.ui.designsystem.dsGestureMenuHighlight
import com.agclio.ui.designsystem.DsRoundedIcons
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect

internal data class QuickModelEntry(
    val id: String,
    val name: String,
    val family: ModelFamily = ModelFamily.OTHER,
    val isMore: Boolean = false
)

internal sealed interface QuickModelRelease {
    data object KeepOpen : QuickModelRelease
    data class Close(val picked: QuickModelEntry?) : QuickModelRelease
}

/** The finger belongs to the activity, while menu rows belong to a Popup window.
 * Keep their hit test in screen coordinates and resolve the release synchronously.
 */
internal class QuickModelDragState {
    private val rows = mutableMapOf<String, Pair<QuickModelEntry, () -> Rect?>>()
    var finger: Offset? = null
        private set
    var pointerHeld by mutableStateOf(false)
        private set
    var sliding by mutableStateOf(false)
        private set
    private var viewport: (() -> Rect?)? = null
    var hovered by mutableStateOf<QuickModelEntry?>(null)
        private set
    var pendingClose by mutableStateOf<QuickModelRelease.Close?>(null)
        private set

    fun registerViewport(screenBounds: () -> Rect?) {
        viewport = screenBounds
        if (sliding) refreshHover()
    }

    fun viewportBounds(): Rect? = viewport?.invoke()

    fun refreshHover() { hovered = pick() }

    fun register(entry: QuickModelEntry, screenBounds: () -> Rect?) {
        rows[entry.id] = entry to screenBounds
        if (sliding) hovered = pick()
    }

    fun begin() {
        clear()
        pointerHeld = true
    }

    fun move(position: Offset) {
        sliding = true
        finger = position
        hovered = pick()
    }

    fun pick(): QuickModelEntry? {
        val point = finger ?: return null
        if (viewport != null && viewportBounds()?.contains(point) != true) return null
        return rows.values.firstOrNull { (_, screenBounds) ->
            screenBounds()?.contains(point) == true
        }?.first
    }

    fun release(committed: Boolean): QuickModelRelease {
        pointerHeld = false
        return if (committed && !sliding) QuickModelRelease.KeepOpen
        else QuickModelRelease.Close(if (committed) pick() else null)
    }

    fun deferClose(release: QuickModelRelease.Close) {
        pendingClose = release
    }

    fun clear() {
        pendingClose = null
        pointerHeld = false
        sliding = false
        rows.clear()
        viewport = null
        finger = null
        hovered = null
    }
}

/**
 * Long press opens the model picker; slide-select or release and browse normally.
 * Strictly follows [DsFloatingPopover] + [DsButtonAnchoredPopup] card standards.
 */
@Composable
internal fun ComposerQuickModelPopover(
    entries: List<QuickModelEntry>,
    currentModelId: String,
    composerWidth: Dp,
    anchor: IntRect,
    trigger: DsPopupTriggerState,
    drag: QuickModelDragState,
    onSelect: (QuickModelEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    var requestedClose by remember { mutableStateOf(false) }
    val sliderRelease = drag.pendingClose
    val closing = requestedClose || sliderRelease != null
    var pendingSelection by remember { mutableStateOf<QuickModelEntry?>(null) }
    BackHandler(enabled = !closing && !drag.pointerHeld) { requestedClose = true }
    val haptic = LocalHapticFeedback.current
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val rowHeight = AgclioDesign.sizes.touchTarget * maxOf(1f, density.fontScale / 1.4f)
    val scroll = rememberScrollState()
    val resolvedHover = drag.hovered.takeIf { drag.sliding }
    val targetHighlightId = if (drag.sliding) resolvedHover?.id else currentModelId
    val highlightIndex = remember(entries, targetHighlightId) {
        entries.indexOfFirst { it.id == targetHighlightId }
    }
    LaunchedEffect(resolvedHover?.id) {
        if (resolvedHover != null) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }
    GestureMenuAutoScroll(
        active = drag.sliding && !closing,
        scroll = scroll,
        finger = { drag.finger },
        viewport = drag::viewportBounds,
        onScrolled = drag::refreshHover
    )

    val deliverQuickClose: () -> Unit = {
        val picked = if (sliderRelease != null) sliderRelease.picked else pendingSelection
        pendingSelection = null
        if (picked != null) onSelect(picked) else onDismiss()
    }
    DsButtonAnchoredPopup(
        anchor = anchor,
        focusable = !drag.pointerHeld && sliderRelease == null,
        popupTrigger = trigger,
        carryState = trigger.dragSelection,
        slideScrollState = scroll,
        fluidExpanded = !closing,
        onFluidClosed = deliverQuickClose,
        fluidRadius = AgclioDesign.radii.composer,
        onDismissRequest = { if (!drag.pointerHeld && !closing) requestedClose = true }
    ) {
        DsCompactPopoverMotion(
            closing = closing,
            trigger = trigger,
            onClosed = deliverQuickClose,
            contentAlignment = Alignment.Center
        ) {
            DsFloatingPopover(
                modifier = Modifier.width(composerWidth),
                contentPadding = PaddingValues(AgclioDesign.spacing.sm),
                cornerRadius = AgclioDesign.radii.composer,
                backdrop = false,
                opaque = true
            ) {
                Box(
                    Modifier.fillMaxWidth().onGloballyPositioned { coordinates ->
                        drag.registerViewport { coordinates.gestureScreenBounds() }
                    }
                ) {
                    Column(
                        Modifier.fillMaxWidth()
                            .verticalScroll(scroll, enabled = !drag.sliding)
                            .dsGestureMenuHighlight(highlightIndex, rowHeight)
                    ) {
                        entries.forEach { entry ->
                            key(entry.id) {
                                val isCurrent = !entry.isMore && entry.id == currentModelId
                                Box(
                                    Modifier.fillMaxWidth().height(rowHeight)
                                        .onGloballyPositioned { coordinates ->
                                            drag.register(entry) { coordinates.gestureScreenBounds() }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    DsGestureMenuActionItem(
                                        title = entry.name.ifBlank { entry.id },
                                        highlighted = entry.id == resolvedHover?.id,
                                        current = isCurrent,
                                        leadingIcon = {
                                            val mark = remember(entry.id, entry.name, entry.family) {
                                                if (entry.isMore) null else BrandMarks.forModel(entry.id, entry.name, entry.family)
                                            }
                                            if (mark != null) {
                                                BrandLogo(
                                                    spec = mark,
                                                    size = BrandLogoSizes.Menu,
                                                    tone = BrandLogoTone.BrandColor
                                                )
                                            } else {
                                                Icon(
                                                    imageVector = if (entry.isMore) DsRoundedIcons.MoreHorizontal else DsRoundedIcons.Model,
                                                    contentDescription = null,
                                                    tint = colors.onSurfaceVariant,
                                                    modifier = Modifier.size(AgclioDesign.iconSizes.sm)
                                                )
                                            }
                                        },
                                        leadingIconSize = BrandLogoSizes.Menu,
                                        trailingIcon = {
                                            if (entry.isMore) {
                                                Icon(
                                                    imageVector = DsRoundedIcons.Right,
                                                    contentDescription = null,
                                                    tint = colors.onSurfaceVariant,
                                                    modifier = Modifier.size(AgclioDesign.iconSizes.xs)
                                                )
                                            } else {
                                                Box(Modifier.size(AgclioDesign.iconSizes.md), contentAlignment = Alignment.Center) {
                                                    DsAnimatedSelectionCheck(isCurrent)
                                                }
                                            }
                                        },
                                        onClick = {
                                            if (!closing) {
                                                pendingSelection = entry
                                                requestedClose = true
                                            }
                                        }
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
