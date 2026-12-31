package com.agclio.core.video

import android.content.Context
import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class VideoLivePhase(val wire: String) {
    INSPECTING("inspecting"),
    TRANSCRIBING("transcribing"),
    VOICEOVER("voiceover"),
    TEMPLATE("template"),
    PLANNING("planning"),
    REVIEWING("reviewing"),
    EXPORTING("exporting"),
    READY("ready");

    companion object {
        fun fromWire(value: String?): VideoLivePhase =
            entries.firstOrNull { it.wire == value } ?: READY
    }
}

/**
 * In-memory live projection of an active video editing session for DOT's light-info preview bubble.
 * Decoded frames are carried as JPEG bytes with a monotonic [frameSeq] so UI layers outside
 * `core-video` can decode to Compose `ImageBitmap` without introducing a Compose dependency here.
 */
data class VideoLivePreviewState(
    val planId: String,
    val phase: VideoLivePhase = VideoLivePhase.READY,
    val running: Boolean = false,
    val version: Int = 0,
    val outputDurationMs: Long = 0L,
    val aspectRatio: String? = null,
    val previewJpegBytes: ByteArray? = null,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val frameVersion: Int = 0,
    val frameSeq: Long = 0L,
    val previewError: String? = null,
    val updatedAtMs: Long = 0L,
) {
    val hasCurrentFrame: Boolean get() =
        version > 0 && frameVersion == version && previewJpegBytes != null

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoLivePreviewState) return false
        return planId == other.planId &&
            phase == other.phase &&
            running == other.running &&
            version == other.version &&
            outputDurationMs == other.outputDurationMs &&
            aspectRatio == other.aspectRatio &&
            frameWidth == other.frameWidth &&
            frameHeight == other.frameHeight &&
            frameVersion == other.frameVersion &&
            frameSeq == other.frameSeq &&
            (previewJpegBytes == null) == (other.previewJpegBytes == null) &&
            previewError == other.previewError &&
            updatedAtMs == other.updatedAtMs
    }

    override fun hashCode(): Int {
        var result = planId.hashCode()
        result = 31 * result + phase.hashCode()
        result = 31 * result + running.hashCode()
        result = 31 * result + version
        result = 31 * result + outputDurationMs.hashCode()
        result = 31 * result + (aspectRatio?.hashCode() ?: 0)
        result = 31 * result + frameWidth
        result = 31 * result + frameHeight
        result = 31 * result + frameVersion
        result = 31 * result + frameSeq.hashCode()
        result = 31 * result + (previewJpegBytes != null).hashCode()
        result = 31 * result + (previewError?.hashCode() ?: 0)
        result = 31 * result + updatedAtMs.hashCode()
        return result
    }
}

object VideoLivePreviewBridge {
    private val seq = AtomicLong(0L)
    private val _entries = MutableStateFlow<Map<String, VideoLivePreviewState>>(emptyMap())
    val entries: StateFlow<Map<String, VideoLivePreviewState>> = _entries.asStateFlow()

    fun current(planId: String): VideoLivePreviewState? = _entries.value[planId]

    /** The runtime publishes the real event/frame projection; UI can subscribe across processes. */
    internal fun resetHostReceipts() {
        _entries.value = emptyMap()
    }

    internal suspend fun publishHostReceipts(context: Context, generation: String) {
        VideoLivePreviewReceipt.retirePreviousGenerations(context, generation)
        val published = HashMap<String, VideoLivePreviewState>()
        entries.collect { states ->
            for ((id, state) in states) {
                if (published[id] == state) continue
                try {
                    VideoLivePreviewReceipt.write(context, generation, state, published[id])
                    published[id] = state
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    Log.w("VideoLivePreview", "Could not publish live preview receipt", failure)
                }
            }
        }
    }

    fun observe(context: Context, generation: String, planId: String): Flow<VideoLivePreviewState?> =
        VideoLivePreviewReceipt.observe(context.applicationContext, generation, planId)

    fun hasFrameForVersion(planId: String, version: Int): Boolean {
        val state = _entries.value[planId] ?: return false
        return state.previewJpegBytes != null && state.frameVersion == version
    }

    fun onActivityUpdated(
        planId: String,
        phaseWire: String?,
        running: Boolean,
        version: Int? = null,
        outputDurationMs: Long? = null,
        tsMs: Long = System.currentTimeMillis(),
    ) {
        if (planId.isBlank()) return
        val phase = if (running) VideoLivePhase.fromWire(phaseWire) else VideoLivePhase.READY
        // The Rust activity lease already combines real concurrent work. Do not invent a
        // local delayed idle transition that could outlive the owning runtime.
        updateEntry(planId) { prev ->
            prev.copy(
                phase = phase,
                running = running,
                version = version?.takeIf { it > 0 } ?: prev.version,
                previewError = prev.previewError.takeIf { version == null || version == prev.version },
                outputDurationMs = outputDurationMs?.takeIf { it >= 0L } ?: prev.outputDurationMs,
                updatedAtMs = tsMs,
            )
        }
    }

    fun onPlanUpdated(
        planId: String,
        version: Int,
        outputDurationMs: Long,
        aspectRatio: String? = null,
        tsMs: Long = System.currentTimeMillis(),
    ) {
        if (planId.isBlank()) return
        updateEntry(planId) { prev ->
            prev.copy(
                version = if (version > 0) version else prev.version,
                previewError = prev.previewError.takeIf { version == prev.version },
                outputDurationMs = if (outputDurationMs >= 0L) outputDurationMs else prev.outputDurationMs,
                aspectRatio = aspectRatio?.takeIf { it.isNotBlank() } ?: prev.aspectRatio,
                updatedAtMs = tsMs,
            )
        }
    }

    fun onFrameCaptured(
        planId: String,
        version: Int,
        jpegBytes: ByteArray,
        width: Int,
        height: Int,
        tsMs: Long = System.currentTimeMillis(),
    ) {
        if (planId.isBlank() || jpegBytes.isEmpty()) return
        val nextSeq = seq.incrementAndGet()
        updateEntry(planId) { prev ->
            // The active version can move backwards on undo. Never label an old frame as new.
            if (prev.version > 0 && prev.version != version) return@updateEntry prev
            prev.copy(
                version = version,
                previewJpegBytes = jpegBytes,
                frameWidth = width.coerceAtLeast(0),
                frameHeight = height.coerceAtLeast(0),
                frameVersion = version,
                frameSeq = nextSeq,
                previewError = null,
                updatedAtMs = tsMs,
            )
        }
    }

    fun onFrameFailed(planId: String, version: Int, reason: String) {
        updateEntry(planId) { prev ->
            if (prev.version != version || prev.hasCurrentFrame) prev
            else prev.copy(previewError = reason, updatedAtMs = System.currentTimeMillis())
        }
    }

    private inline fun updateEntry(
        planId: String,
        crossinline transform: (VideoLivePreviewState) -> VideoLivePreviewState,
    ) {
        _entries.update { map ->
            val prev = map[planId] ?: VideoLivePreviewState(planId = planId)
            val next = transform(prev)
            if (next == prev && map.containsKey(planId)) map else map + (planId to next)
        }
    }
}
