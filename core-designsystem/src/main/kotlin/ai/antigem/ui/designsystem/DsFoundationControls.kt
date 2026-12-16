package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.LocalDarkWorkspaceUi
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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

@Composable
private fun dsFocusedFieldFill(fill: Color): Color =
    lerp(fill, MaterialTheme.colorScheme.onSurface, AgclioDesign.alpha.subtleBg)

@Composable
private fun dsKeyboardFocusBorder(): Color =
    if (LocalInputModeManager.current.inputMode == InputMode.Touch) Color.Transparent
    else dsHighContrastFill()

private val DsFieldCornerRadius = 12.dp
private val DsFieldFocusBorderWidth = 1.25.dp
private val DsFieldFocusHaloSpread = 3.dp

/** Clean surface fill for bordered form inputs: pure white in light mode, crisp recessed dark in dark mode. */
@Composable
fun dsFieldContainerColor(): Color {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    return if (isDark) colors.surfaceContainerLow else colors.surfaceContainerLowest
}

/** Shared crisp-outlined input palette: clean surface + 1dp hairline at rest, high-contrast border and soft halo on focus. */
@Composable
fun dsTextFieldColors(containerColor: Color = dsFieldContainerColor()): TextFieldColors {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val card = dsGroupedCardColor()
    val resolvedBase = if (containerColor == card) dsFieldContainerColor() else containerColor
    val focusedFill = if (isDark) colors.surfaceContainer else resolvedBase
    val errorFill = lerp(resolvedBase, colors.errorContainer, 0.25f)
    val text = dsReadableForeground(resolvedBase, colors.onSurface)
    val hint = dsReadableForeground(resolvedBase, colors.onSurfaceVariant)
    val disabledFill = if (isDark) {
        dsDisabledActionFill(resolvedBase, colors.surface, AgclioDesign.alpha.secondaryText)
    } else {
        lerp(resolvedBase, colors.onSurface, 0.04f)
    }
    val disabledText = dsReadableForeground(disabledFill, colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled), 3f)
    return OutlinedTextFieldDefaults.colors(
        focusedContainerColor = focusedFill,
        unfocusedContainerColor = resolvedBase,
        disabledContainerColor = disabledFill,
        disabledTextColor = disabledText,
        disabledPlaceholderColor = disabledText,
        disabledLeadingIconColor = disabledText,
        disabledTrailingIconColor = disabledText,
        errorContainerColor = errorFill,
        focusedTextColor = dsReadableForeground(focusedFill, colors.onSurface),
        unfocusedTextColor = text,
        errorTextColor = dsReadableForeground(errorFill, colors.onSurface),
        focusedPlaceholderColor = dsReadableForeground(focusedFill, colors.onSurfaceVariant),
        unfocusedPlaceholderColor = hint,
        errorPlaceholderColor = dsReadableForeground(errorFill, colors.onSurfaceVariant),
        errorLeadingIconColor = dsReadableForeground(errorFill, colors.onSurfaceVariant, 3f),
        errorTrailingIconColor = dsReadableForeground(errorFill, colors.error, 3f),
        focusedLeadingIconColor = dsReadableForeground(focusedFill, colors.onSurface, 3f),
        unfocusedLeadingIconColor = dsReadableForeground(resolvedBase, colors.onSurfaceVariant, 3f),
        focusedTrailingIconColor = dsReadableForeground(focusedFill, colors.onSurfaceVariant, 3f),
        unfocusedTrailingIconColor = dsReadableForeground(resolvedBase, colors.onSurfaceVariant, 3f),
        focusedBorderColor = dsHighContrastFill().copy(alpha = 0.85f),
        unfocusedBorderColor = colors.onSurface.copy(alpha = if (isDark) 0.14f else 0.11f),
        disabledBorderColor = colors.onSurface.copy(alpha = if (isDark) 0.08f else 0.07f),
        errorBorderColor = colors.error,
        cursorColor = dsReadableForeground(focusedFill, dsHighContrastFill(), 3f),
        errorCursorColor = dsReadableForeground(errorFill, colors.error, 3f)
    )
}

