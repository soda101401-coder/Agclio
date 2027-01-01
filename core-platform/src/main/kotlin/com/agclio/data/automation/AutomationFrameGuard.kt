package com.agclio.data.automation

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Structured refusal codes adapted from Skydive/Freefall so models receive
 * unambiguous, actionable signals instead of guessing whether to retry.
 */
enum class PhoneRefusal(val code: String) {
    SCREEN_CHANGED_LOOK_AGAIN("screen_changed_look_again"),
    SCREEN_CONTROL_PAUSED("screen_control_paused"),
    HUMAN_TOUCH_INTERRUPT("human_touch_interrupt"),
    STALE_ELEMENT("stale_element"),
    OUT_OF_BOUNDS("out_of_bounds"),
    DUPLICATE_SCROLL_ON_FRAME("duplicate_scroll_on_frame"),
    UNSUPPORTED_ACTION("unsupported_action"),
}

internal fun refusalMessage(refusal: PhoneRefusal, detail: String): String =
    "[${refusal.code}] $detail"

/**
 * Snapshot of a captured screenshot frame bound to a monotonic [windowGeneration].
 * Used to guard coordinate-based actions without requiring a live video stream.
 */
data class FrameObservation(
    val frameId: String,
    val windowGeneration: Long,
    val imageWidth: Int,
    val imageHeight: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val capturedAtMs: Long,
    val region: ScreenshotRegion? = null,
)

sealed class CoordResolution {
    data class Valid(val x: Float, val y: Float) : CoordResolution()
    data class Refused(val refusal: PhoneRefusal, val message: String) : CoordResolution()
}

sealed class ScrollClaim {
    data object Allowed : ScrollClaim()
    data class Refused(val refusal: PhoneRefusal, val message: String) : ScrollClaim()
}

data class ScrollSwipePoints(
    val fromX: Float,
    val fromY: Float,
    val toX: Float,
    val toY: Float,
)

/**
 * Pure-Kotlin non-video frame freshness & coordinate guard.
 *
 * Combines Joyride's 64-frame epoch ring buffer + single-scroll-per-frame discipline
 * with Skydive-Py's generation invalidation and Freefall's structured refusals.
 */
