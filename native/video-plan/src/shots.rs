//! Coarse-to-fine Shot-Card index, human-reviewable Shot-Sheet checkpoint,
//! and deadband-smoothed auto-reframe trajectory computation.
//!
//! Designed around three production lessons from short-form editing workflows:
//! 1. Index footage into lightweight `ShotCard` summaries first so agents only
//!    decode full frames for shortlisted candidate shots.
//! 2. Separate script-to-shot matching (`ShotSheet`) from final timeline compilation
//!    so users can review, approve, or swap individual shots before export.
//! 3. Smooth 16:9 -> 9:16 subject/face trajectories with a deadband + EMA filter
//!    to eliminate micro-jitter before emitting `CropRect` + `TransformKeyframe`s.

use serde::{Deserialize, Serialize};

use crate::anchors::WordAnchor;
use std::collections::BTreeMap;

use crate::model::{
    AspectRatio, AudioTrackClip, AudioTrackRole, ClipEditOp, ClipTransition, CropFitMode,
    CropRect, EasingKind, EditPatch, ShortFormPreset, TimelineClipSpec, TokenKind, Transcript,
    TransformKeyframe, TransitionKind, VisualEffectKind, VisualEffectSpec, PRIMARY_ASSET_ID,
};

fn default_one_f32() -> f32 {
    1.0
}

fn default_primary_asset() -> String {
    PRIMARY_ASSET_ID.to_owned()
}

/// Normalized bounding box (`0.0..=1.0`, top-left origin) for a detected face or salient subject.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SubjectBox {
    pub left: f32,
    pub top: f32,
    pub right: f32,
    pub bottom: f32,
    #[serde(default = "default_one_f32")]
    pub confidence: f32,
}

impl SubjectBox {
    pub fn center_x(&self) -> f32 {
        ((self.left + self.right) * 0.5).clamp(0.0, 1.0)
    }

    pub fn center_y(&self) -> f32 {
        ((self.top + self.bottom) * 0.5).clamp(0.0, 1.0)
    }
}

/// User-selectable adaptive sampling tier for local footage scanning.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum ShotSamplingMode {
    /// Lower frame density for long footage pools or minimal Token budgets.
    Eco,
    /// Dynamic duration-scaled scanning with cut detection and long-take splitting.
    #[default]
    Auto,
    /// High-density 0.5s scanning for fast-cut ads and fine motion choreography.
    Fine,
}

/// Computes the deterministic local frame scan interval (ms) for a clip of `duration_ms`.
pub fn compute_scan_interval_ms(duration_ms: u64, mode: ShotSamplingMode) -> u64 {
    match mode {
        ShotSamplingMode::Eco => {
            if duration_ms <= 30_000 {
                1_500
            } else if duration_ms <= 180_000 {
                2_200
            } else {
                3_000
            }
        }
        ShotSamplingMode::Auto => {
            if duration_ms <= 30_000 {
                1_000
            } else if duration_ms <= 180_000 {
                1_500
            } else {
                2_500
            }
        }
        ShotSamplingMode::Fine => {
            if duration_ms <= 300_000 {
                500
            } else {
                1_000
            }
        }
    }
}

/// Coarse framing / shot scale descriptor attached during visual indexing.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum ShotScale {
    CloseUp,
    Medium,
    Wide,
    Detail,
    #[default]
    Unknown,
}

/// Action-aware classification of a candidate shot segment produced by on-device indexing.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum ShotKind {
    /// Dynamic action clip bounded by motion/hand-velocity valleys (rendered as 3-frame start/peak/end row).
    Action,
    /// Low-motion static hold folded into a single representative cell with reusable `static_span_ms`.
    #[default]
    StaticHold,
    /// Filtered waste (black frame, overexposed, blurry, or redundant take) hidden from contact sheets.
    Discard,
}

/// Compact metadata card for one candidate shot in the footage pool.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ShotCard {
    pub shot_id: String,
    #[serde(default = "default_primary_asset")]
    pub asset_id: String,
    pub start_ms: u64,
    pub end_ms: u64,
    #[serde(default)]
    pub keyframe_ms: u64,
    #[serde(default)]
    pub width: u32,
    #[serde(default)]
    pub height: u32,
    #[serde(default)]
    pub has_audio: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub summary: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub tags: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subject_box: Option<SubjectBox>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub shot_scale: Option<ShotScale>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub motion_score: Option<f32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sharpness_score: Option<f32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub has_embedded_text: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub embedded_text_region: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mood: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub contact_sheet_label: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub shot_kind: Option<ShotKind>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub peak_ms: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub discard_reason: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cluster_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub static_span_ms: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub keep_for_export: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub clip_name: Option<String>,
    /// Spoken dialogue snippet extracted from the asset's transcript overlapping `[start_ms, end_ms]`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transcript_snippet: Option<String>,
    /// True when the asset's transcript contains spoken words inside this shot's time range.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub has_speech: Option<bool>,
}

