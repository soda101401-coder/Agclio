//! Word-anchored timeline resolution for overlays, PiP tracks, and audio cues.
//!
//! Instead of hardcoding brittle millisecond timestamps that break whenever
//! speech cuts, speed adjustments, or voiceover swaps occur, overlays, PiP
//! cutaways, and SFX can bind to transcript token IDs or phrases. After the
//! main timeline is compiled, `resolve_word_anchors` deterministically maps
//! every anchor onto the output timeline—even when burned-in captions are off.

use serde::{Deserialize, Serialize};

use crate::captions::map_src_to_out_with_audio;
use crate::model::{AudioTrackClip, KeptSegment, OverlayItem, PipTrackItem, Token, TokenKind};

const MIN_ANCHORED_DURATION_MS: u64 = 100;

/// Declarative binding from a timeline item to spoken transcript tokens or a phrase.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "camelCase")]
pub struct WordAnchor {
    /// Inclusive start token ID in `EditPlan.tokens`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub start_token_id: Option<usize>,
    /// Inclusive end token ID (defaults to `start_token_id` when omitted).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub end_token_id: Option<usize>,
    /// Optional phrase substring lookup across kept spoken tokens when IDs are omitted.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub phrase: Option<String>,
    /// Optional start offset in milliseconds (negative for J-cut lead-in).
    #[serde(default)]
    pub start_offset_ms: i64,
    /// Optional end offset in milliseconds (positive for trailing hold).
    #[serde(default)]
    pub end_offset_ms: i64,
}

impl WordAnchor {
    pub fn is_active(&self) -> bool {
        self.start_token_id.is_some()
            || self.end_token_id.is_some()
            || self
                .phrase
                .as_deref()
                .is_some_and(|p| !normalize_phrase(p).is_empty())
    }
}

#[derive(Debug, Clone)]
struct MappedWord {
    token_id: usize,
    norm_text: String,
    out_start_ms: u64,
    out_end_ms: u64,
}

fn normalize_phrase(raw: &str) -> String {
    raw.chars()
        .filter(|c| !c.is_whitespace() && !is_ignorable_punct(*c))
        .flat_map(|c| c.to_lowercase())
        .collect()
}

fn is_ignorable_punct(c: char) -> bool {
    matches!(
        c,
        ',' | '.' | '!' | '?' | ';' | ':' | '"' | '\'' | '，' | '。' | '！' | '？' | '；' | '：'
            | '、' | '“' | '”' | '‘' | '’' | '（' | '）' | '(' | ')' | '—' | '-'
    )
}

fn build_mapped_words(
    tokens: &[Token],
    kept_segments: &[KeptSegment],
    audio_tracks: &[AudioTrackClip],
) -> Vec<MappedWord> {
    let mut out = Vec::with_capacity(tokens.len());
    for tok in tokens {
        if tok.deleted || tok.kind == TokenKind::Silence || tok.end_ms <= tok.start_ms {
            continue;
        }
        let Some(out_start) = map_src_to_out_with_audio(tok.start_ms, kept_segments, audio_tracks)
        else {
            continue;
        };
        let mapped_end = map_src_to_out_with_audio(
            tok.end_ms.saturating_sub(1),
            kept_segments,
            audio_tracks,
        )
        .map(|t| t + 1)
        .unwrap_or_else(|| out_start + tok.end_ms.saturating_sub(tok.start_ms));
        let out_end = mapped_end.max(out_start + 1);
        out.push(MappedWord {
            token_id: tok.id,
            norm_text: normalize_phrase(&tok.text),
            out_start_ms: out_start,
            out_end_ms: out_end,
        });
    }
    out
}

/// Resolves a single `WordAnchor` against compiled output-timeline words.
pub fn resolve_anchor_span(
    anchor: &WordAnchor,
    tokens: &[Token],
    kept_segments: &[KeptSegment],
    audio_tracks: &[AudioTrackClip],
    output_duration_ms: u64,
) -> Option<(u64, u64)> {
    let words = build_mapped_words(tokens, kept_segments, audio_tracks);
    resolve_against_words(anchor, &words, output_duration_ms)
}

