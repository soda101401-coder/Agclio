package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalDarkWorkspaceUi
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * 无框分组表单容器（iOS / FlClash Inset-Grouped 风格）：
 * 配合 [DsFormFieldRow] / [DsPasswordFormFieldRow] 使用，多行短字段/数值/链接/密钥收进同一张无描边圆角卡内，
 * 表面融入低饱和主题色调，行间用缩进细横线分隔并承载聚焦/校验语义反馈。
 */
@Composable
fun DsFormGroup(
    modifier: Modifier = Modifier,
    containerColor: Color = dsFormGroupColor(),
    content: @Composable ColumnScope.() -> Unit
) {
    val contentColor = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurface)
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(AgclioDesign.radii.cardGroup))
                .background(containerColor),
            content = content
        )
    }
}

@Composable
fun dsFormGroupColor(): Color {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val base = if (isDark) colors.surfaceContainerHigh else colors.surfaceContainerLowest
    return dsOpaqueInputSurface(base)
}

@Composable
internal fun dsOpaqueInputSurface(fill: Color): Color {
    if (fill.alpha == 1f) return fill
    val colors = MaterialTheme.colorScheme
    val dark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val surface = colors.surface.compositeOver(if (dark) Color.Black else Color.White)
    return fill.compositeOver(dsTonalActionFill(surface, colors.onSurface, lightweight = true))
}

/**
 * 标准无框横线表单行（左标签 + 右输入）：适用于端口、超时、数量等分组内的短字段。
 * 单行或末行保留短输入线，聚焦和校验仍由原有缩进强调线、主题光标和标签反馈。
 */