fn default_grid_dim() -> u32 {
    3
}

fn default_jpeg_mime() -> String {
    "image/jpeg".to_owned()
}

/// Physical metadata for one numbered cell inside a 3x3 contact sheet.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ContactSheetCell {
    pub cell_index: usize,
    pub label: String,
    pub shot_id: String,
    #[serde(default = "default_primary_asset")]
    pub asset_id: String,
    pub start_ms: u64,
    pub end_ms: u64,
    #[serde(default)]
    pub keyframe_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sharpness_score: Option<f32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub motion_score: Option<f32>,
    /// Cell role in mixed 3x3 layout: `"start" | "peak" | "end"` for 3-frame action strips, or `"rep"` for static holds.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub phase: Option<String>,
}

/// Numbered 3x3 JPEG contact sheet generated on-device for low-token visual inspection.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ContactSheetArtifact {
    pub sheet_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub asset_id: Option<String>,
    #[serde(default)]
    pub sampling_mode: ShotSamplingMode,
    #[serde(default = "default_grid_dim")]
    pub cols: u32,
    #[serde(default = "default_grid_dim")]
    pub rows: u32,
    #[serde(default)]
    pub width: u32,
    #[serde(default)]
    pub height: u32,
    #[serde(default = "default_jpeg_mime")]
    pub mime_type: String,
    pub jpeg_base64: String,
    #[serde(default)]
    pub cells: Vec<ContactSheetCell>,
    #[serde(default)]
    pub created_at_ms: i64,
}

/// Review state for a single row in the human-in-the-loop `ShotSheet`.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum ShotEntryStatus {
    #[default]
    Proposed,
    Approved,
    Replaced,
    Skipped,
}

/// One script-sentence-to-footage assignment in a reviewable `ShotSheet`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ShotSheetEntry {
    pub entry_id: String,
    #[serde(default)]
    pub sentence_index: usize,
    #[serde(default)]
    pub narration_text: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub word_anchor: Option<WordAnchor>,
    pub out_start_ms: u64,
    pub out_end_ms: u64,
    #[serde(default = "default_primary_asset")]
    pub asset_id: String,
    #[serde(default)]
    pub src_start_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub src_end_ms: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub shot_id: Option<String>,
    #[serde(default = "default_true_bool")]
    pub keep_primary_audio: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub crop_rect: Option<CropRect>,
    #[serde(default)]
    pub crop_fit_mode: CropFitMode,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub effect: Option<VisualEffectKind>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transition_in: Option<TransitionKind>,
    #[serde(default)]
    pub status: ShotEntryStatus,
}

fn default_true_bool() -> bool {
    true
}

/// One sentence/clause beat derived from the active voiceover or primary narration transcript.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct NarrationBeat {
    pub beat_index: usize,
    pub text: String,
    pub start_ms: u64,
    pub end_ms: u64,
    pub duration_ms: u64,
    pub start_token_id: usize,
    pub end_token_id: usize,
    pub word_anchor: WordAnchor,
}

fn is_sentence_ender(text: &str) -> bool {
    let trimmed = text.trim();
    trimmed.ends_with('。')
        || trimmed.ends_with('！')
        || trimmed.ends_with('？')
        || trimmed.ends_with('!')
        || trimmed.ends_with('?')
        || trimmed.ends_with('；')
        || trimmed.ends_with(';')
        || trimmed.ends_with('.')
        || trimmed.ends_with('\n')
}

fn join_tokens_text(parts: &[&str]) -> String {
    let mut out = String::new();
    for part in parts {
        let p = part.trim();
        if p.is_empty() {
            continue;
        }
        if !out.is_empty() {
            let prev_ascii = out.chars().last().is_some_and(|c| c.is_ascii_alphanumeric());
            let next_ascii = p.chars().next().is_some_and(|c| c.is_ascii_alphanumeric());
            if prev_ascii && next_ascii {
                out.push(' ');
            }
        }
        out.push_str(p);
    }
    out
}

