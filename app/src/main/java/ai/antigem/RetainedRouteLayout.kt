package ai.antigem

import ai.antigem.navigation.AppPredictiveBackState
import ai.antigem.navigation.appPredictiveBackBackground
import ai.antigem.navigation.appPredictiveBackForeground
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.zIndex

/** Keep routes composed; only the active route and its predictive Back preview are placed.
 * The previous route stays underneath and does not become the active route until commit.
 */
internal fun Modifier.placeRouteContent(
    visible: Boolean,
    preview: Boolean = false,
    keepMeasured: Boolean = false,
    backProgress: AppPredictiveBackState
): Modifier = this
    .zIndex(if (preview && !visible) -1f else 0f)
    .then(
        when {
            visible -> Modifier.appPredictiveBackForeground(backProgress)
            preview -> Modifier.appPredictiveBackBackground(backProgress)
            else -> Modifier
        }
    )
    .layout { measurable, constraints ->
        // The route host is full-screen. Keep hidden content composed but do not
        // measure its subtree when the outer size is already known.
        val keepMeasuredNow = keepMeasured && backProgress.isPreviewActive
        if (!visible && !preview && !keepMeasuredNow && constraints.hasFixedWidth && constraints.hasFixedHeight) {
            layout(constraints.minWidth, constraints.minHeight) {}
        } else {
            val content = measurable.measure(constraints)
            layout(content.width, content.height) {
                if (visible || preview) content.place(0, 0)
            }
        }
    }
