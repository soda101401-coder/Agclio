package com.agclio.core.video

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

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
    @Serializable
    @SerialName("assemble_timeline")
    data class AssembleTimeline(
        val clips: List<TimelineClipSpec>,
        val muteVideoAudio: Boolean = true,
    ) : ClipEditOp
}

@Serializable
data class TimelineClipSpec(
    val assetId: String = PRIMARY_ASSET_ID,
    val srcStartMs: Long = 0,
    val srcEndMs: Long? = null,
    val targetDurationMs: Long? = null,
    val keepAudio: Boolean = false,
    val cropRect: CropRect? = null,
    val cropFitMode: CropFitMode = CropFitMode.FILL,
    val effects: List<VisualEffectSpec> = emptyList(),
    val transitionIn: ClipTransition? = null,
)
