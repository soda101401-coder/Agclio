use std::collections::BTreeSet;

use crate::captions::build_captions;
use crate::model::{
    EditPlan, EditRequest, KeptSegment, MediaProbe, PlanStats, Token, TokenKind, Transcript,
};
use crate::rules::{is_filler_token, is_retake_cue, is_sentence_end, StyleRules};

const MAX_RETAKE_LOOKBACK_TOKENS: usize = 32;
const MAX_RETAKE_LOOKBACK_MS: u64 = 12_000;
const RETAKE_SENTENCE_PAUSE_MS: u64 = 1_500;

#[derive(Debug, Clone)]
struct RawSpan {
    src_start_ms: u64,
    src_end_ms: u64,
    first_tok_idx: usize,
    last_tok_idx: usize,
}

/// Deterministically compiles `(MediaProbe, Transcript, EditRequest)` into a versioned `EditPlan`.
pub fn build_plan(
    plan_id: impl Into<String>,
    version: u32,
    probe: &MediaProbe,
    transcript: &Transcript,
    req: &EditRequest,
) -> EditPlan {
    let mut rules = StyleRules::for_style(req.style);
    if let Some(v) = req.override_pause_ms {
        rules.pause_cut_ms = v;
    }
    if let Some(v) = req.override_min_cut_ms {
        rules.min_cut_worth_ms = v;
    }
    if let Some(v) = req.override_max_caption_chars {
        rules.max_caption_chars = v.max(6);
    }

    let manual_cuts: BTreeSet<usize> = req.cut_token_ids.iter().copied().collect();
    let manual_restores: BTreeSet<usize> = req.restore_token_ids.iter().copied().collect();

    // Step 1: Normalize tokens and apply term replacements + filler classification.
    let mut tokens: Vec<Token> = transcript.tokens.clone();
    tokens.sort_by_key(|t| (t.start_ms, t.id));

    for tok in &mut tokens {
        for (from, to) in &req.replace_terms {
            if !from.is_empty() && tok.text.contains(from.as_str()) {
                tok.text = tok.text.replace(from.as_str(), to.as_str());
            }
        }
        tok.deleted = false;
        tok.reason = None;
        if is_retake_cue(&tok.text) {
            tok.kind = TokenKind::Retake;
        } else if is_filler_token(&tok.text) {
            tok.kind = TokenKind::Filler;
            if req.remove_fillers {
                tok.deleted = true;
                tok.reason = Some("filler".to_owned());
            }
        } else if tok.kind != TokenKind::Silence {
            tok.kind = TokenKind::Word;
        }
    }

    // Step 2: True retake-pair deletion (delete cue AND the aborted preceding sentence).
    if req.remove_retakes {
        let n = tokens.len();
        for i in 0..n {
            if tokens[i].kind == TokenKind::Retake && tokens[i].reason.is_none() {
                tokens[i].deleted = true;
                tokens[i].reason = Some("retake_cue".to_owned());

                let cue_start = tokens[i].start_ms;
                let mut walked = 0usize;
                let mut j = i;
                while j > 0 && walked < MAX_RETAKE_LOOKBACK_TOKENS {
                    j -= 1;
                    walked += 1;

                    if tokens[j].kind == TokenKind::Retake {
                        break;
                    }
                    if is_sentence_end(&tokens[j].text) {
                        break;
                    }
                    let gap_to_next = tokens[j + 1].start_ms.saturating_sub(tokens[j].end_ms);
                    if gap_to_next >= RETAKE_SENTENCE_PAUSE_MS {
                        break;
                    }
                    if cue_start.saturating_sub(tokens[j].start_ms) > MAX_RETAKE_LOOKBACK_MS {
                        break;
                    }
                    tokens[j].kind = TokenKind::Retake;
                    tokens[j].deleted = true;
                    tokens[j].reason = Some("retake_aborted_take".to_owned());
                }
            }
        }
    }

    // Step 3: Apply explicit user overrides (manual cuts & manual restores).
    for tok in &mut tokens {
        if manual_cuts.contains(&tok.id) {
            tok.deleted = true;
            tok.reason = Some("user_cut".to_owned());
        }
        if manual_restores.contains(&tok.id) {
            tok.deleted = false;
            tok.reason = Some("user_restore".to_owned());
        }
    }

    let mut stats = PlanStats {
        source_duration_ms: probe.duration_ms,
        ..Default::default()
    };
    for tok in &tokens {
        if tok.deleted {
            match tok.reason.as_deref() {
                Some("filler") => stats.filler_cuts += 1,
                Some("retake_cue") | Some("retake_aborted_take") => stats.retake_cuts += 1,
                Some("user_cut") => stats.manual_cuts += 1,
                _ => {}
            }
        }
    }

    // Step 4: Build kept spans with neighbor-clamped breath padding & beat-aware pause compression.
    let max_dur = probe
        .duration_ms
        .max(tokens.last().map(|t| t.end_ms).unwrap_or(0));

    let kept_indices: Vec<usize> = tokens
        .iter()
        .enumerate()
        .filter_map(|(idx, t)| (!t.deleted).then_some(idx))
        .collect();

    let mut spans: Vec<RawSpan> = Vec::new();
    for (pos, &tok_idx) in kept_indices.iter().enumerate() {
        let tok = &tokens[tok_idx];

        // Neighbor-clamped breath padding: never bleed into adjacent deleted tokens.
        let mut padded_start = tok.start_ms.saturating_sub(rules.pad_before_ms);
        if tok_idx > 0 && tokens[tok_idx - 1].deleted {
            let boundary = tokens[tok_idx - 1].end_ms.min(tok.start_ms);
            padded_start = padded_start.max(boundary);
        }

        let mut padded_end = (tok.end_ms + rules.pad_after_ms).min(max_dur);
        if tok_idx + 1 < tokens.len() && tokens[tok_idx + 1].deleted {
            let boundary = tokens[tok_idx + 1].start_ms.max(tok.end_ms);
            padded_end = padded_end.min(boundary);
        }
        if padded_end < padded_start {
            padded_end = padded_start;
        }

        if pos == 0 {
            spans.push(RawSpan {
                src_start_ms: padded_start,
                src_end_ms: padded_end,
                first_tok_idx: tok_idx,
                last_tok_idx: tok_idx,
            });
            continue;
        }

        let prev_idx = kept_indices[pos - 1];
        let prev_tok = &tokens[prev_idx];
        let has_deleted_between = (prev_idx + 1..tok_idx).any(|k| tokens[k].deleted);

        if !has_deleted_between {
            let raw_gap_ms = tok.start_ms.saturating_sub(prev_tok.end_ms);
            if !req.remove_pauses || raw_gap_ms <= rules.pause_cut_ms {
                // Keep natural pause continuously inside the same segment.
                let last = spans.last_mut().expect("spans non-empty");
                last.src_end_ms = last.src_end_ms.max(padded_end);
                last.last_tok_idx = tok_idx;
            } else {
                // Compress long pause while preserving natural mid/end-of-sentence beat.
                let target_beat = if is_sentence_end(&prev_tok.text) {
                    rules.end_sentence_beat_ms
                } else {
                    rules.mid_sentence_beat_ms
                };
                let cut_saved = raw_gap_ms.saturating_sub(target_beat);
                if cut_saved < rules.min_cut_worth_ms {
                    // Not worth a jump cut; keep continuously.
                    let last = spans.last_mut().expect("spans non-empty");
                    last.src_end_ms = last.src_end_ms.max(padded_end);
                    last.last_tok_idx = tok_idx;
                } else {
                    let tail_beat = target_beat / 2;
                    let head_beat = target_beat - tail_beat;
                    let last = spans.last_mut().expect("spans non-empty");
                    let new_prev_end = (prev_tok.end_ms + tail_beat).min(tok.start_ms).min(max_dur);
                    last.src_end_ms = new_prev_end.max(last.src_start_ms);

                    let new_curr_start = tok
                        .start_ms
                        .saturating_sub(head_beat)
                        .max(last.src_end_ms);
                    spans.push(RawSpan {
                        src_start_ms: new_curr_start,
                        src_end_ms: padded_end.max(new_curr_start),
                        first_tok_idx: tok_idx,
                        last_tok_idx: tok_idx,
                    });
                    stats.pause_cuts += 1;
                }
            }
        } else {
            // There are deleted tokens between prev_idx and tok_idx -> hard cut boundary.
            let prev_end = spans.last().map(|s| s.src_end_ms).unwrap_or(0);
            let safe_start = padded_start.max(prev_end);
            spans.push(RawSpan {
                src_start_ms: safe_start,
                src_end_ms: padded_end.max(safe_start),
                first_tok_idx: tok_idx,
                last_tok_idx: tok_idx,
            });
        }
    }

    // Step 5: Active anti-flicker pass (`min_kept_island_ms`).
    // Bridges tiny kept islands into an adjacent span when no deleted tokens separate them
    // (or when the cut gap is smaller than `min_cut_worth_ms`), avoiding jarring micro-flashes.
    let mut merged: Vec<RawSpan> = Vec::with_capacity(spans.len());
    for span in spans {
        if let Some(prev) = merged.last_mut() {
            let prev_dur = prev.src_end_ms.saturating_sub(prev.src_start_ms);
            let curr_dur = span.src_end_ms.saturating_sub(span.src_start_ms);
            let gap_ms = span.src_start_ms.saturating_sub(prev.src_end_ms);
            let has_deleted_between =
                (prev.last_tok_idx + 1..span.first_tok_idx).any(|k| tokens[k].deleted);

            let should_bridge = !has_deleted_between
                && (gap_ms < rules.min_cut_worth_ms
                    || prev_dur < rules.min_kept_island_ms
                    || curr_dur < rules.min_kept_island_ms);

            if should_bridge {
                prev.src_end_ms = prev.src_end_ms.max(span.src_end_ms);
                prev.last_tok_idx = span.last_tok_idx;
                stats.merged_islands += 1;
                continue;
            }
        }
        merged.push(span);
    }

    // Step 6: Assign continuous output timeline offsets and jump-cut punch-in scale.
    let mut kept_segments = Vec::with_capacity(merged.len());
    let mut out_cursor = 0u64;
    let enable_punch = req.punch_in && rules.punch_in_scale > 1.01;
    for (idx, span) in merged.into_iter().enumerate() {
        let dur = span.src_end_ms.saturating_sub(span.src_start_ms);
        if dur == 0 {
            continue;
        }
        let scale = if enable_punch && idx % 2 == 1 {
            rules.punch_in_scale
        } else {
            1.0
        };
        kept_segments.push(KeptSegment {
            index: kept_segments.len(),
            src_start_ms: span.src_start_ms,
            src_end_ms: span.src_end_ms,
            out_start_ms: out_cursor,
            out_end_ms: out_cursor + dur,
            scale,
        });
        out_cursor += dur;
    }

    stats.output_duration_ms = out_cursor;
    stats.saved_ms = stats.source_duration_ms.saturating_sub(out_cursor);
    stats.saved_ratio = if stats.source_duration_ms > 0 {
        (stats.saved_ms as f32 / stats.source_duration_ms as f32).clamp(0.0, 1.0)
    } else {
        0.0
    };
    stats.segment_count = kept_segments.len();

    let captions = build_captions(
        &tokens,
        &kept_segments,
        req.caption_preset,
        rules.max_caption_chars,
    );

    EditPlan {
        plan_id: plan_id.into(),
        version,
        style: req.style,
        aspect_ratio: req.aspect_ratio,
        caption_preset: req.caption_preset,
        target_lufs: rules.target_lufs,
        probe: probe.clone(),
        tokens,
        kept_segments,
        captions,
        stats,
    }
}
