package ai.antigem.theme

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** A delayed GPU readback must not restart a theme transition that has already expired. */
internal suspend fun captureThemeFrame(capture: suspend () -> ImageBitmap): ImageBitmap? = try {
    withTimeoutOrNull(AppMotion.Durations.NORMAL.toLong()) { capture() }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null // Snapshot capture is optional; live content is already drawn.
}
