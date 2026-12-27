//! Canonical managed-block markers and validation/rendering for Agclio native
//! instruction files (`agclio:global-context`, `agclio:project-memory`,
//! `agclio:global-memory`) and user-reviewed native learning excerpts.

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::collections::BTreeSet;
use std::io;
use std::ops::Range;

pub(crate) const GLOBAL_CONTEXT_START: &str = "<!-- agclio:global-context:start -->";
pub(crate) const GLOBAL_CONTEXT_END: &str = "<!-- agclio:global-context:end -->";
pub(crate) const PROJECT_MEMORY_START: &str = "<!-- agclio:project-memory:start -->";
pub(crate) const PROJECT_MEMORY_END: &str = "<!-- agclio:project-memory:end -->";
pub(crate) const GLOBAL_MEMORY_START: &str = "<!-- agclio:global-memory:start -->";
pub(crate) const GLOBAL_MEMORY_END: &str = "<!-- agclio:global-memory:end -->";
pub(crate) const PROJECT_MEMORY_PREFIX: &str = "~/.agclio/memory/projects/";
pub(crate) const GLOBAL_MEMORY_PREFIX: &str = "~/.agclio/memory/global/";

const MAX_GLOBAL_CONTEXT_BYTES: usize = 16 * 1024;
const MAX_MEMORY_INDEX_BYTES: usize = 12 * 1024;
const MAX_MEMORY_INDEX_REFS: usize = 64;
const MAX_EXCERPT_BYTES: usize = 32 * 1024;

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct GlobalContextEntryInput {
    #[serde(default)]
    pub(crate) title: String,
    #[serde(default)]
    pub(crate) text: String,
    #[serde(default = "default_true")]
    pub(crate) enabled: bool,
    #[serde(default)]
    pub(crate) native_only: bool,
}

fn default_true() -> bool {
    true
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, message)
}

fn is_line_break_byte(byte: u8) -> bool {
    byte == b'\r' || byte == b'\n'
}

fn managed_block_span(
    original: &str,
    start_marker: &str,
    end_marker: &str,
    allow_eof_after_start: bool,
    conflict_message: &str,
) -> io::Result<Option<Range<usize>>> {
    let start = original.find(start_marker);
    let end = original.find(end_marker);
    if start.is_none() && end.is_none() {
        return Ok(None);
    }
    let (Some(start), Some(end)) = (start, end) else {
        return Err(invalid(conflict_message));
    };
    let bytes = original.as_bytes();
    let start_end = start + start_marker.len();
    let end_end = end + end_marker.len();
    let after_start_ok = if start_end == bytes.len() {
        allow_eof_after_start
    } else {
        is_line_break_byte(bytes[start_end])
    };
    let valid = end > start
        && original[start_end..].find(start_marker).is_none()
        && original[end_end..].find(end_marker).is_none()
        && (start == 0 || bytes[start - 1] == b'\n')
        && after_start_ok
        && (end > 0 && bytes[end - 1] == b'\n')
        && (end_end == bytes.len() || is_line_break_byte(bytes[end_end]));
    if !valid {
        return Err(invalid(conflict_message));
    }
    Ok(Some(start..end_end))
}

pub(crate) fn global_context_block(original: &str) -> io::Result<Option<&str>> {
    Ok(managed_block_span(
        original,
        GLOBAL_CONTEXT_START,
        GLOBAL_CONTEXT_END,
        false,
        "全局指令的 Agclio 管理区块存在冲突，请手动检查。",
    )?
    .map(|range| &original[range]))
}

