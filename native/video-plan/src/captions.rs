use crate::breaks::{apart, contains_cjk, split_phrases, visual_units};
use crate::model::{
    AudioTrackClip, AudioTrackRole, CaptionEvent, CaptionPreset, CaptionWordTiming, KeptSegment,
    Token, TokenKind, PRIMARY_ASSET_ID,
};
use crate::rules::is_clause_end;

#[derive(Debug, Clone, Copy)]
struct PrimaryTimeSpan<'a> {
    segment: Option<&'a KeptSegment>,
    rates: &'a [crate::speed::SpeedChange],
    src_start_ms: u64,
    src_end_ms: u64,
    out_start_ms: u64,
    out_end_ms: u64,
    speed: f32,
}

impl PrimaryTimeSpan<'_> {
    fn map(&self, src_ms: u64) -> u64 {
        let clamped = src_ms.clamp(self.src_start_ms, self.src_end_ms);
        if let Some(seg) = self.segment {
            return seg.output_at_source(clamped).min(self.out_end_ms);
        }
        if let Some(first) = self.rates.first() {
            let mut cursor = self.src_start_ms;
            let mut speed = first.speed;
            let mut elapsed = 0.0;
            for change in self.rates.iter().skip(1).take_while(|c| c.src_ms < clamped) {
                elapsed += change.src_ms.saturating_sub(cursor) as f64 / speed.clamp(0.25, 4.) as f64;
                cursor = change.src_ms;
                speed = change.speed;
            }
            elapsed += clamped.saturating_sub(cursor) as f64 / speed.clamp(0.25, 4.) as f64;
            return (self.out_start_ms + elapsed.round() as u64).min(self.out_end_ms);
        }
        let speed = self.speed.clamp(0.25, 4.0) as f64;
        let offset = ((clamped - self.src_start_ms) as f64 / speed).round() as u64;
        (self.out_start_ms + offset).min(self.out_end_ms)
    }
}

fn collect_primary_spans<'a>(
    segments: &'a [KeptSegment],
    audio_tracks: &'a [AudioTrackClip],
) -> Vec<PrimaryTimeSpan<'a>> {
    let total_out_ms = segments.iter().map(|s| s.out_end_ms).max().unwrap_or(0);
    let vo_spans: Vec<PrimaryTimeSpan<'a>> = audio_tracks
        .iter()
        .filter(|clip| clip.role == AudioTrackRole::Voiceover && clip.volume > 0.01)
        .filter_map(|clip| {
            let src_end = clip
                .src_end_ms
                .or_else(|| clip.out_end_ms.map(|oe| clip.src_start_ms.saturating_add(oe.saturating_sub(clip.out_start_ms))))
                .unwrap_or_else(|| clip.src_start_ms.saturating_add(total_out_ms));
            let src_dur = src_end.saturating_sub(clip.src_start_ms);
            if src_dur == 0 {
                return None;
            }
            let out_end = clip
                .out_end_ms
                .unwrap_or_else(|| clip.out_start_ms.saturating_add(src_dur));
            let out_dur = out_end.saturating_sub(clip.out_start_ms);
            if out_dur == 0 {
                return None;
            }
            Some(PrimaryTimeSpan {
                segment: None, rates: &[],
                src_start_ms: clip.src_start_ms,
                src_end_ms: src_end,
                out_start_ms: clip.out_start_ms,
                out_end_ms: out_end,
                speed: (src_dur as f32 / out_dur as f32).clamp(0.25, 4.0),
            })
        })
        .collect();
    if !vo_spans.is_empty() {
        return vo_spans;
    }

    let mut spans = Vec::with_capacity(segments.len() + audio_tracks.len());
    for seg in segments {
        if seg.is_primary_asset() && !seg.audio_detached && seg.src_end_ms > seg.src_start_ms {
            spans.push(PrimaryTimeSpan {
                segment: Some(seg), rates: &[],
                src_start_ms: seg.src_start_ms,
                src_end_ms: seg.src_end_ms,
                out_start_ms: seg.out_start_ms,
                out_end_ms: seg.out_end_ms,
                speed: seg.speed,
            });
        }
    }
    for clip in audio_tracks {
        if clip.role == AudioTrackRole::DetachedVoice
            && (clip.asset_id.is_empty() || clip.asset_id == PRIMARY_ASSET_ID)
        {
            if let (Some(src_end), Some(out_end)) = (clip.src_end_ms, clip.out_end_ms) {
                if src_end > clip.src_start_ms && out_end > clip.out_start_ms {
                    let src_dur = (src_end - clip.src_start_ms) as f32;
                    let out_dur = (out_end - clip.out_start_ms) as f32;
                    let speed = (src_dur / out_dur).clamp(0.25, 4.0);
                    spans.push(PrimaryTimeSpan {
                        segment: None, rates: &clip.speed_changes,
                        src_start_ms: clip.src_start_ms,
                        src_end_ms: src_end,
                        out_start_ms: clip.out_start_ms,
                        out_end_ms: out_end,
                        speed,
                    });
                }
            }
        }
    }
    spans.sort_by_key(|s| (s.out_start_ms, s.src_start_ms));
    spans
}