@Composable
private fun DsFieldFrame(
    focused: Boolean,
    enabled: Boolean,
    isError: Boolean,
    isEmpty: Boolean,
    singleLine: Boolean,
    shape: Shape,
    colors: TextFieldColors,
    placeholder: String?,
    textStyle: TextStyle,
    leadingIcon: (@Composable () -> Unit)?,
    trailingIcon: (@Composable () -> Unit)?,
    innerTextField: @Composable () -> Unit
) {
    val targetFill = when {
        !enabled -> colors.disabledContainerColor
        isError -> colors.errorContainerColor
        focused -> colors.focusedContainerColor
        else -> colors.unfocusedContainerColor
    }
    val targetBorder = when {
        !enabled -> colors.disabledIndicatorColor
        isError -> colors.errorIndicatorColor
        focused -> colors.focusedIndicatorColor
        else -> colors.unfocusedIndicatorColor
    }
    val placeholderColor = when {
        !enabled -> colors.disabledPlaceholderColor
        isError -> colors.errorPlaceholderColor
        focused -> colors.focusedPlaceholderColor
        else -> colors.unfocusedPlaceholderColor
    }
    val leadingColor = when {
        !enabled -> colors.disabledLeadingIconColor
        isError -> colors.errorLeadingIconColor
        focused -> colors.focusedLeadingIconColor
        else -> colors.unfocusedLeadingIconColor
    }
    val trailingColor = when {
        !enabled -> colors.disabledTrailingIconColor
        isError -> colors.errorTrailingIconColor
        focused -> colors.focusedTrailingIconColor
        else -> colors.unfocusedTrailingIconColor
    }
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val colorSpec = AppMotion.standardTween<Color>(AppMotion.Durations.FAST, AgclioDesign.reducedMotion)
    val floatSpec = AppMotion.standardTween<Float>(AppMotion.Durations.FAST, AgclioDesign.reducedMotion)
    val animatedFillState = animateColorAsState(targetValue = targetFill, animationSpec = colorSpec, label = "dsFieldFill")
    val animatedBorderState = animateColorAsState(targetValue = targetBorder, animationSpec = colorSpec, label = "dsFieldBorder")
    val targetHaloAlpha = when {
        !enabled -> 0f
        focused && isError -> if (isDark) 0.22f else 0.14f
        focused -> if (isDark) 0.18f else 0.10f
        else -> 0f
    }
    val animatedHaloAlphaState = animateFloatAsState(targetValue = targetHaloAlpha, animationSpec = floatSpec, label = "dsFieldHalo")
    val haloColor = if (isError) colors.errorIndicatorColor else colors.focusedIndicatorColor
    val borderWidth = if (focused || isError) DsFieldFocusBorderWidth else AgclioDesign.borders.thin

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .drawBehind {
                val outline = shape.createOutline(size, layoutDirection, this)
                val haloAlpha = animatedHaloAlphaState.value
                if (haloAlpha > 0.001f) {
                    val spreadPx = DsFieldFocusHaloSpread.toPx()
                    val haloFill = haloColor.copy(alpha = haloAlpha)
                    val haloSize = Size(size.width + spreadPx * 2f, size.height + spreadPx * 2f)
                    when (outline) {
                        is Outline.Rounded -> {
                            val rr = outline.roundRect
                            val radius = CornerRadius(
                                rr.topLeftCornerRadius.x + spreadPx,
                                rr.topLeftCornerRadius.y + spreadPx
                            )
                            drawRoundRect(haloFill, Offset(-spreadPx, -spreadPx), haloSize, radius)
                        }
                        is Outline.Rectangle -> drawRect(haloFill, Offset(-spreadPx, -spreadPx), haloSize)
                        is Outline.Generic -> drawOutline(
                            outline = outline,
                            color = haloFill,
                            style = Stroke(width = spreadPx * 2f)
                        )
                    }
                }
                drawOutline(outline = outline, color = animatedFillState.value)
                val borderColor = animatedBorderState.value
                if (borderColor.alpha > 0.001f) {
                    val strokePx = borderWidth.toPx()
                    val half = strokePx / 2f
                    val insetSize = Size((size.width - strokePx).coerceAtLeast(0f), (size.height - strokePx).coerceAtLeast(0f))
                    val stroke = Stroke(width = strokePx)
                    when (outline) {
                        is Outline.Rounded -> {
                            val rr = outline.roundRect
                            val radius = CornerRadius(
                                (rr.topLeftCornerRadius.x - half).coerceAtLeast(0f),
                                (rr.topLeftCornerRadius.y - half).coerceAtLeast(0f)
                            )
                            drawRoundRect(borderColor, Offset(half, half), insetSize, radius, stroke)
                        }
                        is Outline.Rectangle -> drawRect(borderColor, Offset(half, half), insetSize, style = stroke)
                        is Outline.Generic -> drawOutline(outline = outline, color = borderColor, style = stroke)
                    }
                }
            }
            .clip(shape)
            .padding(
                start = if (leadingIcon != null) 12.dp else 14.dp,
                end = if (trailingIcon != null) 2.dp else 14.dp
            ),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top
    ) {
        if (leadingIcon != null) {
            CompositionLocalProvider(LocalContentColor provides leadingColor) {
                Box(if (singleLine) Modifier else Modifier.padding(top = 12.dp), contentAlignment = Alignment.Center) {
                    leadingIcon()
                }
            }
        }
        Box(
            modifier = Modifier.weight(1f).padding(vertical = if (singleLine) 10.dp else 12.dp),
            contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart
        ) {
            if (isEmpty && !placeholder.isNullOrEmpty()) {
                Text(
                    text = placeholder,
                    style = textStyle,
                    color = placeholderColor,
                    maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis
                )
            }
            innerTextField()
        }
        if (trailingIcon != null) {
            CompositionLocalProvider(LocalContentColor provides trailingColor) {
                Box(if (singleLine) Modifier else Modifier.padding(top = 4.dp), contentAlignment = Alignment.Center) {
                    trailingIcon()
                }
            }
        }
    }
}

