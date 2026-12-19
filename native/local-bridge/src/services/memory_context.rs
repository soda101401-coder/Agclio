//! Context builders share storage and scope rules but have different prompt budgets.
use super::*;
use super::super::super::memory_excerpt::excerpt;

// Lightweight lexical recall (including Chinese), not an embedding model.
fn recall_terms(query: &str) -> Vec<String> {
    let mut terms = Vec::new();
    let mut word = String::new();
    let mut han = Vec::new();
    fn flush_word(word: &mut String, terms: &mut Vec<String>) {
        if word.chars().count() >= 2 && !matches!(word.as_str(),
            "the" | "and" | "for" | "with" | "this" | "that" | "you" | "your" | "can" | "please" | "how" | "what" | "is" | "to" | "of" | "in" | "it" | "do" | "me") {
            terms.push(std::mem::take(word));
        } else { word.clear(); }
    }
    fn flush_han(han: &mut Vec<char>, terms: &mut Vec<String>) {
        for pair in han.windows(2) {
            let term: String = pair.iter().collect();
            if !matches!(term.as_str(), "一下" | "这个" | "那个" | "我们" | "可以" | "怎么" | "看看" | "帮我" | "还是" | "什么" | "现在" | "之前" | "继续") {
                terms.push(term);
            }
        }
        han.clear();
    }
    for c in query.chars().flat_map(char::to_lowercase).take(1200) {
        if matches!(c, '\u{3400}'..='\u{9fff}' | '\u{20000}'..='\u{2fa1f}') {
            flush_word(&mut word, &mut terms);
            han.push(c);
        } else {
            flush_han(&mut han, &mut terms);
            if c.is_alphanumeric() { word.push(c); } else { flush_word(&mut word, &mut terms); }
        }
    }
    flush_word(&mut word, &mut terms);
    flush_han(&mut han, &mut terms);
    terms.sort();
    terms.dedup();
    terms
}

fn recall_score(note: &MemoryItem, terms: &[String]) -> usize {
    let title = recall_terms(&format!("{} {}", note.file, note.description));
    // The query is capped, but stored notes can be longer; search their whole
    // text rather than only the prefix sent to the model.
    let text = note.text.to_lowercase();
    let words: std::collections::HashSet<&str> = text.split(|c: char| !c.is_alphanumeric() ||
        matches!(c, '\u{3400}'..='\u{9fff}' | '\u{20000}'..='\u{2fa1f}')).filter(|s| !s.is_empty()).collect();
    let mut strong = 0usize;
    let mut weak = 0usize;
    for term in terms {
        if title.binary_search(term).is_ok() { strong += 1; }
        else if (term.chars().any(|c| matches!(c, '\u{3400}'..='\u{9fff}' | '\u{20000}'..='\u{2fa1f}'))
            && text.contains(term.as_str())) || words.contains(term.as_str()) { weak += 1; }
    }
    // A title match or two body matches is enough; project membership alone
    // is not evidence of relevance. A single body match is too noisy.
    if strong == 0 && weak < 2 { 0 } else { strong * 4 + weak * 2 }
}

