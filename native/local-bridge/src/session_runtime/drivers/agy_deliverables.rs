//! Explicit AGY native notification file references, not inferred paths from chat prose.
//! The Android host still verifies shared-workspace files and materializes them through
//! the same scoped ArtifactDelivery interface as other hosted providers.
use crate::session_runtime::types::{SessionMessage, now_ms};
use super::tool_projection::map_step_status;
use serde_json::{Value, json};
use std::{collections::HashSet, path::PathBuf};

fn presented_path(raw: &str) -> Option<String> {
    if raw.is_empty() || raw.ends_with('/') || raw.len() > 4096 || raw.contains(['\0','\r','\n']) { return None; }
    let file = if raw.starts_with("file://") {
        // Standard file-URI decoding preserves spaces and refuses non-local authorities.
        url::Url::parse(raw).ok()?.to_file_path().ok()?
    } else {
        PathBuf::from(raw)
    };
    if !file.is_absolute() || file.file_name().is_none() { return None; }
    let path = file.to_str()?;
    (!path.contains(['\0','\r','\n'])).then(|| path.to_owned())
}

pub(super) fn notification_message(step_idx: usize, step: &Value) -> Option<SessionMessage> {
    let notify = step.get("notifyUser")?.as_object()?;
    let text = notify.get("notificationContent").and_then(Value::as_str).unwrap_or("").to_owned();
    let mut meta = json!({"stepIndex":step_idx,"notifyUser":true});
    if map_step_status(&step["status"]) == "SUCCESS" {
        let mut seen = HashSet::new();
        let files: Vec<_> = notify.get("reviewAbsoluteUris").and_then(Value::as_array)
            .into_iter().flatten().filter_map(Value::as_str).filter_map(presented_path).filter_map(|path| {
                if !seen.insert(path.clone()) { return None; }
                let name = std::path::Path::new(&path).file_name()?.to_str()?;
                Some(json!({"path":path,"name":name}))
            }).take(32).collect();
        if !files.is_empty() { meta["presentedFiles"] = json!(files); }
    }
    if text.is_empty() && meta["presentedFiles"].is_null() { return None; }
    Some(SessionMessage {
        id:format!("step:{step_idx}"), role:"assistant".into(), text, thought:None,
        tool_calls:Vec::new(), turn_id:Some(format!("step:{step_idx}")), streaming:false,
        meta, updated_at_ms:now_ms(), blocks:Vec::new(), content_rev:0,
    })
}
