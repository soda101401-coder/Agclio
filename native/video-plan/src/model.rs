use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

use crate::anchors::WordAnchor;
use crate::timeline_ranges::{overlay, TimelineRangeEdit};

/// Canonical asset identifier for the primary source video of an edit session.
pub const PRIMARY_ASSET_ID: &str = "primary";

/// Source media metadata probed by the native media layer (Android Media3 / SAF).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct MediaProbe {
    pub duration_ms: u64,
    pub width: u32,
    pub height: u32,
    #[serde(default = "default_fps")]
    pub fps: f32,
    #[serde(default)]
    pub has_audio: bool,
    #[serde(default)]
    pub is_hdr: bool,
    #[serde(default)]
    pub rotation_degrees: u16,
    #[serde(default)]
    pub file_name: String,
    #[serde(default)]
    pub content_uri: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub file_size_bytes: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub content_hash: Option<String>,
}

fn default_fps() -> f32 {
    30.0
}

fn default_one_f32() -> f32 {
    1.0
}

fn default_primary_asset_id() -> String {
    PRIMARY_ASSET_ID.to_owned()
}

fn is_default_primary(id: &str) -> bool {
    id.is_empty() || id == PRIMARY_ASSET_ID
}

fn is_default_one_f32(v: &f32) -> bool {
    (*v - 1.0).abs() < 1e-4
}

fn is_false(v: &bool) -> bool {
    !*v
}

fn is_zero_i32(v: &i32) -> bool {
    *v == 0
}

fn is_zero_f32(v: &f32) -> bool {
    v.abs() < 1e-4
}

fn default_half_f32() -> f32 {
    0.5
}

fn default_mask_size_f32() -> f32 {
    0.8
}

fn default_corner_radius_f32() -> f32 {
    0.12
}

fn default_feather_f32() -> f32 {
    0.02
}

fn default_pip_x() -> f32 {
    0.72
}

fn default_pip_y() -> f32 {
    0.24
}

