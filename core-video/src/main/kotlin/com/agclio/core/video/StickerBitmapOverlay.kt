package com.agclio.core.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.OverlaySettings
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.StaticOverlaySettings
import kotlin.math.min

/**
 * GPU [BitmapOverlay] rendering timed PNG/image/sticker overlays (and static image PiP items)
 * with optional shape masking (`circle` / `rounded_rect`), entrance animations (`pop`, `slide_up`,
 * `fade`), and unified [TransformKeyframe] interpolation per frame.
 */
@OptIn(UnstableApi::class)
internal class StickerBitmapOverlay(
    private val context: Context,
    private val uri: Uri,
    private val outStartMs: Long,
    private val outEndMs: Long,
    private val anchorX: Float,
    private val anchorY: Float,
    private val baseScale: Float = 0.35f,
    private val baseRotationDegrees: Float = 0f,
    private val baseOpacity: Float = 1f,
    private val entranceAnim: OverlayEntranceAnim = OverlayEntranceAnim.NONE,
    private val mask: MaskSpec? = null,
    private val keyframes: List<TransformKeyframe> = emptyList(),
) : BitmapOverlay() {

    private var cachedBitmap: Bitmap? = null
    private val invisibleBitmap: Bitmap by lazy {
        Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val timeMs = presentationTimeUs / 1000L
        if (timeMs < outStartMs || timeMs >= outEndMs) {
            return invisibleBitmap
        }
        cachedBitmap?.let { if (!it.isRecycled) return it }
        val loaded = decodeMaskedBitmap() ?: return invisibleBitmap
        cachedBitmap = loaded
        return loaded
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
        val timeMs = presentationTimeUs / 1000L
        if (timeMs < outStartMs || timeMs >= outEndMs) {
            return StaticOverlaySettings.Builder()
                .setAlphaScale(0f)
                .build()
        }
        val elapsedMs = (timeMs - outStartMs).coerceAtLeast(0L)
        val kf = KeyframeInterpolator.evaluate(
            keyframes = keyframes,
            timeMs = elapsedMs,
            fallback = KeyframeInterpolator.TransformState(
                scale = baseScale,
                translateX = 0f,
                translateY = 0f,
                rotationDegrees = baseRotationDegrees,
                opacity = baseOpacity,
            ),
        )
        val entrance = KeyframeInterpolator.evaluateEntrance(entranceAnim, elapsedMs)
        val finalScale = (kf.scale * entrance.scale).coerceIn(0.05f, 3.0f)
        val finalAlpha = (kf.opacity * entrance.opacity).coerceIn(0f, 1f)
        val finalRot = kf.rotationDegrees + entrance.rotationDegrees

        // Convert top-left normalized anchor [0..1] to Media3 background NDC [-1..1]
        val bgX = ((anchorX.coerceIn(0f, 1f) * 2f) - 1f + kf.translateX + entrance.translateX).coerceIn(-1.5f, 1.5f)
        val bgY = (1f - (anchorY.coerceIn(0f, 1f) * 2f) + kf.translateY + entrance.translateY).coerceIn(-1.5f, 1.5f)

        return StaticOverlaySettings.Builder()
            .setOverlayFrameAnchor(0f, 0f)
            .setBackgroundFrameAnchor(bgX, bgY)
            .setScale(finalScale, finalScale)
            .setRotationDegrees(finalRot)
            .setAlphaScale(finalAlpha)
            .build()
    }

    private fun decodeMaskedBitmap(): Bitmap? {
        val decoded = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }.getOrNull() ?: return null

        val maxSide = 720
        val scaled = if (decoded.width > maxSide || decoded.height > maxSide) {
            val ratio = maxSide.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
            val w = (decoded.width * ratio).toInt().coerceAtLeast(2)
            val h = (decoded.height * ratio).toInt().coerceAtLeast(2)
            Bitmap.createScaledBitmap(decoded, w, h, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }

        val activeMask = mask?.takeIf { it.kind == MaskKind.CIRCLE || it.kind == MaskKind.ROUNDED_RECT }
            ?: return scaled

        val out = Bitmap.createBitmap(scaled.width, scaled.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val path = Path()
        val rect = RectF(0f, 0f, scaled.width.toFloat(), scaled.height.toFloat())
        when (activeMask.kind) {
            MaskKind.CIRCLE -> {
                val radius = min(scaled.width, scaled.height) * 0.5f
                path.addCircle(rect.centerX(), rect.centerY(), radius, Path.Direction.CW)
            }
            MaskKind.ROUNDED_RECT -> {
                val r = min(scaled.width, scaled.height) * activeMask.cornerRadius.coerceIn(0f, 0.5f)
                path.addRoundRect(rect, r, r, Path.Direction.CW)
            }
            else -> path.addRect(rect, Path.Direction.CW)
        }
        canvas.clipPath(path)
        canvas.drawBitmap(scaled, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        scaled.recycle()
        return out
    }

    companion object {
        fun anchorForPosition(position: OverlayPosition, customX: Float?, customY: Float?): Pair<Float, Float> {
            val defaultPair = when (position) {
                OverlayPosition.TOP -> 0.5f to 0.18f
                OverlayPosition.CENTER -> 0.5f to 0.5f
                OverlayPosition.BOTTOM -> 0.5f to 0.72f
                OverlayPosition.TOP_LEFT -> 0.22f to 0.18f
                OverlayPosition.TOP_RIGHT -> 0.78f to 0.18f
                OverlayPosition.BOTTOM_LEFT -> 0.22f to 0.72f
                OverlayPosition.BOTTOM_RIGHT -> 0.78f to 0.72f
            }
            return (customX ?: defaultPair.first) to (customY ?: defaultPair.second)
        }
    }
}
