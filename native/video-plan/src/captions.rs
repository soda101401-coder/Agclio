use crate::breaks::{apart, contains_cjk, split_phrases, visual_units};
use crate::model::{CaptionEvent, CaptionPreset, KeptSegment, Token};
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
    if visual_units(trimmed) <= limit {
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

    let mut lines: Vec<String> = Vec::new();
    let mut current = String::new();
    let mut current_units = 0.0f32;

    for piece in pieces {
        let piece_units = visual_units(&piece);
        if !current.is_empty() && current_units + piece_units > limit {
            lines.push(current.trim().to_owned());
            current = piece;
            current_units = piece_units;
        } else {
            current.push_str(&piece);
            current_units += piece_units;
        }
    }
    if !current.trim().is_empty() {
        lines.push(current.trim().to_owned());
    }
    if lines.is_empty() {
        vec![trimmed.to_owned()]
    } else {
        lines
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
            let prev_cjk = out.chars().last().map(|c| contains_cjk(&c.to_string())).unwrap_or(false);
            let curr_cjk = piece.chars().next().map(|c| contains_cjk(&c.to_string())).unwrap_or(false);
            if !prev_cjk && !curr_cjk && !piece.starts_with([',', '.', '!', '?', ';', ':']) {
                out.push(' ');
            }
        }
        out.push_str(piece);
    }
    out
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
    let kept: Vec<&Token> = tokens.iter().filter(|t| !t.deleted).collect();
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
        events.push(CaptionEvent {
            index: events.len() + 1,
            out_start_ms: out_start,
            out_end_ms: out_end,
            text,
            lines,
            token_ids,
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
