package ai.antigem.ui.designsystem

import ai.antigem.theme.DsPopupTriggerState
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.Ios27Motion
import ai.antigem.theme.PopupMotionStyle
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.rememberPopupMotionStyle
import ai.antigem.theme.usesJellyPopupMotion
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal fun popupJellyProgress(scale: Float, from: Float): Float =
    ((scale - from) / (1f - from).coerceAtLeast(0.01f)).coerceAtLeast(0f)

/** Uses the rendered shell's own disappearance threshold with a non-zero epsilon so springs never deadlock. */
internal suspend fun DsPopupTriggerState.awaitGlassLanding(
    source: Any,
    progressX: () -> Float,
    progressY: () -> Float,
) {
    snapshotFlow { jellyShellAlpha(maxOf(progressX(), progressY())) <= 0.02f }.first { it }
    landed(source)
}

/**
 * Shared popup open/close state machine and dual-axis droplet/spring container host used by
 * [DsAnchoredPopup] and [DsFloatingActionPopup].
 */
internal class DsPopupMotionState(
    val jelly: Boolean,
    val closedScale: Float,
    val isDark: Boolean,
    val origin: MutableState<TransformOrigin?>,
    val morphTarget: MutableState<PopupMorphTarget?>?,
    val containerBounds: MutableState<PopupContainerBounds?>?,
    val scaleXAnim: Animatable<Float, *>,
    val scaleYAnim: Animatable<Float, *>,
    val alphaAnim: Animatable<Float, *>,
    val mounted: Boolean,
    private val onPositionReady: () -> Unit,
) {
    fun reportPosition(
        pivot: TransformOrigin?,
        bounds: PopupContainerBounds? = null,
        morph: PopupMorphTarget? = null,
    ) {
        origin.value = pivot
        if (morphTarget != null && morph != null) {
            morphTarget.value = morph
        }
        if (containerBounds != null && bounds != null) {
            containerBounds.value = bounds
        }
        if (pivot != null) {
            onPositionReady()
        }
    }

    val jellyProgressX: () -> Float = { popupJellyProgress(scaleXAnim.value, closedScale) }

    val jellyProgress: () -> Float = { popupJellyProgress(scaleYAnim.value, closedScale) }

    fun containerModifier(
        expanded: Boolean,
        shadowInset: Dp,
        openRadius: Dp,
    ): Modifier = if (jelly && containerBounds != null) {
        Modifier
            .padding(shadowInset)
            .dsJellyContainerClip(
                boundsProvider = { containerBounds.value },
                progressProvider = jellyProgress,
                progressXProvider = jellyProgressX,
                openRadius = openRadius,
                visible = { origin.value != null },
                settledProvider = { expanded && !scaleXAnim.isRunning && !scaleYAnim.isRunning },
                isDark = isDark,
            )
    } else {
        Modifier
            .graphicsLayer {
                val target = morphTarget?.value
                val pivot = origin.value
                if (target != null) {
                    applyPopupMorph(target, scaleXAnim.value, scaleYAnim.value, closedScale, closedScale)
                } else {
                    scaleX = scaleXAnim.value
                    scaleY = scaleYAnim.value
                    if (pivot != null) transformOrigin = pivot
                }
                alpha = if (pivot == null) 0f else alphaAnim.value
            }
            .padding(shadowInset)
    }

    fun contentFadeModifier(expanded: Boolean): Modifier =
        if (jelly && containerBounds != null) {
            Modifier.dsJellyContentFadeThrough(
                boundsProvider = { containerBounds.value },
                progressProvider = { minOf(jellyProgressX(), jellyProgress()) },
                closingProvider = { !expanded },
            )
        } else {
            Modifier
        }
}