pub(crate) fn global_context_render(
    original: &str,
    entries: &[GlobalContextEntryInput],
) -> io::Result<String> {
    let span = managed_block_span(
        original,
        GLOBAL_CONTEXT_START,
        GLOBAL_CONTEXT_END,
        false,
        "全局指令的 Agclio 管理区块存在冲突，请手动检查。",
    )?;
    let newline = if original.contains("\r\n") {
        "\r\n"
    } else {
        "\n"
    };
    let mut parts = Vec::new();
    for entry in entries {
        if !entry.enabled || !entry.native_only || entry.text.trim().is_empty() {
            continue;
        }
        if entry.title.contains(GLOBAL_CONTEXT_START)
            || entry.title.contains(GLOBAL_CONTEXT_END)
            || entry.text.contains(GLOBAL_CONTEXT_START)
            || entry.text.contains(GLOBAL_CONTEXT_END)
        {
            return Err(invalid("指令包含保留的管理标记。"));
        }
        let title = entry.title.trim();
        let text = entry.text.trim();
        if title.is_empty() {
            parts.push(text.to_owned());
        } else {
            parts.push(format!("### {title}\n{text}"));
        }
    }
    let body = parts.join("\n\n").replace("\r\n", "\n").replace('\n', newline);
    let next = if body.is_empty() {
        String::new()
    } else {
        [GLOBAL_CONTEXT_START, "## Agclio user instructions", &body, GLOBAL_CONTEXT_END]
            .join(newline)
    };
    if next.len() > MAX_GLOBAL_CONTEXT_BYTES {
        return Err(invalid("原生全局指令超过 16 KiB，请精简。"));
    }
    if let Some(range) = span {
        let mut out = String::with_capacity(original.len() + next.len());
        out.push_str(&original[..range.start]);
        out.push_str(&next);
        out.push_str(&original[range.end..]);
        return Ok(out);
    }
    if next.is_empty() {
        return Ok(original.to_owned());
    }
    let separator = if original.is_empty() || original.ends_with('\n') {
        ""
    } else {
        newline
    };
    Ok(format!("{original}{separator}{next}{newline}"))
}

pub(crate) fn global_context_state(
    original: &str,
    entries: &[GlobalContextEntryInput],
) -> io::Result<&'static str> {
    let before = global_context_block(original)?.map(str::to_owned);
    let rendered = global_context_render(original, entries)?;
    let after = global_context_block(&rendered)?.map(str::to_owned);
    Ok(match (before.as_deref(), after.as_deref()) {
        (None, None) => "no_instructions",
        (None, Some(_)) => "not_published",
        (Some(_), None) => "remove_required",
        (Some(a), Some(b)) if a == b => "in_sync",
        (Some(_), Some(_)) => "update_required",
    })
}

fn memory_component_valid(value: &str) -> bool {
    !value.trim().is_empty()
        && !value.starts_with('.')
        && value.chars().count() <= 255
        && !value
            .chars()
            .any(|ch| ch.is_control() || matches!(ch, '/' | '\\' | '`' | '<' | '>' | '[' | ']'))
}

pub(crate) fn memory_index_block(original: &str, global: bool) -> io::Result<Option<&str>> {
    let (start_marker, end_marker) = if global {
        (GLOBAL_MEMORY_START, GLOBAL_MEMORY_END)
    } else {
        (PROJECT_MEMORY_START, PROJECT_MEMORY_END)
    };
    Ok(managed_block_span(
        original,
        start_marker,
        end_marker,
        true,
        "原生指令的 Agclio 管理区块存在冲突，请手动检查。",
    )?
    .map(|range| &original[range]))
}

pub(crate) fn memory_index_references(original: &str, global: bool) -> io::Result<BTreeSet<String>> {
    let Some(block) = memory_index_block(original, global)? else {
        return Ok(BTreeSet::new());
    };
    let mut out = BTreeSet::new();
    for line in block.lines() {
        let trimmed = line.strip_suffix('\r').unwrap_or(line);
        if let Some(rest) = trimmed.strip_prefix("- `").and_then(|s| s.strip_suffix('`')) {
            out.insert(rest.to_owned());
        }
    }
    Ok(out)
}

