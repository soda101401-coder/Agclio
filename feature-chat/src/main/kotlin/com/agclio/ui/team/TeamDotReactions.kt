package com.agclio.ui.team

import android.content.Context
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

private val QUICK_REACTION_EMOJIS = listOf(
    "\u2764\uFE0F",
    "\uD83D\uDC4D",
    "\uD83D\uDC4E",
    "\uD83D\uDD25",
    "\uD83E\uDD70",
    "\uD83D\uDC4F",
    "\uD83D\uDE01",
)

/** Pre-caches animated Noto WebP assets for the 7 quick-strip reactions off the main thread. */
internal suspend fun prewarmQuickReactionEmojis(context: Context) {
    val appContext = context.applicationContext
    coroutineScope {
        QUICK_REACTION_EMOJIS.forEach { emoji ->
            val cp = TeamDotNotoAvatarCatalog.unicodeToCodepoint(emoji)
            if (cp.isNotEmpty()) {
                launch(Dispatchers.IO) {
                    TeamDotNotoAvatarCatalog.ensureAsset(appContext, cp, animated = true)
                }
            }
        }
    }
}

private val EXPANDED_REACTION_EMOJIS = listOf(
    "\u2764\uFE0F", "\uD83D\uDC4D", "\uD83D\uDC4E", "\uD83D\uDD25", "\uD83E\uDD70", "\uD83D\uDC4F", "\uD83D\uDE01",
    "\uD83E\uDD14", "\uD83E\uDD2F", "\uD83D\uDE31", "\uD83E\uDD2C", "\uD83D\uDE22", "\uD83C\uDF89", "\uD83E\uDD29",
    "\uD83E\uDD2E", "\uD83D\uDCA9", "\uD83D\uDE4F", "\uD83D\uDC4C", "\uD83D\uDD4A\uFE0F", "\uD83E\uDD21", "\uD83E\uDD71",
    "\uD83E\uDD74", "\uD83D\uDE0D", "\uD83D\uDC33", "\u2764\uFE0F\u200D\uD83D\uDD25", "\uD83C\uDF1A", "\uD83C\uDF2D", "\uD83D\uDCAF",
    "\uD83E\uDD23", "\u26A1", "\uD83C\uDF4C", "\uD83C\uDFC6", "\uD83D\uDC94", "\uD83E\uDD28", "\uD83D\uDE10",
    "\uD83C\uDF53", "\uD83C\uDF7E", "\uD83D\uDC8B", "\uD83D\uDE08", "\uD83D\uDE34", "\uD83D\uDE2D", "\uD83E\uDD13",
    "\uD83D\uDC7B", "\uD83D\uDC40", "\uD83C\uDF83", "\uD83D\uDE48", "\uD83D\uDE07", "\uD83D\uDE28", "\uD83E\uDD1D",
    "\u270D\uFE0F", "\uD83E\uDD17", "\uD83E\uDEE1", "\uD83C\uDF85", "\uD83C\uDF84", "\u2603\uFE0F", "\uD83D\uDC85",
    "\uD83E\uDD2A", "\uD83D\uDDFF", "\uD83C\uDD92", "\uD83D\uDC98", "\uD83D\uDE49", "\uD83E\uDD84", "\uD83D\uDE18",
)

private data class ActiveEmojiCharge(
    val emoji: String,
    val centerInPicker: Offset,
    val windowCenter: Offset,
    val level: Float,
    val timeSec: Float,
)

/**
 * Telegram-inspired anchored thought-bubble reaction pill & expandable emoji grid:
 * - Unfurls outward from the anchor side with 2 trailing droplets + staggered spring pop-in
 * - Horizontal scroll edge fade on the quick strip
 * - Expanded 7-column grid with scroll-driven top/bottom smoothstep "bubble-pop" edge scale
 * - Long-press charge-up zoom (1.0x -> 2.45x) + warm halo + progressive wiggle + neighbor repulsion
 */
