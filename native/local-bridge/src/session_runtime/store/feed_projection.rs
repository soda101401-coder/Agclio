//! Per-turn feed execution summary & merged file-diff projection for Rust `SessionRuntime`.
//!
//! Sinks `CompletedTools` category/step counting and `TurnDiffSummary` file-diff
//! extraction + merging from Kotlin `ChatFeedCacheDisplayPolicy.kt` &
//! `ToolEditDiffEntries.kt` into Rust `SessionCanonicalMeta`.

use crate::session_runtime::types::{MessageBlock, SessionMessage, SessionSnapshot, ToolRecord};
use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::sync::OnceLock;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalOperationCount {
    pub category: String,
    pub count: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalFileDiffEntry {
    pub path: String,
    pub change_type: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub added_lines: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub removed_lines: Option<i32>,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub diff_preview: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub old_path: Option<String>,
}

/// Lightweight tool ownership for previews/anchors. Full file contents and
/// line counts remain in the single merged turn projection.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalToolFileChange {
    pub message_id: String,
    pub tool_id: String,
    pub status: String,
    pub entries: Vec<CanonicalToolFilePath>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalToolFilePath {
    pub path: String,
    pub change_type: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalTurnFeedSummary {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub turn_anchor_message_id: Option<String>,
    pub first_assistant_message_id: String,
    pub last_assistant_message_id: String,
    pub completed_step_count: u32,
    pub thinking_count: u32,
    pub notice_count: u32,
    pub failure_count: u32,
    pub is_running: bool,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub category_counts: Vec<CanonicalOperationCount>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub merged_file_diffs: Vec<CanonicalFileDiffEntry>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub diff_status: Option<String>,
    /// True for the current wire contract. Older persisted/remote receipts default false.
    #[serde(default)]
    pub diff_projection_complete: bool,
    /// None is an older wire; Some(empty) is a complete current projection.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tool_file_changes: Option<Vec<CanonicalToolFileChange>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ExecState {
    Running,
    Queued,
    WaitingApproval,
    WaitingInput,
    Success,
    Failed,
    Canceled,
    Terminated,
    Rejected,
    Unknown,
}

impl ExecState {
    fn from_status(raw: &str) -> Self {
        match raw.trim().to_ascii_uppercase().as_str() {
            "RUNNING" | "IN_PROGRESS" | "EXECUTING" | "STREAMING" | "STARTED" => Self::Running,
            "QUEUED" | "PENDING" => Self::Queued,
            "PENDING_APPROVAL" | "WAITING_APPROVAL" | "AWAITING_APPROVAL" => Self::WaitingApproval,
            "AWAITING_CHOICE" | "WAITING_INPUT" | "AWAITING_INPUT" => Self::WaitingInput,
            "SUCCESS" | "COMPLETED" | "DONE" | "OK" => Self::Success,
            "FAILED" | "ERROR" => Self::Failed,
            "CANCELED" | "CANCELLED" | "ABORTED" => Self::Canceled,
            "TERMINATED" | "KILLED" => Self::Terminated,
            "REJECTED" | "DENIED" => Self::Rejected,
            _ => Self::Unknown,
        }
    }

    fn is_active(self) -> bool {
        matches!(self, Self::Running | Self::Queued)
    }
}

fn resolve_tool_type_token(token: &str) -> Option<&'static str> {
    match token {
        "bash" | "run_command" | "command" | "command_execution" | "command_run" | "shell"
        | "terminal" | "execute" | "exec" => Some("BASH"),
        "edit_file" | "file_change" | "file_edit" | "write_file" | "write" | "edit" | "patch"
        | "apply_patch" | "multi_edit" | "delete_file" | "move_file" | "delete" | "move" => {
            Some("EDIT_FILE")
        }
        "view_file" | "read_file" | "file_read" | "read" | "open_file" | "cat" => Some("VIEW_FILE"),
        "list_dir" | "list_directory" | "list_files" | "ls" | "dir" => Some("LIST_DIR"),
        "grep_search" | "grep" | "search" | "code_search" | "text_search" | "ripgrep" => {
            Some("GREP_SEARCH")
        }
        "find" | "find_by_name" | "glob" | "file_search" => Some("FIND"),
        "search_web" | "web_search" | "google_search" => Some("SEARCH_WEB"),
        "read_url" | "read_url_content" | "web_fetch" | "fetch" | "fetch_url" | "browse" => {
            Some("READ_URL")
        }
        "generate_image" | "image_view" | "view_image" | "image" => Some("GENERATE_IMAGE"),
        "mcp" | "mcp_tool_call" | "dynamic_tool_call" | "hook" => Some("MCP"),
        "ask_question" | "ask_user_question" | "ask_choice" | "user_input" | "question" => {
            Some("ASK_CHOICE")
        }
        "system_notice" | "system_notification" => Some("SYSTEM_NOTIFICATION"),
        _ => None,
    }
}

pub(crate) fn resolve_tool_type(kind: &str, name: &str) -> &'static str {
    let k = kind.trim().to_ascii_lowercase();
    let n = name.trim().to_ascii_lowercase();
    let stripped_k = k.strip_prefix("cortex_step_type_").unwrap_or(&k);
    if let Some(t) = resolve_tool_type_token(stripped_k).or_else(|| resolve_tool_type_token(&n)) {
        return t;
    }
    if k.contains("command") || k.contains("bash") || k.contains("shell") || k.contains("exec") {
        "BASH"
    } else if k.contains("edit")
        || k.contains("write")
        || k.contains("patch")
        || k.contains("file_change")
    {
        "EDIT_FILE"
    } else if k.contains("read") || k.contains("view") {
        "VIEW_FILE"
    } else if k.contains("grep") || k.contains("search_code") || k.contains("ripgrep") {
        "GREP_SEARCH"
    } else if k.contains("find") || k.contains("glob") {
        "FIND"
    } else if k.contains("list") && k.contains("dir") {
        "LIST_DIR"
    } else if k.contains("web_search") || k.contains("search_web") {
        "SEARCH_WEB"
    } else if k.contains("fetch") || k.contains("read_url") || k.contains("web") {
        "READ_URL"
    } else if k.contains("question") || k.contains("user_input") || k.contains("ask_") {
        "ASK_CHOICE"
    } else if k.contains("image") {
        "GENERATE_IMAGE"
    } else if k.contains("mcp") || k.contains("hook") || k.contains("dynamic_tool") {
        "MCP"
    } else {
        "UNKNOWN"
    }
}

