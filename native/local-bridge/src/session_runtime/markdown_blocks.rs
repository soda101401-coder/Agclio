//! Cross-platform canonical Markdown block parser & incremental Block Diff engine.
//!
//! Owns Markdown block projection for `SessionMessage` text blocks inside Rust
//! `session_runtime`, eliminating redundant client-side CommonMark/regex parsing
//! and streaming re-parses on 120Hz mobile UIs.

use regex::Regex;
use serde::{Deserialize, Serialize};
use std::sync::OnceLock;

fn default_true() -> bool {
    true
}

fn is_zero_u8(v: &u8) -> bool {
    *v == 0
}

fn is_false_bool(v: &bool) -> bool {
    !*v
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum CanonicalMarkdownBlock {
    Paragraph {
        text: String,
    },
    Alert {
        #[serde(rename = "alertType")]
        alert_type: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        title: Option<String>,
        text: String,
    },
    Header {
        level: u8,
        text: String,
    },
    Bullet {
        #[serde(default, skip_serializing_if = "is_zero_u8")]
        indent: u8,
        text: String,
    },
    Numbered {
        number: String,
        text: String,
        #[serde(default, skip_serializing_if = "is_zero_u8")]
        indent: u8,
    },
    Task {
        #[serde(rename = "isChecked")]
        is_checked: bool,
        text: String,
        #[serde(default, skip_serializing_if = "is_zero_u8")]
        indent: u8,
    },
    Blockquote {
        text: String,
    },
    Code {
        language: String,
        code: String,
    },
    CopyCard {
        #[serde(default, skip_serializing_if = "Option::is_none")]
        title: Option<String>,
        text: String,
    },
    Math {
        latex: String,
        #[serde(rename = "isDisplay", default = "default_true")]
        is_display: bool,
    },
    Mermaid {
        code: String,
    },
    A2Ui {
        json: String,
        complete: bool,
    },
    McpCard {
        json: String,
        complete: bool,
    },
    InteractiveUi {
        #[serde(rename = "htmlCode")]
        html_code: String,
        title: String,
        complete: bool,
        #[serde(rename = "filePath", default, skip_serializing_if = "Option::is_none")]
        file_path: Option<String>,
    },
    MemoryChip {
        body: String,
        complete: bool,
    },
    Image {
        alt: String,
        url: String,
    },
    Video {
        alt: String,
        url: String,
    },
    Audio {
        alt: String,
        url: String,
    },
    YouTubeVideo {
        #[serde(rename = "videoId")]
        video_id: String,
        #[serde(rename = "originalUrl")]
        original_url: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        title: Option<String>,
        #[serde(
            rename = "customThumbnailUrl",
            default,
            skip_serializing_if = "Option::is_none"
        )]
        custom_thumbnail_url: Option<String>,
    },
    Details {
        summary: String,
        body: String,
        #[serde(rename = "defaultOpen", default, skip_serializing_if = "is_false_bool")]
        default_open: bool,
    },
    Table {
        headers: Vec<String>,
        rows: Vec<Vec<String>>,
        alignments: Vec<String>,
    },
    HorizontalRule,
}

/// Minimal Block Diff patch emitted alongside streaming `MessageAppend` / `MessageFinish`
/// deltas so clients keep the immutable settled prefix and replace only the mutable tail.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MarkdownBlockPatch {
    pub message_id: String,
    pub block_index: usize,
    pub keep_prefix: usize,
    pub tail: Vec<CanonicalMarkdownBlock>,
    /// Other text blocks finalized by the same native event (no duplicated payload).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub additional_patches: Vec<MarkdownBlockPatch>,
}

impl MarkdownBlockPatch {
    /// Fold another text block into the same receipt, keeping the last patch primary
    /// for old clients and each independent prior block exactly once.
    pub(crate) fn with_previous(mut self, previous: Option<Self>) -> Self {
        if let Some(mut previous) = previous {
            self.additional_patches = std::mem::take(&mut previous.additional_patches);
            self.additional_patches.push(previous);
        }
        self
    }
}

/// Per-message incremental Markdown block cache kept in memory inside `SessionSlot`
/// while an assistant message is streaming.
#[derive(Debug, Default, Clone)]
pub struct IncrementalMarkdownState {
    settled_bytes: usize,
    settled_prefix_hash: u64,
    settled_blocks: Vec<CanonicalMarkdownBlock>,
    last_blocks: Vec<CanonicalMarkdownBlock>,
}

impl IncrementalMarkdownState {
    pub fn update(
        &mut self,
        message_id: &str,
        block_index: usize,
        full_text: &str,
    ) -> (Vec<CanonicalMarkdownBlock>, MarkdownBlockPatch) {
        let can_reuse_settled = self.settled_bytes > 0
            && self.settled_bytes <= full_text.len()
            && full_text.is_char_boundary(self.settled_bytes)
            && fnv1a_hash(full_text[..self.settled_bytes].as_bytes()) == self.settled_prefix_hash;

        let next_blocks = if can_reuse_settled {
            let tail_src = &full_text[self.settled_bytes..];
            let rel_split = find_safe_split_offset(tail_src);
            if rel_split > 0 && tail_src.is_char_boundary(rel_split) {
                let newly_settled = parse_markdown_blocks(&tail_src[..rel_split]);
                self.settled_blocks.extend(newly_settled);
                self.settled_bytes += rel_split;
                self.settled_prefix_hash = fnv1a_hash(full_text[..self.settled_bytes].as_bytes());
            }
            let remaining = &full_text[self.settled_bytes..];
            let tail_blocks = if remaining.is_empty() {
                Vec::new()
            } else {
                parse_markdown_blocks(remaining)
            };
            let mut combined =
                Vec::with_capacity(self.settled_blocks.len() + tail_blocks.len());
            combined.extend(self.settled_blocks.iter().cloned());
            combined.extend(tail_blocks);
            combined
        } else {
            let split = find_safe_split_offset(full_text);
            if split > 0 && full_text.is_char_boundary(split) {
                let settled = parse_markdown_blocks(&full_text[..split]);
                let tail = parse_markdown_blocks(&full_text[split..]);
                self.settled_bytes = split;
                self.settled_prefix_hash = fnv1a_hash(full_text[..split].as_bytes());
                self.settled_blocks = settled;
                let mut combined =
                    Vec::with_capacity(self.settled_blocks.len() + tail.len());
                combined.extend(self.settled_blocks.iter().cloned());
                combined.extend(tail);
                combined
            } else {
                self.settled_bytes = 0;
                self.settled_prefix_hash = 0;
                self.settled_blocks.clear();
                parse_markdown_blocks(full_text)
            }
        };

        let keep_prefix = self
            .last_blocks
            .iter()
            .zip(next_blocks.iter())
            .take_while(|(a, b)| a == b)
            .count();
        let tail = next_blocks[keep_prefix..].to_vec();
        self.last_blocks = next_blocks.clone();
        (
            next_blocks,
            MarkdownBlockPatch {
                message_id: message_id.to_owned(),
                block_index,
                keep_prefix,
                tail,
                additional_patches: Vec::new(),
            },
        )
    }
}

