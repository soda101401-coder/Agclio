package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.LocalDarkWorkspaceUi
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.usesJellyPopupMotion
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.Shader
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
private fun dsFocusedFieldFill(fill: Color): Color =
    lerp(fill, MaterialTheme.colorScheme.onSurface, AgclioDesign.alpha.subtleBg)

@Composable
internal fun dsKeyboardFocusBorder(): Color =
    if (LocalInputModeManager.current.inputMode == InputMode.Touch) Color.Transparent
    else dsHighContrastFill()

/** Harmonized borderless recessed surface fill for standalone inputs, gently tinted with theme primary. */
@Composable
fun dsFieldContainerColor(): Color {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val base = if (isDark) colors.surfaceContainerLow else colors.surfaceContainerLowest
    return dsOpaqueInputSurface(lerp(base, colors.primary, if (isDark) 0.04f else 0.022f))
}

/** 统一无框凹槽输入框色板（iOS / Prism 风格）：平静圆角底槽，无聚焦白框、无底部发光横线，仅在错误态显示语义描边与底色。 */
@Composable
fun dsTextFieldColors(containerColor: Color = dsFieldContainerColor()): TextFieldColors {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val card = dsGroupedCardColor()
    val resolvedBase = if (containerColor == card) dsFieldContainerColor() else containerColor
    fun overBase(fill: Color): Color =
        if (resolvedBase.alpha == 1f && fill.alpha < 1f) fill.compositeOver(resolvedBase) else fill
    val focusedFill = overBase(lerp(resolvedBase, colors.primary, if (isDark) 0.07f else 0.038f))
    val errorFill = overBase(lerp(resolvedBase, colors.errorContainer, if (isDark) 0.22f else 0.18f))
    val text = dsReadableForeground(resolvedBase, colors.onSurface)
    val hint = dsReadableForeground(resolvedBase, colors.onSurfaceVariant)
    val disabledFill = overBase(if (isDark) {
        dsDisabledActionFill(resolvedBase, colors.surface, AgclioDesign.alpha.secondaryText)
    } else {
        lerp(resolvedBase, colors.onSurface, 0.04f)
    })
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
        focusedLeadingIconColor = dsReadableForeground(focusedFill, colors.primary, 3f),
        unfocusedLeadingIconColor = dsReadableForeground(resolvedBase, colors.onSurfaceVariant, 3f),
        focusedTrailingIconColor = dsReadableForeground(focusedFill, colors.primary, 3f),
        unfocusedTrailingIconColor = dsReadableForeground(resolvedBase, colors.onSurfaceVariant, 3f),
        focusedBorderColor = Color.Transparent,
        unfocusedBorderColor = Color.Transparent,
        disabledBorderColor = Color.Transparent,
        errorBorderColor = colors.error,
        cursorColor = dsReadableForeground(focusedFill, colors.primary, 3f),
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
    val isPill = shape == CircleShape
    val hasRestingFill = colors.unfocusedContainerColor.alpha > 0.001f
    val colorSpec = AppMotion.standardTween<Color>(AppMotion.Durations.FAST, AgclioDesign.reducedMotion)
    val floatSpec = AppMotion.standardTween<Float>(AppMotion.Durations.FAST, AgclioDesign.reducedMotion)
    val animatedFillState = animateColorAsState(targetValue = targetFill, animationSpec = colorSpec, label = "dsFieldFill")
    val errorOutlineColor = if (colors.errorIndicatorColor.alpha > 0.001f) {
        colors.errorIndicatorColor
    } else {
        MaterialTheme.colorScheme.error
    }
    val activeLineProgress by animateFloatAsState(
        targetValue = if (enabled && (isError || (focused && !hasRestingFill))) 1f else 0f,
        animationSpec = floatSpec,
        label = "dsFieldUnderline"
    )
    val activeLineColor by animateColorAsState(
        targetValue = if (isError || hasRestingFill) errorOutlineColor else MaterialTheme.colorScheme.primary,
        animationSpec = colorSpec,
        label = "dsFieldUnderlineColor"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (singleLine) 44.dp else 48.dp)
            .clip(shape)
            .drawBehind {
                val fillColor = animatedFillState.value
                if (fillColor.alpha > 0.001f) {
                    val outline = shape.createOutline(size, layoutDirection, this)
                    drawOutline(outline = outline, color = fillColor)
                }
                if (!isPill && activeLineProgress > 0.001f) {
                    val insetPx = 14.dp.toPx().coerceAtMost(size.width * 0.25f)
                    val maxWidth = (size.width - insetPx * 2f).coerceAtLeast(0f)
                    val currentWidth = maxWidth * activeLineProgress
                    val startX = (size.width - currentWidth) / 2f
                    val lineHeightPx = 2.dp.toPx()
                    drawRoundRect(
                        color = activeLineColor,
                        topLeft = Offset(startX, size.height - lineHeightPx),
                        size = Size(currentWidth, lineHeightPx),
                        cornerRadius = CornerRadius(lineHeightPx / 2f, lineHeightPx / 2f)
                    )
                }
            }
            .dsSubtleSpecularHighlight(
                shape = shape,
                enabled = isDark && hasRestingFill && enabled && !isError,
            )
            .padding(
                start = if (isPill) 14.dp else 12.dp,
                end = when {
                    trailingIcon != null -> 4.dp
                    isPill -> 14.dp
                    else -> 12.dp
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

/** 标准无框凹槽输入框（iOS / Prism 风格）：平静圆角底槽，无聚焦白框与底部横线，仅在错误态显示语义描边。 */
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
            val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
            val labelColor by animateColorAsState(
                targetValue = when {
                    !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled)
                    isError -> MaterialTheme.colorScheme.error
                    focused -> lerp(MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.primary, if (isDark) 0.65f else 0.78f)
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
                label = "dsTextFieldLabel"
            )
            Text(
                text = label,
                modifier = Modifier.padding(start = 2.dp).clearAndSetSemantics { },
                style = AgclioDesign.typography.rowSubtitle.copy(fontWeight = FontWeight.Medium),
                color = labelColor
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
                    shape = RoundedCornerShape(AgclioDesign.radii.md), colors = colors,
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
                shape = RoundedCornerShape(AgclioDesign.radii.md), colors = colors,
                placeholder = placeholder, textStyle = resolvedStyle,
                leadingIcon = null, trailingIcon = null, innerTextField = innerTextField
            )
        }
    )
}