pub(crate) fn resolve_semantic_category(kind: &str, name: &str) -> &'static str {
    let lower_name = name.trim().to_ascii_lowercase();
    if matches!(
        lower_name.as_str(),
        "task"
            | "agent"
            | "subagent"
            | "invoke_subagent"
            | "browser_subagent"
            | "define_subagent"
            | "manage_subagents"
            | "send_message"
            | "collab_agent"
            | "collab_agent_tool_call"
            | "delegate"
            | "swarm"
            | "run_workflow"
    ) {
        return "SUBAGENT";
    }
    if matches!(
        lower_name.as_str(),
        "update_plan" | "update_steps" | "todowrite" | "todo_write" | "plan" | "plan_update"
    ) {
        return "PLAN";
    }
    if matches!(lower_name.as_str(), "manage_task" | "schedule") {
        return "RUN_COMMAND";
    }
    match resolve_tool_type(kind, name) {
        "VIEW_FILE" | "LIST_DIR" => "READ_FILE",
        "GREP_SEARCH" | "FIND" => "SEARCH",
        "EDIT_FILE" => "EDIT_FILE",
        "MCP" => "MCP",
        "SEARCH_WEB" | "READ_URL" => "WEB",
        "ASK_CHOICE" => "INTERACTION",
        "GENERATE_IMAGE" => "IMAGE",
        "BASH" => "RUN_COMMAND",
        _ => "OTHER",
    }
}

fn is_system_notice_tool(tool: &ToolRecord) -> bool {
    resolve_tool_type(&tool.kind, &tool.name) == "SYSTEM_NOTIFICATION"
        || tool.name.eq_ignore_ascii_case("system_notice")
}

fn has_inline_media_or_prompt(tool: &ToolRecord) -> bool {
    let tt = resolve_tool_type(&tool.kind, &tool.name);
    if tt == "ASK_CHOICE" || tt == "GENERATE_IMAGE" {
        return true;
    }
    if tool.meta.get("questionnaire").is_some_and(|v| !v.is_null()) {
        return true;
    }
    let trimmed = tool.output.trim_start();
    trimmed
        .get(..11)
        .is_some_and(|s| s.eq_ignore_ascii_case("data:image/"))
        || trimmed
            .get(..7)
            .is_some_and(|s| s.eq_ignore_ascii_case("file://"))
}

fn is_routine_tool(tool: &ToolRecord, state: ExecState) -> bool {
    matches!(
        state,
        ExecState::Success | ExecState::Running | ExecState::Queued | ExecState::Unknown
    ) && tool.exit_code.is_none_or(|code| code == 0)
        && !has_inline_media_or_prompt(tool)
}

fn is_failed_tool(tool: &ToolRecord, state: ExecState) -> bool {
    state == ExecState::Failed
        || (matches!(state, ExecState::Success | ExecState::Unknown)
            && tool.exit_code.is_some_and(|code| code != 0))
}

fn is_groupable_tool(tool: &ToolRecord, state: ExecState) -> bool {
    if has_inline_media_or_prompt(tool) {
        return false;
    }
    if matches!(state, ExecState::WaitingApproval | ExecState::WaitingInput) {
        return false;
    }
    if is_system_notice_tool(tool) {
        return state != ExecState::Unknown && is_routine_tool(tool, state);
    }
    if is_routine_tool(tool, state) {
        return true;
    }
    is_failed_tool(tool, state)
        || matches!(
            state,
            ExecState::Canceled | ExecState::Terminated | ExecState::Rejected
        )
}

fn is_supplement_user_message(msg: &SessionMessage) -> bool {
    msg.meta
        .get("isSupplement")
        .and_then(Value::as_bool)
        .unwrap_or(false)
        || msg.meta["tags"].as_array().is_some_and(|tags|
            tags.iter().any(|tag| tag.as_str() == Some("agclio:steer")))
}

fn is_turn_boundary(msg: &SessionMessage) -> bool {
    msg.role == "summary" || (msg.role == "user" && !is_supplement_user_message(msg))
}

fn re_edit_line_range() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)\s*\((?:lines\s+\d+(?:-\d+)?|multi-replace)\)\s*$").unwrap()
    })
}

fn re_inline_diff_summary() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)\(\+(\d+)/-(\d+)\s+lines?\)").unwrap())
}

fn re_patch_file_header() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"^\*\*\* (Add|Update|Delete) File: (.+)$").unwrap())
}

fn json_str<'a>(obj: &'a Value, key: &str) -> Option<&'a str> {
    obj.get(key)
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
}

fn json_raw_str<'a>(obj: &'a Value, key: &str) -> Option<&'a str> {
    obj.get(key)
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
}

