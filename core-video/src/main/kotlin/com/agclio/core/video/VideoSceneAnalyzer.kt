package com.agclio.core.video

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Bounded visual survey of already decoded frames: a content-change score (HSV/value)
 * with a neighboring-score baseline, inspired by PySceneDetect's AdaptiveDetector.
 * Sparse sampling cannot establish frame-exact edit points or recognize all scene changes.
 */
internal object VideoSceneAnalyzer {
    data class Sample(
        val index: Int,
        val sourcePtsMs: Long,
        val outputPtsMs: Long,
        val segmentSourceStartMs: Long,
        val segmentSourceEndMs: Long,
        val segmentOutputStartMs: Long,
        val signature: IntArray,
    ) {
        private val offset get() = sourcePtsMs - segmentSourceStartMs

        fun isEvidence(startMs: Long, endMs: Long): Boolean =
            index >= 0 && segmentSourceStartMs >= 0 && segmentOutputStartMs >= 0 &&
                sourcePtsMs >= segmentSourceStartMs && sourcePtsMs < segmentSourceEndMs &&
                outputPtsMs >= startMs && outputPtsMs < endMs &&
                outputPtsMs - segmentOutputStartMs == offset && signature.isNotEmpty()

        fun sameSegment(other: Sample): Boolean =
            segmentSourceStartMs == other.segmentSourceStartMs &&
                segmentSourceEndMs == other.segmentSourceEndMs &&
                segmentOutputStartMs == other.segmentOutputStartMs
    }

    data class Scene(
        val startMs: Long,
        val endMs: Long,
        val representativeIndex: Int,
        val approximate: Boolean = true,
    )

    /** Small signatures do not retain an image or decode it a second time. */
    fun signature(bitmap: Bitmap): IntArray {
        val thumb = Bitmap.createScaledBitmap(bitmap, SIGNATURE_WIDTH, SIGNATURE_HEIGHT, true)
        return try {
            IntArray(SIGNATURE_WIDTH * SIGNATURE_HEIGHT).also {
                thumb.getPixels(it, 0, SIGNATURE_WIDTH, 0, 0, SIGNATURE_WIDTH, SIGNATURE_HEIGHT)
            }
        } finally {
            if (thumb !== bitmap) thumb.recycle()
        }
    }

    private data class Boundary(val ms: Long, val strength: Double, val knownEdit: Boolean)
    private data class Hsv(val h: Double, val s: Double, val v: Double)

