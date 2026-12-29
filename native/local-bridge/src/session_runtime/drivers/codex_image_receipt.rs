//! Image generation is already performed by native Codex; project its receipt.
use super::*;
use std::path::{Component, Path};

fn workspace_path<'a>(item: &'a Value, cwd: Option<&str>) -> Option<&'a str> {
    // An environment URI names a registered producing machine. Until that
    // machine has a proven workspace mapping it must not become a local file.
    if !item["savedPathUri"].is_null() { return None; }
    let raw = item["savedPath"].as_str()?;
    if raw.len() > 4096 || raw.contains(['\0', '\r', '\n', '\\']) || raw.ends_with('/') {
        return None;
    }
    let path = Path::new(raw);
    let root = Path::new(cwd?);
    if !path.is_absolute() || !root.is_absolute()
        || path.components().any(|c| c == Component::ParentDir)
        || root.components().any(|c| c == Component::ParentDir)
        || path == root || !path.starts_with(root) {
        return None;
    }
    path.file_name()?;
    Some(raw)
}

pub(super) fn message(item: &Value, turn_id: Option<&str>, cwd: Option<&str>, streaming: bool) -> Option<SessionMessage> {
    if item["type"] != "imageGeneration" { return None; }
    let id = item["id"].as_str().filter(|id| !id.is_empty())?;
    let status = if !item["failure"].is_null() { "FAILED".to_owned() }
        else { normalize_status(item["status"].as_str()) };
    let failure = &item["failure"];
    let mut meta = json!({"itemType":"imageGeneration"});
    if !streaming && status == "SUCCESS" {
        if let Some(path) = workspace_path(item, cwd) {
            let name = Path::new(path).file_name()?.to_str()?;
            meta["presentedFiles"] = json!([{"path":path,"name":name}]);
        }
    }
    let tool = ToolRecord {
        id: id.to_owned(),
        kind: "generate_image".to_owned(),
        name: "imageGeneration".to_owned(),
        status,
        command: item["revisedPrompt"].as_str().map(str::to_owned),
        output: failure["type"].as_str().unwrap_or("").to_owned(),
        exit_code: None,
        meta: json!({"itemType":"imageGeneration","nativeStatus":item["status"],
            "failureType":failure["type"],"limitId":failure["limitId"],"resetsAt":failure["resetsAt"]}),
    };
    // No image contents, input paths, foreign URI, or backend file-id are exposed.
    Some(SessionMessage {
        id: format!("image-generation:{id}"), role: "assistant".to_owned(),
        text: String::new(), thought: None, tool_calls: vec![tool], turn_id: turn_id.map(str::to_owned),
        streaming, meta, updated_at_ms: now_ms(), blocks: Vec::new(), content_rev: 0,
    })
}
