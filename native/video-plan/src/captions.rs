use crate::breaks::{apart, contains_cjk, split_phrases, visual_units};
use crate::model::{CaptionEvent, CaptionPreset, CaptionWordTiming, KeptSegment, Token};
use crate::rules::is_clause_end;

/// Maps a source-timeline timestamp (ms) onto the continuous output timeline (ms).
pub fn map_src_to_out(src_ms: u64, segments: &[KeptSegment]) -> Option<u64> {
    for seg in segments {
        if src_ms >= seg.src_start_ms && src_ms <= seg.src_end_ms {
            return Some(seg.out_start_ms + (src_ms - seg.src_start_ms));
        }
    }
    // Nearest-segment fallback for tokens clipped at a segment edge.
    segments
        .iter()
        .min_by_key(|seg| {
            if src_ms < seg.src_start_ms {
                seg.src_start_ms - src_ms
            } else {
                src_ms.saturating_sub(seg.src_end_ms)
            }
        })
        .map(|seg| {
            let clamped = src_ms.clamp(seg.src_start_ms, seg.src_end_ms);
            seg.out_start_ms + (clamped - seg.src_start_ms)
        })
}

/// Wraps a subtitle string into at most 2 balanced lines using BudouX Chinese phrase
/// segmentation and typographic punctuation prohibition rules.
pub fn wrap_caption_lines(text: &str, max_units_per_line: usize) -> Vec<String> {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return Vec::new();
    }
    let limit = (max_units_per_line.max(6)) as f32;
    let total_units = visual_units(trimmed);
    if total_units <= limit {
        return vec![trimmed.to_owned()];
    }

    let raw_pieces = split_phrases(trimmed);
    let mut pieces = Vec::with_capacity(raw_pieces.len());
    for piece in raw_pieces {
        if visual_units(&piece) > limit {
            pieces.extend(apart(&piece));
        } else {
            pieces.push(piece);
        }
    }

    if pieces.len() <= 1 {
        return vec![trimmed.to_owned()];
    }

    // Find the balanced 2-line split closest to half the total visual width while
    // preferring splits where both lines fit inside `limit`.
    let mut prefix_units = Vec::with_capacity(pieces.len() + 1);
    prefix_units.push(0.0f32);
    for p in &pieces {
        let next = prefix_units.last().copied().unwrap_or(0.0) + visual_units(p);
        prefix_units.push(next);
    }

    let half = total_units / 2.0;
    let mut best_idx = 1usize;
    let mut best_score = f32::INFINITY;

    for split in 1..pieces.len() {
        let left_u = prefix_units[split];
        let right_u = total_units - left_u;
        let overflow = (left_u - limit).max(0.0) + (right_u - limit).max(0.0);
        let imbalance = (left_u - half).abs();
        let score = overflow * 100.0 + imbalance;
        if score < best_score {
            best_score = score;
            best_idx = split;
        }
    }

    let line1 = pieces[..best_idx].concat().trim().to_owned();
    let line2 = pieces[best_idx..].concat().trim().to_owned();
    match (line1.is_empty(), line2.is_empty()) {
        (true, true) => vec![trimmed.to_owned()],
        (false, true) => vec![line1],
        (true, false) => vec![line2],
        (false, false) => vec![line1, line2],
    }
}

/// Strips trailing CJK periods/commas (`。`, `，`, `、`) that clutter short-form mobile captions,
/// while preserving expressive punctuation (`？`, `！`, `…`).
fn strip_trailing_cjk_punct(text: &str) -> String {
    let trimmed = text.trim();
    if contains_cjk(trimmed) {
        trimmed
            .trim_end_matches(['。', '，', '、', ',', '.'])
            .trim()
            .to_owned()
    } else {
        trimmed.to_owned()
    }
}

fn join_tokens_text(tokens: &[&Token]) -> String {
    let mut out = String::new();
    for (idx, tok) in tokens.iter().enumerate() {
        let piece = tok.text.trim();
        if piece.is_empty() {
            continue;
        }
        if idx > 0 {
            let prev_cjk = out
                .chars()
                .last()
                .map(|c| contains_cjk(&c.to_string()))
                .unwrap_or(false);
            let curr_cjk = piece
                .chars()
                .next()
                .map(|c| contains_cjk(&c.to_string()))
                .unwrap_or(false);
            if !prev_cjk && !curr_cjk && !piece.starts_with([',', '.', '!', '?', ';', ':']) {
                out.push(' ');
            }
        }
        out.push_str(piece);
    }
    strip_trailing_cjk_punct(&out)
}

