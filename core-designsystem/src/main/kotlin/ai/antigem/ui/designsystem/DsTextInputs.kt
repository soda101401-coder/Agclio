package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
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
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalFocusManager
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
internal fun dsFocusedFieldFill(fill: Color): Color =
    lerp(fill, MaterialTheme.colorScheme.onSurface, AgclioDesign.alpha.subtleBg)

@Composable
internal fun dsKeyboardFocusBorder(): Color =
    if (LocalInputModeManager.current.inputMode == InputMode.Touch) Color.Transparent
    else dsHighContrastFill()

/** Neutral borderless surface fill for standalone inputs, matching the active surface hierarchy without accent wash. */
@Composable
fun dsFieldContainerColor(): Color {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val base = if (isDark) colors.surfaceContainerHigh else colors.surfaceContainer
    return dsOpaqueInputSurface(base)
}

/** 统一柔和填充圆角输入框色板：平静底槽 + 轻描边，聚焦时平滑过渡为主色描边，错误态呈现语义描边与底色。 */
@Composable
fun dsTextFieldColors(containerColor: Color = dsFieldContainerColor()): TextFieldColors {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val card = dsGroupedCardColor()
    val resolvedBase = if (containerColor == card) dsFieldContainerColor() else containerColor
    val hasFill = resolvedBase.alpha > 0.001f
    fun overBase(fill: Color): Color =
        if (resolvedBase.alpha == 1f && fill.alpha < 1f) fill.compositeOver(resolvedBase) else fill
    val focusedFill = if (hasFill) {
        overBase(
            if (isDark) lerp(resolvedBase, colors.onSurface, 0.045f)
            else lerp(resolvedBase, colors.surface, 0.55f)
        )
    } else resolvedBase
    val errorFill = overBase(lerp(resolvedBase, colors.errorContainer, if (isDark) 0.22f else 0.18f))
    val text = dsReadableForeground(resolvedBase, colors.onSurface)
    val hint = dsReadableForeground(resolvedBase, colors.onSurfaceVariant)
    val disabledFill = overBase(if (isDark) {
        dsDisabledActionFill(resolvedBase, colors.surface, AgclioDesign.alpha.secondaryText)
    } else {
        lerp(resolvedBase, colors.onSurface, 0.04f)
    })
    val disabledText = dsReadableForeground(disabledFill, colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled), 3f)
    val restingBorder = if (hasFill) {
        colors.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.72f)
    } else Color.Transparent
    val focusedBorder = if (hasFill) {
        dsReadableForeground(focusedFill, colors.primary, 3f)
    } else Color.Transparent
    val disabledBorder = if (hasFill) {
        colors.outlineVariant.copy(alpha = if (isDark) 0.25f else 0.35f)
    } else Color.Transparent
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
        focusedBorderColor = focusedBorder,
        unfocusedBorderColor = restingBorder,
        disabledBorderColor = disabledBorder,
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
    val isPill = shape == CircleShape
    val hasRestingFill = colors.unfocusedContainerColor.alpha > 0.001f
    val colorSpec = AppMotion.standardTween<Color>(AppMotion.Durations.FAST, AgclioDesign.reducedMotion)
    val floatSpec = AppMotion.standardTween<Float>(AppMotion.Durations.FAST, AgclioDesign.reducedMotion)
    val dpSpec = AppMotion.standardTween<Dp>(AppMotion.Durations.FAST, AgclioDesign.reducedMotion)
    val animatedFillState = animateColorAsState(targetValue = targetFill, animationSpec = colorSpec, label = "dsFieldFill")
    val errorOutlineColor = if (colors.errorIndicatorColor.alpha > 0.001f) {
        colors.errorIndicatorColor
    } else {
        MaterialTheme.colorScheme.error
    }
    val focusedOutlineColor = if (colors.focusedIndicatorColor.alpha > 0.001f) {
        colors.focusedIndicatorColor
    } else {
        MaterialTheme.colorScheme.primary
    }
    val targetOutlineColor = when {
        !hasRestingFill -> Color.Transparent
        !enabled -> colors.disabledIndicatorColor
        isError -> errorOutlineColor
        focused -> focusedOutlineColor
        else -> colors.unfocusedIndicatorColor
    }
    val animatedOutlineColor by animateColorAsState(
        targetValue = targetOutlineColor,
        animationSpec = colorSpec,
        label = "dsFieldOutlineColor"
    )
    val animatedOutlineWidth by animateDpAsState(
        targetValue = if (hasRestingFill && enabled && (focused || isError)) 1.5.dp else 1.dp,
        animationSpec = dpSpec,
        label = "dsFieldOutlineWidth"
    )
    val activeLineProgress by animateFloatAsState(
        targetValue = if (!hasRestingFill && enabled && (isError || focused)) 1f else 0f,
        animationSpec = floatSpec,
        label = "dsFieldUnderline"
    )
    val activeLineColor by animateColorAsState(
        targetValue = if (isError) errorOutlineColor else MaterialTheme.colorScheme.primary,
        animationSpec = colorSpec,
        label = "dsFieldUnderlineColor"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (hasRestingFill && !isPill) {
                if (singleLine) 46.dp else 52.dp
            } else {
                if (singleLine) 44.dp else 48.dp
            })
            .clip(shape)
            .drawBehind {
                val fillColor = animatedFillState.value
                if (fillColor.alpha > 0.001f) {
                    val outline = shape.createOutline(size, layoutDirection, this)
                    drawOutline(outline = outline, color = fillColor)
                }
                if (!isPill && !hasRestingFill && activeLineProgress > 0.001f) {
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
            .then(
                if (hasRestingFill && animatedOutlineColor.alpha > 0.001f) {
                    Modifier.border(width = animatedOutlineWidth, color = animatedOutlineColor, shape = shape)
                } else {
                    Modifier
                }
            )
            .padding(
                start = if (isPill || hasRestingFill) 14.dp else 12.dp,
                end = when {
                    trailingIcon != null -> 4.dp
                    isPill || hasRestingFill -> 14.dp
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

/** 标准柔和填充圆角输入框：顶部标签 + 轻描边底槽，聚焦时呈现主色描边环，错误态呈现语义描边。 */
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
    shape: Shape = DsSquircleShape(AgclioDesign.radii.md),
    colors: TextFieldColors = dsTextFieldColors(),
    showLabel: Boolean = true,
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
        if (showLabel && label != null) {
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
                    shape = DsSquircleShape(AgclioDesign.radii.md), colors = colors,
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
                shape = DsSquircleShape(AgclioDesign.radii.md), colors = colors,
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
    floating: Boolean = false,
    showAdjacentClose: Boolean = false,
    onAdjacentClose: (() -> Unit)? = null,
    adjacentCloseGap: Dp = 12.dp
) {
    val morphTactile = LocalDsJellySearchBody.current
    val morphBody = morphTactile != null
    val visualEnabled = enabled || morphBody
    val displayedValue = if (morphBody) {
        var lastEditableValue by remember { mutableStateOf(value) }
        if (enabled) SideEffect { lastEditableValue = value }
        searchMorphDisplayValue(value, lastEditableValue, enabled)
    } else value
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
        !visualEnabled -> disabledFill
        // Floating search pills stay bright like adjacent floating icon buttons instead of darkening into the canvas.
        focused && !floating -> dsFocusedFieldFill(baseFill)
        else -> baseFill
    }
    val animatedFill by animateColorAsState(
        targetValue = targetFill,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
        label = "dsSearchFieldFill"
    )
    val focusBorder = if (focused && enabled) dsKeyboardFocusBorder() else Color.Transparent
    val canvasBackground = dsGroupedCanvasColor()
    val isFloatingGlass = floating && dsMaterialHasBackdrop()
    val referenceFill = if (floating) {
        animatedFill
    } else {
        dsInsetMaterialFillColor(base = animatedFill, canvasBackground = canvasBackground, isDark = isDark)
    }
    val textColor = if (visualEnabled) {
        dsReadableForeground(referenceFill, colors.onSurface)
    } else {
        dsReadableForeground(disabledFill, colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled), 3f)
    }
    val mutedColor = if (visualEnabled) {
        dsReadableForeground(referenceFill, colors.onSurfaceVariant)
    } else {
        textColor
    }
    val cursorColor = dsReadableForeground(referenceFill, dsHighContrastFill(), 3f)
    val inputStyle = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Normal, color = textColor)
    val tactile = morphTactile ?: rememberDsTactileState(DsTactilePreset.CARD)
    val pillSurfaceModifier = if (isFloatingGlass) {
        Modifier
            .dsFloatingControlElevation(shape = CircleShape, isDark = isDark, enabled = true)
            .dsMaterialBackdrop(
                shape = CircleShape,
                base = animatedFill,
                pressedScale = 1.015f,
                adaptiveLuminance = false,
                observePress = enabled,
            )
    } else if (floating) {
        Modifier
            .dsFloatingControlElevation(shape = CircleShape, isDark = isDark, enabled = true)
            .clip(CircleShape)
            .background(referenceFill)
            .dsSurfaceInnerRim(shape = CircleShape, tier = DsSurfaceRimTier.FLOATING, enabled = true)
    } else {
        Modifier.dsInsetMaterialSurface(
            shape = CircleShape,
            base = animatedFill,
            canvasBackground = canvasBackground,
        )
    }

    val focusManager = LocalFocusManager.current
    val layoutDirection = LocalLayoutDirection.current
    val reducedMotion = AgclioDesign.reducedMotion
    val adjacentActive = showAdjacentClose && (focused || value.isNotEmpty())
    val adjacentProgress by animateFloatAsState(
        targetValue = if (adjacentActive) 1f else 0f,
        animationSpec = when {
            reducedMotion -> snap()
            adjacentActive -> AppMotion.Springs.searchCancelLink()
            else -> AppMotion.Springs.searchCancelClose()
        },
        label = "dsSearchAdjacentClose",
    )
    val grown = adjacentProgress.coerceAtLeast(0f)
    val slotSize = 46.dp
    val fieldEndPadding = if (showAdjacentClose) (slotSize + adjacentCloseGap) * grown.coerceAtMost(1.06f) else 0.dp
    val showInlineClear = displayedValue.isNotEmpty() && !showAdjacentClose
    val pillField: @Composable (Modifier) -> Unit = { fieldMod ->
        BasicTextField(
            value = displayedValue,
            onValueChange = { if (enabled) onValueChange(it) },
            modifier = fieldMod.dsTactilePointer(tactile, enabled = enabled),
            enabled = enabled,
            interactionSource = interaction,
            singleLine = true,
            textStyle = inputStyle,
            cursorBrush = SolidColor(cursorColor),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearch?.invoke() }),
            decorationBox = { innerTextField ->
                Box(Modifier.fillMaxWidth().heightIn(min = slotSize), contentAlignment = Alignment.Center) {
                    if (!morphBody) {
                        Box(
                            Modifier.matchParentSize()
                                .dsTactileShell(tactile, CircleShape, enabled = enabled)
                                .then(pillSurfaceModifier)
                                .then(if (focusBorder == Color.Transparent) Modifier else Modifier.border(2.dp, focusBorder, CircleShape))
                        )
                    } else if (focusBorder != Color.Transparent) {
                        Box(Modifier.matchParentSize().border(2.dp, focusBorder, CircleShape))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = slotSize)
                            .clip(CircleShape)
                            .padding(start = 14.dp, end = if (showInlineClear) 4.dp else 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (morphBody) Spacer(Modifier.size(20.dp)) else Icon(
                            imageVector = DsRoundedIcons.Search,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = if (focused && enabled) textColor else mutedColor
                        )
                        Box(
                            modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (displayedValue.isEmpty()) {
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
                        if (showInlineClear) {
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
    if (!showAdjacentClose) {
        pillField(modifier)
        return
    }
    val closeAlpha = ((adjacentProgress - 0.5f) / 0.4f).coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = slotSize)
            .drawBehind {
                if (!reducedMotion && adjacentProgress in 0.08f..0.92f) {
                    val slotPx = slotSize.toPx()
                    val gapPx = adjacentCloseGap.toPx()
                    val r = slotPx * 0.5f
                    val pillRight = size.width - (slotPx + gapPx) * grown.coerceAtMost(1.06f)
                    val circleLeft = size.width - slotPx + (slotPx * 0.5f) * (1f - adjacentProgress)
                    val dist = (circleLeft - pillRight).coerceAtLeast(0f)
                    val maxBridge = slotPx * 0.48f
                    if (dist < maxBridge) {
                        val t = (1f - dist / maxBridge).coerceIn(0f, 1f)
                        val pinch = r * (0.35f + 0.52f * t)
                        val midX = (pillRight + circleLeft) * 0.5f
                        val cy = size.height * 0.5f
                        val neck = Path().apply {
                            moveTo((pillRight - r * 0.55f).coerceAtLeast(0f), cy - r * 0.88f)
                            quadraticTo(midX, cy - pinch, (circleLeft + r * 0.55f).coerceAtMost(size.width), cy - r * 0.88f)
                            lineTo((circleLeft + r * 0.55f).coerceAtMost(size.width), cy + r * 0.88f)
                            quadraticTo(midX, cy + pinch, (pillRight - r * 0.55f).coerceAtLeast(0f), cy + r * 0.88f)
                            close()
                        }
                        drawPath(neck, color = referenceFill.copy(alpha = referenceFill.alpha * t))
                    }
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        pillField(Modifier.fillMaxWidth().padding(end = fieldEndPadding))
        if (grown > 0.01f) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .size(slotSize)
                    .graphicsLayer {
                        val rtlSign = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
                        translationX = rtlSign * (slotSize.toPx() * 0.5f) * (1f - adjacentProgress)
                        scaleX = grown
                        scaleY = grown
                        alpha = closeAlpha
                        transformOrigin = TransformOrigin(0f, 0.5f)
                    }
                    .then(if (!adjacentActive) Modifier.clearAndSetSemantics {} else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .then(pillSurfaceModifier)
                )
                DsIconButton(
                    icon = DsRoundedIcons.Close,
                    label = clearDescription,
                    onClick = {
                        if (onAdjacentClose != null) {
                            onAdjacentClose()
                        } else {
                            onValueChange("")
                            focusManager.clearFocus()
                        }
                    },
                    enabled = adjacentActive && enabled,
                    modifier = Modifier.fillMaxSize(),
                    tint = textColor,
                    iconSize = 20.dp,
                )
            }
        }
    }
}