fn recall_context(state: &SharedStoreState, body: &Value) -> Result<Value> {
    let project = project_path(state, field(body, "project")).unwrap_or_default();
    let dir = if project.is_empty() { String::new() } else { memory_project_dir(&project) };
    let limit = body.get("limit").and_then(Value::as_u64).unwrap_or(3).min(3) as usize;
    let terms = recall_terms(field(body, "message"));
    let items = collect_memories(&state.memory_root())?;
    let mut pinned = Vec::new();
    let mut candidates = Vec::new();
    for note in &items {
        if note.scope == "project" && (project.is_empty() || (note.project != project && note.project_dir != dir)) { continue; }
        if note.mode == "always" { pinned.push(note); }
        else {
            let score = recall_score(note, &terms);
            if score > 0 { candidates.push((score, note)); }
        }
    }
    pinned.sort_by(|a, b| (b.scope == "project").cmp(&(a.scope == "project")).then_with(|| b.updated.cmp(&a.updated)).then_with(|| a.id.cmp(&b.id)));
    candidates.sort_by(|(sa, a), (sb, b)| sb.cmp(sa).then_with(|| (b.scope == "project").cmp(&(a.scope == "project"))).then_with(|| b.updated.cmp(&a.updated)).then_with(|| a.id.cmp(&b.id)));

    let mut out = String::new();
    let mut used = 0usize;
    let mut truncated = false;
    let mut always = 0usize;
    let mut listed = 0usize;
    // Reserve room for both explicitly pinned context and matching notes.
    let mut append = |note: &MemoryItem, cap: usize| -> bool {
        let remaining = cap.saturating_sub(used);
        let heading = format!("\n- {} [{}]: ", one_line(&note.description).chars().take(120).collect::<String>(), note.id.chars().take(100).collect::<String>());
        let heading_len = heading.chars().count();
        if remaining <= heading_len + 40 { truncated = true; return false; }
        // Pinned rules keep their original order; only passive notes target a match.
        let query = if note.mode == "always" { &[][..] } else { terms.as_slice() };
        let hit = excerpt(note.text.trim(), query, (remaining - heading_len).min(600));
        if hit.text.is_empty() { return false; }
        let location = if hit.partial { format!("L{}-{} ", hit.first, hit.last) } else { String::new() };
        let snippet = if location.len() + hit.text.chars().count() <= remaining - heading_len {
            location + hit.text.as_str()
        } else { hit.text };
        truncated |= hit.partial;
        used += heading_len + snippet.chars().count();
        out.push_str(&heading);
        out.push_str(&snippet);
        true
    };
    for note in &pinned {
        if append(note, 1000) { always += 1; }
    }
    for (_, note) in candidates.iter().take(limit) {
        if append(note, 2400) { listed += 1; }
    }
    let more = pinned.len().saturating_sub(always) + candidates.len().saturating_sub(listed);
    if !out.is_empty() {
        out.insert_str(0, "[Saved context. Prioritize the current request.]");
        if truncated || more > 0 {
            out.push_str("\nWhen available: memory_read(id, start_line, end_line) for body lines; omit both lines for full notes.");
        }
    }
    Ok(json!({"success":true, "recall_v1":true, "text":out, "always":always, "listed":listed, "more":more}))
}

