package com.agclio.core.video

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 1-to-1 Kotlin mirror of `agclio-video-plan` Rust JSON contracts.
 */
@Serializable
data class MediaProbe(
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val fps: Float = 30f,
    val hasAudio: Boolean = true,
    val isHdr: Boolean = false,
    val rotationDegrees: Int = 0,
    val fileName: String = "",
    val contentUri: String? = null,
)

@Serializable
enum class TokenKind {
    @SerialName("word")
    WORD,

    @SerialName("filler")
    FILLER,

    @SerialName("retake")
    RETAKE,

    @SerialName("silence")
    SILENCE,
}

@Serializable
data class Token(
    val id: Int,
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val kind: TokenKind = TokenKind.WORD,
    val deleted: Boolean = false,
    val confidence: Float? = null,
    val reason: String? = null,
    val timingAccuracy: String? = null,
)

@Serializable
data class Transcript(
    val language: String = "zh",
    val tokens: List<Token> = emptyList(),
)

@Serializable
enum class EditStyle {
    @SerialName("tight")
    TIGHT,

    @SerialName("natural")
    NATURAL,

    @SerialName("podcast")
    PODCAST,
}

@Serializable
enum class AspectRatio {
    @SerialName("9:16")
    PORTRAIT_9X16,

    @SerialName("16:9")
    LANDSCAPE_16X9,

    @SerialName("1:1")
    SQUARE_1X1,

    @SerialName("original")
    ORIGINAL,
}

@Serializable
enum class CaptionPreset {
    @SerialName("clean")
    CLEAN,

    @SerialName("bold_card")
    BOLD_CARD,

    @SerialName("minimal")
    MINIMAL,

    @SerialName("off")
    OFF,
}

@Serializable
data class SafeZone(
    val top: Float,
    val bottom: Float,
    val left: Float,
    val right: Float,
)

@Serializable
enum class TimelineRangeAction {
    @SerialName("cut") CUT,
    @SerialName("restore") RESTORE,
}

@Serializable
enum class TimelineCoordinate {
    @SerialName("source") SOURCE,
    @SerialName("output") OUTPUT,
}

/** User/Agent time-based intent; Rust normalizes persisted overrides to source coordinates. */
@Serializable
data class TimelineRangeEdit(
    val action: TimelineRangeAction,
    val startMs: Long,
    val endMs: Long,
    val timeline: TimelineCoordinate = TimelineCoordinate.SOURCE,
)

@Serializable
data class EditRequest(
    val style: EditStyle = EditStyle.NATURAL,
    val aspectRatio: AspectRatio = AspectRatio.PORTRAIT_9X16,
    val captionPreset: CaptionPreset = CaptionPreset.CLEAN,
    val removeFillers: Boolean = true,
    val removeRetakes: Boolean = true,
    val removePauses: Boolean = true,
    val punchIn: Boolean = true,
    val cutTokenIds: List<Int> = emptyList(),
    val restoreTokenIds: List<Int> = emptyList(),
    val replaceTerms: Map<String, String> = emptyMap(),
    val overridePauseMs: Long? = null,
    val overrideMinCutMs: Long? = null,
    val overrideMaxCaptionChars: Int? = null,
    val rangeEdits: List<TimelineRangeEdit> = emptyList(),
)

/**
 * Incremental patch merged on top of the active `EditRequest` in Rust `local-bridge`.
 * Unspecified fields stay untouched.
 */
@Serializable
data class EditPatch(
    val style: EditStyle? = null,
    val aspectRatio: AspectRatio? = null,
    val captionPreset: CaptionPreset? = null,
    val removeFillers: Boolean? = null,
    val removeRetakes: Boolean? = null,
    val removePauses: Boolean? = null,
    val punchIn: Boolean? = null,
    val cutTokenIds: List<Int>? = null,
    val restoreTokenIds: List<Int>? = null,
    val addCutTokenIds: List<Int> = emptyList(),
    val addRestoreTokenIds: List<Int> = emptyList(),
    val replaceTerms: Map<String, String>? = null,
    val mergeReplaceTerms: Map<String, String> = emptyMap(),
    val overridePauseMs: Long? = null,
    val clearOverridePauseMs: Boolean = false,
    val overrideMinCutMs: Long? = null,
    val clearOverrideMinCutMs: Boolean = false,
    val overrideMaxCaptionChars: Int? = null,
    val clearOverrideMaxCaptionChars: Boolean = false,
    val rangeEdits: List<TimelineRangeEdit> = emptyList(),
    val clearRangeEdits: Boolean = false,
    val expectedVersion: Int? = null,
)

@Serializable
data class KeptSegment(
    val index: Int,
    val srcStartMs: Long,
    val srcEndMs: Long,
    val outStartMs: Long,
    val outEndMs: Long,
    val scale: Float = 1f,
    val focusX: Float = 0.5f,
    val focusY: Float = 0.38f,
    val audioFadeMs: Int = 24,
) {
    val durationMs: Long get() = (srcEndMs - srcStartMs).coerceAtLeast(0L)
}

@Serializable
data class CaptionWordTiming(
    val tokenId: Int,
    val text: String,
    val outStartMs: Long,
    val outEndMs: Long,
)

@Serializable
data class CaptionEvent(
    val index: Int,
    val outStartMs: Long,
    val outEndMs: Long,
    val text: String,
    val lines: List<String> = emptyList(),
    val tokenIds: List<Int> = emptyList(),
    val words: List<CaptionWordTiming> = emptyList(),
)

@Serializable
data class PlanStats(
    val sourceDurationMs: Long = 0L,
    val outputDurationMs: Long = 0L,
    val savedMs: Long = 0L,
    val savedRatio: Float = 0f,
    val segmentCount: Int = 0,
    val fillerCuts: Int = 0,
    val retakeCuts: Int = 0,
    val pauseCuts: Int = 0,
    val manualCuts: Int = 0,
    val manualRangeCuts: Int = 0,
    val mergedIslands: Int = 0,
    val warnings: List<String> = emptyList(),
)

@Serializable
data class EditPlan(
    val planId: String,
    val version: Int,
    val style: EditStyle,
    val aspectRatio: AspectRatio,
    val captionPreset: CaptionPreset,
    val safeZone: SafeZone,
    val targetLufs: Float = -14f,
    val probe: MediaProbe,
    val tokens: List<Token> = emptyList(),
    val keptSegments: List<KeptSegment> = emptyList(),
    val captions: List<CaptionEvent> = emptyList(),
    val stats: PlanStats = PlanStats(),
)

@Serializable
data class PackedTranscript(
    val markdown: String,
    val tokenCount: Int,
    val lineCount: Int,
    val silenceThresholdMs: Long,
)


