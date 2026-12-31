package com.agclio.core.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.media.FaceDetector
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.inspector.frame.FrameExtractor
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Offline 16:9 -> 9:16 subject & face tracker for short-form vertical reframing.
 *
 * Uses Android's built-in [FaceDetector] (zero external ML model bloat) with a
 * luminance-contrast saliency fallback for non-human product shots, followed by
 * a deadband + EMA trajectory smoother identical to Rust `compute_auto_reframe`.
 */
object VideoAutoReframer {
    private const val DETECT_WIDTH = 320
    private const val DETECT_HEIGHT = 180
    private const val MAX_FACES = 3
    private const val MIN_FACE_CONFIDENCE = 0.35f

    /**
     * Pure-Kotlin deterministic trajectory smoother matching Rust `agclio_video_plan::compute_auto_reframe`.
     * Safe to run in JVM unit tests and on-device without Media3 or Android framework dependencies.
     */
    fun computeAutoReframe(
        srcWidth: Int,
        srcHeight: Int,
        targetAspect: AspectRatio,
        samples: List<SubjectSample>,
        config: ReframeConfig = ReframeConfig(),
    ): ReframeResult {
        val sw = max(1, srcWidth).toFloat()
        val sh = max(1, srcHeight).toFloat()
        val srcRatio = sw / sh
        val targetRatio = when (targetAspect) {
            AspectRatio.PORTRAIT_9X16 -> 9f / 16f
            AspectRatio.LANDSCAPE_16X9 -> 16f / 9f
            AspectRatio.SQUARE_1X1 -> 1f
            AspectRatio.ORIGINAL -> srcRatio
        }

        val (winW, winH) = when {
            srcRatio > targetRatio + 1e-3f -> (targetRatio / srcRatio).coerceIn(0.15f, 1f) to 1f
            targetRatio > srcRatio + 1e-3f -> 1f to (srcRatio / targetRatio).coerceIn(0.15f, 1f)
            else -> 1f to 1f
        }

        val alpha = config.smoothingAlpha.coerceIn(0.05f, 1f)
        val deadband = config.deadband.coerceIn(0f, 0.25f)
        val minGap = config.minKeyframeGapMs.coerceAtLeast(100L)
        val maxKf = config.maxKeyframes.coerceIn(2, 64)

        val ordered = samples.sortedBy { it.timeMs }
        val detectedCount = ordered.count { it.subject != null }

        val firstBox = ordered.firstNotNullOfOrNull { it.subject }
        val halfW = winW * 0.5f
        val halfH = winH * 0.5f
        var curX = (firstBox?.centerX() ?: 0.5f).coerceIn(halfW, 1f - halfW)
        var curY = (firstBox?.centerY() ?: config.defaultFocusY.coerceIn(0.1f, 0.9f))
            .coerceIn(halfH, 1f - halfH)

        val baseCrop = CropRect(
            left = (curX - halfW).coerceIn(0f, 1f - winW),
            top = (curY - halfH).coerceIn(0f, 1f - winH),
            right = (curX + halfW).coerceIn(winW, 1f),
            bottom = (curY + halfH).coerceIn(winH, 1f),
        )

        val keyframes = mutableListOf<TransformKeyframe>()
        val baseX = curX
        val baseY = curY
        var lastEmittedX = baseX
        var lastEmittedY = baseY
        var lastEmittedT: Long? = null

        for (sample in ordered) {
            val subj = sample.subject
            if (subj != null) {
                val targetX = subj.centerX().coerceIn(halfW, 1f - halfW)
                val targetY = subj.centerY().coerceIn(halfH, 1f - halfH)
                curX += alpha * (targetX - curX)
                curY += alpha * (targetY - curY)
            } else {
                val neutralX = 0.5f.coerceIn(halfW, 1f - halfW)
                val neutralY = config.defaultFocusY.coerceIn(halfH, 1f - halfH)
                curX += 0.05f * (neutralX - curX)
                curY += 0.05f * (neutralY - curY)
            }

            val moved = max(abs(curX - lastEmittedX), abs(curY - lastEmittedY))
            val gapOk = lastEmittedT == null || (sample.timeMs - lastEmittedT) >= minGap
            if (moved >= deadband && gapOk && keyframes.size < maxKf) {
                if (keyframes.isEmpty() && sample.timeMs > 0L) {
                    keyframes.add(
                        TransformKeyframe(
                            timeMs = 0L,
                            scale = 1f,
                            translateX = 0f,
                            translateY = 0f,
                            rotationDegrees = 0f,
                            opacity = 1f,
                            easing = EasingKind.EASE_IN_OUT,
                        ),
                    )
                }
                val tx = if (winW < 0.999f) ((baseX - curX) / winW).coerceIn(-0.85f, 0.85f) else 0f
                val ty = if (winH < 0.999f) ((baseY - curY) / winH).coerceIn(-0.85f, 0.85f) else 0f
                keyframes.add(
                    TransformKeyframe(
                        timeMs = sample.timeMs,
                        scale = 1f,
                        translateX = tx,
                        translateY = ty,
                        rotationDegrees = 0f,
                        opacity = 1f,
                        easing = EasingKind.EASE_IN_OUT,
                    ),
                )
                lastEmittedX = curX
                lastEmittedY = curY
                lastEmittedT = sample.timeMs
            }
        }

        return ReframeResult(
            cropRect = baseCrop,
            keyframes = keyframes,
            detectedSampleCount = detectedCount,
            totalSampleCount = ordered.size,
        )
    }

