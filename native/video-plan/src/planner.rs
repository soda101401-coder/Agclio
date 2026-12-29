use std::collections::{BTreeMap, BTreeSet};

mod subtitle_plan;
use crate::model::{
    AssetKind, AudioTrackClip, AudioTrackRole, ClipEditOp, ClipTransition, CropFitMode, EditPlan,
    EditRequest, KeptSegment, MediaAsset, MediaProbe, OverlayItem, OverlayKind, PipTrackItem,
    PlanStats, SafeZone, Token, TokenKind, Transcript, TransformKeyframe, TransitionKind,
    PRIMARY_ASSET_ID,
};
use crate::rules::{
    is_filler_token, is_retake_cue, is_sentence_end, match_multi_token_filler,
    match_multi_token_retake, normalize_token, StyleRules,
};
use crate::timeline_ranges::{covered_duration, override_spans, RangeAction};

const MAX_RETAKE_LOOKBACK_TOKENS: usize = 32;
const MAX_RETAKE_LOOKBACK_MS: u64 = 12_000;
const RETAKE_SENTENCE_PAUSE_MS: u64 = 1_500;
const EYE_LINE_FOCUS_Y: f32 = 0.38;
const LARGE_CUT_PUNCH_MS: u64 = 1_000;
const DEFAULT_IMAGE_DURATION_MS: u64 = 3_000;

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
    build_plan_with_assets(plan_id, version, probe, &[], transcript, req)
}