fn fnv1a_hash(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf29ce484222325;
    for &b in bytes {
        hash ^= b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash
}

fn re_chat_title() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?is)<chat_title>[\s\S]*?</chat_title>\s*").unwrap())
}

fn re_inflight_chat_title() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?is)<\s*chat_title[\s\S]*").unwrap())
}

fn re_summary_tag() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)</?summary>").unwrap())
}

fn re_video_open_tag() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)<video\b[^>]*>").unwrap())
}

fn re_audio_open_tag() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)<audio\b[^>]*>").unwrap())
}

fn re_source_tag() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)<source\b[^>]*>").unwrap())
}

fn re_html_src_attr() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r#"(?i)\bsrc\s*=\s*["']([^"']+)["']"#).unwrap())
}

fn re_html_title_attr() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r#"(?i)\b(?:title|aria-label)\s*=\s*["']([^"']*)["']"#).unwrap())
}

fn re_linked_image() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"^\s*\[!\[(.*?)\]\((.*?)\)\]\((.*?)\)\s*$").unwrap())
}

fn re_md_video() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^\s*!\[(.*?)\]\(([^\s)]+\.(?:mp4|webm|mov|m4v|3gp|mkv|m3u8)(?:\?[^\s)]*)?)\)\s*$")
            .unwrap()
    })
}

fn re_md_audio() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^\s*!\[(.*?)\]\(((?:[^\s)]+\.(?:mp3|wav|m4a|ogg|oga|opus|flac|aac)(?:\?[^\s)]*)?|data:audio/[^\s)]+))\)\s*$")
            .unwrap()
    })
}

fn re_md_image_url() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^\s*!\[(.*?)\]\(((?:https?://|file://|content://|data:image/)[^\s)]+)\)\s*$")
            .unwrap()
    })
}

fn re_md_image_path() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^\s*!\[(.*?)\]\(([^\s)]+\.(?:png|jpe?g|webp|gif|svg)(?:\?[^\s)]*)?)\)\s*$")
            .unwrap()
    })
}

fn re_youtube() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)(?:https?://)?(?:www\.|m\.)?(?:youtube\.com/(?:watch\?(?:.*&)?v=|embed/|v/|shorts/)|youtu\.be/|img\.youtube\.com/vi/)([a-zA-Z0-9_-]{11})")
            .unwrap()
    })
}

fn re_alert_marker() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)^\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION|INFO)\][ \t]*").unwrap())
}

fn re_link_ref_def() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"^ {0,3}\[[^\]]+\]:[ \t]+\S+").unwrap())
}

fn extract_youtube_video_id(url: &str) -> Option<String> {
    re_youtube()
        .captures(url)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str().to_owned())
}

fn is_memory_lang(lang: &str) -> bool {
    lang.eq_ignore_ascii_case("agclio-memory") || lang.eq_ignore_ascii_case("antigem-memory")
}

fn is_native_fence_lang(lang: &str) -> bool {
    matches!(
        lang.to_ascii_lowercase().as_str(),
        "math"
            | "latex"
            | "katex"
            | "agclio-memory"
            | "antigem-memory"
            | "mermaid"
            | "a2ui"
            | "interactive_ui"
            | "interactive_app"
            | "html_app"
            | "canvas_app"
            | "widget"
            | "ui"
            | "mini_app"
    )
}

fn parse_fence_opener(line: &str) -> Option<(char, usize, &str, bool)> {
    let leading_spaces = line.bytes().take_while(|&b| b == b' ').count();
    let trimmed = line.trim_start();
    let bytes = trimmed.as_bytes();
    if bytes.len() < 3 {
        return None;
    }
    let ch = bytes[0];
    if ch != b'`' && ch != b'~' {
        return None;
    }
    let count = bytes.iter().take_while(|&&b| b == ch).count();
    if count < 3 {
        return None;
    }
    let lang = trimmed[count..].trim();
    let native = is_native_fence_lang(lang);
    let has_valid_indent = leading_spaces <= 3 && !line.starts_with('\t');
    if !has_valid_indent && !native {
        return None;
    }
    if ch == b'`' && lang.contains('`') {
        return None;
    }
    Some((ch as char, count, lang, native))
}

fn closes_fence(line: &str, ch: char, min_len: usize, native: bool) -> bool {
    let candidate = if native {
        line.trim_start()
    } else {
        let leading_spaces = line.bytes().take_while(|&b| b == b' ').count();
        if leading_spaces > 3 || line.starts_with('\t') {
            return false;
        }
        &line[leading_spaces..]
    };
    let bch = ch as u8;
    let count = candidate.bytes().take_while(|&b| b == bch).count();
    count >= min_len && candidate[count..].trim().is_empty()
}

