//! Normalize native AGY tool steps and real file-edit receipts into the SessionRuntime ToolRecord contract.
//! The same function is called for streaming steps and native history; it does not read
//! or modify the workspace and never treats the cumulative review as a per-step diff.
use crate::session_runtime::types::ToolRecord;
use serde_json::{Value, json};

const PREVIEW_BYTES: usize = 256 * 1024;

fn path(value: &Value) -> Option<String> {
    let value = value.as_str()?.trim();
    let value = value.strip_prefix("file://").unwrap_or(value);
    (!value.is_empty() && !value.contains(['\0', '\r', '\n'])).then(|| value.to_owned())
}

fn scoped_path(value: &Value) -> Option<String> {
    path(&value["absoluteUri"]).or_else(|| path(&value["absolutePathMigrateMeToUri"]))
}

#[derive(Default)]
struct Preview {
    text: String,
    added: u32,
    removed: u32,
    truncated: bool,
}

impl Preview {
    fn line(&mut self, sign: char, line: &str) {
        match sign {
            '+' => self.added = self.added.saturating_add(1),
            '-' => self.removed = self.removed.saturating_add(1),
            _ => {}
        }
        if self.truncated { return; }
        if self.text.len().saturating_add(line.len()).saturating_add(2) > PREVIEW_BYTES {
            self.truncated = true;
            return;
        }
        if !self.text.is_empty() { self.text.push('\n'); }
        self.text.push(sign);
        self.text.push_str(line);
    }

    fn finish(mut self) -> String {
        if self.truncated {
            self.text.push_str("\n...[output truncated]...");
        }
        self.text
    }
}

/// Native UnifiedDiffLine.type is the operation; text is the source line, not a
/// pre-prefixed patch. This preserves deleted lines starting with '-' as well as blank lines.
fn native_diff(diff: &Value) -> Option<Preview> {
    let lines = diff["unifiedDiff"]["lines"].as_array()?;
    if lines.is_empty() { return None; }
    let mut result = Preview::default();
    for line in lines {
        if !line.is_object() { return None; }
        let kind = &line["type"];
        let sign = match (kind.as_str(), kind.as_u64()) {
            (Some("UNIFIED_DIFF_LINE_TYPE_INSERT" | "1"), _) | (_, Some(1)) => '+',
            (Some("UNIFIED_DIFF_LINE_TYPE_DELETE" | "2"), _) | (_, Some(2)) => '-',
            (Some("UNIFIED_DIFF_LINE_TYPE_UNCHANGED" | "3"), _) | (_, Some(3)) => ' ',
            _ => return None,
        };
        // Proto3 elides an empty string; an explicitly typed empty line is valid.
        let text = line.get("text").map_or(Some(""), Value::as_str)?;
        // A typed record is one line; don't silently fabricate coordinates for malformed multiline text.
        if text.contains('\n') { return None; }
        result.line(sign, text);
    }
    Some(result)
}

fn chunks(value: &Value, infos: bool) -> Option<Preview> {
    let chunks = value.as_array()?;
    if chunks.is_empty() { return None; }
    let mut result = Preview::default();
    for raw in chunks {
        // Fuzzy/rejected matches don't establish the actual old text of the edit.
        let chunk = if infos {
            if raw["error"].as_bool() == Some(true) || raw["isNonExact"].as_bool() == Some(true) {
                return None;
            }
            raw.get("originalChunk")?
        } else { raw };
        if !chunk.is_object() { return None; }
        let old = chunk.get("targetContent").map_or(Some(""), Value::as_str)?;
        let new = chunk.get("replacementContent").map_or(Some(""), Value::as_str)?;
        for line in old.lines() { result.line('-', line); }
        for line in new.lines() { result.line('+', line); }
    }
    (result.added > 0 || result.removed > 0).then_some(result)
}

fn creation_lines(value: &Value) -> Option<Preview> {
    let lines = value.as_array()?;
    if lines.is_empty() { return None; }
    let mut result = Preview::default();
    for line in lines {
        let line = line.as_str()?;
        if line.contains('\n') { return None; }
        result.line('+', line);
    }
    Some(result)
}

fn original_deleted_text(value: &Value) -> Option<Preview> {
    let text = value.as_str()?;
    if text.is_empty() { return None; }
    let mut result = Preview::default();
    for line in text.lines() { result.line('-', line); }
    Some(result)
}

fn count(value: &Value) -> Option<u32> {
    let n = value.as_u64().or_else(|| value.as_str()?.parse().ok())?;
    (n <= i32::MAX as u64).then_some(n as u32)
}

fn native_stats(stats: &Value) -> Option<(u32,u32)> {
    let obj = stats.as_object()?;
    if !obj.contains_key("additions") && !obj.contains_key("deletions") { return None; }
    Some((obj.get("additions").map_or(Some(0), count)?,
        obj.get("deletions").map_or(Some(0), count)?))
}