/// Deterministically compiles a multi-asset project `(primary probe, extra assets, transcript, request)`
/// into an immutable versioned `EditPlan`.
pub fn build_plan_with_assets(
    plan_id: impl Into<String>,
    version: u32,
    probe: &MediaProbe,
    extra_assets: &[MediaAsset],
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

    let mut assets = Vec::with_capacity(1 + extra_assets.len());
    let mut asset_map: BTreeMap<String, MediaAsset> = BTreeMap::new();
    let primary_asset = MediaAsset::primary(probe);
    asset_map.insert(PRIMARY_ASSET_ID.to_owned(), primary_asset.clone());
    assets.push(primary_asset);
    for asset in extra_assets {
        let id = asset.asset_id.trim();
        if id.is_empty() || id == PRIMARY_ASSET_ID || asset_map.contains_key(id) {
            continue;
        }
        let mut normalized_asset = asset.clone();
        normalized_asset.asset_id = id.to_owned();
        asset_map.insert(id.to_owned(), normalized_asset.clone());
        assets.push(normalized_asset);
    }

    let manual_cuts: BTreeSet<usize> = req.cut_token_ids.iter().copied().collect();
    let manual_restores: BTreeSet<usize> = req.restore_token_ids.iter().copied().collect();
    let voiceover_clip = req
        .audio_tracks
        .iter()
        .find(|t| t.role == AudioTrackRole::Voiceover && t.volume > 0.01);
    let has_continuous_voiceover = voiceover_clip.is_some();

    // Step 1: Sort tokens and classify fillers / retake cues (single & multi-token) BEFORE
    // subtitle term replacements so user typo fixes never trigger accidental deletions.
    let mut tokens: Vec<Token> = transcript.tokens.clone();
    // All edit coordinates are on the actual media timeline. When an uncut external voiceover
    // drives narration, allow token timestamps up to the voiceover asset duration.
    let vo_max_dur = voiceover_clip
        .and_then(|c| {
            c.src_end_ms
                .or_else(|| asset_map.get(c.asset_id.as_str()).map(|a| a.probe.duration_ms))
        })
        .unwrap_or(0);
    let max_dur = probe.duration_ms.max(vo_max_dur);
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

    let auto_cut_speech = !has_continuous_voiceover;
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
                if auto_cut_speech && req.remove_fillers {
                    tokens[k].deleted = true;
                    tokens[k].reason = Some("filler".to_owned());
                }
            }
            idx += span_len;
            continue;
        }
        if is_filler_token(&tokens[idx].text) {
            tokens[idx].kind = TokenKind::Filler;
            if auto_cut_speech && req.remove_fillers {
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
    if auto_cut_speech && req.remove_retakes {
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
    let has_speech = auto_cut_speech
        && tokens
            .iter()
            .any(|t| t.kind != TokenKind::Silence && !t.deleted && t.end_ms > t.start_ms);
    let auto_silence: BTreeSet<usize> = if req.remove_pauses && has_speech {
        tokens
            .iter()
            .enumerate()
            .filter_map(|(i, t)| {
                let duration = t.end_ms.saturating_sub(t.start_ms);
                (t.kind == TokenKind::Silence
                    && !t.deleted
                    && !manual_restores.contains(&t.id)
                    && duration > rules.pause_cut_ms
                    && duration.saturating_sub(rules.mid_sentence_beat_ms)
                        >= rules.min_cut_worth_ms)
                    .then_some(i)
            })
            .collect()
    } else {
        BTreeSet::new()
    };

    // An external voiceover has its own audio/caption clock. Its words and
    // gaps must not decide which frames to keep from the primary video.
    let kept_indices: Vec<usize> = if has_continuous_voiceover {
        Vec::new()
    } else {
        tokens
            .iter()
            .enumerate()
            .filter_map(|(idx, t)| {
                (!t.deleted && t.end_ms > t.start_ms && !auto_silence.contains(&idx)).then_some(idx)
            })
            .collect()
    };

    let mut spans: Vec<RawSpan> = Vec::new();
    for (pos, &tok_idx) in kept_indices.iter().enumerate() {
        let tok = &tokens[tok_idx];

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
                    let tail_beat = (target_beat * 3) / 5;
                    let head_beat = target_beat - tail_beat;
                    let last = spans.last_mut().expect("spans non-empty");
                    let new_prev_end = prev_tok
                        .end_ms
                        .saturating_add(tail_beat)
                        .min(tok.start_ms)
                        .min(max_dur);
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

    // Step 5: Active anti-flicker pass (`min_kept_island_ms`), capped by `max_bridge_gap_ms`.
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

    let no_timed_tokens = !tokens.iter().any(|t| t.end_ms > t.start_ms);
    let mut source_spans: Vec<(u64, u64)> = merged
        .into_iter()
        .map(|s| (s.src_start_ms, s.src_end_ms))
        .collect();
    if source_spans.is_empty()
        && (has_continuous_voiceover || no_timed_tokens)
        && probe.duration_ms > 0
    {
        source_spans.push((0, probe.duration_ms));
    }
    let (source_spans, range_cuts) =
        override_spans(source_spans, &req.range_edits, probe.duration_ms);
    stats.manual_range_cuts = range_cuts;

    // Step 6: Assign continuous output timeline offsets, cooldown-gated punch-in, and clamped audio fade.
    let mut kept_segments = Vec::with_capacity(source_spans.len());
    let mut out_cursor = 0u64;
    let punch_scale = rules.punch_in_scale.clamp(1.0, 1.20);
    let enable_punch = req.punch_in && punch_scale > 1.01;
    let mut zoomed_in = false;
    let mut last_toggle_out_ms = 0u64;
    let mut prev_src_end_ms: Option<u64> = None;

    for &(src_start, src_end) in &source_spans {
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
        let audio_fade_ms = if no_timed_tokens && req.range_edits.is_empty() {
            0
        } else {
            (rules.audio_fade_ms as u64).min(dur / 2) as u32
        };

        kept_segments.push(KeptSegment {
            index: kept_segments.len(),
            asset_id: PRIMARY_ASSET_ID.to_owned(),
            src_start_ms: src_start,
            src_end_ms: src_end,
            out_start_ms: out_cursor,
            out_end_ms: out_cursor + dur,
            scale,
            focus_x: 0.5,
            focus_y: EYE_LINE_FOCUS_Y,
            audio_fade_ms,
            speed: 1.0,
            speed_changes: Vec::new(),
            volume: 1.0,
            muted: false,
            rotation_degrees: 0,
            flip_horizontal: false,
            flip_vertical: false,
            color_grade: None,
            transition_in: None,
            transition_out: None,
            audio_detached: false,
            crop_rect: None,
            crop_fit_mode: CropFitMode::Fill,
            mask: None,
            effects: Vec::new(),
            keyframes: Vec::new(),
        });
        out_cursor += dur;
        prev_src_end_ms = Some(src_end);
    }

    // Mark only actual cuts after anti-flicker merging.
    for idx in auto_silence {
        let token = &mut tokens[idx];
        let first = kept_segments.partition_point(|s| s.src_end_ms <= token.start_ms);
        let kept_ms: u64 = kept_segments[first..]
            .iter()
            .take_while(|s| s.src_start_ms < token.end_ms)
            .map(|s| {
                s.src_end_ms
                    .min(token.end_ms)
                    .saturating_sub(s.src_start_ms.max(token.start_ms))
            })
            .sum();
        if token
            .end_ms
            .saturating_sub(token.start_ms)
            .saturating_sub(kept_ms)
            >= rules.min_cut_worth_ms
        {
            token.deleted = true;
            token.reason = Some("pause".to_owned());
            if kept_indices.first().is_some_and(|first| idx < *first)
                || kept_indices.last().is_some_and(|last| idx > *last)
            {
                stats.pause_cuts += 1;
            }
        }
    }

    if !req.range_edits.is_empty() {
        for tok in &mut tokens {
            if tok.start_ms >= tok.end_ms {
                continue;
            }
            let relevant = req
                .range_edits
                .iter()
                .any(|r| r.start_ms < tok.end_ms && tok.start_ms < r.end_ms);
            if !relevant {
                continue;
            }
            let kept = covered_duration(tok.start_ms, tok.end_ms, &source_spans);
            let duration = tok.end_ms - tok.start_ms;
            if kept == 0 {
                tok.deleted = true;
                tok.reason = Some("user_time_cut".into());
            } else if kept < duration {
                tok.deleted = false;
                tok.reason = Some("partial_range_cut".into());
            } else if req.range_edits.iter().any(|r| {
                r.action == RangeAction::Restore && r.start_ms < tok.end_ms && tok.start_ms < r.end_ms
            }) {
                tok.deleted = false;
                tok.reason = Some("user_time_restore".into());
            }
        }
    }

    // Step 7: Compile multi-clip, B-roll, speed, color, transform, and transition operations.
    let mut detached_audio: Vec<AudioTrackClip> = Vec::new();
    if !req.clip_ops.is_empty() {
        apply_clip_ops(
            &mut kept_segments,
            &mut detached_audio,
            &asset_map,
            &req.clip_ops,
            &mut stats.warnings,
        );
    }
    out_cursor = recompute_timeline(&mut kept_segments);

    // Step 8: Resolve independent audio tracks (BGM / voiceover / SFX + detached B-roll voice)
    // and timed visual overlays.
    let mut audio_tracks = normalize_audio_tracks(&req.audio_tracks, &asset_map, out_cursor, &mut stats.warnings);
    audio_tracks.extend(detached_audio);
    let ducking = req.ducking.clamped();
    // Resolve word anchors BEFORE normalization so anchored items without fallback timestamps
    // are not dropped and their keyframes / PiP source windows normalize to the resolved span.
    let mut raw_overlays = req.overlays.clone();
    let mut raw_pips = req.pip_tracks.clone();
    crate::anchors::resolve_word_anchors(
        &tokens,
        &kept_segments,
        &mut audio_tracks,
        &mut raw_overlays,
        &mut raw_pips,
        out_cursor,
        &mut stats.warnings,
    );
    let mut overlays = normalize_overlays(&raw_overlays, &asset_map, out_cursor, &mut stats.warnings);
    if let Some(layout) = req.caption_style.as_ref().and_then(|style| style.layout) {
        layout.position_titles(&mut overlays);
    }
    let pip_tracks = normalize_pip_tracks(&raw_pips, &asset_map, out_cursor, &mut stats.warnings);

    stats.output_duration_ms = out_cursor;
    stats.saved_ms = stats.source_duration_ms.saturating_sub(out_cursor);
    stats.saved_ratio = if stats.source_duration_ms > 0 {
        (stats.saved_ms as f32 / stats.source_duration_ms as f32).clamp(0.0, 1.0)
    } else {
        0.0
    };
    stats.segment_count = kept_segments.len();
    stats.asset_count = assets.len();
    stats.audio_track_count = audio_tracks.len();
    stats.overlay_count = overlays.len();
    stats.pip_track_count = pip_tracks.len();

    if stats.saved_ratio > 0.45 && stats.source_duration_ms >= 5_000 {
        stats.warnings.push(format!(
            "High removal ratio ({:.0}%): review kept segments to confirm no key speech was dropped.",
            stats.saved_ratio * 100.0
        ));
    }

    let captions = subtitle_plan::build(&tokens, &kept_segments, &audio_tracks, req, rules.max_caption_chars, &mut stats);

    EditPlan {
        plan_id: plan_id.into(),
        version,
        style: req.style,
        aspect_ratio: req.aspect_ratio,
        caption_preset: req.caption_preset,
        safe_zone: SafeZone::for_aspect(req.aspect_ratio),
        target_lufs: rules.target_lufs,
        probe: probe.clone(),
        assets,
        tokens,
        kept_segments,
        audio_tracks,
        ducking,
        voice_denoise: req.voice_denoise,
        voice_denoise_strength: req.voice_denoise_strength.clamp(0.0, 1.0),
        overlays,
        short_form_preset: req.short_form_preset,
        pip_tracks,
        caption_font_id: req.caption_font_id.clone(),
        apply_font_to_titles: req.apply_font_to_titles,
        caption_style: req.caption_style.clone().map(crate::model::CaptionStyleConfig::clamped),
        show_bilingual_captions: req.show_bilingual_captions,
        captions,
        stats,
    }
}

fn clamp_transition(tr: Option<ClipTransition>) -> Option<ClipTransition> {
    tr.and_then(|t| {
        if t.kind == TransitionKind::None || t.duration_ms == 0 {
            None
        } else {
            Some(ClipTransition {
                kind: t.kind,
                duration_ms: t.duration_ms.clamp(50, 2_000),
            })
        }
    })
}

fn recompute_timeline(segments: &mut [KeptSegment]) -> u64 {
    let mut cursor = 0u64;
    for (idx, seg) in segments.iter_mut().enumerate() {
        seg.index = idx;
        seg.speed = seg.speed.clamp(0.25, 4.0);
        seg.volume = seg.volume.clamp(0.0, 2.0);
        let raw_dur = seg.src_end_ms.saturating_sub(seg.src_start_ms);
        let out_dur = (seg.output_at_source(seg.src_end_ms) - seg.out_start_ms)
            .max(u64::from(raw_dur > 0));
        seg.out_start_ms = cursor;
        seg.out_end_ms = cursor + out_dur;
        cursor += out_dur;
    }
    cursor
}

fn split_segment_at_out_offset(
    seg: &KeptSegment,
    offset_ms: u64,
) -> Option<(KeptSegment, KeptSegment)> {
    let out_dur = seg.out_end_ms.saturating_sub(seg.out_start_ms);
    if offset_ms == 0 || offset_ms >= out_dur {
        return None;
    }
    let raw_dur = seg.src_end_ms.saturating_sub(seg.src_start_ms);
    let split_src = seg.source_at_output(seg.out_start_ms + offset_ms)
        .clamp(seg.src_start_ms + 1, seg.src_start_ms + raw_dur.saturating_sub(1).max(1));
    if split_src <= seg.src_start_ms || split_src >= seg.src_end_ms {
        return None;
    }

    let mut left = seg.clone();
    left.src_end_ms = split_src;
    left.trim_speed();
    left.out_end_ms = seg.out_start_ms + offset_ms;
    left.transition_out = None;

    let mut right = seg.clone();
    right.src_start_ms = split_src;
    right.trim_speed();
    right.out_start_ms = left.out_end_ms;
    right.transition_in = None;

    Some((left, right))
}

fn apply_clip_ops(
    segments: &mut Vec<KeptSegment>,
    detached_audio: &mut Vec<AudioTrackClip>,
    assets: &BTreeMap<String, MediaAsset>,
    ops: &[ClipEditOp],
    warnings: &mut Vec<String>,
) {
    let mut detached_counter = 0usize;
    for op in ops {
        let total_out = recompute_timeline(segments);
        match op {
            ClipEditOp::AppendClip {
                asset_id,
                src_start_ms,
                src_end_ms,
                speed,
                volume,
                muted,
                color_grade,
                transition_in,
                transition_out,
            } => {
                let Some(asset) = assets.get(asset_id.as_str()) else {
                    warnings.push(format!("Ignored append_clip for unknown assetId '{asset_id}'."));
                    continue;
                };
                if asset.kind == AssetKind::Audio {
                    warnings.push(format!("Ignored append_clip for audio-only asset '{asset_id}'; use audioTracks instead."));
                    continue;
                }
                let max_src = if asset.kind == AssetKind::Image && asset.probe.duration_ms == 0 {
                    src_end_ms.unwrap_or(DEFAULT_IMAGE_DURATION_MS).max(200)
                } else {
                    asset.probe.duration_ms
                };
                let start = (*src_start_ms).min(max_src);
                let end = src_end_ms.unwrap_or(max_src).clamp(start, max_src);
                if end <= start {
                    warnings.push(format!("Ignored empty append_clip range for asset '{asset_id}'."));
                    continue;
                }
                segments.push(KeptSegment {
                    index: segments.len(),
                    asset_id: asset.asset_id.clone(),
                    src_start_ms: start,
                    src_end_ms: end,
                    out_start_ms: total_out,
                    out_end_ms: total_out + (end - start),
                    scale: 1.0,
                    focus_x: 0.5,
                    focus_y: EYE_LINE_FOCUS_Y,
                    audio_fade_ms: 24,
                    speed: speed.clamp(0.25, 4.0),
                    speed_changes: Vec::new(),
                    volume: volume.clamp(0.0, 2.0),
                    muted: *muted || !asset.probe.has_audio,
                    rotation_degrees: 0,
            flip_horizontal: false,
            flip_vertical: false,
                    color_grade: color_grade.clone().filter(|g| !g.is_identity()),
                    transition_in: clamp_transition(*transition_in),
                    transition_out: clamp_transition(*transition_out),
                    audio_detached: false,
                    crop_rect: None,
                    crop_fit_mode: CropFitMode::Fill,
                    mask: None,
                    effects: Vec::new(),
                    keyframes: Vec::new(),
                });
            }
            ClipEditOp::InsertBroll {
                asset_id,
                out_start_ms,
                out_end_ms,
                src_start_ms,
                src_end_ms,
                keep_primary_audio,
                transition_in,
                transition_out,
            } => {
                let Some(asset) = assets.get(asset_id.as_str()) else {
                    warnings.push(format!("Ignored insert_broll for unknown assetId '{asset_id}'."));
                    continue;
                };
                if asset.kind == AssetKind::Audio {
                    warnings.push(format!("Ignored insert_broll for audio-only asset '{asset_id}'."));
                    continue;
                }
                let win_start = (*out_start_ms).min(total_out);
                let win_end = (*out_end_ms).min(total_out);
                if win_end <= win_start {
                    warnings.push("Ignored insert_broll with empty or out-of-range output window.".to_owned());
                    continue;
                }
                let window_ms = win_end - win_start;
                let max_src = if asset.kind == AssetKind::Image && asset.probe.duration_ms == 0 {
                    src_end_ms.unwrap_or(window_ms).max(window_ms)
                } else {
                    asset.probe.duration_ms
                };
                let broll_src_start = (*src_start_ms).min(max_src);
                let requested_end = src_end_ms
                    .unwrap_or_else(|| broll_src_start.saturating_add(window_ms))
                    .min(max_src);
                if requested_end <= broll_src_start {
                    warnings.push(format!("Ignored insert_broll with empty source window for asset '{asset_id}'."));
                    continue;
                }
                let avail_src = requested_end - broll_src_start;
                let (final_src_end, broll_speed) = if asset.kind == AssetKind::Image {
                    (broll_src_start + window_ms, 1.0f32)
                } else if avail_src >= window_ms {
                    (broll_src_start + window_ms, 1.0f32)
                } else {
                    // Gently slow B-roll so Track 0 output timeline duration stays locked to primary audio.
                    let ratio = (avail_src as f32 / window_ms as f32).clamp(0.25, 1.0);
                    (requested_end, ratio)
                };

                let mut next_segments = Vec::with_capacity(segments.len() + 2);
                let mut inserted = false;
                for seg in segments.iter() {
                    if seg.out_end_ms <= win_start || seg.out_start_ms >= win_end {
                        next_segments.push(seg.clone());
                        continue;
                    }
                    // Optional left piece before `win_start`
                    let mut mid = seg.clone();
                    if win_start > seg.out_start_ms {
                        if let Some((left, right)) =
                            split_segment_at_out_offset(seg, win_start - seg.out_start_ms)
                        {
                            next_segments.push(left);
                            mid = right;
                            mid.out_start_ms = win_start;
                        }
                    }
                    // Optional right piece after `win_end`
                    let mut trailing = None;
                    if win_end < mid.out_end_ms {
                        if let Some((covered, right)) =
                            split_segment_at_out_offset(&mid, win_end - mid.out_start_ms)
                        {
                            mid = covered;
                            mid.out_end_ms = win_end;
                            trailing = Some(right);
                        }
                    }
                    if *keep_primary_audio && !mid.muted {
                        detached_counter += 1;
                        detached_audio.push(AudioTrackClip {
                            clip_id: format!("detached_voice_{detached_counter}"),
                            asset_id: mid.asset_id.clone(),
                            role: AudioTrackRole::DetachedVoice,
                            src_start_ms: mid.src_start_ms,
                            src_end_ms: Some(mid.src_end_ms),
                            out_start_ms: mid.out_start_ms,
                            out_end_ms: Some(mid.out_end_ms),
                            volume: mid.volume,
                            looping: false,
                            fade_in_ms: 20,
                            fade_out_ms: 20,
                            duck_under_speech: false,
                            word_anchor: None,
                        });
                    }
                    if !inserted {
                        inserted = true;
                        next_segments.push(KeptSegment {
                            index: 0,
                            asset_id: asset.asset_id.clone(),
                            src_start_ms: broll_src_start,
                            src_end_ms: final_src_end,
                            out_start_ms: win_start,
                            out_end_ms: win_end,
                            scale: 1.0,
                            focus_x: 0.5,
                            focus_y: EYE_LINE_FOCUS_Y,
                            audio_fade_ms: 24,
                            speed: broll_speed,
                            speed_changes: Vec::new(),
                            volume: if *keep_primary_audio { 0.0 } else { 1.0 },
                            muted: *keep_primary_audio || !asset.probe.has_audio,
                            rotation_degrees: 0,
            flip_horizontal: false,
            flip_vertical: false,
                            color_grade: None,
                            transition_in: clamp_transition(*transition_in),
                            transition_out: clamp_transition(*transition_out),
                            audio_detached: *keep_primary_audio,
                            crop_rect: None,
                            crop_fit_mode: CropFitMode::Fill,
                            mask: None,
                            effects: Vec::new(),
                            keyframes: Vec::new(),
                        });
                    }
                    if let Some(right) = trailing {
                        next_segments.push(right);
                    }
                }
                *segments = next_segments;
            }
            ClipEditOp::SetSpeedRange(range) => {
                if let Err(reason) = range.apply(segments, assets) {
                    warnings.push(format!("Ignored set_speed_range: {reason}"));
                }
            }
            ClipEditOp::SetSpeedCurve(curve) => {
                if let Err(reason) = curve.apply(segments, assets) {
                    warnings.push(format!("Ignored set_speed_curve: {reason}"));
                }
            }
            ClipEditOp::SetClipSpeed {
                segment_index,
                speed,
            } => {
                let clamped = speed.clamp(0.25, 4.0);
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            seg.speed = clamped;
                            seg.speed_changes.clear();
                        } else {
                            warnings.push(format!("Ignored set_clip_speed for out-of-range segmentIndex {idx}."));
                        }
                    }
                    None => {
                        for seg in segments.iter_mut() {
                            seg.speed = clamped;
                            seg.speed_changes.clear();
                        }
                    }
                }
            }
            ClipEditOp::SetClipAudio {
                segment_index,
                volume,
                muted,
            } => {
                let apply = |seg: &mut KeptSegment| {
                    if let Some(v) = volume {
                        seg.volume = v.clamp(0.0, 2.0);
                    }
                    if let Some(m) = muted {
                        seg.muted = *m;
                    }
                };
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            apply(seg);
                        }
                    }
                    None => segments.iter_mut().for_each(apply),
                }
            }
            ClipEditOp::SetClipColor {
                segment_index,
                color_grade,
            } => {
                let grade = color_grade.clone().filter(|g| !g.is_identity());
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            seg.color_grade = grade;
                        }
                    }
                    None => {
                        for seg in segments.iter_mut() {
                            seg.color_grade = grade.clone();
                        }
                    }
                }
            }
            ClipEditOp::SetClipTransform {
                segment_index,
                scale,
                focus_x,
                focus_y,
                rotation_degrees,
                flip_horizontal,
                flip_vertical,
            } => {
                let apply = |seg: &mut KeptSegment| {
                    if let Some(s) = scale {
                        seg.scale = s.clamp(0.5, 3.0);
                    }
                    if let Some(fx) = focus_x {
                        seg.focus_x = fx.clamp(0.0, 1.0);
                    }
                    if let Some(fy) = focus_y {
                        seg.focus_y = fy.clamp(0.0, 1.0);
                    }
                    if let Some(rot) = rotation_degrees {
                        seg.rotation_degrees = ((rot % 360) + 360) % 360;
                    }
                    if let Some(fh) = flip_horizontal {
                        seg.flip_horizontal = *fh;
                    }
                    if let Some(fv) = flip_vertical {
                        seg.flip_vertical = *fv;
                    }
                };
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            apply(seg);
                        }
                    }
                    None => segments.iter_mut().for_each(apply),
                }
            }
            ClipEditOp::SetClipTransition {
                segment_index,
                transition_in,
                transition_out,
            } => {
                let t_in = clamp_transition(*transition_in);
                let t_out = clamp_transition(*transition_out);
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            if transition_in.is_some() {
                                seg.transition_in = t_in;
                            }
                            if transition_out.is_some() {
                                seg.transition_out = t_out;
                            }
                        }
                    }
                    None => {
                        for seg in segments.iter_mut() {
                            if transition_in.is_some() {
                                seg.transition_in = t_in;
                            }
                            if transition_out.is_some() {
                                seg.transition_out = t_out;
                            }
                        }
                    }
                }
            }
            ClipEditOp::SplitSegment {
                segment_index,
                offset_ms,
            } => {
                if let Some(seg) = segments.get(*segment_index) {
                    if let Some((left, right)) = split_segment_at_out_offset(seg, *offset_ms) {
                        segments.splice(*segment_index..=*segment_index, [left, right]);
                    } else {
                        warnings.push(format!("Ignored split_segment at invalid offset {offset_ms}ms on segment {segment_index}."));
                    }
                }
            }
            ClipEditOp::DeleteSegment { segment_index } => {
                if *segment_index < segments.len() && segments.len() > 1 {
                    segments.remove(*segment_index);
                } else {
                    warnings.push(format!("Ignored delete_segment for segmentIndex {segment_index} (out of range or last segment)."));
                }
            }
            ClipEditOp::ReorderSegments { order } => {
                let n = segments.len();
                let valid = order.len() == n
                    && order.iter().all(|&i| i < n)
                    && order.iter().copied().collect::<BTreeSet<_>>().len() == n;
                if valid {
                    let snapshot = segments.clone();
                    *segments = order.iter().map(|&i| snapshot[i].clone()).collect();
                } else {
                    warnings.push("Ignored reorder_segments because index permutation was invalid.".to_owned());
                }
            }
            ClipEditOp::SetClipCrop {
                segment_index,
                crop_rect,
                crop_fit_mode,
            } => {
                let normalized_crop = crop_rect.and_then(|c| c.normalized());
                let apply = |seg: &mut KeptSegment| {
                    seg.crop_rect = normalized_crop;
                    if let Some(mode) = crop_fit_mode {
                        seg.crop_fit_mode = *mode;
                    }
                };
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            apply(seg);
                        } else {
                            warnings.push(format!("Ignored set_clip_crop for out-of-range segmentIndex {idx}."));
                        }
                    }
                    None => segments.iter_mut().for_each(apply),
                }
            }
            ClipEditOp::SetClipMask {
                segment_index,
                mask,
            } => {
                let normalized_mask = mask.and_then(|m| m.normalized());
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            seg.mask = normalized_mask;
                        } else {
                            warnings.push(format!("Ignored set_clip_mask for out-of-range segmentIndex {idx}."));
                        }
                    }
                    None => {
                        for seg in segments.iter_mut() {
                            seg.mask = normalized_mask;
                        }
                    }
                }
            }
            ClipEditOp::SetClipEffects {
                segment_index,
                effects,
            } => {
                let clamped: Vec<_> = effects.iter().copied().map(|e| e.clamped()).collect();
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            seg.effects = clamped;
                        } else {
                            warnings.push(format!("Ignored set_clip_effects for out-of-range segmentIndex {idx}."));
                        }
                    }
                    None => {
                        for seg in segments.iter_mut() {
                            seg.effects = clamped.clone();
                        }
                    }
                }
            }
            ClipEditOp::AssembleTimeline {
                clips,
                mute_video_audio,
            } => {
                if clips.is_empty() {
                    warnings.push("Ignored assemble_timeline with empty clips list.".to_owned());
                    continue;
                }
                let mut rebuilt = Vec::with_capacity(clips.len());
                let mut cursor = 0u64;
                for clip in clips {
                    let Some(asset) = assets.get(clip.asset_id.as_str()) else {
                        warnings.push(format!(
                            "Ignored assemble_timeline clip for unknown assetId '{}'.",
                            clip.asset_id
                        ));
                        continue;
                    };
                    if asset.kind == AssetKind::Audio {
                        warnings.push(format!(
                            "Ignored assemble_timeline clip for audio-only asset '{}'.",
                            clip.asset_id
                        ));
                        continue;
                    }
                    let target_ms = clip.target_duration_ms.unwrap_or(0);
                    let max_src = if asset.kind == AssetKind::Image && asset.probe.duration_ms == 0 {
                        clip.src_end_ms.unwrap_or(target_ms.max(2_000))
                    } else {
                        asset.probe.duration_ms
                    };
                    let src_start = clip.src_start_ms.min(max_src);
                    let req_end = clip
                        .src_end_ms
                        .unwrap_or_else(|| {
                            if target_ms > 0 {
                                src_start.saturating_add(target_ms)
                            } else {
                                max_src
                            }
                        })
                        .min(max_src);
                    let avail_src = req_end.saturating_sub(src_start);
                    if avail_src == 0 && asset.kind != AssetKind::Image {
                        warnings.push(format!(
                            "Ignored assemble_timeline clip with empty source window for '{}'.",
                            clip.asset_id
                        ));
                        continue;
                    }
                    let (final_src_end, speed, out_dur) = if asset.kind == AssetKind::Image {
                        let d = target_ms.max(avail_src).max(1_000);
                        (src_start + d, 1.0f32, d)
                    } else if target_ms > 0 {
                        if avail_src >= target_ms {
                            (src_start + target_ms, 1.0f32, target_ms)
                        } else {
                            let ratio = (avail_src as f32 / target_ms as f32).clamp(0.25, 1.0);
                            let dur = ((avail_src as f64) / (ratio as f64)).round().max(1.0) as u64;
                            (req_end, ratio, dur)
                        }
                    } else {
                        (req_end, 1.0f32, avail_src)
                    };
                    let muted = *mute_video_audio || !clip.keep_audio;
                    let push_seg = |rebuilt: &mut Vec<KeptSegment>,
                                    cursor: &mut u64,
                                    seg_src_end: u64,
                                    seg_speed: f32,
                                    seg_dur: u64,
                                    is_first: bool| {
                        let out_end = cursor.saturating_add(seg_dur);
                        rebuilt.push(KeptSegment {
                            index: rebuilt.len(),
                            asset_id: clip.asset_id.clone(),
                            src_start_ms: src_start,
                            src_end_ms: seg_src_end,
                            out_start_ms: *cursor,
                            out_end_ms: out_end,
                            scale: 1.0,
                            focus_x: 0.5,
                            focus_y: 0.38,
                            rotation_degrees: 0,
            flip_horizontal: false,
            flip_vertical: false,
                            speed: seg_speed,
                            speed_changes: Vec::new(),
                            volume: if muted { 0.0 } else { 1.0 },
                            muted,
                            audio_detached: false,
                            color_grade: None,
                            transition_in: if is_first {
                                clip.transition_in.filter(|t| t.kind != TransitionKind::None)
                            } else {
                                None
                            },
                            transition_out: None,
                            audio_fade_ms: 0,
                            crop_rect: clip.crop_rect.and_then(|c| c.normalized()),
                            crop_fit_mode: clip.crop_fit_mode,
                            mask: None,
                            effects: if is_first {
                                clip.effects.iter().copied().map(|e| e.clamped()).collect()
                            } else {
                                Vec::new()
                            },
                            keyframes: Vec::new(),
                        });
                        *cursor = out_end;
                    };
                    push_seg(&mut rebuilt, &mut cursor, final_src_end, speed, out_dur, true);
                    // Keep audio-driven timeline locked to target_ms when even 0.25x slow-mo falls short.
                    if asset.kind != AssetKind::Image && target_ms > 0 && out_dur < target_ms {
                        let mut remaining = target_ms.saturating_sub(out_dur);
                        let mut guard = 0usize;
                        while remaining >= 80 && guard < 8 {
                            guard += 1;
                            if avail_src >= remaining {
                                push_seg(&mut rebuilt, &mut cursor, src_start + remaining, 1.0, remaining, false);
                                remaining = 0;
                            } else {
                                let rep_ratio = (avail_src as f32 / remaining as f32).clamp(0.25, 1.0);
                                let rep_dur = ((avail_src as f64) / (rep_ratio as f64)).round().max(1.0) as u64;
                                push_seg(&mut rebuilt, &mut cursor, req_end, rep_ratio, rep_dur, false);
                                remaining = remaining.saturating_sub(rep_dur);
                            }
                        }
                    }
                }
                if !rebuilt.is_empty() {
                    *segments = rebuilt;
                }
            }
            ClipEditOp::SetClipKeyframes {
                segment_index,
                keyframes,
            } => {
                let mut sorted: Vec<TransformKeyframe> =
                    keyframes.iter().copied().map(|k| k.clamped()).collect();
                sorted.sort_by_key(|k| k.time_ms);
                sorted.dedup_by_key(|k| k.time_ms);
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            seg.keyframes = sorted;
                        } else {
                            warnings.push(format!("Ignored set_clip_keyframes for out-of-range segmentIndex {idx}."));
                        }
                    }
                    None => {
                        for seg in segments.iter_mut() {
                            seg.keyframes = sorted.clone();
                        }
                    }
                }
            }
        }
    }
}

