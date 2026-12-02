package ai.antigem.ui.components

import androidx.compose.foundation.Image
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import ai.antigem.core.resources.R

/** Theme-adaptive Agclio brand icon, using the same geometry as the launcher. */
@Composable
fun AppIconImage(contentDescription: String?, modifier: Modifier = Modifier, showBackground: Boolean = true) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val graphite = Color(0xFF141414)
    val warmWhite = Color(0xFFF5F5F2)
    Box(modifier.clipToBounds()) {
        val layer = Modifier.matchParentSize().graphicsLayer { scaleX = 1.5f; scaleY = 1.5f }
        if (showBackground) Image(
            painter = painterResource(id = R.drawable.ic_launcher_background),
            colorFilter = ColorFilter.tint(if (dark) graphite else warmWhite),
            contentDescription = null,
            contentScale = ContentScale.FillBounds,
            modifier = layer
        )
        Image(
            painter = painterResource(id = R.drawable.ic_launcher_foreground),
            colorFilter = ColorFilter.tint(if (dark) warmWhite else graphite),
            contentDescription = contentDescription,
            contentScale = ContentScale.FillBounds,
            modifier = layer
        )
    }
}