    /**
     * Output coordinates refer to the supplied fixed edit plan. All representatives are
     * actual source/output PTS samples, never requested times. Inferred boundaries use the
     * midpoint between two observed samples and are explicitly approximate.
     */
    fun analyze(samples: List<Sample>, startMs: Long, endMs: Long, maxFrames: Int): List<Scene> {
        require(startMs >= 0 && startMs < endMs && maxFrames in 1..12)
        val observed = samples.filter { it.isEvidence(startMs, endMs) }
            .sortedWith(compareBy<Sample> { it.outputPtsMs }.thenBy { it.index })
            .distinctBy { it.outputPtsMs }
        if (observed.isEmpty()) return emptyList()

        val scores = DoubleArray(observed.size) { idx ->
            if (idx == 0 || !observed[idx - 1].sameSegment(observed[idx])) 0.0
            else difference(observed[idx - 1].signature, observed[idx].signature)
        }
        val candidates = mutableListOf<Boundary>()
        for (i in 1 until observed.size) {
            val previous = observed[i - 1]
            val next = observed[i]
            if (!previous.sameSegment(next)) {
                // The existing edit plan attests this output join, not a visually inferred cut.
                val join = next.segmentOutputStartMs
                if (join > previous.outputPtsMs && join <= next.outputPtsMs && join in (startMs + 1) until endMs) {
                    candidates += Boundary(join, Double.POSITIVE_INFINITY, true)
                }
                continue
            }
            val score = scores[i]
            if (score < MIN_CONTENT_SCORE) continue

            // Compare with nearby motion, excluding the possible cut and other edit segments.
            var total = 0.0
            var count = 0
            for (neighbor in max(1, i - WINDOW)..min(observed.lastIndex, i + WINDOW)) {
                if (neighbor == i || !observed[neighbor - 1].sameSegment(previous) ||
                    !observed[neighbor].sameSegment(previous)) continue
                total += scores[neighbor]
                count++
            }
            val baseline = if (count > 0) total / count else NO_NEIGHBOR_BASELINE
            if (score < max(MIN_CONTENT_SCORE, baseline * ADAPTIVE_RATIO)) continue

            // A single bright flash or occlusion followed by the same scene is not a cut pair.
            val flashesForward = i < observed.lastIndex &&
                next.sameSegment(observed[i + 1]) && scores[i + 1] >= MIN_CONTENT_SCORE &&
                difference(previous.signature, observed[i + 1].signature) < RETURN_SIMILARITY
            val flashesBackward = i > 1 && previous.sameSegment(observed[i - 2]) &&
                scores[i - 1] >= MIN_CONTENT_SCORE &&
                difference(observed[i - 2].signature, next.signature) < RETURN_SIMILARITY
            if (flashesForward || flashesBackward) continue

            val midpoint = previous.outputPtsMs + (next.outputPtsMs - previous.outputPtsMs) / 2
            if (midpoint > startMs && midpoint < endMs) candidates += Boundary(midpoint, score, false)
        }

        // The receipt has the same existing image budget. Prefer attested joins, then strongest
        // visual changes; never let tiny inferred segments or a dense scene list multiply images.
        val selected = mutableListOf<Boundary>()
        for (candidate in candidates.sortedByDescending { it.strength }) {
            if (selected.size >= maxFrames - 1) break
            if (selected.any { it.ms == candidate.ms }) continue
            if (!candidate.knownEdit &&
                (candidate.ms - startMs < MIN_SCENE_MS || endMs - candidate.ms < MIN_SCENE_MS ||
                    selected.any { abs(it.ms - candidate.ms) < MIN_SCENE_MS })) continue
            selected += candidate
        }
        val boundaries = listOf(startMs) + selected.map { it.ms }.sorted() + endMs
        return boundaries.zipWithNext().mapNotNull { (start, end) ->
            val midpoint = start + (end - start) / 2
            observed.asSequence().filter { it.outputPtsMs >= start && it.outputPtsMs < end }
                .minByOrNull { abs(it.outputPtsMs - midpoint) }
                ?.let { Scene(start, end, it.index) }
        }
    }

    private fun difference(a: IntArray, b: IntArray): Double {
        if (a.size != b.size || a.isEmpty()) return 0.0
        var sum = 0.0
        for (i in a.indices) {
            val first = hsv(a[i])
            val second = hsv(b[i])
            val hue = abs(first.h - second.h)
            val hueDistance = min(hue, 1 - hue) * 2 * min(first.s, second.s)
            sum += 0.4 * hueDistance + 0.2 * abs(first.s - second.s) + 0.4 * abs(first.v - second.v)
        }
        return sum / a.size
    }

    private fun hsv(rgb: Int): Hsv {
        val r = ((rgb ushr 16) and 255) / 255.0
        val g = ((rgb ushr 8) and 255) / 255.0
        val b = (rgb and 255) / 255.0
        val value = maxOf(r, g, b)
        val span = value - minOf(r, g, b)
        if (span == 0.0) return Hsv(0.0, 0.0, value)
        val sector = when (value) {
            r -> (g - b) / span
            g -> (b - r) / span + 2
            else -> (r - g) / span + 4
        }
        return Hsv((sector / 6 + 1) % 1, span / value, value)
    }

    private const val SIGNATURE_WIDTH = 24
    private const val SIGNATURE_HEIGHT = 14
    private const val WINDOW = 2
    private const val MIN_SCENE_MS = 600L
    private const val MIN_CONTENT_SCORE = 0.13
    private const val ADAPTIVE_RATIO = 2.5
    private const val NO_NEIGHBOR_BASELINE = 0.1
    private const val RETURN_SIMILARITY = 0.06
}
