package com.agclio.core.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.inspector.frame.FrameExtractor
import com.google.common.util.concurrent.ListenableFuture
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Unified action-aware on-device footage indexer & adaptive 3x3 contact-sheet generator.
 *
 * Cascading pipeline (zero LLM cost before semantic naming):
 * 1. Adaptive 3-tier scanning (`ECO` / `AUTO` / `FINE`) computing luma signatures, 64-bit dHash,
 *    Laplacian sharpness, luminance/contrast stats, and optional [HandMotionTracker] velocity.
 * 2. Fused motion-energy + hand-velocity curve smoothed to detect action valleys inside continuous
 *    takes, while folding low-information static holds into 1 cell (recording `staticSpanMs`) and
 *    filtering waste frames (`black_frame`, `overexposed`, `blurry`) + sliding-window NG duplicates.
 * 3. Adaptive mixed 3x3 JPEG contact sheets:
 *    - `ACTION` clips occupy 1 full horizontal row of 3 cells (`A01-起 / A01-峰 / A01-止`).
 *    - `STATIC_HOLD` clips occupy 1 single cell (`S02 · 00:12.4 (静14.5s)`).
 */
object VideoShotIndexer {
    private const val GRID_COLS = 3
    private const val GRID_ROWS = 3
    private const val CELLS_PER_SHEET = GRID_COLS * GRID_ROWS
    private const val PORTRAIT_CELL_W = 320
    private const val PORTRAIT_CELL_H = 568
    private const val LANDSCAPE_CELL_W = 426
    private const val LANDSCAPE_CELL_H = 240
    private const val JPEG_QUALITY = 82
    private const val MAX_SCAN_SAMPLES_ECO = 96
    private const val MAX_SCAN_SAMPLES_AUTO = 160
    private const val MAX_SCAN_SAMPLES_FINE = 240
    private const val MIN_SHOT_MS = 800L
    private const val MIN_ACTION_VALLEY_GAP_MS = 1_200L
    private const val SIG_W = 16
    private const val SIG_H = 9
    private const val DEDUP_LOOKBACK = 5
    private const val DEDUP_HAMMING_THRESHOLD = 6

    data class FrameSampleMetrics(
        val timeMs: Long,
        val signature: FloatArray,
        val sharpnessScore: Float,
        val dHash64: Long = 0L,
        val meanLuma: Float = 0.5f,
        val lumaStdDev: Float = 0.2f,
        val handVelocity: Float? = null,
    )

    data class SegmentedShot(
        val startMs: Long,
        val endMs: Long,
        val keyframeMs: Long,
        val peakMs: Long?,
        val sharpnessScore: Float,
        val motionScore: Float,
        val startIndex: Int,
        val peakIndex: Int,
        val endIndex: Int,
        val representativeIndex: Int,
        val shotKind: ShotKind,
        val discardReason: String? = null,
        val clusterId: String? = null,
        val staticSpanMs: Long? = null,
        val keepForExport: Boolean = true,
    )

    data class AssetIndexResult(
        val shots: List<ShotCard>,
        val contactSheets: List<ContactSheetArtifact>,
        val nextLabelIndex: Int,
    )

    internal fun maxScanSamplesFor(mode: ShotSamplingMode): Int = when (mode) {
        ShotSamplingMode.ECO -> MAX_SCAN_SAMPLES_ECO
        ShotSamplingMode.AUTO -> MAX_SCAN_SAMPLES_AUTO
        ShotSamplingMode.FINE -> MAX_SCAN_SAMPLES_FINE
    }

    /**
     * Pure-Kotlin deterministic scan interval matching Rust `compute_scan_interval_ms`.
     */
    fun computeScanIntervalMs(durationMs: Long, mode: ShotSamplingMode): Long = when (mode) {
        ShotSamplingMode.ECO -> when {
            durationMs <= 30_000L -> 1_500L
            durationMs <= 180_000L -> 2_200L
            else -> 3_000L
        }
        ShotSamplingMode.AUTO -> when {
            durationMs <= 30_000L -> 1_000L
            durationMs <= 180_000L -> 1_500L
            else -> 2_500L
        }
        ShotSamplingMode.FINE -> when {
            durationMs <= 300_000L -> 500L
            else -> 1_000L
        }
    }

    /** Mean absolute difference between two normalized luma signatures in `0f..1f`. */
    fun signatureDelta(a: FloatArray, b: FloatArray): Float {
        val len = min(a.size, b.size)
        if (len == 0) return 0f
        var sum = 0f
        for (i in 0 until len) {
            sum += abs(a[i] - b[i])
        }
        return (sum / len.toFloat()).coerceIn(0f, 1f)
    }