/// Finds the byte offset right after the last guaranteed-safe blank-line split
/// boundary where no multi-line container (fence, math, `<details>`, media tag,
/// or list/indented block) is open.
pub fn find_safe_split_offset(text: &str) -> usize {
    if text.is_empty() {
        return 0;
    }
    let bytes = text.as_bytes();
    let mut pos = 0usize;
    let mut last_safe = 0usize;
    let mut open_fence: Option<(char, usize, bool)> = None;
    let mut in_dollar_math = false;
    let mut in_bracket_math = false;
    let mut in_details = false;
    let mut in_list_or_indented = false;

    while pos < bytes.len() {
        let line_end = match memchr::memchr(b'\n', &bytes[pos..]) {
            Some(rel) => pos + rel,
            None => bytes.len(),
        };
        let next_pos = if line_end < bytes.len() {
            line_end + 1
        } else {
            bytes.len()
        };
        let line = text[pos..line_end].trim_end_matches('\r');
        let trimmed = line.trim();

        if let Some((ch, min_len, native)) = open_fence {
            if closes_fence(line, ch, min_len, native) {
                open_fence = None;
            }
            pos = next_pos;
            continue;
        }
        if in_dollar_math {
            if line.contains("$$") {
                in_dollar_math = false;
            }
            pos = next_pos;
            continue;
        }
        if in_bracket_math {
            if line.contains("\\]") {
                in_bracket_math = false;
            }
            pos = next_pos;
            continue;
        }
        if in_details {
            if trimmed
                .get(..10)
                .is_some_and(|s| s.eq_ignore_ascii_case("</details>"))
            {
                in_details = false;
            }
            pos = next_pos;
            continue;
        }

        if trimmed.is_empty() {
            if !in_list_or_indented && next_pos < bytes.len() {
                last_safe = next_pos;
            }
            pos = next_pos;
            continue;
        }

        // Non-blank line resets list/indented risk if it starts at top-level without list marker.
        let is_list_or_indent = line.starts_with("    ")
            || line.starts_with('\t')
            || parse_list_line(line).is_some();
        if !is_list_or_indent {
            in_list_or_indented = false;
        }

        if let Some((ch, count, _lang, native)) = parse_fence_opener(line) {
            open_fence = Some((ch, count, native));
            pos = next_pos;
            continue;
        }
        if trimmed.starts_with("$$") {
            let rest = &trimmed[2..];
            if !(rest.ends_with("$$") && rest.len() >= 2) {
                in_dollar_math = true;
            }
            pos = next_pos;
            continue;
        }
        if trimmed.starts_with("\\[") {
            if !trimmed[2..].contains("\\]") {
                in_bracket_math = true;
            }
            pos = next_pos;
            continue;
        }
        if trimmed
            .get(..8)
            .is_some_and(|s| s.eq_ignore_ascii_case("<details"))
        {
            if !line.to_ascii_lowercase().contains("</details>") {
                in_details = true;
            }
            pos = next_pos;
            continue;
        }
        if is_list_or_indent {
            in_list_or_indented = true;
        }
        pos = next_pos;
    }

    last_safe
}

