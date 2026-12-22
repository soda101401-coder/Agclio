package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import ai.antigem.ui.designsystem.dsFloatingControlElevation
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsPullTriggerPhysics
import ai.antigem.ui.designsystem.dsLiquidPullSpecularRim
import ai.antigem.theme.Ios27Motion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.BouncyLazyScroll
import ai.antigem.ui.components.BouncyOverscrollEffect
import ai.antigem.ui.components.bounceWhenNotScrollable
import ai.antigem.ui.components.rememberBouncyLazyScroll
import ai.antigem.ui.components.rememberBouncyOverscrollEffect
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp

/**
 * Coordinates the main chat area's bottom overscroll pull-up gesture (works on both populated
 * LazyColumn chats and the empty welcome screen) to drive a continuous stretching-pill
 * -> retracting-circle "pull up to start a new chat" animation.
 */
internal class ChatPullUpNewChatState(
    val thresholdPx: Float,
    internal val getOnTrigger: () -> () -> Unit,
) {
    var activeBounce by mutableStateOf<BouncyOverscrollEffect?>(null)
        private set

    fun bindBounce(effect: BouncyOverscrollEffect?) {
        activeBounce = effect
        if (effect != null) {
            effect.onPullReleased = { offsetY ->
                if (-offsetY >= thresholdPx) {
                    getOnTrigger().invoke()
                }
            }
        }
    }

    private fun unbindBounce(effect: BouncyOverscrollEffect?) {
        effect?.onPullReleased = null
        if (activeBounce === effect) activeBounce = null
    }

    @Composable
    fun rememberChatBounce(listState: LazyListState): BouncyLazyScroll {
        val bouncy = rememberBouncyLazyScroll(listState)
        val effect = bouncy.overscrollEffect as? BouncyOverscrollEffect
        DisposableEffect(this, effect) {
            bindBounce(effect)
            onDispose { unbindBounce(effect) }
        }
        return bouncy
    }

    @Composable
    fun emptyScrollModifier(emptyScrollState: ScrollState): Modifier {
        val bounce = rememberBouncyOverscrollEffect()
        DisposableEffect(this, bounce) {
            bindBounce(bounce)
            onDispose { unbindBounce(bounce) }
        }
        val canScroll by remember(emptyScrollState) {
            computedStateOf { emptyScrollState.canScrollForward || emptyScrollState.canScrollBackward }
        }
        return Modifier
            .bounceWhenNotScrollable(!canScroll, bounce)
            .verticalScroll(emptyScrollState, enabled = canScroll, overscrollEffect = bounce)
    }
}

@Composable
internal fun rememberChatPullUpNewChatState(
    onTrigger: () -> Unit,
): ChatPullUpNewChatState {
    val density = LocalDensity.current
    val thresholdPx = with(density) { 108.dp.toPx() }
    val latestOnTrigger by rememberUpdatedState(onTrigger)
    return remember(thresholdPx) {
        ChatPullUpNewChatState(
            thresholdPx = thresholdPx,
            getOnTrigger = { latestOnTrigger },
        )
    }
}

/**
 * Continuous bottom pull-up indicator anchored above the chat composer:
 * - Tracks overscroll 1:1 (including spring-back on release) with zero abrupt size/position jumps.
 * - Unarmed (0%..99%): vertical capsule stretches smoothly with the finger while the "+" badge
 *   gradually grows and gains accent emphasis.
 * - Armed (>= 100%): haptic tick fires, the outer capsule smoothly retracts down around the
 *   accent circle on a single unified progress curve, and the hint rolls to "松开新建对话".
 */
