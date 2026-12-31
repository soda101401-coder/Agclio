package com.agclio.core.video

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class WordAnchor(
    val startTokenId: Int? = null,
    val endTokenId: Int? = null,
    val phrase: String? = null,
    val startOffsetMs: Long = 0L,
    val endOffsetMs: Long = 0L,
)

@Serializable
data class SubjectBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val confidence: Float = 1f,
) {
    fun centerX(): Float = ((left + right) * 0.5f).coerceIn(0f, 1f)
    fun centerY(): Float = ((top + bottom) * 0.5f).coerceIn(0f, 1f)
}

@Serializable
enum class ShotSamplingMode {
    @SerialName("eco")
    ECO,

    @SerialName("auto")
    AUTO,

    @SerialName("fine")
    FINE,
}

@Serializable
enum class ShotScale {
    @SerialName("close_up")
    CLOSE_UP,

    @SerialName("medium")
    MEDIUM,

    @SerialName("wide")
    WIDE,

    @SerialName("detail")
    DETAIL,

    @SerialName("unknown")
    UNKNOWN,
}

@Serializable
enum class ShotKind {
    @SerialName("action")
    ACTION,

    @SerialName("static_hold")
    STATIC_HOLD,

    @SerialName("discard")
    DISCARD,
}

@Serializable
data class ShotCard(
    val shotId: String,
    val assetId: String = PRIMARY_ASSET_ID,
    val startMs: Long,
    val endMs: Long,
    val keyframeMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val hasAudio: Boolean = false,
    val summary: String? = null,
    val tags: List<String> = emptyList(),
    val subjectBox: SubjectBox? = null,
    val faceBox: CropRect? = null,
    val avoidRects: List<CropRect>? = null,
    val subjectSamples: List<SubjectSample>? = null,
    val shotScale: ShotScale? = null,
    val motionScore: Float? = null,
    val sharpnessScore: Float? = null,
    val hasEmbeddedText: Boolean? = null,
    val embeddedTextRegion: String? = null,
    val mood: String? = null,
    val contactSheetLabel: String? = null,
    val shotKind: ShotKind? = null,
    val peakMs: Long? = null,
    val discardReason: String? = null,
    val clusterId: String? = null,
    val staticSpanMs: Long? = null,
    val keepForExport: Boolean? = null,
    val clipName: String? = null,
    val transcriptSnippet: String? = null,
    val hasSpeech: Boolean? = null,
)

@Serializable
data class ContactSheetCell(
    val cellIndex: Int,
    val label: String,
    val shotId: String,
    val assetId: String = PRIMARY_ASSET_ID,
    val startMs: Long,
    val endMs: Long,
    val keyframeMs: Long = 0L,
    val sharpnessScore: Float? = null,
    val motionScore: Float? = null,
    val phase: String? = null,
)

@Serializable
data class ContactSheetArtifact(
    val sheetId: String,
    val assetId: String? = null,
    val samplingMode: ShotSamplingMode = ShotSamplingMode.AUTO,
    val cols: Int = 3,
    val rows: Int = 3,
    val width: Int = 0,
    val height: Int = 0,
    val mimeType: String = "image/jpeg",
    val jpegBase64: String,
    val cells: List<ContactSheetCell> = emptyList(),
    val createdAtMs: Long = 0L,
)

@Serializable
enum class ShotEntryStatus {
    @SerialName("proposed")
    PROPOSED,

    @SerialName("approved")
    APPROVED,

    @SerialName("replaced")
    REPLACED,

    @SerialName("skipped")
    SKIPPED,
}

@Serializable
data class ShotSheetEntry(
    val entryId: String,
    val sentenceIndex: Int = 0,
    val narrationText: String = "",
    val wordAnchor: WordAnchor? = null,
    val outStartMs: Long,
    val outEndMs: Long,
    val assetId: String = PRIMARY_ASSET_ID,
    val srcStartMs: Long = 0L,
    val srcEndMs: Long? = null,
    val shotId: String? = null,
    val keepPrimaryAudio: Boolean = true,
    val cropRect: CropRect? = null,
    val cropFitMode: CropFitMode = CropFitMode.FILL,
    val effect: VisualEffectKind? = null,
    val transitionIn: TransitionKind? = null,
    val status: ShotEntryStatus = ShotEntryStatus.PROPOSED,
)

@Serializable
data class ShotSheet(
    val title: String = "",
    val preset: ShortFormPreset = ShortFormPreset.NONE,
    val audioDriven: Boolean = false,
    val entries: List<ShotSheetEntry> = emptyList(),
)

@Serializable
data class ShotFraming(
    val assetId: String,
    val startMs: Long,
    val endMs: Long,
    val subjectBox: SubjectBox? = null,
    val faceBox: CropRect? = null,
    val peakMs: Long? = null,
    val faceSampleMs: Long? = null,
    val subjectSamples: List<SubjectSample> = emptyList(),
    val avoidRects: List<CropRect> = emptyList(),
)

@Serializable
data class SubjectSample(
    val timeMs: Long,
    val subject: SubjectBox? = null,
)

@Serializable
data class ReframeConfig(
    val smoothingAlpha: Float = 0.28f,
    val deadband: Float = 0.035f,
    val minKeyframeGapMs: Long = 450L,
    val maxKeyframes: Int = 24,
    val defaultFocusY: Float = 0.42f,
)

@Serializable
data class ReframeResult(
    val cropRect: CropRect,
    val keyframes: List<TransformKeyframe> = emptyList(),
    val detectedSampleCount: Int = 0,
    val totalSampleCount: Int = 0,
)