/// Deterministically groups spoken transcript tokens into sentence/clause-level `NarrationBeat`s
/// so the agent can split and match visual shots directly against audio timing.
pub fn extract_narration_beats(
    transcript: &Transcript,
    audio_tracks: &[AudioTrackClip],
    pause_split_ms: u64,
) -> Vec<NarrationBeat> {
    let split_gap = pause_split_ms.max(200);
    let voiceover_offset = audio_tracks
        .iter()
        .find(|t| t.role == AudioTrackRole::Voiceover)
        .map(|t| t.out_start_ms)
        .unwrap_or(0);

    let spoken: Vec<_> = transcript
        .tokens
        .iter()
        .filter(|t| !t.deleted && t.kind == TokenKind::Word && !t.text.trim().is_empty() && t.end_ms > t.start_ms)
        .collect();
    if spoken.is_empty() {
        return Vec::new();
    }

    let mut beats = Vec::new();
    let mut buf_start = 0usize;
    for i in 0..spoken.len() {
        let cur = spoken[i];
        let next = spoken.get(i + 1).copied();
        let gap_to_next = next.map(|n| n.start_ms.saturating_sub(cur.end_ms)).unwrap_or(u64::MAX);
        let span_ms = cur.end_ms.saturating_sub(spoken[buf_start].start_ms);
        let flush = next.is_none()
            || is_sentence_ender(&cur.text)
            || gap_to_next >= split_gap
            || (span_ms >= 5_500 && gap_to_next >= 180);
        if flush {
            let slice = &spoken[buf_start..=i];
            let first = slice[0];
            let last = slice[slice.len() - 1];
            let texts: Vec<&str> = slice.iter().map(|t| t.text.as_str()).collect();
            let text = join_tokens_text(&texts);
            let start_ms = voiceover_offset.saturating_add(first.start_ms);
            let end_ms = voiceover_offset.saturating_add(last.end_ms);
            let duration_ms = end_ms.saturating_sub(start_ms);
            let beat_index = beats.len();
            beats.push(NarrationBeat {
                beat_index,
                text,
                start_ms,
                end_ms,
                duration_ms,
                start_token_id: first.id,
                end_token_id: last.id,
                word_anchor: WordAnchor {
                    start_token_id: Some(first.id),
                    end_token_id: Some(last.id),
                    phrase: None,
                    start_offset_ms: 0,
                    end_offset_ms: 0,
                },
            });
            buf_start = i + 1;
        }
    }
    beats
}

/// Automatically populates `transcript_snippet` and `has_speech` on each `ShotCard`
/// by intersecting its `[start_ms, end_ms]` with the corresponding asset's transcript.
pub fn hydrate_shot_cards_from_transcripts(
    cards: &mut [ShotCard],
    primary_transcript: &Transcript,
    asset_transcripts: &BTreeMap<String, Transcript>,
) {
    for card in cards.iter_mut() {
        let source_transcript = if card.asset_id == PRIMARY_ASSET_ID {
            asset_transcripts
                .get(PRIMARY_ASSET_ID)
                .unwrap_or(primary_transcript)
        } else if let Some(t) = asset_transcripts.get(&card.asset_id) {
            t
        } else {
            continue;
        };
        if source_transcript.tokens.is_empty() {
            continue;
        }
        let overlapping: Vec<&str> = source_transcript
            .tokens
            .iter()
            .filter(|t| {
                !t.deleted
                    && t.kind == TokenKind::Word
                    && t.end_ms > card.start_ms
                    && t.start_ms < card.end_ms
            })
            .map(|t| t.text.as_str())
            .collect();
        if overlapping.is_empty() {
            if card.has_speech.is_none() {
                card.has_speech = Some(false);
            }
        } else {
            card.has_speech = Some(true);
            if card.transcript_snippet.as_deref().is_none_or(|s| s.trim().is_empty()) {
                let mut snippet = join_tokens_text(&overlapping);
                if snippet.chars().count() > 80 {
                    snippet = snippet.chars().take(80).collect::<String>() + "…";
                }
                card.transcript_snippet = Some(snippet);
            }
        }
    }
}