    /**
     * Samples frames across `[startMs, endMs)` using Media3 `FrameExtractor`, runs on-device
     * face detection with saliency fallback, and returns smoothed [ReframeResult].
     */
    @OptIn(UnstableApi::class)
    suspend fun analyzeClip(
        context: Context,
        sourceUri: Uri,
        srcWidth: Int,
        srcHeight: Int,
        startMs: Long,
        endMs: Long,
        targetAspect: AspectRatio = AspectRatio.PORTRAIT_9X16,
        sampleIntervalMs: Long = 500L,
        maxSamples: Int = 24,
        config: ReframeConfig = ReframeConfig(),
    ): ReframeResult = withContext(Dispatchers.Default) {
        val safeEnd = max(startMs + 1L, endMs)
        val duration = safeEnd - startMs
        val step = max(sampleIntervalMs.coerceAtLeast(250L), duration / maxSamples.coerceIn(2, 48))
        val times = buildList {
            var t = startMs
            while (t < safeEnd && size < maxSamples.coerceIn(2, 48)) {
                add(t)
                t += step
            }
            if (isEmpty()) add(startMs)
        }

        var extractor: FrameExtractor? = null
        val samples = mutableListOf<SubjectSample>()
        try {
            val opened = withContext(Dispatchers.Main.immediate) {
                FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(sourceUri))
                    .setSeekParameters(SeekParameters.CLOSEST_SYNC)
                    .setEffects(
                        listOf(
                            Presentation.createForWidthAndHeight(
                                DETECT_WIDTH,
                                DETECT_HEIGHT,
                                Presentation.LAYOUT_SCALE_TO_FIT,
                            ),
                        ),
                    )
                    .build()
                    .also { extractor = it }
            }
            for (t in times) {
                val frame = withContext(Dispatchers.Main.immediate) {
                    opened.getFrame(t).await()
                }
                val box = detectPrimarySubject(frame.bitmap)
                samples.add(SubjectSample(timeMs = (t - startMs).coerceAtLeast(0L), subject = box))
            }
        } finally {
            extractor?.let { ex ->
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    runCatching { ex.close() }
                }
            }
        }

        computeAutoReframe(
            srcWidth = srcWidth,
            srcHeight = srcHeight,
            targetAspect = targetAspect,
            samples = samples,
            config = config,
        )
    }

    /**
     * Detects the dominant face via Android [FaceDetector] (requiring even-width RGB_565 bitmap),
     * falling back to an edge-energy saliency centroid for product / non-human shots.
     */
    internal fun detectPrimarySubject(bitmap: Bitmap, onFace: ((CropRect) -> Unit)? = null): SubjectBox? {
        if (bitmap.width < 16 || bitmap.height < 16) return null
        val evenW = bitmap.width and 1.inv()
        val evenH = bitmap.height and 1.inv()
        if (evenW < 16 || evenH < 16) return null

        val rgb565 = if (bitmap.config == Bitmap.Config.RGB_565 && bitmap.width == evenW && bitmap.height == evenH) {
            bitmap
        } else {
            val cropped = if (bitmap.width == evenW && bitmap.height == evenH) {
                bitmap
            } else {
                Bitmap.createBitmap(bitmap, 0, 0, evenW, evenH)
            }
            val converted = cropped.copy(Bitmap.Config.RGB_565, false)
            if (cropped !== bitmap) cropped.recycle()
            converted
        }

        return try {
            val faces = arrayOfNulls<FaceDetector.Face>(MAX_FACES)
            val count = FaceDetector(rgb565.width, rgb565.height, MAX_FACES).findFaces(rgb565, faces)
            var bestFace: FaceDetector.Face? = null
            var bestScore = -1f
            for (i in 0 until count) {
                val f = faces[i] ?: continue
                val conf = f.confidence()
                if (conf < MIN_FACE_CONFIDENCE) continue
                val score = conf * f.eyesDistance()
                if (score > bestScore) {
                    bestScore = score
                    bestFace = f
                }
            }
            if (bestFace != null) {
                val mid = PointF()
                bestFace.getMidPoint(mid)
                val eyeDist = bestFace.eyesDistance().coerceAtLeast(8f)
                val halfBoxW = (eyeDist * 1.4f) / rgb565.width.toFloat()
                val halfBoxH = (eyeDist * 1.8f) / rgb565.height.toFloat()
                val cx = (mid.x / rgb565.width.toFloat()).coerceIn(0f, 1f)
                val cy = (mid.y / rgb565.height.toFloat()).coerceIn(0f, 1f)
                SubjectBox(
                    left = (cx - halfBoxW).coerceIn(0f, 0.95f),
                    top = (cy - halfBoxH).coerceIn(0f, 0.95f),
                    right = (cx + halfBoxW).coerceIn(0.05f, 1f),
                    bottom = (cy + halfBoxH).coerceIn(0.05f, 1f),
                    confidence = bestFace.confidence().coerceIn(0f, 1f),
                ).also { box -> onFace?.invoke(CropRect(box.left, box.top, box.right, box.bottom)) }
            } else {
                detectSaliencyCentroid(rgb565)
            }
        } finally {
            if (rgb565 !== bitmap) rgb565.recycle()
        }
    }

    /** Lightweight spatial gradient saliency fallback when no human face is present. */
    private fun detectSaliencyCentroid(bitmap: Bitmap): SubjectBox? {
        val w = bitmap.width
        val h = bitmap.height
        val step = 4
        var sumW = 0.0
        var sumX = 0.0
        var sumY = 0.0
        var y = step
        while (y < h - step) {
            var x = step
            while (x < w - step) {
                val c = bitmap.getPixel(x, y)
                val r = bitmap.getPixel(x + step, y)
                val d = bitmap.getPixel(x, y + step)
                val lC = ((c shr 16) and 0xFF) * 3 + ((c shr 8) and 0xFF) * 6 + (c and 0xFF)
                val lR = ((r shr 16) and 0xFF) * 3 + ((r shr 8) and 0xFF) * 6 + (r and 0xFF)
                val lD = ((d shr 16) and 0xFF) * 3 + ((d shr 8) and 0xFF) * 6 + (d and 0xFF)
                val energy = (abs(lC - lR) + abs(lC - lD)).toDouble()
                if (energy > 120.0) {
                    sumW += energy
                    sumX += energy * (x.toDouble() / w.toDouble())
                    sumY += energy * (y.toDouble() / h.toDouble())
                }
                x += step
            }
            y += step
        }
        if (sumW <= 1.0) return null
        val cx = (sumX / sumW).toFloat().coerceIn(0.1f, 0.9f)
        val cy = (sumY / sumW).toFloat().coerceIn(0.1f, 0.9f)
        return SubjectBox(
            left = (cx - 0.18f).coerceAtLeast(0f),
            top = (cy - 0.18f).coerceAtLeast(0f),
            right = (cx + 0.18f).coerceAtMost(1f),
            bottom = (cy + 0.18f).coerceAtMost(1f),
            confidence = 0.45f,
        )
    }

    private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel(true) }
        addListener(
            {
                if (isCancelled) {
                    cont.cancel()
                    return@addListener
                }
                try {
                    cont.resume(get())
                } catch (e: ExecutionException) {
                    cont.resumeWithException(e.cause ?: e)
                } catch (t: Throwable) {
                    cont.resumeWithException(t)
                }
            },
            { it.run() },
        )
    }
}