fn default_pip_scale() -> f32 {
    0.32
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum AssetKind {
    #[default]
    Video,
    Image,
    Audio,
}

/// Media asset registered in a multi-asset editing project (primary video, B-roll, image, BGM, voiceover).
/// Compact on-device audio analysis profile (tempo, beat/energy peaks, speech spans)
/// attached to audio/BGM/voiceover assets so agents can align cuts to audio rhythm.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
#[serde(rename_all = "camelCase")]
pub struct AudioProfile {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub bpm: Option<f32>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub beat_times_ms: Vec<u64>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub peak_times_ms: Vec<u64>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub speech_segments: Vec<(u64, u64)>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub peak_dbfs: Option<f32>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct MediaAsset {
    pub asset_id: String,
    #[serde(default)]
    pub kind: AssetKind,
    pub probe: MediaProbe,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub audio_profile: Option<AudioProfile>,
}

impl MediaAsset {
    pub fn primary(probe: &MediaProbe) -> Self {
        Self {
            asset_id: PRIMARY_ASSET_ID.to_owned(),
            kind: AssetKind::Video,
            probe: probe.clone(),
            label: (!probe.file_name.is_empty()).then(|| probe.file_name.clone()),
            audio_profile: None,
        }
    }
}

mod visuals;
pub use visuals::*;

/// An independent audio clip (BGM, voiceover, SFX, or detached primary voice over B-roll).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct AudioTrackClip {
    pub clip_id: String,
    pub asset_id: String,
    #[serde(default)]
    pub role: AudioTrackRole,
    #[serde(default)]
    pub src_start_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub src_end_ms: Option<u64>,
    #[serde(default)]
    pub out_start_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub out_end_ms: Option<u64>,
    #[serde(default = "default_one_f32")]
    pub volume: f32,
    #[serde(default)]
    pub looping: bool,
    #[serde(default = "default_audio_fade_in_ms")]
    pub fade_in_ms: u32,
    #[serde(default = "default_audio_fade_out_ms")]
    pub fade_out_ms: u32,
    #[serde(default = "default_true")]
    pub duck_under_speech: bool,
    /// Source clock of detached speech, including the rate at the clipping boundary.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub speed_changes: Vec<crate::speed::SpeedChange>,
    /// Optional word/phrase anchor for SFX or voice-synced audio cues.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub word_anchor: Option<WordAnchor>,
}

fn default_audio_fade_in_ms() -> u32 {
    300
}
fn default_audio_fade_out_ms() -> u32 {
    500
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum OverlayKind {
    #[default]
    Title,
    Callout,
    LowerThird,
    Watermark,
    Sticker,
    Image,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum OverlayPosition {
    #[default]
    Top,
    Center,
    Bottom,
    TopLeft,
    TopRight,
    BottomLeft,
    BottomRight,
}

/// Timed visual text/card/sticker/image overlay rendered in the single-pass GPU `OverlayEffect`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct OverlayItem {
    pub overlay_id: String,
    #[serde(default)]
    pub kind: OverlayKind,
    #[serde(default)]
    pub text: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subtitle: Option<String>,
    #[serde(default)]
    pub out_start_ms: u64,
    #[serde(default)]
    pub out_end_ms: u64,
    #[serde(default)]
    pub position: OverlayPosition,
    #[serde(default = "default_overlay_style")]
    pub style_preset: String,
    /// Optional registered image/sticker asset ID for `sticker` or `image` overlays.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub asset_id: Option<String>,
    /// Optional normalized horizontal center (`0.0..=1.0`) overriding `position`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub x: Option<f32>,
    /// Optional normalized vertical center (`0.0..=1.0`) overriding `position`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub y: Option<f32>,
    #[serde(default = "default_one_f32", skip_serializing_if = "is_default_one_f32")]
    pub scale: f32,
    #[serde(default, skip_serializing_if = "is_zero_f32")]
    pub rotation_degrees: f32,
    #[serde(default = "default_one_f32", skip_serializing_if = "is_default_one_f32")]
    pub opacity: f32,
    #[serde(default, skip_serializing_if = "is_default_entrance_anim")]
    pub entrance_anim: OverlayEntranceAnim,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mask: Option<MaskSpec>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub keyframes: Vec<TransformKeyframe>,
    /// Optional word/phrase anchor overriding `out_start_ms`/`out_end_ms` when speech changes.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub word_anchor: Option<WordAnchor>,
}

fn default_overlay_style() -> String {
    "clean".to_owned()
}

/// Declarative multi-clip / B-roll / per-clip timeline operation compiled deterministically.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "op", rename_all = "snake_case")]
pub enum ClipEditOp {
    /// Append another registered video or image asset onto the main timeline.
    AppendClip {
        #[serde(rename = "assetId")]
        asset_id: String,
        #[serde(default, rename = "srcStartMs")]
        src_start_ms: u64,
        #[serde(default, rename = "srcEndMs")]
        src_end_ms: Option<u64>,
        #[serde(default = "default_one_f32")]
        speed: f32,
        #[serde(default = "default_one_f32")]
        volume: f32,
        #[serde(default)]
        muted: bool,
        #[serde(default, rename = "colorGrade")]
        color_grade: Option<ColorGrade>,
        #[serde(default, rename = "transitionIn")]
        transition_in: Option<ClipTransition>,
        #[serde(default, rename = "transitionOut")]
        transition_out: Option<ClipTransition>,
    },
    /// Insert full-screen B-roll over `[outStartMs, outEndMs)` while optionally keeping the
    /// primary speaker's voice uninterrupted on an independent audio sequence.
    InsertBroll {
        #[serde(rename = "assetId")]
        asset_id: String,
        #[serde(rename = "outStartMs")]
        out_start_ms: u64,
        #[serde(rename = "outEndMs")]
        out_end_ms: u64,
        #[serde(default, rename = "srcStartMs")]
        src_start_ms: u64,
        #[serde(default, rename = "srcEndMs")]
        src_end_ms: Option<u64>,
        #[serde(default = "default_true", rename = "keepPrimaryAudio")]
        keep_primary_audio: bool,
        #[serde(default, rename = "transitionIn")]
        transition_in: Option<ClipTransition>,
        #[serde(default, rename = "transitionOut")]
        transition_out: Option<ClipTransition>,
    },
    /// Change playback speed (`0.25x..4.0x`) for one segment or all segments (`segmentIndex = null`).
    SetClipSpeed {
        #[serde(default, rename = "segmentIndex")]
        segment_index: Option<usize>,
        speed: f32,
    },
    SetSpeedRange(crate::speed::SpeedRange),
    SetSpeedCurve(crate::speed::SpeedCurve),
    /// Adjust volume (`0.0..2.0`) and/or mute flag for one segment or all segments.
    SetClipAudio {
        #[serde(default, rename = "segmentIndex")]
        segment_index: Option<usize>,
        #[serde(default)]
        volume: Option<f32>,
        #[serde(default)]
        muted: Option<bool>,
    },
    /// Apply color grading to one segment or all segments.
    SetClipColor {
        #[serde(default, rename = "segmentIndex")]
        segment_index: Option<usize>,
        #[serde(default, rename = "colorGrade")]
        color_grade: Option<ColorGrade>,
    },
    /// Adjust crop/zoom/rotation/mirror transform on one segment or all segments.
    SetClipTransform {
        #[serde(default, rename = "segmentIndex")]
        segment_index: Option<usize>,
        #[serde(default)]
        scale: Option<f32>,
        #[serde(default, rename = "focusX")]
        focus_x: Option<f32>,
        #[serde(default, rename = "focusY")]
        focus_y: Option<f32>,
        #[serde(default, rename = "rotationDegrees")]
        rotation_degrees: Option<i32>,
        #[serde(default, rename = "flipHorizontal")]
        flip_horizontal: Option<bool>,
        #[serde(default, rename = "flipVertical")]
        flip_vertical: Option<bool>,
    },
    /// Apply dip-to-black transitions on one segment or all segments.
    SetClipTransition {
        #[serde(default, rename = "segmentIndex")]
        segment_index: Option<usize>,
        #[serde(default, rename = "transitionIn")]
        transition_in: Option<ClipTransition>,
        #[serde(default, rename = "transitionOut")]
        transition_out: Option<ClipTransition>,
    },
    /// Split a segment at `offsetMs` (output milliseconds from the start of that segment).
    SplitSegment {
        #[serde(rename = "segmentIndex")]
        segment_index: usize,
        #[serde(rename = "offsetMs")]
        offset_ms: u64,
    },
    /// Delete a segment by its current index.
    DeleteSegment {
        #[serde(rename = "segmentIndex")]
        segment_index: usize,
    },
    /// Reorder segments according to the given index permutation.
    ReorderSegments { order: Vec<usize> },
    /// Apply normalized free-region crop (`[left, top, right, bottom]` in `0..1`) and fit mode.
    SetClipCrop {
        #[serde(default, rename = "segmentIndex")]
        segment_index: Option<usize>,
        #[serde(default, rename = "cropRect")]
        crop_rect: Option<CropRect>,
        #[serde(default, rename = "cropFitMode")]
        crop_fit_mode: Option<CropFitMode>,
    },
    /// Apply or clear a GPU mask on one segment or all segments.
    SetClipMask {
        #[serde(default, rename = "segmentIndex")]
        segment_index: Option<usize>,
        #[serde(default)]
        mask: Option<MaskSpec>,
    },
    /// Set short-form visual effects (`zoom_punch`, `shake`, `vignette`, `blur_bg`) on one or all segments.
    SetClipEffects {
        #[serde(default, rename = "segmentIndex")]
        segment_index: Option<usize>,
        #[serde(default)]
        effects: Vec<VisualEffectSpec>,
    },
    /// Set transform keyframes on one segment or all segments.
    SetClipKeyframes {
        #[serde(default, rename = "segmentIndex")]
        segment_index: Option<usize>,
        #[serde(default)]
        keyframes: Vec<TransformKeyframe>,
    },
    /// Rebuild Track 0 sequentially from explicit audio-driven clips (primary or B-roll assets)
    /// so visual cuts follow a voiceover or script timeline without being capped by primary video length.
    AssembleTimeline {
        clips: Vec<TimelineClipSpec>,
        #[serde(default = "default_true", rename = "muteVideoAudio")]
        mute_video_audio: bool,
    },
}

/// One clip entry used by `ClipEditOp::AssembleTimeline` for audio-driven visual assembly.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct TimelineClipSpec {
    #[serde(default = "default_primary_asset_id")]
    pub asset_id: String,
    #[serde(default)]
    pub src_start_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub src_end_ms: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub target_duration_ms: Option<u64>,
    #[serde(default)]
    pub keep_audio: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub crop_rect: Option<CropRect>,
    #[serde(default)]
    pub crop_fit_mode: CropFitMode,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub effects: Vec<VisualEffectSpec>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transition_in: Option<ClipTransition>,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum TokenKind {
    #[default]
    Word,
    Filler,
    Retake,
    Silence,
}

/// Single word/character token with source-timeline timestamps (milliseconds).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Token {
    pub id: usize,
    pub text: String,
    pub start_ms: u64,
    pub end_ms: u64,
    #[serde(default)]
    pub kind: TokenKind,
    #[serde(default)]
    pub deleted: bool,
    #[serde(default)]
    pub confidence: Option<f32>,
    #[serde(default)]
    pub reason: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub timing_accuracy: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
#[serde(rename_all = "camelCase")]
pub struct Transcript {
    #[serde(default = "default_language")]
    pub language: String,
    #[serde(default)]
    pub tokens: Vec<Token>,
}

fn default_language() -> String {
    "zh".to_owned()
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum EditStyle {
    /// Tight talking-head rhythm (>300ms pauses compressed, 1.15x punch-in).
    Tight,
    /// Balanced natural rhythm (>500ms pauses compressed, 1.10x punch-in).
    #[default]
    Natural,
    /// Relaxed podcast/long-form rhythm (>800ms pauses compressed, no punch-in).
    Podcast,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum AspectRatio {
    #[default]
    #[serde(rename = "9:16")]
    Portrait9x16,
    #[serde(rename = "16:9")]
    Landscape16x9,
    #[serde(rename = "1:1")]
    Square1x1,
    #[serde(rename = "original")]
    Original,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum CaptionPreset {
    #[default]
    Clean,
    BoldCard,
    Minimal,
    Off,
}

mod typography;
pub use typography::*;

/// Normalized platform safe-zone margins (`0.0..1.0` fraction of frame width/height).
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SafeZone {
    pub top: f32,
    pub bottom: f32,
    pub left: f32,
    pub right: f32,
}

impl SafeZone {
    pub fn for_aspect(aspect: AspectRatio) -> Self {
        match aspect {
            // 2026 short-form union (Douyin / TikTok / Reels / Shorts) clearing bottom
            // description/progress overlays (~34%) and left/right action rails.
            AspectRatio::Portrait9x16 => Self {
                top: 0.15,
                bottom: 0.34,
                left: 0.11,
                right: 0.18,
            },
            AspectRatio::Landscape16x9 | AspectRatio::Square1x1 | AspectRatio::Original => Self {
                top: 0.06,
                bottom: 0.08,
                left: 0.05,
                right: 0.05,
            },
        }
    }
}

fn default_voice_denoise_strength() -> f32 {
    0.85
}

fn default_true() -> bool {
    true
}

mod edits;
pub use edits::*;

/// A single continuous slice of source media retained in the output timeline.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct KeptSegment {
    pub index: usize,
    /// Asset identifier (`"primary"` for the main source video, or another registered asset ID).
    #[serde(
        default = "default_primary_asset_id",
        skip_serializing_if = "is_default_primary"
    )]
    pub asset_id: String,
    pub src_start_ms: u64,
    pub src_end_ms: u64,
    pub out_start_ms: u64,
    pub out_end_ms: u64,
    /// Visual scale factor (e.g. `1.0` or `1.10` punch-in on cooldown-gated jump cuts).
    pub scale: f32,
    /// Normalized horizontal crop anchor (`0.5` = center).
    pub focus_x: f32,
    /// Normalized vertical crop anchor (`0.38` = natural talking-head eye line).
    pub focus_y: f32,
    /// Clamped audio micro-fade (ms) at cut boundaries to prevent clicks/pops.
    pub audio_fade_ms: u32,
    /// Playback speed multiplier (`0.25..=4.0`, default `1.0`).
    #[serde(default = "default_one_f32", skip_serializing_if = "is_default_one_f32")]
    pub speed: f32,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub speed_changes: Vec<crate::speed::SpeedChange>,
    /// Audio linear gain multiplier (`0.0..=2.0`, default `1.0`).
    #[serde(default = "default_one_f32", skip_serializing_if = "is_default_one_f32")]
    pub volume: f32,
    /// Whether this segment's own audio is muted.
    #[serde(default, skip_serializing_if = "is_false")]
    pub muted: bool,
    /// Additional user rotation in degrees (e.g. 90, 180, 270).
    #[serde(default, skip_serializing_if = "is_zero_i32")]
    pub rotation_degrees: i32,
    /// Horizontal mirror flip (`scaleX = -1`).
    #[serde(default, skip_serializing_if = "is_false")]
    pub flip_horizontal: bool,
    /// Vertical mirror flip (`scaleY = -1`).
    #[serde(default, skip_serializing_if = "is_false")]
    pub flip_vertical: bool,
    /// Optional per-clip color grade.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub color_grade: Option<ColorGrade>,
    /// Optional entrance transition (e.g. dip-to-black).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transition_in: Option<ClipTransition>,
    /// Optional exit transition (e.g. dip-to-black).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transition_out: Option<ClipTransition>,
    /// True when this segment is a video-only B-roll cutaway whose underlying voice audio
    /// was moved onto an independent `DetachedVoice` audio sequence.
    #[serde(default, skip_serializing_if = "is_false")]
    pub audio_detached: bool,
    /// Optional normalized free-region crop rectangle (`0.0..=1.0`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub crop_rect: Option<CropRect>,
    /// How the cropped clip fits into the output frame (`fill`, `blur_bg`, `pad_black`).
    #[serde(default, skip_serializing_if = "is_default_crop_fit")]
    pub crop_fit_mode: CropFitMode,
    /// Optional GPU shader mask (`circle`, `rounded_rect`, `linear_gradient`, `split_screen`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mask: Option<MaskSpec>,
    /// Optional short-form GPU visual effects (`zoom_punch`, `shake`, `vignette`, `blur_bg`).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub effects: Vec<VisualEffectSpec>,
    /// Optional transform keyframes relative to segment start.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub keyframes: Vec<TransformKeyframe>,
}

impl KeptSegment {
    pub fn is_primary_asset(&self) -> bool {
        self.asset_id.is_empty() || self.asset_id == PRIMARY_ASSET_ID
    }
}

/// Output-timeline timing for an individual word/token inside a `CaptionEvent`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct CaptionWordTiming {
    pub token_id: usize,
    pub text: String,
    pub out_start_ms: u64,
    pub out_end_ms: u64,
}

/// A caption cue retimed to the output timeline.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct CaptionEvent {
    pub index: usize,
    pub out_start_ms: u64,
    pub out_end_ms: u64,
    pub text: String,
    pub lines: Vec<String>,
    pub token_ids: Vec<usize>,
    #[serde(default)]
    pub words: Vec<CaptionWordTiming>,
    /// Optional secondary/translated line for bilingual subtitles.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub secondary_text: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
#[serde(rename_all = "camelCase")]
pub struct PlanStats {
    pub source_duration_ms: u64,
    pub output_duration_ms: u64,
    pub saved_ms: u64,
    pub saved_ratio: f32,
    pub segment_count: usize,
    pub filler_cuts: usize,
    pub retake_cuts: usize,
    pub pause_cuts: usize,
    pub manual_cuts: usize,
    #[serde(default)]
    pub manual_range_cuts: usize,
    pub merged_islands: usize,
    #[serde(default)]
    pub asset_count: usize,
    #[serde(default)]
    pub audio_track_count: usize,
    #[serde(default)]
    pub overlay_count: usize,
    #[serde(default)]
    pub pip_track_count: usize,
    /// Non-blocking quality advisories (e.g. >45% cut ratio or unusually dense pacing).
    #[serde(default)]
    pub warnings: Vec<String>,
}

/// Immutable, versioned editing plan compiled from `(MediaProbe, Assets, Transcript, EditRequest)`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct EditPlan {
    pub plan_id: String,
    pub version: u32,
    pub style: EditStyle,
    pub aspect_ratio: AspectRatio,
    pub caption_preset: CaptionPreset,
    pub safe_zone: SafeZone,
    pub target_lufs: f32,
    pub probe: MediaProbe,
    /// All media assets referenced by this plan (always starts with `"primary"`).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub assets: Vec<MediaAsset>,
    pub tokens: Vec<Token>,
    pub kept_segments: Vec<KeptSegment>,
    /// Independent audio clips (BGM, voiceover, SFX, and detached primary voice over B-roll).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub audio_tracks: Vec<AudioTrackClip>,
    /// Sidechain ducking parameters applied to BGM under speech.
    #[serde(default)]
    pub ducking: AudioDuckingConfig,
    /// On-device GTCRN AI speech denoising flag for primary / detached voice.
    #[serde(default)]
    pub voice_denoise: bool,
    /// Dry/wet blend strength for GTCRN speech denoising (`0.0..=1.0`, default `0.85`).
    #[serde(default = "default_voice_denoise_strength")]
    pub voice_denoise_strength: f32,
    /// Timed visual overlays (title cards, callouts, lower thirds, watermarks, stickers, images).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub overlays: Vec<OverlayItem>,
    /// Global video layout applied before rendering text overlays.
    #[serde(default)]
    pub canvas_layout: crate::framing::CanvasLayout,
    #[serde(default)]
    pub reference_audio: bool,
    #[serde(default, skip_serializing_if = "is_default_short_form_preset")]
    pub short_form_preset: ShortFormPreset,
    /// Picture-in-Picture overlay tracks composited over Track 0.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub pip_tracks: Vec<PipTrackItem>,
    /// Optional user-imported local font ID applied to captions (and titles when enabled).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub caption_font_id: Option<String>,
    /// Whether `caption_font_id` also applies to timed title/callout overlays.
    #[serde(default = "default_true")]
    pub apply_font_to_titles: bool,
    /// Optional fine-grained subtitle style (stroke, soft fade, and backdrop strip).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub caption_style: Option<CaptionStyleConfig>,
    /// Whether bilingual secondary subtitle lines are enabled for display and SRT export.
    #[serde(default = "default_true")]
    pub show_bilingual_captions: bool,
    pub captions: Vec<CaptionEvent>,
    pub stats: PlanStats,
}
