package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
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
fun ApplyModalWindowMotion() {
    val view = androidx.compose.ui.platform.LocalView.current
    val window = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
    val reduced = AgclioDesign.reducedMotion
    SideEffect {
        window?.setWindowAnimations(
            if (reduced) 0 else ai.antigem.core.designsystem.R.style.DsModalWindowMotion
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
        SideEffect {
            (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
        }
        DsClearMaterialBackdrop {
            if (useModalWindowMotion) ApplyModalWindowMotion()
            val modalSnackbarState = remember { SnackbarHostState() }
            val hostToken = remember { Any() }
            DsToastCollector(state = modalSnackbarState, hostToken = hostToken)
            Box {
                content()
                DsWindowNotificationOverlay(
                    state = modalSnackbarState,
                    topOffsetDp = if (properties.usePlatformDefaultWidth) 12.dp else 64.dp,
                    useStatusBarsInset = !properties.usePlatformDefaultWidth,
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
    content: @Composable () -> Unit
) {
    DsModalDialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
        val view = androidx.compose.ui.platform.LocalView.current
        SideEffect {
            (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.apply {
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                setDimAmount(0f)
                clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            }
        }
        ai.antigem.theme.ApplyDialogSystemBars(systemBarSurfaceColor)
        DsPredictiveBackOverlay(
            enabled = dismissOnBackPress,
            preset = DsPredictiveBackPreset.BOTTOM_TUCK,
            onDismiss = onDismissRequest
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
        Surface(
            modifier = resolvedModifier,
            shape = RoundedCornerShape(AgclioDesign.radii.sheet),
            color = dsGroupedCardColor(),
            tonalElevation = AgclioDesign.elevation.flat,
            border = border,
            content = content
        )
    }
}

/** Expanded reader sheet for long supplementary content. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DsContentSheet(
    title: String,
    closeLabel: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        containerColor = dsGroupedCanvasColor()
    ) {
        DsContentPanel(title, closeLabel, onDismiss, modifier = Modifier.fillMaxHeight(0.82f), content = content)
    }
}

@Composable
private fun DsContentPanel(
    title: String,
    closeLabel: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(AgclioDesign.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            Text(
                text = title,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            DsCircleIconButton(
                icon = DsRoundedIcons.Close,
                contentDescription = closeLabel,
                onClick = onDismiss,
                size = 44.dp,
                iconSize = AgclioDesign.iconSizes.sm,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                shadowElevation = 0.dp,
                border = null
            )
        }
        Column(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
            content = content
        )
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
    val colors = MaterialTheme.colorScheme
    val cardColor = dsGroupedCardColor()
    val haptic = LocalHapticFeedback.current
    val dialogSnackbarState = remember { SnackbarHostState() }
    val hostToken = remember { Any() }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = properties,
        shape = RoundedCornerShape(AgclioDesign.radii.sheet),
        containerColor = cardColor,
        tonalElevation = AgclioDesign.elevation.flat,
        title = {
            ApplyModalWindowMotion()
            ai.antigem.theme.ApplyDialogSystemBarContrast(cardColor)
            DsToastCollector(state = dialogSnackbarState, hostToken = hostToken)
            DsWindowNotificationOverlay(
                state = dialogSnackbarState,
                topOffsetDp = if (properties.usePlatformDefaultWidth) 12.dp else 64.dp,
                useStatusBarsInset = !properties.usePlatformDefaultWidth,
                backdrop = true
            )
            Text(title, style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
        },
        text = if (message != null || content != null) {
            {
                DsClearMaterialBackdrop {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                    ) {
                        if (message != null) Text(message, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        content?.invoke(this)
                    }
                }
            }
        } else null,
        confirmButton = {
            DsActionPair(
                secondaryLabel = dismissLabel, primaryLabel = confirmLabel,
                onSecondary = onDismiss,
                onPrimary = {
                    if (destructive) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onConfirm()
                },
                primaryEnabled = confirmEnabled, destructive = destructive
            )
        }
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
    val colors = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange?.let { callback ->
            { next ->
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                callback(next)
            }
        },
        modifier = modifier,
        enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = dsOnHighContrastFill(),
            checkedTrackColor = dsHighContrastFill(),
            uncheckedThumbColor = if (isAppInDarkTheme()) colors.onSurface else colors.surface,
            uncheckedTrackColor = colors.onSurface.copy(alpha = AgclioDesign.alpha.emphasisBorder),
            uncheckedBorderColor = Color.Transparent
        )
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
    onValueChangeFinished: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    Slider(
        value = value,
        onValueChange = onValueChange,
        modifier = if (accessibilityLabel == null) modifier else modifier.semantics { contentDescription = accessibilityLabel },
        valueRange = valueRange, steps = steps, enabled = enabled,
        onValueChangeFinished = onValueChangeFinished,
        colors = SliderDefaults.colors(
            thumbColor = dsHighContrastFill(), activeTrackColor = dsHighContrastFill(),
            inactiveTrackColor = colors.onSurface.copy(alpha = AgclioDesign.alpha.emphasisBorder)
        )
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
    val cardShape = RoundedCornerShape(AgclioDesign.radii.md)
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
            modifier = modifier.fillMaxWidth(),
            shape = cardShape,
            color = cardColor,
            border = cardBorder,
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
                .dsTactileShell(tactileState, cardShape, enabled = true),
            shape = cardShape,
            color = cardColor,
            border = cardBorder,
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
