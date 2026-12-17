package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalDarkWorkspaceUi
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * 无框分组表单容器（iOS Inset-Grouped 风格）：
 * 配合 [DsFormFieldRow] / [DsPasswordFormFieldRow] 使用，多行短字段/数值/链接/密钥收进同一张无描边圆角卡内，
 * 行间只用平静细横线分隔，圆角与 [DsGroupedCard] / [DsSettingsGroup] 严格对齐。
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
    return if (isDark) colors.surfaceContainerHigh else colors.surfaceContainerLowest
}

/**
 * 标准无框横线表单行（左标签 + 右输入 + 平静细横线分隔）：
 * 适用于名称、地址、端口、超时、数量、密钥等紧凑单行字段。
 * 聚焦时不画四边方框、不高亮整行底色、不点亮分隔线，仅靠清晰光标反馈；标签宽度受控，避免挤压右侧输入区。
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
    trailingIcon: (@Composable () -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val interaction = remember { MutableInteractionSource() }
    val colorSpec = AppMotion.standardTween<Color>(AppMotion.Durations.FAST, AgclioDesign.reducedMotion)

    val rowBg by animateColorAsState(
        targetValue = if (isError) {
            colors.errorContainer.copy(alpha = if (isDark) 0.18f else 0.14f)
        } else {
            Color.Transparent
        },
        animationSpec = colorSpec,
        label = "ds_form_row_bg"
    )
    val labelColor = when {
        !enabled -> colors.onSurface.copy(alpha = AgclioDesign.alpha.disabled)
        isError -> colors.error
        else -> colors.onSurface
    }
    val textColor = when {
        !enabled -> colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled)
        isError -> colors.error
        else -> colors.onSurface
    }
    val placeholderColor = colors.onSurfaceVariant.copy(alpha = if (enabled) 0.68f else AgclioDesign.alpha.disabled)
    val cursorColor = if (isError) colors.error else dsHighContrastFill()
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
                    .heightIn(min = 50.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = label,
                    modifier = Modifier
                        .widthIn(max = labelMaxWidth)
                        .padding(vertical = 10.dp),
                    style = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Medium),
                    color = labelColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = label },
                    enabled = enabled,
                    readOnly = readOnly,
                    singleLine = true,
                    textStyle = inputStyle,
                    keyboardOptions = keyboardOptions,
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
                if (trailingIcon != null) {
                    CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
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
                modifier = Modifier.padding(
                    start = AgclioDesign.spacing.md,
                    end = AgclioDesign.spacing.md,
                    bottom = AgclioDesign.spacing.sm
                )
            )
        }
        if (showDivider) {
            val dividerColor = if (isError) {
                colors.error.copy(alpha = 0.55f)
            } else {
                colors.outlineVariant.copy(alpha = if (isDark) 0.42f else 0.55f)
            }
            DsHairlineDivider(
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
                color = dividerColor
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
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default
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
