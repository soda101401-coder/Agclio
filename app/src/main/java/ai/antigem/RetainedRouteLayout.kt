package ai.antigem

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout

/** Keeps a route composed while excluding its hidden content from placement and hit testing. */
internal fun Modifier.placeRouteContent(visible: Boolean): Modifier = layout { measurable, constraints ->
    val content = measurable.measure(constraints)
    layout(content.width, content.height) {
        if (visible) content.place(0, 0)
    }
}