/** Standard text field with a quiet external label, crisp hairline border, soft focus halo and native IME support. */
@Composable
fun DsTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    supportingText: String? = null,
    isError: Boolean = false,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    shape: Shape = RoundedCornerShape(DsFieldCornerRadius),
    colors: TextFieldColors = dsTextFieldColors()
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val textColor = when {
        !enabled -> colors.disabledTextColor
        isError -> colors.errorTextColor
        focused -> colors.focusedTextColor
        else -> colors.unfocusedTextColor
    }
    val cursorColor = if (isError) colors.errorCursorColor else colors.cursorColor
    val inputStyle = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Normal, color = textColor)
    val effectiveSingleLine = singleLine && minLines <= 1
    val resolvedMinLines = if (effectiveSingleLine) 1 else minLines.coerceAtLeast(1)
    val resolvedMaxLines = if (effectiveSingleLine) 1 else maxLines.coerceAtLeast(resolvedMinLines)

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (label != null) {
            Text(
                text = label,
                modifier = Modifier.padding(start = 2.dp).clearAndSetSemantics { },
                style = AgclioDesign.typography.rowSubtitle.copy(fontWeight = FontWeight.Medium),
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth()
                .then(if (label == null) Modifier else Modifier.semantics { contentDescription = label }),
            enabled = enabled,
            readOnly = readOnly,
            textStyle = inputStyle,
            singleLine = effectiveSingleLine,
            minLines = resolvedMinLines,
            maxLines = resolvedMaxLines,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            visualTransformation = visualTransformation,
            interactionSource = interaction,
            cursorBrush = SolidColor(cursorColor),
            decorationBox = { innerTextField ->
                DsFieldFrame(
                    focused = focused, enabled = enabled, isError = isError,
                    isEmpty = value.isEmpty(), singleLine = effectiveSingleLine,
                    shape = shape, colors = colors, placeholder = placeholder,
                    textStyle = inputStyle, leadingIcon = leadingIcon,
                    trailingIcon = trailingIcon, innerTextField = innerTextField
                )
            }
        )
        if (supportingText != null) {
            Text(
                text = supportingText,
                modifier = Modifier.padding(start = 2.dp),
                style = AgclioDesign.typography.rowSubtitle,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Selection-aware field for rename dialogs; focus and selection stay on the real input node. */
@Composable
fun DsTextField(
    value: androidx.compose.ui.text.input.TextFieldValue,
    onValueChange: (androidx.compose.ui.text.input.TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
    supportingText: String? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default
) {
    val colors = dsTextFieldColors()
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val textColor = when {
        isError -> colors.errorTextColor
        focused -> colors.focusedTextColor
        else -> colors.unfocusedTextColor
    }
    val cursorColor = if (isError) colors.errorCursorColor else colors.cursorColor
    val inputStyle = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Normal, color = textColor)

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = modifier,
            singleLine = true,
            textStyle = inputStyle,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            interactionSource = interaction,
            cursorBrush = SolidColor(cursorColor),
            decorationBox = { innerTextField ->
                DsFieldFrame(
                    focused = focused, enabled = true, isError = isError,
                    isEmpty = value.text.isEmpty(), singleLine = true,
                    shape = RoundedCornerShape(DsFieldCornerRadius), colors = colors,
                    placeholder = null, textStyle = inputStyle,
                    leadingIcon = null, trailingIcon = null, innerTextField = innerTextField
                )
            }
        )
        if (supportingText != null) {
            Text(
                text = supportingText,
                modifier = Modifier.padding(start = 2.dp),
                style = AgclioDesign.typography.rowSubtitle,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** State-based input preserves IME composition, cursor and selection during streamed UI updates. */
@Composable
fun DsStateTextField(
    state: androidx.compose.foundation.text.input.TextFieldState,
    placeholder: String,
    modifier: Modifier = Modifier,
    maxLines: Int = 3,
    textStyle: TextStyle = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Normal),
    enabled: Boolean = true
) {
    val colors = dsTextFieldColors()
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val textColor = when {
        !enabled -> colors.disabledTextColor
        focused -> colors.focusedTextColor
        else -> colors.unfocusedTextColor
    }
    val resolvedStyle = textStyle.copy(color = textColor)
    BasicTextField(
        state = state,
        enabled = enabled,
        textStyle = resolvedStyle,
        modifier = modifier,
        interactionSource = interaction,
        cursorBrush = SolidColor(colors.cursorColor),
        lineLimits = if (maxLines <= 1) androidx.compose.foundation.text.input.TextFieldLineLimits.SingleLine
        else androidx.compose.foundation.text.input.TextFieldLineLimits.MultiLine(maxHeightInLines = maxLines),
        decorator = { innerTextField ->
            DsFieldFrame(
                focused = focused, enabled = enabled, isError = false,
                isEmpty = state.text.isEmpty(), singleLine = maxLines == 1,
                shape = RoundedCornerShape(DsFieldCornerRadius), colors = colors,
                placeholder = placeholder, textStyle = resolvedStyle,
                leadingIcon = null, trailingIcon = null, innerTextField = innerTextField
            )
        }
    )
}

/** Search is a pill text-field variant matching DsPillSearchField geometry. */
@Composable
fun DsSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    clearDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onSearch: (() -> Unit)? = null
) {
    DsTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        placeholder = placeholder,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch?.invoke() }),
        leadingIcon = { Icon(DsRoundedIcons.Search, contentDescription = null, modifier = Modifier.size(20.dp)) },
        trailingIcon = if (value.isNotEmpty()) {
            {
                DsIconButton(
                    icon = DsRoundedIcons.Close,
                    label = clearDescription,
                    onClick = { onValueChange("") },
                    enabled = enabled,
                    tint = LocalContentColor.current,
                    iconSize = 18.dp
                )
            }
        } else null,
        shape = CircleShape,
        colors = dsTextFieldColors()
    )
}

