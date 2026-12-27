use serde::{Deserialize, Serialize};

use crate::breaks::is_han;
use crate::model::{Token, TokenKind, Transcript};

/// Compact LLM-friendly transcript representation (~10x fewer tokens than raw word JSON).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct PackedTranscript {
    pub markdown: String,
    pub token_count: usize,
    pub line_count: usize,
    pub silence_threshold_ms: u64,
}

fn fmt_sec(ms: u64) -> String {
    format!("{:06.2}", ms as f64 / 1000.0)
}

/// Compresses word-level tokens into compact phrase-level Markdown lines
/// grouped on pauses >= `silence_threshold_ms`, annotating each line with
/// both `[#first_id..#last_id]` token IDs and `[start-end]` timestamps.
pub fn pack_transcript(transcript: &Transcript, silence_threshold_ms: u64) -> PackedTranscript {
    let mut lines = Vec::new();
    lines.push("# Packed Transcript".to_owned());
    lines.push(format!(
        "Grouped on pauses >= {:.2}s. Reference token IDs (`#id`) in `addCutTokenIds` / `addRestoreTokenIds`.",
        silence_threshold_ms as f64 / 1000.0
    ));
    lines.push(String::new());

    let mut bucket: Vec<&Token> = Vec::new();
    let mut prev_end: Option<u64> = None;
    let mut phrase_lines = 0usize;

    let flush = |lines: &mut Vec<String>, bucket: &mut Vec<&Token>, phrase_lines: &mut usize| {
        if bucket.is_empty() {
            return;
        }
        let first = bucket[0];
        let last = bucket[bucket.len() - 1];
        let text = join_smart(bucket);
        let id_tag = if first.id == last.id {
            format!("#{}", first.id)
        } else {
            format!("#{}..#{}", first.id, last.id)
        };
        lines.push(format!(
            "  [{id_tag} | {}-{}] {text}",
            fmt_sec(first.start_ms),
            fmt_sec(last.end_ms)
        ));
        *phrase_lines += 1;
        bucket.clear();
    };

    for tok in &transcript.tokens {
        if tok.kind == TokenKind::Silence {
            if tok.end_ms.saturating_sub(tok.start_ms) >= silence_threshold_ms {
                flush(&mut lines, &mut bucket, &mut phrase_lines);
            }
            continue;
        }

        let trimmed = tok.text.trim();
        if trimmed.is_empty() {
            continue;
        }

        let gap_exceeded = prev_end
            .map(|p| tok.start_ms.saturating_sub(p) >= silence_threshold_ms)
            .unwrap_or(false);

        if gap_exceeded {
            flush(&mut lines, &mut bucket, &mut phrase_lines);
        }

        bucket.push(tok);
        prev_end = Some(tok.end_ms);
    }

    flush(&mut lines, &mut bucket, &mut phrase_lines);

    PackedTranscript {
        markdown: lines.join("\n"),
        token_count: transcript.tokens.len(),
        line_count: phrase_lines,
        silence_threshold_ms,
    }
}

fn join_smart(tokens: &[&Token]) -> String {
    let mut out = String::new();
    let mut last_raw_char: Option<char> = None;
    for tok in tokens {
        let part = tok.text.trim();
        if part.is_empty() {
            continue;
        }
        let formatted = if tok.deleted {
            format!("~~{part}~~")
        } else {
            part.to_owned()
        };
        if let (Some(prev), Some(next)) = (last_raw_char, part.chars().next()) {
            let need_space = !is_han(prev)
                && !is_han(next)
                && !matches!(next, ',' | '.' | '!' | '?' | ';' | ':' | '，' | '。' | '！' | '？');
            if need_space {
                out.push(' ');
            }
        }
        out.push_str(&formatted);
        last_raw_char = part.chars().last();
    }
    out
}