@Composable
internal fun BoxScope.ChatPullUpNewChatOverlay(
    state: ChatPullUpNewChatState,
    bottomOverlayPadding: Dp,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val haptic = LocalHapticFeedback.current
    val isDark = isAppInDarkTheme()
    val bounce = state.activeBounce
    val pullUpPx = (-(bounce?.offsetY ?: 0f)).coerceAtLeast(0f)
    val clampedProgress = (pullUpPx / state.thresholdPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
    val isPulling = bounce?.isUserPulling == true
    val armed = isPulling && pullUpPx >= state.thresholdPx

    LaunchedEffect(armed) {
        if (armed) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    if (pullUpPx <= 1.5f) return

    // Single unified morph curve (0f = stretching pill, 1f = retracted armed circle with iOS 27 droplet pop).
    val armedProgress by animateFloatAsState(
        targetValue = if (armed) 1f else 0f,
        animationSpec = Ios27Motion.pullTriggerArmPopSpring(reducedMotion),
        label = "pull_new_chat_armed_morph",
    )
    val armedClamped = armedProgress.coerceIn(0f, 1f)
    val overpullLimitPx = state.thresholdPx * 0.42f
    val overpull = DsPullTriggerPhysics.overpullFraction(pullUpPx, state.thresholdPx, overpullLimitPx)
    val (stretchY, squashX) = if (reducedMotion) 1f to 1f else DsPullTriggerPhysics.elasticStretch(clampedProgress, overpull)

    val containerAlpha = (clampedProgress * 1.8f).coerceIn(0f, 1f)
    val circleSize = (lerp(34.dp, 42.dp, clampedProgress) + (4.dp * armedProgress)).coerceAtLeast(1.dp)
    val pillWidth = lerp(40.dp, 46.dp, clampedProgress)
    val stretchedHeight = lerp(40.dp, 80.dp, clampedProgress)
    val pillHeight = lerp(stretchedHeight, 46.dp, armedClamped).coerceAtLeast(1.dp)
    // Keep the spring overshoot for the morph, but padding cannot go below zero.
    val circleBottomPadding = lerp(3.dp, 0.dp, armedClamped)
    val iconSize = lerp(18.dp, 22.dp, (clampedProgress * 0.6f + armedClamped * 0.4f).coerceIn(0f, 1f))
    val capsuleShellAlpha = (1f - armedClamped).coerceIn(0f, 1f)
    val arrowAlpha = (((clampedProgress - 0.16f) / 0.44f).coerceIn(0f, 1f)) * capsuleShellAlpha

    val capsuleFill = MaterialTheme.colorScheme.surfaceContainerHigh
        .copy(alpha = (if (isDark) 0.68f else 0.84f) * capsuleShellAlpha)

    val idleBadgeFill = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.24f else 0.55f)
    val accentColor = MaterialTheme.colorScheme.primary
    val badgeColor = lerpColor(idleBadgeFill, accentColor, (clampedProgress * 0.35f + armedProgress * 0.65f).coerceIn(0f, 1f))
    val badgeContentColor = lerpColor(
        if (isDark) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f) else MaterialTheme.colorScheme.surface,
        MaterialTheme.colorScheme.onPrimary,
        armedProgress.coerceIn(0f, 1f),
    )

    Column(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = bottomOverlayPadding + 14.dp)
            .graphicsLayer { alpha = containerAlpha },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Fixed-height bottom-aligned stage keeps vertical baseline rock-solid (zero layout jump).
        Box(
            modifier = Modifier.height(82.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val pullPillShape = RoundedCornerShape(999.dp)
            Box(
                modifier = Modifier
                    .width(pillWidth)
                    .height(pillHeight)
                    .dsFloatingControlElevation(shape = pullPillShape, isDark = isDark)
                    .clip(pullPillShape)
                    .background(capsuleFill)
                    .dsSurfaceInnerRim(shape = pullPillShape, tier = DsSurfaceRimTier.FLOATING),
                contentAlignment = Alignment.BottomCenter,
            ) {
                if (arrowAlpha > 0.01f) {
                    Icon(
                        imageVector = DsRoundedIcons.ArrowUp,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 10.dp)
                            .size(16.dp)
                            .graphicsLayer {
                                alpha = arrowAlpha
                                translationY = 4f * armedProgress
                            },
                    )
                }
                Box(
                    modifier = Modifier
                        .padding(bottom = circleBottomPadding)
                        .size(circleSize)
                        .graphicsLayer {
                            scaleX = squashX
                            scaleY = stretchY
                        }
                        .clip(CircleShape)
                        .background(badgeColor)
                        .dsLiquidPullSpecularRim(
                            intensity = (0.45f + 0.65f * armedClamped + 0.20f * overpull).coerceIn(0f, 1.25f),
                            isDark = isDark,
                            capsule = false,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Add,
                        contentDescription = null,
                        tint = badgeContentColor,
                        modifier = Modifier
                            .size(iconSize)
                            .graphicsLayer {
                                if (!reducedMotion) {
                                    rotationZ = 90f * armedClamped
                                }
                            },
                    )
                }
            }
        }

        val idleHint = stringResource(R.string.chat_screen_pull_new_chat)
        val armedHint = stringResource(R.string.chat_screen_pull_new_chat_release)
        DsRollingText(
            text = if (armed) armedHint else idleHint,
            alternateText = if (armed) idleHint else armedHint,
            direction = if (armed) 1 else -1,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.5.sp),
            fontWeight = FontWeight.Medium,
            color = if (armed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
