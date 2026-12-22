package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalDarkWorkspaceUi
import ai.antigem.theme.isAppInDarkTheme
import android.graphics.Shader
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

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
    val progressState = animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = if (reducedMotion) androidx.compose.animation.core.snap() else AppMotion.Springs.jellySearchMorph(),
        label = "ds_jelly_search_morph",
    )
    val isMorphing by remember(progressState, expanded) {
        derivedStateOf {
            val p = progressState.value
            if (expanded) p < 0.999f else p > 0.001f
        }
    }
    DsRouteMotionToken(active = isMorphing, kind = DsRouteMotionKind.Gesture)

    val showCollapsed by remember(progressState) {
        derivedStateOf {
            val clamped = progressState.value.coerceIn(0f, 1f)
            (1f - clamped * 2.2f) > 0.01f
        }
    }
    val showField by remember(progressState, expanded) {
        derivedStateOf {
            expanded || progressState.value.coerceIn(0f, 1f) > 0.02f
        }
    }
    val showAction by remember(progressState) {
        derivedStateOf {
            val clamped = progressState.value.coerceIn(0f, 1f)
            ((clamped - 0.35f) / 0.65f) > 0.01f
        }
    }
    val hasGlassBackdrop = dsMaterialHasBackdrop()
    val blurCache = remember { mutableMapOf<Int, RenderEffect>() }

    Column(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (showCollapsed) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            val clamped = progressState.value.coerceIn(0f, 1f)
                            val collapsedAlpha = (1f - clamped * 2.2f).coerceIn(0f, 1f)
                            alpha = collapsedAlpha
                            translationX = -12.dp.toPx() * (1f - collapsedAlpha)
                        },
                ) {
                    collapsedContent()
                }
            }

            if (showField || showAction) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(expandedRowPadding)
                        .heightIn(min = 46.dp),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    if (showField) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .layout { measurable, constraints ->
                                    val clamped = progressState.value.coerceIn(0f, 1f)
                                    val slotPx = actionSlotSize.toPx()
                                    val gapPx = gap.toPx()
                                    val maxW = constraints.maxWidth.toFloat()
                                    val expandedFieldW = (maxW - slotPx - gapPx).coerceAtLeast(slotPx)
                                    val capsuleW = (slotPx + (expandedFieldW - slotPx) * clamped)
                                        .roundToInt()
                                        .coerceAtLeast(0)
                                    val endOffsetPx = if (triggerOnEnd) {
                                        ((slotPx + gapPx) * clamped).roundToInt()
                                    } else {
                                        0
                                    }
                                    val minH = 46.dp.roundToPx().coerceIn(constraints.minHeight, constraints.maxHeight)
                                    val placeable = measurable.measure(
                                        constraints.copy(
                                            minWidth = capsuleW,
                                            maxWidth = capsuleW,
                                            minHeight = minH,
                                        ),
                                    )
                                    layout((placeable.width + endOffsetPx).coerceAtLeast(0), placeable.height) {
                                        placeable.placeRelative(0, 0)
                                    }
                                }
                                .graphicsLayer {
                                    val clamped = progressState.value.coerceIn(0f, 1f)
                                    alpha = (clamped / 0.18f).coerceIn(0f, 1f)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            expandedField(
                                Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        val clamped = progressState.value.coerceIn(0f, 1f)
                                        val inputPhase = ((clamped - 0.25f) / 0.75f).coerceIn(0f, 1f)
                                        val blurPx = if (!hasGlassBackdrop && clamped in 0.05f..0.85f) {
                                            (1f - inputPhase) * 4.dp.toPx()
                                        } else {
                                            0f
                                        }
                                        renderEffect = dsCachedBlurEffect(
                                            cache = blurCache,
                                            rawBlurPx = blurPx,
                                            tileMode = Shader.TileMode.CLAMP,
                                        )
                                    }
                            )
                        }
                    }

                    if (showAction) {
                        Box(
                            modifier = Modifier
                                .align(if (triggerOnEnd) Alignment.CenterEnd else Alignment.CenterStart)
                                .graphicsLayer {
                                    val clamped = progressState.value.coerceIn(0f, 1f)
                                    val actionAlpha = ((clamped - 0.35f) / 0.65f).coerceIn(0f, 1f)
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
