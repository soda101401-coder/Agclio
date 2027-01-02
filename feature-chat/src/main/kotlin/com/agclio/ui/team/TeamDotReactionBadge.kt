package com.agclio.ui.team

import android.graphics.Paint
import android.graphics.Typeface
import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.chat.gestureScreenBounds
import com.agclio.ui.designsystem.DsMaterialPreset
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.ui.designsystem.dsElevatedFloatingSurfaceColor
import com.agclio.ui.designsystem.dsSoftPopoverShadow
import com.agclio.ui.designsystem.dsSurfaceInnerRim
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Wraps a message bubble and anchors the minimal flat Tapback corner capsule
 * (Dot left bubble -> outer top-right; User right bubble -> outer top-left).
 * When 3+ distinct reactions accumulate (e.g. Group Chat), automatically transitions
 * to a clean bottom-edge straddle with reserved vertical breathing room.
 */
@Composable
internal fun TeamDotReactionBadgeHost(
    messageId: String,
    isUser: Boolean,
    reactions: List<TeamDotReaction>,
    inGroup: Boolean,
    coordinator: TeamDotReactionFlightCoordinator?,
    onTapCornerRemoveSingle: ((String) -> Unit)? = null,
    onTapOpenReactions: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val isDark = isAppInDarkTheme()
    val haptic = LocalHapticFeedback.current
    val reducedMotion = AgclioDesign.reducedMotion
    val useBottomStraddle = reactions.size >= 3
    val topClearance by animateDpAsState(
        targetValue = if (reactions.isNotEmpty() && !useBottomStraddle) 8.dp else 0.dp,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "reaction_top_clearance",
    )
    val bottomClearance by animateDpAsState(
        targetValue = if (useBottomStraddle) 12.dp else 0.dp,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "reaction_bottom_clearance",
    )
    DisposableEffect(messageId, coordinator) {
        onDispose { coordinator?.unregisterAnchor(messageId) }
    }

    val impact = coordinator?.impactFor(messageId)
    val badgeScale = remember(messageId) { Animatable(1f) }
    val externalReactionTotal = reactions.sumOf { if (it.mine) (it.count - 1).coerceAtLeast(0) else it.count }
    var lastExternalReactionTotal by remember(messageId) { mutableIntStateOf(externalReactionTotal) }
    LaunchedEffect(externalReactionTotal, reducedMotion) {
        val grew = externalReactionTotal > lastExternalReactionTotal
        val wasEmpty = lastExternalReactionTotal == 0
        lastExternalReactionTotal = externalReactionTotal
        if (!grew || reducedMotion) return@LaunchedEffect
        if (wasEmpty) {
            badgeScale.snapTo(0.28f)
            badgeScale.animateTo(1f, AppMotion.Springs.reactionBadgePop(reducedMotion))
        } else {
            badgeScale.animateTo(0.78f, AppMotion.standardTween(AppMotion.Durations.REACTION_BADGE_SQUASH, reducedMotion))
            badgeScale.animateTo(1f, AppMotion.Springs.reactionBadgeBounce(reducedMotion))
        }
    }
    LaunchedEffect(impact?.seq, reducedMotion) {
        if (impact == null) return@LaunchedEffect
        if (reducedMotion) {
            badgeScale.snapTo(1f)
        } else if (impact.isNew) {
            badgeScale.snapTo(0.28f)
            badgeScale.animateTo(
                targetValue = 1f,
                animationSpec = AppMotion.Springs.reactionBadgePop(reducedMotion),
            )
        } else {
            badgeScale.animateTo(0.76f, AppMotion.standardTween(AppMotion.Durations.REACTION_BADGE_SQUASH, reducedMotion))
            badgeScale.animateTo(
                targetValue = 1f,
                animationSpec = AppMotion.Springs.reactionBadgeBounce(reducedMotion),
            )
        }
    }

    val density = LocalDensity.current
    Box(
        modifier = modifier
            .padding(top = topClearance, bottom = bottomClearance)
            .onGloballyPositioned { coords ->
                if (coordinator != null) {
                    val b = coords.gestureScreenBounds() ?: return@onGloballyPositioned
                    val anchorOffset = when {
                        useBottomStraddle && isUser -> Offset(b.right - with(density) { 26.dp.toPx() }, b.bottom)
                        useBottomStraddle -> Offset(b.left + with(density) { 26.dp.toPx() }, b.bottom)
                        isUser -> Offset(b.left + with(density) { 6.dp.toPx() }, b.top - with(density) { 2.dp.toPx() })
                        else -> Offset(b.right - with(density) { 6.dp.toPx() }, b.top - with(density) { 2.dp.toPx() })
                    }
                    coordinator.registerAnchor(messageId, anchorOffset)
                }
            },
    ) {
        content()

        if (reactions.isNotEmpty()) {
            val badgeAlignment = when {
                useBottomStraddle && isUser -> Alignment.BottomEnd
                useBottomStraddle -> Alignment.BottomStart
                isUser -> Alignment.TopStart
                else -> Alignment.TopEnd
            }
            val badgeOffsetX = when {
                useBottomStraddle && isUser -> (-10).dp
                useBottomStraddle -> 10.dp
                isUser -> (-8).dp
                else -> 8.dp
            }
            val badgeOffsetY = if (useBottomStraddle) 13.dp else (-11).dp

            val hasMine = reactions.any { it.mine }
            val baseSurface = dsElevatedFloatingSurfaceColor()
            val capsuleBg = if (hasMine) {
                MaterialTheme.colorScheme.primary
                    .copy(alpha = if (isDark) 0.16f else 0.08f)
                    .compositeOver(baseSurface)
            } else {
                baseSurface
            }
            val capsuleBorder = if (hasMine) {
                MaterialTheme.colorScheme.primary.copy(alpha = if (isDark) 0.28f else 0.20f)
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.32f else 0.26f)
            }
            val countColor = if (hasMine) {
                MaterialTheme.colorScheme.primary.copy(alpha = if (isDark) 0.92f else 0.85f)
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.74f else 0.68f)
            }

            Row(
                modifier = Modifier
                    .align(badgeAlignment)
                    .offset(x = badgeOffsetX, y = badgeOffsetY)
                    .graphicsLayer {
                        scaleX = badgeScale.value
                        scaleY = badgeScale.value
                    }
                    .dsSoftPopoverShadow(
                        elevation = 4.dp,
                        cornerRadius = 13.dp,
                        isDark = isDark,
                        alphaScale = 0.72f,
                        shape = CircleShape,
                    )
                    .defaultMinSize(minWidth = 34.dp, minHeight = 25.dp)
                    .clip(CircleShape)
                    .background(capsuleBg, CircleShape)
                    .dsSurfaceInnerRim(shape = CircleShape, tier = DsSurfaceRimTier.TACTILE)
                    .border(width = AgclioDesign.borders.hairline, color = capsuleBorder, shape = CircleShape)
                    .clickable(
                        interactionSource = remember(messageId) { MutableInteractionSource() },
                        indication = null,
                    ) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        if (!inGroup && reactions.size == 1 && reactions[0].mine && onTapCornerRemoveSingle != null) {
                            onTapCornerRemoveSingle(reactions[0].emoji)
                        } else {
                            onTapOpenReactions?.invoke()
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                reactions.forEach { reaction ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.5.dp),
                    ) {
                        Text(
                            text = reaction.emoji,
                            fontSize = 14.sp,
                            lineHeight = 16.sp,
                        )
                        val showCount = reaction.count > 1 || (inGroup && reactions.size >= 3)
                        if (showCount) {
                            Text(
                                text = reaction.count.toString(),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = countColor,
                                lineHeight = 13.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}
