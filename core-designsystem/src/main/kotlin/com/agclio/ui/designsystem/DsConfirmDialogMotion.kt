package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.Ios27Motion
import com.agclio.theme.DsElevatedSurfaceTheme
import com.agclio.theme.DsSurfaceLevel
import com.agclio.theme.LocalSurfaceLevel
import com.agclio.theme.isAppInDarkTheme
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.launch

/**
 * Shared iOS 27 (`prism_ui/lib/dialog.dart`) confirmation dialog implementation.
 *
 * - Enter: critically damped spring (`k = 522.35`, `zeta = 1.0`) scaling `1.20 -> 1.0` with fade-in.
 * - Exit: pure fade-out using the same critically damped spring with ZERO scaling.
 * - Surface: `34dp` continuous-style rounded container wrapped in whole-dialog [dsElasticPress].
 * - Buttons: `48dp` capsule buttons whose pressed state softens fill toward 40% without shrinking.
 */
@Composable
internal fun DsConfirmDialogImpl(
    title: String,
    confirmLabel: String,
    dismissLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    message: String? = null,
    destructive: Boolean = false,
    confirmEnabled: Boolean = true,
    properties: DialogProperties = DialogProperties(),
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val darkTheme = isAppInDarkTheme()
    val cardColor = dsGroupedCardColor()
    val reducedMotion = AgclioDesign.reducedMotion
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val currentOnConfirm by rememberUpdatedState(onConfirm)

    val progress = remember { Animatable(if (reducedMotion) 1f else 0f) }
    var exiting by remember { mutableStateOf(false) }

    LaunchedEffect(reducedMotion) {
        if (reducedMotion) {
            progress.snapTo(1f)
        } else {
            progress.animateTo(1f, Ios27Motion.alertSpring(reducedMotion = false))
        }
    }

    fun triggerExit(afterExit: () -> Unit) {
        if (exiting) return
        exiting = true
        if (reducedMotion) {
            afterExit()
            return
        }
        scope.launch {
            progress.animateTo(0f, Ios27Motion.alertSpring(reducedMotion = false))
            afterExit()
        }
    }

    val scrimAlpha = if (darkTheme) Ios27Motion.AlertScrimAlphaDark else Ios27Motion.AlertScrimAlphaLight
    val dialogSnackbarState = remember { SnackbarHostState() }
    val hostToken = remember { Any() }

    val hostProperties = remember(properties) {
        DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            securePolicy = properties.securePolicy,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        )
    }

    Dialog(
        onDismissRequest = {
            if (properties.dismissOnClickOutside) triggerExit { currentOnDismiss() }
        },
        properties = hostProperties,
    ) {
        val view = LocalView.current
        DisposableEffect(view) {
            (view.parent as? DialogWindowProvider)?.window?.apply {
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                setWindowAnimations(0)
                setDimAmount(0f)
                clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                decorView.elevation = 0f
            }
            onDispose {}
        }
        com.agclio.theme.ApplyDialogSystemBarContrast(cardColor)
        DsToastCollector(state = dialogSnackbarState, hostToken = hostToken)

        BackHandler(enabled = properties.dismissOnBackPress) {
            triggerExit { currentOnDismiss() }
        }

        val scrimInteraction = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = scrimAlpha * progress.value.coerceIn(0f, 1f)))
                .clickable(
                    interactionSource = scrimInteraction,
                    indication = null,
                    enabled = properties.dismissOnClickOutside && !exiting,
                ) {
                    triggerExit { currentOnDismiss() }
                }
                .systemBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            contentAlignment = Alignment.Center,
        ) {
            val cardShape = DsSquircleShape(Ios27Motion.AlertCornerRadius)
            // Intercept clicks on the card so they never fall through to the scrim.
            val cardInteraction = remember { MutableInteractionSource() }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(min = 280.dp, max = 340.dp)
                    .dsShadowSafeGraphicsLayer {
                        val p = progress.value.coerceIn(0f, 1f)
                        alpha = p
                        // iOS 27 rule: scale 1.20 -> 1.0 on enter, pure fade-out (scale = 1.0) on exit.
                        val s = if (exiting || reducedMotion) 1f else lerp(Ios27Motion.AlertEnterInitialScale, 1f, p)
                        scaleX = s
                        scaleY = s
                    }
                    .dsElasticPress(enabled = !exiting, highlightShape = cardShape)
                    .dsSoftPopoverShadow(
                        elevation = if (darkTheme) 16.dp else 18.dp,
                        cornerRadius = Ios27Motion.AlertCornerRadius,
                        isDark = darkTheme,
                        alphaScale = 1f,
                    )
                    .dsSurfaceInnerRim(
                        shape = cardShape,
                        tier = DsSurfaceRimTier.TACTILE,
                        enabled = true,
                    )
                    .clickable(
                        interactionSource = cardInteraction,
                        indication = null,
                        enabled = true,
                        onClick = {},
                    ),
                shape = cardShape,
                color = cardColor,
                contentColor = androidx.compose.material3.contentColorFor(cardColor),
                shadowElevation = AgclioDesign.elevation.flat,
                tonalElevation = AgclioDesign.elevation.flat,
                border = null,
            ) {
                DsClearMaterialBackdrop {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 22.dp, vertical = 20.dp),
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = colors.onSurface,
                        )
                        if (message != null || content != null) {
                            Spacer(Modifier.height(AgclioDesign.spacing.sm))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f, fill = false)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                            ) {
                                if (message != null) {
                                    Text(
                                        text = message,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                                if (content != null) {
                                    DsElevatedSurfaceTheme {
                                        CompositionLocalProvider(LocalSurfaceLevel provides DsSurfaceLevel.Card) {
                                            Column(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                                                content = content,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(AgclioDesign.spacing.lg))
                        DsAlertActionPair(
                            secondaryLabel = dismissLabel,
                            primaryLabel = confirmLabel,
                            onSecondary = { triggerExit { currentOnDismiss() } },
                            onPrimary = {
                                if (destructive) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                                // Pure confirm dialogs animate out smoothly before callback;
                                // form dialogs invoke directly so inline validation errors stay visible.
                                if (content == null) {
                                    triggerExit { currentOnConfirm() }
                                } else {
                                    currentOnConfirm()
                                }
                            },
                            primaryEnabled = confirmEnabled && !exiting,
                            secondaryEnabled = !exiting,
                            destructive = destructive,
                            cardColor = cardColor,
                        )
                    }
                }
            }

            DsWindowNotificationOverlay(
                state = dialogSnackbarState,
                backdrop = true,
            )
        }
    }
}