fn json_i32(obj: &Value, key: &str) -> Option<i32> {
    obj.get(key).and_then(|v| {
        v.as_i64().or_else(|| v.as_str()?.parse::<i64>().ok())
    }).and_then(|v| i32::try_from(v).ok())
}

fn count_unified_diff_lines(diff: &str) -> Option<(i32, i32)> {
    let mut added = 0i32;
    let mut removed = 0i32;
    let mut saw_marker = false;
    for line in diff.lines() {
        if line.starts_with("+++") || line.starts_with("---") || line.starts_with("@@") {
            saw_marker = true;
            continue;
        }
        if line.starts_with('+') {
            added += 1;
            saw_marker = true;
        } else if line.starts_with('-') {
            removed += 1;
            saw_marker = true;
        }
    }
    saw_marker.then_some((added, removed))
}

fn extract_native_file_diffs(tool: &ToolRecord) -> Vec<CanonicalFileDiffEntry> {
    let Some(meta) = tool.meta.as_object() else {
        return Vec::new();
    };
    let raw_diffs = ["diffs", "fileChanges", "changes"]
        .into_iter().find_map(|key| meta.get(key).and_then(Value::as_array));
    if let Some(arr) = raw_diffs {
        return arr
            .iter()
            .filter_map(|elem| {
                let path = json_str(elem, "path")
                    .or_else(|| json_str(elem, "filePath"))
                    .or_else(|| json_str(elem, "newPath"))?;
                let preview = json_raw_str(elem, "diffPreview")
                    .or_else(|| json_raw_str(elem, "diff"))
                    .or_else(|| json_raw_str(elem, "patch"))
                    .unwrap_or("");
                Some(CanonicalFileDiffEntry {
                    path: path.to_owned(),
                    change_type: json_str(elem, "changeType")
                        .or_else(|| json_str(elem, "kind"))
                        .or_else(|| json_str(elem, "action"))
                        .unwrap_or("modify")
                        .to_owned(),
                    added_lines: json_i32(elem, "addedLines")
                        .or_else(|| json_i32(elem, "additions")),
                    removed_lines: json_i32(elem, "removedLines")
                        .or_else(|| json_i32(elem, "deletions")),
                    diff_preview: preview.to_owned(),
                    old_path: json_str(elem, "oldPath")
                        .or_else(|| json_str(elem, "previousPath"))
                        .map(str::to_owned),
                })
            })
            .collect();
    }
    let single_diff = json_raw_str(&tool.meta, "diff").or_else(|| json_raw_str(&tool.meta, "patch"));
    let primary_path = extract_meta_first_path(&tool.meta);
    if let (Some(diff), Some(path)) = (single_diff, primary_path) {
        let counts = count_unified_diff_lines(diff);
        return vec![CanonicalFileDiffEntry {
            path,
            change_type: json_str(&tool.meta, "changeType")
                .unwrap_or("modify")
                .to_owned(),
            added_lines: json_i32(&tool.meta, "addedLines").or(counts.map(|c| c.0)),
            removed_lines: json_i32(&tool.meta, "removedLines").or(counts.map(|c| c.1)),
            diff_preview: diff.to_owned(),
            old_path: json_str(&tool.meta, "oldPath")
                .or_else(|| json_str(&tool.meta, "previousPath"))
                .map(str::to_owned),
        }];
    }
    Vec::new()
}

fn extract_meta_first_path(meta: &Value) -> Option<String> {
    for key in ["filePaths", "paths"] {
        if let Some(arr) = meta.get(key).and_then(Value::as_array) {
            if let Some(first) = arr
                .iter()
                .filter_map(Value::as_str)
                .map(str::trim)
                .find(|s| !s.is_empty())
            {
                return Some(first.to_owned());
            }
        }
    }
    for key in ["path", "filePath", "targetPath", "file"] {
        if let Some(s) = json_str(meta, key) {
            return Some(s.to_owned());
        }
    }
    None
}

fn parse_apply_patch_entries(patch: &str) -> Vec<CanonicalFileDiffEntry> {
    let lines: Vec<&str> = patch.lines().collect();
    let mut entries = Vec::new();
    let mut index = 0usize;
    while index < lines.len() {
        let Some(caps) = re_patch_file_header().captures(lines[index].trim_end()) else {
            index += 1;
            continue;
        };
        let kind = caps.get(1).map(|m| m.as_str()).unwrap_or("");
        let mut path = caps
            .get(2)
            .map(|m| m.as_str().trim())
            .unwrap_or("")
            .to_owned();
        let mut moved = false;
        index += 1;
        let mut body = Vec::new();
        while index < lines.len() {
            let line = lines[index];
            if re_patch_file_header().is_match(line) || line == "*** End Patch" {
                break;
            }
            if let Some(dest) = line.strip_prefix("*** Move to: ") {
                path = dest.trim().to_owned();
                moved = true;
            } else if !line.starts_with("*** ") {
                body.push(line);
            }
            index += 1;
        }
        if path.trim().is_empty() {
            continue;
        }
        let added = body.iter().filter(|l| l.starts_with('+')).count() as i32;
        let removed = body.iter().filter(|l| l.starts_with('-')).count() as i32;
        let known = kind != "Delete";
        let change_type = match kind {
            "Add" => "add",
            "Delete" => "delete",
            _ if moved => "rename",
            _ => "modify",
        };
        entries.push(CanonicalFileDiffEntry {
            path,
            change_type: change_type.to_owned(),
            added_lines: known.then_some(added),
            removed_lines: known.then_some(removed),
            diff_preview: body.join("\n").trim_end().to_owned(),
            old_path: None,
        });
    }
    entries
}

