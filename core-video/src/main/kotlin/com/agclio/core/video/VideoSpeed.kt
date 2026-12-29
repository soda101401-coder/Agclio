package com.agclio.core.video

import kotlinx.serialization.Serializable
import kotlin.math.roundToLong

@Serializable
data class SpeedChange(val srcMs: Long, val speed: Float)

@Serializable
data class SpeedNode(val offsetMs: Long, val speed: Float)

internal val KeptSegment.minimumSpeed: Float
    get() = minOf(speed, speedChanges.minOfOrNull { it.speed } ?: speed)

// Changes use absolute source timestamps. Media3 uses time relative to the clipped item.
internal fun KeptSegment.nextChangeIndex(srcMs: Long): Int {
    val index = speedChanges.binarySearchBy(srcMs) { it.srcMs }
    return if (index < 0) -index - 1 else index + 1
}

fun KeptSegment.speedAtSource(srcMs: Long): Float =
    (speedChanges.getOrNull(nextChangeIndex(srcMs) - 1)?.speed ?: speed).coerceIn(0.25f, 4f)

fun KeptSegment.outputAtSource(srcMs: Long): Long {
    var start = srcStartMs
    var rate = speed.toDouble()
    var elapsed = 0.0
    for (change in speedChanges) {
        if (srcMs <= change.srcMs) break
        elapsed += (change.srcMs - start) / rate
        rate = change.speed.toDouble()
        start = change.srcMs
    }
    elapsed += (srcMs.coerceIn(srcStartMs, srcEndMs) - start) / rate
    return outStartMs + elapsed.roundToLong()
}

fun KeptSegment.sourceAtOutput(outMs: Long): Long {
    if (outMs >= outEndMs) return srcEndMs
    var left = (outMs - outStartMs).coerceAtLeast(0L).toDouble()
    var start = srcStartMs
    var rate = speed.toDouble()
    for (change in speedChanges) {
        val duration = (change.srcMs - start) / rate
        if (left <= duration) break
        left -= duration
        start = change.srcMs
        rate = change.speed.toDouble()
    }
    return (start + (left * rate).roundToLong()).coerceAtMost(srcEndMs)
}

/** Old drafts retained both endpoints but no rate changes. */
fun AudioTrackClip.detachedSegment(): KeptSegment? {
    if (role != AudioTrackRole.DETACHED_VOICE) return null
    val end = srcEndMs ?: return null
    val outputEnd = outEndMs ?: return null
    val average = (end - srcStartMs).toFloat() / (outputEnd - outStartMs).coerceAtLeast(1)
    return KeptSegment(
        0, srcStartMs, end, outStartMs, outputEnd,
        speed = speedChanges.firstOrNull()?.speed ?: average.coerceIn(0.25f, 4f),
        speedChanges = speedChanges.drop(1),
    )
}