/**
 * Unified 46.dp pill search bar across drawers, dialogs, settings pages, and floating headers.
 * All placements use the same translucent capsule and tactile treatment. Only floating fields
 * can sample a live backdrop: inset fields can themselves be part of that backdrop's source.
 * Touch focus lifts the fill; keyboard focus draws a crisp focus ring.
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
    floating: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val baseFill = dsGroupedCardColor()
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
    val materialStyle = ThemeManager.glassMaterialStyle
    val canvasBackground = dsGroupedCanvasColor()
    val isFloatingGlass = floating && dsMaterialHasBackdrop()
    val referenceFill = if (floating) {
        dsMaterialCardColor(animatedFill)
    } else {
        dsInsetMaterialFillColor(base = animatedFill, canvasBackground = canvasBackground, isDark = isDark)
    }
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
    val tactile = rememberDsTactileState(DsTactilePreset.CARD)
    val liquidFocusTint = if (isFloatingGlass && materialStyle == GlassMaterialStyle.LIQUID_GLASS && focused && enabled) {
        (if (isDark) Color.White else colors.primary).copy(alpha = if (isDark) 0.08f else 0.055f)
    } else {
        Color.Transparent
    }
    val pillSurfaceModifier = if (isFloatingGlass) {
        Modifier
            .dsFloatingControlElevation(shape = CircleShape, isDark = isDark, enabled = true)
            .dsMaterialBackdrop(
                shape = CircleShape,
                base = animatedFill,
                pressedScale = 1.015f,
                adaptiveLuminance = true,
                observePress = enabled,
            )
            .then(
                if (liquidFocusTint != Color.Transparent) Modifier.background(liquidFocusTint, CircleShape)
                else Modifier
            )
    } else if (floating) {
        Modifier
            .dsFloatingControlElevation(shape = CircleShape, isDark = isDark, enabled = true)
            .clip(CircleShape)
            .background(referenceFill)
            .dsSubtleSpecularHighlight(CircleShape, enabled = materialStyle != GlassMaterialStyle.SOLID)
    } else {
        Modifier.dsInsetMaterialSurface(
            shape = CircleShape,
            base = animatedFill,
            canvasBackground = canvasBackground,
            focused = focused && enabled,
        )
    }

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.dsTactilePointer(tactile, enabled = enabled),
        enabled = enabled,
        interactionSource = interaction,
        singleLine = true,
        textStyle = inputStyle,
        cursorBrush = SolidColor(cursorColor),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch?.invoke() }),
        decorationBox = { innerTextField ->
            Box(Modifier.fillMaxWidth().heightIn(min = 46.dp), contentAlignment = Alignment.Center) {
                // The shell is draw-only: input coordinates, cursor, selection and buttons stay fixed.
                Box(
                    Modifier.matchParentSize()
                        .dsTactileShell(tactile, CircleShape, enabled = enabled)
                        .then(pillSurfaceModifier)
                        .then(if (focusBorder == Color.Transparent) Modifier else Modifier.border(2.dp, focusBorder, CircleShape))
                )
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
                        .clip(CircleShape)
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
        }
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
    if (usesJellyPopupMotion(ThemeManager.popupMotionStyle, reducedMotion)) {
        DsJellyCollapsibleSearchBar(
            expanded = expanded,
            onExpandedChange = onExpandedChange,
            value = value,
            onValueChange = onValueChange,
            placeholder = placeholder,
            searchDescription = searchDescription,
            clearDescription = clearDescription,
            closeDescription = closeDescription,
            modifier = modifier,
            enabled = enabled,
            floating = floating,
            triggerFill = triggerFill,
            onSearch = onSearch,
            collapsedContent = collapsedContent,
        )
        return
    }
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
                    floating = floating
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

/**
 * JELLY-only single-capsule Container Transform search bar host.
 * Expands a single search pill smoothly from the right-hand trigger edge while fading and shifting
 * the collapsed header out, with a short mid-flight RenderEffect blur that clears to null at rest.
 *
 * @param triggerOnEnd true when the expanded close button sits on the trailing edge (e.g. drawer
 *   top bar); false when the expanded back button sits on the leading edge (e.g. file explorer /
 *   text reader top bar).
 */