/**
 * iOS 27 48dp capsule action pair for [DsConfirmDialogImpl]:
 * pressed buttons soften their fill toward 40% without shrinking, while the enclosing dialog
 * supplies the whole-card [dsElasticPress] swell.
 */
@Composable
private fun DsAlertActionPair(
    secondaryLabel: String,
    primaryLabel: String,
    onSecondary: () -> Unit,
    onPrimary: () -> Unit,
    primaryEnabled: Boolean,
    secondaryEnabled: Boolean,
    destructive: Boolean,
    cardColor: Color,
) {
    val gap = AgclioDesign.spacing.sm
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelLarge.copy(
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
    )
    val horizontalPad = AgclioDesign.spacing.lg * 2
    val neededPx = listOf(secondaryLabel, primaryLabel).maxOf { label ->
        measurer.measure(label, style = labelStyle, maxLines = 1, softWrap = false).size.width +
            with(density) { (horizontalPad + 4.dp).roundToPx() }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val horizontal = with(density) { ((maxWidth - gap) / 2).roundToPx() } >= neededPx
        if (horizontal) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(gap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DsAlertCapsuleButton(
                    label = secondaryLabel,
                    onClick = onSecondary,
                    kind = DsButtonKind.SECONDARY,
                    enabled = secondaryEnabled,
                    cardColor = cardColor,
                    modifier = Modifier.weight(1f),
                )
                DsAlertCapsuleButton(
                    label = primaryLabel,
                    onClick = onPrimary,
                    kind = if (destructive) DsButtonKind.DANGER else DsButtonKind.PRIMARY,
                    enabled = primaryEnabled,
                    cardColor = cardColor,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                DsAlertCapsuleButton(
                    label = primaryLabel,
                    onClick = onPrimary,
                    kind = if (destructive) DsButtonKind.DANGER else DsButtonKind.PRIMARY,
                    enabled = primaryEnabled,
                    cardColor = cardColor,
                    modifier = Modifier.fillMaxWidth(),
                )
                DsAlertCapsuleButton(
                    label = secondaryLabel,
                    onClick = onSecondary,
                    kind = DsButtonKind.SECONDARY,
                    enabled = secondaryEnabled,
                    cardColor = cardColor,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun DsAlertCapsuleButton(
    label: String,
    onClick: () -> Unit,
    kind: DsButtonKind,
    enabled: Boolean,
    cardColor: Color,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val baseFill = when (kind) {
        DsButtonKind.PRIMARY -> dsHighContrastFill()
        DsButtonKind.DANGER -> scheme.error
        else -> dsTonalActionFill(cardColor, scheme.onSurface, lightweight = false)
    }
    val preferredFg = when (kind) {
        DsButtonKind.PRIMARY -> dsOnHighContrastFill()
        DsButtonKind.DANGER -> scheme.onError
        else -> scheme.onSurface
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    val targetFill = when {
        !enabled -> dsDisabledActionFill(baseFill, cardColor, AgclioDesign.alpha.disabled)
        pressed -> baseFill.copy(alpha = Ios27Motion.AlertPressedFillShare).compositeOver(cardColor)
        else -> baseFill
    }
    val animatedFill by animateColorAsState(
        targetValue = targetFill,
        animationSpec = AppMotion.Optical.colorTransition(durationMs = if (pressed) 55 else 150),
        label = "alert_capsule_fill",
    )
    val foreground = if (enabled) {
        dsReadableForeground(animatedFill, preferredFg)
    } else {
        dsDisabledActionForeground(animatedFill, preferredFg, minimum = 3f)
    }

    Box(
        modifier = modifier
            .heightIn(min = AgclioDesign.sizes.touchTarget)
            .clip(CircleShape)
            .background(animatedFill, CircleShape)
            .dsButtonInnerBevel(shape = CircleShape, fillColor = animatedFill, enabled = enabled)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = foreground,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}