@Composable
fun DsFormFieldRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    unit: String? = null,
    supportingText: String? = null,
    isError: Boolean = false,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    showDivider: Boolean = true,
    textAlign: TextAlign = TextAlign.End,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailingIcon: (@Composable () -> Unit)? = null,
    digitsOnly: Boolean = false,
    isUrl: Boolean = false,
    maxLength: Int? = null,
    imeAction: ImeAction = ImeAction.Default,
    required: Boolean = false,
    isValid: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val colorSpec = AppMotion.standardTween<Color>(AppMotion.Durations.FAST, AgclioDesign.reducedMotion)
    val floatSpec = AppMotion.standardTween<Float>(AppMotion.Durations.FAST, AgclioDesign.reducedMotion)
    val hairlineDp = AgclioDesign.borders.hairline
    val successColor = AppColors.current.success

    val rowBg by animateColorAsState(
        targetValue = when {
            isError -> colors.error.copy(alpha = if (isDark) 0.10f else 0.07f)
            focused && enabled -> colors.onSurface.copy(alpha = if (isDark) 0.05f else 0.035f)
            else -> Color.Transparent
        },
        animationSpec = colorSpec,
        label = "ds_form_row_bg"
    )
    val labelColor by animateColorAsState(
        targetValue = when {
            !enabled -> colors.onSurface.copy(alpha = AgclioDesign.alpha.disabled)
            isError -> colors.error
            focused -> lerp(colors.onSurface, colors.primary, if (isDark) 0.52f else 0.65f)
            else -> colors.onSurface
        },
        animationSpec = colorSpec,
        label = "ds_form_row_label"
    )
    val textColor = when {
        !enabled -> colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled)
        isError -> colors.error
        else -> colors.onSurface
    }
    val placeholderColor = when {
        !enabled -> colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled)
        required && !isError -> lerp(
            colors.onSurfaceVariant,
            colors.primary,
            if (isDark) 0.24f else 0.30f
        ).copy(alpha = 0.82f)
        else -> colors.onSurfaceVariant.copy(alpha = 0.68f)
    }
    val cursorColor = if (isError) colors.error else colors.primary
    val trailingTint by animateColorAsState(
        targetValue = when {
            !enabled -> colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled)
            isError -> colors.error
            focused -> colors.primary
            else -> colors.onSurfaceVariant
        },
        animationSpec = colorSpec,
        label = "ds_form_row_trailing"
    )
    val baseDividerColor = lerp(colors.outlineVariant, colors.primary, 0.14f)
        .copy(alpha = if (isDark) 0.38f else 0.48f)
    val hasActiveLine = enabled && (isError || focused || isValid)
    val activeLineProgress by animateFloatAsState(
        targetValue = if (hasActiveLine) 1f else 0f,
        animationSpec = floatSpec,
        label = "ds_form_row_line_progress"
    )
    val activeLineEndColor by animateColorAsState(
        targetValue = when {
            isError -> colors.error
            focused -> colors.primary
            isValid -> successColor.copy(alpha = if (isDark) 0.68f else 0.60f)
            else -> colors.primary
        },
        animationSpec = colorSpec,
        label = "ds_form_row_line_end"
    )
    val activeLineStartColor = colors.primary.copy(alpha = if (isDark) 0.32f else 0.28f)
    val inputStyle = AgclioDesign.typography.rowTitle.copy(
        fontWeight = FontWeight.Normal,
        color = textColor,
        textAlign = textAlign
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(rowBg)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = AgclioDesign.spacing.md,
                    end = if (trailingIcon != null) 4.dp else AgclioDesign.spacing.md
                )
        ) {
            val labelMaxWidth = maxWidth * 0.46f
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier
                        .widthIn(max = labelMaxWidth)
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = label,
                        modifier = Modifier.weight(1f, fill = false),
                        style = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Medium),
                        color = labelColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (required) {
                        val dotColor = when {
                            isError -> colors.error
                            isValid -> successColor
                            else -> colors.primary.copy(alpha = 0.9f)
                        }
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                    }
                }
                val resolvedKeyboardOptions = remember(keyboardOptions, digitsOnly, isUrl, imeAction) {
                    val base = when {
                        keyboardOptions != KeyboardOptions.Default -> keyboardOptions
                        digitsOnly -> KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            autoCorrectEnabled = false,
                        )
                        isUrl -> KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            autoCorrectEnabled = false,
                        )
                        else -> KeyboardOptions.Default
                    }
                    if (imeAction != ImeAction.Default && (base.imeAction == ImeAction.Unspecified || base.imeAction == ImeAction.Default)) {
                        base.copy(imeAction = imeAction)
                    } else base
                }
                BasicTextField(
                    value = value,
                    onValueChange = { raw ->
                        var next = if (digitsOnly) raw.filter(Char::isDigit) else raw
                        if (maxLength != null && maxLength > 0 && next.length > maxLength) {
                            next = next.take(maxLength)
                        }
                        onValueChange(next)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .then(if (showDivider) Modifier else Modifier.drawBehind {
                            val alpha = baseDividerColor.alpha * (1f - activeLineProgress).coerceIn(0f, 1f)
                            if (alpha > 0.001f) {
                                val width = hairlineDp.toPx()
                                val y = size.height - width / 2f
                                drawLine(baseDividerColor.copy(alpha = alpha), Offset(0f, y), Offset(size.width, y), width)
                            }
                        })
                        .semantics { contentDescription = label },
                    enabled = enabled,
                    readOnly = readOnly,
                    singleLine = true,
                    textStyle = inputStyle,
                    keyboardOptions = resolvedKeyboardOptions,
                    keyboardActions = keyboardActions,
                    visualTransformation = visualTransformation,
                    interactionSource = interaction,
                    cursorBrush = SolidColor(cursorColor),
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp),
                            contentAlignment = if (textAlign == TextAlign.End) Alignment.CenterEnd else Alignment.CenterStart
                        ) {
                            if (value.isEmpty() && !placeholder.isNullOrEmpty()) {
                                Text(
                                    text = placeholder,
                                    style = inputStyle,
                                    color = placeholderColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            innerTextField()
                        }
                    }
                )
                if (!unit.isNullOrBlank()) {
                    Text(
                        text = unit,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = colors.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                if (enabled && (isError || isValid)) {
                    Icon(
                        imageVector = if (isError) DsRoundedIcons.Error else DsRoundedIcons.Check,
                        contentDescription = null,
                        tint = if (isError) colors.error else successColor,
                        modifier = Modifier.size(16.dp)
                    )
                }
                if (trailingIcon != null) {
                    CompositionLocalProvider(LocalContentColor provides trailingTint) {
                        trailingIcon()
                    }
                }
            }
        }
        if (!supportingText.isNullOrBlank()) {
            Text(
                text = supportingText,
                style = AgclioDesign.typography.rowSubtitle,
                color = if (isError) colors.error else colors.onSurfaceVariant,
                textAlign = textAlign,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = AgclioDesign.spacing.md,
                        end = AgclioDesign.spacing.md,
                        bottom = AgclioDesign.spacing.sm
                    )
            )
        }
        if (showDivider || activeLineProgress > 0.001f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.md)
                    .height(1.5.dp)
                    .drawBehind {
                        if (showDivider) {
                            val hairlinePx = hairlineDp.toPx()
                            val y = size.height - hairlinePx / 2f
                            drawLine(
                                color = baseDividerColor,
                                start = Offset(0f, y),
                                end = Offset(size.width, y),
                                strokeWidth = hairlinePx
                            )
                        }
                        if (activeLineProgress > 0.001f) {
                            val activePx = 1.5.dp.toPx()
                            val halfWidth = (size.width * activeLineProgress) / 2f
                            val centerX = size.width / 2f
                            val y = size.height - activePx / 2f
                            val start = Offset(centerX - halfWidth, y)
                            val end = Offset(centerX + halfWidth, y)
                            if (isError || (!focused && isValid)) {
                                drawLine(
                                    color = activeLineEndColor,
                                    start = start,
                                    end = end,
                                    strokeWidth = activePx
                                )
                            } else {
                                drawLine(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(activeLineStartColor, activeLineEndColor),
                                        startX = start.x,
                                        endX = end.x
                                    ),
                                    start = start,
                                    end = end,
                                    strokeWidth = activePx
                                )
                            }
                        }
                    }
            )
        }
    }
}

/** 密码/密钥专用无框横线表单行，默认隐藏明文并内置可见性切换按钮。 */
@Composable
fun DsPasswordFormFieldRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    showDescription: String,
    hideDescription: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    supportingText: String? = null,
    isError: Boolean = false,
    enabled: Boolean = true,
    showDivider: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions(
        keyboardType = KeyboardType.Password,
        autoCorrectEnabled = false,
    ),
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    maxLength: Int? = null,
    imeAction: ImeAction = ImeAction.Default,
    required: Boolean = false,
    isValid: Boolean = false
) {
    var revealed by remember { mutableStateOf(false) }
    DsFormFieldRow(
        label = label,
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        placeholder = placeholder,
        supportingText = supportingText,
        isError = isError,
        enabled = enabled,
        showDivider = showDivider,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        maxLength = maxLength,
        imeAction = imeAction,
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
        },
        required = required,
        isValid = isValid
    )
}