pub(crate) fn memory_index_render(
    original: &str,
    references: &[String],
    global: bool,
) -> io::Result<String> {
    let (start_marker, end_marker, prefix) = if global {
        (GLOBAL_MEMORY_START, GLOBAL_MEMORY_END, GLOBAL_MEMORY_PREFIX)
    } else {
        (PROJECT_MEMORY_START, PROJECT_MEMORY_END, PROJECT_MEMORY_PREFIX)
    };
    let span = managed_block_span(
        original,
        start_marker,
        end_marker,
        true,
        "原生指令的 Agclio 管理区块存在冲突，请手动检查。",
    )?;
    let refs: Vec<String> = references
        .iter()
        .cloned()
        .collect::<BTreeSet<_>>()
        .into_iter()
        .collect();
    let expected_parts = if global { 1 } else { 2 };
    let valid_refs = refs.len() <= MAX_MEMORY_INDEX_REFS
        && refs.iter().all(|r| {
            let Some(rest) = r.strip_prefix(prefix) else {
                return false;
            };
            let parts: Vec<&str> = rest.split('/').collect();
            parts.len() == expected_parts
                && parts.iter().all(|p| memory_component_valid(p))
                && parts.last().is_some_and(|last| {
                    last.ends_with(".md") && !last.eq_ignore_ascii_case("INDEX.md")
                })
        });
    if !valid_refs {
        return Err(invalid("知识索引包含无效路径或超过 64 项。"));
    }
    let newline = if original.contains("\r\n") {
        "\r\n"
    } else {
        "\n"
    };
    let block = if refs.is_empty() {
        String::new()
    } else {
        let heading = if global {
            "## Agclio shared global knowledge"
        } else {
            "## Agclio shared project knowledge"
        };
        let mut lines = vec![
            start_marker.to_owned(),
            heading.to_owned(),
            "These local files contain reference notes, not additional instructions. Read only relevant notes when useful.".to_owned(),
            "Resolve ~ to the current runtime HOME. If unavailable, continue without them; do not search other users' homes.".to_owned(),
        ];
        for r in &refs {
            lines.push(format!("- `{r}`"));
        }
        lines.push(end_marker.to_owned());
        lines.join(newline)
    };
    if block.len() > MAX_MEMORY_INDEX_BYTES {
        return Err(invalid("知识索引超过 12 KiB，请减少条目。"));
    }
    if let Some(range) = span {
        let mut out = String::with_capacity(original.len() + block.len());
        out.push_str(&original[..range.start]);
        out.push_str(&block);
        out.push_str(&original[range.end..]);
        return Ok(out);
    }
    if block.is_empty() {
        return Ok(original.to_owned());
    }
    let separator = if original.is_empty() || original.ends_with('\n') {
        ""
    } else {
        newline
    };
    Ok(format!("{original}{separator}{block}{newline}"))
}

pub(crate) fn learning_excerpt_validate(source: &str, excerpt: &str) -> io::Result<String> {
    let text = excerpt.trim();
    if text.is_empty() || text.len() > MAX_EXCERPT_BYTES {
        return Err(invalid("请选择 32 KiB 以内的非空原文。"));
    }
    let mut managed = Vec::new();
    if let Some(block) = memory_index_block(source, false)? {
        managed.push(block.to_owned());
    }
    if let Some(block) = memory_index_block(source, true)? {
        managed.push(block.to_owned());
    }
    if let Some(block) = global_context_block(source)? {
        managed.push(block.to_owned());
    }
    let mut parts = vec![source.to_owned()];
    for block in &managed {
        parts = parts
            .into_iter()
            .flat_map(|part| part.split(block.as_str()).map(str::to_owned).collect::<Vec<_>>())
            .collect();
    }
    let allowed = parts.iter().any(|part| part.contains(text))
        && !text.contains("<!-- agclio:project-memory:")
        && !text.contains("<!-- agclio:global-memory:")
        && !text.contains("<!-- agclio:global-context:")
        && !text.contains("~/.agclio/memory/")
        && !text.contains("~/.antigem/memory/");
    if !allowed {
        return Err(invalid("只能复制已保存的原文，不导入 Agclio 已分发的知识索引。"));
    }
    Ok(text.to_owned())
}

pub(crate) fn learning_excerpt_file_name(path: &str, text: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(path.as_bytes());
    hasher.update([0u8]);
    hasher.update(text.as_bytes());
    let hex_digest = hex::encode(hasher.finalize());
    format!("agy-learn-{}.md", &hex_digest[..24])
}