/// Resolves `shot_id` references inside a `ShotSheet` against indexed `ShotCard`s,
/// automatically filling `asset_id` / `src_start_ms` / `src_end_ms` and centering `ACTION`
/// shots around `peak_ms` when trimming to a shorter narration beat.
pub fn hydrate_shot_sheet_from_cards(sheet: &mut ShotSheet, cards: &[ShotCard]) {
    if cards.is_empty() {
        return;
    }
    for entry in &mut sheet.entries {
        let Some(ref sid) = entry.shot_id else {
            continue;
        };
        let Some(card) = cards.iter().find(|c| c.shot_id == *sid) else {
            continue;
        };
        if entry.asset_id.trim().is_empty() || entry.asset_id == PRIMARY_ASSET_ID {
            entry.asset_id = card.asset_id.clone();
        }
        if entry.src_start_ms == 0 && entry.src_end_ms.is_none() && card.end_ms > card.start_ms {
            let target_ms = entry.out_end_ms.saturating_sub(entry.out_start_ms);
            let card_dur = card.end_ms.saturating_sub(card.start_ms);
            if target_ms > 0 && card_dur > target_ms {
                if let Some(peak) = card.peak_ms.filter(|&p| p >= card.start_ms && p <= card.end_ms) {
                    let half = target_ms / 2;
                    let start = peak.saturating_sub(half).clamp(card.start_ms, card.end_ms.saturating_sub(target_ms));
                    entry.src_start_ms = start;
                    entry.src_end_ms = Some((start + target_ms).min(card.end_ms));
                } else {
                    entry.src_start_ms = card.start_ms;
                    entry.src_end_ms = Some((card.start_ms + target_ms).min(card.end_ms));
                }
            } else {
                entry.src_start_ms = card.start_ms;
                entry.src_end_ms = Some(card.end_ms);
            }
        }
    }
}

/// Structured storyboard checkpoint between script/voiceover and `EditPlan` compilation.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
#[serde(rename_all = "camelCase")]
pub struct ShotSheet {
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub preset: ShortFormPreset,
    /// When `true`, compiles approved entries sequentially via `AssembleTimeline` to drive Track 0
    /// from voiceover/script beats (supporting both `primary` and B-roll cuts of any total length).
    #[serde(default)]
    pub audio_driven: bool,
    #[serde(default)]
    pub entries: Vec<ShotSheetEntry>,
}

