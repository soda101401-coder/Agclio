use crate::model::EditStyle;

/// Deterministic pacing, breathing-room, punch-in cooldown, and anti-flicker parameters.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct StyleRules {
    /// Pause longer than this (ms) is eligible for compression.
    pub pause_cut_ms: u64,
    /// Natural breath retained inside a sentence when compressing a long pause (60/40 split).
    pub mid_sentence_beat_ms: u64,
    /// Natural breath retained after sentence-ending punctuation (60/40 split).
    pub end_sentence_beat_ms: u64,
    /// Skip cuts that would save less than this (ms) to avoid choppy micro-cuts.
    pub min_cut_worth_ms: u64,
    /// Kept islands shorter than this (ms) are bridged/merged to prevent flicker.
    pub min_kept_island_ms: u64,
    /// Maximum silent gap (ms) allowed when bridging a tiny kept island so dead air is never re-inserted.
    pub max_bridge_gap_ms: u64,
    /// Breath padding before a kept span (clamped against adjacent deleted tokens).
    pub pad_before_ms: u64,
    /// Breath padding after a kept span (clamped against adjacent deleted tokens).
    pub pad_after_ms: u64,
    /// Punch-in zoom scale alternating across cooldown-gated jump cuts (capped <= 1.20).
    pub punch_in_scale: f32,
    /// Minimum output time (ms) between punch-in toggles unless a large cut (>=1000ms) occurs.
    pub punch_in_hold_ms: u64,
    /// Audio declick micro-fade (ms) at cut boundaries (clamped to dur / 2).
    pub audio_fade_ms: u32,
    /// Loudness normalization target in LUFS.
    pub target_lufs: f32,
    /// Max visual width units per subtitle line.
    pub max_caption_chars: usize,
}

impl StyleRules {
    pub fn for_style(style: EditStyle) -> Self {
        match style {
            EditStyle::Tight => Self {
                pause_cut_ms: 300,
                mid_sentence_beat_ms: 150,
                end_sentence_beat_ms: 200,
                min_cut_worth_ms: 100,
                min_kept_island_ms: 400,
                max_bridge_gap_ms: 500,
                pad_before_ms: 35,
                pad_after_ms: 55,
                punch_in_scale: 1.15,
                punch_in_hold_ms: 2_500,
                audio_fade_ms: 20,
                target_lufs: -14.0,
                max_caption_chars: 14,
            },
            EditStyle::Natural => Self {
                pause_cut_ms: 500,
                mid_sentence_beat_ms: 220,
                end_sentence_beat_ms: 350,
                min_cut_worth_ms: 150,
                min_kept_island_ms: 400,
                max_bridge_gap_ms: 600,
                pad_before_ms: 45,
                pad_after_ms: 65,
                punch_in_scale: 1.10,
                punch_in_hold_ms: 4_000,
                audio_fade_ms: 24,
                target_lufs: -14.0,
                max_caption_chars: 16,
            },
            EditStyle::Podcast => Self {
                pause_cut_ms: 800,
                mid_sentence_beat_ms: 320,
                end_sentence_beat_ms: 480,
                min_cut_worth_ms: 220,
                min_kept_island_ms: 500,
                max_bridge_gap_ms: 700,
                pad_before_ms: 55,
                pad_after_ms: 80,
                punch_in_scale: 1.0,
                punch_in_hold_ms: 0,
                audio_fade_ms: 28,
                target_lufs: -16.0,
                max_caption_chars: 18,
            },
        }
    }
}

const ZH_FILLERS: &[&str] = &[
    "嗯", "呃", "啊", "哦", "诶", "哎", "额", "那个", "就是说", "然后呢", "怎么说呢",
];

const EN_FILLERS: &[&str] = &["um", "uh", "er", "erm", "uhm", "hmm", "mm", "ah"];

const MULTI_WORD_FILLERS: &[&[&str]] = &[
    &["就是", "说"],
    &["然后", "呢"],
    &["怎么", "说", "呢"],
];

// High-precision retake cues only ("不对" removed from unconditional auto-wipe to prevent false cuts).
const RETAKE_CUES: &[&str] = &[
    "重来",
    "重说",
    "重录",
    "说错了",
    "念错了",
    "卡壳了",
    "再说一遍",
    "重新来",
    "cut",
    "retake",
    "start over",
    "let me redo",
];

const MULTI_WORD_RETAKE_CUES: &[&[&str]] = &[
    &["start", "over"],
    &["let", "me", "redo"],
    &["重新", "来"],
    &["再说", "一遍"],
    &["说", "错了"],
    &["念", "错了"],
];

pub fn normalize_token(text: &str) -> String {
    text.trim()
        .trim_matches(|c: char| {
            c.is_ascii_punctuation()
                || matches!(
                    c,
                    '，' | '。' | '！' | '？' | '、' | '…' | '—' | '“' | '”' | '‘' | '’'
                )
        })
        .to_lowercase()
}

pub fn is_filler_token(text: &str) -> bool {
    let norm = normalize_token(text);
    if norm.is_empty() {
        return false;
    }
    ZH_FILLERS.contains(&norm.as_str()) || EN_FILLERS.contains(&norm.as_str())
}

pub fn is_retake_cue(text: &str) -> bool {
    let norm = normalize_token(text);
    if norm.is_empty() {
        return false;
    }
    RETAKE_CUES.contains(&norm.as_str())
}

/// Returns the matched token count (`>= 2`) if `normalized[start..]` matches a multi-token retake cue.
pub fn match_multi_token_retake(normalized: &[String], start: usize) -> Option<usize> {
    match_multi_pattern(normalized, start, MULTI_WORD_RETAKE_CUES)
}

/// Returns the matched token count (`>= 2`) if `normalized[start..]` matches a multi-token filler phrase.
pub fn match_multi_token_filler(normalized: &[String], start: usize) -> Option<usize> {
    match_multi_pattern(normalized, start, MULTI_WORD_FILLERS)
}

fn match_multi_pattern(
    normalized: &[String],
    start: usize,
    patterns: &[&[&str]],
) -> Option<usize> {
    for pat in patterns {
        let len = pat.len();
        if start + len <= normalized.len()
            && pat
                .iter()
                .enumerate()
                .all(|(offset, expected)| normalized[start + offset] == *expected)
        {
            return Some(len);
        }
    }
    None
}

pub fn is_sentence_end(text: &str) -> bool {
    let trimmed = text.trim_end();
    trimmed.ends_with('。')
        || trimmed.ends_with('！')
        || trimmed.ends_with('？')
        || trimmed.ends_with('.')
        || trimmed.ends_with('!')
        || trimmed.ends_with('?')
        || trimmed.ends_with('…')
}

pub fn is_clause_end(text: &str) -> bool {
    let trimmed = text.trim_end();
    is_sentence_end(trimmed)
        || trimmed.ends_with('，')
        || trimmed.ends_with('；')
        || trimmed.ends_with(',')
        || trimmed.ends_with(';')
}
