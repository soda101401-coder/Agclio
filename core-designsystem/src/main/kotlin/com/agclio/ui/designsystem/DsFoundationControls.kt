package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.LocalReducedMotion
import com.agclio.theme.ThemeManager
import com.agclio.theme.DsElevatedSurfaceTheme
import com.agclio.theme.DsSurfaceLevel
import com.agclio.theme.LocalSurfaceLevel
import com.agclio.theme.isAppInDarkTheme
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

/** M07 native-window bridge: preserve Android window focus, IME, dim and dismissal lifecycle. */
@Composable
fun ApplyModalWindowMotion(enabled: Boolean = true) {
    val view = androidx.compose.ui.platform.LocalView.current
    val window = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
    val reduced = AgclioDesign.reducedMotion
    SideEffect(window, reduced, enabled) {
        window?.setWindowAnimations(
            if (reduced || !enabled) 0 else com.agclio.core.designsystem.R.style.DsModalWindowMotion
        )
    }
}

/** Native modal window with the shared M07 animation; content keeps its own geometry. */
@Composable
fun DsModalDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    useModalWindowMotion: Boolean = true,
    content: @Composable () -> Unit
) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        val view = androidx.compose.ui.platform.LocalView.current
        val window = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
        // This is native window configuration, not part of the content's draw/update loop.
        // A fresh ColorDrawable on every recomposition invalidates the whole DecorView.
        SideEffect(window) {
            window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        }
        DsClearMaterialBackdrop {
            ApplyModalWindowMotion(enabled = useModalWindowMotion)
            val modalSnackbarState = remember { SnackbarHostState() }
            val hostToken = remember { Any() }
            DsToastCollector(state = modalSnackbarState, hostToken = hostToken)
            Box {
                content()
                DsWindowNotificationOverlay(
                    state = modalSnackbarState,
                    useStatusBarsInset = !properties.decorFitsSystemWindows,
                    backdrop = true
                )
            }
        }
    }
}

/** Edge-to-edge full-screen modal window: owns decorFitsSystemWindows=false and transparent system-bar contrast. */
@Composable
fun DsFullScreenDialog(
    onDismissRequest: () -> Unit,
    systemBarSurfaceColor: Color = MaterialTheme.colorScheme.background,
    dismissOnBackPress: Boolean = true,
    focusOverlayMotion: DsFocusOverlayState? = null,
    content: @Composable () -> Unit
) {
    DsModalDialog(
        onDismissRequest = { if (focusOverlayMotion == null) onDismissRequest() else focusOverlayMotion.dismissImmediately(onDismissRequest) },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        ),
        useModalWindowMotion = focusOverlayMotion == null,
    ) {
        com.agclio.theme.ApplyDialogSystemBars(systemBarSurfaceColor)
        if (focusOverlayMotion != null) {
            val view = androidx.compose.ui.platform.LocalView.current
            val window = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
            SideEffect(window) { window?.setDimAmount(0f) }
            LaunchedEffect(focusOverlayMotion) {
                withFrameNanos { }
                focusOverlayMotion.playEnter()
            }
        }
        DsPredictiveBackOverlay(
            enabled = dismissOnBackPress && focusOverlayMotion?.dismissalInFlight != true,
            preset = DsPredictiveBackPreset.BOTTOM_TUCK,
            onDismiss = { if (focusOverlayMotion == null) onDismissRequest() else focusOverlayMotion.dismissImmediately(onDismissRequest) }
        ) {
            content()
        }
    }
}

