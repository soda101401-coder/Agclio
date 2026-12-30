package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.LocalDarkWorkspaceUi
import com.agclio.theme.isAppInDarkTheme
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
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

/**
 * Unified 46.dp single-capsule lookup/add field with an inline-trailing concentric circular
 * submit button. Keeps quick repository search and inline item addition sleek without placing
 * an awkward external pill button beside a text box.
 */
@Composable
fun DsActionSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    submitDescription: String,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    submitEnabled: Boolean = value.isNotBlank(),
    loading: Boolean = false,
    leadingIcon: ImageVector? = DsRoundedIcons.Search,
    submitIcon: ImageVector = DsRoundedIcons.Forward,
    keyboardType: KeyboardType = KeyboardType.Uri,
    imeAction: ImeAction = ImeAction.Search,
) {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val reducedMotion = AgclioDesign.reducedMotion
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()

    val baseFill = dsFieldContainerColor()
    val disabledFill = if (isDark) {
        dsDisabledActionFill(baseFill, colors.surface, AgclioDesign.alpha.secondaryText)
    } else {
        lerp(baseFill, colors.onSurface, 0.04f)
    }
    val targetFill = when {
        !enabled -> disabledFill
        focused -> dsFocusedFieldFill(baseFill)
        else -> baseFill
    }
    val animatedFill by animateColorAsState(
        targetValue = targetFill,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "dsActionSearchFieldFill",
    )
    val focusBorder = if (focused && enabled) dsKeyboardFocusBorder() else Color.Transparent
    val textColor = if (enabled) {
        dsReadableForeground(animatedFill, colors.onSurface)
    } else {
        dsReadableForeground(disabledFill, colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled), 3f)
    }
    val mutedColor = if (enabled) dsReadableForeground(animatedFill, colors.onSurfaceVariant) else textColor
    val cursorColor = dsReadableForeground(animatedFill, dsHighContrastFill(), 3f)
    val inputStyle = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Normal, color = textColor)

    val canSubmit = enabled && !loading && submitEnabled
    val showAction = value.isNotBlank() || loading
    val actionFill = when {
        canSubmit || loading -> dsHighContrastFill()
        else -> dsDisabledActionFill(animatedFill, colors.surface, AgclioDesign.alpha.secondaryText)
    }
    val actionForeground = when {
        canSubmit || loading -> dsOnHighContrastFill()
        else -> dsDisabledActionForeground(actionFill, colors.onSurfaceVariant)
    }
    fun triggerSubmit() {
        if (canSubmit) onSubmit()
    }

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        enabled = enabled,
        interactionSource = interaction,
        singleLine = true,
        textStyle = inputStyle,
        cursorBrush = SolidColor(cursorColor),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
        keyboardActions = KeyboardActions(
            onSearch = { triggerSubmit() },
            onGo = { triggerSubmit() },
            onDone = { triggerSubmit() },
        ),
        decorationBox = { innerTextField ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 46.dp)
                    .clip(CircleShape)
                    .background(animatedFill)
                    .then(if (focusBorder == Color.Transparent) Modifier else Modifier.border(2.dp, focusBorder, CircleShape))
                    .padding(start = 14.dp, end = if (showAction) 6.dp else 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (leadingIcon != null) {
                    Icon(
                        imageVector = leadingIcon,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = if (focused && enabled) textColor else mutedColor,
                    )
                }
                Box(
                    modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = inputStyle,
                            color = mutedColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    innerTextField()
                }
                AnimatedVisibility(
                    visible = showAction,
                    enter = AppMotion.Transitions.badgePopEnter(reducedMotion),
                    exit = AppMotion.Transitions.badgePopExit(reducedMotion),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(actionFill)
                            .semantics { contentDescription = submitDescription }
                            .clickable(enabled = canSubmit, role = Role.Button, onClick = ::triggerSubmit),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (loading) {
                            DsActivityIndicator(
                                diameter = 14.dp,
                                color = actionForeground,
                                delayMillis = 0,
                            )
                        } else {
                            Icon(
                                imageVector = submitIcon,
                                contentDescription = null,
                                tint = actionForeground,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        },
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
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val canvasBackground = MaterialTheme.colorScheme.surface
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val fill = if (focused) dsFocusedFieldFill(containerColor) else containerColor
    val effectiveFill = dsInsetMaterialFillColor(base = fill, canvasBackground = canvasBackground, isDark = isDark)
    val focusBorder = if (focused) dsKeyboardFocusBorder() else Color.Transparent
    val shape = RoundedCornerShape(AgclioDesign.radii.sm)
    val readableText = dsReadableForeground(effectiveFill, textColor)
    val readableMuted = dsReadableForeground(effectiveFill, mutedColor)
    val readableCursor = dsReadableForeground(effectiveFill, cursorColor, 3f)
    Row(
        modifier = modifier
            .heightIn(min = 36.dp)
            .dsInsetMaterialSurface(
                shape = shape,
                base = fill,
                canvasBackground = canvasBackground,
            )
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
    showLabel: Boolean = true,
    placeholder: String? = null,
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
        showLabel = showLabel,
        placeholder = placeholder,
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