/** Compact, borderless pill search for drawers; the modifier applies to the editable node. */
@Composable
fun DsPillSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    clearDescription: String,
    modifier: Modifier = Modifier,
    containerColor: Color = dsMaterialCardColor(dsGroupedCardColor()),
    onSearch: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val fill = if (focused) dsFocusedFieldFill(containerColor) else containerColor
    val focusBorder = if (focused) dsKeyboardFocusBorder() else Color.Transparent
    val text = dsReadableForeground(fill, colors.onSurface)
    val muted = dsReadableForeground(fill, colors.onSurfaceVariant)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        interactionSource = interaction,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = text),
        cursorBrush = SolidColor(text),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch() }),
        decorationBox = { input ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(CircleShape)
                    .background(fill).border(2.dp, focusBorder, CircleShape)
                    .padding(start = 12.dp, end = if (value.isBlank()) 12.dp else 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(DsRoundedIcons.Search, null, Modifier.size(22.dp), tint = if (focused) text else muted)
                Box(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    if (value.isEmpty()) Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = muted)
                    input()
                }
                if (value.isNotEmpty()) {
                    DsIconButton(
                        icon = DsRoundedIcons.Close, label = clearDescription,
                        onClick = { onValueChange("") }, modifier = Modifier.size(40.dp),
                        tint = muted, iconSize = 16.dp
                    )
                }
            }
        }
    )
}