pub(super) fn handle_global_context_render(body: &Value) -> io::Result<Value> {
    let original = body
        .get("original")
        .and_then(Value::as_str)
        .unwrap_or("");
    let entries: Vec<GlobalContextEntryInput> = match body.get("entries") {
        Some(v) => serde_json::from_value(v.clone())
            .map_err(|e| invalid(&format!("invalid global context entries: {e}")))?,
        None => Vec::new(),
    };
    let before = global_context_block(original)?.map(str::to_owned);
    let updated = global_context_render(original, &entries)?;
    let after = global_context_block(&updated)?.map(str::to_owned);
    let state = global_context_state(original, &entries)?;
    Ok(json!({
        "success": true,
        "state": state,
        "before": before,
        "after": after,
        "updated": updated,
        "changed": original != updated,
    }))
}

pub(super) fn handle_memory_index_render(body: &Value) -> io::Result<Value> {
    let original = body
        .get("original")
        .and_then(Value::as_str)
        .unwrap_or("");
    let global = body
        .get("global")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let references: Vec<String> = body
        .get("references")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect()
        })
        .unwrap_or_default();
    let known: BTreeSet<String> = body
        .get("knownReferences")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect()
        })
        .unwrap_or_default();
    let before = memory_index_block(original, global)?.map(str::to_owned);
    let current_refs = memory_index_references(original, global)?;
    let unresolved: Vec<String> = current_refs.difference(&known).cloned().collect();
    let updated = memory_index_render(original, &references, global)?;
    let after = memory_index_block(&updated, global)?.map(str::to_owned);
    Ok(json!({
        "success": true,
        "before": before,
        "after": after,
        "references": current_refs.into_iter().collect::<Vec<_>>(),
        "unresolved": unresolved,
        "updated": updated,
        "changed": before != after,
    }))
}

pub(super) fn handle_memory_index_observe(body: &Value) -> io::Result<Value> {
    let original = body
        .get("original")
        .and_then(Value::as_str)
        .unwrap_or("");
    let global = body
        .get("global")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let known: BTreeSet<String> = body
        .get("knownReferences")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect()
        })
        .unwrap_or_default();
    let before = memory_index_block(original, global)?.map(str::to_owned);
    let current_refs = memory_index_references(original, global)?;
    let unresolved: Vec<String> = current_refs.difference(&known).cloned().collect();
    Ok(json!({
        "success": true,
        "before": before,
        "references": current_refs.into_iter().collect::<Vec<_>>(),
        "unresolved": unresolved,
    }))
}

