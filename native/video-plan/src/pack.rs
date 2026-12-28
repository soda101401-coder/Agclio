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
    if transcript.tokens.iter().any(|t| t.timing_accuracy.as_deref()!=Some("observed_word")) {
        lines.push("~ = timing estimated or unverified; VAD = energy-derived intervals, not recognized words.".to_owned());
    }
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
        let estimated=if bucket.iter().any(|t|t.timing_accuracy.as_deref()!=Some("observed_word")){"~"}else{""};
        lines.push(format!(
            "  [{id_tag} | {estimated}{}-{}] {text}",
            fmt_sec(first.start_ms),
            fmt_sec(last.end_ms)
        ));
        *phrase_lines += 1;
        bucket.clear();
    };

    for tok in &transcript.tokens {
        let trimmed = tok.text.trim();
        if tok.kind==TokenKind::Silence || (trimmed.is_empty()&&tok.timing_accuracy.as_deref()==Some("vad")) {
            flush(&mut lines,&mut bucket,&mut phrase_lines);
            let label=if tok.kind==TokenKind::Silence {"VAD silence"}else{"VAD audio activity"};
            let flag=if tok.deleted{" (cut)"}else{""};
            lines.push(format!("  [#{} | {}-{}] {label}{flag}",tok.id,fmt_sec(tok.start_ms),fmt_sec(tok.end_ms)));
            phrase_lines+=1;
            prev_end=Some(tok.end_ms);
            continue;
        }
        if trimmed.is_empty(){continue;}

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

#[cfg(test)]
mod evidence_tests{
    use super::*;
    #[test]
    fn packed_vad_intervals_are_visible_and_approximate_text_is_marked(){
        let make=|id,text:&str,kind,timing:&str| Token{id,text:text.into(),start_ms:id as u64*1000,end_ms:(id as u64+1)*1000,
            kind,deleted:kind==TokenKind::Silence,confidence:None,reason:None,timing_accuracy:Some(timing.into())};
        let transcript=Transcript{language:"zh".into(),tokens:vec![
            make(0,"",TokenKind::Word,"vad"),make(1,"",TokenKind::Silence,"vad"),
            make(2,"估计",TokenKind::Word,"estimated")]};
        let packed=pack_transcript(&transcript,500);
        assert!(packed.markdown.contains("[#0 | 000.00-001.00] VAD audio activity"));
        assert!(packed.markdown.contains("[#1 | 001.00-002.00] VAD silence (cut)"));
        assert!(packed.markdown.contains("[#2 | ~002.00-003.00] 估计"));
    }
}
