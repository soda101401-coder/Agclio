//! Chinese/CJK and mixed-script phrase segmentation for subtitle line wrapping.
//!
//! Uses the embedded Apache-2.0 BudouX Simplified Chinese (`zh-hans`) feature model
//! together with CJK/Latin typographic line-break prohibition rules so captions
//! never split mid-word or strand punctuation at line boundaries.

use std::collections::HashMap;
use std::sync::OnceLock;

type FeatureTable = HashMap<String, i32>;

struct BreakModel {
    tables: HashMap<String, FeatureTable>,
    total_score: i32,
}

static ZH_HANS_MODEL: OnceLock<BreakModel> = OnceLock::new();

fn zh_hans_model() -> &'static BreakModel {
    ZH_HANS_MODEL.get_or_init(|| {
        let raw = include_str!("../assets/breaks/zh-hans.json");
        let tables: HashMap<String, FeatureTable> =
            serde_json::from_str(raw).unwrap_or_default();
        let total_score: i32 = tables
            .values()
            .flat_map(|group| group.values().copied())
            .sum();
        BreakModel {
            tables,
            total_score,
        }
    })
}

fn feature_score(model: &BreakModel, feature: &str, slice: &[char]) -> i32 {
    let key: String = slice.iter().collect();
    model
        .tables
        .get(feature)
        .and_then(|group| group.get(&key))
        .copied()
        .unwrap_or(0)
}

fn scored_breaks(chars: &[char], model: &BreakModel) -> Vec<usize> {
    let n = chars.len();
    if n <= 1 || model.total_score == 0 {
        return Vec::new();
    }
    let mut cuts = Vec::new();
    for i in 1..n {
        let mut score = 0i32;
        if i >= 3 {
            score += feature_score(model, "UW1", &chars[i - 3..i - 2]);
        }
        if i >= 2 {
            score += feature_score(model, "UW2", &chars[i - 2..i - 1]);
            score += feature_score(model, "BW1", &chars[i - 2..i]);
        }
        score += feature_score(model, "UW3", &chars[i - 1..i]);
        score += feature_score(model, "UW4", &chars[i..i + 1]);
        if i + 1 < n {
            score += feature_score(model, "UW5", &chars[i + 1..i + 2]);
            score += feature_score(model, "BW3", &chars[i..i + 2]);
        }
        if i + 2 < n {
            score += feature_score(model, "UW6", &chars[i + 2..i + 3]);
        }
        score += feature_score(model, "BW2", &chars[i - 1..i + 1]);
        if i >= 3 {
            score += feature_score(model, "TW1", &chars[i - 3..i]);
        }
        if i >= 2 && i + 1 <= n {
            score += feature_score(model, "TW2", &chars[i - 2..i + 1]);
        }
        if i >= 1 && i + 2 <= n {
            score += feature_score(model, "TW3", &chars[i - 1..i + 2]);
        }
        if i + 3 <= n {
            score += feature_score(model, "TW4", &chars[i..i + 3]);
        }
        if score.saturating_mul(2) > model.total_score {
            cuts.push(i);
        }
    }
    cuts
}

/// Characters that must never begin a wrapped caption line (closing marks & stops).
pub fn never_first(c: char) -> bool {
    matches!(
        c,
        '。' | '，' | '、' | '；' | '：' | '？' | '！' | '》' | '」' | '』' | '）' | '】'
            | '〉' | '”' | '’' | '…' | '—' | '～' | '·' | '％' | '℃'
            | '.' | ',' | ';' | ':' | '?' | '!' | ')' | ']' | '}' | '%'
    )
}

/// Characters that must never be orphaned at the end of a wrapped caption line.
pub fn never_last(c: char) -> bool {
    matches!(
        c,
        '《' | '「' | '『' | '（' | '【' | '〈' | '“' | '‘' | '￥' | '(' | '[' | '{' | '$'
    )
}

/// Combining marks and joiners that stay glued to the preceding scalar.
pub fn joins_previous(prev: char, c: char) -> bool {
    let combining = matches!(c, '\u{0300}'..='\u{036F}' | '\u{FE00}'..='\u{FE0F}' | '\u{200D}');
    combining || prev == '\u{200D}'
}

pub fn is_han(c: char) -> bool {
    matches!(
        c,
        '\u{3400}'..='\u{4DBF}'
            | '\u{4E00}'..='\u{9FFF}'
            | '\u{F900}'..='\u{FAFF}'
            | '\u{20000}'..='\u{2A6DF}'
    )
}

pub fn contains_cjk(text: &str) -> bool {
    text.chars().any(is_han)
}

/// Splits text into natural line-break phrases while preserving all characters verbatim.
///
/// - For Chinese/mixed text, applies the BudouX `zh-hans` phrase model on CJK runs
///   and space boundaries on Latin/numeric runs.
/// - Spaces remain attached to the preceding phrase.
/// - Never breaks before `never_first` marks or after `never_last` marks.
pub fn split_phrases(text: &str) -> Vec<String> {
    if text.is_empty() {
        return Vec::new();
    }
    let chars: Vec<char> = text.chars().collect();
    let n = chars.len();
    let mut cuts = Vec::new();

    if contains_cjk(text) {
        cuts.extend(scored_breaks(&chars, zh_hans_model()));
    }

    // Space boundaries & script transitions between CJK and Latin/digit tokens.
    for i in 1..n {
        let prev = chars[i - 1];
        let curr = chars[i];
        if prev.is_whitespace() && !curr.is_whitespace() {
            cuts.push(i);
        } else if (is_han(prev) && curr.is_ascii_alphanumeric())
            || (prev.is_ascii_alphanumeric() && is_han(curr))
        {
            cuts.push(i);
        }
    }

    cuts.sort_unstable();
    cuts.dedup();
    cuts.retain(|&i| {
        i > 0
            && i < n
            && !chars[i].is_whitespace()
            && !never_first(chars[i])
            && !never_last(chars[i - 1])
            && !joins_previous(chars[i - 1], chars[i])
    });

    let mut out = Vec::with_capacity(cuts.len() + 1);
    let mut from = 0usize;
    for to in cuts.into_iter().chain(std::iter::once(n)) {
        if to > from {
            out.push(chars[from..to].iter().collect());
        }
        from = to;
    }
    out
}

/// Fallback splitter when a single phrase is still wider than the line budget.
/// Splits between individual characters while keeping punctuation/joiner rules intact.
pub fn apart(piece: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut last = ' ';
    for c in piece.chars() {
        let stays =
            never_first(c) || never_last(last) || joins_previous(last, c) || c.is_whitespace();
        match out.last_mut() {
            Some(existing) if stays => existing.push(c),
            _ => out.push(c.to_string()),
        }
        last = c;
    }
    out
}

/// Visual display width units for subtitle line budgets:
/// CJK/fullwidth chars count as 1.0 unit; ASCII/narrow chars count as 0.55 unit.
pub fn visual_units(text: &str) -> f32 {
    let mut units = 0.0f32;
    for c in text.chars() {
        if is_han(c) || matches!(c, '\u{3000}'..='\u{303F}' | '\u{FF00}'..='\u{FFEF}') {
            units += 1.0;
        } else {
            units += 0.55;
        }
    }
    units
}