/** A dense toolbar search field. Focus modifiers attach to the actual editable node. */
@Composable
fun DsCompactSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    clearDescription: String,
    modifier: Modifier = Modifier,
    inputModifier: Modifier = Modifier,
    onRequestFocus: () -> Unit,
    onClear: () -> Unit = { onValueChange("") },
    containerColor: Color = dsGroupedCanvasColor(),
    textColor: Color = MaterialTheme.colorScheme.onSurface,
    mutedColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    cursorColor: Color = MaterialTheme.colorScheme.primary,
    textStyle: TextStyle = MaterialTheme.typography.bodySmall,
    onSearch: (() -> Unit)? = null
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val fill = if (focused) dsFocusedFieldFill(containerColor) else containerColor
    val focusBorder = if (focused) dsKeyboardFocusBorder() else Color.Transparent
    val shape = RoundedCornerShape(AgclioDesign.radii.sm)
    val readableText = dsReadableForeground(fill, textColor)
    val readableMuted = dsReadableForeground(fill, mutedColor)
    val readableCursor = dsReadableForeground(fill, cursorColor, 3f)
    Row(
        modifier = modifier
            .heightIn(min = 36.dp)
            .clip(shape)
            .background(fill)
            .border(2.dp, focusBorder, shape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onRequestFocus
            )
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            DsRoundedIcons.Search, contentDescription = null,
            tint = if (focused) readableText else readableMuted, modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(6.dp))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            textStyle = textStyle.copy(color = readableText),
            singleLine = true,
            cursorBrush = SolidColor(readableCursor),
            modifier = Modifier.weight(1f).then(inputModifier),
            interactionSource = interaction,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearch?.invoke() }),
            decorationBox = { innerTextField ->
                Box {
                    if (value.isEmpty()) Text(placeholder, style = textStyle, color = readableMuted, maxLines = 1)
                    innerTextField()
                }
            }
        )
        if (value.isNotEmpty()) {
            DsIconButton(
                icon = DsRoundedIcons.Close, label = clearDescription,
                onClick = onClear, modifier = Modifier.size(32.dp),
                tint = readableMuted, iconSize = 14.dp
            )
        }
    }
}

/** Secret values are hidden initially; visibility is local UI state and is never persisted. */
@Composable
fun DsPasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    showDescription: String,
    hideDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isError: Boolean = false,
    supportingText: String? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    imeAction: ImeAction = ImeAction.Done
) {
    var revealed by remember { mutableStateOf(false) }
    val resolvedKeyboardOptions = if (keyboardOptions.imeAction == ImeAction.Unspecified || keyboardOptions.imeAction == ImeAction.Default) {
        keyboardOptions.copy(imeAction = imeAction)
    } else keyboardOptions
    DsTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        label = label,
        enabled = enabled,
        isError = isError,
        supportingText = supportingText,
        keyboardOptions = resolvedKeyboardOptions,
        keyboardActions = keyboardActions,
        visualTransformation = if (revealed) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            DsIconButton(
                icon = if (revealed) DsRoundedIcons.EyeOff else DsRoundedIcons.Eye,
                label = if (revealed) hideDescription else showDescription,
                onClick = { revealed = !revealed },
                enabled = enabled,
                tint = LocalContentColor.current,
                iconSize = 18.dp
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
    onValueChangeFinished: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    Slider(
        value = value, onValueChange = onValueChange, modifier = modifier,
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
    val tactileEnabled = !question && enabled && !LocalReducedMotion.current
    if (!tactileEnabled) {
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
                    .dsRowPressHighlight(enabled = enabled)
                    .clickable(
                        interactionSource = interaction,
                        indication = null,
                        enabled = enabled,
                        role = Role.Button,
                        onClick = onClick
                    )
            ) {
                content()
            }
        }
        return
    }
    val tactileState = rememberDsTactileState(DsTactilePreset.CARD)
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
                .clickable(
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
