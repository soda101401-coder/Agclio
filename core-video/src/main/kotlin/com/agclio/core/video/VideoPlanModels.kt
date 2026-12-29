package com.agclio.core.video

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/** Canonical asset identifier for the primary source video of an edit session. */
const val PRIMARY_ASSET_ID: String = "primary"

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
enum class AssetKind {
    @SerialName("video")
    VIDEO,

    @SerialName("image")
    IMAGE,

    @SerialName("audio")
    AUDIO,
}

@Serializable
data class AudioProfile(
    val bpm: Float? = null,
    val beatTimesMs: List<Long> = emptyList(),
    val peakTimesMs: List<Long> = emptyList(),
    val speechSegments: List<List<Long>> = emptyList(),
    val peakDbfs: Float? = null,
)

@Serializable
data class MediaAsset(
    val assetId: String,
    val kind: AssetKind = AssetKind.VIDEO,
    val probe: MediaProbe,
    val label: String? = null,
    val audioProfile: AudioProfile? = null,
)

@Serializable
data class ColorGrade(
    val brightness: Float = 0f,
    val contrast: Float = 0f,
    val saturation: Float = 0f,
    val preset: String? = null,
    val lutPath: String? = null,
    val lutIntensity: Float = 1f,
    val temperature: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val sharpen: Float = 0f,
    val skinSmooth: Float = 0f,
    val skinWhiten: Float = 0f,
    val skinRosy: Float = 0f,
) {
    fun resolved(): Triple<Float, Float, Float> {
        val (pb, pc, ps) = when (preset?.trim()) {
            "warm" -> Triple(0.04f, 0.08f, 0.14f)
            "cool" -> Triple(-0.02f, 0.06f, -0.08f)
            "cinematic" -> Triple(-0.03f, 0.18f, -0.14f)
            "vivid" -> Triple(0.04f, 0.12f, 0.28f)
            "bw" -> Triple(0.0f, 0.16f, -1.0f)
            "film_kodak" -> Triple(0.03f, 0.14f, 0.18f)
            "fuji_clean" -> Triple(0.05f, 0.06f, 0.08f)
            "cyber_neon" -> Triple(-0.04f, 0.24f, 0.36f)
            "matte_fade" -> Triple(0.06f, -0.12f, -0.18f)
            "golden_hour" -> Triple(0.06f, 0.10f, 0.24f)
            else -> Triple(0.0f, 0.0f, 0.0f)
        }
        return Triple(
            (pb + brightness).coerceIn(-1f, 1f),
            (pc + contrast).coerceIn(-1f, 1f),
            (ps + saturation).coerceIn(-1f, 1f),
        )
    }

    fun hasProOrBeauty(): Boolean =
        kotlin.math.abs(temperature) > 1e-3f ||
            kotlin.math.abs(highlights) > 1e-3f ||
            kotlin.math.abs(shadows) > 1e-3f ||
            sharpen > 1e-3f ||
            skinSmooth > 1e-3f ||
            skinWhiten > 1e-3f ||
            skinRosy > 1e-3f

    fun isIdentity(): Boolean {
        val (b, c, s) = resolved()
        val hasLut = !lutPath.isNullOrBlank() && lutIntensity > 1e-3f
        return !hasLut && !hasProOrBeauty() && kotlin.math.abs(b) < 1e-3f && kotlin.math.abs(c) < 1e-3f && kotlin.math.abs(s) < 1e-3f
    }
}

@Serializable
enum class TransitionKind {
    @SerialName("none")
    NONE,

    @SerialName("fade_black")
    FADE_BLACK,

    @SerialName("flash_white")
    FLASH_WHITE,

    @SerialName("zoom_in")
    ZOOM_IN,

    @SerialName("zoom_out")
    ZOOM_OUT,

    @SerialName("slide_left")
    SLIDE_LEFT,

    @SerialName("slide_right")
    SLIDE_RIGHT,

    @SerialName("slide_up")
    SLIDE_UP,