/// Compiles a reviewed `ShotSheet` into a single atomic `EditPatch`.
///
/// Entries marked `Skipped` are ignored. When `sheet.audio_driven` is enabled (or when entries
/// cut `primary` footage into non-identity output windows), compiles cleanly via `AssembleTimeline`
/// so every clip gets its exact source trim, duration alignment, crop, effect, and transition.
/// Otherwise compiles B-roll cutaways via `InsertBroll` preserving primary speech audio.
pub fn compile_shot_sheet_to_patch(sheet: &ShotSheet) -> EditPatch {
    let mut active_entries: Vec<&ShotSheetEntry> = sheet
        .entries
        .iter()
        .filter(|e| e.status != ShotEntryStatus::Skipped && e.out_end_ms > e.out_start_ms)
        .collect();
    active_entries.sort_by_key(|e| (e.out_start_ms, e.sentence_index));

    let uses_primary_retime = active_entries.iter().any(|e| {
        (e.asset_id.is_empty() || e.asset_id == PRIMARY_ASSET_ID)
            && (e.src_end_ms.is_some() || e.src_start_ms != e.out_start_ms)
    });

    if sheet.audio_driven || uses_primary_retime {
        let mut clips = Vec::with_capacity(active_entries.len());
        let mute_video_audio = active_entries.iter().all(|e| !e.keep_primary_audio) || sheet.audio_driven;
        for entry in active_entries {
            let transition_in = entry
                .transition_in
                .filter(|k| *k != TransitionKind::None)
                .map(|kind| ClipTransition {
                    kind,
                    duration_ms: match kind {
                        TransitionKind::FlashWhite | TransitionKind::GlitchCut => 180,
                        TransitionKind::ZoomIn | TransitionKind::ZoomOut | TransitionKind::SpinBlur => 240,
                        TransitionKind::FadeBlack
                        | TransitionKind::SlideLeft
                        | TransitionKind::SlideRight
                        | TransitionKind::SlideUp
                        | TransitionKind::WipeLeft
                        | TransitionKind::CircleIris
                        | TransitionKind::BlurDissolve => 300,
                        TransitionKind::None => 0,
                    },
                });
            let effects = entry
                .effect
                .map(|kind| {
                    vec![VisualEffectSpec {
                        kind,
                        intensity: 0.6,
                        duration_ms: Some(400),
                    }]
                })
                .unwrap_or_default();
            let asset_id = if entry.asset_id.trim().is_empty() {
                PRIMARY_ASSET_ID.to_owned()
            } else {
                entry.asset_id.clone()
            };
            clips.push(TimelineClipSpec {
                asset_id,
                src_start_ms: entry.src_start_ms,
                src_end_ms: entry.src_end_ms,
                target_duration_ms: Some(entry.out_end_ms.saturating_sub(entry.out_start_ms)),
                keep_audio: entry.keep_primary_audio && !sheet.audio_driven,
                crop_rect: entry.crop_rect.and_then(|c| c.normalized()),
                crop_fit_mode: entry.crop_fit_mode,
                effects,
                transition_in,
            });
        }
        return EditPatch {
            short_form_preset: (sheet.preset != ShortFormPreset::None).then_some(sheet.preset),
            add_clip_ops: vec![ClipEditOp::AssembleTimeline {
                clips,
                mute_video_audio,
            }],
            ..Default::default()
        };
    }

    let mut ops: Vec<ClipEditOp> = Vec::new();
    for entry in active_entries {
        let transition_in = entry
            .transition_in
            .filter(|k| *k != TransitionKind::None)
            .map(|kind| ClipTransition {
                kind,
                duration_ms: match kind {
                    TransitionKind::FlashWhite | TransitionKind::GlitchCut => 180,
                    TransitionKind::ZoomIn | TransitionKind::ZoomOut | TransitionKind::SpinBlur => 240,
                    TransitionKind::FadeBlack
                    | TransitionKind::SlideLeft
                    | TransitionKind::SlideRight
                    | TransitionKind::SlideUp
                    | TransitionKind::WipeLeft
                    | TransitionKind::CircleIris
                    | TransitionKind::BlurDissolve => 300,
                    TransitionKind::None => 0,
                },
            });

        if !entry.asset_id.is_empty() && entry.asset_id != PRIMARY_ASSET_ID {
            ops.push(ClipEditOp::InsertBroll {
                asset_id: entry.asset_id.clone(),
                out_start_ms: entry.out_start_ms,
                out_end_ms: entry.out_end_ms,
                src_start_ms: entry.src_start_ms,
                src_end_ms: entry.src_end_ms,
                keep_primary_audio: entry.keep_primary_audio,
                transition_in,
                transition_out: None,
            });
        } else if let Some(tr) = transition_in {
            ops.push(ClipEditOp::SetClipTransition {
                segment_index: Some(entry.sentence_index),
                transition_in: Some(tr),
                transition_out: None,
            });
        }

        if let Some(crop) = entry.crop_rect.and_then(|c| c.normalized()) {
            ops.push(ClipEditOp::SetClipCrop {
                segment_index: Some(entry.sentence_index),
                crop_rect: Some(crop),
                crop_fit_mode: Some(entry.crop_fit_mode),
            });
        }

        if let Some(kind) = entry.effect {
            ops.push(ClipEditOp::SetClipEffects {
                segment_index: Some(entry.sentence_index),
                effects: vec![VisualEffectSpec {
                    kind,
                    intensity: 0.6,
                    duration_ms: Some(400),
                }],
            });
        }
    }

    EditPatch {
        short_form_preset: (sheet.preset != ShortFormPreset::None).then_some(sheet.preset),
        add_clip_ops: ops,
        ..Default::default()
    }
}

/// One time-stamped subject/face detection sample along a video clip.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SubjectSample {
    pub time_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subject: Option<SubjectBox>,
}

/// Tuning knobs for deadband-smoothed auto-reframe trajectory generation.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ReframeConfig {
    /// Exponential smoothing factor in `0.05..=1.0` (lower = smoother camera).
    #[serde(default = "default_reframe_alpha")]
    pub smoothing_alpha: f32,
    /// Normalized pan deadband in `0.0..=0.25` suppressing micro-jitter.
    #[serde(default = "default_reframe_deadband")]
    pub deadband: f32,
    /// Minimum time gap (ms) between emitted transform keyframes.
    #[serde(default = "default_reframe_min_gap_ms")]
    pub min_keyframe_gap_ms: u64,
    /// Maximum number of emitted keyframes per clip.
    #[serde(default = "default_reframe_max_kf")]
    pub max_keyframes: usize,
    /// Natural vertical eye-line bias (`0.38` for talking heads, `0.5` for centered objects).
    #[serde(default = "default_eye_line_y")]
    pub default_focus_y: f32,
}

