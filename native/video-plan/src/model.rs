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

/// Per-clip color grading parameters compiled directly to GPU color effects.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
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
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub lut_path: Option<String>,
    #[serde(default = "default_one_f32")]
    pub lut_intensity: f32,
    #[serde(default)]
    pub temperature: f32,
    #[serde(default)]
    pub highlights: f32,
    #[serde(default)]
    pub shadows: f32,
    #[serde(default)]
    pub sharpen: f32,
    #[serde(default)]
    pub skin_smooth: f32,
    #[serde(default)]
    pub skin_whiten: f32,
    #[serde(default)]
    pub skin_rosy: f32,
}

impl Default for ColorGrade {
    fn default() -> Self {
        Self {
            brightness: 0.0,
            contrast: 0.0,
            saturation: 0.0,
            preset: None,
            lut_path: None,
            lut_intensity: 1.0,
            temperature: 0.0,
            highlights: 0.0,
            shadows: 0.0,
            sharpen: 0.0,
            skin_smooth: 0.0,
            skin_whiten: 0.0,
            skin_rosy: 0.0,
        }
    }
}

impl ColorGrade {
    pub fn resolved(&self) -> (f32, f32, f32) {
        let (pb, pc, ps) = match self.preset.as_deref().map(str::trim) {
            Some("warm") => (0.04, 0.08, 0.14),
            Some("cool") => (-0.02, 0.06, -0.08),
            Some("cinematic") => (-0.03, 0.18, -0.14),
            Some("vivid") => (0.04, 0.12, 0.28),
            Some("bw") => (0.0, 0.16, -1.0),
            Some("film_kodak") => (0.03, 0.14, 0.18),
            Some("fuji_clean") => (0.05, 0.06, 0.08),
            Some("cyber_neon") => (-0.04, 0.24, 0.36),
            Some("matte_fade") => (0.06, -0.12, -0.18),
            Some("golden_hour") => (0.06, 0.10, 0.24),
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
        let has_lut = self.lut_path.as_deref().is_some_and(|p| !p.trim().is_empty()) && self.lut_intensity > 1e-3;
        let has_pro_or_beauty = self.temperature.abs() > 1e-3
            || self.highlights.abs() > 1e-3
            || self.shadows.abs() > 1e-3
            || self.sharpen > 1e-3
            || self.skin_smooth > 1e-3
            || self.skin_whiten > 1e-3
            || self.skin_rosy > 1e-3;
        !has_lut && !has_pro_or_beauty && b.abs() < 1e-3 && c.abs() < 1e-3 && s.abs() < 1e-3
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum TransitionKind {
    #[default]
    None,
    FadeBlack,
    FlashWhite,
    ZoomIn,
    ZoomOut,
    SlideLeft,
    SlideRight,
    SlideUp,
    WipeLeft,
    CircleIris,
    BlurDissolve,
    GlitchCut,
    SpinBlur,
}

/// How a cropped clip fills the target output frame.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum CropFitMode {
    #[default]
    Fill,
    BlurBg,
    PadBlack,
}

fn is_default_crop_fit(mode: &CropFitMode) -> bool {
    *mode == CropFitMode::Fill
}

/// Normalized free-region crop rectangle in top-left image coordinates (`0.0..=1.0`).
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct CropRect {
    #[serde(default)]
    pub left: f32,
    #[serde(default)]
    pub top: f32,
    #[serde(default = "default_one_f32")]
    pub right: f32,
    #[serde(default = "default_one_f32")]
    pub bottom: f32,
}

impl Default for CropRect {
    fn default() -> Self {
        Self {
            left: 0.0,
            top: 0.0,
            right: 1.0,
            bottom: 1.0,
        }
    }
}

impl CropRect {
    /// Clamps coordinates into `0.0..=1.0`, enforces a minimum 5% width/height,
    /// and returns `None` when the rect covers effectively the full frame.
    pub fn normalized(self) -> Option<Self> {
        let left = self.left.clamp(0.0, 0.95);
        let top = self.top.clamp(0.0, 0.95);
        let right = self.right.clamp(left + 0.05, 1.0);
        let bottom = self.bottom.clamp(top + 0.05, 1.0);
        if left <= 1e-3 && top <= 1e-3 && right >= 1.0 - 1e-3 && bottom >= 1.0 - 1e-3 {
            None
        } else {
            Some(Self {
                left,
                top,
                right,
                bottom,
            })
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum EasingKind {
    #[default]
    Linear,
    EaseIn,
    EaseOut,
    EaseInOut,
}

/// Unified transform keyframe driving video clips, PiP streams, and sticker/image overlays.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct TransformKeyframe {
    /// Milliseconds relative to the start of the clip, PiP item, or overlay.
    pub time_ms: u64,
    #[serde(default = "default_one_f32")]
    pub scale: f32,
    /// Normalized horizontal translation in `-1.0..=1.0`.
    #[serde(default)]
    pub translate_x: f32,
    /// Normalized vertical translation in `-1.0..=1.0`.
    #[serde(default)]
    pub translate_y: f32,
    #[serde(default)]
    pub rotation_degrees: f32,
    #[serde(default = "default_one_f32")]
    pub opacity: f32,
    #[serde(default)]
    pub easing: EasingKind,
}

impl TransformKeyframe {
    pub fn clamped(self) -> Self {
        Self {
            time_ms: self.time_ms,
            scale: self.scale.clamp(0.1, 4.0),
            translate_x: self.translate_x.clamp(-1.0, 1.0),
            translate_y: self.translate_y.clamp(-1.0, 1.0),
            rotation_degrees: self.rotation_degrees.clamp(-360.0, 360.0),
            opacity: self.opacity.clamp(0.0, 1.0),
            easing: self.easing,
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum MaskKind {
    #[default]
    None,
    Circle,
    RoundedRect,
    LinearGradient,
    SplitScreen,
}

/// GPU shader mask specification for clips, PiP windows, and sticker/image overlays.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct MaskSpec {
    #[serde(default)]
    pub kind: MaskKind,
    #[serde(default = "default_half_f32")]
    pub center_x: f32,
    #[serde(default = "default_half_f32")]
    pub center_y: f32,
    #[serde(default = "default_mask_size_f32")]
    pub width: f32,
    #[serde(default = "default_mask_size_f32")]
    pub height: f32,
    #[serde(default = "default_corner_radius_f32")]
    pub corner_radius: f32,
    #[serde(default = "default_feather_f32")]
    pub feather: f32,
    #[serde(default)]
    pub angle_degrees: f32,
    #[serde(default = "default_half_f32")]
    pub split_ratio: f32,
    #[serde(default)]
    pub invert: bool,
}

impl Default for MaskSpec {
    fn default() -> Self {
        Self {
            kind: MaskKind::None,
            center_x: 0.5,
            center_y: 0.5,
            width: 0.8,
            height: 0.8,
            corner_radius: 0.12,
            feather: 0.02,
            angle_degrees: 0.0,
            split_ratio: 0.5,
            invert: false,
        }
    }
}

impl MaskSpec {
    pub fn normalized(self) -> Option<Self> {
        if self.kind == MaskKind::None {
            return None;
        }
        Some(Self {
            kind: self.kind,
            center_x: self.center_x.clamp(0.0, 1.0),
            center_y: self.center_y.clamp(0.0, 1.0),
            width: self.width.clamp(0.05, 1.0),
            height: self.height.clamp(0.05, 1.0),
            corner_radius: self.corner_radius.clamp(0.0, 0.5),
            feather: self.feather.clamp(0.0, 0.5),
            angle_degrees: self.angle_degrees.clamp(-360.0, 360.0),
            split_ratio: self.split_ratio.clamp(0.05, 0.95),
            invert: self.invert,
        })
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum VisualEffectKind {
    ZoomPunch,
    Shake,
    Vignette,
    BlurBg,
    Heartbeat,
    MicroShake,
    Glitch,
    Chromatic,
    FilmGrain,
    Bloom,
    Vhs,
    RadialBlur,
    FlashBlack,
    Pixelate,
    NeonEdge,
    RetroWarm,
}

/// Short-form visual effect applied to a clip on GPU.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct VisualEffectSpec {
    pub kind: VisualEffectKind,
    #[serde(default = "default_half_f32")]
    pub intensity: f32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub duration_ms: Option<u32>,
}

impl VisualEffectSpec {
    pub fn clamped(self) -> Self {
        Self {
            kind: self.kind,
            intensity: self.intensity.clamp(0.0, 1.0),
            duration_ms: self.duration_ms.map(|d| d.clamp(80, 5_000)),
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum OverlayEntranceAnim {
    #[default]
    None,
    Pop,
    SlideUp,
    Fade,
}

fn is_default_entrance_anim(anim: &OverlayEntranceAnim) -> bool {
    *anim == OverlayEntranceAnim::None
}

/// Curated short-form style preset providing aesthetic guardrails for autonomous editing.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum ShortFormPreset {
    #[default]
    None,
    FeedAd,
    TalkingHead,
    CommentaryMontage,
}

fn is_default_short_form_preset(preset: &ShortFormPreset) -> bool {
    *preset == ShortFormPreset::None
}

/// Picture-in-Picture video or image stream composited over Track 0.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct PipTrackItem {
    pub pip_id: String,
    pub asset_id: String,
    #[serde(default)]
    pub src_start_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub src_end_ms: Option<u64>,
    #[serde(default)]
    pub out_start_ms: u64,
    #[serde(default)]
    pub out_end_ms: u64,
    #[serde(default = "default_pip_x")]
    pub x: f32,
    #[serde(default = "default_pip_y")]
    pub y: f32,
    #[serde(default = "default_pip_scale")]
    pub scale: f32,
    #[serde(default, skip_serializing_if = "is_zero_f32")]
    pub rotation_degrees: f32,
    #[serde(default = "default_one_f32", skip_serializing_if = "is_default_one_f32")]
    pub opacity: f32,
    #[serde(default)]
    pub volume: f32,
    #[serde(default = "default_true")]
    pub muted: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub crop_rect: Option<CropRect>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mask: Option<MaskSpec>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub keyframes: Vec<TransformKeyframe>,
    /// Optional word/phrase anchor overriding `out_start_ms`/`out_end_ms` when speech changes.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub word_anchor: Option<WordAnchor>,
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
    /// Enable on-device GTCRN AI speech denoising on primary / detached talking-head voice.
    #[serde(default)]
    pub voice_denoise: bool,
    /// Dry/wet blend strength for GTCRN speech denoising (`0.0..=1.0`, default `0.85`).
    #[serde(default = "default_voice_denoise_strength")]
    pub voice_denoise_strength: f32,
    /// Timed title cards, callouts, lower thirds, watermarks, stickers, and image overlays.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub overlays: Vec<OverlayItem>,
    /// Curated short-form preset guiding aesthetic defaults.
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
    /// Optional per-cue secondary/translated subtitle lines keyed by 1-based caption index.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub caption_translations: BTreeMap<usize, String>,
    /// Whether secondary/translated bilingual subtitle lines are rendered when present.
    #[serde(default = "default_true")]
    pub show_bilingual_captions: bool,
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
            voice_denoise: false,
            voice_denoise_strength: default_voice_denoise_strength(),
            overlays: Vec::new(),
            short_form_preset: ShortFormPreset::None,
            pip_tracks: Vec::new(),
            caption_font_id: None,
            apply_font_to_titles: true,
            caption_style: None,
            caption_translations: BTreeMap::new(),
            show_bilingual_captions: true,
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
    /// Enable or disable on-device GTCRN AI speech denoising.
    #[serde(default)]
    pub voice_denoise: Option<bool>,
    /// Update GTCRN speech denoising strength (`0.0..=1.0`).
    #[serde(default)]
    pub voice_denoise_strength: Option<f32>,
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
    /// Optional curated short-form preset (`feed_ad`, `talking_head`, `commentary_montage`, `none`).
    #[serde(default)]
    pub short_form_preset: Option<ShortFormPreset>,
    /// Full replacement of PiP tracks when `Some`.
    #[serde(default)]
    pub pip_tracks: Option<Vec<PipTrackItem>>,
    /// Upsert (replace by `pipId` or append) PiP tracks.
    #[serde(default)]
    pub add_pip_tracks: Vec<PipTrackItem>,
    #[serde(default)]
    pub remove_pip_track_ids: Vec<String>,
    #[serde(default)]
    pub clear_pip_tracks: bool,
    #[serde(default)]
    pub caption_font_id: Option<String>,
    #[serde(default)]
    pub clear_caption_font_id: bool,
    #[serde(default)]
    pub apply_font_to_titles: Option<bool>,
    #[serde(default)]
    pub caption_style: Option<CaptionStyleConfig>,
    #[serde(default)]
    pub clear_caption_style: bool,
    #[serde(default)]
    pub layout_preset: Option<LayoutPreset>,
    /// Full replacement of per-cue secondary/translated subtitle lines (1-based cue index -> text).
    #[serde(default)]
    pub caption_translations: Option<BTreeMap<usize, String>>,
    /// Incremental upsert of per-cue secondary/translated subtitle lines (blank value removes entry).
    #[serde(default)]
    pub merge_caption_translations: BTreeMap<usize, String>,
    #[serde(default)]
    pub clear_caption_translations: bool,
    #[serde(default)]
    pub show_bilingual_captions: Option<bool>,
}

impl EditRequest {
    /// Applies an incremental `EditPatch` in place without losing unspecified fields.
    pub fn apply_patch(&mut self, patch: EditPatch) {
        if let Some(preset) = patch.short_form_preset {
            self.short_form_preset = preset;
            match preset {
                ShortFormPreset::FeedAd => {
                    if patch.style.is_none() {
                        self.style = EditStyle::Tight;
                    }
                    if patch.aspect_ratio.is_none() {
                        self.aspect_ratio = AspectRatio::Portrait9x16;
                    }
                    if patch.caption_preset.is_none() {
                        self.caption_preset = CaptionPreset::BoldCard;
                    }
                    if patch.punch_in.is_none() {
                        self.punch_in = true;
                    }
                    if patch.ducking.is_none() {
                        self.ducking = AudioDuckingConfig {
                            enabled: true,
                            attack_ms: 15,
                            release_ms: 180,
                            duck_db: -14.0,
                            speech_threshold_db: -22.0,
                        };
                    }
                }
                ShortFormPreset::TalkingHead => {
                    if patch.style.is_none() {
                        self.style = EditStyle::Natural;
                    }
                    if patch.aspect_ratio.is_none() {
                        self.aspect_ratio = AspectRatio::Portrait9x16;
                    }
                    if patch.caption_preset.is_none() {
                        self.caption_preset = CaptionPreset::Clean;
                    }
                    if patch.punch_in.is_none() {
                        self.punch_in = true;
                    }
                }
                ShortFormPreset::CommentaryMontage => {
                    if patch.style.is_none() {
                        self.style = EditStyle::Tight;
                    }
                    if patch.aspect_ratio.is_none() {
                        self.aspect_ratio = AspectRatio::Portrait9x16;
                    }
                    if patch.caption_preset.is_none() {
                        self.caption_preset = CaptionPreset::BoldCard;
                    }
                    if patch.punch_in.is_none() {
                        self.punch_in = false;
                    }
                }
                ShortFormPreset::None => {}
            }
        }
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
        if let Some(v) = patch.voice_denoise {
            self.voice_denoise = v;
        }
        if let Some(s) = patch.voice_denoise_strength {
            if s.is_finite() {
                self.voice_denoise_strength = s.clamp(0.0, 1.0);
            }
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

        if patch.clear_pip_tracks {
            self.pip_tracks.clear();
        }
        if let Some(pips) = patch.pip_tracks {
            self.pip_tracks = pips;
        }
        if !patch.remove_pip_track_ids.is_empty() {
            let remove: BTreeSet<&str> = patch
                .remove_pip_track_ids
                .iter()
                .map(String::as_str)
                .collect();
            self.pip_tracks
                .retain(|p| !remove.contains(p.pip_id.as_str()));
        }
        for pip in patch.add_pip_tracks {
            if let Some(existing) = self
                .pip_tracks
                .iter_mut()
                .find(|p| p.pip_id == pip.pip_id)
            {
                *existing = pip;
            } else {
                self.pip_tracks.push(pip);
            }
        }
        if patch.clear_caption_font_id {
            self.caption_font_id = None;
        }
        if let Some(font_id) = patch.caption_font_id {
            let trimmed = font_id.trim();
            self.caption_font_id = if trimmed.is_empty() {
                None
            } else {
                Some(trimmed.to_owned())
            };
        }
        if let Some(apply_titles) = patch.apply_font_to_titles {
            self.apply_font_to_titles = apply_titles;
        }
        if patch.clear_caption_style {
            self.caption_style = None;
        }
        if let Some(style) = patch.caption_style {
            self.caption_style = Some(style.clamped());
        }
        if let Some(preset) = patch.layout_preset {
            let layout = CaptionLayout::initial(preset);
            self.aspect_ratio = layout.aspect();
            self.caption_style.get_or_insert_with(Default::default).layout = Some(layout);
        }
        if patch.clear_caption_translations {
            self.caption_translations.clear();
        }
        if let Some(map) = patch.caption_translations {
            self.caption_translations = map
                .into_iter()
                .filter_map(|(k, v)| {
                    let trimmed = v.trim();
                    if k > 0 && !trimmed.is_empty() {
                        Some((k, trimmed.to_owned()))
                    } else {
                        None
                    }
                })
                .collect();
        }
        for (k, v) in patch.merge_caption_translations {
            if k == 0 {
                continue;
            }
            let trimmed = v.trim();
            if trimmed.is_empty() {
                self.caption_translations.remove(&k);
            } else {
                self.caption_translations.insert(k, trimmed.to_owned());
            }
        }
        if let Some(show_bilingual) = patch.show_bilingual_captions {
            self.show_bilingual_captions = show_bilingual;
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
    /// Active curated short-form preset.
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