@Composable
internal fun rememberDsPopupMotionState(
    expanded: Boolean,
    trackMorphTarget: Boolean = false,
    onClosed: (() -> Unit)? = null,
    trigger: DsPopupTriggerState? = null,
): DsPopupMotionState {
    val reduced = AgclioDesign.reducedMotion
    val isDark = isAppInDarkTheme()
    val motionStyle: PopupMotionStyle = rememberPopupMotionStyle()
    val closedScale = AppMotion.Transitions.popoverClosedScale(motionStyle)
    val jelly = usesJellyPopupMotion(motionStyle, reduced)
    val morphTarget = if (jelly && trackMorphTarget) remember { mutableStateOf<PopupMorphTarget?>(null) } else null
    val containerBounds = if (jelly) remember { mutableStateOf<PopupContainerBounds?>(null) } else null
    val origin = remember { mutableStateOf<TransformOrigin?>(null) }
    var positionReady by remember { mutableStateOf(false) }
    var mounted by remember { mutableStateOf(false) }
    val scaleXAnim = remember { Animatable(closedScale) }
    val scaleYAnim = remember { Animatable(closedScale) }
    val alphaAnim = remember { Animatable(0f) }
    val currentOnClosed by rememberUpdatedState(onClosed)
    if (trigger != null && jelly) DisposableEffect(trigger, scaleXAnim) {
        onDispose { trigger.released(scaleXAnim) }
    }

    LaunchedEffect(expanded) {
        if (expanded && !mounted) {
            positionReady = false
            origin.value = null
            morphTarget?.value = null
            containerBounds?.value = null
            val startScale = if (reduced) 1f else closedScale
            scaleXAnim.snapTo(startScale)
            scaleYAnim.snapTo(startScale)
            alphaAnim.snapTo(0f)
            mounted = true
        }
    }

    LaunchedEffect(expanded, positionReady, reduced, motionStyle, trigger) {
        if (expanded) {
            if (!positionReady) return@LaunchedEffect
            if (jelly) trigger?.opened(scaleXAnim)
            if (reduced) {
                scaleXAnim.snapTo(1f)
                scaleYAnim.snapTo(1f)
                alphaAnim.snapTo(1f)
            } else if (jelly && containerBounds != null) {
                alphaAnim.snapTo(1f)
                coroutineScope {
                    launch { scaleXAnim.animateTo(1f, Ios27Motion.popupDropletOpenXSpring(reducedMotion = false)) }
                    launch { scaleYAnim.animateTo(1f, Ios27Motion.popupDropletOpenYSpring(reducedMotion = false)) }
                }
            } else {
                coroutineScope {
                    launch { scaleXAnim.animateTo(1f, AppMotion.Transitions.popoverScaleX(true, motionStyle)) }
                    launch { scaleYAnim.animateTo(1f, AppMotion.Transitions.popoverScaleY(true, motionStyle)) }
                    launch { alphaAnim.animateTo(1f, AppMotion.Transitions.popoverAlpha(true, motionStyle)) }
                }
            }
        } else if (mounted) {
            if (!positionReady || reduced) {
                scaleXAnim.snapTo(closedScale)
                scaleYAnim.snapTo(closedScale)
                alphaAnim.snapTo(0f)
            } else if (jelly && containerBounds != null) {
                coroutineScope {
                    val landingJob = trigger?.let { activeTrigger ->
                        launch {
                            activeTrigger.awaitGlassLanding(
                                scaleXAnim,
                                { popupJellyProgress(scaleXAnim.value, closedScale) },
                                { popupJellyProgress(scaleYAnim.value, closedScale) },
                            )
                        }
                    }
                    val xJob = launch { scaleXAnim.animateTo(closedScale, Ios27Motion.popupDropletCloseXSpring(reducedMotion = false)) }
                    val yJob = launch { scaleYAnim.animateTo(closedScale, Ios27Motion.popupDropletCloseYSpring(reducedMotion = false)) }
                    xJob.join()
                    yJob.join()
                    landingJob?.cancel()
                }
                scaleXAnim.snapTo(closedScale)
                scaleYAnim.snapTo(closedScale)
            } else {
                coroutineScope {
                    launch { scaleXAnim.animateTo(closedScale, AppMotion.Transitions.popoverScaleX(false, motionStyle)) }
                    launch { scaleYAnim.animateTo(closedScale, AppMotion.Transitions.popoverScaleY(false, motionStyle)) }
                    launch { alphaAnim.animateTo(0f, AppMotion.Transitions.popoverAlpha(false, motionStyle)) }
                }
            }
            trigger?.landed(scaleXAnim)
            mounted = false
            positionReady = false
            currentOnClosed?.invoke()
        }
    }

    return DsPopupMotionState(
        jelly = jelly,
        closedScale = closedScale,
        isDark = isDark,
        origin = origin,
        morphTarget = morphTarget,
        containerBounds = containerBounds,
        scaleXAnim = scaleXAnim,
        scaleYAnim = scaleYAnim,
        alphaAnim = alphaAnim,
        mounted = mounted,
        onPositionReady = { if (!positionReady) positionReady = true },
    )
}

@Composable
internal fun DsPopupMotionBox(
    state: DsPopupMotionState,
    expanded: Boolean,
    shadowInset: Dp,
    openRadius: Dp,
    content: @Composable () -> Unit,
) {
    val jellyOwnsShadow = state.jelly && state.containerBounds != null
    Box(modifier = state.containerModifier(expanded, shadowInset, openRadius)) {
        if (jellyOwnsShadow) {
            CompositionLocalProvider(LocalJellyOwnsPopoverShadow provides true) {
                content()
            }
        } else {
            content()
        }
    }
}