const EDGE_SNAP_TOLERANCE_MS: u64 = 150;

fn map_src_in_spans(src_ms: u64, spans: &[PrimaryTimeSpan]) -> Option<u64> {
    for span in spans {
        if src_ms >= span.src_start_ms && src_ms <= span.src_end_ms {
            return Some(span.map(src_ms));
        }
    }
    // Only snap small ASR boundary rounding (<= 150ms); never resurrect tokens inside deleted segments.
    spans
        .iter()
        .filter_map(|span| {
            let dist = if src_ms < span.src_start_ms {
                span.src_start_ms - src_ms
            } else {
                src_ms.saturating_sub(span.src_end_ms)
            };
            (dist <= EDGE_SNAP_TOLERANCE_MS).then_some((dist, span))
        })
        .min_by_key(|(dist, _)| *dist)
        .map(|(_, span)| span.map(src_ms))
}

/// Maps a primary source-timeline timestamp (ms) onto the continuous output timeline (ms).
pub fn map_src_to_out(src_ms: u64, segments: &[KeptSegment]) -> Option<u64> {
    let spans = collect_primary_spans(segments, &[]);
    map_src_in_spans(src_ms, &spans)
}

/// Maps a primary source-timeline timestamp (ms) onto the continuous output timeline (ms),
/// accounting for both primary video segments and detached primary voice over B-roll.
pub fn map_src_to_out_with_audio(
    src_ms: u64,
    segments: &[KeptSegment],
    audio_tracks: &[AudioTrackClip],
) -> Option<u64> {
    let spans = collect_primary_spans(segments, audio_tracks);
    map_src_in_spans(src_ms, &spans)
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
    out
}

/// Generates output-timeline caption events from kept tokens & kept segments.
pub fn build_captions(
    tokens: &[Token],
    segments: &[KeptSegment],
    preset: CaptionPreset,
    max_units_per_line: usize,
) -> Vec<CaptionEvent> {
    build_captions_with_audio(tokens, segments, &[], preset, max_units_per_line)
}

/// Generates output-timeline caption events from kept tokens, video segments, and detached primary voice.
pub fn build_captions_with_audio(
    tokens: &[Token],
    segments: &[KeptSegment],
    audio_tracks: &[AudioTrackClip],
    preset: CaptionPreset,
    max_units_per_line: usize,
) -> Vec<CaptionEvent> {
    build_events(tokens, segments, audio_tracks, preset, max_units_per_line, &Default::default(), &Default::default())
}

/// Builds source-timeline caption events directly from a raw word-timed transcript
/// without requiring an `EditPlan` session (used by standalone `transcribe_media` SRT export).
pub fn build_transcript_captions(
    tokens: &[Token],
    duration_ms: u64,
    max_units_per_line: usize,
) -> Vec<CaptionEvent> {
    let span_end_ms = duration_ms.max(tokens.iter().map(|t| t.end_ms).max().unwrap_or(0));
    if span_end_ms == 0 || tokens.is_empty() {
        return Vec::new();
    }
    let span = PrimaryTimeSpan {
        segment: None, rates: &[],
        src_start_ms: 0,
        src_end_ms: span_end_ms,
        out_start_ms: 0,
        out_end_ms: span_end_ms,
        speed: 1.0,
    };
    build_events_in_spans(tokens, &[span], CaptionPreset::Clean, max_units_per_line, &Default::default(), &Default::default())
}

