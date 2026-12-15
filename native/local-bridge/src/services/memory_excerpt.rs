//! Positions refer to the normalized Markdown body returned by memory_read(id).
use super::{json, io, Value, MemoryItem};

pub(super) struct Excerpt {
    pub text: String,
    pub first: usize,
    pub last: usize,
    pub partial: bool,
}

// Prefer an intact paragraph. Score overlapping windows inside long paragraphs,
// lists and fenced blocks so the winning match is actually in the returned text.
pub(super) fn excerpt(body: &str, terms: &[String], cap: usize) -> Excerpt {
    debug_assert!(cap >= 4);
    let width = cap.saturating_sub(2).max(2);
    let mut best = (0usize, 0usize, 0usize);
    let mut start = 0;
    let mut end = 0;
    let mut fence = None;
    let mut consider = |from: usize, to: usize| {
        let block = &body[from..to];
        let mut offset = 0;
        while offset < block.len() {
            let tail = &block[offset..];
            let size = tail.char_indices().nth(width).map_or(tail.len(), |(i, _)| i);
            let chunk = &tail[..size];
            let lower = chunk.to_lowercase();
            let score = terms.iter().filter(|s| lower.contains(s.as_str())).count();
            if score > best.0 {
                best = (score, from + offset, from + offset + size);
            }
            if size == tail.len() || score == terms.len() { break; }
            offset += chunk.char_indices().nth(width / 2).map_or(size, |(i, _)| i);
        }
    };
    if !terms.is_empty() {
        for line in body.split_inclusive('\n') {
            let trimmed = line.trim();
            let marker = trimmed.chars().next().filter(|c| matches!(*c, '~' | '\x60'));
            let run = trimmed.chars().take_while(|c| Some(*c) == marker).count();
            if let Some((c, n)) = fence {
                if marker == Some(c) && run >= n && run == trimmed.len() {
                    fence = None;
                }
            } else {
                let heading = trimmed.trim_start_matches('#');
                if trimmed.is_empty() || run >= 3 || (heading.len() < trimmed.len() && heading.starts_with(' ')) {
                    consider(start, end);
                    start = if trimmed.is_empty() { end + line.len() } else { end };
                }
                if let Some(c) = marker.filter(|_| run >= 3) { fence = Some((c, run)); }
            }
            end += line.len();
        }
        consider(start, end);
    }
    let (_, mut left, mut right) = best;
    if best.0 == 0 {
        right = body.char_indices().nth(cap).map_or(body.len(), |(i, _)| i);
        if right < body.len() { right = body[..right].char_indices().next_back().map_or(0, |(i, _)| i); }
    } else {
        // Keep a heading with its following paragraph, including a blank separator.
        let prefix = body[..left].trim_end();
        let heading = prefix.rsplit('\n').next().unwrap_or("");
        if heading.trim_start().starts_with('#') {
            let pos = prefix.len() - heading.len();
            if body[pos..right].chars().count() <= width { left = pos; }
        }
        // A heading match often ends at a blank line. Include its explanation.
        if body[left..right].trim_start().starts_with('#') && body[left..right].trim().lines().count() == 1 {
            let rest = &body[left..];
            right = left + rest.char_indices().nth(width).map_or(rest.len(), |(i, _)| i);
        }
    }
    let selected = body[left..right].trim_end();
    right = left + selected.len();
    let first = 1 + body[..left].bytes().filter(|b| *b == b'\n').count();
    let last = first + selected.bytes().filter(|b| *b == b'\n').count();
    let mut text = String::new();
    if left > 0 { text.push('…'); }
    text.push_str(selected);
    if right < body.len() { text.push('…'); }
    Excerpt { text, first, last, partial: left > 0 || right < body.len() }
}

// Called only after profile resolution, locking and exact inventory ID lookup.
pub(super) fn read(note: &MemoryItem, args: &Value) -> io::Result<Value> {
    let mut result = json!({
        "id": note.id, "scope": note.scope, "project": note.project,
        "description": note.description, "updated": note.updated
    });
    if args.get("start_line").is_none() && args.get("end_line").is_none() {
        result["text"] = json!(note.text);
        return Ok(result);
    }
    let invalid = || io::Error::new(io::ErrorKind::InvalidInput,
        "Provide both start_line and end_line (inclusive body lines, 1-based, at most 64 lines)");
    let line = |key: &str| args.get(key).and_then(Value::as_u64)
        .and_then(|n| usize::try_from(n).ok()).filter(|n| *n > 0).ok_or_else(invalid);
    let first = line("start_line")?;
    let last = line("end_line")?;
    if last < first || last - first >= 64 { return Err(invalid()); }
    let mut lines = note.text.lines().skip(first - 1);
    let mut text = String::new();
    let mut used = 0;
    for n in first..=last {
        let value = lines.next().ok_or_else(invalid)?;
        if n > first { text.push('\n'); used += 1; }
        used += value.chars().take(4097 - used).count();
        if used > 4096 {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "Range exceeds 4096 characters; narrow the range or request the full note by id"));
        }
        text.push_str(value);
    }
    result["text"] = json!(text);
    result["start_line"] = json!(first);
    result["end_line"] = json!(last);
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::Path;

    #[test]
    fn excerpt_targets_late_chinese_and_exact_lines() {
        let long = format!("{}\n\n## 安卓\n\n- 签名不变\n- 编译版本固定\n\n无关内容", "旧".repeat(2000));
        let hit = excerpt(&long, &["编译".into(), "版本".into()], 180);
        assert!(hit.text.contains("## 安卓") && hit.text.contains("编译版本固定"));
        assert!(!hit.text.contains('旧') && !hit.text.contains("无关内容"));
        assert_eq!((hit.first, hit.last), (3, 6));
        assert!(hit.partial && hit.text.chars().count() <= 180);
    }

    #[test]
    fn excerpt_handles_long_unbroken_text_and_fenced_code() {
        for body in [
            format!("{}权限开关", "长".repeat(2600)),
            format!("~~~sh\n# comment\n\n{}\n权限开关\n~~~", "x".repeat(1000)),
        ] {
            for cap in [180, 600] {
                let hit = excerpt(&body, &["权限".into(), "开关".into()], cap);
                assert!(hit.text.contains("权限开关"));
                assert!(hit.text.chars().count() <= cap);
            }
        }
    }

    #[test]
    fn ranges_are_strict_and_legacy_reads_remain_full() {
        let text = format!("一\n\n三\n{}", "界".repeat(4097));
        let note = super::super::parse_memory_item(Path::new("global/test.md"),
            "test.md".into(), "global".into(), String::new(), &text, 1);
        let full = read(&note, &json!({})).unwrap();
        assert_eq!(full["text"], text);
        assert!(full.get("start_line").is_none());
        let part = read(&note, &json!({"start_line":2,"end_line":3})).unwrap();
        assert_eq!(part["text"], "\n三");
        for args in [
            json!({"start_line":1}), json!({"end_line":2}), json!({"start_line":0,"end_line":1}),
            json!({"start_line":3,"end_line":2}), json!({"start_line":4,"end_line":4}),
            json!({"start_line":5,"end_line":5}), json!({"start_line":"1","end_line":2}),
            json!({"start_line":1,"end_line":65}),
        ] { assert!(read(&note, &args).is_err()); }
    }
}