pub(super) fn memory_context(state: &SharedStoreState, body: &Value) -> Result<Value> {
    if body.get("recall_only").and_then(Value::as_bool) == Some(true) { return recall_context(state, body); }
    let raw_project = field(body, "project").trim();
    let project = if raw_project.is_empty() {
        String::new()
    } else {
        project_path(state, raw_project).unwrap_or_else(|_| raw_project.to_owned())
    };
    let proj_dir = if project.is_empty() { String::new() } else { memory_project_dir(&project) };
    let message = field(body, "message");
    let limit = body.get("limit").and_then(Value::as_u64).unwrap_or(10).clamp(0, 50) as usize;
    let items = collect_memories(&state.memory_root())?;

    let relevant: Vec<_> = items.into_iter().filter(|m| {
        if m.scope != "project" { return true; }
        if project.is_empty() { return false; }
        m.project == project || (!proj_dir.is_empty() && m.project_dir == proj_dir)
    }).collect();

    let mut always_items: Vec<_> = relevant.iter().filter(|m| m.mode == "always").collect();
    always_items.sort_by(|a, b| {
        let ap = if a.scope == "project" { 1 } else { 0 };
        let bp = if b.scope == "project" { 1 } else { 0 };
        bp.cmp(&ap).then_with(|| b.updated.cmp(&a.updated))
    });

    let terms = tokenize_query(message);
    let mut passive_scored: Vec<(usize, &_)> = relevant.iter()
        .filter(|m| m.mode != "always")
        .map(|m| {
            let mut score = if m.scope == "project" { 2usize } else { 0usize };
            if !terms.is_empty() {
                let hay = format!("{}\n{}\n{}", m.id, m.description, m.text).to_lowercase();
                for t in &terms {
                    if hay.contains(t.as_str()) { score += 3; }
                }
            }
            (score, m)
        })
        .collect();
    passive_scored.sort_by(|(sa, a), (sb, b)| sb.cmp(sa).then_with(|| b.updated.cmp(&a.updated)));

    let mut out = String::new();
    out.push_str("[Agclio shared memory]\n");

    let mut always_count = 0usize;
    let mut always_chars = 0usize;
    const ALWAYS_BUDGET: usize = 6000;
    if !always_items.is_empty() {
        out.push_str("\n## Pinned\n");
        for m in always_items {
            let heading = format!("\n### {} ({})\n", m.id, one_line(&m.description));
            let text = m.text.trim();
            let remaining = ALWAYS_BUDGET - always_chars;
            if heading.len() + text.len() + 1 <= remaining {
                out.push_str(&heading);
                out.push_str(text);
                out.push('\n');
                always_chars += heading.len() + text.len() + 1;
                always_count += 1;
                continue;
            }
            // Match the existing byte budget, including the first oversized pin.
            let hint = "… (memory_read by id; optional start_line/end_line when available)\n";
            let short = format!("\n### {}\n", m.id);
            let title = if heading.len() + hint.len() + 4 <= remaining { &heading } else { &short };
            if title.len() + hint.len() + 4 > remaining { break; }
            let mut end = (remaining - title.len() - hint.len()).min(text.len());
            while !text.is_char_boundary(end) { end -= 1; }
            out.push_str(title);
            out.push_str(&text[..end]);
            out.push_str(hint);
            always_count += 1;
            break;
        }
    }

    let total_passive = passive_scored.len();
    let listed_items: Vec<_> = passive_scored.into_iter().take(limit).map(|(_, m)| m).collect();
    let listed_count = listed_items.len();
    let more = total_passive.saturating_sub(listed_count);
    if !listed_items.is_empty() {
        out.push_str("\n## Index (memory_read by id)\n");
        for m in &listed_items {
            out.push_str(&format!("- {} · {} · {}\n", m.id, one_line(&m.description), date(m.updated)));
        }
        if more > 0 {
            out.push_str(&format!("(+{more} via memory_search)\n"));
        }
    }

    out.push_str("\nSave confirmed, non-sensitive preferences and rules via memory_save or this reply block. Reuse ids for updates.\n");
    out.push_str("```agclio-memory\nfile: short-topic-name.md\nscope: global\nmode: passive\ndescription: One-line summary\n---\nConcise Markdown note\n```\n");
    out.push_str("Use `scope: project` for repo-specific rules, `mode: always` only for concise rules that must apply to every chat, or `delete: true` with `file:` and `scope:` to remove a memory.\n");

    Ok(json!({
        "success": true,
        "text": out,
        "always": always_count,
        "listed": listed_count,
        "more": more
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn automatic_recall_uses_late_body_hits_and_keeps_pinned_prefix() {
        let tmp = tempfile::tempdir().unwrap();
        let state = SharedStoreState { home_dir: tmp.path().into(), memory_namespace: None };
        for (file, mode) in [("passive", "passive"), ("pinned", "always")] {
            memory_write(&state, "save", &json!({"file":file, "scope":"global","mode":mode,
                "description":"规则","text":format!("{file}-start{}\n\n## 版本\n\n编译版本锁定", "长".repeat(1000))})).unwrap();
        }
        let result = memory_context(&state, &json!({"recall_only":true, "message":"编译版本"})).unwrap();
        let text = result["text"].as_str().unwrap();
        assert!(text.contains("pinned-start") && text.contains("编译版本锁定"));
        assert!(!text.contains("passive-start"));
        assert_eq!(result["listed"], 1);
        assert_eq!(result["always"], 1);
    }

    #[test]
    fn legacy_first_pin_stays_in_byte_budget_and_index_remains_passive() {
        let tmp = tempfile::tempdir().unwrap();
        let state = SharedStoreState { home_dir: tmp.path().into(), memory_namespace: None };
        memory_write(&state, "save", &json!({"file":"first", "scope":"global","mode":"always",
            "description":"大文件","text":"中文".repeat(2000)})).unwrap();
        memory_write(&state, "save", &json!({"file":"rule", "scope":"global",
            "description":"摘要","text":"BODY_NOT_IN_INDEX"})).unwrap();
        let result = memory_context(&state, &json!({})).unwrap();
        let text = result["text"].as_str().unwrap();
        let pinned = text.split_once("## Pinned\n").unwrap().1.split_once("\n## Index").unwrap().0;
        assert!(pinned.contains("中文") && pinned.contains("memory_read"));
        assert!(pinned.len() <= 6000);
        assert!(text.contains("摘要") && !text.contains("BODY_NOT_IN_INDEX"));
    }
}
