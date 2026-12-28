use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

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

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum AssetKind {
    #[default]
    Video,
    Image,
    Audio,
}

/// Media asset registered in a multi-asset editing project (primary video, B-roll, image, BGM, voiceover).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct MediaAsset {
    pub asset_id: String,
    #[serde(default)]
    pub kind: AssetKind,
    pub probe: MediaProbe,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
}

impl MediaAsset {
    pub fn primary(probe: &MediaProbe) -> Self {
        Self {
            asset_id: PRIMARY_ASSET_ID.to_owned(),
            kind: AssetKind::Video,
            probe: probe.clone(),
            label: (!probe.file_name.is_empty()).then(|| probe.file_name.clone()),
        }
    }
}

/// Per-clip color grading parameters compiled directly to GPU color effects.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
#[serde(rename_all = "camelCase")]
pub struct ColorGrade {
    /// Brightness offset in `-1.0..=1.0` (`0.0` = neutral).
    #[serde(default)]
    pub brightness: f32,
    /// Contrast offset in `-1.0..=1.0` (`0.0` = neutral).
    #[serde(default)]
    pub contrast: f32,
    /// Saturation offset in `-1.0..=1.0` (`0.0` = neutral, `-1.0` = monochrome).
    #[serde(default)]
    pub saturation: f32,
    /// Optional named preset (`warm`, `cool`, `cinematic`, `vivid`, `bw`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub preset: Option<String>,
}

impl ColorGrade {
    pub fn resolved(&self) -> (f32, f32, f32) {
        let (pb, pc, ps) = match self.preset.as_deref().map(str::trim) {
            Some("warm") => (0.04, 0.08, 0.14),
            Some("cool") => (-0.02, 0.06, -0.08),
            Some("cinematic") => (-0.03, 0.18, -0.14),
            Some("vivid") => (0.04, 0.12, 0.28),
            Some("bw") => (0.0, 0.16, -1.0),
            _ => (0.0, 0.0, 0.0),
        };
        (
            (pb + self.brightness).clamp(-1.0, 1.0),
            (pc + self.contrast).clamp(-1.0, 1.0),
            (ps + self.saturation).clamp(-1.0, 1.0),
        )
    }

