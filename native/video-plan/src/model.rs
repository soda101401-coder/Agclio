use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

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

use crate::timeline_ranges::{overlay, TimelineRangeEdit};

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

        if patch.clear_range_edits { self.range_edits.clear(); }
        for edit in patch.range_edits { overlay(&mut self.range_edits,edit); }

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
    }
}

/// A single continuous slice of source media retained in the output timeline.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct KeptSegment {
    pub index: usize,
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
    /// Non-blocking quality advisories (e.g. >45% cut ratio or unusually dense pacing).
    #[serde(default)]
    pub warnings: Vec<String>,
}

/// Immutable, versioned editing plan compiled from `(MediaProbe, Transcript, EditRequest)`.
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
    pub tokens: Vec<Token>,
    pub kept_segments: Vec<KeptSegment>,
    pub captions: Vec<CaptionEvent>,
    pub stats: PlanStats,
}