@Composable
fun DsJellySearchBarHost(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    triggerOnEnd: Boolean = true,
    actionSlotSize: Dp = 44.dp,
    gap: Dp = AgclioDesign.spacing.sm,
    expandedRowPadding: PaddingValues = PaddingValues(0.dp),
    collapsedContent: @Composable () -> Unit,
    expandedField: @Composable (Modifier) -> Unit,
    expandedAction: @Composable () -> Unit,
    expandedAccessory: (@Composable () -> Unit)? = null,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val progress by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = if (reducedMotion) androidx.compose.animation.core.snap() else AppMotion.Springs.jellySearchMorph(),
        label = "ds_jelly_search_morph",
    )
    val clamped = progress.coerceIn(0f, 1f)
    val collapsedAlpha = (1f - clamped * 2.2f).coerceIn(0f, 1f)
    val actionAlpha = ((clamped - 0.35f) / 0.65f).coerceIn(0f, 1f)
    val fieldVisible = clamped > 0.02f || expanded
    val fieldAlpha = (clamped / 0.18f).coerceIn(0f, 1f)
    val inputPhase = ((clamped - 0.25f) / 0.75f).coerceIn(0f, 1f)
    val hasGlassBackdrop = dsMaterialHasBackdrop()

    Column(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (collapsedAlpha > 0.01f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            alpha = collapsedAlpha
                            translationX = -12.dp.toPx() * (1f - collapsedAlpha)
                        },
                ) {
                    collapsedContent()
                }
            }

            if (fieldVisible || actionAlpha > 0.01f) {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(expandedRowPadding)
                        .heightIn(min = 46.dp),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    if (fieldVisible) {
                        val expandedFieldWidth = (maxWidth - actionSlotSize - gap).coerceAtLeast(actionSlotSize)
                        val capsuleWidth = actionSlotSize + (expandedFieldWidth - actionSlotSize) * clamped
                        val endOffset = if (triggerOnEnd) (actionSlotSize + gap) * clamped else 0.dp
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .padding(end = endOffset)
                                .width(capsuleWidth)
                                .heightIn(min = 46.dp)
                                .graphicsLayer { alpha = fieldAlpha },
                            contentAlignment = Alignment.Center,
                        ) {
                            expandedField(
                                Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        val blurPx = if (!hasGlassBackdrop && clamped in 0.05f..0.85f) (1f - inputPhase) * 4.dp.toPx() else 0f
                                        renderEffect = if (blurPx >= 0.5f) {
                                            AndroidRenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP).asComposeRenderEffect()
                                        } else null
                                    }
                            )
                        }
                    }

                    if (actionAlpha > 0.01f) {
                        Box(
                            modifier = Modifier
                                .align(if (triggerOnEnd) Alignment.CenterEnd else Alignment.CenterStart)
                                .graphicsLayer {
                                    alpha = actionAlpha
                                    val s = 0.6f + 0.4f * actionAlpha
                                    scaleX = s
                                    scaleY = s
                                    rotationZ = (if (triggerOnEnd) -45f else 45f) * (1f - actionAlpha)
                                },
                        ) {
                            expandedAction()
                        }
                    }
                }
            }
        }

        if (expandedAccessory != null) {
            AnimatedVisibility(
                visible = expanded,
                enter = AppMotion.Transitions.selectionEnter(reducedMotion),
                exit = AppMotion.Transitions.selectionExit(reducedMotion),
            ) {
                expandedAccessory()
            }
        }
    }
}