/// Generates output-timeline caption events from kept tokens & kept segments.
pub fn build_captions(
    tokens: &[Token],
    segments: &[KeptSegment],
    preset: CaptionPreset,
    max_units_per_line: usize,
) -> Vec<CaptionEvent> {
    if preset == CaptionPreset::Off || segments.is_empty() {
        return Vec::new();
    }

    let max_cue_units = (max_units_per_line.max(6) * 2) as f32;
    let kept: Vec<&Token> = tokens.iter().filter(|t| !t.deleted && t.reason.as_deref()!=Some("partial_range_cut")).collect();
    if kept.is_empty() {
        return Vec::new();
    }

    let mut events = Vec::new();
    let mut bucket: Vec<&Token> = Vec::new();
    let mut bucket_units = 0.0f32;
    let mut last_out_end: Option<u64> = None;

    let flush = |bucket: &mut Vec<&Token>,
                 events: &mut Vec<CaptionEvent>,
                 segments: &[KeptSegment],
                 max_units_per_line: usize| {
        if bucket.is_empty() {
            return;
        }
        let first = bucket[0];
        let last = bucket[bucket.len() - 1];
        let Some(out_start) = map_src_to_out(first.start_ms, segments) else {
            bucket.clear();
            return;
        };
        let Some(mut out_end) = map_src_to_out(last.end_ms, segments) else {
            bucket.clear();
            return;
        };
        if out_end <= out_start {
            out_end = out_start + 120;
        }
        let text = join_tokens_text(bucket);
        if text.is_empty() {
            bucket.clear();
            return;
        }
        let lines = wrap_caption_lines(&text, max_units_per_line);
        let token_ids = bucket.iter().map(|t| t.id).collect();
        let words = bucket
            .iter()
            .filter_map(|t| {
                let ws = map_src_to_out(t.start_ms, segments)?;
                let we = map_src_to_out(t.end_ms, segments).unwrap_or(ws).max(ws);
                Some(CaptionWordTiming {
                    token_id: t.id,
                    text: t.text.trim().to_owned(),
                    out_start_ms: ws,
                    out_end_ms: we,
                })
            })
            .collect();
        events.push(CaptionEvent {
            index: events.len() + 1,
            out_start_ms: out_start,
            out_end_ms: out_end,
            text,
            lines,
            token_ids,
            words,
        });
        bucket.clear();
    };

    for tok in kept {
        let tok_out_start = map_src_to_out(tok.start_ms, segments);
        let tok_units = visual_units(tok.text.trim());

        let gap_break = match (last_out_end, tok_out_start) {
            (Some(prev_end), Some(curr_start)) => curr_start.saturating_sub(prev_end) > 650,
            _ => false,
        };

        if !bucket.is_empty() && (gap_break || bucket_units + tok_units > max_cue_units) {
            flush(&mut bucket, &mut events, segments, max_units_per_line);
            bucket_units = 0.0;
        }

        bucket.push(tok);
        bucket_units += tok_units;
        last_out_end = map_src_to_out(tok.end_ms, segments);

        if is_clause_end(&tok.text) && bucket_units >= (max_units_per_line as f32 * 0.65) {
            flush(&mut bucket, &mut events, segments, max_units_per_line);
            bucket_units = 0.0;
        }
    }

    flush(&mut bucket, &mut events, segments, max_units_per_line);
    events
}

fn format_srt_timestamp(ms: u64) -> String {
    let hours = ms / 3_600_000;
    let minutes = (ms % 3_600_000) / 60_000;
    let seconds = (ms % 60_000) / 1_000;
    let millis = ms % 1_000;
    format!("{hours:02}:{minutes:02}:{seconds:02},{millis:03}")
}

/// Renders output-timeline captions to standard SubRip (`.srt`) text.
pub fn render_srt(captions: &[CaptionEvent]) -> String {
    let mut out = String::new();
    for (idx, cue) in captions.iter().enumerate() {
        out.push_str(&format!(
            "{}\n{} --> {}\n{}\n\n",
            idx + 1,
            format_srt_timestamp(cue.out_start_ms),
            format_srt_timestamp(cue.out_end_ms),
            cue.lines.join("\n")
        ));
    }
    out
}
