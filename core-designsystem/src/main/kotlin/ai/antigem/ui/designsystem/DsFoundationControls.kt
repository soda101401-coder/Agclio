package ai.antigem.ui.designsystem

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Alignment
import androidx.compose.material.icons.filled.Check
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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
    content: @Composable () -> Unit
) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        ApplyModalWindowMotion()
        val modalSnackbarState = remember { androidx.compose.material3.SnackbarHostState() }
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

/** Reader/editor modal: shared window motion and sheet geometry, with caller-owned size and border treatment. */
@Composable
fun DsModalDialog(
    onDismissRequest: () -> Unit,
    modifier: Modifier,
    properties: DialogProperties = DialogProperties(),
    border: BorderStroke? = null,
    content: @Composable () -> Unit
) {
    DsModalDialog(onDismissRequest = onDismissRequest, properties = properties) {
        Surface(
            modifier = modifier,
            shape = RoundedCornerShape(AgclioDesign.radii.sheet),
            color = dsGroupedCardColor(),
            tonalElevation = AgclioDesign.elevation.flat,
            border = border,
            content = content
        )
    }
}

/** Shared dialog shell for progress, custom forms and multi-action content.
 * Window policy remains with the caller (e.g. non-dismissible installation).
 */
@Composable
fun DsContentDialog(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    properties: DialogProperties = DialogProperties(),
    content: @Composable () -> Unit
) {
    DsModalDialog(onDismissRequest = onDismiss, properties = properties) {
        DsCard(
            modifier = modifier,
            cornerRadius = AgclioDesign.radii.sheet,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)
        ) {
            content()
        }
    }
}

/** Titled content dialogs share a fixed header and a single scrollable body. */
@Composable
fun DsContentDialog(
    title: String,
    closeLabel: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    properties: DialogProperties = DialogProperties(),
    content: @Composable ColumnScope.() -> Unit
) {
    DsContentDialog(onDismiss = onDismiss, modifier = modifier, properties = properties) {
        DsContentPanel(title, closeLabel, onDismiss, content = content)
    }
}

/** Expanded reader sheet for long supplementary content. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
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
        containerColor = dsGroupedCardColor()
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
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = properties,
        shape = RoundedCornerShape(AgclioDesign.radii.sheet),
        containerColor = dsGroupedCardColor(),
        tonalElevation = AgclioDesign.elevation.flat,
        title = {
            ApplyModalWindowMotion()
            Text(title, style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
        },
        text = if (message != null || content != null) {
            {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                    if (message != null) Text(message, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    content?.invoke(this)
                }
            }
        } else null,
        confirmButton = {
            DsActionPair(
                secondaryLabel = dismissLabel, primaryLabel = confirmLabel,
                onSecondary = onDismiss, onPrimary = onConfirm,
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

/** Shared filled palette: touch focus changes tone; keyboard focus retains a visible outline. */
@Composable
fun dsTextFieldColors(containerColor: Color = dsGroupedCardColor()): TextFieldColors {
    val colors = MaterialTheme.colorScheme
    val focusedFill = dsFocusedFieldFill(containerColor)
    val errorFill = lerp(containerColor, colors.errorContainer, AgclioDesign.alpha.emphasisBorder)
    val text = dsReadableForeground(containerColor, colors.onSurface)
    val hint = dsReadableForeground(containerColor, colors.onSurfaceVariant)
    val disabledFill = dsDisabledActionFill(containerColor, colors.surface, AgclioDesign.alpha.secondaryText)
    val disabledText = dsReadableForeground(disabledFill, colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled), 3f)
    return OutlinedTextFieldDefaults.colors(
        focusedContainerColor = focusedFill,
        unfocusedContainerColor = containerColor,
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
        unfocusedLeadingIconColor = dsReadableForeground(containerColor, colors.onSurfaceVariant, 3f),
        focusedTrailingIconColor = dsReadableForeground(focusedFill, colors.onSurfaceVariant, 3f),
        unfocusedTrailingIconColor = dsReadableForeground(containerColor, colors.onSurfaceVariant, 3f),
        focusedBorderColor = dsHighContrastFill().copy(alpha = 0.55f),
        unfocusedBorderColor = colors.outlineVariant.copy(alpha = 0.45f),
        disabledBorderColor = colors.outlineVariant.copy(alpha = 0.25f),
        errorBorderColor = colors.error,
        cursorColor = dsReadableForeground(focusedFill, dsHighContrastFill(), 3f),
        errorCursorColor = dsReadableForeground(errorFill, colors.error, 3f)
    )
}

