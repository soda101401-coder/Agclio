use std::collections::BTreeSet;

use crate::breaks::{contains_cjk, visual_units};
use crate::captions::build_captions;
use crate::model::{
    EditPlan, EditRequest, KeptSegment, MediaProbe, PlanStats, SafeZone, Token, TokenKind,
    Transcript,
};
use crate::timeline_ranges::{covered_duration, override_spans, RangeAction};
use crate::rules::{
    is_filler_token, is_retake_cue, is_sentence_end, match_multi_token_filler,
    match_multi_token_retake, normalize_token, StyleRules,
};

const MAX_RETAKE_LOOKBACK_TOKENS: usize = 32;
const MAX_RETAKE_LOOKBACK_MS: u64 = 12_000;
const RETAKE_SENTENCE_PAUSE_MS: u64 = 1_500;
const EYE_LINE_FOCUS_Y: f32 = 0.38;
const LARGE_CUT_PUNCH_MS: u64 = 1_000;
const MAX_CJK_CPS: f32 = 13.0;
const MAX_LATIN_CPS: f32 = 20.0;
const MIN_COMFORTABLE_CUE_MS: u64 = 300;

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

    // Step 1: Sort tokens and classify fillers / retake cues (single & multi-token) BEFORE
    // subtitle term replacements so user typo fixes never trigger accidental deletions.
    let mut tokens: Vec<Token> = transcript.tokens.clone();
    // All edit coordinates are on the actual media timeline. ASR/VAD may round
    // the final audio sample up; never extend the video beyond the probed source.
    let max_dur = probe.duration_ms;
    for tok in &mut tokens {
        tok.start_ms = tok.start_ms.min(max_dur);
        tok.end_ms = tok.end_ms.clamp(tok.start_ms, max_dur);
    }
    tokens.sort_by_key(|t| (t.start_ms, t.id));
    let normalized: Vec<String> = tokens.iter().map(|t| normalize_token(&t.text)).collect();

    for tok in &mut tokens {
        tok.deleted = false;
        tok.reason = None;
        if tok.kind != TokenKind::Silence {
            tok.kind = TokenKind::Word;
        }
    }

    let mut idx = 0usize;
    while idx < tokens.len() {
        if tokens[idx].kind == TokenKind::Silence {
            idx += 1;
            continue;
        }
        if let Some(span_len) = match_multi_token_retake(&normalized, idx) {
            for k in idx..idx + span_len {
                tokens[k].kind = TokenKind::Retake;
            }
            idx += span_len;
            continue;
        }
        if is_retake_cue(&tokens[idx].text) {
            tokens[idx].kind = TokenKind::Retake;
            idx += 1;
            continue;
        }
        if let Some(span_len) = match_multi_token_filler(&normalized, idx) {
            for k in idx..idx + span_len {
                tokens[k].kind = TokenKind::Filler;
                if req.remove_fillers {
                    tokens[k].deleted = true;
                    tokens[k].reason = Some("filler".to_owned());
                }
            }
            idx += span_len;
            continue;
        }
        if is_filler_token(&tokens[idx].text) {
            tokens[idx].kind = TokenKind::Filler;
            if req.remove_fillers {
                tokens[idx].deleted = true;
                tokens[idx].reason = Some("filler".to_owned());
            }
        }
        idx += 1;
    }

    // Apply subtitle term replacements after classification.
    if !req.replace_terms.is_empty() {
        for tok in &mut tokens {
            for (from, to) in &req.replace_terms {
                if !from.is_empty() && tok.text.contains(from.as_str()) {
                    tok.text = tok.text.replace(from.as_str(), to.as_str());
                }
            }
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

    // Step 4: Build kept spans with neighbor-clamped breath padding & 60/40 beat-aware pause compression.
    // Explicit VAD silence runs must become *gaps* in the kept spans. Treating
    // them as words makes successive timestamps contiguous, disabling pause cuts.
    // Retain short pauses, explicit restores and all-silence recordings.
    let has_speech = tokens.iter().any(|t| t.kind != TokenKind::Silence &&
        !t.deleted && t.end_ms > t.start_ms);
    let auto_silence: BTreeSet<usize> = if req.remove_pauses && has_speech {
        tokens.iter().enumerate().filter_map(|(i, t)| {
            let duration = t.end_ms.saturating_sub(t.start_ms);
            (t.kind == TokenKind::Silence && !t.deleted && !manual_restores.contains(&t.id) &&
                duration > rules.pause_cut_ms &&
                duration.saturating_sub(rules.mid_sentence_beat_ms) >= rules.min_cut_worth_ms)
                .then_some(i)
        }).collect()
    } else {
        BTreeSet::new()
    };

    let kept_indices: Vec<usize> = tokens
        .iter()
        .enumerate()
        .filter_map(|(idx, t)| (!t.deleted && t.end_ms > t.start_ms &&
            !auto_silence.contains(&idx)).then_some(idx))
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

        let mut padded_end = tok.end_ms.saturating_add(rules.pad_after_ms).min(max_dur);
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
                let last = spans.last_mut().expect("spans non-empty");
                last.src_end_ms = last.src_end_ms.max(padded_end);
                last.last_tok_idx = tok_idx;
            } else {
                // Compress long pause while preserving natural 60/40 decay/attack beat.
                let target_beat = if is_sentence_end(&prev_tok.text) {
                    rules.end_sentence_beat_ms
                } else {
                    rules.mid_sentence_beat_ms
                };
                let cut_saved = raw_gap_ms.saturating_sub(target_beat);
                if cut_saved < rules.min_cut_worth_ms {
                    let last = spans.last_mut().expect("spans non-empty");
                    last.src_end_ms = last.src_end_ms.max(padded_end);
                    last.last_tok_idx = tok_idx;
                } else {
                    // 60% after previous word (decay), 40% before next word (attack).
                    let tail_beat = (target_beat * 3) / 5;
                    let head_beat = target_beat - tail_beat;
                    let last = spans.last_mut().expect("spans non-empty");
                    let new_prev_end = prev_tok.end_ms.saturating_add(tail_beat).min(tok.start_ms).min(max_dur);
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

    // Step 5: Active anti-flicker pass (`min_kept_island_ms`), capped by `max_bridge_gap_ms`
    // so multi-second dead air is never bridged back into the output.
    let mut merged: Vec<RawSpan> = Vec::with_capacity(spans.len());
    for span in spans {
        if let Some(prev) = merged.last_mut() {
            let prev_dur = prev.src_end_ms.saturating_sub(prev.src_start_ms);
            let curr_dur = span.src_end_ms.saturating_sub(span.src_start_ms);
            let gap_ms = span.src_start_ms.saturating_sub(prev.src_end_ms);
            let has_deleted_between =
                (prev.last_tok_idx + 1..span.first_tok_idx).any(|k| tokens[k].deleted);

            let should_bridge = !has_deleted_between
                && gap_ms <= rules.max_bridge_gap_ms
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

    // A source-only project has no word spans; retain the true entire source
    // before applying explicit range edits. Do not resurrect an explicitly cut project.
    let no_timed_tokens = !tokens.iter().any(|t| t.end_ms > t.start_ms);
    let mut source_spans: Vec<(u64,u64)> = merged.into_iter()
        .map(|s|(s.src_start_ms,s.src_end_ms)).collect();
    if source_spans.is_empty() && no_timed_tokens && max_dur>0 {
        source_spans.push((0,max_dur));
    }
    let (source_spans,range_cuts) = override_spans(source_spans,&req.range_edits,max_dur);
    stats.manual_range_cuts=range_cuts;

    // Step 6: Assign continuous output timeline offsets, cooldown-gated punch-in, and clamped audio fade.
    let mut kept_segments = Vec::with_capacity(source_spans.len());
    let mut out_cursor = 0u64;
    let punch_scale = rules.punch_in_scale.clamp(1.0, 1.20);
    let enable_punch = req.punch_in && punch_scale > 1.01;
    let mut zoomed_in = false;
    let mut last_toggle_out_ms = 0u64;
    let mut prev_src_end_ms: Option<u64> = None;

    for &(src_start,src_end) in &source_spans {
        let dur = src_end.saturating_sub(src_start);
        if dur == 0 {
            continue;
        }
        if enable_punch {
            if let Some(prev_end) = prev_src_end_ms {
                let removed_ms = src_start.saturating_sub(prev_end);
                let elapsed_ms = out_cursor.saturating_sub(last_toggle_out_ms);
                if removed_ms >= LARGE_CUT_PUNCH_MS
                    || (elapsed_ms >= rules.punch_in_hold_ms
                        && removed_ms >= rules.min_cut_worth_ms)
                {
                    zoomed_in = !zoomed_in;
                    last_toggle_out_ms = out_cursor;
                }
            }
        }
        let scale = if enable_punch && zoomed_in {
            punch_scale
        } else {
            1.0
        };
        let audio_fade_ms = if no_timed_tokens && req.range_edits.is_empty() {0}
            else {(rules.audio_fade_ms as u64).min(dur / 2) as u32};

        kept_segments.push(KeptSegment {
            index: kept_segments.len(),
            src_start_ms: src_start,
            src_end_ms: src_end,
            out_start_ms: out_cursor,
            out_end_ms: out_cursor + dur,
            scale,
            focus_x: 0.5,
            focus_y: EYE_LINE_FOCUS_Y,
            audio_fade_ms,
        });
        out_cursor += dur;
        prev_src_end_ms = Some(src_end);
    }

    // Mark only actual cuts after anti-flicker merging. A silence excluded at
    // an edge is not counted by the middle-gap loop; include those trims here.
    for idx in auto_silence {
        let token = &mut tokens[idx];
        let first = kept_segments.partition_point(|s| s.src_end_ms <= token.start_ms);
        let kept_ms: u64 = kept_segments[first..].iter()
            .take_while(|s| s.src_start_ms < token.end_ms)
            .map(|s| s.src_end_ms.min(token.end_ms).saturating_sub(s.src_start_ms.max(token.start_ms)))
            .sum();
        if token.end_ms.saturating_sub(token.start_ms).saturating_sub(kept_ms) >= rules.min_cut_worth_ms {
            token.deleted = true;
            token.reason = Some("pause".to_owned());
            if kept_indices.first().is_some_and(|first| idx < *first) ||
                kept_indices.last().is_some_and(|last| idx > *last) {
                stats.pause_cuts += 1;
            }
        }
    }

    // Explicit time operations have priority over word heuristics. A partial
    // word must not become a false complete subtitle at a clipped boundary.
    if !req.range_edits.is_empty() {
        for tok in &mut tokens {
            if tok.start_ms>=tok.end_ms {continue;}
            let relevant=req.range_edits.iter().any(|r|r.start_ms<tok.end_ms && tok.start_ms<r.end_ms);
            if !relevant {continue;}
            let kept=covered_duration(tok.start_ms,tok.end_ms,&source_spans);
            let duration=tok.end_ms-tok.start_ms;
            if kept==0 {
                tok.deleted=true;tok.reason=Some("user_time_cut".into());
            } else if kept<duration {
                tok.deleted=false;tok.reason=Some("partial_range_cut".into());
            } else if req.range_edits.iter().any(|r|r.action==RangeAction::Restore &&
                r.start_ms<tok.end_ms && tok.start_ms<r.end_ms) {
                tok.deleted=false;tok.reason=Some("user_time_restore".into());
            }
        }
    }

    stats.output_duration_ms = out_cursor;
    stats.saved_ms = stats.source_duration_ms.saturating_sub(out_cursor);
    stats.saved_ratio = if stats.source_duration_ms > 0 {
        (stats.saved_ms as f32 / stats.source_duration_ms as f32).clamp(0.0, 1.0)
    } else {
        0.0
    };
    stats.segment_count = kept_segments.len();

    if stats.saved_ratio > 0.45 && stats.source_duration_ms >= 5_000 {
        stats.warnings.push(format!(
            "High removal ratio ({:.0}%): review kept segments to confirm no key speech was dropped.",
            stats.saved_ratio * 100.0
        ));
    }

    let captions = build_captions(
        &tokens,
        &kept_segments,
        req.caption_preset,
        rules.max_caption_chars,
    );

    // Subtitle QC checks: reading speed (CPS) & flash-cue guard.
    let mut fast_cues = 0usize;
    let mut flash_cues = 0usize;
    for cue in &captions {
        let dur_ms = cue.out_end_ms.saturating_sub(cue.out_start_ms);
        if dur_ms < MIN_COMFORTABLE_CUE_MS {
            flash_cues += 1;
        }
        if dur_ms > 0 {
            let cps = visual_units(&cue.text) / (dur_ms as f32 / 1000.0);
            let limit = if contains_cjk(&cue.text) {
                MAX_CJK_CPS
            } else {
                MAX_LATIN_CPS
            };
            if cps > limit {
                fast_cues += 1;
            }
        }
    }
    if fast_cues > 0 {
        stats.warnings.push(format!(
            "{fast_cues} subtitle cue(s) exceed comfortable reading speed; consider shorter lines or slower pacing."
        ));
    }
    if flash_cues > 0 {
        stats.warnings.push(format!(
            "{flash_cues} subtitle cue(s) are shorter than {MIN_COMFORTABLE_CUE_MS}ms."
        ));
    }

    EditPlan {
        plan_id: plan_id.into(),
        version,
        style: req.style,
        aspect_ratio: req.aspect_ratio,
        caption_preset: req.caption_preset,
        safe_zone: SafeZone::for_aspect(req.aspect_ratio),
        target_lufs: rules.target_lufs,
        probe: probe.clone(),
        tokens,
        kept_segments,
        captions,
        stats,
    }
}

#[cfg(test)]
#[path = "planner_vad_tests.rs"]
mod vad_tests;