class AutomationFrameGuard(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxCachedFrames: Int = DEFAULT_MAX_CACHED_FRAMES,
) {
    init {
        require(maxCachedFrames > 0) { "maxCachedFrames must be positive." }
    }

    private val lock = Any()
    private val frames = LinkedHashMap<String, FrameObservation>(maxCachedFrames, 0.75f, false)
    private val spentScrollFrames = HashSet<String>()

    fun recordScreenshot(
        windowGeneration: Long,
        imageWidth: Int,
        imageHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        region: ScreenshotRegion? = null,
    ): FrameObservation {
        region?.requireInside(screenWidth, screenHeight)
        require(imageWidth > 0 && imageHeight > 0 && screenWidth > 0 && screenHeight > 0) {
            "Frame and screen dimensions must be positive."
        }
        val id = "f${sequence.incrementAndGet()}"
        val obs = FrameObservation(
            frameId = id,
            windowGeneration = windowGeneration,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            capturedAtMs = nowMs(),
            region = region,
        )
        synchronized(lock) {
            // A generation change clears the entire map, so the first entry represents all frames.
            val first = frames.values.firstOrNull()
            if (first != null && first.windowGeneration != windowGeneration) {
                frames.clear()
                spentScrollFrames.clear()
            }
            frames[id] = obs
            while (frames.size > maxCachedFrames) {
                val oldest = frames.keys.iterator().next()
                frames.remove(oldest)
                spentScrollFrames.remove(oldest)
            }
        }
        return obs
    }

    /** Clears all cached frame observations on window transition, human touch, or pause/stop. */
    fun invalidate() {
        synchronized(lock) {
            frames.clear()
            spentScrollFrames.clear()
        }
    }

    fun get(frameId: String): FrameObservation? = synchronized(lock) { frames[frameId] }

    /**
     * Resolves and validates `(rawX, rawY)` for coordinate actions.
     *
     * - When [frameId] is provided, verifies the frame exists and still matches
     *   [currentWindowGeneration] and display dimensions; otherwise refuses with
     *   [PhoneRefusal.SCREEN_CHANGED_LOOK_AGAIN].
     * - When [imageCoordinates] is true (requires [frameId]), validates `(rawX, rawY)` in
     *   image pixel bounds `[0, imageWidth) x [0, imageHeight)` and scales to display pixels.
     * - Otherwise validates `(rawX, rawY)` directly in display pixel bounds `[0, screenWidth) x [0, screenHeight)`.
     */
    fun resolveCoordinates(
        frameId: String?,
        rawX: Float,
        rawY: Float,
        currentWindowGeneration: Long,
        screenWidth: Int,
        screenHeight: Int,
        imageCoordinates: Boolean = false,
    ): CoordResolution {
        if (!rawX.isFinite() || !rawY.isFinite()) {
            return CoordResolution.Refused(
                PhoneRefusal.OUT_OF_BOUNDS,
                refusalMessage(PhoneRefusal.OUT_OF_BOUNDS, "Coordinates must be finite numbers."),
            )
        }
        if (screenWidth <= 0 || screenHeight <= 0) {
            return CoordResolution.Refused(
                PhoneRefusal.OUT_OF_BOUNDS,
                refusalMessage(PhoneRefusal.OUT_OF_BOUNDS, "Display dimensions unavailable."),
            )
        }
        val trimmedFrame = frameId?.trim()?.ifBlank { null }
        if (imageCoordinates && trimmedFrame == null) {
            return CoordResolution.Refused(
                PhoneRefusal.UNSUPPORTED_ACTION,
                refusalMessage(
                    PhoneRefusal.UNSUPPORTED_ACTION,
                    "image_coordinates=true requires frame_id from android_screenshot.",
                ),
            )
        }
        val obs = if (trimmedFrame != null) {
            val found = synchronized(lock) { frames[trimmedFrame] }
            if (found == null ||
                found.windowGeneration != currentWindowGeneration ||
                found.screenWidth != screenWidth ||
                found.screenHeight != screenHeight
            ) {
                return CoordResolution.Refused(
                    PhoneRefusal.SCREEN_CHANGED_LOOK_AGAIN,
                    refusalMessage(
                        PhoneRefusal.SCREEN_CHANGED_LOOK_AGAIN,
                        "Screen changed since frame $trimmedFrame. Take a fresh screenshot or UI tree before acting.",
                    ),
                )
            }
            found
        } else null

        if (imageCoordinates && obs != null) {
            if (rawX < 0f || rawY < 0f || rawX >= obs.imageWidth.toFloat() || rawY >= obs.imageHeight.toFloat()) {
                return CoordResolution.Refused(
                    PhoneRefusal.OUT_OF_BOUNDS,
                    refusalMessage(
                        PhoneRefusal.OUT_OF_BOUNDS,
                        "Image coordinate (${rawX.roundToInt()},${rawY.roundToInt()}) is outside frame ${obs.frameId} (${obs.imageWidth}x${obs.imageHeight}).",
                    ),
                )
            }
            val area = obs.region
            val left = area?.x ?: 0
            val top = area?.y ?: 0
            val width = area?.width ?: screenWidth
            val height = area?.height ?: screenHeight
            val scaledX = left + (rawX * width / obs.imageWidth).coerceIn(0f, (width - 1).toFloat())
            val scaledY = top + (rawY * height / obs.imageHeight).coerceIn(0f, (height - 1).toFloat())
            return CoordResolution.Valid(scaledX, scaledY)
        }

        if (rawX < 0f || rawY < 0f || rawX >= screenWidth.toFloat() || rawY >= screenHeight.toFloat()) {
            return CoordResolution.Refused(
                PhoneRefusal.OUT_OF_BOUNDS,
                refusalMessage(
                    PhoneRefusal.OUT_OF_BOUNDS,
                    "Coordinate (${rawX.roundToInt()},${rawY.roundToInt()}) is outside display (${screenWidth}x${screenHeight}).",
                ),
            )
        }
        return CoordResolution.Valid(rawX, rawY)
    }

    /**
     * Prevents duplicate blind scrolls against the same screenshot frame (Joyride `spentScrollStamps`).
     */
    fun claimScroll(
        frameId: String?, currentWindowGeneration: Long,
        screenWidth: Int? = null, screenHeight: Int? = null,
    ): ScrollClaim {
        val trimmed = frameId?.trim()?.ifBlank { null } ?: return ScrollClaim.Allowed
        synchronized(lock) {
            val obs = frames[trimmed]
            if (obs == null || obs.windowGeneration != currentWindowGeneration ||
                (screenWidth != null && obs.screenWidth != screenWidth) ||
                (screenHeight != null && obs.screenHeight != screenHeight)
            ) {
                return ScrollClaim.Refused(
                    PhoneRefusal.SCREEN_CHANGED_LOOK_AGAIN,
                    refusalMessage(
                        PhoneRefusal.SCREEN_CHANGED_LOOK_AGAIN,
                        "Screen changed since frame $trimmed. Take a fresh screenshot before scrolling again.",
                    ),
                )
            }
            if (!spentScrollFrames.add(trimmed)) {
                return ScrollClaim.Refused(
                    PhoneRefusal.DUPLICATE_SCROLL_ON_FRAME,
                    refusalMessage(
                        PhoneRefusal.DUPLICATE_SCROLL_ON_FRAME,
                        "Frame $trimmed was already scrolled. Read the updated screen before scrolling again.",
                    ),
                )
            }
        }
        return ScrollClaim.Allowed
    }

    companion object {
        // Frame tokens from different display guards never alias (e.g. both first frames f1).
        private val sequence = AtomicLong(0L)
        const val DEFAULT_MAX_CACHED_FRAMES = 64

        /**
         * Edge-clamping and proportional diagonal scaling ported from Joyride
         * (`commands.mjs:135-136`, `android.mjs:40-42`).
         *
         * Keeps both start and end strictly inside `[0, width - 1] x [0, height - 1]`
         * while preserving direction even when `(originX, originY)` is near an edge.
         */
        fun clampedScrollSwipe(
            originX: Float,
            originY: Float,
            dx: Float,
            dy: Float,
            width: Int,
            height: Int,
        ): ScrollSwipePoints? {
            if (width <= 1 || height <= 1 || !originX.isFinite() || !originY.isFinite() ||
                !dx.isFinite() || !dy.isFinite() || (dx == 0f && dy == 0f)
            ) return null
            val maxX = (width - 1).toFloat()
            val maxY = (height - 1).toFloat()
            val scale = max(1f, max(abs(dx) / maxX, abs(dy) / maxY))
            val scaledDx = dx / scale
            val scaledDy = dy / scale
            val startX = clampOrigin(originX, scaledDx, maxX)
            val startY = clampOrigin(originY, scaledDy, maxY)
            val endX = (startX + scaledDx).coerceIn(0f, maxX)
            val endY = (startY + scaledDy).coerceIn(0f, maxY)
            return ScrollSwipePoints(startX, startY, endX, endY)
        }

        private fun clampOrigin(origin: Float, delta: Float, maxCoord: Float): Float {
            val low = max(0f, -delta)
            val high = min(maxCoord, maxCoord - delta)
            return origin.coerceIn(low, max(low, high))
        }
    }
}