/** JELLY-only single-capsule Container Transform search bar: circle trigger <-> wide search pill. */
@Composable
private fun DsJellyCollapsibleSearchBar(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    searchDescription: String,
    clearDescription: String,
    closeDescription: String,
    modifier: Modifier,
    enabled: Boolean,
    floating: Boolean,
    triggerFill: Color,
    onSearch: (() -> Unit)?,
    collapsedContent: @Composable RowScope.() -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    val gap = AgclioDesign.spacing.sm
    val buttonSize = 44.dp
    DsJellySearchBarHost(
        expanded = expanded,
        modifier = modifier,
        triggerOnEnd = true,
        actionSlotSize = buttonSize,
        gap = gap,
        collapsedContent = {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                horizontalArrangement = Arrangement.spacedBy(gap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                collapsedContent()
                DsCircleIconButton(
                    icon = DsRoundedIcons.Search,
                    contentDescription = searchDescription,
                    onClick = { if (enabled) onExpandedChange(true) },
                    size = buttonSize,
                    iconSize = AgclioDesign.iconSizes.sm,
                    containerColor = triggerFill,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    separatedSurface = floating,
                )
            }
        },
        expandedField = { fieldModifier ->
            LaunchedEffect(expanded) {
                if (expanded) focusRequester.requestFocus()
            }
            DsSearchField(
                value = value,
                onValueChange = onValueChange,
                placeholder = placeholder,
                clearDescription = clearDescription,
                modifier = fieldModifier.focusRequester(focusRequester),
                enabled = enabled && expanded,
                onSearch = onSearch,
                floating = floating,
            )
        },
        expandedAction = {
            DsCircleIconButton(
                icon = DsRoundedIcons.Close,
                contentDescription = closeDescription,
                onClick = {
                    if (value.isNotEmpty()) onValueChange("")
                    onExpandedChange(false)
                },
                size = buttonSize,
                iconSize = AgclioDesign.iconSizes.sm,
                containerColor = triggerFill,
                contentColor = MaterialTheme.colorScheme.onSurface,
                separatedSurface = floating,
            )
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
                focused = focused,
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
