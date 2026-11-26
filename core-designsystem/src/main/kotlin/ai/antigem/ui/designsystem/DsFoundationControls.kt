package ai.antigem.ui.designsystem

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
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
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.window.DialogProperties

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
        shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
        containerColor = dsGroupedCardColor(),
        tonalElevation = AntiGemDesign.elevation.flat,
        title = { Text(title, style = MaterialTheme.typography.titleLarge, color = colors.onSurface) },
        text = if (message != null || content != null) {
            {
                Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                    if (message != null) Text(message, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    content?.invoke(this)
                }
            }
        } else null,
        confirmButton = {
            val cancelColors = ButtonDefaults.buttonColors(
                containerColor = dsSoftSelectedFill(),
                contentColor = colors.onSurface
            )
            val confirmColors = ButtonDefaults.buttonColors(
                containerColor = if (destructive) colors.error else dsHighContrastFill(),
                contentColor = if (destructive) colors.onError else dsOnHighContrastFill()
            )
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val gap = AntiGemDesign.spacing.sm
                val density = LocalDensity.current
                val measurer = rememberTextMeasurer()
                val labelStyle = MaterialTheme.typography.labelLarge
                // Native Button's default horizontal content padding is 24dp on each side.
                val labelSpace = with(density) { ((maxWidth - gap) / 2 - AntiGemDesign.spacing.xxl * 2).roundToPx() }
                val required = maxOf(
                    measurer.measure(dismissLabel, style = labelStyle, maxLines = 1, softWrap = false).size.width,
                    measurer.measure(confirmLabel, style = labelStyle, maxLines = 1, softWrap = false).size.width
                )
                val horizontal = labelSpace >= required
                val cancel: @Composable (Modifier) -> Unit = { modifier ->
                    Button(
                        onClick = onDismiss, modifier = modifier.heightIn(min = AntiGemDesign.sizes.touchTarget),
                        shape = CircleShape, colors = cancelColors
                    ) { Text(dismissLabel) }
                }
                val confirm: @Composable (Modifier) -> Unit = { modifier ->
                    Button(
                        onClick = onConfirm, enabled = confirmEnabled,
                        modifier = modifier.heightIn(min = AntiGemDesign.sizes.touchTarget),
                        shape = CircleShape, colors = confirmColors
                    ) { Text(confirmLabel) }
                }
                if (horizontal) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        cancel(Modifier.weight(1f))
                        confirm(Modifier.weight(1f))
                    }
                } else {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
                        cancel(Modifier.fillMaxWidth())
                        confirm(Modifier.fillMaxWidth())
                    }
                }
            }
        }
    )
}

/** Shared filled field palette. Keep native focus/error border animation without a permanent outline. */
@Composable
fun dsTextFieldColors(containerColor: Color = dsGroupedCanvasColor()): TextFieldColors {
    val colors = MaterialTheme.colorScheme
    val errorFill = lerp(containerColor, colors.errorContainer, AntiGemDesign.alpha.emphasisBorder)
    return OutlinedTextFieldDefaults.colors(
        focusedContainerColor = containerColor,
        unfocusedContainerColor = containerColor,
        disabledContainerColor = containerColor.copy(alpha = AntiGemDesign.alpha.secondaryText),
        errorContainerColor = errorFill,
        focusedBorderColor = dsHighContrastFill(),
        unfocusedBorderColor = Color.Transparent,
        disabledBorderColor = Color.Transparent,
        errorBorderColor = colors.error,
        cursorColor = dsHighContrastFill(),
        errorCursorColor = colors.error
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
    shape: Shape = RoundedCornerShape(AntiGemDesign.radii.md),
    colors: TextFieldColors = dsTextFieldColors()
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
        if (label != null) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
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
    val colors = MaterialTheme.colorScheme
    val surface = dsGroupedCardColor()
    DsTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        placeholder = placeholder,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch?.invoke() }),
        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, tint = colors.onSurfaceVariant) },
        trailingIcon = if (value.isNotEmpty()) {
            {
                IconButton(onClick = { onValueChange("") }, enabled = enabled) {
                    Icon(Icons.Outlined.Close, contentDescription = clearDescription)
                }
            }
        } else null,
        shape = CircleShape,
        colors = dsTextFieldColors(surface)
    )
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
    supportingText: String? = null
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
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = if (revealed) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { revealed = !revealed }, enabled = enabled) {
                Icon(
                    if (revealed) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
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
            uncheckedTrackColor = colors.onSurface.copy(alpha = AntiGemDesign.alpha.emphasisBorder),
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
    val colors = MaterialTheme.colorScheme
    Checkbox(
        checked = checked, onCheckedChange = onCheckedChange, modifier = modifier, enabled = enabled,
        colors = CheckboxDefaults.colors(checkedColor = dsHighContrastFill(), checkmarkColor = dsOnHighContrastFill(), uncheckedColor = colors.outline)
    )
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
            inactiveTrackColor = colors.onSurface.copy(alpha = AntiGemDesign.alpha.emphasisBorder)
        )
    )
}