pub fn parse_markdown_blocks(raw_text: &str) -> Vec<CanonicalMarkdownBlock> {
    if raw_text.is_empty() {
        return Vec::new();
    }
    let cleaned_owned;
    let text = if raw_text.contains('<') {
        let s1 = re_chat_title().replace_all(raw_text, "");
        cleaned_owned = re_inflight_chat_title().replace_all(&s1, "").into_owned();
        cleaned_owned.as_str()
    } else {
        raw_text
    };

    let lines: Vec<&str> = text.split('\n').map(|l| l.trim_end_matches('\r')).collect();
    let mut result = Vec::new();
    let mut prose: Vec<&str> = Vec::new();

    let mut i = 0usize;
    while i < lines.len() {
        let line = lines[i];
        let trimmed_start = line.trim_start();

        // 1. Math block starting with $$
        if let Some(first_rest) = trimmed_start.strip_prefix("$$") {
            flush_prose(&mut prose, &mut result);
            if let Some(single) = first_rest.strip_suffix("$$") {
                if first_rest.len() >= 2 {
                    result.push(CanonicalMarkdownBlock::Math {
                        latex: single.trim().to_owned(),
                        is_display: true,
                    });
                    i += 1;
                    continue;
                }
            }
            let mut math_lines = Vec::new();
            if !first_rest.trim().is_empty() {
                math_lines.push(first_rest);
            }
            i += 1;
            while i < lines.len() && !lines[i].contains("$$") {
                math_lines.push(lines[i]);
                i += 1;
            }
            if i < lines.len() {
                if let Some((before, _)) = lines[i].split_once("$$") {
                    let t = before.trim();
                    if !t.is_empty() {
                        math_lines.push(t);
                    }
                }
                result.push(CanonicalMarkdownBlock::Math {
                    latex: math_lines.join("\n").trim().to_owned(),
                    is_display: true,
                });
                i += 1;
            } else {
                result.push(CanonicalMarkdownBlock::Code {
                    language: "latex".to_owned(),
                    code: math_lines.join("\n"),
                });
            }
            continue;
        }

        // 2. Math block starting with \[
        if let Some(first_rest) = trimmed_start.strip_prefix("\\[") {
            flush_prose(&mut prose, &mut result);
            if let Some((single, _)) = first_rest.split_once("\\]") {
                result.push(CanonicalMarkdownBlock::Math {
                    latex: single.trim().to_owned(),
                    is_display: true,
                });
                i += 1;
                continue;
            }
            let mut math_lines = Vec::new();
            if !first_rest.trim().is_empty() {
                math_lines.push(first_rest);
            }
            i += 1;
            while i < lines.len() && !lines[i].contains("\\]") {
                math_lines.push(lines[i]);
                i += 1;
            }
            if i < lines.len() {
                if let Some((before, _)) = lines[i].split_once("\\]") {
                    let t = before.trim();
                    if !t.is_empty() {
                        math_lines.push(t);
                    }
                }
                result.push(CanonicalMarkdownBlock::Math {
                    latex: math_lines.join("\n").trim().to_owned(),
                    is_display: true,
                });
                i += 1;
            } else {
                result.push(CanonicalMarkdownBlock::Code {
                    language: "latex".to_owned(),
                    code: math_lines.join("\n"),
                });
            }
            continue;
        }

        // 3. Fenced Code / Special blocks
        if let Some((ch, min_len, lang, native)) = parse_fence_opener(line) {
            flush_prose(&mut prose, &mut result);
            let mut code_lines = Vec::new();
            i += 1;
            while i < lines.len() && !closes_fence(lines[i], ch, min_len, native) {
                code_lines.push(lines[i]);
                i += 1;
            }
            let closed = i < lines.len();
            if closed {
                i += 1;
            }
            let raw_body = code_lines.join("\n");
            let lang_lower = lang.to_ascii_lowercase();
            let (lang_token, lang_rest) = match lang.split_once(' ') {
                Some((t, r)) => (t.trim().to_ascii_lowercase(), r.trim()),
                None => (lang_lower.clone(), ""),
            };

            if closed && matches!(lang_lower.as_str(), "math" | "latex" | "katex") {
                result.push(CanonicalMarkdownBlock::Math {
                    latex: raw_body,
                    is_display: true,
                });
            } else if is_memory_lang(lang) {
                result.push(CanonicalMarkdownBlock::MemoryChip {
                    body: raw_body,
                    complete: closed,
                });
            } else if lang_lower == "a2ui" {
                result.push(CanonicalMarkdownBlock::A2Ui {
                    json: raw_body.trim().to_owned(),
                    complete: closed,
                });
            } else if closed && lang_lower == "mermaid" {
                result.push(CanonicalMarkdownBlock::Mermaid {
                    code: raw_body.trim().to_owned(),
                });
            } else if matches!(lang_token.as_str(), "mcp_card" | "plugin_card") {
                result.push(CanonicalMarkdownBlock::McpCard {
                    json: raw_body.trim().to_owned(),
                    complete: closed,
                });
            } else if matches!(
                lang_token.as_str(),
                "interactive_ui"
                    | "interactive_app"
                    | "html_app"
                    | "canvas_app"
                    | "live_preview"
                    | "html_preview"
                    | "widget"
                    | "ui"
                    | "mini_app"
            ) {
                result.push(CanonicalMarkdownBlock::InteractiveUi {
                    html_code: raw_body.trim().to_owned(),
                    title: if lang_rest.is_empty() {
                        "交互式应用".to_owned()
                    } else {
                        lang_rest.to_owned()
                    },
                    complete: closed,
                    file_path: None,
                });
            } else if matches!(lang_token.as_str(), "copy" | "draft" | "prose")
                && !raw_body.trim().is_empty()
            {
                result.push(CanonicalMarkdownBlock::CopyCard {
                    title: (!lang_rest.is_empty()).then(|| lang_rest.to_owned()),
                    text: raw_body.trim().to_owned(),
                });
            } else {
                result.push(CanonicalMarkdownBlock::Code {
                    language: lang.to_owned(),
                    code: raw_body,
                });
            }
            continue;
        }

        // 4. <details> / <summary>
        if trimmed_start
            .get(..8)
            .is_some_and(|s| s.eq_ignore_ascii_case("<details"))
        {
            flush_prose(&mut prose, &mut result);
            let default_open = line.to_ascii_lowercase().contains("open");
            let mut summary = "Details".to_owned();
            let mut body_lines = Vec::new();
            i += 1;
            while i < lines.len()
                && !lines[i]
                    .trim_start()
                    .get(..10)
                    .is_some_and(|s| s.eq_ignore_ascii_case("</details>"))
            {
                let curr = lines[i];
                if curr
                    .trim_start()
                    .get(..9)
                    .is_some_and(|s| s.eq_ignore_ascii_case("<summary>"))
                {
                    summary = re_summary_tag().replace_all(curr, "").trim().to_owned();
                } else {
                    body_lines.push(curr);
                }
                i += 1;
            }
            result.push(CanonicalMarkdownBlock::Details {
                summary,
                body: body_lines.join("\n").trim().to_owned(),
                default_open,
            });
            if i < lines.len() {
                i += 1;
            }
            continue;
        }

        // 4b. HTML <video>
        if trimmed_start
            .get(..6)
            .is_some_and(|s| s.eq_ignore_ascii_case("<video"))
        {
            if let Some((block, next_i)) = parse_html_media(&lines, i, true) {
                flush_prose(&mut prose, &mut result);
                result.push(block);
                i = next_i;
                continue;
            }
        }

        // 4c. HTML <audio>
        if trimmed_start
            .get(..6)
            .is_some_and(|s| s.eq_ignore_ascii_case("<audio"))
        {
            if let Some((block, next_i)) = parse_html_media(&lines, i, false) {
                flush_prose(&mut prose, &mut result);
                result.push(block);
                i = next_i;
                continue;
            }
        }

        // 5. Standalone Markdown media lines
        if trimmed_start.starts_with("[![") {
            if let Some(caps) = re_linked_image().captures(line) {
                flush_prose(&mut prose, &mut result);
                let alt = caps.get(1).map(|m| m.as_str()).unwrap_or("");
                let img_url = caps.get(2).map(|m| m.as_str()).unwrap_or("");
                let link_url = caps.get(3).map(|m| m.as_str()).unwrap_or("");
                if let Some(yt_id) =
                    extract_youtube_video_id(link_url).or_else(|| extract_youtube_video_id(img_url))
                {
                    result.push(CanonicalMarkdownBlock::YouTubeVideo {
                        original_url: if !link_url.trim().is_empty() {
                            link_url.to_owned()
                        } else {
                            format!("https://www.youtube.com/watch?v={yt_id}")
                        },
                        video_id: yt_id,
                        title: (!alt.trim().is_empty()).then(|| alt.to_owned()),
                        custom_thumbnail_url: (!img_url.trim().is_empty())
                            .then(|| img_url.to_owned()),
                    });
                } else {
                    result.push(CanonicalMarkdownBlock::Image {
                        alt: alt.to_owned(),
                        url: img_url.to_owned(),
                    });
                }
                i += 1;
                continue;
            }
        }

        if trimmed_start.starts_with("![") {
            if let Some(caps) = re_md_video().captures(line) {
                flush_prose(&mut prose, &mut result);
                result.push(CanonicalMarkdownBlock::Video {
                    alt: caps.get(1).map(|m| m.as_str()).unwrap_or("").to_owned(),
                    url: caps.get(2).map(|m| m.as_str()).unwrap_or("").to_owned(),
                });
                i += 1;
                continue;
            }
            if let Some(caps) = re_md_audio().captures(line) {
                flush_prose(&mut prose, &mut result);
                result.push(CanonicalMarkdownBlock::Audio {
                    alt: caps.get(1).map(|m| m.as_str()).unwrap_or("").to_owned(),
                    url: caps.get(2).map(|m| m.as_str()).unwrap_or("").to_owned(),
                });
                i += 1;
                continue;
            }
            if let Some(caps) = re_md_image_url().captures(line) {
                flush_prose(&mut prose, &mut result);
                let alt = caps.get(1).map(|m| m.as_str()).unwrap_or("");
                let url = caps.get(2).map(|m| m.as_str()).unwrap_or("");
                if let Some(yt_id) = extract_youtube_video_id(url) {
                    result.push(CanonicalMarkdownBlock::YouTubeVideo {
                        original_url: if url.contains("youtube.com/watch")
                            || url.contains("youtu.be")
                        {
                            url.to_owned()
                        } else {
                            format!("https://www.youtube.com/watch?v={yt_id}")
                        },
                        video_id: yt_id,
                        title: (!alt.trim().is_empty()).then(|| alt.to_owned()),
                        custom_thumbnail_url: url
                            .contains("img.youtube.com")
                            .then(|| url.to_owned()),
                    });
                } else {
                    result.push(CanonicalMarkdownBlock::Image {
                        alt: alt.to_owned(),
                        url: url.to_owned(),
                    });
                }
                i += 1;
                continue;
            }
            if let Some(caps) = re_md_image_path().captures(line) {
                flush_prose(&mut prose, &mut result);
                result.push(CanonicalMarkdownBlock::Image {
                    alt: caps.get(1).map(|m| m.as_str()).unwrap_or("").to_owned(),
                    url: caps.get(2).map(|m| m.as_str()).unwrap_or("").to_owned(),
                });
                i += 1;
                continue;
            }
        }

        prose.push(line);
        i += 1;
    }

    flush_prose(&mut prose, &mut result);
    result
}

