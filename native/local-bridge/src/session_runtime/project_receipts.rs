//! Project organization evidence from actual native file-edit/presentation records.
//! Native cwd, user text, guessed paths and tool stdout do not identify a project.
use super::super::types::{SessionDelta, SessionMessage, SessionSnapshot, ToolRecord};
use crate::services::projects::ProjectsState;
use serde_json::Value;
use std::{collections::BTreeSet, path::{Component, Path}};

fn paths_in_array(meta: &Value, key: &str, field: Option<&str>, out: &mut BTreeSet<String>) {
    for row in meta[key].as_array().into_iter().flatten() {
        if let Some(path) = field.map_or(row, |name| &row[name]).as_str() {
            out.insert(path.to_owned());
        }
    }
}

fn tool_paths(tool: &ToolRecord, out: &mut BTreeSet<String>) {
    if tool.status != "SUCCESS" || !matches!(tool.kind.as_str(), "edit_file" | "file_change") {
        return;
    }
    // These are already projected by the native file-change/edit adapters.
    // Never parse a shell command, output, or model prose into a file receipt.
    for key in ["paths", "files", "filePaths"] {
        paths_in_array(&tool.meta, key, None, out);
    }
    for key in ["diffs", "locations"] {
        paths_in_array(&tool.meta, key, Some("path"), out);
    }
    for key in ["filePath", "file_path"] {
        if let Some(path) = tool.meta[key].as_str() {
            out.insert(path.to_owned());
        }
    }
}

fn message_paths(message: &SessionMessage, out: &mut BTreeSet<String>) {
    if message.role != "assistant" { return; }
    if !message.streaming {
        for kind in ["presentedFiles", "dshPresentedFiles"] {
            paths_in_array(&message.meta, kind, Some("path"), out);
        }
    }
    for tool in &message.tool_calls { tool_paths(tool, out); }
}

fn receipt_paths(snapshot: &SessionSnapshot, delta: Option<&SessionDelta>) -> Vec<String> {
    let mut paths = BTreeSet::new();
    match delta {
        Some(SessionDelta::ToolRecordUpsert { tool, .. }) => tool_paths(tool, &mut paths),
        Some(SessionDelta::MessageUpsert { message }) => message_paths(message, &mut paths),
        Some(SessionDelta::SnapshotReplaced { .. }) | None =>
            snapshot.messages.iter().for_each(|message| message_paths(message, &mut paths)),
        _ => {}
    }
    let cwd = snapshot.canonical_meta.cwd.as_deref();
    paths.into_iter().filter_map(|raw| {
        if raw.is_empty() || raw.contains(['\0', '\r', '\n']) { return None; }
        let path = Path::new(&raw);
        if path.components().any(|p| matches!(p, Component::ParentDir)) { return None; }
        if path.is_absolute() { return Some(raw); }
        // Relative native edit paths resolve against this session's real cwd.
        let root = Path::new(cwd?);
        if !root.is_absolute() || raw.contains("://") { return None; }
        root.join(path).to_str().map(str::to_owned)
    }).collect()
}

pub(super) fn organization_refs(
    home: &Path, snapshot: &SessionSnapshot, delta: Option<&SessionDelta>,
) -> Vec<String> {
    // A hosted Android native receipt is the only source that establishes the local
    // shared filesystem mapping. Remote/cloud paths must never be attributed by spelling.
    let Some(runtime) = snapshot.canonical_meta.runtime_id.as_deref() else { return Vec::new(); };
    if !(runtime.starts_with("app:linux:") || matches!(runtime, "app:android" | "app:termux")) ||
        snapshot.native_ext["cloud"] == true || snapshot.native_ext["isCloud"] == true ||
        !snapshot.native_ext["cloudProjectId"].is_null() {
        return Vec::new();
    }
    let Some(android) = crate::bootstrap::android() else { return Vec::new(); };
    let paths = receipt_paths(snapshot, delta);
    if paths.is_empty() { return Vec::new(); }
    ProjectsState { home_dir: home.to_owned(), projects_dir: android.projects_dir() }
        .projects_for_file_receipts(paths.iter().map(String::as_str))
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::super::types::{ProviderId, SessionKey};
    use serde_json::json;

    #[test]
    fn confirmed_edit_paths_resolve_relative_to_native_cwd_not_ordinary_text() {
        let mut snapshot = SessionSnapshot::empty(SessionKey::validated("default", ProviderId::Codex, "fixture").unwrap());
        snapshot.canonical_meta.cwd = Some("/opt/agclio/projects".into());
        let mut tool = ToolRecord { id:"edit".into(), kind:"edit_file".into(), name:"fileChange".into(),
            status:"SUCCESS".into(), command: Some("Development/not-proof/file".into()),
            output: "Documents/not-proof/file".into(), exit_code:None,
            meta:json!({"paths":["Development/Alpha/src/main.rs","/opt/agclio/projects/Documents/Report/a.md","../outside"]}) };
        let event = |tool: ToolRecord| SessionDelta::ToolRecordUpsert { message_id:"m".into(), turn_id:None, tool };
        assert_eq!(receipt_paths(&snapshot, Some(&event(tool.clone()))),
            vec!["/opt/agclio/projects/Documents/Report/a.md", "/opt/agclio/projects/Development/Alpha/src/main.rs"]);
        tool.status = "FAILED".into();
        assert!(receipt_paths(&snapshot, Some(&event(tool.clone()))).is_empty());
        tool.status = "SUCCESS".into();
        tool.kind = "bash".into();
        assert!(receipt_paths(&snapshot, Some(&event(tool))).is_empty());
    }
}