/// Renders a raw word-timed transcript directly to standard SubRip (`.srt`) text.
pub fn render_transcript_srt(
    tokens: &[Token],
    duration_ms: u64,
    max_units_per_line: usize,
) -> String {
    render_srt(&build_transcript_captions(tokens, duration_ms, max_units_per_line))
}

pub(crate) fn build_events(
    tokens: &[Token], segments: &[KeptSegment], audio_tracks: &[AudioTrackClip],
    preset: CaptionPreset, max_units_per_line: usize, breaks: &std::collections::BTreeSet<usize>,
    corrections: &std::collections::BTreeMap<usize, String>,
) -> Vec<CaptionEvent> {
    let spans = collect_primary_spans(segments, audio_tracks);
    build_events_in_spans(tokens, &spans, preset, max_units_per_line, breaks, corrections)
}

fn build_events_in_spans(
    tokens: &[Token],
    spans: &[PrimaryTimeSpan<'_>],
    preset: CaptionPreset,
    max_units_per_line: usize,
    breaks: &std::collections::BTreeSet<usize>,
    corrections: &std::collections::BTreeMap<usize, String>,
) -> Vec<CaptionEvent> {
    if preset == CaptionPreset::Off || spans.is_empty() {
        return Vec::new();
    }

    let max_cue_units = max_units_per_line.max(1) as f32;
    let mut kept: Vec<(&Token, u64, u64)> = tokens
        .iter()
        .filter(|t| {
            !t.deleted
                && !t.text.trim().is_empty()
                && t.kind != TokenKind::Silence
                && t.reason.as_deref() != Some("partial_range_cut")
        })
        .filter_map(|t| {
            let os = map_src_in_spans(t.start_ms, &spans)?;
            let oe = map_src_in_spans(t.end_ms, &spans).unwrap_or(os).max(os);
            Some((t, os, oe))
        })
        .collect();
    if kept.is_empty() {
        return Vec::new();
    }
    kept.sort_by_key(|(t, os, _)| (*os, t.id));

    let mut events = Vec::new();
    let mut bucket: Vec<(&Token, u64, u64)> = Vec::new();
    let mut bucket_units = 0.0f32;
    let mut last_out_end: Option<u64> = None;

    let flush = |bucket: &mut Vec<(&Token, u64, u64)>,
                 events: &mut Vec<CaptionEvent>,
                 _max_units_per_line: usize| {
        if bucket.is_empty() {
            return;
        }
        let out_start = bucket[0].1;
        let mut out_end = bucket[bucket.len() - 1].2;
        if out_end <= out_start {
            out_end = out_start + 120;
        }
        let tok_refs: Vec<&Token> = bucket.iter().map(|(t, _, _)| *t).collect();
        let mut text = join_tokens_text(&tok_refs);
        if !tok_refs.last().is_some_and(|t| corrections.contains_key(&t.id)) {
            text = strip_trailing_cjk_punct(&text);
        }
        if text.contains(['\r', '\n']) {
            text = text.split_whitespace().collect::<Vec<_>>().join(" ");
        }
        if text.is_empty() {
            bucket.clear();
            return;
        }
        let lines = vec![text.clone()];
        let mut token_ids = bucket.iter().map(|(t, _, _)| t.id).collect();
        let mut words = bucket
            .iter()
            .map(|(t, ws, we)| CaptionWordTiming {
                token_id: t.id,
                text: t.text.trim().to_owned(),
                out_start_ms: *ws,
                out_end_ms: (*we).max(*ws),
            })
            .collect();
        {
            if let Some(last) = events.last_mut().filter(|c| c.out_start_ms == out_start) {
                last.text.push_str(&text);
                last.lines = vec![last.text.clone()];
                last.token_ids.append(&mut token_ids);
                last.words.append(&mut words);
                last.out_end_ms = last.out_end_ms.max(out_end);
                bucket.clear();
                return;
            }
        }
        events.push(CaptionEvent {
            index: events.len() + 1,
            out_start_ms: out_start,
            out_end_ms: out_end,
            text,
            lines,
            token_ids,
            words,
            secondary_text: None,
        });
        bucket.clear();
    };

    for (tok, tok_out_start, tok_out_end) in kept {
        let tok_units = visual_units(tok.text.trim());

        let gap_break = match last_out_end {
            Some(prev_end) => tok_out_start.saturating_sub(prev_end) > 650,
            None => false,
        };

        if !bucket.is_empty()
            && (breaks.contains(&tok.id) || gap_break || bucket_units + tok_units > max_cue_units)
            && tok_out_start > bucket[0].1
        {
            flush(&mut bucket, &mut events, max_units_per_line);
            bucket_units = 0.0;
        }

        bucket.push((tok, tok_out_start, tok_out_end));
        bucket_units += tok_units;
        last_out_end = Some(tok_out_end);

        if is_clause_end(&tok.text) && bucket_units >= (max_units_per_line as f32 * 0.65) {
            flush(&mut bucket, &mut events, max_units_per_line);
            bucket_units = 0.0;
        }
    }

    flush(&mut bucket, &mut events, max_units_per_line);
    {
        let mut end = spans.iter().map(|s| s.out_end_ms).max().unwrap_or(0);
        for event in events.iter_mut().rev() {
            event.out_end_ms = event.out_end_ms.min(end);
            end = event.out_start_ms;
        }
        events.retain(|event| event.out_start_ms < event.out_end_ms);
        for (index, event) in events.iter_mut().enumerate() { event.index = index + 1; }
    }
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
        let mut body = cue.lines.join("\n");
        if let Some(secondary) = cue.secondary_text.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            if !body.is_empty() {
                body.push('\n');
            }
            body.push_str(secondary);
        }
        out.push_str(&format!(
            "{}\n{} --> {}\n{}\n\n",
            idx + 1,
            format_srt_timestamp(cue.out_start_ms),
            format_srt_timestamp(cue.out_end_ms),
            body
        ));
    }
    out
}

