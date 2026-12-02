package ai.antigem

import ai.antigem.navigation.appPredictiveBackForeground
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.zIndex

/** Keep routes composed; only the active route and its predictive Back preview are placed.
 * The previous route stays underneath and does not become the active route until commit.
 */
internal fun Modifier.placeRouteContent(
    visible: Boolean,
    preview: Boolean = false,
    backProgress: State<Float>
): Modifier = this
    .zIndex(if (preview && !visible) -1f else 0f)
    .then(if (visible) Modifier.appPredictiveBackForeground(backProgress) else Modifier)
    .layout { measurable, constraints ->
        val content = measurable.measure(constraints)
        layout(content.width, content.height) {
            if (visible || preview) content.place(0, 0)
        }
    }
