//! Bounded native tool identity for approval previews. Do not serialize tool inputs:
//! they may contain files, credentials or user text.
use serde_json::Value;

pub(super) fn identifier(value: &Value) -> Option<&str> {
    value.as_str().filter(|s| !s.is_empty() && s.len() <= 128 &&
        s.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_'|b'-'|b'.'|b':')))
}

pub(super) fn tool_summary(server: Option<&str>, name: &str, args: &Value) -> String {
    let mut summary = match server {
        Some(server) => format!("{server} / {name}"),
        None => name.to_owned(),
    };
    if let Some(action) = identifier(&args["action"]) {
        summary.push_str(&format!(" (action: {action})"));
    }
    summary
}