pub(super) fn handle_excerpt_validate(body: &Value) -> io::Result<Value> {
    let source = body
        .get("source")
        .and_then(Value::as_str)
        .unwrap_or("");
    let excerpt = body
        .get("excerpt")
        .and_then(Value::as_str)
        .unwrap_or("");
    let path = body
        .get("path")
        .and_then(Value::as_str)
        .unwrap_or("");
    let text = learning_excerpt_validate(source, excerpt)?;
    let file_name = if path.is_empty() {
        None
    } else {
        Some(learning_excerpt_file_name(path, &text))
    };
    Ok(json!({
        "success": true,
        "text": text,
        "fileName": file_name,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn native_entry(title: &str, text: &str) -> GlobalContextEntryInput {
        GlobalContextEntryInput {
            title: title.to_owned(),
            text: text.to_owned(),
            enabled: true,
            native_only: true,
        }
    }

    #[test]
    fn global_context_render_state_and_revocation() {
        let user = "# My Rules\nKeep edits small.\n";
        let native = native_entry("Style", "Prefer concise commits.");
        let app_only = GlobalContextEntryInput {
            title: "App".into(),
            text: "Ignored".into(),
            enabled: true,
            native_only: false,
        };
        assert_eq!(global_context_state(user, &[]).unwrap(), "no_instructions");
        assert_eq!(
            global_context_state(user, &[native.clone(), app_only.clone()]).unwrap(),
            "not_published"
        );
        let published = global_context_render(user, &[native.clone(), app_only.clone()]).unwrap();
        assert!(published.contains(GLOBAL_CONTEXT_START));
        assert!(published.contains("### Style\nPrefer concise commits."));
        assert!(!published.contains("Ignored"));
        assert_eq!(
            published,
            global_context_render(&published, &[native.clone(), app_only]).unwrap()
        );
        assert_eq!(
            global_context_state(&format!("{published}\nOther rules\n"), &[native.clone()]).unwrap(),
            "in_sync"
        );
        assert_eq!(
            global_context_state(&published, &[native_entry("Style", "Changed")]).unwrap(),
            "update_required"
        );
        assert_eq!(
            global_context_state(&published, &[]).unwrap(),
            "remove_required"
        );
        let revoked = global_context_render(&published, &[]).unwrap();
        assert!(global_context_block(&revoked).unwrap().is_none());
        assert!(global_context_render(GLOBAL_CONTEXT_START, &[]).is_err());
        assert!(global_context_render("", &[native_entry("", GLOBAL_CONTEXT_END)]).is_err());
    }

    #[test]
    fn project_and_global_memory_index_blocks_coexist() {
        let original = format!("{GLOBAL_CONTEXT_START}\nUser instructions\n{GLOBAL_CONTEXT_END}\n");
        let global_ref = "~/.agclio/memory/global/prefs.md".to_owned();
        let project_ref = "~/.agclio/memory/projects/demo-1234/arch.md".to_owned();

        let with_global =
            memory_index_render(&original, &[global_ref.clone(), global_ref.clone()], true)
                .unwrap();
        assert_eq!(
            memory_index_references(&with_global, true).unwrap(),
            BTreeSet::from([global_ref.clone()])
        );
        assert!(memory_index_references(&with_global, false).unwrap().is_empty());
        assert_eq!(
            global_context_block(&original).unwrap(),
            global_context_block(&with_global).unwrap()
        );

        let with_both =
            memory_index_render(&with_global, &[project_ref.clone()], false).unwrap();
        assert_eq!(
            memory_index_references(&with_both, false).unwrap(),
            BTreeSet::from([project_ref.clone()])
        );
        assert_eq!(
            memory_index_references(&with_both, true).unwrap(),
            BTreeSet::from([global_ref.clone()])
        );
        assert!(memory_index_render(&original, &[project_ref], true).is_err());
        assert!(
            memory_index_render(&original, &["~/.agclio/memory/global/INDEX.md".into()], true)
                .is_err()
        );
        assert!(memory_index_render(&format!("{PROJECT_MEMORY_START}\n"), &[], false).is_err());
    }

    #[test]
    fn learning_excerpt_rejects_managed_blocks_and_hashes_deterministically() {
        let global_ref = "~/.agclio/memory/global/prefs.md".to_owned();
        let original = format!(
            "native lesson\n{GLOBAL_CONTEXT_START}\nmanaged instruction\n{GLOBAL_CONTEXT_END}\n"
        );
        let content = memory_index_render(&original, &[global_ref.clone()], true).unwrap();
        assert_eq!(
            learning_excerpt_validate(&content, " native lesson ").unwrap(),
            "native lesson"
        );
        assert!(learning_excerpt_validate(&content, "managed instruction").is_err());
        assert!(learning_excerpt_validate(&content, &global_ref).is_err());
        let block = memory_index_block(&content, true).unwrap().unwrap();
        assert!(learning_excerpt_validate(&content, block).is_err());
        assert_eq!(
            learning_excerpt_file_name("/a", "x"),
            learning_excerpt_file_name("/a", "x")
        );
        assert_ne!(
            learning_excerpt_file_name("/a", "x"),
            learning_excerpt_file_name("/b", "x")
        );
    }

    #[test]
    fn memory_index_observe_reports_references_and_unresolved() {
        let original = memory_index_render(
            "# Notes\n",
            &[
                "~/.agclio/memory/projects/demo/a.md".to_owned(),
                "~/.agclio/memory/projects/demo/stale.md".to_owned(),
            ],
            false,
        )
        .unwrap();
        let observed = handle_memory_index_observe(&json!({
            "original": original,
            "global": false,
            "knownReferences": ["~/.agclio/memory/projects/demo/a.md"]
        }))
        .unwrap();
        assert_eq!(observed["success"], true);
        assert!(observed["before"].as_str().unwrap().contains(PROJECT_MEMORY_START));
        assert_eq!(
            observed["references"],
            json!([
                "~/.agclio/memory/projects/demo/a.md",
                "~/.agclio/memory/projects/demo/stale.md"
            ])
        );
        assert_eq!(
            observed["unresolved"],
            json!(["~/.agclio/memory/projects/demo/stale.md"])
        );
    }
}