fn rejected(value: &Value) -> bool {
    matches!(value.as_str(), Some("ACKNOWLEDGEMENT_TYPE_REJECT" | "2")) || value.as_u64() == Some(2)
}

fn file_change_kind(value: &Value) -> &'static str {
    match (value.as_str(), value.as_u64()) {
        (Some("FILE_CHANGE_TYPE_CREATE" | "1"), _) | (_,Some(1)) => "add",
        (Some("FILE_CHANGE_TYPE_EDIT" | "2"), _) | (_,Some(2)) => "modify",
        (Some("FILE_CHANGE_TYPE_DELETE" | "3"), _) | (_,Some(3)) => "delete",
        _ => "unknown",
    }
}

fn argument_path(step: &Value) -> Option<String> {
    let raw = step["metadata"]["toolCall"]["argumentsJson"].as_str()?;
    let args: Value = serde_json::from_str(raw).ok()?;
    ["TargetFile", "AbsolutePath", "Path", "path", "file_path"].iter()
        .find_map(|key| path(&args[*key]))
}

fn project_file_edit(step_idx: usize, step: &Value, status: &str) -> Option<ToolRecord> {
    let (target, old_path, change, native_name, preview, stats, ack) =
        if let Some(action) = step.get("codeAction").filter(|a| a.is_object()) {
            let spec = &action["actionSpec"];
            let result = &action["actionResult"]["edit"];
            let target = scoped_path(result)
                .or_else(|| scoped_path(&spec["command"]["file"]))
                .or_else(|| scoped_path(&spec["createFile"]["path"]))
                .or_else(|| scoped_path(&spec["deleteFile"]["path"]))
                .or_else(|| scoped_path(&spec["sed"]["path"]))
                .or_else(|| argument_path(step))?;
            let change = if spec["deleteFile"].is_object() { "delete" }
                else if result["createFile"].as_bool() == Some(true)
                    || spec["createFile"].is_object() && spec["createFile"]["overwrite"].as_bool() != Some(true)
                        && spec["createFile"]["append"].as_bool() != Some(true) { "add" }
                else { "modify" };
            let preview = native_diff(&result["diff"])
                .or_else(|| chunks(&action["replacementInfos"], true))
                .or_else(|| (change == "delete").then(|| original_deleted_text(&result["originalContent"])).flatten());
            (target, None, change, "code_action", preview, native_stats(&action["diffStats"]), &action["acknowledgementType"])
        } else if let Some(write) = step.get("writeToFile").filter(|a| a.is_object()) {
            let target = path(&write["targetFileUri"]).or_else(|| argument_path(step))?;
            let create = write["fileCreated"].as_bool() == Some(true);
            let preview = native_diff(&write["diff"])
                .or_else(|| create.then(|| creation_lines(&write["codeContent"])).flatten());
            (target, None, if create { "add" } else { "modify" }, "write_to_file",
                preview, None, &write["acknowledgementType"])
        } else if let Some(file) = step.get("fileChange").filter(|a| a.is_object()) {
            let target = path(&file["absolutePathUri"]).or_else(|| argument_path(step))?;
            let preview = native_diff(&file["diff"])
                .or_else(|| chunks(&file["replacementInfos"], true))
                .or_else(|| chunks(&file["replacementChunks"], false));
            (target, None, file_change_kind(&file["fileChangeType"]), "file_change", preview, None, &Value::Null)
        } else if let Some(mv) = step.get("move").filter(|a| a.is_object()) {
            let old = path(&mv["srcAbsolutePathUri"])?;
            let new = path(&mv["dstAbsolutePathUri"])?;
            (new, Some(old), "rename", "move", None, None, &Value::Null)
        } else { return None; };

    let status = if rejected(ack) { "REJECTED" } else { status };
    let counts = stats.or_else(|| preview.as_ref().map(|p| (p.added, p.removed)));
    let diff_preview = if let Some(old) = &old_path {
        format!("rename from {old}\nrename to {target}")
    } else { preview.map(Preview::finish).unwrap_or_default() };
    let mut paths = vec![target.clone()];
    if let Some(old) = &old_path { paths.push(old.clone()); }
    let mut meta = json!({"stepIndex":step_idx,"filePaths":paths});
    // The proposed edit still has a tool row and its real terminal status.
    // Don't report a declined/canceled file change as completed.
    if !matches!(status, "REJECTED" | "CANCELED") {
        meta["diffs"] = json!([{
            "path":target,
            "oldPath":old_path,
            "changeType":change,
            "addedLines":counts.map(|p|p.0),
            "removedLines":counts.map(|p|p.1),
            "diffPreview":diff_preview
        }]);
    }
    let name = step["metadata"]["toolCall"]["name"].as_str().filter(|s| !s.is_empty()).unwrap_or(native_name);
    Some(ToolRecord {
        id:format!("step:{step_idx}"), kind:"file_change".into(), name:name.into(), status:status.into(),
        command:Some(target), output:step["metadata"]["toolSummary"].as_str().unwrap_or("").to_owned(),
        exit_code:None, meta,
    })
}