    pub fn is_identity(&self) -> bool {
        let (b, c, s) = self.resolved();
        b.abs() < 1e-3 && c.abs() < 1e-3 && s.abs() < 1e-3
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum TransitionKind {
    #[default]
    None,
    FadeBlack,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ClipTransition {
    #[serde(default)]
    pub kind: TransitionKind,
    #[serde(default = "default_transition_ms")]
    pub duration_ms: u32,
}

fn default_transition_ms() -> u32 {
    300
}

impl Default for ClipTransition {
    fn default() -> Self {
        Self {
            kind: TransitionKind::None,
            duration_ms: default_transition_ms(),
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum AudioTrackRole {
    #[default]
    Bgm,
    Voiceover,
    Sfx,
    /// Automatically emitted by the planner when B-roll replaces video on Track 0
    /// while preserving the primary speaker's voice without concurrent video decoders.
    DetachedVoice,
}

/// Real-time sidechain auto-ducking configuration for BGM under speech.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct AudioDuckingConfig {
    #[serde(default = "default_true")]
    pub enabled: bool,
    #[serde(default = "default_duck_attack_ms")]
    pub attack_ms: u32,
    #[serde(default = "default_duck_release_ms")]
    pub release_ms: u32,
    #[serde(default = "default_duck_db")]
    pub duck_db: f32,
    #[serde(default = "default_speech_threshold_db")]
    pub speech_threshold_db: f32,
}

fn default_duck_attack_ms() -> u32 {
    20
}
fn default_duck_release_ms() -> u32 {
    250
}
fn default_duck_db() -> f32 {
    -12.0
}
fn default_speech_threshold_db() -> f32 {
    -20.0
}

impl Default for AudioDuckingConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            attack_ms: default_duck_attack_ms(),
            release_ms: default_duck_release_ms(),
            duck_db: default_duck_db(),
            speech_threshold_db: default_speech_threshold_db(),
        }
    }
}

impl AudioDuckingConfig {
    pub fn clamped(self) -> Self {
        Self {
            enabled: self.enabled,
            attack_ms: self.attack_ms.clamp(5, 200),
            release_ms: self.release_ms.clamp(50, 1500),
            duck_db: self.duck_db.clamp(-30.0, 0.0),
            speech_threshold_db: self.speech_threshold_db.clamp(-50.0, -5.0),
        }
    }
}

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

/// Timed visual text/card overlay rendered in the single-pass GPU `OverlayEffect`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct OverlayItem {
    pub overlay_id: String,
    #[serde(default)]
    pub kind: OverlayKind,
    pub text: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subtitle: Option<String>,
    pub out_start_ms: u64,
    pub out_end_ms: u64,
    #[serde(default)]
    pub position: OverlayPosition,
    #[serde(default = "default_overlay_style")]
    pub style_preset: String,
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
    /// Adjust crop/zoom/rotation transform on one segment or all segments.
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

fn default_true() -> bool {
    true
}

/// Full declarative editing intent that deterministically compiles into an `EditPlan`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct EditRequest {
    #[serde(default)]
    pub style: EditStyle,
    #[serde(default)]
    pub aspect_ratio: AspectRatio,
    #[serde(default)]
    pub caption_preset: CaptionPreset,
    #[serde(default = "default_true")]
    pub remove_fillers: bool,
    #[serde(default = "default_true")]
    pub remove_retakes: bool,
    #[serde(default = "default_true")]
    pub remove_pauses: bool,
    #[serde(default = "default_true")]
    pub punch_in: bool,
    /// Explicit token IDs the user or Agent wants deleted.
    #[serde(default)]
    pub cut_token_ids: Vec<usize>,
    /// Explicit token IDs the user or Agent wants restored (overrides auto-cut).
    #[serde(default)]
    pub restore_token_ids: Vec<usize>,
    /// Canonical, disjoint manual source time overrides (half-open milliseconds).
    #[serde(default)]
    pub range_edits: Vec<TimelineRangeEdit>,
    /// Exact text replacements applied to subtitle tokens (e.g. ASR typo fixes).
    #[serde(default)]
    pub replace_terms: BTreeMap<String, String>,
    /// Optional explicit pause threshold override in ms.
    #[serde(default)]
    pub override_pause_ms: Option<u64>,
    /// Optional explicit min cut worth threshold override in ms.
    #[serde(default)]
    pub override_min_cut_ms: Option<u64>,
    /// Optional explicit max caption visual width units per line.
    #[serde(default)]
    pub override_max_caption_chars: Option<usize>,
    /// Ordered multi-clip, B-roll, speed, color, transform, and transition operations.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub clip_ops: Vec<ClipEditOp>,
    /// User-configured independent audio tracks (BGM, voiceover, SFX).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub audio_tracks: Vec<AudioTrackClip>,
    /// Auto-ducking parameters applied to BGM tracks under speech.
    #[serde(default)]
    pub ducking: AudioDuckingConfig,
    /// Timed title cards, callouts, lower thirds, and watermarks.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub overlays: Vec<OverlayItem>,
}

impl Default for EditRequest {
    fn default() -> Self {
        Self {
            style: EditStyle::Natural,
            aspect_ratio: AspectRatio::Portrait9x16,
            caption_preset: CaptionPreset::Clean,
            remove_fillers: true,
            remove_retakes: true,
            remove_pauses: true,
            punch_in: true,
            cut_token_ids: Vec::new(),
            restore_token_ids: Vec::new(),
            range_edits: Vec::new(),
            replace_terms: BTreeMap::new(),
            override_pause_ms: None,
            override_min_cut_ms: None,
            override_max_caption_chars: None,
            clip_ops: Vec::new(),
            audio_tracks: Vec::new(),
            ducking: AudioDuckingConfig::default(),
            overlays: Vec::new(),
        }
    }
}

/// Incremental patch against an existing `EditRequest`.
///
/// Only fields explicitly supplied (`Some(...)` or non-empty delta lists) are modified,
/// so changing a single option such as `captionPreset` or adding one cut token never
/// wipes prior edits made in earlier plan versions.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
#[serde(rename_all = "camelCase")]
pub struct EditPatch {
    #[serde(default)]
    pub style: Option<EditStyle>,
    #[serde(default)]
    pub aspect_ratio: Option<AspectRatio>,
    #[serde(default)]
    pub caption_preset: Option<CaptionPreset>,
    #[serde(default)]
    pub remove_fillers: Option<bool>,
    #[serde(default)]
    pub remove_retakes: Option<bool>,
    #[serde(default)]
    pub remove_pauses: Option<bool>,
    #[serde(default)]
    pub punch_in: Option<bool>,
    /// Full replacement of manual cuts (only applied when `Some`).
    #[serde(default)]
    pub cut_token_ids: Option<Vec<usize>>,
    /// Full replacement of manual restores (only applied when `Some`).
    #[serde(default)]
    pub restore_token_ids: Option<Vec<usize>>,
    /// Incremental token IDs to add to manual cuts (also removes them from restores).
    #[serde(default)]
    pub add_cut_token_ids: Vec<usize>,
    /// Incremental token IDs to add to manual restores (also removes them from cuts).
    #[serde(default)]
    pub add_restore_token_ids: Vec<usize>,
    /// Ordered manual cut/restore operations. Output coordinates are resolved by the versioned service.
    #[serde(default)]
    pub range_edits: Vec<TimelineRangeEdit>,
    #[serde(default)]
    pub clear_range_edits: bool,
    #[serde(default)]
    pub expected_version: Option<u32>,
    /// Full replacement of subtitle term substitutions (only applied when `Some`).
    #[serde(default)]
    pub replace_terms: Option<BTreeMap<String, String>>,
    /// Incremental term substitutions merged on top of existing `replace_terms`.
    #[serde(default)]
    pub merge_replace_terms: BTreeMap<String, String>,
    #[serde(default)]
    pub override_pause_ms: Option<u64>,
    #[serde(default)]
    pub clear_override_pause_ms: bool,
    #[serde(default)]
    pub override_min_cut_ms: Option<u64>,
    #[serde(default)]
    pub clear_override_min_cut_ms: bool,
    #[serde(default)]
    pub override_max_caption_chars: Option<usize>,
    #[serde(default)]
    pub clear_override_max_caption_chars: bool,
    /// Full replacement of `clip_ops` when `Some`.
    #[serde(default)]
    pub clip_ops: Option<Vec<ClipEditOp>>,
    /// Append incremental multi-clip / B-roll / speed / color / transition ops.
    #[serde(default)]
    pub add_clip_ops: Vec<ClipEditOp>,
    #[serde(default)]
    pub clear_clip_ops: bool,
    /// Full replacement of user audio tracks when `Some`.
    #[serde(default)]
    pub audio_tracks: Option<Vec<AudioTrackClip>>,
    /// Upsert (replace by `clipId` or append) audio tracks.
    #[serde(default)]
    pub add_audio_tracks: Vec<AudioTrackClip>,
    #[serde(default)]
    pub remove_audio_track_ids: Vec<String>,
    #[serde(default)]
    pub clear_audio_tracks: bool,
    /// Update auto-ducking parameters.
    #[serde(default)]
    pub ducking: Option<AudioDuckingConfig>,
    /// Full replacement of overlays when `Some`.
    #[serde(default)]
    pub overlays: Option<Vec<OverlayItem>>,
    /// Upsert (replace by `overlayId` or append) overlays.
    #[serde(default)]
    pub add_overlays: Vec<OverlayItem>,
    #[serde(default)]
    pub remove_overlay_ids: Vec<String>,
    #[serde(default)]
    pub clear_overlays: bool,
}

impl EditRequest {
    /// Applies an incremental `EditPatch` in place without losing unspecified fields.
    pub fn apply_patch(&mut self, patch: EditPatch) {
        if let Some(v) = patch.style {
            self.style = v;
        }
        if let Some(v) = patch.aspect_ratio {
            self.aspect_ratio = v;
        }
        if let Some(v) = patch.caption_preset {
            self.caption_preset = v;
        }
        if let Some(v) = patch.remove_fillers {
            self.remove_fillers = v;
        }
        if let Some(v) = patch.remove_retakes {
            self.remove_retakes = v;
        }
        if let Some(v) = patch.remove_pauses {
            self.remove_pauses = v;
        }
        if let Some(v) = patch.punch_in {
            self.punch_in = v;
        }

        if let Some(cuts) = patch.cut_token_ids {
            let deduped: BTreeSet<usize> = cuts.into_iter().collect();
            let mut restores: BTreeSet<usize> = self.restore_token_ids.iter().copied().collect();
            for id in &deduped {
                restores.remove(id);
            }
            self.cut_token_ids = deduped.into_iter().collect();
            self.restore_token_ids = restores.into_iter().collect();
        }
        if let Some(restores) = patch.restore_token_ids {
            let deduped: BTreeSet<usize> = restores.into_iter().collect();
            let mut cuts: BTreeSet<usize> = self.cut_token_ids.iter().copied().collect();
            for id in &deduped {
                cuts.remove(id);
            }
            self.cut_token_ids = cuts.into_iter().collect();
            self.restore_token_ids = deduped.into_iter().collect();
        }

        if !patch.add_cut_token_ids.is_empty() || !patch.add_restore_token_ids.is_empty() {
            let mut cuts: BTreeSet<usize> = self.cut_token_ids.iter().copied().collect();
            let mut restores: BTreeSet<usize> = self.restore_token_ids.iter().copied().collect();
            for id in patch.add_cut_token_ids {
                restores.remove(&id);
                cuts.insert(id);
            }
            for id in patch.add_restore_token_ids {
                cuts.remove(&id);
                restores.insert(id);
            }
            self.cut_token_ids = cuts.into_iter().collect();
            self.restore_token_ids = restores.into_iter().collect();
        }

        if patch.clear_range_edits {
            self.range_edits.clear();
        }
        for edit in patch.range_edits {
            overlay(&mut self.range_edits, edit);
        }

        if let Some(terms) = patch.replace_terms {
            self.replace_terms = terms;
        }
        for (k, v) in patch.merge_replace_terms {
            self.replace_terms.insert(k, v);
        }

        if patch.clear_override_pause_ms {
            self.override_pause_ms = None;
        } else if let Some(v) = patch.override_pause_ms {
            self.override_pause_ms = Some(v);
        }

        if patch.clear_override_min_cut_ms {
            self.override_min_cut_ms = None;
        } else if let Some(v) = patch.override_min_cut_ms {
            self.override_min_cut_ms = Some(v);
        }

        if patch.clear_override_max_caption_chars {
            self.override_max_caption_chars = None;
        } else if let Some(v) = patch.override_max_caption_chars {
            self.override_max_caption_chars = Some(v);
        }

        if patch.clear_clip_ops {
            self.clip_ops.clear();
        }
        if let Some(ops) = patch.clip_ops {
            self.clip_ops = ops;
        }
        self.clip_ops.extend(patch.add_clip_ops);

        if patch.clear_audio_tracks {
            self.audio_tracks.clear();
        }
        if let Some(tracks) = patch.audio_tracks {
            self.audio_tracks = tracks;
        }
        if !patch.remove_audio_track_ids.is_empty() {
            let remove: BTreeSet<&str> = patch
                .remove_audio_track_ids
                .iter()
                .map(String::as_str)
                .collect();
            self.audio_tracks
                .retain(|t| !remove.contains(t.clip_id.as_str()));
        }
        for track in patch.add_audio_tracks {
            if let Some(existing) = self
                .audio_tracks
                .iter_mut()
                .find(|t| t.clip_id == track.clip_id)
            {
                *existing = track;
            } else {
                self.audio_tracks.push(track);
            }
        }

        if let Some(ducking) = patch.ducking {
            self.ducking = ducking.clamped();
        }

        if patch.clear_overlays {
            self.overlays.clear();
        }
        if let Some(overlays) = patch.overlays {
            self.overlays = overlays;
        }
        if !patch.remove_overlay_ids.is_empty() {
            let remove: BTreeSet<&str> = patch
                .remove_overlay_ids
                .iter()
                .map(String::as_str)
                .collect();
            self.overlays
                .retain(|o| !remove.contains(o.overlay_id.as_str()));
        }
        for item in patch.add_overlays {
            if let Some(existing) = self
                .overlays
                .iter_mut()
                .find(|o| o.overlay_id == item.overlay_id)
            {
                *existing = item;
            } else {
                self.overlays.push(item);
            }
        }
    }
}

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
    /// Audio linear gain multiplier (`0.0..=2.0`, default `1.0`).
    #[serde(default = "default_one_f32", skip_serializing_if = "is_default_one_f32")]
    pub volume: f32,
    /// Whether this segment's own audio is muted.
    #[serde(default, skip_serializing_if = "is_false")]
    pub muted: bool,
    /// Additional user rotation in degrees (e.g. 90, 180, 270).
    #[serde(default, skip_serializing_if = "is_zero_i32")]
    pub rotation_degrees: i32,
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
    /// Timed visual overlays (title cards, callouts, lower thirds, watermarks).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub overlays: Vec<OverlayItem>,
    pub captions: Vec<CaptionEvent>,
    pub stats: PlanStats,
}