/** Standard text field with a stable external label, focus/error feedback and native IME support. */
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
    shape: Shape = RoundedCornerShape(AgclioDesign.radii.md),
    colors: TextFieldColors = dsTextFieldColors()
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
        if (label != null) {
            Text(
                label,
                modifier = Modifier.clearAndSetSemantics { },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth().then(if (label == null) Modifier else Modifier.semantics { contentDescription = label }),
            enabled = enabled,
            readOnly = readOnly,
            textStyle = MaterialTheme.typography.bodyLarge,
            placeholder = if (placeholder != null) { { Text(placeholder) } } else null,
            supportingText = if (supportingText != null) { { Text(supportingText) } } else null,
            isError = isError,
            singleLine = singleLine,
            minLines = minLines,
            maxLines = maxLines,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            visualTransformation = visualTransformation,
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            shape = shape,
            colors = colors
        )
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
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        singleLine = true,
        isError = isError,
        supportingText = supportingText?.let { { Text(it) } },
        shape = RoundedCornerShape(AgclioDesign.radii.md),
        colors = dsTextFieldColors(),
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions
    )
}

/** State-based input preserves IME composition, cursor and selection during streamed UI updates. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun DsStateTextField(
    state: androidx.compose.foundation.text.input.TextFieldState,
    placeholder: String,
    modifier: Modifier = Modifier,
    maxLines: Int = 3,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    enabled: Boolean = true
) {
    OutlinedTextField(
        state = state,
        enabled = enabled,
        placeholder = { Text(placeholder, style = textStyle, color = MaterialTheme.colorScheme.onSurfaceVariant) },
        textStyle = textStyle,
        modifier = modifier,
        lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.MultiLine(maxHeightInLines = maxLines),
        shape = RoundedCornerShape(AgclioDesign.radii.md),
        colors = dsTextFieldColors()
    )
}

/** Search is a text-field variant; no separate focus or keyboard implementation. */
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
    val surface = dsGroupedCardColor()
    DsTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        placeholder = placeholder,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch?.invoke() }),
        leadingIcon = { Icon(DsRoundedIcons.Search, contentDescription = null) },
        trailingIcon = if (value.isNotEmpty()) {
            {
                IconButton(onClick = { onValueChange("") }, enabled = enabled) {
                    Icon(DsRoundedIcons.Close, contentDescription = clearDescription)
                }
            }
        } else null,
        shape = CircleShape,
        colors = dsTextFieldColors(surface)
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
                    .background(fill).border(2.dp, focusBorder, CircleShape).padding(start = 12.dp, end = if (value.isBlank()) 12.dp else 2.dp),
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
                        icon = DsRoundedIcons.Close,
                        label = clearDescription,
                        onClick = { onValueChange("") },
                        modifier = Modifier.size(40.dp),
                        tint = muted,
                        iconSize = 16.dp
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
    textStyle: TextStyle = MaterialTheme.typography.bodySmall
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
            .height(34.dp)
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
            decorationBox = { innerTextField ->
                Box {
                    if (value.isEmpty()) {
                        Text(placeholder, style = textStyle, color = readableMuted, maxLines = 1)
                    }
                    innerTextField()
                }
            }
        )
        if (value.isNotEmpty()) {
            DsIconButton(
                icon = DsRoundedIcons.Close,
                label = clearDescription,
                onClick = onClear,
                modifier = Modifier.size(24.dp),
                tint = readableMuted,
                iconSize = 14.dp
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
    keyboardOptions: KeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
) {
    var revealed by remember { mutableStateOf(false) }
    DsTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        label = label,
        enabled = enabled,
        isError = isError,
        supportingText = supportingText,
        keyboardOptions = keyboardOptions,
        visualTransformation = if (revealed) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { revealed = !revealed }, enabled = enabled) {
                Icon(
                    if (revealed) DsRoundedIcons.EyeOff else DsRoundedIcons.Eye,
                    contentDescription = if (revealed) hideDescription else showDescription
                )
            }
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
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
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
    val interaction = if (onCheckedChange != null) Modifier.toggleable(
        value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheckedChange
    ) else Modifier
    Box(
        modifier.then(interaction).size(
            if (onCheckedChange != null) AgclioDesign.sizes.touchTarget else AgclioDesign.iconSizes.md
        ),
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
    RadioButton(
        selected = selected, onClick = onClick, modifier = modifier, enabled = enabled,
        colors = RadioButtonDefaults.colors(selectedColor = dsHighContrastFill(), unselectedColor = colors.outline)
    )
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
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AgclioDesign.radii.md),
        color = if (selected) dsSoftSelectedFill() else if (question) Color.Transparent else dsGroupedCardColor(),
        border = BorderStroke(
            width = if (selected) AgclioDesign.borders.thin else AgclioDesign.borders.hairline,
            color = if (selected) colors.onSurface.copy(alpha = if (question) 0.22f else 0.2f)
            else colors.outlineVariant.copy(alpha = if (question) 0.5f else if (dark) 0.55f else 0.25f)
        ),
        shadowElevation = if (question || dark || selected) 0.dp else 0.5.dp,
        content = content
    )
}