pub(super) fn map_step_status(status: &Value) -> &'static str {
    match (status.as_str(), status.as_u64()) {
        (Some("CORTEX_STEP_STATUS_DONE" | "3"), _) | (_,Some(3)) => "SUCCESS",
        (Some("CORTEX_STEP_STATUS_ERROR" | "7"), _) | (_,Some(7)) => "ERROR",
        (Some("CORTEX_STEP_STATUS_CANCELED" | "CORTEX_STEP_STATUS_INTERRUPTED" | "6" | "12"), _)
            | (_,Some(6 | 12)) => "CANCELED",
        (Some("CORTEX_STEP_STATUS_WAITING" | "9"), _) | (_,Some(9)) => "WAITING",
        (Some("CORTEX_STEP_STATUS_PENDING" | "CORTEX_STEP_STATUS_QUEUED" | "1" | "11"), _)
            | (_,Some(1 | 11)) => "PENDING",
        (Some("CORTEX_STEP_STATUS_RUNNING" | "CORTEX_STEP_STATUS_GENERATING" | "2" | "8"), _)
            | (_,Some(2 | 8)) => "RUNNING",
        _ => "UNKNOWN",
    }
}

pub(super) fn tool_record_from_step(step_idx: usize, step: &Value) -> Option<ToolRecord> {
    let status = map_step_status(&step["status"]).to_owned();
    if let Some(edit) = project_file_edit(step_idx, step, &status) { return Some(edit); }
    if let Some(rc) = step.get("runCommand").filter(|v| v.is_object()) {
        let cmd = rc["commandLine"]
            .as_str()
            .filter(|s| !s.is_empty())
            .or_else(|| rc["proposedCommandLine"].as_str().filter(|s| !s.is_empty()))
            .or_else(|| rc["command"].as_str())
            .map(str::to_owned);
        let mut output = rc["stdout"].as_str().unwrap_or("").to_owned();
        if let Some(stderr) = rc["stderr"].as_str().filter(|s| !s.is_empty()) {
            if !output.is_empty() {
                output.push('\n');
            }
            output.push_str(stderr);
        }
        return Some(ToolRecord {
            id: format!("step:{step_idx}"),
            kind: "run_command".to_owned(),
            name: "run_command".to_owned(),
            status,
            command: cmd,
            output,
            exit_code: rc["exitCode"].as_i64().map(|v| v as i32),
            meta: json!({ "stepIndex": step_idx, "cwd": rc["cwd"] }),
        });
    }
    if let Some(mcp) = step.get("mcpTool").filter(|v| v.is_object()) {
        let name = mcp["toolCall"]["name"]
            .as_str()
            .or_else(|| mcp["serverName"].as_str())
            .unwrap_or("mcp_tool")
            .to_owned();
        return Some(ToolRecord {
            id: format!("step:{step_idx}"),
            kind: "mcp".to_owned(),
            name,
            status,
            command: None,
            output: mcp["resultString"].as_str().unwrap_or("").to_owned(),
            exit_code: None,
            meta: json!({ "stepIndex": step_idx, "serverName": mcp["serverName"] }),
        });
    }
    if let Some(aq) = step.get("askQuestion").filter(|v| v.is_object()) {
        return Some(ToolRecord {
            id: format!("step:{step_idx}"),
            kind: "ask_question".to_owned(),
            name: "ask_question".to_owned(),
            status,
            command: None,
            output: String::new(),
            exit_code: None,
            meta: json!({ "stepIndex": step_idx, "questions": aq["questions"] }),
        });
    }
    let step_type = step["type"].as_str().unwrap_or("");
    if matches!(
        step_type,
        "CORTEX_STEP_TYPE_CODE_ACTION"
            | "CORTEX_STEP_TYPE_VIEW_FILE"
            | "CORTEX_STEP_TYPE_GREP_SEARCH"
            | "CORTEX_STEP_TYPE_FIND"
            | "CORTEX_STEP_TYPE_LIST_DIRECTORY"
            | "CORTEX_STEP_TYPE_READ_URL_CONTENT"
            | "CORTEX_STEP_TYPE_SEARCH_WEB"
    ) {
        let name = step["metadata"]["toolCall"]["name"]
            .as_str()
            .unwrap_or(step_type)
            .to_owned();
        return Some(ToolRecord {
            id: format!("step:{step_idx}"),
            kind: step_type.to_ascii_lowercase(),
            name,
            status,
            command: None,
            output: step["metadata"]["toolSummary"]
                .as_str()
                .unwrap_or("")
                .to_owned(),
            exit_code: None,
            meta: json!({ "stepIndex": step_idx }),
        });
    }
    None
}

