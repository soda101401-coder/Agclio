package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.ui.components.BouncyLazyScroll
import com.agclio.ui.components.BouncyOverscrollEffect
import com.agclio.ui.components.bounceWhenNotScrollable
import com.agclio.ui.components.rememberBouncyLazyScroll
import com.agclio.ui.components.rememberBouncyOverscrollEffect
import com.agclio.ui.designsystem.DsLiquidPullCapsule
import com.agclio.ui.designsystem.DsPullTriggerAxis
import com.agclio.ui.designsystem.DsPullTriggerPhysics
import com.agclio.ui.designsystem.DsRollingText
import com.agclio.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Coordinates the main chat area's bottom overscroll pull-up gesture (works on both populated
 * LazyColumn chats and the empty welcome screen) to drive the unified stretching liquid capsule
 * -> retracting true-circle "pull up to start a new chat" animation.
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
 * Continuous bottom pull-up indicator anchored above the chat composer, powered by the unified
 * [DsLiquidPullCapsule] (vertical axis) + [DsRollingText].
 */
@Composable
internal fun BoxScope.ChatPullUpNewChatOverlay(
    state: ChatPullUpNewChatState,
    bottomOverlayPadding: PaddingValues,
) {
    val haptic = LocalHapticFeedback.current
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

    val overpullLimitPx = state.thresholdPx * 0.42f
    val overpull = DsPullTriggerPhysics.overpullFraction(pullUpPx, state.thresholdPx, overpullLimitPx)
    val containerAlpha = (clampedProgress * 1.85f).coerceIn(0f, 1f)

    Column(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(remember(bottomOverlayPadding) { bottomOverlayPadding.withChatOffsets(bottom = 14.dp) })
            .graphicsLayer { alpha = containerAlpha },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Fixed-height bottom-aligned stage keeps vertical baseline rock-solid (zero layout jump).
        Box(
            modifier = Modifier.height(90.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            DsLiquidPullCapsule(
                progress = clampedProgress,
                armed = armed,
                icon = DsRoundedIcons.Add,
                axis = DsPullTriggerAxis.Vertical,
                overpull = overpull,
            )
        }

        val idleHint = stringResource(R.string.chat_screen_pull_new_chat)
        val armedHint = stringResource(R.string.chat_screen_pull_new_chat_release)
        DsRollingText(
            text = if (armed) armedHint else idleHint,
            alternateText = if (armed) idleHint else armedHint,
            direction = if (armed) 1 else -1,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.5.sp),
            fontWeight = FontWeight.Medium,
            color = if (armed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
