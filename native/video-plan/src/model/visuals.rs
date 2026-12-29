use super::*;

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
        let has_lut = self
            .lut_path
            .as_deref()
            .is_some_and(|p| !p.trim().is_empty())
            && self.lut_intensity > 1e-3;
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

pub(super) fn is_default_crop_fit(mode: &CropFitMode) -> bool {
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

pub(super) fn is_default_entrance_anim(anim: &OverlayEntranceAnim) -> bool {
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

pub(super) fn is_default_short_form_preset(preset: &ShortFormPreset) -> bool {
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
    #[serde(
        default = "default_one_f32",
        skip_serializing_if = "is_default_one_f32"
    )]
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
    Dubbing,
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