    @SerialName("wipe_left")
    WIPE_LEFT,

    @SerialName("circle_iris")
    CIRCLE_IRIS,

    @SerialName("blur_dissolve")
    BLUR_DISSOLVE,

    @SerialName("glitch_cut")
    GLITCH_CUT,

    @SerialName("spin_blur")
    SPIN_BLUR,
}

@Serializable
enum class CropFitMode {
    @SerialName("fill")
    FILL,

    @SerialName("blur_bg")
    BLUR_BG,

    @SerialName("pad_black")
    PAD_BLACK,
}

@Serializable
data class CropRect(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f,
)

@Serializable
enum class EasingKind {
    @SerialName("linear")
    LINEAR,

    @SerialName("ease_in")
    EASE_IN,

    @SerialName("ease_out")
    EASE_OUT,

    @SerialName("ease_in_out")
    EASE_IN_OUT,
}

@Serializable
data class TransformKeyframe(
    val timeMs: Long,
    val scale: Float = 1f,
    val translateX: Float = 0f,
    val translateY: Float = 0f,
    val rotationDegrees: Float = 0f,
    val opacity: Float = 1f,
    val easing: EasingKind = EasingKind.LINEAR,
)

@Serializable
enum class MaskKind {
    @SerialName("none")
    NONE,

    @SerialName("circle")
    CIRCLE,

    @SerialName("rounded_rect")
    ROUNDED_RECT,

    @SerialName("linear_gradient")
    LINEAR_GRADIENT,

    @SerialName("split_screen")
    SPLIT_SCREEN,
}

@Serializable
data class MaskSpec(
    val kind: MaskKind = MaskKind.NONE,
    val centerX: Float = 0.5f,
    val centerY: Float = 0.5f,
    val width: Float = 0.8f,
    val height: Float = 0.8f,
    val cornerRadius: Float = 0.12f,
    val feather: Float = 0.02f,
    val angleDegrees: Float = 0f,
    val splitRatio: Float = 0.5f,
    val invert: Boolean = false,
)

@Serializable
enum class VisualEffectKind {
    @SerialName("zoom_punch")
    ZOOM_PUNCH,

    @SerialName("shake")
    SHAKE,

    @SerialName("vignette")
    VIGNETTE,

    @SerialName("blur_bg")
    BLUR_BG,

    @SerialName("heartbeat")
    HEARTBEAT,

    @SerialName("micro_shake")
    MICRO_SHAKE,

    @SerialName("glitch")
    GLITCH,

    @SerialName("chromatic")
    CHROMATIC,

    @SerialName("film_grain")
    FILM_GRAIN,

    @SerialName("bloom")
    BLOOM,

    @SerialName("vhs")
    VHS,

    @SerialName("radial_blur")
    RADIAL_BLUR,

    @SerialName("flash_black")
    FLASH_BLACK,

    @SerialName("pixelate")
    PIXELATE,

    @SerialName("neon_edge")
    NEON_EDGE,

    @SerialName("retro_warm")
    RETRO_WARM,
}

@Serializable
data class VisualEffectSpec(
    val kind: VisualEffectKind,
    val intensity: Float = 0.5f,
    val durationMs: Int? = null,
)

@Serializable
enum class OverlayEntranceAnim {
    @SerialName("none")
    NONE,

    @SerialName("pop")
    POP,

    @SerialName("slide_up")
    SLIDE_UP,

    @SerialName("fade")
    FADE,
}

@Serializable
enum class ShortFormPreset {
    @SerialName("none")
    NONE,

    @SerialName("feed_ad")
    FEED_AD,

    @SerialName("talking_head")
    TALKING_HEAD,

    @SerialName("commentary_montage")
    COMMENTARY_MONTAGE,
}

