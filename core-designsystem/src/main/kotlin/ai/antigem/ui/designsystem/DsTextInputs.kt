package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalDarkWorkspaceUi
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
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

@Composable
private fun dsFocusedFieldFill(fill: Color): Color =
    lerp(fill, MaterialTheme.colorScheme.onSurface, AgclioDesign.alpha.subtleBg)

@Composable
private fun dsKeyboardFocusBorder(): Color =
    if (LocalInputModeManager.current.inputMode == InputMode.Touch) Color.Transparent
    else dsHighContrastFill()

private val DsFieldCornerRadius = 12.dp
private val DsFieldRestLineWidth = 0.75.dp
private val DsFieldFocusLineWidth = 1.5.dp

/** Clean surface fill for bordered form inputs: pure white in light mode, crisp recessed dark in dark mode. */
@Composable
fun dsFieldContainerColor(): Color {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    return if (isDark) colors.surfaceContainerLow else colors.surfaceContainerLowest
}

/** 统一无框横线输入框色板：去掉四边方框与外发光光晕，默认轻盈表面/透明底 + 底部细横线，聚焦时横线与光标提亮。 */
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
    val isPill = shape == CircleShape
    val colorSpec = AppMotion.standardTween<Color>(AppMotion.Durations.FAST, AgclioDesign.reducedMotion)
    val resolvedFill = when {
        isPill -> targetFill
        !singleLine -> targetFill
        isError -> colors.errorContainerColor
        focused && enabled -> colors.focusedContainerColor.copy(alpha = 0.55f)
        else -> Color.Transparent
    }
    val animatedFillState = animateColorAsState(targetValue = resolvedFill, animationSpec = colorSpec, label = "dsFieldFill")
    val animatedLineState = animateColorAsState(targetValue = targetBorder, animationSpec = colorSpec, label = "dsFieldLine")
    val lineWidth = if (focused || isError) DsFieldFocusLineWidth else DsFieldRestLineWidth

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (singleLine) 44.dp else 48.dp)
            .drawBehind {
                val fillColor = animatedFillState.value
                if (fillColor.alpha > 0.001f) {
                    val outline = shape.createOutline(size, layoutDirection, this)
                    drawOutline(outline = outline, color = fillColor)
                }
                val lineColor = animatedLineState.value
                if (!isPill && lineColor.alpha > 0.001f) {
                    val strokePx = lineWidth.toPx()
                    val y = size.height - strokePx / 2f
                    drawLine(
                        color = lineColor,
                        start = Offset(0f, y),
                        end = Offset(size.width, y),
                        strokeWidth = strokePx
                    )
                }
            }
            .clip(shape)
            .padding(
                start = when {
                    isPill && leadingIcon != null -> 12.dp
                    isPill -> 14.dp
                    !singleLine -> 12.dp
                    leadingIcon != null -> 4.dp
                    else -> 2.dp
                },
                end = when {
                    isPill && trailingIcon != null -> 2.dp
                    isPill -> 14.dp
                    !singleLine && trailingIcon != null -> 2.dp
                    !singleLine -> 12.dp
                    trailingIcon != null -> 0.dp
                    else -> 2.dp
                }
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

/** 标准无框横线输入框：去掉四边方框与外发光，单行默认透明底 + 底部细横线，多行采用柔和无框底槽 + 底部横线。 */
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

/**
 * Unified 46.dp pill search bar across drawers, dialogs, settings pages, and floating headers.
 * - Inset (`floating = false`, default): borderless soft solid pill using `containerColor ?: dsGroupedCardColor()`.
 * - Floating (`floating = true`): `DsMaterial` floating glass (`dsMaterialBackdrop` + `dsFloatingControlElevation`,
 *   falling back cleanly to `dsMaterialCardColor` + `dsSubtleSpecularHighlight` when no backdrop is present).
 * Touch focus uses a subtle fill lift with zero white border; keyboard focus draws a crisp focus ring.
 */
@Composable
fun DsSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    clearDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onSearch: (() -> Unit)? = null,
    floating: Boolean = false,
    containerColor: Color? = null
) {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val baseFill = containerColor ?: dsGroupedCardColor()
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
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
        label = "dsSearchFieldFill"
    )
    val focusBorder = if (focused && enabled) dsKeyboardFocusBorder() else Color.Transparent
    val referenceFill = if (floating) dsMaterialCardColor(baseFill) else animatedFill
    val textColor = if (enabled) {
        dsReadableForeground(referenceFill, colors.onSurface)
    } else {
        dsReadableForeground(disabledFill, colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled), 3f)
    }
    val mutedColor = if (enabled) {
        dsReadableForeground(referenceFill, colors.onSurfaceVariant)
    } else {
        textColor
    }
    val cursorColor = dsReadableForeground(referenceFill, dsHighContrastFill(), 3f)
    val inputStyle = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Normal, color = textColor)
    val hasBackdrop = floating && dsMaterialHasBackdrop()
    val pillSurfaceModifier = if (floating) {
        val elevationMod = Modifier.dsFloatingControlElevation(
            shape = CircleShape,
            isDark = isDark,
            enabled = true
        )
        val backdropMod = if (hasBackdrop) {
            Modifier.dsMaterialBackdrop(
                shape = CircleShape,
                base = if (focused && enabled) dsFocusedFieldFill(baseFill) else baseFill,
                pressedScale = 1.01f
            )
        } else {
            Modifier
                .clip(CircleShape)
                .background(dsMaterialCardColor(animatedFill))
                .dsSubtleSpecularHighlight(CircleShape)
        }
        elevationMod.then(backdropMod)
    } else {
        Modifier
            .clip(CircleShape)
            .background(animatedFill)
    }
    val keyboardBorderModifier = if (focusBorder.alpha > 0.001f) {
        Modifier.border(2.dp, focusBorder, CircleShape)
    } else {
        Modifier
    }

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        interactionSource = interaction,
        singleLine = true,
        textStyle = inputStyle,
        cursorBrush = SolidColor(cursorColor),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch?.invoke() }),
        decorationBox = { innerTextField ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 46.dp)
                    .then(pillSurfaceModifier)
                    .then(keyboardBorderModifier)
                    .padding(start = 14.dp, end = if (value.isNotEmpty()) 4.dp else 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Search,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = if (focused && enabled) textColor else mutedColor
                )
                Box(
                    modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = inputStyle,
                            color = mutedColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    innerTextField()
                }
                if (value.isNotEmpty()) {
                    DsIconButton(
                        icon = DsRoundedIcons.Close,
                        label = clearDescription,
                        onClick = { onValueChange("") },
                        enabled = enabled,
                        modifier = Modifier.size(38.dp),
                        tint = mutedColor,
                        iconSize = 18.dp
                    )
                }
            }
        }
    )
}

