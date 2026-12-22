use super::diff::strip_file_scheme;
use super::types::{ExtractedFileDiff, ProjectedAttachment, RawStep};
use serde_json::Value;
use std::collections::{HashMap, HashSet};

pub(super) fn first_text<'a>(value: &'a Value, keys: &[&str]) -> Option<&'a str> {
    keys.iter()
        .filter_map(|key| value.get(*key)?.as_str())
        .find(|text| !text.trim().is_empty())
}

pub(super) fn user_client_id(step: &RawStep) -> Option<&str> {
    step.user_input.as_ref()?.get("tags")?.as_array()?.iter()
        .filter_map(Value::as_str)
        .filter_map(|tag| tag.strip_prefix("client_msg:").map(str::trim))
        .find(|id| !id.is_empty())
}

pub(super) fn user_attachments(step: &RawStep, step_index: i32) -> Vec<ProjectedAttachment> {
    let Some(input) = &step.user_input else { return Vec::new() };
    let mut output: Vec<ProjectedAttachment> = Vec::new();
    let mut paths: HashMap<String, usize> = HashMap::new();
    let mut inline_payloads = HashSet::new();
    for (group, images) in [("media", false), ("images", true)] {
        let Some(items) = input.get(group).and_then(Value::as_array) else { continue };
        for (index, item) in items.iter().enumerate() {
            let path = strip_file_scheme(first_text(item, &["uri"]).unwrap_or(""));
            let base64 = first_text(item, &["inlineData", "inline_data", "base64Data", "base64_data", "base64"])
                .map(str::trim);
            if path.is_empty() && base64.is_none() { continue }
            let mime = first_text(item, &["mimeType", "mime_type"]).unwrap_or("");
            let extension = path.rsplit_once('.').map(|(_, ext)| ext.to_ascii_lowercase());
            let is_image = images || mime.starts_with("image/") ||
                matches!(extension.as_deref(), Some("png" | "jpg" | "jpeg" | "webp" | "gif" | "svg"));
            let is_audio = mime.starts_with("audio/") ||
                matches!(extension.as_deref(), Some("m4a" | "mp3" | "wav" | "ogg"));
            let duration_seconds = item.get("durationSeconds").or_else(|| item.get("duration_seconds"))
                .and_then(Value::as_f64).unwrap_or_default().max(0.0) as i32;
            let label = first_text(item, &["displayName", "display_name", "caption", "name", "description"]);
            let name = label.map(str::trim).map(ToOwned::to_owned).unwrap_or_else(|| {
                if is_audio && duration_seconds > 0 {
                    format!("Voice Note ({}:{:02})", duration_seconds / 60, duration_seconds % 60)
                } else if is_audio {
                    "Voice Note".into()
                } else if is_image {
                    "Image".into()
                } else {
                    format!("attachment_{index}")
                }
            });
            if !path.is_empty() {
                if let Some(&previous) = paths.get(&path) {
                    let previous: &mut ProjectedAttachment = &mut output[previous];
                    if previous.base64.is_none() { previous.base64 = base64.map(ToOwned::to_owned) }
                    if previous.mime_type.is_empty() { previous.mime_type = mime.to_owned() }
                    previous.is_image |= is_image;
                    previous.is_audio |= is_audio;
                    previous.duration_seconds = previous.duration_seconds.max(duration_seconds);
                    continue;
                }
                paths.insert(path.clone(), output.len());
            } else if !inline_payloads.insert((mime, base64)) {
                continue;
            }
            output.push(ProjectedAttachment {
                id: format!("att_{step_index}_{group}_{index}"), name, path, is_image, is_audio,
                duration_seconds, mime_type: mime.to_owned(), base64: base64.map(ToOwned::to_owned),
            });
        }
    }
    output
}