@Serializable
data class PipTrackItem(
    val pipId: String,
    val assetId: String,
    val srcStartMs: Long = 0L,
    val srcEndMs: Long? = null,
    val outStartMs: Long,
    val outEndMs: Long,
    val x: Float = 0.72f,
    val y: Float = 0.24f,
    val scale: Float = 0.32f,
    val rotationDegrees: Float = 0f,
    val opacity: Float = 1f,
    val volume: Float = 0f,
    val muted: Boolean = true,
    val cropRect: CropRect? = null,
    val mask: MaskSpec? = null,
    val keyframes: List<TransformKeyframe> = emptyList(),
    val wordAnchor: WordAnchor? = null,
)

@Serializable
data class ClipTransition(
    val kind: TransitionKind = TransitionKind.NONE,
    val durationMs: Int = 300,
)

@Serializable
enum class AudioTrackRole {
    @SerialName("bgm")
    BGM,

    @SerialName("voiceover")
    VOICEOVER,

    @SerialName("sfx")
    SFX,

    @SerialName("detached_voice")
    DETACHED_VOICE,
}

@Serializable
data class AudioDuckingConfig(
    val enabled: Boolean = true,
    val attackMs: Int = 20,
    val releaseMs: Int = 250,
    val duckDb: Float = -12f,
    val speechThresholdDb: Float = -20f,
)

@Serializable
data class AudioTrackClip(
    val clipId: String,
    val assetId: String,
    val role: AudioTrackRole = AudioTrackRole.BGM,
    val srcStartMs: Long = 0L,
    val srcEndMs: Long? = null,
    val outStartMs: Long = 0L,
    val outEndMs: Long? = null,
    val volume: Float = 1f,
    val looping: Boolean = false,
    val fadeInMs: Int = 300,
    val fadeOutMs: Int = 500,
    val duckUnderSpeech: Boolean = true,
    val wordAnchor: WordAnchor? = null,
)

@Serializable
enum class OverlayKind {
    @SerialName("title")
    TITLE,

    @SerialName("callout")
    CALLOUT,

    @SerialName("lower_third")
    LOWER_THIRD,

    @SerialName("watermark")
    WATERMARK,

    @SerialName("sticker")
    STICKER,

    @SerialName("image")
    IMAGE,
}

@Serializable
enum class OverlayPosition {
    @SerialName("top")
    TOP,

    @SerialName("center")
    CENTER,

    @SerialName("bottom")
    BOTTOM,

    @SerialName("top_left")
    TOP_LEFT,

    @SerialName("top_right")
    TOP_RIGHT,

    @SerialName("bottom_left")
    BOTTOM_LEFT,

    @SerialName("bottom_right")
    BOTTOM_RIGHT,
}