@Composable
internal fun TeamDotReactionPickerBar(
    isUser: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onSelectEmoji: (emoji: String, startWindowOffset: Offset, chargeLevel: Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = isAppInDarkTheme()
    val reducedMotion = AgclioDesign.reducedMotion
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    val surfaceColor = dsElevatedFloatingSurfaceColor()
    val popoverElevation = DsMaterialPreset.popoverShadowElevation.resolve(isDark)
    val panelShape = RoundedCornerShape(26.dp)
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "reaction_chevron_rot",
    )
    val dropletsAlpha by animateFloatAsState(
        targetValue = if (expanded) 0f else 1f,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "reaction_droplets_alpha",
    )

    var pickerRootCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var activeCharge by remember { mutableStateOf<ActiveEmojiCharge?>(null) }
    val repulsionRadiusPx = with(density) { 92.dp.toPx() }
    val maxRepulsionPushPx = with(density) { 16.dp.toPx() }

    Box(
        modifier = modifier
            .onGloballyPositioned { pickerRootCoords = it },
        contentAlignment = if (isUser) Alignment.TopEnd else Alignment.TopStart,
    ) {
        Column(
            horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
        ) {
            Box(
                modifier = Modifier
                    .width(if (expanded) 312.dp else 304.dp)
                    .dsSoftPopoverShadow(
                        elevation = popoverElevation,
                        cornerRadius = 26.dp,
                        isDark = isDark,
                        alphaScale = 1f,
                    )
                    .clip(panelShape)
                    .background(surfaceColor, panelShape)
                    .dsSurfaceInnerRim(shape = panelShape, tier = DsSurfaceRimTier.FLOATING)
                    .animateContentSize(animationSpec = AppMotion.Springs.snappy(reducedMotion)),
            ) {
                if (!expanded) {
                    val quickScroll = rememberScrollState()
                    val fadeBg = surfaceColor
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .padding(start = 8.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(quickScroll)
                                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                                .drawWithContent {
                                    drawContent()
                                    val fadeWidth = 22.dp.toPx()
                                    drawRect(
                                        brush = Brush.horizontalGradient(
                                            colors = listOf(Color.Transparent, fadeBg),
                                            startX = size.width - fadeWidth,
                                            endX = size.width,
                                        ),
                                        topLeft = Offset(size.width - fadeWidth, 0f),
                                        size = Size(fadeWidth, size.height),
                                        blendMode = BlendMode.DstOut,
                                    )
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            QUICK_REACTION_EMOJIS.forEachIndexed { idx, emoji ->
                                val orderIdx = if (isUser) QUICK_REACTION_EMOJIS.lastIndex - idx else idx
                                ReactionInteractiveEmojiCell(
                                    emoji = emoji,
                                    staggerIndex = orderIdx,
                                    pickerRootCoords = pickerRootCoords,
                                    activeCharge = activeCharge,
                                    repulsionRadiusPx = repulsionRadiusPx,
                                    maxRepulsionPushPx = maxRepulsionPushPx,
                                    reducedMotion = reducedMotion,
                                    onChargeUpdate = { activeCharge = it },
                                    onReleaseSelect = { e, winCenter, level ->
                                        activeCharge = null
                                        onSelectEmoji(e, winCenter, level)
                                    },
                                    modifier = Modifier.size(38.dp),
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                        }

                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.10f else 0.06f))
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onExpandedChange(true)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Down,
                                contentDescription = stringResource(R.string.team_dot_reactions_expand_cd),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .size(16.dp)
                                    .graphicsLayer { rotationZ = chevronRotation },
                            )
                        }
                    }
                } else {
                    val gridState = rememberLazyGridState()
                    val topZonePx = with(density) { 32.dp.toPx() }
                    val bottomZonePx = with(density) { 54.dp.toPx() }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(252.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                QUICK_REACTION_EMOJIS.take(4).forEach { quick ->
                                    Text(
                                        text = quick,
                                        fontSize = 13.sp,
                                        modifier = Modifier.graphicsLayer { alpha = 0.55f },
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.10f else 0.06f))
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onExpandedChange(false)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Down,
                                    contentDescription = stringResource(R.string.team_dot_reactions_collapse_cd),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .size(15.dp)
                                        .graphicsLayer { rotationZ = chevronRotation },
                                )
                            }
                        }

                        LazyVerticalGrid(
                            columns = GridCells.Fixed(7),
                            state = gridState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            itemsIndexed(
                                items = EXPANDED_REACTION_EMOJIS,
                                key = { idx, emoji -> "$idx:$emoji" },
                            ) { idx, emoji ->
                                ReactionInteractiveEmojiCell(
                                    emoji = emoji,
                                    staggerIndex = min(idx, 14),
                                    pickerRootCoords = pickerRootCoords,
                                    activeCharge = activeCharge,
                                    repulsionRadiusPx = repulsionRadiusPx,
                                    maxRepulsionPushPx = maxRepulsionPushPx,
                                    reducedMotion = reducedMotion,
                                    onChargeUpdate = { activeCharge = it },
                                    onReleaseSelect = { e, winCenter, level ->
                                        activeCharge = null
                                        onSelectEmoji(e, winCenter, level)
                                    },
                                    modifier = Modifier
                                        .size(40.dp)
                                        .graphicsLayer {
                                            if (reducedMotion) return@graphicsLayer
                                            val info = gridState.layoutInfo
                                            val itemInfo = info.visibleItemsInfo.firstOrNull { it.index == idx }
                                                ?: return@graphicsLayer
                                            val vpTop = info.viewportStartOffset.toFloat()
                                            val vpBottom = info.viewportEndOffset.toFloat()
                                            val itemCenterY = itemInfo.offset.y + itemInfo.size.height * 0.5f
                                            val distBottom = vpBottom - itemCenterY
                                            val distTop = itemCenterY - vpTop

                                            val bottomFactor = smoothstep(0f, bottomZonePx, distBottom)
                                            val topFactor = smoothstep(0f, topZonePx, distTop)
                                            val edgeFactor = min(bottomFactor, topFactor)

                                            val edgeScale = 0.14f + 0.86f * edgeFactor
                                            scaleX *= edgeScale
                                            scaleY *= edgeScale
                                            alpha *= edgeFactor
                                            if (distBottom < bottomZonePx) {
                                                translationY += (1f - bottomFactor) * 10f
                                            } else if (distTop < topZonePx) {
                                                translationY -= (1f - topFactor) * 8f
                                            }
                                        },
                                )
                            }
                        }
                    }
                }
            }

            // Two trailing thought-bubble droplets anchoring the pill to the lifted bubble
            if (dropletsAlpha > 0.01f) {
                Box(
                    modifier = Modifier
                        .padding(
                            start = if (isUser) 0.dp else 20.dp,
                            end = if (isUser) 20.dp else 0.dp,
                            top = 3.dp,
                        )
                        .graphicsLayer { alpha = dropletsAlpha },
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(surfaceColor, CircleShape)
                            .dsSurfaceInnerRim(shape = CircleShape, tier = DsSurfaceRimTier.FLOATING),
                    )
                    Box(
                        modifier = Modifier
                            .offset(x = if (isUser) (-7).dp else 9.dp, y = 9.dp)
                            .size(5.5.dp)
                            .clip(CircleShape)
                            .background(surfaceColor, CircleShape)
                            .dsSurfaceInnerRim(shape = CircleShape, tier = DsSurfaceRimTier.FLOATING),
                    )
                }
            }
        }

        // Elevated charge-up actor rendered above the pill/grid so it never clips
        activeCharge?.let { charge ->
            val scale = 1.08f + charge.level * 1.38f
            val wiggleAmp = charge.level * charge.level * 4.5f
            val wiggleX = sin(charge.timeSec * 52f) * wiggleAmp
            val wiggleRot = cos(charge.timeSec * 44f) * (charge.level * 11f)
            val haloSize = (56f + charge.level * 36f).dp
            val haloAlpha = (0.16f + charge.level * 0.34f).coerceIn(0f, 0.52f)
            val haloPx = with(density) { haloSize.toPx() }
            val actorBoxPx = with(density) { 48.dp.toPx() }

            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (charge.centerInPicker.x - haloPx * 0.5f).roundToInt(),
                            (charge.centerInPicker.y - haloPx * 0.5f - charge.level * 18f * density.density).roundToInt(),
                        )
                    }
                    .size(haloSize)
                    .graphicsLayer { alpha = haloAlpha }
                    .background(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color(0xFFFFB300).copy(alpha = 0.65f),
                                Color(0xFFFF6D00).copy(alpha = 0.18f),
                                Color.Transparent,
                            ),
                        ),
                        shape = CircleShape,
                    ),
            )

            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (charge.centerInPicker.x - actorBoxPx * 0.5f).roundToInt(),
                            (charge.centerInPicker.y - actorBoxPx * 0.5f - charge.level * 18f * density.density).roundToInt(),
                        )
                    }
                    .size(48.dp)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = wiggleX
                        rotationZ = wiggleRot
                        transformOrigin = TransformOrigin.Center
                    },
                contentAlignment = Alignment.Center,
            ) {
                ReactionAnimatedEmoji(
                    emoji = charge.emoji,
                    size = 30.dp,
                    animated = !reducedMotion,
                )
            }
        }
    }
}