fn normalize_audio_tracks(
    tracks: &[AudioTrackClip],
    assets: &BTreeMap<String, MediaAsset>,
    total_out_ms: u64,
    warnings: &mut Vec<String>,
) -> Vec<AudioTrackClip> {
    let mut out = Vec::with_capacity(tracks.len());
    for track in tracks {
        let Some(asset) = assets.get(track.asset_id.as_str()) else {
            warnings.push(format!("Ignored audioTrack '{}' referencing unknown asset '{}'.", track.clip_id, track.asset_id));
            continue;
        };
        let mut normalized = track.clone();
        normalized.volume = normalized.volume.clamp(0.0, 2.0);
        normalized.fade_in_ms = normalized.fade_in_ms.min(5_000);
        normalized.fade_out_ms = normalized.fade_out_ms.min(5_000);
        if asset.probe.duration_ms > 0 {
            normalized.src_start_ms = normalized.src_start_ms.min(asset.probe.duration_ms);
            if let Some(src_end) = normalized.src_end_ms {
                normalized.src_end_ms = Some(src_end.clamp(normalized.src_start_ms, asset.probe.duration_ms));
            }
        }
        if total_out_ms > 0 {
            normalized.out_start_ms = normalized.out_start_ms.min(total_out_ms);
            if let Some(out_end) = normalized.out_end_ms {
                normalized.out_end_ms = Some(out_end.clamp(normalized.out_start_ms, total_out_ms));
            }
        }
        out.push(normalized);
    }
    out
}