fn parse_html_media(
    lines: &[&str],
    start: usize,
    is_video: bool,
) -> Option<(CanonicalMarkdownBlock, usize)> {
    let close_tag = if is_video { "</video>" } else { "</audio>" };
    let mut end = start;
    while end < lines.len()
        && end - start < 20
        && !lines[end].to_ascii_lowercase().contains(close_tag)
    {
        end += 1;
    }
    if end >= lines.len() || end - start >= 20 {
        end = start;
    }
    let html = lines[start..=end].join("\n");
    let open_re = if is_video {
        re_video_open_tag()
    } else {
        re_audio_open_tag()
    };
    let open_tag = open_re.find(&html).map(|m| m.as_str()).unwrap_or("");
    let src = re_html_src_attr()
        .captures(open_tag)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str())
        .or_else(|| {
            re_source_tag().find_iter(&html).find_map(|m| {
                re_html_src_attr()
                    .captures(m.as_str())
                    .and_then(|c| c.get(1))
                    .map(|g| g.as_str())
            })
        })?;
    if src.trim().is_empty() {
        return None;
    }
    let title = re_html_title_attr()
        .captures(open_tag)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str())
        .unwrap_or("")
        .to_owned();
    let block = if is_video {
        CanonicalMarkdownBlock::Video {
            alt: title,
            url: src.trim().to_owned(),
        }
    } else {
        CanonicalMarkdownBlock::Audio {
            alt: title,
            url: src.trim().to_owned(),
        }
    };
    Some((block, end + 1))
}

fn flush_prose(prose: &mut Vec<&str>, out: &mut Vec<CanonicalMarkdownBlock>) {
    if prose.is_empty() {
        return;
    }
    parse_prose_lines(prose, out);
    prose.clear();
}

enum ListItemKind {
    Task { checked: bool },
    Bullet,
    Numbered { number: String },
}

fn parse_list_line(line: &str) -> Option<(u8, ListItemKind, &str)> {
    let mut spaces = 0usize;
    let mut byte_idx = 0usize;
    for (idx, ch) in line.char_indices() {
        match ch {
            ' ' => {
                spaces += 1;
                byte_idx = idx + 1;
            }
            '\t' => {
                spaces += 2;
                byte_idx = idx + 1;
            }
            _ => break,
        }
    }
    let rest = &line[byte_idx..];
    let indent = ((spaces / 2).min(5)) as u8;

    // Bullet or Task: -, *, + followed by space/tab
    if let Some(first) = rest.as_bytes().first().copied() {
        if matches!(first, b'-' | b'*' | b'+') {
            if let Some(after) = rest.get(1..) {
                if after.starts_with(' ') || after.starts_with('\t') {
                    let content = after.trim_start_matches([' ', '\t']);
                    if let Some(task_rest) = content
                        .strip_prefix("[ ]")
                        .or_else(|| content.strip_prefix("[x]"))
                        .or_else(|| content.strip_prefix("[X]"))
                    {
                        if task_rest.starts_with(' ') || task_rest.starts_with('\t') {
                            let checked = !content.starts_with("[ ]");
                            return Some((
                                indent,
                                ListItemKind::Task { checked },
                                task_rest.trim_start_matches([' ', '\t']),
                            ));
                        }
                    }
                    return Some((indent, ListItemKind::Bullet, content));
                }
            }
        }
    }

    // Ordered list: 1-9 digits followed by '.' or ')' and space/tab
    let digit_len = rest.bytes().take_while(|b| b.is_ascii_digit()).count();
    if (1..=9).contains(&digit_len) {
        let after_digits = &rest[digit_len..];
        if let Some(delim) = after_digits.as_bytes().first().copied() {
            if matches!(delim, b'.' | b')') {
                if let Some(after_delim) = after_digits.get(1..) {
                    if after_delim.starts_with(' ') || after_delim.starts_with('\t') {
                        let number = format!("{}{}", &rest[..digit_len], delim as char);
                        let content = after_delim.trim_start_matches([' ', '\t']);
                        return Some((indent, ListItemKind::Numbered { number }, content));
                    }
                }
            }
        }
    }

    None
}

fn is_thematic_break(line: &str) -> bool {
    let leading = line.bytes().take_while(|&b| b == b' ').count();
    if leading > 3 || line.starts_with('\t') {
        return false;
    }
    let rest = &line[leading..];
    let mut marker: Option<u8> = None;
    let mut count = 0usize;
    for b in rest.bytes() {
        if b == b' ' || b == b'\t' {
            continue;
        }
        if matches!(b, b'-' | b'*' | b'_') {
            match marker {
                None => {
                    marker = Some(b);
                    count = 1;
                }
                Some(m) if m == b => count += 1,
                _ => return false,
            }
        } else {
            return false;
        }
    }
    count >= 3
}