/** Compatibility wrapper delegating to the unified [DsSearchField]. */
@Deprecated(
    message = "Use unified DsSearchField instead.",
    replaceWith = ReplaceWith(
        "DsSearchField(value = value, onValueChange = onValueChange, placeholder = placeholder, clearDescription = clearDescription, modifier = modifier, onSearch = onSearch, containerColor = containerColor)"
    )
)
@Composable
fun DsPillSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    clearDescription: String,
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCardColor(),
    onSearch: () -> Unit
) {
    DsSearchField(
        value = value,
        onValueChange = onValueChange,
        placeholder = placeholder,
        clearDescription = clearDescription,
        modifier = modifier,
        onSearch = onSearch,
        containerColor = containerColor
    )
}

/**
 * Expandable search row for tight headers/toolbars: shows [collapsedContent] alongside a circular
 * search trigger when collapsed, and transitions via [AppMotion.Transitions.searchBarSwitch] into
 * the unified [DsSearchField] with a close trigger when expanded.
 */
@Composable
fun DsCollapsibleSearchBar(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    searchDescription: String,
    clearDescription: String,
    closeDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    floating: Boolean = false,
    containerColor: Color? = null,
    onSearch: (() -> Unit)? = null,
    collapsedContent: @Composable RowScope.() -> Unit = { Spacer(Modifier.weight(1f)) }
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val triggerFill = containerColor ?: dsGroupedCardColor()
    AnimatedContent(
        targetState = expanded,
        modifier = modifier.fillMaxWidth(),
        transitionSpec = {
            AppMotion.Transitions.searchBarSwitch(
                toSearch = targetState,
                reducedMotion = reducedMotion
            ) using SizeTransform(clip = false)
        },
        contentAlignment = Alignment.Center,
        label = "ds_collapsible_search_bar"
    ) { isExpanded ->
        if (isExpanded) {
            val focusRequester = remember { FocusRequester() }
            LaunchedEffect(Unit) { focusRequester.requestFocus() }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DsSearchField(
                    value = value,
                    onValueChange = onValueChange,
                    placeholder = placeholder,
                    clearDescription = clearDescription,
                    modifier = Modifier.weight(1f).focusRequester(focusRequester),
                    enabled = enabled,
                    onSearch = onSearch,
                    floating = floating,
                    containerColor = containerColor
                )
                DsCircleIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = closeDescription,
                    onClick = {
                        if (value.isNotEmpty()) onValueChange("")
                        onExpandedChange(false)
                    },
                    size = 44.dp,
                    iconSize = AgclioDesign.iconSizes.sm,
                    containerColor = triggerFill,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    separatedSurface = floating
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                collapsedContent()
                DsCircleIconButton(
                    icon = DsRoundedIcons.Search,
                    contentDescription = searchDescription,
                    onClick = { if (enabled) onExpandedChange(true) },
                    size = 44.dp,
                    iconSize = AgclioDesign.iconSizes.sm,
                    containerColor = triggerFill,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    separatedSurface = floating
                )
            }
        }
    }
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