fn normalize_keyframes(keyframes: &[TransformKeyframe], max_dur_ms: u64) -> Vec<TransformKeyframe> {
    let mut out: Vec<TransformKeyframe> = keyframes
        .iter()
        .copied()
        .map(|k| {
            let mut c = k.clamped();
            c.time_ms = c.time_ms.min(max_dur_ms);
            c
        })
        .collect();
    out.sort_by_key(|k| k.time_ms);
    out.dedup_by_key(|k| k.time_ms);
    out
}

fn normalize_overlays(
    overlays: &[OverlayItem],
    assets: &BTreeMap<String, MediaAsset>,
    total_out_ms: u64,
    warnings: &mut Vec<String>,
) -> Vec<OverlayItem> {
    let mut out: Vec<OverlayItem> = overlays
        .iter()
        .filter_map(|item| {
            let is_image_overlay = matches!(item.kind, OverlayKind::Sticker | OverlayKind::Image);
            let text = item.text.trim();
            if is_image_overlay {
                let asset_id = item.asset_id.as_deref().map(str::trim).unwrap_or("");
                if asset_id.is_empty() || !assets.contains_key(asset_id) {
                    warnings.push(format!(
                        "Ignored {:?} overlay '{}' referencing unknown asset '{}'.",
                        item.kind, item.overlay_id, asset_id
                    ));
                    return None;
                }
            } else if text.is_empty() {
                return None;
            }
            let start = item.out_start_ms.min(total_out_ms);
            let end = item.out_end_ms.min(total_out_ms);
            if end <= start {
                return None;
            }
            let mut copy = item.clone();
            copy.text = text.to_owned();
            copy.subtitle = copy
                .subtitle
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            copy.out_start_ms = start;
            copy.out_end_ms = end;
            copy.x = copy.x.map(|v| v.clamp(0.0, 1.0));
            copy.y = copy.y.map(|v| v.clamp(0.0, 1.0));
            copy.scale = copy.scale.clamp(0.1, 3.0);
            copy.rotation_degrees = copy.rotation_degrees.clamp(-360.0, 360.0);
            copy.opacity = copy.opacity.clamp(0.0, 1.0);
            copy.mask = copy.mask.and_then(|m| m.normalized());
            copy.keyframes = normalize_keyframes(&copy.keyframes, end - start);
            Some(copy)
        })
        .collect();
    out.sort_by_key(|o| (o.out_start_ms, o.out_end_ms));
    out
}