@Serializable
data class OverlayItem(
    val overlayId: String,
    val kind: OverlayKind = OverlayKind.TITLE,
    val text: String = "",
    val subtitle: String? = null,
    val outStartMs: Long,
    val outEndMs: Long,
    val position: OverlayPosition = OverlayPosition.TOP,
    val stylePreset: String = "clean",
    val assetId: String? = null,
    val x: Float? = null,
    val y: Float? = null,
    val scale: Float = 1f,
    val rotationDegrees: Float = 0f,
    val opacity: Float = 1f,
    val entranceAnim: OverlayEntranceAnim = OverlayEntranceAnim.NONE,
    val mask: MaskSpec? = null,
    val keyframes: List<TransformKeyframe> = emptyList(),
    val wordAnchor: WordAnchor? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("op")
sealed interface ClipEditOp {
    @Serializable
    @SerialName("append_clip")
    data class AppendClip(
        val assetId: String,
        val srcStartMs: Long = 0L,
        val srcEndMs: Long? = null,
        val speed: Float = 1f,
        val volume: Float = 1f,
        val muted: Boolean = false,
        val colorGrade: ColorGrade? = null,
        val transitionIn: ClipTransition? = null,
        val transitionOut: ClipTransition? = null,
    ) : ClipEditOp

    @Serializable
    @SerialName("insert_broll")
    data class InsertBroll(
        val assetId: String,
        val outStartMs: Long,
        val outEndMs: Long,
        val srcStartMs: Long = 0L,
        val srcEndMs: Long? = null,
        val keepPrimaryAudio: Boolean = true,
        val transitionIn: ClipTransition? = null,
        val transitionOut: ClipTransition? = null,
    ) : ClipEditOp

    @Serializable
    @SerialName("set_clip_speed")
    data class SetClipSpeed(
        val segmentIndex: Int? = null,
        val speed: Float,
    ) : ClipEditOp

    @Serializable
    @SerialName("set_speed_range")
    data class SetSpeedRange(
        val startMs: Long,
        val endMs: Long,
        val speed: Float,
        val segmentIndex: Int? = null,
    ) : ClipEditOp

    @Serializable
    @SerialName("set_speed_curve")
    data class SetSpeedCurve(
        val segmentIndex: Int,
        val startMs: Long? = null,
        val endMs: Long? = null,
        val preset: String? = null,
        val focusMs: Long? = null,
        val intensity: Float? = null,
        val nodes: List<SpeedNode> = emptyList(),
    ) : ClipEditOp

    @Serializable
    @SerialName("set_clip_audio")
    data class SetClipAudio(
        val segmentIndex: Int? = null,
        val volume: Float? = null,
        val muted: Boolean? = null,
    ) : ClipEditOp

    @Serializable
    @SerialName("set_clip_color")
    data class SetClipColor(
        val segmentIndex: Int? = null,
        val colorGrade: ColorGrade? = null,
    ) : ClipEditOp

    @Serializable
    @SerialName("set_clip_transform")
    data class SetClipTransform(
        val segmentIndex: Int? = null,
        val scale: Float? = null,
        val focusX: Float? = null,
        val focusY: Float? = null,
        val rotationDegrees: Int? = null,
        val flipHorizontal: Boolean? = null,
        val flipVertical: Boolean? = null,
    ) : ClipEditOp

    @Serializable
    @SerialName("set_clip_transition")
    data class SetClipTransition(
        val segmentIndex: Int? = null,
        val transitionIn: ClipTransition? = null,
        val transitionOut: ClipTransition? = null,
    ) : ClipEditOp

    @Serializable
    @SerialName("split_segment")
    data class SplitSegment(
        val segmentIndex: Int,
        val offsetMs: Long,
    ) : ClipEditOp

    @Serializable
    @SerialName("delete_segment")
    data class DeleteSegment(
        val segmentIndex: Int,
    ) : ClipEditOp

    @Serializable
    @SerialName("reorder_segments")
    data class ReorderSegments(
        val order: List<Int>,
    ) : ClipEditOp

    @Serializable
    @SerialName("set_clip_crop")
    data class SetClipCrop(
        val segmentIndex: Int? = null,
        val cropRect: CropRect? = null,
        val cropFitMode: CropFitMode? = null,
    ) : ClipEditOp

    @Serializable
    @SerialName("set_clip_mask")
    data class SetClipMask(
        val segmentIndex: Int? = null,
        val mask: MaskSpec? = null,
    ) : ClipEditOp

    @Serializable
    @SerialName("set_clip_effects")
    data class SetClipEffects(
        val segmentIndex: Int? = null,
        val effects: List<VisualEffectSpec> = emptyList(),
    ) : ClipEditOp

    @Serializable
    @SerialName("set_clip_keyframes")
    data class SetClipKeyframes(
        val segmentIndex: Int? = null,
        val keyframes: List<TransformKeyframe> = emptyList(),
    ) : ClipEditOp
}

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
    val clipOps: List<ClipEditOp> = emptyList(),
    val audioTracks: List<AudioTrackClip> = emptyList(),
    val ducking: AudioDuckingConfig = AudioDuckingConfig(),
    val voiceDenoise: Boolean = false,
    val voiceDenoiseStrength: Float = 0.85f,
    val overlays: List<OverlayItem> = emptyList(),
    val shortFormPreset: ShortFormPreset = ShortFormPreset.NONE,
    val pipTracks: List<PipTrackItem> = emptyList(),
    val captionFontId: String? = null,
    val applyFontToTitles: Boolean = true,
    val captionStyle: CaptionStyleConfig? = null,
    val captionTranslations: Map<Int, String> = emptyMap(),
    val showBilingualCaptions: Boolean = true,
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
    val clipOps: List<ClipEditOp>? = null,
    val addClipOps: List<ClipEditOp> = emptyList(),
    val clearClipOps: Boolean = false,
    val audioTracks: List<AudioTrackClip>? = null,
    val addAudioTracks: List<AudioTrackClip> = emptyList(),
    val removeAudioTrackIds: List<String> = emptyList(),
    val clearAudioTracks: Boolean = false,
    val ducking: AudioDuckingConfig? = null,
    val voiceDenoise: Boolean? = null,
    val voiceDenoiseStrength: Float? = null,
    val overlays: List<OverlayItem>? = null,
    val addOverlays: List<OverlayItem> = emptyList(),
    val removeOverlayIds: List<String> = emptyList(),
    val clearOverlays: Boolean = false,
    val shortFormPreset: ShortFormPreset? = null,
    val pipTracks: List<PipTrackItem>? = null,
    val addPipTracks: List<PipTrackItem> = emptyList(),
    val removePipTrackIds: List<String> = emptyList(),
    val clearPipTracks: Boolean = false,
    val captionFontId: String? = null,
    val clearCaptionFontId: Boolean = false,
    val applyFontToTitles: Boolean? = null,
    val captionStyle: CaptionStyleConfig? = null,
    val clearCaptionStyle: Boolean = false,
    val captionTranslations: Map<Int, String>? = null,
    val mergeCaptionTranslations: Map<Int, String> = emptyMap(),
    val clearCaptionTranslations: Boolean = false,
    val showBilingualCaptions: Boolean? = null,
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
    val assetId: String = PRIMARY_ASSET_ID,
    val speed: Float = 1f,
    val volume: Float = 1f,
    val muted: Boolean = false,
    val rotationDegrees: Int = 0,
    val flipHorizontal: Boolean = false,
    val flipVertical: Boolean = false,
    val colorGrade: ColorGrade? = null,
    val transitionIn: ClipTransition? = null,
    val transitionOut: ClipTransition? = null,
    val audioDetached: Boolean = false,
    val cropRect: CropRect? = null,
    val cropFitMode: CropFitMode = CropFitMode.FILL,
    val mask: MaskSpec? = null,
    val effects: List<VisualEffectSpec> = emptyList(),
    val keyframes: List<TransformKeyframe> = emptyList(),
    val speedChanges: List<SpeedChange> = emptyList(),
) {
    val durationMs: Long get() = (srcEndMs - srcStartMs).coerceAtLeast(0L)
    val outputDurationMs: Long get() = (outEndMs - outStartMs).coerceAtLeast(0L)
    val isPrimaryAsset: Boolean get() = assetId.isBlank() || assetId == PRIMARY_ASSET_ID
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
    val secondaryText: String? = null,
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
    val assetCount: Int = 0,
    val audioTrackCount: Int = 0,
    val overlayCount: Int = 0,
    val pipTrackCount: Int = 0,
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
    val assets: List<MediaAsset> = emptyList(),
    val audioTracks: List<AudioTrackClip> = emptyList(),
    val ducking: AudioDuckingConfig = AudioDuckingConfig(),
    val voiceDenoise: Boolean = false,
    val voiceDenoiseStrength: Float = 0.85f,
    val overlays: List<OverlayItem> = emptyList(),
    val shortFormPreset: ShortFormPreset = ShortFormPreset.NONE,
    val pipTracks: List<PipTrackItem> = emptyList(),
    val captionFontId: String? = null,
    val applyFontToTitles: Boolean = true,
    val captionStyle: CaptionStyleConfig? = null,
    val showBilingualCaptions: Boolean = true,
)

@Serializable
data class PackedTranscript(
    val markdown: String,
    val tokenCount: Int,
    val lineCount: Int,
    val silenceThresholdMs: Long,
)