@Composable
private fun ReactionInteractiveEmojiCell(
    emoji: String,
    staggerIndex: Int,
    pickerRootCoords: LayoutCoordinates?,
    activeCharge: ActiveEmojiCharge?,
    repulsionRadiusPx: Float,
    maxRepulsionPushPx: Float,
    reducedMotion: Boolean,
    onChargeUpdate: (ActiveEmojiCharge?) -> Unit,
    onReleaseSelect: (emoji: String, startWindowOffset: Offset, chargeLevel: Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var cellCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val latestCellCoords by rememberUpdatedState(cellCoords)
    val latestPickerRoot by rememberUpdatedState(pickerRootCoords)
    val latestOnChargeUpdate by rememberUpdatedState(onChargeUpdate)
    val latestOnReleaseSelect by rememberUpdatedState(onReleaseSelect)
    val enterScale = remember(emoji, staggerIndex) { Animatable(if (reducedMotion) 1f else 0.24f) }
    val enterAlpha = remember(emoji, staggerIndex) { Animatable(if (reducedMotion) 1f else 0f) }

    LaunchedEffect(emoji, staggerIndex, reducedMotion) {
        if (reducedMotion) {
            enterScale.snapTo(1f)
            enterAlpha.snapTo(1f)
        } else {
            delay(18L + staggerIndex * 22L)
            launch {
                enterAlpha.animateTo(1f, AppMotion.Optical.fadeIn(AppMotion.Durations.REACTION_PICKER_FADE, reducedMotion))
            }
            enterScale.animateTo(
                targetValue = 1f,
                animationSpec = AppMotion.Springs.reactionPickerCellEnter(reducedMotion),
            )
        }
    }

    // Cells can detach while the lazy grid scrolls or the room closes.
    val myCenter = cellCoords?.takeIf { it.isAttached }?.let { cell ->
        pickerRootCoords?.takeIf { it.isAttached }?.let { root ->
            runCatching { root.localPositionOf(cell, Offset(cell.size.width * 0.5f, cell.size.height * 0.5f)) }.getOrNull()
        }
    }
    val isSelfCharging = activeCharge != null && activeCharge.emoji == emoji && myCenter?.let { center ->
        hypot(center.x - activeCharge.centerInPicker.x, center.y - activeCharge.centerInPicker.y) < 12f
    } == true

    var repelX = 0f
    var repelY = 0f
    var repelScale = 1f
    if (!reducedMotion && activeCharge != null && !isSelfCharging && myCenter != null) {
        val dx = myCenter.x - activeCharge.centerInPicker.x
        val dy = myCenter.y - activeCharge.centerInPicker.y
        val dist = hypot(dx, dy)
        if (dist in 1f..repulsionRadiusPx) {
            val falloff = (1f - dist / repulsionRadiusPx)
            val push = falloff * falloff * maxRepulsionPushPx * (0.35f + activeCharge.level * 0.65f)
            repelX = (dx / dist) * push
            repelY = (dy / dist) * push
            repelScale = 1f - falloff * (0.28f * (0.3f + activeCharge.level * 0.7f))
        }
    }

    Box(
        modifier = modifier
            .onGloballyPositioned { cellCoords = it }
            .graphicsLayer {
                scaleX = enterScale.value * repelScale
                scaleY = enterScale.value * repelScale
                translationX = repelX
                translationY = repelY
                alpha = if (isSelfCharging) 0f else enterAlpha.value
            }
            .pointerInput(emoji) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downPos = down.position
                    var movedTooFar = false
                    var charging = false
                    var chargeLevel = 0f
                    var chargeJob: Job? = null

                    val cellNow = latestCellCoords
                    val rootNow = latestPickerRoot
                    val screenCenterNow = cellNow?.gestureScreenBounds()?.center ?: Offset.Zero
                    val pickerCenterNow = if (cellNow != null && rootNow != null && cellNow.isAttached && rootNow.isAttached) {
                        runCatching {
                            rootNow.localPositionOf(cellNow, Offset(cellNow.size.width * 0.5f, cellNow.size.height * 0.5f))
                        }.getOrDefault(Offset.Zero)
                    } else Offset.Zero

                    chargeJob = scope.launch {
                        delay(160L)
                        charging = true
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        val startNanos = System.nanoTime()
                        var peakedHaptic = false
                        while (true) {
                            withFrameNanos { now ->
                                val elapsedSec = (now - startNanos) / 1_000_000_000f
                                chargeLevel = (elapsedSec / 0.88f).coerceIn(0f, 1f)
                                if (chargeLevel >= 0.98f && !peakedHaptic) {
                                    peakedHaptic = true
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                latestOnChargeUpdate(
                                    ActiveEmojiCharge(
                                        emoji = emoji,
                                        centerInPicker = pickerCenterNow,
                                        windowCenter = screenCenterNow,
                                        level = chargeLevel,
                                        timeSec = elapsedSec,
                                    ),
                                )
                            }
                        }
                    }

                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!charging && change.isConsumed) {
                                movedTooFar = true
                                break
                            }
                            if (!change.pressed) {
                                chargeJob.cancel()
                                if (!movedTooFar) {
                                    change.consume()
                                    if (!charging) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                    latestOnReleaseSelect(emoji, screenCenterNow, if (charging) chargeLevel.coerceAtLeast(0.18f) else 0f)
                                } else {
                                    latestOnChargeUpdate(null)
                                }
                                break
                            }
                            if (!charging) {
                                val dist = hypot(change.position.x - downPos.x, change.position.y - downPos.y)
                                if (dist > viewConfiguration.touchSlop) {
                                    movedTooFar = true
                                    chargeJob.cancel()
                                    latestOnChargeUpdate(null)
                                    break
                                }
                            } else {
                                change.consume()
                            }
                        }
                    } finally {
                        chargeJob.cancel()
                        latestOnChargeUpdate(null)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        ReactionAnimatedEmoji(
            emoji = emoji,
            size = 28.dp,
            animated = !reducedMotion,
        )
    }
}

@Composable
private fun ReactionAnimatedEmoji(
    emoji: String,
    size: Dp,
    animated: Boolean,
    modifier: Modifier = Modifier,
) {
    val codepoint = remember(emoji) { TeamDotNotoAvatarCatalog.unicodeToCodepoint(emoji) }
    if (codepoint.isNotEmpty()) {
        TeamDotNotoAvatarImage(
            codepoint = codepoint,
            animated = animated,
            size = size,
            modifier = modifier,
        )
    } else {
        Text(
            text = emoji,
            fontSize = (size.value * 0.82f).sp,
            lineHeight = (size.value * 0.92f).sp,
            modifier = modifier,
        )
    }
}

private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
    if (edge1 <= edge0) return 1f
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}
