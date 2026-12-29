//! Native public reasoning summaries are distinct indexed parts of an item.
use super::*;

fn summary_id(item_id: &str, index: u64) -> String {
    format!("reasoning:{item_id}:summary:{index}")
}

pub(super) fn summary_delta(params: &Value) -> Option<SessionDelta> {
    let id = params["itemId"].as_str().filter(|s| !s.is_empty())?;
    let index = params["summaryIndex"].as_u64()?;
    let delta = params["delta"].as_str().filter(|s| !s.is_empty())?;
    Some(SessionDelta::ThoughtAppend {
        message_id: summary_id(id, index),
        turn_id: params["turnId"].as_str().map(str::to_owned),
        delta: delta.to_owned(),
    })
}

pub(super) fn summary_messages(item: &Value, turn_id: Option<&str>) -> Vec<SessionMessage> {
    let Some(id) = item["id"].as_str().filter(|s| !s.is_empty()) else { return Vec::new(); };
    item["summary"].as_array().into_iter().flatten().enumerate().filter_map(|(index, part)| {
        let text = part.as_str().or_else(|| part["text"].as_str()).filter(|s| !s.is_empty())?;
        Some(SessionMessage {
            id: summary_id(id, index as u64), role: "assistant".to_owned(), text: String::new(),
            thought: Some(text.to_owned()), tool_calls: Vec::new(), turn_id: turn_id.map(str::to_owned),
            streaming: false, meta: json!({"itemType":"reasoning","summaryIndex":index}),
            updated_at_ms: now_ms(), blocks: Vec::new(), content_rev: 0,
        })
    }).collect()
}