#[cfg(test)]
mod standalone_srt_tests {
    use super::*;

    #[test]
    fn builds_and_renders_srt_directly_from_transcript_tokens() {
        let tokens = vec![
            Token {
                id: 0,
                text: "今天".into(),
                start_ms: 100,
                end_ms: 420,
                kind: TokenKind::Word,
                deleted: false,
                confidence: None,
                reason: None,
                timing_accuracy: None,
            },
            Token {
                id: 1,
                text: "测试一键转字幕。".into(),
                start_ms: 450,
                end_ms: 1650,
                kind: TokenKind::Word,
                deleted: false,
                confidence: None,
                reason: None,
                timing_accuracy: None,
            },
            Token {
                id: 2,
                text: String::new(),
                start_ms: 1650,
                end_ms: 2800,
                kind: TokenKind::Silence,
                deleted: false,
                confidence: None,
                reason: None,
                timing_accuracy: None,
            },
            Token {
                id: 3,
                text: "第二句直接出SRT！".into(),
                start_ms: 2850,
                end_ms: 4100,
                kind: TokenKind::Word,
                deleted: false,
                confidence: None,
                reason: None,
                timing_accuracy: None,
            },
        ];

        let captions = build_transcript_captions(&tokens, 4500, 16);
        assert_eq!(captions.len(), 2);
        assert_eq!(captions[0].text, "今天测试一键转字幕");
        assert_eq!(captions[1].text, "第二句直接出SRT！");

        let srt = render_transcript_srt(&tokens, 4500, 16);
        assert!(srt.contains("1\n00:00:00,100 --> 00:00:01,650\n今天测试一键转字幕"));
        assert!(srt.contains("2\n00:00:02,850 --> 00:00:04,100\n第二句直接出SRT！"));
    }

    #[test]
    fn empty_transcript_returns_empty_srt() {
        assert!(build_transcript_captions(&[], 3000, 16).is_empty());
        assert!(render_transcript_srt(&[], 3000, 16).is_empty());
    }
}