fn parse_atx_heading(line: &str) -> Option<(u8, String)> {
    let leading = line.bytes().take_while(|&b| b == b' ').count();
    if leading > 3 || line.starts_with('\t') {
        return None;
    }
    let rest = &line[leading..];
    let hashes = rest.bytes().take_while(|&b| b == b'#').count();
    if !(1..=6).contains(&hashes) {
        return None;
    }
    let after = &rest[hashes..];
    if !after.is_empty() && !after.starts_with(' ') && !after.starts_with('\t') {
        return None;
    }
    let trimmed = after.trim();
    let cleaned = trimmed.trim_end_matches('#').trim_end();
    let text = if cleaned.len() < trimmed.len()
        && (cleaned.is_empty() || trimmed[cleaned.len()..].starts_with(' ') || trimmed[cleaned.len()..].starts_with('\t') || trimmed.bytes().all(|b| b == b'#'))
    {
        cleaned
    } else {
        trimmed
    };
    Some((hashes as u8, text.to_owned()))
}

fn setext_underline_level(line: &str) -> Option<u8> {
    let leading = line.bytes().take_while(|&b| b == b' ').count();
    if leading > 3 || line.starts_with('\t') {
        return None;
    }
    let trimmed = line[leading..].trim_end();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.bytes().all(|b| b == b'=') {
        Some(1)
    } else if trimmed.bytes().all(|b| b == b'-') {
        Some(2)
    } else {
        None
    }
}

fn split_table_row(line: &str) -> Vec<String> {
    let mut s = line.trim();
    if let Some(stripped) = s.strip_prefix('|') {
        s = stripped;
    }
    if s.ends_with('|') && !s.ends_with("\\|") {
        s = &s[..s.len() - 1];
    }
    let mut cells = Vec::new();
    let mut current = String::new();
    let mut chars = s.chars().peekable();
    while let Some(c) = chars.next() {
        if c == '\\' && chars.peek() == Some(&'|') {
            chars.next();
            current.push('|');
        } else if c == '|' {
            cells.push(current.trim().to_owned());
            current.clear();
        } else {
            current.push(c);
        }
    }
    cells.push(current.trim().to_owned());
    cells
}

fn parse_table_delimiter_row(line: &str) -> Option<Vec<String>> {
    if !line.contains('-') {
        return None;
    }
    let raw_cells = split_table_row(line);
    if raw_cells.is_empty() || (raw_cells.len() == 1 && !line.contains('|')) {
        return None;
    }
    let mut alignments = Vec::with_capacity(raw_cells.len());
    for cell in raw_cells {
        let t = cell.trim();
        if t.is_empty() {
            return None;
        }
        let left = t.starts_with(':');
        let right = t.ends_with(':');
        let after_left = t.strip_prefix(':').unwrap_or(t);
        let core = after_left.strip_suffix(':').unwrap_or(after_left);
        if core.is_empty() || !core.bytes().all(|b| b == b'-') {
            return None;
        }
        alignments.push(match (left, right) {
            (true, true) => "CENTER".to_owned(),
            (false, true) => "RIGHT".to_owned(),
            _ => "LEFT".to_owned(),
        });
    }
    Some(alignments)
}

fn push_text_or_alert(text: String, quoted: bool, out: &mut Vec<CanonicalMarkdownBlock>) {
    if let Some(caps) = re_alert_marker().captures(&text) {
        let full = caps.get(0).unwrap();
        let raw_kind = caps.get(1).unwrap().as_str().to_ascii_uppercase();
        let alert_type = if raw_kind == "INFO" {
            "NOTE".to_owned()
        } else {
            raw_kind
        };
        let rest = text[full.end()..].trim().to_owned();
        out.push(CanonicalMarkdownBlock::Alert {
            alert_type,
            title: None,
            text: rest,
        });
    } else if quoted {
        out.push(CanonicalMarkdownBlock::Blockquote {
            text: text.trim().to_owned(),
        });
    } else {
        out.push(CanonicalMarkdownBlock::Paragraph { text });
    }
}

fn is_prose_block_start(lines: &[&str], i: usize) -> bool {
    let line = lines[i];
    if line.trim().is_empty() {
        return true;
    }
    if is_thematic_break(line) || parse_atx_heading(line).is_some() || parse_list_line(line).is_some()
    {
        return true;
    }
    let leading = line.bytes().take_while(|&b| b == b' ').count();
    if leading <= 3 && !line.starts_with('\t') && line[leading..].starts_with('>') {
        return true;
    }
    if i + 1 < lines.len()
        && line.contains('|')
        && parse_table_delimiter_row(lines[i + 1]).is_some()
    {
        return true;
    }
    false
}

