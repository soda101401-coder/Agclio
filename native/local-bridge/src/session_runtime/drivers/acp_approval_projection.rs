//! Typed approval display metadata, separate from ACP transport and reply ownership.

use crate::session_runtime::types::ApprovalOption;
use serde_json::Value;
use super::super::approval_tool_summary::{identifier, tool_summary};

pub(crate) fn extract_acp_approval_preview(source: &Value) -> Option<String> {
    let tool = &source["toolCall"];
    // AGY ACP sends a call_mcp_tool wrapper with the actual MCP identity in rawInput.
    // Display only the native identifier and bounded action instead of dumping arguments.
    for input in [&tool["rawInput"], &tool["args"]] {
        if let Some(name) = identifier(&input["ToolName"]) {
            return Some(tool_summary(identifier(&input["ServerName"]), name, &input["Arguments"]));
        }
    }
    source["toolCall"]["rawInput"]["command"].as_str()
        .or_else(|| source["toolCall"]["rawInput"]["cmd"].as_str())
        .or_else(|| source["command"].as_str())
        .or_else(|| source["description"].as_str())
        .or_else(|| source["message"].as_str())
        .or_else(|| source["preview"].as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .or_else(|| identifier(&tool["name"]).map(|name| tool_summary(None, name, &tool["rawInput"])))
}

pub(crate) fn parse_acp_approval_options(options: Option<&Value>) -> Vec<ApprovalOption> {
    options
        .and_then(Value::as_array)
        .map(|items| {
            items
                .iter()
                .filter_map(|opt| {
                    let id = opt["optionId"].as_str()
                        .or_else(|| opt["id"].as_str())
                        .map(str::trim)
                        .filter(|s| !s.is_empty())?
                        .to_owned();
                    let label = opt["name"].as_str()
                        .or_else(|| opt["label"].as_str())
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .unwrap_or(&id)
                        .to_owned();
                    let kind = opt["kind"].as_str()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(str::to_owned);
                    Some(ApprovalOption { id, label, kind })
                })
                .collect()
        })
        .unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn native_agy_mcp_permission_displays_real_tool_without_raw_arguments() {
        // Actual AGY 1.6.7 scoped HTTP MCP request_permission wire shape.
        let params = json!({"toolCall":{"name":"call_mcp_tool","title":"MCP Tool video_session",
            "rawInput":{"Arguments":{"action":"list","token":"private","filePath":"/private/file"},
            "ServerName":"agclio-video","ToolName":"video_session"}}});
        assert_eq!(extract_acp_approval_preview(&params).as_deref(),
            Some("agclio-video / video_session (action: list)"));
        let malformed = json!({"toolCall":{"name":"call_mcp_tool","rawInput":{
            "ToolName":"bad name","Arguments":{"action":"/private/file"}}}});
        assert_eq!(extract_acp_approval_preview(&malformed).as_deref(), Some("call_mcp_tool"));
    }
}
