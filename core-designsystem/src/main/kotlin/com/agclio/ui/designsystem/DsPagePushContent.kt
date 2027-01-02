package com.agclio.ui.designsystem

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion

/**
 * An in-place stack of full screens, as opposed to morphing content within a card.
 * The frame must accompany its own moving destination (including headers, insets
 * and material source). A common frame outside AnimatedContent leaves the
 * overlapping destinations transparent during the push/pop.
 */
@Composable
fun <T> DsPagePushContent(
    targetState: T,
    forward: (initial: T, target: T) -> Boolean,
    modifier: Modifier = Modifier,
    label: String = "page_push",
    content: @Composable (T) -> Unit,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    AnimatedContent(
        targetState = targetState,
        modifier = modifier.fillMaxSize().clipToBounds(),
        transitionSpec = {
            AppMotion.Transitions.horizontalPush(
                forward = forward(initialState, this.targetState),
                reducedMotion = reducedMotion,
            )
        },
        label = label,
    ) { shown ->
        val isTarget = shown == targetState
        val isMoving = transition.currentState != transition.targetState
        CompositionLocalProvider(LocalMaterialPageActive provides isTarget) {
            DsRouteMotionHold(isMoving = isMoving || !isTarget) {
                DsPageFrame(modifier = Modifier.fillMaxSize()) {
                    content(shown)
                }
            }
        }
    }
}