fn parse_prose_lines(lines: &[&str], out: &mut Vec<CanonicalMarkdownBlock>) {
    let mut i = 0usize;
    while i < lines.len() {
        let line = lines[i];
        if line.trim().is_empty() {
            i += 1;
            continue;
        }

        // Link reference definition
        if re_link_ref_def().is_match(line) {
            i += 1;
            continue;
        }

        // Indented code block (4 spaces or tab)
        if line.starts_with("    ") || line.starts_with('\t') {
            let mut code_lines = Vec::new();
            while i < lines.len() {
                let curr = lines[i];
                if let Some(stripped) = curr.strip_prefix("    ") {
                    code_lines.push(stripped);
                    i += 1;
                } else if let Some(stripped) = curr.strip_prefix('\t') {
                    code_lines.push(stripped);
                    i += 1;
                } else if curr.trim().is_empty() {
                    code_lines.push("");
                    i += 1;
                } else {
                    break;
                }
            }
            while code_lines.last().is_some_and(|l| l.is_empty()) {
                code_lines.pop();
            }
            out.push(CanonicalMarkdownBlock::Code {
                language: String::new(),
                code: code_lines.join("\n"),
            });
            continue;
        }

        // Thematic break
        if is_thematic_break(line) {
            out.push(CanonicalMarkdownBlock::HorizontalRule);
            i += 1;
            continue;
        }

        // ATX Heading
        if let Some((level, text)) = parse_atx_heading(line) {
            if re_alert_marker().is_match(&text) {
                push_text_or_alert(text, false, out);
            } else {
                out.push(CanonicalMarkdownBlock::Header { level, text });
            }
            i += 1;
            continue;
        }

        // Blockquote
        let leading = line.bytes().take_while(|&b| b == b' ').count();
        if leading <= 3 && !line.starts_with('\t') && line[leading..].starts_with('>') {
            let mut q_lines = Vec::new();
            while i < lines.len() {
                let curr = lines[i];
                let trimmed = curr.trim_start();
                if let Some(after_gt) = trimmed.strip_prefix('>') {
                    q_lines.push(after_gt.strip_prefix(' ').unwrap_or(after_gt.trim_start()));
                    i += 1;
                } else {
                    break;
                }
            }
            push_text_or_alert(q_lines.join("\n"), true, out);
            continue;
        }

        // GFM Table
        if i + 1 < lines.len() && line.contains('|') {
            if let Some(alignments) = parse_table_delimiter_row(lines[i + 1]) {
                let headers = split_table_row(line);
                if headers.len() == alignments.len() {
                    i += 2;
                    let mut rows = Vec::new();
                    while i < lines.len() {
                        let row_line = lines[i];
                        if row_line.trim().is_empty() || !row_line.contains('|') {
                            break;
                        }
                        if is_thematic_break(row_line)
                            || parse_atx_heading(row_line).is_some()
                            || row_line.trim_start().starts_with('>')
                        {
                            break;
                        }
                        let mut cells = split_table_row(row_line);
                        if cells.len() < headers.len() {
                            cells.resize(headers.len(), String::new());
                        } else if cells.len() > headers.len() {
                            cells.truncate(headers.len());
                        }
                        rows.push(cells);
                        i += 1;
                    }
                    out.push(CanonicalMarkdownBlock::Table {
                        headers,
                        rows,
                        alignments,
                    });
                    continue;
                }
            }
        }

        // List item (Task / Bullet / Ordered)
        if let Some((indent, kind, first_content)) = parse_list_line(line) {
            let mut item_lines = vec![first_content];
            i += 1;
            while i < lines.len() {
                let next = lines[i];
                if next.trim().is_empty() || is_prose_block_start(lines, i) {
                    break;
                }
                item_lines.push(next.trim());
                i += 1;
            }
            let text = item_lines.join("\n");
            match kind {
                ListItemKind::Task { checked } => out.push(CanonicalMarkdownBlock::Task {
                    is_checked: checked,
                    text,
                    indent,
                }),
                ListItemKind::Bullet => out.push(CanonicalMarkdownBlock::Bullet { indent, text }),
                ListItemKind::Numbered { number } => out.push(CanonicalMarkdownBlock::Numbered {
                    number,
                    text,
                    indent,
                }),
            }
            continue;
        }

        // Paragraph (with Setext heading check)
        let mut para_lines = vec![line.trim()];
        i += 1;
        let mut setext_level = None;
        while i < lines.len() {
            let next = lines[i];
            if let Some(level) = setext_underline_level(next) {
                setext_level = Some(level);
                i += 1;
                break;
            }
            if is_prose_block_start(lines, i) {
                break;
            }
            para_lines.push(next.trim());
            i += 1;
        }
        let text = para_lines.join("\n");
        if let Some(level) = setext_level {
            if re_alert_marker().is_match(&text) {
                push_text_or_alert(text, false, out);
            } else {
                out.push(CanonicalMarkdownBlock::Header { level, text });
            }
        } else {
            push_text_or_alert(text, false, out);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn finalization_receipt_keeps_all_text_blocks_once() {
        let mut first = IncrementalMarkdownState::default();
        let mut second = IncrementalMarkdownState::default();
        let mut third = IncrementalMarkdownState::default();
        let (_, a) = first.update("m", 0, "first");
        let (_, b) = second.update("m", 2, "second");
        let (_, c) = third.update("m", 4, "third");
        let combined = c.with_previous(Some(b.with_previous(Some(a))));
        let encoded = serde_json::to_value(&combined).unwrap();
        assert_eq!(encoded["blockIndex"], 4);
        assert_eq!(encoded["additionalPatches"][0]["blockIndex"], 0);
        assert_eq!(encoded["additionalPatches"][1]["blockIndex"], 2);
        assert!(encoded["additionalPatches"][1].get("additionalPatches").is_none());
        assert_eq!(serde_json::from_value::<MarkdownBlockPatch>(encoded).unwrap(), combined);
    }


    #[test]
    fn parses_headings_lists_tables_alerts_and_fences() {
        let md = "\
<chat_title>Ignored Title</chat_title>
# Main Title

> [!WARNING]
> Check your keys

- First bullet
  - [x] Done task
1. Step one

| Name | Score |
| :--- | ---: |
| Alice | 98 |

```rust
fn main() {}
```

```copy Summary Note
Ready to copy prose.
```

---";

        let blocks = parse_markdown_blocks(md);
        assert_eq!(
            blocks,
            vec![
                CanonicalMarkdownBlock::Header {
                    level: 1,
                    text: "Main Title".to_owned(),
                },
                CanonicalMarkdownBlock::Alert {
                    alert_type: "WARNING".to_owned(),
                    title: None,
                    text: "Check your keys".to_owned(),
                },
                CanonicalMarkdownBlock::Bullet {
                    indent: 0,
                    text: "First bullet".to_owned(),
                },
                CanonicalMarkdownBlock::Task {
                    is_checked: true,
                    text: "Done task".to_owned(),
                    indent: 1,
                },
                CanonicalMarkdownBlock::Numbered {
                    number: "1.".to_owned(),
                    text: "Step one".to_owned(),
                    indent: 0,
                },
                CanonicalMarkdownBlock::Table {
                    headers: vec!["Name".to_owned(), "Score".to_owned()],
                    rows: vec![vec!["Alice".to_owned(), "98".to_owned()]],
                    alignments: vec!["LEFT".to_owned(), "RIGHT".to_owned()],
                },
                CanonicalMarkdownBlock::Code {
                    language: "rust".to_owned(),
                    code: "fn main() {}".to_owned(),
                },
                CanonicalMarkdownBlock::CopyCard {
                    title: Some("Summary Note".to_owned()),
                    text: "Ready to copy prose.".to_owned(),
                },
                CanonicalMarkdownBlock::HorizontalRule,
            ]
        );
    }

    #[test]
    fn parses_math_special_fences_details_and_media() {
        let md = "\
$$E = mc^2$$

```mermaid
graph TD; A-->B;
```

```agclio-memory
file: prefs.md
---
Dark mode
```

<details open>
<summary>More info</summary>
Hidden body
</details>

![Demo](https://example.com/demo.mp4)
[![Watch](https://img.youtube.com/vi/dQw4w9WgXcQ/hqdefault.jpg)](https://youtu.be/dQw4w9WgXcQ)";

        let blocks = parse_markdown_blocks(md);
        assert_eq!(
            blocks,
            vec![
                CanonicalMarkdownBlock::Math {
                    latex: "E = mc^2".to_owned(),
                    is_display: true,
                },
                CanonicalMarkdownBlock::Mermaid {
                    code: "graph TD; A-->B;".to_owned(),
                },
                CanonicalMarkdownBlock::MemoryChip {
                    body: "file: prefs.md\n---\nDark mode".to_owned(),
                    complete: true,
                },
                CanonicalMarkdownBlock::Details {
                    summary: "More info".to_owned(),
                    body: "Hidden body".to_owned(),
                    default_open: true,
                },
                CanonicalMarkdownBlock::Video {
                    alt: "Demo".to_owned(),
                    url: "https://example.com/demo.mp4".to_owned(),
                },
                CanonicalMarkdownBlock::YouTubeVideo {
                    video_id: "dQw4w9WgXcQ".to_owned(),
                    original_url: "https://youtu.be/dQw4w9WgXcQ".to_owned(),
                    title: Some("Watch".to_owned()),
                    custom_thumbnail_url: Some(
                        "https://img.youtube.com/vi/dQw4w9WgXcQ/hqdefault.jpg".to_owned()
                    ),
                },
            ]
        );
    }

    #[test]
    fn incremental_state_emits_minimal_tail_patch_and_matches_full_parse() {
        let mut state = IncrementalMarkdownState::default();
        let mut acc = String::new();
        let chunks = [
            "# Title\n\nFirst para",
            "graph.\n\n```rust\nlet x = ",
            "1;\n```\n\nTail ",
            "line.",
        ];
        let mut reconstructed: Vec<CanonicalMarkdownBlock> = Vec::new();
        for (idx, chunk) in chunks.iter().enumerate() {
            acc.push_str(chunk);
            let (full, patch) = state.update("m1", 0, &acc);
            reconstructed.truncate(patch.keep_prefix);
            reconstructed.extend(patch.tail.clone());
            assert_eq!(reconstructed, full);
            assert_eq!(full, parse_markdown_blocks(&acc));
            if idx == 3 {
                // Title + First paragraph + Code block should stay in settled prefix!
                assert!(patch.keep_prefix >= 3);
                assert_eq!(patch.tail.len(), 1);
            }
        }
    }

    #[test]
    fn store_finish_projects_all_interleaved_text_blocks() {
        use crate::session_runtime::{
            store::SessionStore,
            types::{ProviderId, SessionDelta, SessionKey},
        };
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Codex, "conv-md-multi").unwrap();
        for delta in [
            SessionDelta::MessageAppend { message_id: "m".to_owned(), role: "assistant".to_owned(),
                turn_id: Some("t".to_owned()), delta: "first".to_owned() },
            SessionDelta::ThoughtAppend { message_id: "m".to_owned(), turn_id: Some("t".to_owned()), delta: "reason".to_owned() },
            SessionDelta::MessageAppend { message_id: "m".to_owned(), role: "assistant".to_owned(),
                turn_id: Some("t".to_owned()), delta: "second".to_owned() },
        ] {
            store.apply_delta(&key, delta);
        }
        let finish = store.apply_delta(&key, SessionDelta::MessageFinish { message_id: "m".to_owned(), final_text: None });
        let receipt = finish.markdown_block_patch.as_ref().expect("finalization receipt");
        assert_eq!(receipt.block_index, 2);
        assert_eq!(receipt.additional_patches.len(), 1);
        assert_eq!(receipt.additional_patches[0].block_index, 0);
    }

    #[test]
    fn store_streaming_append_and_finish_emit_incremental_markdown_block_patches() {
        use crate::session_runtime::{
            store::SessionStore,
            types::{MessageBlock, ProviderId, SessionDelta, SessionKey},
        };
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Codex, "conv-md-stream").unwrap();

        let e1 = store.apply_delta(
            &key,
            SessionDelta::MessageAppend {
                message_id: "m1".to_owned(),
                role: "assistant".to_owned(),
                turn_id: Some("t1".to_owned()),
                delta: "# Heading\n\nFirst paragraph.\n\nSecond ".to_owned(),
            },
        );
        let p1 = e1.markdown_block_patch.as_ref().expect("patch 1");
        assert_eq!(p1.message_id, "m1");
        assert_eq!(p1.block_index, 0);
        assert_eq!(p1.keep_prefix, 0);
        assert_eq!(p1.tail.len(), 3);

        let e2 = store.apply_delta(
            &key,
            SessionDelta::MessageAppend {
                message_id: "m1".to_owned(),
                role: "assistant".to_owned(),
                turn_id: Some("t1".to_owned()),
                delta: "paragraph done.".to_owned(),
            },
        );
        let p2 = e2.markdown_block_patch.as_ref().expect("patch 2");
        assert_eq!(p2.keep_prefix, 2);
        assert_eq!(
            p2.tail,
            vec![CanonicalMarkdownBlock::Paragraph {
                text: "Second paragraph done.".to_owned()
            }]
        );

        let e3 = store.apply_delta(
            &key,
            SessionDelta::MessageFinish {
                message_id: "m1".to_owned(),
                final_text: None,
            },
        );
        assert!(e3.markdown_block_patch.is_some());

        let snap = store.snapshot(&key).unwrap();
        let msg = &snap.messages[0];
        match &msg.blocks[0] {
            MessageBlock::Text { markdown_blocks, .. } => {
                assert_eq!(markdown_blocks.len(), 3);
                assert_eq!(
                    markdown_blocks[2],
                    CanonicalMarkdownBlock::Paragraph {
                        text: "Second paragraph done.".to_owned()
                    }
                );
            }
            other => panic!("expected Text block, got {other:?}"),
        }
    }
}