/** Reader/editor modal: shared window motion and sheet geometry, with caller-owned size and border treatment. */
@Composable
fun DsModalDialog(
    onDismissRequest: () -> Unit,
    modifier: Modifier,
    properties: DialogProperties = DialogProperties(),
    border: BorderStroke? = null,
    useModalWindowMotion: Boolean = true,
    animateContentSize: Boolean = false,
    content: @Composable () -> Unit
) {
    DsModalDialog(
        onDismissRequest = onDismissRequest,
        properties = properties,
        useModalWindowMotion = useModalWindowMotion
    ) {
        val resolvedModifier = if (animateContentSize) {
            modifier.animateContentSize(
                animationSpec = AppMotion.Springs.disclosureSize(AgclioDesign.reducedMotion),
                alignment = Alignment.TopCenter,
            )
        } else {
            modifier
        }
        val isDark = isAppInDarkTheme()
        val sheetShape = DsSquircleShape(AgclioDesign.radii.sheet)
        DsElevatedSurfaceTheme {
            val surfaceColor = dsGroupedCardColor()
            Surface(
                modifier = resolvedModifier
                    .dsSoftPopoverShadow(
                        elevation = if (isDark) 14.dp else 16.dp,
                        cornerRadius = AgclioDesign.radii.sheet,
                        isDark = isDark,
                        alphaScale = surfaceColor.alpha.coerceIn(0f, 1f),
                    )
                    .dsSurfaceInnerRim(
                        shape = sheetShape,
                        tier = DsSurfaceRimTier.TACTILE,
                        enabled = border == null && surfaceColor.alpha > 0.01f,
                    ).dsBorder(border, sheetShape),
                shape = sheetShape,
                color = surfaceColor,
                contentColor = androidx.compose.material3.contentColorFor(surfaceColor),
                tonalElevation = AgclioDesign.elevation.flat,
                shadowElevation = AgclioDesign.elevation.flat,
                border = null,
            ) {
                CompositionLocalProvider(LocalSurfaceLevel provides DsSurfaceLevel.Card) {
                    content()
                }
            }
        }
    }
}

/** Standard confirmation and compact form dialog. The caller owns business state and callbacks. */
@Composable
fun DsConfirmDialog(
    title: String,
    confirmLabel: String,
    dismissLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    message: String? = null,
    destructive: Boolean = false,
    confirmEnabled: Boolean = true,
    properties: DialogProperties = DialogProperties(),
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    DsConfirmDialogImpl(
        title = title,
        confirmLabel = confirmLabel,
        dismissLabel = dismissLabel,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        message = message,
        destructive = destructive,
        confirmEnabled = confirmEnabled,
        properties = properties,
        content = content,
    )
}


/** Native controls share semantic theme colors, accessibility and platform gesture behavior. */
@Composable
fun DsSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    DsLiquidSwitchImpl(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        enabled = enabled,
    )
}

@Composable
fun DsCheckbox(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val haptic = LocalHapticFeedback.current
    val interaction = if (onCheckedChange != null) Modifier.toggleable(
        value = checked,
        enabled = enabled,
        role = Role.Checkbox,
        onValueChange = { next ->
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onCheckedChange(next)
        }
    ) else Modifier
    Box(
        modifier
            .size(if (onCheckedChange != null) AgclioDesign.sizes.touchTarget else AgclioDesign.iconSizes.md)
            .clip(CircleShape)
            .then(interaction),
        contentAlignment = Alignment.Center
    ) {
        DsAnimatedSelectionCheck(checked, enabled)
    }
}

@Composable
fun DsRadioButton(
    selected: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val colors = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val reduced = AgclioDesign.reducedMotion
    val fill by animateColorAsState(
        targetValue = if (selected) dsHighContrastFill().copy(alpha = if (enabled) 1f else AgclioDesign.alpha.disabled)
        else colors.onSurface.copy(alpha = 0.04f),
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
        label = "ds_radio_fill"
    )
    val stroke by animateColorAsState(
        targetValue = if (selected) dsHighContrastFill().copy(alpha = if (enabled) 1f else AgclioDesign.alpha.disabled)
        else colors.outline.copy(alpha = if (enabled) 0.45f else AgclioDesign.alpha.disabled),
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
        label = "ds_radio_stroke"
    )
    val interaction = if (onClick != null) Modifier.selectable(
        selected = selected,
        enabled = enabled,
        role = Role.RadioButton,
        onClick = {
            if (!selected) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        }
    ) else Modifier
    Box(
        modifier = modifier
            .size(if (onClick != null) AgclioDesign.sizes.touchTarget else 20.dp)
            .clip(CircleShape)
            .then(interaction),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(fill)
                .border(1.5.dp, stroke, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            AnimatedVisibility(
                visible = selected,
                enter = AppMotion.Transitions.selectionEnter(reduced),
                exit = AppMotion.Transitions.selectionExit(reduced)
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Check,
                    contentDescription = null,
                    tint = colors.onPrimary.copy(alpha = if (enabled) 1f else AgclioDesign.alpha.disabled),
                    modifier = Modifier.size(12.dp)
                )
            }
        }
    }
}