fn default_reframe_alpha() -> f32 {
    0.28
}
fn default_reframe_deadband() -> f32 {
    0.035
}
fn default_reframe_min_gap_ms() -> u64 {
    450
}
fn default_reframe_max_kf() -> usize {
    24
}
fn default_eye_line_y() -> f32 {
    0.42
}

impl Default for ReframeConfig {
    fn default() -> Self {
        Self {
            smoothing_alpha: default_reframe_alpha(),
            deadband: default_reframe_deadband(),
            min_keyframe_gap_ms: default_reframe_min_gap_ms(),
            max_keyframes: default_reframe_max_kf(),
            default_focus_y: default_eye_line_y(),
        }
    }
}

/// Output of `compute_auto_reframe`: an initial `CropRect` plus smoothed pan keyframes.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ReframeResult {
    pub crop_rect: CropRect,
    pub keyframes: Vec<TransformKeyframe>,
    pub detected_sample_count: usize,
    pub total_sample_count: usize,
}

/// Computes a smooth, jitter-free `CropRect` and optional `TransformKeyframe` pan track
/// to reframe a source video (`src_width x src_height`) into `target_aspect`.
pub fn compute_auto_reframe(
    src_width: u32,
    src_height: u32,
    target_aspect: AspectRatio,
    samples: &[SubjectSample],
    config: ReframeConfig,
) -> ReframeResult {
    let sw = src_width.max(1) as f32;
    let sh = src_height.max(1) as f32;
    let src_ratio = sw / sh;
    let target_ratio = match target_aspect {
        AspectRatio::Portrait9x16 => 9.0 / 16.0,
        AspectRatio::Landscape16x9 => 16.0 / 9.0,
        AspectRatio::Square1x1 => 1.0,
        AspectRatio::Original => src_ratio,
    };

    // Normalized crop window dimensions inside the source frame.
    let (win_w, win_h) = if src_ratio > target_ratio + 1e-3 {
        ((target_ratio / src_ratio).clamp(0.15, 1.0), 1.0)
    } else if target_ratio > src_ratio + 1e-3 {
        (1.0, (src_ratio / target_ratio).clamp(0.15, 1.0))
    } else {
        (1.0, 1.0)
    };

    let alpha = config.smoothing_alpha.clamp(0.05, 1.0);
    let deadband = config.deadband.clamp(0.0, 0.25);
    let min_gap = config.min_keyframe_gap_ms.max(100);
    let max_kf = config.max_keyframes.clamp(2, 64);

    let mut ordered: Vec<SubjectSample> = samples.to_vec();
    ordered.sort_by_key(|s| s.time_ms);

    let detected_count = ordered.iter().filter(|s| s.subject.is_some()).count();

    // Seed initial center from first detected subject or neutral eye-line fallback.
    let (mut cur_x, mut cur_y) = ordered
        .iter()
        .find_map(|s| s.subject.map(|b| (b.center_x(), b.center_y())))
        .unwrap_or((0.5, config.default_focus_y.clamp(0.1, 0.9)));

    let half_w = win_w * 0.5;
    let half_h = win_h * 0.5;
    cur_x = cur_x.clamp(half_w, 1.0 - half_w);
    cur_y = cur_y.clamp(half_h, 1.0 - half_h);

    let base_crop = CropRect {
        left: (cur_x - half_w).clamp(0.0, 1.0 - win_w),
        top: (cur_y - half_h).clamp(0.0, 1.0 - win_h),
        right: (cur_x + half_w).clamp(win_w, 1.0),
        bottom: (cur_y + half_h).clamp(win_h, 1.0),
    };

    let mut keyframes: Vec<TransformKeyframe> = Vec::new();
    let base_x = cur_x;
    let base_y = cur_y;
    let mut last_emitted_x = base_x;
    let mut last_emitted_y = base_y;
    let mut last_emitted_t: Option<u64> = None;

    for sample in &ordered {
        if let Some(subj) = sample.subject {
            let target_x = subj.center_x().clamp(half_w, 1.0 - half_w);
            let target_y = subj.center_y().clamp(half_h, 1.0 - half_h);
            cur_x += alpha * (target_x - cur_x);
            cur_y += alpha * (target_y - cur_y);
        } else {
            // Gently drift 5% toward neutral center when subject temporarily leaves frame.
            let neutral_x = 0.5f32.clamp(half_w, 1.0 - half_w);
            let neutral_y = config.default_focus_y.clamp(half_h, 1.0 - half_h);
            cur_x += 0.05 * (neutral_x - cur_x);
            cur_y += 0.05 * (neutral_y - cur_y);
        }

        let moved = (cur_x - last_emitted_x).abs().max((cur_y - last_emitted_y).abs());
        let gap_ok = last_emitted_t.is_none_or(|t| sample.time_ms.saturating_sub(t) >= min_gap);
        if moved >= deadband && gap_ok && keyframes.len() < max_kf {
            if keyframes.is_empty() && sample.time_ms > 0 {
                keyframes.push(TransformKeyframe {
                    time_ms: 0,
                    scale: 1.0,
                    translate_x: 0.0,
                    translate_y: 0.0,
                    rotation_degrees: 0.0,
                    opacity: 1.0,
                    easing: EasingKind::EaseInOut,
                });
            }
            // Convert center shift relative to base_crop into normalized translation (`-1..=1`).
            let tx = if win_w < 0.999 {
                ((base_x - cur_x) / win_w).clamp(-0.85, 0.85)
            } else {
                0.0
            };
            let ty = if win_h < 0.999 {
                ((base_y - cur_y) / win_h).clamp(-0.85, 0.85)
            } else {
                0.0
            };
            keyframes.push(TransformKeyframe {
                time_ms: sample.time_ms,
                scale: 1.0,
                translate_x: tx,
                translate_y: ty,
                rotation_degrees: 0.0,
                opacity: 1.0,
                easing: EasingKind::EaseInOut,
            });
            last_emitted_x = cur_x;
            last_emitted_y = cur_y;
            last_emitted_t = Some(sample.time_ms);
        }
    }

    ReframeResult {
        crop_rect: base_crop,
        keyframes,
        detected_sample_count: detected_count,
        total_sample_count: ordered.len(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn adaptive_scan_intervals_match_three_tier_policy() {
        assert_eq!(compute_scan_interval_ms(12_000, ShotSamplingMode::Eco), 1_500);
        assert_eq!(compute_scan_interval_ms(90_000, ShotSamplingMode::Eco), 2_200);
        assert_eq!(compute_scan_interval_ms(240_000, ShotSamplingMode::Eco), 3_000);

        assert_eq!(compute_scan_interval_ms(15_000, ShotSamplingMode::Auto), 1_000);
        assert_eq!(compute_scan_interval_ms(60_000, ShotSamplingMode::Auto), 1_500);
        assert_eq!(compute_scan_interval_ms(300_000, ShotSamplingMode::Auto), 2_500);

        assert_eq!(compute_scan_interval_ms(120_000, ShotSamplingMode::Fine), 500);
        assert_eq!(compute_scan_interval_ms(400_000, ShotSamplingMode::Fine), 1_000);
    }

    #[test]
    fn shot_card_deserializes_legacy_payload_without_wave3a_fields() {
        let legacy = serde_json::json!({
            "shotId": "s1",
            "assetId": "broll_1",
            "startMs": 0,
            "endMs": 2400
        });
        let card: ShotCard = serde_json::from_value(legacy).unwrap();
        assert_eq!(card.shot_id, "s1");
        assert_eq!(card.shot_scale, None);
        assert_eq!(card.sharpness_score, None);
        assert_eq!(card.contact_sheet_label, None);
        assert_eq!(card.shot_kind, None);
        assert_eq!(card.keep_for_export, None);
    }

    #[test]
    fn action_shot_card_wave3b_fields_roundtrip() {
        let raw = serde_json::json!({
            "shotId": "primary_a01",
            "assetId": "primary",
            "startMs": 1200,
            "endMs": 4100,
            "keyframeMs": 2600,
            "shotKind": "action",
            "peakMs": 2600,
            "clusterId": "dup_01",
            "keepForExport": true,
            "clipName": "01_咖啡倒液特写"
        });
        let card: ShotCard = serde_json::from_value(raw).unwrap();
        assert_eq!(card.shot_kind, Some(ShotKind::Action));
        assert_eq!(card.peak_ms, Some(2600));
        assert_eq!(card.keep_for_export, Some(true));
        assert_eq!(card.clip_name.as_deref(), Some("01_咖啡倒液特写"));
    }
}