fn content_lines(text: &str) -> Vec<String> {
    if text.is_empty() {
        return Vec::new();
    }
    let norm = text.replace("\r\n", "\n");
    let trimmed = norm.strip_suffix('\n').unwrap_or(&norm);
    trimmed.split('\n').map(str::to_owned).collect()
}

fn looks_like_plain_path(text: &str) -> bool {
    !text.is_empty()
        && !text.contains('\n')
        && !text.starts_with('{')
        && !text.starts_with('[')
        && (text.contains('/') || text.contains('.'))
}

fn extract_edit_tool_diffs(tool: &ToolRecord, state: ExecState) -> Vec<CanonicalFileDiffEntry> {
    if resolve_tool_type(&tool.kind, &tool.name) != "EDIT_FILE" {
        return Vec::new();
    }
    if matches!(state, ExecState::Rejected | ExecState::Canceled) {
        return Vec::new();
    }
    let input_raw = tool
        .meta
        .get("inputRaw")
        .or_else(|| tool.meta.get("argumentsRaw"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let cmd = tool.command.as_deref().unwrap_or("").trim();

    let patch_candidate = input_raw.or_else(|| {
        (cmd.starts_with('{') || cmd.starts_with("*** Begin Patch")).then_some(cmd)
    });
    if let Some(raw) = patch_candidate {
        if raw.starts_with("*** Begin Patch") {
            let entries = parse_apply_patch_entries(raw);
            if !entries.is_empty() {
                return entries;
            }
        } else if raw.starts_with('{') {
            if let Ok(parsed) = serde_json::from_str::<Value>(raw) {
                if let Some(p) = parsed
                    .get("input")
                    .or_else(|| parsed.get("patch"))
                    .and_then(Value::as_str)
                    .filter(|s| s.contains("*** Begin Patch"))
                {
                    let entries = parse_apply_patch_entries(p);
                    if !entries.is_empty() {
                        return entries;
                    }
                }
            }
        }
    }

    // Native records also carry input/arguments as a structured object. Kotlin's
    // legacy ToolCall mapper used to serialize that object back to JSON just to
    // parse it for the diff. Read the same original fields directly here.
    let input_obj = input_raw
        .filter(|s| s.starts_with('{'))
        .and_then(|s| serde_json::from_str::<Value>(s).ok())
        .filter(Value::is_object);
    let input_obj = input_obj.as_ref().or_else(|| {
        if input_raw.is_some() { return None; }
        tool.meta.get("input").filter(|v| !v.is_null())
            .or_else(|| tool.meta.get("arguments"))
            .filter(|v| v.is_object())
    });
    if let Some(patch) = input_obj.and_then(|obj| obj.get("input").or_else(|| obj.get("patch")))
        .and_then(Value::as_str).filter(|s| s.contains("*** Begin Patch"))
    {
        let entries = parse_apply_patch_entries(patch);
        if !entries.is_empty() { return entries; }
    }
    let lower_name = tool.name.to_ascii_lowercase();
    let is_write = matches!(
        lower_name.as_str(),
        "write" | "write_file" | "write_to_file" | "create_file" | "create" | "save_file"
    );
    let path = extract_meta_first_path(&tool.meta)
        .or_else(|| {
            input_obj.and_then(|obj| {
                [
                    "file_path",
                    "notebook_path",
                    "path",
                    "filePath",
                    "file",
                    "TargetFile",
                    "AbsolutePath",
                ]
                .into_iter()
                .find_map(|k| json_str(obj, k).map(str::to_owned))
            })
        })
        .or_else(|| {
            let stripped = re_edit_line_range().replace(cmd, "").trim().to_owned();
            looks_like_plain_path(&stripped).then_some(stripped)
        });
    let Some(raw_path) = path else {
        return Vec::new();
    };

    let preview = tool.output.trim_end();
    let unified = count_unified_diff_lines(preview);
    let inline = if unified.is_none() && !preview.is_empty() {
        re_inline_diff_summary().captures(preview).and_then(|c| {
            let a = c.get(1)?.as_str().parse::<i32>().ok()?;
            let r = c.get(2)?.as_str().parse::<i32>().ok()?;
            Some((a, r))
        })
    } else {
        None
    };

    let mut from_input: Option<(&'static str, i32, i32, String)> = None;
    if unified.is_none() && inline.is_none() {
        if let Some(obj) = input_obj {
            if is_write {
                if let Some(content) = obj
                    .get("content")
                    .or_else(|| obj.get("CodeContent"))
                    .or_else(|| obj.get("Content"))
                    .and_then(Value::as_str)
                {
                    let lines = content_lines(content);
                    let added = lines.len() as i32;
                    let pv = lines
                        .iter()
                        .map(|l| format!("+{l}"))
                        .collect::<Vec<_>>()
                        .join("\n");
                    from_input = Some(("add", added, 0, pv));
                }
            } else {
                let mut pairs: Vec<(String, String)> = Vec::new();
                if let Some(arr) = obj
                    .get("edits")
                    .or_else(|| obj.get("ReplacementChunks"))
                    .and_then(Value::as_array)
                    .filter(|arr| !arr.is_empty())
                {
                    for elem in arr {
                        if let (Some(old), Some(new)) = (
                            elem.get("old_string")
                                .or_else(|| elem.get("TargetContent"))
                                .and_then(Value::as_str),
                            elem.get("new_string")
                                .or_else(|| elem.get("ReplacementContent"))
                                .and_then(Value::as_str),
                        ) {
                            pairs.push((old.to_owned(), new.to_owned()));
                        }
                    }
                } else {
                    let old = obj
                        .get("old_string")
                        .or_else(|| obj.get("TargetContent"))
                        .or_else(|| obj.get("Target"))
                        .and_then(Value::as_str);
                    let new = obj
                        .get("new_string")
                        .or_else(|| obj.get("ReplacementContent"))
                        .or_else(|| obj.get("Replacement"))
                        .and_then(Value::as_str);
                    if old.is_some() || new.is_some() {
                        pairs.push((
                            old.unwrap_or_default().to_owned(),
                            new.unwrap_or_default().to_owned(),
                        ));
                    }
                }
                if !pairs.is_empty() {
                    let mut added = 0i32;
                    let mut removed = 0i32;
                    let mut pv = String::new();
                    for (old, new) in pairs {
                        let ol = content_lines(&old);
                        let nl = content_lines(&new);
                        removed += ol.len() as i32;
                        added += nl.len() as i32;
                        for l in ol {
                            pv.push('-');
                            pv.push_str(&l);
                            pv.push('\n');
                        }
                        for l in nl {
                            pv.push('+');
                            pv.push_str(&l);
                            pv.push('\n');
                        }
                    }
                    from_input = Some(("modify", added, removed, pv.trim_end().to_owned()));
                }
            }
        }
    }

    let (added, removed) = unified
        .or(inline)
        .map(|(a, r)| (Some(a), Some(r)))
        .or_else(|| from_input.as_ref().map(|(_, a, r, _)| (Some(*a), Some(*r))))
        .unwrap_or((None, None));
    let change_type = from_input
        .as_ref()
        .map(|(ct, _, _, _)| *ct)
        .unwrap_or(if is_write { "add" } else if matches!(tool.name.to_ascii_lowercase().as_str(), "delete" | "delete_file") ||
            matches!(tool.kind.to_ascii_lowercase().as_str(), "delete" | "delete_file") ||
            json_str(&tool.meta, "changeType").is_some_and(|s| s.eq_ignore_ascii_case("delete")) { "delete" } else { "modify" });
    let diff_preview = if unified.is_some() {
        preview.to_owned()
    } else if let Some((_, _, _, pv)) = from_input {
        pv
    } else {
        String::new()
    };

    vec![CanonicalFileDiffEntry {
        path: raw_path,
        change_type: change_type.to_owned(),
        added_lines: added,
        removed_lines: removed,
        diff_preview,
        old_path: None,
    }]
}

fn merge_grouped_file_diffs(
    order: Vec<String>,
    mut grouped: HashMap<String, Vec<CanonicalFileDiffEntry>>,
) -> Vec<CanonicalFileDiffEntry> {
    let mut out = Vec::with_capacity(order.len());
    for path in order {
        let Some(list) = grouped.remove(&path) else {
            continue;
        };
        if list.is_empty() {
            continue;
        }
        let first = &list[0];
        let last = &list[list.len() - 1];
        let change_type = if last.change_type == "delete" {
            "delete".to_owned()
        } else if first.change_type == "add" {
            "add".to_owned()
        } else if list.iter().any(|e| e.change_type == "rename") {
            "rename".to_owned()
        } else if !last.change_type.trim().is_empty() {
            last.change_type.clone()
        } else {
            first.change_type.clone()
        };
        let all_added = list.iter().all(|e| e.added_lines.is_some());
        let all_removed = list.iter().all(|e| e.removed_lines.is_some());
        let added_lines = all_added.then(|| list.iter().filter_map(|e| e.added_lines).sum());
        let removed_lines = all_removed.then(|| list.iter().filter_map(|e| e.removed_lines).sum());
        let old_path = list.iter().find_map(|e| e.old_path.clone());
        let mut preview = String::new();
        for entry in &list {
            if entry.diff_preview.trim().is_empty() {
                continue;
            }
            if !preview.is_empty() && !preview.ends_with('\n') {
                preview.push('\n');
            }
            preview.push_str(&entry.diff_preview);
        }
        out.push(CanonicalFileDiffEntry {
            path,
            change_type,
            added_lines,
            removed_lines,
            diff_preview: preview,
            old_path,
        });
    }
    out
}

/// Derives per-turn execution step summaries and merged file diffs across `snapshot.messages`.
pub(crate) fn derive_turn_summaries(snapshot: &SessionSnapshot) -> Vec<CanonicalTurnFeedSummary> {
    if snapshot.messages.is_empty() {
        return Vec::new();
    }
    let mut summaries = Vec::new();
    let mut idx = 0usize;
    let msgs = &snapshot.messages;

    while idx < msgs.len() {
        if msgs[idx].role == "summary" {
            idx += 1;
            continue;
        }
        let mut turn_anchor: Option<String> = None;
        if msgs[idx].role == "user" && !is_supplement_user_message(&msgs[idx]) {
            turn_anchor = Some(msgs[idx].id.clone());
            idx += 1;
        }
        let start = idx;
        while idx < msgs.len() {
            if is_turn_boundary(&msgs[idx]) {
                break;
            }
            idx += 1;
        }
        let turn_slice = &msgs[start..idx];
        let mut first_assistant_id: Option<String> = None;
        let mut last_assistant_id: Option<String> = None;

        let mut completed_step_count = 0u32;
        let mut thinking_count = 0u32;
        let mut notice_count = 0u32;
        let mut failure_count = 0u32;
        let mut is_running = false;
        let mut saw_tool_record = false;

        let mut cat_order: Vec<&'static str> = Vec::new();
        let mut cat_counts: HashMap<&'static str, u32> = HashMap::new();

        let mut diff_order: Vec<String> = Vec::new();
        let mut diff_grouped: HashMap<String, Vec<CanonicalFileDiffEntry>> = HashMap::new();
        let mut native_diff_paths: HashSet<String> = HashSet::new();
        let mut pending_edit_diffs: Vec<(CanonicalFileDiffEntry, ExecState)> = Vec::new();
        let mut diff_has_running = false;
        let mut diff_has_failed = false;
        let mut tool_file_changes = Vec::new();

        for msg in turn_slice {
            if msg.role != "assistant" ||
                (snapshot.key.provider == crate::session_runtime::types::ProviderId::Claude &&
                    msg.meta["foldedIntoParentToolId"].as_str().is_some_and(|id| !id.trim().is_empty())) {
                continue;
            }
            if first_assistant_id.is_none() {
                first_assistant_id = Some(msg.id.clone());
            }
            last_assistant_id = Some(msg.id.clone());
            if msg.streaming {
                is_running = true;
            }

            // Count reasoning steps
            let mut saw_reasoning_block = false;
            for (b_idx, block) in msg.blocks.iter().enumerate() {
                if let MessageBlock::Reasoning { text } = block {
                    if !text.trim().is_empty() {
                        saw_reasoning_block = true;
                        let tail_streaming = msg.streaming && b_idx + 1 == msg.blocks.len();
                        if tail_streaming {
                            is_running = true;
                        } else {
                            thinking_count += 1;
                            completed_step_count += 1;
                        }
                    }
                }
            }
            if !saw_reasoning_block
                && msg
                    .thought
                    .as_deref()
                    .is_some_and(|t| !t.trim().is_empty())
            {
                if msg.streaming {
                    is_running = true;
                } else {
                    thinking_count += 1;
                    completed_step_count += 1;
                }
            }

            // Process tool calls & diffs
            for tool in &msg.tool_calls {
                saw_tool_record = true;
                let state = ExecState::from_status(&tool.status);
                if state.is_active() {
                    is_running = true;
                }
                if is_groupable_tool(tool, state) && !state.is_active() {
                    completed_step_count += 1;
                    if is_system_notice_tool(tool) {
                        notice_count += 1;
                    } else {
                        let cat = resolve_semantic_category(&tool.kind, &tool.name);
                        if !cat_counts.contains_key(cat) {
                            cat_order.push(cat);
                        }
                        *cat_counts.entry(cat).or_insert(0) += 1;
                    }
                    if is_failed_tool(tool, state) {
                        failure_count += 1;
                    }
                }

                // Native diffs
                let native_diffs = extract_native_file_diffs(tool);
                let is_native = !native_diffs.is_empty();
                let tool_diffs = if is_native { native_diffs } else { extract_edit_tool_diffs(tool, state) };
                // Preserve the original per-tool path order for auto-preview without
                // repeating potentially large Diff text. Native parsed change types
                // beat path-only metadata (notably deletions/renames).
                let mut paths: Vec<CanonicalToolFilePath> = tool_diffs.iter().map(|entry| CanonicalToolFilePath {
                    path: entry.path.clone(),
                    change_type: entry.change_type.clone(),
                }).collect();
                if resolve_tool_type(&tool.kind, &tool.name) == "EDIT_FILE" &&
                    !matches!(state, ExecState::Rejected | ExecState::Canceled) {
                    let path_list = tool.meta.get("filePaths").and_then(Value::as_array)
                        .or_else(|| tool.meta.get("paths").and_then(Value::as_array));
                    if let Some(path_list) = path_list {
                        let deleted = matches!(tool.name.to_ascii_lowercase().as_str(), "delete" | "delete_file")
                            || matches!(tool.kind.to_ascii_lowercase().as_str(), "delete" | "delete_file")
                            || json_str(&tool.meta, "changeType").is_some_and(|s| s.eq_ignore_ascii_case("delete"));
                        for path in path_list.iter().filter_map(Value::as_str).map(str::trim).filter(|path| !path.is_empty()) {
                            if !paths.iter().any(|entry| entry.path == path) {
                                paths.push(CanonicalToolFilePath {
                                    path: path.to_owned(),
                                    change_type: if deleted { "delete" } else { "modify" }.to_owned(),
                                });
                            }
                        }
                    }
                }
                if !paths.is_empty() {
                    tool_file_changes.push(CanonicalToolFileChange {
                        message_id: msg.id.clone(),
                        tool_id: tool.id.clone(),
                        status: tool.status.clone(),
                        entries: paths,
                    });
                }
                if is_native {
                    if state.is_active() {
                        diff_has_running = true;
                    } else if state == ExecState::Failed {
                        diff_has_failed = true;
                    }
                    for entry in tool_diffs {
                        let key = if entry.path.trim().is_empty() {
                            "未命名文件".to_owned()
                        } else {
                            entry.path.trim().to_owned()
                        };
                        native_diff_paths.insert(key.clone());
                        if !diff_grouped.contains_key(&key) {
                            diff_order.push(key.clone());
                        }
                        diff_grouped.entry(key).or_default().push(entry);
                    }
                } else {
                    for entry in tool_diffs {
                        pending_edit_diffs.push((entry, state));
                    }
                }
            }
        }

        for (entry, state) in pending_edit_diffs {
            let key = if entry.path.trim().is_empty() {
                "未命名文件".to_owned()
            } else {
                entry.path.trim().to_owned()
            };
            if native_diff_paths.contains(&key) {
                continue;
            }
            if state.is_active() {
                diff_has_running = true;
            } else if state == ExecState::Failed {
                diff_has_failed = true;
            }
            if !diff_grouped.contains_key(&key) {
                diff_order.push(key.clone());
            }
            diff_grouped.entry(key).or_default().push(entry);
        }

        let merged_file_diffs = merge_grouped_file_diffs(diff_order, diff_grouped);
        let diff_status = (!merged_file_diffs.is_empty()).then(|| {
            if diff_has_running {
                "RUNNING".to_owned()
            } else if diff_has_failed {
                "FAILED".to_owned()
            } else {
                "SUCCESS".to_owned()
            }
        });

        let category_counts: Vec<CanonicalOperationCount> = cat_order
            .into_iter()
            .filter_map(|cat| {
                cat_counts.get(cat).copied().map(|count| CanonicalOperationCount {
                    category: cat.to_owned(),
                    count,
                })
            })
            .collect();

        if let (Some(first_id), Some(last_id)) = (first_assistant_id, last_assistant_id) {
            if completed_step_count > 0 || !merged_file_diffs.is_empty() || is_running || saw_tool_record {
                summaries.push(CanonicalTurnFeedSummary {
                    turn_anchor_message_id: turn_anchor,
                    first_assistant_message_id: first_id,
                    last_assistant_message_id: last_id,
                    completed_step_count,
                    thinking_count,
                    notice_count,
                    failure_count,
                    is_running,
                    category_counts,
                    merged_file_diffs,
                    diff_status,
                    diff_projection_complete: true,
                    tool_file_changes: Some(tool_file_changes),
                });
            }
        }
    }

    summaries
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::{ProviderId, SessionKey};
    use serde_json::json;

    fn mk_msg(
        id: &str,
        role: &str,
        thought: Option<&str>,
        tools: Vec<ToolRecord>,
        meta: Value,
    ) -> SessionMessage {
        SessionMessage {
            id: id.to_owned(),
            role: role.to_owned(),
            text: String::new(),
            thought: thought.map(str::to_owned),
            tool_calls: tools,
            blocks: Vec::new(),
            content_rev: 1,
            turn_id: None,
            streaming: false,
            meta,
            updated_at_ms: 1000,
        }
    }

    fn mk_tool(
        id: &str,
        kind: &str,
        name: &str,
        status: &str,
        command: Option<&str>,
        output: &str,
        meta: Value,
    ) -> ToolRecord {
        ToolRecord {
            id: id.to_owned(),
            kind: kind.to_owned(),
            name: name.to_owned(),
            status: status.to_owned(),
            command: command.map(str::to_owned),
            output: output.to_owned(),
            exit_code: if status == "FAILED" { Some(1) } else { Some(0) },
            meta,
        }
    }

    #[test]
    fn summarizes_categories_thinking_failures_and_merges_file_diffs_per_turn() {
        let key = SessionKey::validated("default", ProviderId::Codex, "c-feed").unwrap();
        let mut snap = SessionSnapshot::empty(key);
        snap.messages = vec![
            mk_msg("u1", "user", None, vec![], Value::Null),
            mk_msg(
                "a1",
                "assistant",
                Some("Inspecting files"),
                vec![
                    mk_tool("t1", "read_file", "view_file", "SUCCESS", Some("a.rs"), "", Value::Null),
                    mk_tool(
                        "t2",
                        "edit_file",
                        "apply_patch",
                        "SUCCESS",
                        None,
                        "",
                        json!({
                            "inputRaw": "*** Begin Patch\n*** Add File: src/new.rs\n+fn a() {}\n+fn b() {}\n*** Update File: src/lib.rs\n-old\n+new1\n+new2\n*** End Patch"
                        }),
                    ),
                    mk_tool("t3", "bash", "run_command", "FAILED", Some("cargo test"), "err", Value::Null),
                ],
                Value::Null,
            ),
            // Supplement user message must NOT start a new turn
            mk_msg("u1-supp", "user", None, vec![], json!({"isSupplement": true})),
            mk_msg(
                "a2",
                "assistant",
                None,
                vec![mk_tool(
                    "t4",
                    "edit_file",
                    "edit_file",
                    "SUCCESS",
                    Some("src/lib.rs"),
                    "",
                    json!({
                        "inputRaw": "{\"file_path\":\"src/lib.rs\",\"old_string\":\"x\",\"new_string\":\"y\\nz\"}"
                    }),
                )],
                Value::Null,
            ),
        ];

        let summaries = derive_turn_summaries(&snap);
        assert_eq!(summaries.len(), 1);
        let s = &summaries[0];
        assert_eq!(s.turn_anchor_message_id.as_deref(), Some("u1"));
        assert_eq!(s.first_assistant_message_id, "a1");
        assert_eq!(s.last_assistant_message_id, "a2");
        assert_eq!(s.thinking_count, 1);
        assert_eq!(s.failure_count, 1);
        assert_eq!(s.completed_step_count, 5); // 1 thinking + 4 tools
        assert_eq!(
            s.category_counts,
            vec![
                CanonicalOperationCount { category: "READ_FILE".to_owned(), count: 1 },
                CanonicalOperationCount { category: "EDIT_FILE".to_owned(), count: 2 },
                CanonicalOperationCount { category: "RUN_COMMAND".to_owned(), count: 1 },
            ]
        );
        assert_eq!(s.merged_file_diffs.len(), 2);
        assert_eq!(s.merged_file_diffs[0].path, "src/new.rs");
        assert_eq!(s.merged_file_diffs[0].change_type, "add");
        assert_eq!(s.merged_file_diffs[0].added_lines, Some(2));
        assert_eq!(s.merged_file_diffs[1].path, "src/lib.rs");
        assert_eq!(s.merged_file_diffs[1].change_type, "modify");
        // Merged across t2 (+2/-1) and t4 (+2/-1) -> (+4/-2)
        assert_eq!(s.merged_file_diffs[1].added_lines, Some(4));
        assert_eq!(s.merged_file_diffs[1].removed_lines, Some(2));
        assert_eq!(s.diff_status.as_deref(), Some("SUCCESS"));
    }

    #[test]
    fn current_projection_handles_structured_input_and_native_turn_boundaries() {
        let key = SessionKey::validated("default", ProviderId::Claude, "c-typed").unwrap();
        let mut snap = SessionSnapshot::empty(key);
        snap.messages = vec![
            mk_msg("u1", "user", None, vec![], Value::Null),
            mk_msg("a1", "assistant", None, vec![mk_tool("t1", "edit_file", "write", "SUCCESS",
                None, "", json!({"input":{"file_path":"first.kt","content":"line1\nline2"}}))], Value::Null),
            mk_msg("child", "assistant", None, vec![mk_tool("duplicate", "edit_file", "write", "SUCCESS",
                None, "", json!({"input":{"file_path":"child.kt","content":"child"}}))],
                json!({"foldedIntoParentToolId":"parent"})),
            mk_msg("steer", "user", None, vec![], json!({"tags":["agclio:steer"]})),
            mk_msg("a2", "assistant", None, vec![mk_tool("t2", "edit_file", "edit", "SUCCESS",
                None, "", json!({"arguments":{"file_path":"first.kt","edits":[],
                 "old_string":"line1","new_string":"changed"}}))], Value::Null),
            mk_msg("summary", "summary", None, vec![], Value::Null),
            mk_msg("a3", "assistant", None, vec![mk_tool("question", "ask_choice", "ask_choice",
                "WAITING_INPUT", None, "", Value::Null)], Value::Null),
        ];
        let turns = derive_turn_summaries(&snap);
        assert_eq!(turns.len(), 2);
        assert_eq!(turns[0].turn_anchor_message_id.as_deref(), Some("u1"));
        assert_eq!(turns[0].first_assistant_message_id, "a1");
        assert_eq!(turns[0].last_assistant_message_id, "a2");
        assert_eq!(turns[0].merged_file_diffs.len(), 1);
        assert_eq!(turns[0].merged_file_diffs[0].path, "first.kt");
        assert_eq!(turns[0].merged_file_diffs[0].added_lines, Some(3));
        assert_eq!(turns[0].merged_file_diffs[0].removed_lines, Some(1));
        assert!(turns.iter().all(|turn| turn.diff_projection_complete));
        assert_eq!(turns[1].first_assistant_message_id, "a3");
        assert!(turns[1].merged_file_diffs.is_empty());
        assert!(turns[1].category_counts.is_empty());
        let per_tool = turns[0].tool_file_changes.as_ref().unwrap();
        assert_eq!(per_tool.len(), 2);
        assert_eq!(per_tool[0].message_id, "a1");
        assert_eq!(per_tool[1].message_id, "a2");
        assert!(per_tool.iter().all(|record| record.entries[0].path == "first.kt"));
        assert_eq!(turns[1].tool_file_changes.as_ref().unwrap().len(), 0);
    }

    #[test]
    fn per_tool_path_receipt_preserves_native_delete_and_reported_extra_paths_without_diff_text() {
        let key = SessionKey::validated("default", ProviderId::Codex, "typed-paths").unwrap();
        let mut snap = SessionSnapshot::empty(key);
        snap.messages = vec![mk_msg("u", "user", None, vec![], Value::Null), mk_msg("a", "assistant", None,
            vec![mk_tool("edit", "edit_file", "edit", "SUCCESS", None, "", json!({
                "diffs": [{"path": "removed.html", "changeType":"delete", "diffPreview":"-removed"}],
                "filePaths": ["removed.html", "retained.js"]
            }))], Value::Null)];
        let turns = derive_turn_summaries(&snap);
        let rows = turns[0].tool_file_changes.as_ref().unwrap();
        assert_eq!(rows[0].entries[0].change_type, "delete");
        assert_eq!(rows[0].entries[1].path, "retained.js");
        assert_eq!(rows[0].status, "SUCCESS");
        let json = serde_json::to_string(rows).unwrap();
        assert!(!json.contains("diffPreview") && !json.contains("-removed"));
    }

    #[test]
    fn native_diff_takes_precedence_over_edit_tool_for_same_path() {
        let key = SessionKey::validated("default", ProviderId::Claude, "c-native").unwrap();
        let mut snap = SessionSnapshot::empty(key);
        snap.messages = vec![
            mk_msg("u1", "user", None, vec![], Value::Null),
            mk_msg(
                "a1",
                "assistant",
                None,
                vec![
                    mk_tool(
                        "t1",
                        "edit_file",
                        "edit_file",
                        "SUCCESS",
                        Some("app.kt"),
                        "",
                        json!({
                            "diffs": [{
                                "path": "app.kt",
                                "changeType": "modify",
                                "addedLines": 10,
                                "removedLines": 3,
                                "diffPreview": "+native"
                            }]
                        }),
                    ),
                    mk_tool(
                        "t2",
                        "edit_file",
                        "edit_file",
                        "SUCCESS",
                        Some("app.kt"),
                        "(+1/-1 lines)",
                        Value::Null,
                    ),
                ],
                Value::Null,
            ),
        ];

        let summaries = derive_turn_summaries(&snap);
        assert_eq!(summaries.len(), 1);
        assert_eq!(summaries[0].merged_file_diffs.len(), 1);
        assert_eq!(summaries[0].merged_file_diffs[0].added_lines, Some(10));
        assert_eq!(summaries[0].merged_file_diffs[0].removed_lines, Some(3));
    }
}