fn normalize_pip_tracks(
    pips: &[PipTrackItem],
    assets: &BTreeMap<String, MediaAsset>,
    total_out_ms: u64,
    warnings: &mut Vec<String>,
) -> Vec<PipTrackItem> {
    let mut out = Vec::with_capacity(pips.len());
    for pip in pips {
        let Some(asset) = assets.get(pip.asset_id.as_str()) else {
            warnings.push(format!(
                "Ignored pipTrack '{}' referencing unknown asset '{}'.",
                pip.pip_id, pip.asset_id
            ));
            continue;
        };
        if asset.kind == AssetKind::Audio {
            warnings.push(format!(
                "Ignored pipTrack '{}' referencing audio-only asset '{}'.",
                pip.pip_id, pip.asset_id
            ));
            continue;
        }
        let out_start = pip.out_start_ms.min(total_out_ms);
        let out_end = pip.out_end_ms.min(total_out_ms);
        if out_end <= out_start {
            continue;
        }
        let out_dur = out_end - out_start;
        let max_src = if asset.kind == AssetKind::Image && asset.probe.duration_ms == 0 {
            out_dur
        } else {
            asset.probe.duration_ms
        };
        let src_start = pip.src_start_ms.min(max_src);
        let src_end = pip
            .src_end_ms
            .unwrap_or_else(|| src_start.saturating_add(out_dur))
            .clamp(src_start, max_src);
        if src_end <= src_start {
            continue;
        }
        let mut copy = pip.clone();
        copy.src_start_ms = src_start;
        copy.src_end_ms = Some(src_end);
        copy.out_start_ms = out_start;
        copy.out_end_ms = out_end;
        copy.x = copy.x.clamp(0.0, 1.0);
        copy.y = copy.y.clamp(0.0, 1.0);
        copy.scale = copy.scale.clamp(0.1, 1.0);
        copy.rotation_degrees = copy.rotation_degrees.clamp(-360.0, 360.0);
        copy.opacity = copy.opacity.clamp(0.0, 1.0);
        copy.volume = copy.volume.clamp(0.0, 2.0);
        copy.muted = copy.muted || !asset.probe.has_audio;
        copy.crop_rect = copy.crop_rect.and_then(|c| c.normalized());
        copy.mask = copy.mask.and_then(|m| m.normalized());
        copy.keyframes = normalize_keyframes(&copy.keyframes, out_dur);
        out.push(copy);
    }
    out.sort_by_key(|p| (p.out_start_ms, p.out_end_ms));
    out
}

#[cfg(test)]
#[path = "planner_vad_tests.rs"]
mod vad_tests;