pub(super) fn tool_output(step: &RawStep, diff: Option<&ExtractedFileDiff>) -> Option<String> {
    if let Some(diff) = diff.filter(|d| !d.unified_diff.trim().is_empty()) {
        return Some(diff.unified_diff.clone());
    }
    if let Some(command) = &step.run_command {
        let combined = command.get("combinedOutput").or_else(|| command.get("combined_output"));
        if let Some(text) = combined.and_then(|v| first_text(v, &["full", "text"]))
            .or_else(|| first_text(command, &["stdout", "output", "stderr"]))
        {
            return Some(text.to_owned());
        }
    }
    if let Some(rows) = step.grep_search.as_ref().and_then(|v| v.get("results")).and_then(Value::as_array) {
        let lines = rows.iter().filter_map(|row| {
            let path = first_text(row, &["relativePath", "relative_path", "absolutePath", "absolute_path"])?;
            let line = row.get("lineNumber").or_else(|| row.get("line_number")).and_then(Value::as_u64).unwrap_or(0);
            Some(format!("{path}:{line}: {}", first_text(row, &["content", "line"]).unwrap_or("")))
        }).collect::<Vec<_>>();
        if !lines.is_empty() { return Some(lines.join("\n")) }
    }
    if let Some(rows) = step.list_directory.as_ref().and_then(|v| v.get("results")).and_then(Value::as_array) {
        let lines = rows.iter().filter_map(|row| {
            let name = first_text(row, &["name"])?;
            let folder = row.get("isDir").or_else(|| row.get("is_dir")).and_then(Value::as_bool).unwrap_or(false);
            Some(if folder { format!("{name}/") } else { name.to_owned() })
        }).collect::<Vec<_>>();
        if !lines.is_empty() { return Some(lines.join("\n")) }
    }
    for value in [
        step.view_file.as_ref(), step.find.as_ref(), step.search_web.as_ref(),
        step.read_url_content.as_ref(), step.mcp_tool.as_ref(),
        step.invoke_subagent.as_ref(), step.browser_subagent.as_ref(),
        step.generic.as_ref().and_then(|v| v.get("result")),
    ].into_iter().flatten() {
        if let Some(text) = first_text(value, &[
            "content", "resultString", "result_string", "truncatedOutput", "truncated_output",
            "rawOutput", "raw_output", "taskSummary", "task_summary",
            "summary", "result", "output", "text",
        ]).or_else(|| value.as_str().filter(|s| !s.trim().is_empty())) {
            return Some(text.to_owned());
        }
        if let Some(uri) = first_text(value, &["fullOutputUri", "full_output_uri", "resultUri", "result_uri"]) {
            return Some(format!("[Output at {uri}]"));
        }
    }
    None
}

pub(super) fn subagent_details(step: &RawStep, output: Option<&str>) -> (Option<String>, Option<String>, Option<String>) {
    let raw = step.invoke_subagent.as_ref().or(step.browser_subagent.as_ref());
    let result: Option<Value> = output.and_then(|text| serde_json::from_str(text).ok());
    let args = step.metadata.as_ref().and_then(|m| m.tool_call.as_ref()).and_then(|t| {
        t.args.clone().or_else(|| t.arguments_json.as_deref().and_then(|json| serde_json::from_str(json).ok()))
    });
    let value = |keys: &[&str]| {
        [result.as_ref(), raw, args.as_ref()].into_iter().flatten()
            .find_map(|value| first_text(value, keys)).map(str::trim).map(ToOwned::to_owned)
    };
    let child = value(&["conversationId", "conversation_id", "subagentId", "subagent_id"]);
    let role = value(&["subagentName", "subagent_name", "role", "Role"]);
    let summary = value(&["taskSummary", "task_summary", "summary", "result", "message", "output"])
        .or_else(|| output.map(ToOwned::to_owned))
        .and_then(|text| {
            let line = text.lines().map(str::trim).find(|line| !line.is_empty())?;
            let mut chars = line.chars();
            let mut summary: String = chars.by_ref().take(36).collect();
            if chars.next().is_some() { summary.push('…') }
            Some(summary)
        });
    (child, role, summary)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn attachment_projection_keeps_identity_and_deduplicates_paths() {
        let step = RawStep { user_input: Some(json!({
            "tags": ["client_msg:", "client_msg:cid"],
            "media": [{"uri": "file:///tmp/image.png", "displayName": "截图"}],
            "images": [{"uri": "/tmp/image.png", "base64Data": "YQ=="}]
        })), ..Default::default() };
        let attachments = user_attachments(&step, 4);
        assert_eq!(user_client_id(&step), Some("cid"));
        assert_eq!(attachments.len(), 1);
        assert_eq!(attachments[0].name, "截图");
        assert_eq!(attachments[0].base64.as_deref(), Some("YQ=="));
    }

    #[test]
    fn tool_output_preserves_command_text_and_subagent_context() {
        let step = RawStep {
            run_command: Some(json!({"combinedOutput": {"full": "hi\n"}})),
            invoke_subagent: Some(json!({"conversationId": "child", "role": "review"})),
            ..Default::default()
        };
        assert_eq!(tool_output(&step, None).as_deref(), Some("hi\n"));
        assert_eq!(subagent_details(&step, Some("done")),
            (Some("child".into()), Some("review".into()), Some("done".into())));
    }
}
