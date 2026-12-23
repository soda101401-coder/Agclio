//! Typed approval display metadata, separate from ACP transport and reply ownership.

use crate::session_runtime::types::ApprovalOption;
use serde_json::Value;

pub(crate) fn extract_acp_approval_preview(source: &Value) -> Option<String> {
    source["toolCall"]["rawInput"]["command"].as_str()
        .or_else(|| source["toolCall"]["rawInput"]["cmd"].as_str())
        .or_else(|| source["command"].as_str())
        .or_else(|| source["description"].as_str())
        .or_else(|| source["message"].as_str())
        .or_else(|| source["preview"].as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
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
