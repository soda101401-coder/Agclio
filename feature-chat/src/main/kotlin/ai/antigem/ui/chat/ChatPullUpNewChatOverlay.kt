package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.BouncyLazyScroll
import ai.antigem.ui.components.BouncyOverscrollEffect
import ai.antigem.ui.components.bounceWhenNotScrollable
import ai.antigem.ui.components.rememberBouncyLazyScroll
import ai.antigem.ui.components.rememberBouncyOverscrollEffect
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.animation.core.animateDpAsState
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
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
 * LazyColumn chats and the empty welcome screen) to drive the Telegram-style stretching-pill
 * -> snapping-circle "pull up to start a new chat" animation.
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
            derivedStateOf { emptyScrollState.canScrollForward || emptyScrollState.canScrollBackward }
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
    val thresholdPx = with(density) { 78.dp.toPx() }
    val latestOnTrigger by rememberUpdatedState(onTrigger)
    return remember(thresholdPx) {
        ChatPullUpNewChatState(
            thresholdPx = thresholdPx,
            getOnTrigger = { latestOnTrigger },
        )
    }
}

/**
 * Telegram-style bottom pull-up indicator anchored above the chat composer:
 * - Unarmed (0%..99%): vertical translucent capsule stretches upward with an up-arrow above a
 *   circular "+" badge and "上滑新建对话" hint.
 * - Armed (>= 100%): haptic tick fires, the stretching capsule snaps with spring overshoot into
 *   a 52dp circular accent badge, a "新建对话" pill tag pops in below it, and the hint rolls to
 *   "松开新建对话".
 */
@Composable
internal fun BoxScope.ChatPullUpNewChatOverlay(
    state: ChatPullUpNewChatState,
    bottomOverlayPadding: Dp,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val haptic = LocalHapticFeedback.current
    val isDark = isAppInDarkTheme()
    val pullUpPx = (-(state.activeBounce?.takeIf { it.isUserPulling }?.offsetY ?: 0f)).coerceAtLeast(0f)
    val rawProgress = (pullUpPx / state.thresholdPx).coerceIn(0f, 1.35f)
    val clampedProgress = rawProgress.coerceIn(0f, 1f)
    val armed = pullUpPx >= state.thresholdPx

    LaunchedEffect(armed) {
        if (armed) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    if (pullUpPx <= 2f) return

    val targetPillWidth = if (armed) 52.dp else 46.dp
    val targetPillHeight = if (armed) 52.dp else lerp(46.dp, 88.dp, clampedProgress)
    val pillWidth by animateDpAsState(
        targetValue = targetPillWidth,
        animationSpec = AppMotion.Springs.chatPullWidth(reducedMotion),
        label = "pull_new_chat_pill_w",
    )
    val pillHeight by animateDpAsState(
        targetValue = targetPillHeight,
        animationSpec = AppMotion.Springs.chatPullHeight(armed, reducedMotion),
        label = "pull_new_chat_pill_h",
    )
    val badgeScale by animateFloatAsState(
        targetValue = if (armed) 1.08f else 0.88f + 0.12f * clampedProgress,
        animationSpec = AppMotion.Springs.chatPullBadge(reducedMotion),
        label = "pull_new_chat_badge_scale",
    )
    val arrowAlpha by animateFloatAsState(
        targetValue = if (armed) 0f else ((clampedProgress - 0.12f) / 0.45f).coerceIn(0f, 1f),
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "pull_new_chat_arrow_alpha",
    )
    val armedTagAlpha by animateFloatAsState(
        targetValue = if (armed) 1f else 0f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "pull_new_chat_tag_alpha",
    )
    val containerAlpha = (clampedProgress * 1.65f).coerceIn(0f, 1f)
    val capsuleFill = when {
        armed -> Color.Transparent
        isDark -> Color.Black.copy(alpha = 0.58f)
        else -> MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.90f)
    }
    val capsuleBorder = when {
        armed -> Color.Transparent
        isDark -> Color.White.copy(alpha = 0.14f)
        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    }
    val circleSize = if (armed) 52.dp else 40.dp
    val accentColor = MaterialTheme.colorScheme.primary
    val onAccentColor = MaterialTheme.colorScheme.onPrimary

    Column(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = bottomOverlayPadding + 14.dp)
            .graphicsLayer { alpha = containerAlpha },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Stretching vertical pill (unarmed) <-> bouncy circular badge (armed)
        Box(
            modifier = Modifier
                .width(pillWidth)
                .height(pillHeight)
                .graphicsLayer {
                    scaleX = badgeScale
                    scaleY = badgeScale
                }
                .clip(RoundedCornerShape(999.dp))
                .background(capsuleFill)
                .border(AgclioDesign.borders.hairline, capsuleBorder, RoundedCornerShape(999.dp)),
            contentAlignment = Alignment.BottomCenter,
        ) {
            if (arrowAlpha > 0.01f) {
                Icon(
                    imageVector = DsRoundedIcons.ArrowUp,
                    contentDescription = null,
                    tint = if (isDark) Color.White.copy(alpha = 0.90f) else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 11.dp)
                        .size(18.dp)
                        .graphicsLayer { alpha = arrowAlpha },
                )
            }
            Box(
                modifier = Modifier
                    .padding(bottom = if (armed) 0.dp else 3.dp)
                    .size(circleSize)
                    .shadow(elevation = if (armed) 8.dp else 3.dp, shape = CircleShape, clip = false)
                    .clip(CircleShape)
                    .background(accentColor),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Add,
                    contentDescription = null,
                    tint = onAccentColor,
                    modifier = Modifier.size(if (armed) 24.dp else 20.dp),
                )
            }
        }

        // Armed pill label ("新建对话") matching Telegram's armed channel pill
        if (armedTagAlpha > 0.01f) {
            Box(
                modifier = Modifier
                    .graphicsLayer {
                        alpha = armedTagAlpha
                        val s = 0.84f + 0.16f * armedTagAlpha
                        scaleX = s
                        scaleY = s
                    }
                    .clip(RoundedCornerShape(999.dp))
                    .background(accentColor.copy(alpha = if (isDark) 0.28f else 0.14f))
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(
                    text = stringResource(R.string.chat_screen_new_chat),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = accentColor,
                )
            }
        }

        // Bottom hint text rolling smoothly between idle and armed states
        DsRollingText(
            text = stringResource(if (armed) R.string.chat_screen_pull_new_chat_release else R.string.chat_screen_pull_new_chat),
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.5.sp),
            fontWeight = FontWeight.Medium,
            color = if (armed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