fn resolve_against_words(
    anchor: &WordAnchor,
    words: &[MappedWord],
    output_duration_ms: u64,
) -> Option<(u64, u64)> {
    if !anchor.is_active() || output_duration_ms == 0 || words.is_empty() {
        return None;
    }

    let raw_span = if anchor.start_token_id.is_some() || anchor.end_token_id.is_some() {
        let start_id = anchor.start_token_id.or(anchor.end_token_id)?;
        let end_id = anchor.end_token_id.unwrap_or(start_id).max(start_id);
        let mut min_start = u64::MAX;
        let mut max_end = 0u64;
        let mut matched = false;
        for w in words {
            if w.token_id >= start_id && w.token_id <= end_id {
                min_start = min_start.min(w.out_start_ms);
                max_end = max_end.max(w.out_end_ms);
                matched = true;
            }
        }
        matched.then_some((min_start, max_end))
    } else if let Some(phrase) = anchor.phrase.as_deref() {
        let needle = normalize_phrase(phrase);
        if needle.is_empty() {
            return None;
        }
        find_phrase_span(&needle, words)
    } else {
        None
    }?;

    let max_i64 = output_duration_ms.min(i64::MAX as u64) as i64;
    let start_i = (raw_span.0.min(i64::MAX as u64) as i64)
        .saturating_add(anchor.start_offset_ms)
        .clamp(0, max_i64) as u64;
    let end_i = (raw_span.1.min(i64::MAX as u64) as i64)
        .saturating_add(anchor.end_offset_ms)
        .clamp(0, max_i64) as u64;
    let min_dur = MIN_ANCHORED_DURATION_MS.min(output_duration_ms);
    let end_clamped = end_i.max(start_i.saturating_add(min_dur)).min(output_duration_ms);
    let start_clamped = if end_clamped > start_i {
        start_i
    } else {
        end_clamped.saturating_sub(min_dur)
    };
    (end_clamped > start_clamped).then_some((start_clamped, end_clamped))
}

fn find_phrase_span(needle: &str, words: &[MappedWord]) -> Option<(u64, u64)> {
    // Build a concatenated normalized buffer with per-word byte spans so CJK (no spaces)
    // and multi-token English phrases both match deterministically.
    let mut joined = String::new();
    let mut spans: Vec<(usize, usize, usize)> = Vec::with_capacity(words.len());
    for (idx, w) in words.iter().enumerate() {
        if w.norm_text.is_empty() {
            continue;
        }
        let b_start = joined.len();
        joined.push_str(&w.norm_text);
        let b_end = joined.len();
        spans.push((b_start, b_end, idx));
    }
    let hit_start = joined.find(needle)?;
    let hit_end = hit_start + needle.len();
    let mut out_start = u64::MAX;
    let mut out_end = 0u64;
    let mut found = false;
    for &(b_start, b_end, idx) in &spans {
        if b_end > hit_start && b_start < hit_end {
            out_start = out_start.min(words[idx].out_start_ms);
            out_end = out_end.max(words[idx].out_end_ms);
            found = true;
        }
    }
    found.then_some((out_start, out_end))
}

/// Applies word-anchor resolution to overlays, PiP tracks, and audio clips in place.
/// Items whose anchor cannot be resolved keep their fallback timestamps and emit a warning.
pub fn resolve_word_anchors(
    tokens: &[Token],
    kept_segments: &[KeptSegment],
    audio_tracks: &mut [AudioTrackClip],
    overlays: &mut [OverlayItem],
    pip_tracks: &mut [PipTrackItem],
    output_duration_ms: u64,
    warnings: &mut Vec<String>,
) {
    let any_anchored = overlays.iter().any(|o| o.word_anchor.is_some())
        || pip_tracks.iter().any(|p| p.word_anchor.is_some())
        || audio_tracks.iter().any(|a| a.word_anchor.is_some());
    if !any_anchored {
        return;
    }

    // Build word timing map from immutable snapshot of audio_tracks before mutating anchored audio clips.
    let words = build_mapped_words(tokens, kept_segments, audio_tracks);

    for item in overlays.iter_mut() {
        let Some(anchor) = item.word_anchor.as_ref() else {
            continue;
        };
        if let Some((start, end)) = resolve_against_words(anchor, &words, output_duration_ms) {
            item.out_start_ms = start;
            item.out_end_ms = end;
        } else {
            warnings.push(format!(
                "Overlay '{}' word anchor did not match any kept speech token; kept fallback range {}..{}ms.",
                item.overlay_id, item.out_start_ms, item.out_end_ms
            ));
        }
    }

    for pip in pip_tracks.iter_mut() {
        let Some(anchor) = pip.word_anchor.as_ref() else {
            continue;
        };
        if let Some((start, end)) = resolve_against_words(anchor, &words, output_duration_ms) {
            pip.out_start_ms = start;
            pip.out_end_ms = end;
        } else {
            warnings.push(format!(
                "PiP '{}' word anchor did not match any kept speech token; kept fallback range {}..{}ms.",
                pip.pip_id, pip.out_start_ms, pip.out_end_ms
            ));
        }
    }

    for track in audio_tracks.iter_mut() {
        let Some(anchor) = track.word_anchor.as_ref() else {
            continue;
        };
        if let Some((start, end)) = resolve_against_words(anchor, &words, output_duration_ms) {
            track.out_start_ms = start;
            track.out_end_ms = Some(end);
        } else {
            warnings.push(format!(
                "Audio track '{}' word anchor did not match any kept speech token; kept fallback start {}ms.",
                track.clip_id, track.out_start_ms
            ));
        }
    }
}
