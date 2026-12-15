package ai.antigem.ui.drawer

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.pressScaleFeedback
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

@Composable
internal fun WorkspaceCardDeck(
    chatCount: Int,
    isOpenGroup: Boolean,
    card: Color,
    colors: ColorScheme,
    headerInteraction: MutableInteractionSource,
    modifier: Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    val reducedMotion = AgclioDesign.reducedMotion
    val rimCount = when {
        chatCount >= 3 -> 2
        chatCount == 2 -> 1
        else -> 0
    }
    val peekStep = 5.dp
    val deckPeekPx = with(density) { peekStep.toPx() }
    val cardCorner = boundedWorkspaceCardCorner(AgclioDesign.radii.cardGroup, AgclioDesign.radii.cardGroup)
    val rim1Corner = boundedWorkspaceCardCorner((cardCorner - 2.dp).coerceAtLeast(4.dp), cardCorner)
    val rim2Corner = boundedWorkspaceCardCorner((cardCorner - 4.dp).coerceAtLeast(3.dp), cardCorner)
    val cardShape = RoundedCornerShape(cardCorner)
    val expandProgress by animateFloatAsState(
        targetValue = if (isOpenGroup) 1f else 0f,
        animationSpec = AppMotion.Springs.gentle(reducedMotion),
        label = "ws_deck_expand_progress",
    )
    val deckBottomPadding by animateDpAsState(
        targetValue = if (!isOpenGroup && rimCount > 0) peekStep * rimCount else 0.dp,
        animationSpec = AppMotion.Springs.gentle(reducedMotion),
        label = "ws_deck_bottom_padding",
    )
    val deckAlpha = if (rimCount > 0) (1f - expandProgress * 1.4f).coerceIn(0f, 1f) else 0f
    Box(modifier) {
        // Decorative rims must never measure the header or move the next workspace.
        if (deckAlpha > 0.01f) {
            Box(Modifier.matchParentSize()) {
                if (rimCount >= 2) {
                    val rim2Shape = RoundedCornerShape(rim2Corner)
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp)
                            .height(48.dp)
                            .graphicsLayer {
                                val p = expandProgress.coerceIn(0f, 1f)
                                alpha = deckAlpha * 0.85f
                                translationY = if (reducedMotion) 0f else -deckPeekPx * 2.4f * p
                                scaleX = if (reducedMotion) 1f else 1f + 0.08f * p
                                transformOrigin = TransformOrigin(0.5f, 0f)
                            }
                            .clip(rim2Shape)
                            .background(colors.surfaceContainerHighest.copy(alpha = 0.56f))
                            .border(
                                width = AgclioDesign.borders.hairline,
                                color = colors.outlineVariant.copy(alpha = 0.28f),
                                shape = rim2Shape,
                            )
                    )
                }
                if (rimCount >= 1) {
                    val rim1Shape = RoundedCornerShape(rim1Corner)
                    val rim1BottomOffset = if (rimCount >= 2) peekStep else 0.dp
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp)
                            .padding(bottom = rim1BottomOffset)
                            .height(48.dp)
                            .graphicsLayer {
                                val p = expandProgress.coerceIn(0f, 1f)
                                alpha = deckAlpha
                                translationY = if (reducedMotion) 0f else -deckPeekPx * 1.3f * p
                                scaleX = if (reducedMotion) 1f else 1f + 0.045f * p
                                transformOrigin = TransformOrigin(0.5f, 0f)
                            }
                            .clip(rim1Shape)
                            .background(colors.surfaceContainerHigh.copy(alpha = 0.82f))
                            .border(
                                width = AgclioDesign.borders.hairline,
                                color = colors.outlineVariant.copy(alpha = 0.42f),
                                shape = rim1Shape,
                            )
                    )
                }
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = deckBottomPadding.coerceAtLeast(0.dp))
                .pressScaleFeedback(
                    interactionSource = headerInteraction,
                    pressedScale = 0.985f,
                    pressedAlpha = 1f,
                )
                .clip(cardShape)
                .background(card)
                .border(
                    width = AgclioDesign.borders.hairline,
                    color = colors.outlineVariant.copy(alpha = 0.24f),
                    shape = cardShape,
                ),
            content = content,
        )
    }
}

@Composable
internal fun Modifier.workspaceDeckRowMotion(
    unfold: Transition<EnterExitState>,
    index: Int,
): Modifier {
    if (index >= 6 || AgclioDesign.reducedMotion) return this
    val rowProgress by unfold.animateFloat(
        transitionSpec = {
            if (targetState == EnterExitState.Visible) {
                tween(
                    durationMillis = AppMotion.Durations.NORMAL,
                    delayMillis = (index * 28).coerceAtMost(112),
                    easing = AppMotion.Easings.EmphasizedDecelerate,
                )
            } else {
                AppMotion.standardTween(AppMotion.Durations.FAST, false)
            }
        },
        label = "ws_row_unfold_$index",
    ) { state -> if (state == EnterExitState.Visible) 1f else 0f }
    val rowOffsetPx = with(LocalDensity.current) { (10.dp + (index.coerceAtMost(4) * 3).dp).toPx() }
    return graphicsLayer {
        val p = rowProgress.coerceIn(0f, 1f)
        alpha = p
        translationY = -rowOffsetPx * (1f - p)
        scaleX = 0.96f + 0.04f * p
        scaleY = scaleX
        transformOrigin = TransformOrigin(0.5f, 0f)
    }
}