@Composable
fun DsSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    accessibilityLabel: String? = null,
    trackBrush: Brush? = null,
    onValueChangeFinished: (() -> Unit)? = null
) {
    DsLiquidSliderImpl(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        valueRange = valueRange,
        steps = steps,
        enabled = enabled,
        accessibilityLabel = accessibilityLabel,
        trackBrush = trackBrush,
        onValueChangeFinished = onValueChangeFinished,
    )
}

/** Bare selection mark shared with menus; the host retains selection semantics. */
@Composable
fun DsSelectionCheck(enabled: Boolean = true) {
    Icon(DsRoundedIcons.Check, contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else AgclioDesign.alpha.disabled),
        modifier = Modifier.size(AgclioDesign.iconSizes.md))
}

/** Selection feedback uses the shared motion policy; the caller reserves the icon footprint. */
@Composable
fun DsAnimatedSelectionCheck(selected: Boolean, enabled: Boolean = true) {
    val reduced = AgclioDesign.reducedMotion
    AnimatedVisibility(
        visible = selected,
        enter = AppMotion.Transitions.selectionEnter(reduced),
        exit = AppMotion.Transitions.selectionExit(reduced)
    ) { DsSelectionCheck(enabled) }
}

/** Two established choice treatments; both share selection geometry and border policy. */
enum class DsChoiceSurfaceKind { QUESTION, PICKER }

@Composable
fun DsChoiceSurface(
    selected: Boolean,
    onClick: () -> Unit,
    kind: DsChoiceSurfaceKind,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val question = kind == DsChoiceSurfaceKind.QUESTION
    val dark = isAppInDarkTheme()
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val cardShape = DsSquircleShape(AgclioDesign.radii.md)
    val cardColor = if (selected) dsSoftSelectedFill() else if (question) Color.Transparent else dsGroupedCardColor()
    val cardBorder = BorderStroke(
        width = if (selected) AgclioDesign.borders.thin else AgclioDesign.borders.hairline,
        color = if (selected) colors.onSurface.copy(alpha = if (question) 0.22f else 0.2f)
        else colors.outlineVariant.copy(alpha = if (question) 0.5f else if (dark) 0.55f else 0.25f)
    )
    val cardShadow = if (question || dark || selected) 0.dp else 0.5.dp
    val tactilePreset = if (!question && enabled && !LocalReducedMotion.current)
        tactileCardPreset(ThemeManager.popupMotionStyle) else null
    if (tactilePreset == null) {
        Surface(
            modifier = modifier.fillMaxWidth().dsBorder(cardBorder, cardShape),
            shape = cardShape,
            color = cardColor,
            border = null,
            shadowElevation = cardShadow
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = selected,
                        interactionSource = interaction,
                        indication = null,
                        enabled = enabled,
                        role = Role.Button,
                        onClick = onClick
                    )
                    .dsRowPressHighlight(enabled = enabled)
            ) {
                content()
            }
        }
        return
    }
    val tactileState = rememberDsTactileState(tactilePreset)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .zIndex(if (tactileState.isActive) 1f else 0f)
            .dsTactilePointer(tactileState, enabled = true),
    ) {
        Surface(
            modifier = Modifier
                .matchParentSize()
                .dsTactileShell(tactileState, cardShape, enabled = true)
                .dsBorder(cardBorder, cardShape),
            shape = cardShape,
            color = cardColor,
            border = null,
            shadowElevation = cardShadow,
            content = {}
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .selectable(
                    selected = selected,
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick
                )
                .dsTactileContent(tactileState, enabled = true)
        ) {
            content()
        }
    }
}