    /** Hamming distance between two 64-bit perceptual hashes (`0..64`). */
    fun hammingDistance64(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    /** Classifies unrecoverable waste frames (`black_frame`, `overexposed`, `blurry`), or `null` if usable. */
    fun classifyWasteFrame(meanLuma: Float, lumaStdDev: Float, sharpnessScore: Float): String? = when {
        meanLuma < 0.06f && lumaStdDev < 0.04f -> "black_frame"
        meanLuma > 0.95f && lumaStdDev < 0.04f -> "overexposed"
        sharpnessScore < 0.12f -> "blurry"
        else -> null
    }

    /**
     * Computes a 3-point smoothed fused activity curve combining pixel motion delta with
     * optional hand-velocity signals (`0.7 * hand + 0.3 * pixel` when hand is present).
     */
    fun computeFusedActivity(ordered: List<FrameSampleMetrics>): FloatArray {
        val n = ordered.size
        if (n == 0) return FloatArray(0)
        val raw = FloatArray(n)
        for (i in 0 until n) {
            val pixelMotion = if (i == 0) 0f else signatureDelta(ordered[i - 1].signature, ordered[i].signature)
            val handVel = ordered[i].handVelocity
            raw[i] = if (handVel != null) {
                (0.7f * handVel.coerceIn(0f, 1f) + 0.3f * (pixelMotion * 2.5f).coerceIn(0f, 1f)).coerceIn(0f, 1f)
            } else {
                pixelMotion
            }
        }
        if (n < 3) return raw
        val smoothed = FloatArray(n)
        smoothed[0] = raw[0]
        smoothed[n - 1] = raw[n - 1]
        for (i in 1 until n - 1) {
            smoothed[i] = 0.25f * raw[i - 1] + 0.50f * raw[i] + 0.25f * raw[i + 1]
        }
        return smoothed
    }

    /**
     * Pure-Kotlin unified shot & action segmentation:
     * - Detects hard cuts via luma signature + dHash jumps.
     * - Inside continuous takes: folds low-motion static holds into 1 shot (`STATIC_HOLD` + `staticSpanMs`);
     *   splits dynamic takes at fused-activity valleys into individual `ACTION` clips (`start`/`peak`/`end`).
     * - Marks black/overexposed/blurry segments as `DISCARD` and deduplicates repeated takes via sliding-window pHash.
     */
    fun segmentShotsFromSamples(
        samples: List<FrameSampleMetrics>,
        durationMs: Long,
        mode: ShotSamplingMode,
    ): List<SegmentedShot> {
        if (samples.isEmpty() || durationMs <= 0L) return emptyList()
        val ordered = samples.sortedBy { it.timeMs }
        if (ordered.size == 1) {
            val s = ordered[0]
            val waste = classifyWasteFrame(s.meanLuma, s.lumaStdDev, s.sharpnessScore)
            return listOf(
                SegmentedShot(
                    startMs = 0L,
                    endMs = durationMs,
                    keyframeMs = s.timeMs.coerceIn(0L, durationMs),
                    peakMs = null,
                    sharpnessScore = s.sharpnessScore.coerceIn(0f, 1f),
                    motionScore = 0f,
                    startIndex = 0,
                    peakIndex = 0,
                    endIndex = 0,
                    representativeIndex = 0,
                    shotKind = if (waste != null) ShotKind.DISCARD else ShotKind.STATIC_HOLD,
                    discardReason = waste,
                    staticSpanMs = if (waste == null) durationMs else null,
                    keepForExport = waste == null,
                ),
            )
        }

        val activity = computeFusedActivity(ordered)
        val cutThreshold = when (mode) {
            ShotSamplingMode.ECO -> 0.26f
            ShotSamplingMode.AUTO -> 0.22f
            ShotSamplingMode.FINE -> 0.20f
        }
        val maxConstantMotionTakeMs = when (mode) {
            ShotSamplingMode.ECO -> 8_000L
            ShotSamplingMode.AUTO -> 6_000L
            ShotSamplingMode.FINE -> 4_000L
        }

        // 1. Find hard-cut boundaries first.
        val hardCutIndices = mutableListOf(0)
        for (i in 1 until ordered.size) {
            val diff = signatureDelta(ordered[i - 1].signature, ordered[i].signature)
            val hasHash = ordered[i - 1].dHash64 != 0L && ordered[i].dHash64 != 0L
            val hashJump = hasHash && hammingDistance64(ordered[i - 1].dHash64, ordered[i].dHash64) >= 20
            if (diff >= cutThreshold || hashJump) {
                hardCutIndices.add(i)
            }
        }

        data class RawRange(
            val startIdx: Int,
            val endIdxExclusive: Int,
            val startMs: Long,
            val endMs: Long,
            val isActionCandidate: Boolean,
        )

        val cutRanges = mutableListOf<RawRange>()
        for (c in hardCutIndices.indices) {
            val sIdx = hardCutIndices[c]
            val eIdx = if (c + 1 < hardCutIndices.size) hardCutIndices[c + 1] else ordered.size
            val sMs = if (c == 0) 0L else ordered[sIdx].timeMs
            val eMs = if (c + 1 < hardCutIndices.size) ordered[eIdx].timeMs else durationMs
            if (eMs > sMs) {
                cutRanges.add(RawRange(sIdx, eIdx, sMs, eMs, isActionCandidate = false))
            }
        }

        // 2. Merge sub-800ms flash cuts into adjacent take.
        val mergedTakes = mutableListOf<RawRange>()
        for (range in cutRanges) {
            if (mergedTakes.isNotEmpty() && (range.endMs - range.startMs) < MIN_SHOT_MS) {
                val prev = mergedTakes.removeAt(mergedTakes.lastIndex)
                mergedTakes.add(
                    RawRange(prev.startIdx, range.endIdxExclusive, prev.startMs, range.endMs, false),
                )
            } else {
                mergedTakes.add(range)
            }
        }

        // 3. Inside each continuous take: fold low-info static holds OR split at motion/hand valleys.
        val refinedRanges = mutableListOf<RawRange>()
        for (take in mergedTakes) {
            val lo = take.startIdx.coerceIn(0, ordered.lastIndex)
            val hi = take.endIdxExclusive.coerceIn(lo + 1, ordered.size)
            val takeLen = hi - lo

            var actSum = 0f
            var actMax = 0f
            var maxHashDrift = 0
            val firstHash = ordered[lo].dHash64
            for (i in lo until hi) {
                val a = if (i == lo) 0f else activity[i]
                actSum += a
                if (a > actMax) actMax = a
                if (firstHash != 0L && ordered[i].dHash64 != 0L) {
                    maxHashDrift = max(maxHashDrift, hammingDistance64(firstHash, ordered[i].dHash64))
                }
            }
            val avgAct = if (takeLen > 1) actSum / (takeLen - 1).toFloat() else 0f
            val isStaticHold = avgAct < 0.055f && actMax < 0.085f && maxHashDrift <= 8

            if (isStaticHold) {
                // Fold low-information static hold into 1 single segment (never force-split!).
                refinedRanges.add(take.copy(isActionCandidate = false))
                continue
            }

            // Dynamic continuous take: search for motion/hand-velocity valleys to separate distinct actions.
            val valleys = mutableListOf<Int>()
            var lastValleyMs = take.startMs
            for (i in (lo + 1) until (hi - 1)) {
                val cur = activity[i]
                val isLocalMin = cur <= activity[i - 1] && cur <= activity[i + 1]
                if (!isLocalMin) continue
                val tMs = ordered[i].timeMs
                if ((tMs - lastValleyMs) < MIN_ACTION_VALLEY_GAP_MS) continue
                if ((take.endMs - tMs) < MIN_SHOT_MS) continue

                // Verify meaningful peaks exist on both sides of this valley.
                val leftStart = valleys.lastOrNull() ?: lo
                var leftPeak = 0f
                for (k in leftStart..i) leftPeak = max(leftPeak, activity[k])
                var rightPeak = 0f
                for (k in i until hi) rightPeak = max(rightPeak, activity[k])

                if (leftPeak >= 0.065f && rightPeak >= 0.065f && cur <= min(leftPeak, rightPeak) * 0.65f) {
                    valleys.add(i)
                    lastValleyMs = tMs
                }
            }

            if (valleys.isNotEmpty()) {
                val bounds = listOf(lo) + valleys + listOf(hi)
                for (b in 0 until bounds.size - 1) {
                    val bLo = bounds[b]
                    val bHi = bounds[b + 1]
                    val bStartMs = if (b == 0) take.startMs else ordered[bLo].timeMs
                    val bEndMs = if (b == bounds.size - 2) take.endMs else ordered[bHi].timeMs
                    if (bEndMs > bStartMs) {
                        refinedRanges.add(RawRange(bLo, bHi, bStartMs, bEndMs, isActionCandidate = true))
                    }
                }
            } else {
                // Continuous motion with no valleys (e.g., long steady pan): split gently if > maxConstantMotionTakeMs.
                val span = take.endMs - take.startMs
                val count = max(1, ceil(span.toDouble() / maxConstantMotionTakeMs.toDouble()).toInt())
                if (count == 1) {
                    refinedRanges.add(take.copy(isActionCandidate = true))
                } else {
                    val stepMs = span / count
                    for (k in 0 until count) {
                        val subStart = take.startMs + k * stepMs
                        val subEnd = if (k == count - 1) take.endMs else take.startMs + (k + 1) * stepMs
                        val subLo = (lo until hi).firstOrNull { ordered[it].timeMs >= subStart } ?: lo
                        val subHi = ((subLo until hi).lastOrNull { ordered[it].timeMs < subEnd }?.plus(1))
                            ?: (subLo + 1).coerceAtMost(hi)
                        refinedRanges.add(
                            RawRange(subLo, subHi.coerceAtLeast(subLo + 1), subStart, subEnd, isActionCandidate = true),
                        )
                    }
                }
            }
        }

        // 4. Build initial SegmentedShots with sharpest keyframe, peak action index, and waste detection.
        val built = refinedRanges.map { r ->
            val lo = r.startIdx.coerceIn(0, ordered.lastIndex)
            val hi = r.endIdxExclusive.coerceIn(lo + 1, ordered.size)
            var bestSharpIdx = lo
            var bestSharp = ordered[lo].sharpnessScore
            var peakIdx = lo
            var peakAct = -1f
            var motionSum = 0f
            var motionPairs = 0
            var lumaSum = 0f
            var stdSum = 0f

            for (i in lo until hi) {
                val sample = ordered[i]
                lumaSum += sample.meanLuma
                stdSum += sample.lumaStdDev
                if (sample.sharpnessScore > bestSharp) {
                    bestSharp = sample.sharpnessScore
                    bestSharpIdx = i
                }
                val a = if (i == lo && hi - lo > 1) activity[lo + 1] else activity[i]
                if (a > peakAct) {
                    peakAct = a
                    peakIdx = i
                }
                if (i > lo) {
                    motionSum += activity[i]
                    motionPairs += 1
                }
            }
            val count = (hi - lo).coerceAtLeast(1)
            val avgLuma = lumaSum / count.toFloat()
            val avgStd = stdSum / count.toFloat()
            val motionScore = if (motionPairs > 0) {
                ((motionSum / motionPairs.toFloat()) * 3.0f).coerceIn(0f, 1f)
            } else {
                0f
            }

            val wasteReason = classifyWasteFrame(avgLuma, avgStd, bestSharp)
            val kind = when {
                wasteReason != null -> ShotKind.DISCARD
                r.isActionCandidate && (hi - lo) >= 2 && motionScore >= 0.16f -> ShotKind.ACTION
                else -> ShotKind.STATIC_HOLD
            }
            val endIdx = (hi - 1).coerceAtLeast(lo)
            val peakMs = if (kind == ShotKind.ACTION) {
                ordered[peakIdx].timeMs.coerceIn(r.startMs, r.endMs)
            } else {
                null
            }
            SegmentedShot(
                startMs = r.startMs,
                endMs = r.endMs,
                keyframeMs = ordered[bestSharpIdx].timeMs.coerceIn(r.startMs, r.endMs),
                peakMs = peakMs,
                sharpnessScore = bestSharp.coerceIn(0f, 1f),
                motionScore = motionScore,
                startIndex = lo,
                peakIndex = peakIdx,
                endIndex = endIdx,
                representativeIndex = bestSharpIdx,
                shotKind = kind,
                discardReason = wasteReason,
                staticSpanMs = if (kind == ShotKind.STATIC_HOLD) (r.endMs - r.startMs) else null,
                keepForExport = kind != ShotKind.DISCARD,
            )
        }.toMutableList()

        // 5. Sliding-window NG duplicate clustering on surviving shots via 64-bit dHash.
        var nextClusterNum = 1
        val survivingIndices = mutableListOf<Int>()
        for (i in built.indices) {
            val cur = built[i]
            if (cur.shotKind == ShotKind.DISCARD) continue
            val curHash = ordered[cur.representativeIndex].dHash64
            if (curHash == 0L) {
                survivingIndices.add(i)
                continue
            }

            val windowStart = max(0, survivingIndices.size - DEDUP_LOOKBACK)
            var matchedPrevIdx: Int? = null
            for (w in windowStart until survivingIndices.size) {
                val prevIdx = survivingIndices[w]
                val prev = built[prevIdx]
                if (prev.shotKind != cur.shotKind) continue
                val prevHash = ordered[prev.representativeIndex].dHash64
                if (prevHash != 0L && hammingDistance64(curHash, prevHash) <= DEDUP_HAMMING_THRESHOLD) {
                    matchedPrevIdx = prevIdx
                    break
                }
            }

            if (matchedPrevIdx != null) {
                val prev = built[matchedPrevIdx]
                val cid = prev.clusterId ?: String.format(Locale.US, "dup_%02d", nextClusterNum++)
                if (cur.sharpnessScore > prev.sharpnessScore) {
                    built[matchedPrevIdx] = prev.copy(
                        clusterId = cid,
                        keepForExport = false,
                        discardReason = "redundant_take",
                    )
                    built[i] = cur.copy(clusterId = cid, keepForExport = true)
                } else {
                    built[matchedPrevIdx] = prev.copy(clusterId = cid)
                    built[i] = cur.copy(
                        clusterId = cid,
                        keepForExport = false,
                        discardReason = "redundant_take",
                    )
                }
            }
            survivingIndices.add(i)
        }

        return built
    }

    /**
     * Scans a single video asset on-device, computes fused pixel + optional hand motion signals,
     * folds static takes, filters waste/duplicates, and renders adaptive mixed 3x3 contact sheets.
     */
    @OptIn(UnstableApi::class)
    suspend fun indexAsset(
        context: Context,
        assetId: String,
        probe: MediaProbe,
        mode: ShotSamplingMode = ShotSamplingMode.AUTO,
        labelStartIndex: Int = 1,
    ): AssetIndexResult = withContext(Dispatchers.Default) {
        val uriStr = probe.contentUri
        if (uriStr.isNullOrBlank() || probe.durationMs <= 0L) {
            return@withContext AssetIndexResult(emptyList(), emptyList(), labelStartIndex)
        }
        val portrait = probe.height >= probe.width
        val cellW = if (portrait) PORTRAIT_CELL_W else LANDSCAPE_CELL_W
        val cellH = if (portrait) PORTRAIT_CELL_H else LANDSCAPE_CELL_H

        val baseStep = computeScanIntervalMs(probe.durationMs, mode)
        val maxSamples = maxScanSamplesFor(mode)
        val effectiveStep = max(baseStep, probe.durationMs / maxSamples)
        val scanTimes = buildList {
            var t = 0L
            while (t < probe.durationMs && size < maxSamples) {
                add(t)
                t += effectiveStep.coerceAtLeast(250L)
            }
            if (isEmpty()) add(0L)
        }

        val metrics = mutableListOf<FrameSampleMetrics>()
        val selectedBitmaps = LinkedHashMap<Int, Bitmap>()
        val handTracker = HandMotionTrackerRegistry.provider
        handTracker?.reset()
        var extractor: FrameExtractor? = null
        try {
            val opened = withContext(Dispatchers.Main.immediate) {
                FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(Uri.parse(uriStr)))
                    .setSeekParameters(SeekParameters.CLOSEST_SYNC)
                    .setEffects(
                        listOf(
                            Presentation.createForWidthAndHeight(
                                cellW,
                                cellH,
                                Presentation.LAYOUT_SCALE_TO_FIT,
                            ),
                        ),
                    )
                    .build()
                    .also { extractor = it }
            }

            // Pass 1: streaming scan — analyze and recycle each frame immediately (O(1) bitmap heap).
            for (t in scanTimes) {
                currentCoroutineContext().ensureActive()
                val frame = withContext(Dispatchers.Main.immediate) {
                    opened.getFrame(t).await()
                }
                val bmp = frame.bitmap
                try {
                    val stats = analyzeFrameBitmap(bmp)
                    val handSignal = runCatching { handTracker?.detectHandMotion(bmp, t) }.getOrNull()
                    metrics.add(
                        FrameSampleMetrics(
                            timeMs = t,
                            signature = stats.signature,
                            sharpnessScore = stats.sharpnessScore,
                            dHash64 = stats.dHash64,
                            meanLuma = stats.meanLuma,
                            lumaStdDev = stats.lumaStdDev,
                            handVelocity = handSignal?.takeIf { it.handPresent }?.velocity,
                        ),
                    )
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }

            val segmented = segmentShotsFromSamples(metrics, probe.durationMs, mode)

            // Pass 2: decode ONLY the surviving representative/action keyframes needed for 3x3 sheets.
            val neededIndices = linkedSetOf<Int>()
            for (seg in segmented) {
                if (seg.shotKind == ShotKind.DISCARD || !seg.keepForExport) continue
                if (seg.shotKind == ShotKind.ACTION) {
                    neededIndices.add(seg.startIndex.coerceIn(0, scanTimes.lastIndex))
                    neededIndices.add(seg.peakIndex.coerceIn(0, scanTimes.lastIndex))
                    neededIndices.add(seg.endIndex.coerceIn(0, scanTimes.lastIndex))
                }
                neededIndices.add(seg.representativeIndex.coerceIn(0, scanTimes.lastIndex))
            }
            for (idx in neededIndices.sorted()) {
                currentCoroutineContext().ensureActive()
                val frame = withContext(Dispatchers.Main.immediate) {
                    opened.getFrame(scanTimes[idx]).await()
                }
                selectedBitmaps[idx] = frame.bitmap
            }

            val shots = mutableListOf<ShotCard>()
            var nextLabel = labelStartIndex

            for (seg in segmented) {
                val includeInSheet = seg.shotKind != ShotKind.DISCARD && seg.keepForExport
                val prefix = if (seg.shotKind == ShotKind.ACTION) "A" else "S"
                val label = if (includeInSheet) {
                    String.format(Locale.US, "%s%02d", prefix, nextLabel).also { nextLabel += 1 }
                } else {
                    null
                }
                val shotId = "${assetId}_${prefix.lowercase(Locale.US)}${String.format(Locale.US, "%02d", shots.size + 1)}"
                val repBmp = if (includeInSheet) {
                    selectedBitmaps[seg.representativeIndex.coerceIn(0, scanTimes.lastIndex)]
                } else {
                    null
                }
                val subjectBox = if (repBmp != null) {
                    runCatching { VideoAutoReframer.detectPrimarySubject(repBmp) }.getOrNull()
                } else {
                    null
                }
                shots.add(
                    ShotCard(
                        shotId = shotId,
                        assetId = assetId,
                        startMs = seg.startMs,
                        endMs = seg.endMs,
                        keyframeMs = seg.keyframeMs,
                        width = probe.width,
                        height = probe.height,
                        hasAudio = probe.hasAudio,
                        subjectBox = subjectBox,
                        motionScore = seg.motionScore,
                        sharpnessScore = seg.sharpnessScore,
                        contactSheetLabel = label,
                        shotKind = seg.shotKind,
                        peakMs = seg.peakMs,
                        discardReason = seg.discardReason,
                        clusterId = seg.clusterId,
                        staticSpanMs = seg.staticSpanMs,
                        keepForExport = seg.keepForExport,
                    ),
                )
            }

            val sheets = renderMixedContactSheets(
                assetId = assetId,
                mode = mode,
                shots = shots,
                segments = segmented,
                framesByIndex = selectedBitmaps,
                lastSampleIndex = scanTimes.lastIndex,
                cellW = cellW,
                cellH = cellH,
            )
            AssetIndexResult(shots = shots, contactSheets = sheets, nextLabelIndex = nextLabel)
        } finally {
            extractor?.let { ex ->
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    runCatching { ex.release() }
                }
            }
            for (bmp in selectedBitmaps.values) {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    private data class FrameBitmapStats(
        val signature: FloatArray,
        val sharpnessScore: Float,
        val dHash64: Long,
        val meanLuma: Float,
        val lumaStdDev: Float,
    )

    private fun analyzeFrameBitmap(bitmap: Bitmap): FrameBitmapStats {
        val w = bitmap.width
        val h = bitmap.height
        val sig = FloatArray(SIG_W * SIG_H)
        if (w <= 2 || h <= 2) {
            return FrameBitmapStats(sig, 0.5f, 0L, 0.5f, 0.2f)
        }

        val stepX = max(1, w / SIG_W)
        val stepY = max(1, h / SIG_H)
        var lumaSum = 0.0
        var lumaSqSum = 0.0
        for (gy in 0 until SIG_H) {
            val py = min(h - 1, gy * stepY + stepY / 2)
            for (gx in 0 until SIG_W) {
                val px = min(w - 1, gx * stepX + stepX / 2)
                val v = luma(bitmap.getPixel(px, py)) / 255f
                sig[gy * SIG_W + gx] = v
                lumaSum += v
                lumaSqSum += v * v
            }
        }
        val sigN = (SIG_W * SIG_H).toDouble()
        val meanLuma = (lumaSum / sigN).toFloat().coerceIn(0f, 1f)
        val lumaStdDev = sqrt(max(0.0, (lumaSqSum / sigN) - (lumaSum / sigN) * (lumaSum / sigN)))
            .toFloat()
            .coerceIn(0f, 1f)

        // 64-bit horizontal gradient dHash (9x8 luma grid)
        var dHash = 0L
        var bit = 0
        for (row in 0 until 8) {
            val py = min(h - 1, ((row + 0.5f) * h / 8f).toInt())
            var prev = luma(bitmap.getPixel(min(w - 1, (0.5f * w / 9f).toInt()), py))
            for (col in 1 until 9) {
                val px = min(w - 1, ((col + 0.5f) * w / 9f).toInt())
                val cur = luma(bitmap.getPixel(px, py))
                if (cur > prev) {
                    dHash = dHash or (1L shl bit)
                }
                prev = cur
                bit += 1
            }
        }

        // Fast discrete Laplacian variance on a 48x48 grid to estimate focus sharpness.
        val grid = 48
        val dx = max(1, w / grid)
        val dy = max(1, h / grid)
        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        var y = dy
        while (y < h - dy) {
            var x = dx
            while (x < w - dx) {
                val c = luma(bitmap.getPixel(x, y))
                val lap = (
                    luma(bitmap.getPixel(x - dx, y)) +
                        luma(bitmap.getPixel(x + dx, y)) +
                        luma(bitmap.getPixel(x, y - dy)) +
                        luma(bitmap.getPixel(x, y + dy)) -
                        4f * c
                    ).toDouble()
                sum += lap
                sumSq += lap * lap
                count += 1
                x += dx
            }
            y += dy
        }
        val variance = if (count > 1) {
            val mean = sum / count
            (sumSq / count) - mean * mean
        } else {
            0.0
        }
        val sharpness = (variance / 1800.0).toFloat().coerceIn(0f, 1f)
        return FrameBitmapStats(
            signature = sig,
            sharpnessScore = sharpness,
            dHash64 = dHash,
            meanLuma = meanLuma,
            lumaStdDev = lumaStdDev,
        )
    }

    private fun luma(pixel: Int): Float {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return 0.299f * r + 0.587f * g + 0.114f * b
    }

    private data class PlannedCell(
        val slotIndex: Int,
        val bitmap: Bitmap,
        val caption: String,
        val cell: ContactSheetCell,
    )

    /**
     * Renders adaptive mixed 3x3 JPEG contact sheets:
     * - `ACTION` shots always occupy 1 full horizontal row of 3 cells (`起 / 峰 / 止`).
     * - `STATIC_HOLD` shots occupy 1 single cell (`S02 · 00:12.4 (静14.5s)`).
     * - `DISCARD` and duplicate takes (`keepForExport == false`) are excluded.
     */
    private fun renderMixedContactSheets(
        assetId: String,
        mode: ShotSamplingMode,
        shots: List<ShotCard>,
        segments: List<SegmentedShot>,
        framesByIndex: Map<Int, Bitmap>,
        lastSampleIndex: Int,
        cellW: Int,
        cellH: Int,
    ): List<ContactSheetArtifact> {
        if (shots.isEmpty() || framesByIndex.isEmpty() || lastSampleIndex < 0) return emptyList()

        val pages = mutableListOf<MutableList<PlannedCell>>()
        var currentPage = mutableListOf<PlannedCell>()
        var cursor = 0

        fun flushPageIfNeeded() {
            if (currentPage.isNotEmpty()) {
                pages.add(currentPage)
                currentPage = mutableListOf()
            }
            cursor = 0
        }

        for (i in shots.indices) {
            val shot = shots[i]
            val seg = segments[i]
            if (shot.shotKind == ShotKind.DISCARD || shot.keepForExport == false) continue
            val label = shot.contactSheetLabel ?: continue

            if (shot.shotKind == ShotKind.ACTION) {
                // Ensure the 3-frame action strip sits side-by-side in one complete horizontal row.
                if (cursor % GRID_COLS != 0) {
                    cursor = ((cursor / GRID_COLS) + 1) * GRID_COLS
                }
                if (cursor + GRID_COLS > CELLS_PER_SHEET) {
                    flushPageIfNeeded()
                }
                val startBmp = framesByIndex[seg.startIndex.coerceIn(0, lastSampleIndex)] ?: continue
                val peakBmp = framesByIndex[seg.peakIndex.coerceIn(0, lastSampleIndex)] ?: startBmp
                val endBmp = framesByIndex[seg.endIndex.coerceIn(0, lastSampleIndex)] ?: peakBmp
                val peakMs = shot.peakMs ?: shot.keyframeMs
                val triples = listOf(
                    Triple(startBmp, "$label-起 · ${formatBadgeTime(shot.startMs)}", "start" to shot.startMs),
                    Triple(peakBmp, "$label-峰 · ${formatBadgeTime(peakMs)}", "peak" to peakMs),
                    Triple(endBmp, "$label-止 · ${formatBadgeTime(shot.endMs)}", "end" to shot.endMs),
                )
                for ((bmp, cap, phasePair) in triples) {
                    currentPage.add(
                        PlannedCell(
                            slotIndex = cursor,
                            bitmap = bmp,
                            caption = cap,
                            cell = ContactSheetCell(
                                cellIndex = cursor,
                                label = label,
                                shotId = shot.shotId,
                                assetId = shot.assetId,
                                startMs = shot.startMs,
                                endMs = shot.endMs,
                                keyframeMs = phasePair.second,
                                sharpnessScore = shot.sharpnessScore,
                                motionScore = shot.motionScore,
                                phase = phasePair.first,
                            ),
                        ),
                    )
                    cursor += 1
                }
                if (cursor >= CELLS_PER_SHEET) {
                    flushPageIfNeeded()
                }
            } else {
                if (cursor >= CELLS_PER_SHEET) {
                    flushPageIfNeeded()
                }
                val repBmp = framesByIndex[seg.representativeIndex.coerceIn(0, lastSampleIndex)] ?: continue
                val spanSec = ((shot.staticSpanMs ?: (shot.endMs - shot.startMs)).coerceAtLeast(0L)) / 1000.0
                val caption = String.format(
                    Locale.US,
                    "%s · %s (静%.1fs)",
                    label,
                    formatBadgeTime(shot.keyframeMs),
                    spanSec,
                )
                currentPage.add(
                    PlannedCell(
                        slotIndex = cursor,
                        bitmap = repBmp,
                        caption = caption,
                        cell = ContactSheetCell(
                            cellIndex = cursor,
                            label = label,
                            shotId = shot.shotId,
                            assetId = shot.assetId,
                            startMs = shot.startMs,
                            endMs = shot.endMs,
                            keyframeMs = shot.keyframeMs,
                            sharpnessScore = shot.sharpnessScore,
                            motionScore = shot.motionScore,
                            phase = "rep",
                        ),
                    ),
                )
                cursor += 1
                if (cursor >= CELLS_PER_SHEET) {
                    flushPageIfNeeded()
                }
            }
        }
        if (currentPage.isNotEmpty()) {
            pages.add(currentPage)
        }
        if (pages.isEmpty()) return emptyList()

        val sheetW = cellW * GRID_COLS
        val sheetH = cellH * GRID_ROWS
        val nowMs = System.currentTimeMillis()
        val out = mutableListOf<ContactSheetArtifact>()

        val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(196, 15, 17, 23)
            style = Paint.Style.FILL
        }
        val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = if (cellW >= 400) 19f else 17f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val dividerPaint = Paint().apply {
            color = Color.rgb(24, 27, 34)
            strokeWidth = 2f
        }
        val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)

        pages.forEachIndexed { pageIdx, plannedCells ->
            val canvasBmp = Bitmap.createBitmap(sheetW, sheetH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(canvasBmp)
                canvas.drawColor(Color.rgb(12, 14, 18))

                for (item in plannedCells) {
                    val col = item.slotIndex % GRID_COLS
                    val row = item.slotIndex / GRID_COLS
                    val left = col * cellW
                    val top = row * cellH
                    val dest = Rect(left, top, left + cellW, top + cellH)
                    if (!item.bitmap.isRecycled) {
                        canvas.drawBitmap(item.bitmap, null, dest, bmpPaint)
                    }

                    val textW = badgeText.measureText(item.caption)
                    val padH = 9f
                    val padV = 6f
                    val pillRect = RectF(
                        left + 8f,
                        top + 8f,
                        (left + 8f + textW + padH * 2f).coerceAtMost(left + cellW - 6f),
                        top + 8f + badgeText.textSize + padV * 2f,
                    )
                    canvas.drawRoundRect(pillRect, 8f, 8f, badgeBg)
                    canvas.drawText(
                        item.caption,
                        pillRect.left + padH,
                        pillRect.bottom - padV - 2f,
                        badgeText,
                    )
                }

                for (c in 1 until GRID_COLS) {
                    val x = (c * cellW).toFloat()
                    canvas.drawLine(x, 0f, x, sheetH.toFloat(), dividerPaint)
                }
                for (r in 1 until GRID_ROWS) {
                    val y = (r * cellH).toFloat()
                    canvas.drawLine(0f, y, sheetW.toFloat(), y, dividerPaint)
                }

                val baos = ByteArrayOutputStream()
                canvasBmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
                val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                out.add(
                    ContactSheetArtifact(
                        sheetId = "${assetId}_grid_${pageIdx + 1}",
                        assetId = assetId,
                        samplingMode = mode,
                        cols = GRID_COLS,
                        rows = GRID_ROWS,
                        width = sheetW,
                        height = sheetH,
                        mimeType = "image/jpeg",
                        jpegBase64 = b64,
                        cells = plannedCells.map { it.cell },
                        createdAtMs = nowMs,
                    ),
                )
            } finally {
                if (!canvasBmp.isRecycled) canvasBmp.recycle()
            }
        }
        return out
    }

    private fun formatBadgeTime(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val totalSec = clamped / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        val tenths = (clamped % 1000L) / 100L
        return String.format(Locale.US, "%02d:%02d.%d", mins, secs, tenths)
    }

    private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
        addListener(
            {
                try {
                    cont.resume(get())
                } catch (e: ExecutionException) {
                    cont.resumeWithException(e.cause ?: e)
                } catch (e: Throwable) {
                    cont.resumeWithException(e)
                }
            },
            { runnable -> runnable.run() },
        )
        cont.invokeOnCancellation { cancel(true) }
    }
}
