//! Clean native Claude Code `stream-json` projector into `SessionStore`.
//! Covers text/thinking deltas, tool_use/tool_result correlation, compact_boundary,
//! control_request/cancel, rate_limit_event, and final usage/result.

use crate::session_runtime::{
    store::SessionStore,
    types::{
        now_ms, ApprovalItem, RunPhase, RunState, SessionDelta, SessionKey, SessionMessage,
        ToolRecord, UsageSummary,
    },
};
use serde_json::{json, Value};

pub(crate) fn project_claude_stream_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    match ev["type"].as_str() {
        Some("stream_event") => project_stream_event(store, key, ev),
        Some("assistant") => project_assistant_message(store, key, ev),
        Some("user") => project_user_tool_results(store, key, ev),
        Some("system") if ev["subtype"].as_str() == Some("compact_boundary") => {
            let id = ev["uuid"]
                .as_str()
                .filter(|s| !s.is_empty())
                .unwrap_or("claude-compact")
                .to_owned();
            store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id,
                        role: "summary".to_owned(),
                        text: ev["compact_metadata"]["trigger"]
                            .as_str()
                            .map(|t| format!("Context compacted ({t})"))
                            .unwrap_or_else(|| "Context compacted".to_owned()),
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: None,
                        streaming: false,
                        meta: json!({
                            "itemType": "compact_boundary",
                            "metadata": ev["compact_metadata"],
                        }),
                        updated_at_ms: now_ms(),
                    },
                },
            );
        }
        Some("control_request") => {
            if let Some(request_id) = ev["request_id"].as_str().filter(|s| !s.is_empty()) {
                let kind = ev["request"]["subtype"]
                    .as_str()
                    .unwrap_or("control_request")
                    .to_owned();
                store.apply_delta(
                    key,
                    SessionDelta::ApprovalAdded {
                        approval: ApprovalItem {
                            request_id: request_id.to_owned(),
                            title: kind.clone(),
                            kind,
                            payload: ev["request"].clone(),
                        },
                    },
                );
            }
        }
        Some("control_cancel_request") => {
            if let Some(request_id) = ev["request_id"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    key,
                    SessionDelta::ApprovalResolved {
                        request_id: request_id.to_owned(),
                    },
                );
            }
        }
        Some("rate_limit_event") => {
            store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "rateLimit": ev }),
                },
            );
        }
        Some("result") => {
            let is_error = ev["is_error"].as_bool().unwrap_or(false);
            if let Some(usage) = ev["usage"].as_object() {
                let input = usage.get("input_tokens").and_then(Value::as_u64).unwrap_or(0);
                let output = usage.get("output_tokens").and_then(Value::as_u64).unwrap_or(0);
                let cached = usage
                    .get("cache_read_input_tokens")
                    .and_then(Value::as_u64)
                    .unwrap_or(0);
                store.apply_delta(
                    key,
                    SessionDelta::UsageUpdated {
                        usage: UsageSummary {
                            input_tokens: input,
                            output_tokens: output,
                            cached_input_tokens: cached,
                            total_tokens: input + output,
                        },
                    },
                );
            }
            let run_state = if is_error {
                RunState {
                    phase: RunPhase::Error,
                    active_turn_id: None,
                    status_text: None,
                    error: ev["result"].as_str().map(str::to_owned),
                }
            } else {
                RunState::default()
            };
            store.apply_delta(key, SessionDelta::RunStateChanged { run_state });
        }
        _ => {}
    }
}

fn project_stream_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    let inner = &ev["event"];
    let msg_id = ev["uuid"]
        .as_str()
        .filter(|s| !s.is_empty())
        .unwrap_or("claude-live")
        .to_owned();
    match inner["type"].as_str() {
        Some("content_block_delta") => match inner["delta"]["type"].as_str() {
            Some("text_delta") => {
                if let Some(delta) = inner["delta"]["text"].as_str() {
                    store.apply_delta(
                        key,
                        SessionDelta::MessageAppend {
                            message_id: msg_id,
                            role: "assistant".to_owned(),
                            turn_id: None,
                            delta: delta.to_owned(),
                        },
                    );
                }
            }
            Some("thinking_delta") => {
                if let Some(delta) = inner["delta"]["thinking"].as_str() {
                    store.apply_delta(
                        key,
                        SessionDelta::ThoughtAppend {
                            message_id: msg_id,
                            turn_id: None,
                            delta: delta.to_owned(),
                        },
                    );
                }
            }
            _ => {}
        },
        Some("content_block_start") => {
            let block = &inner["content_block"];
            if block["type"].as_str() == Some("tool_use") {
                if let Some(tool) = parse_claude_tool_use(block) {
                    store.apply_delta(
                        key,
                        SessionDelta::ToolRecordUpsert {
                            message_id: msg_id,
                            turn_id: None,
                            tool,
                        },
                    );
                }
            }
        }
        _ => {}
    }
}

fn project_assistant_message(store: &SessionStore, key: &SessionKey, ev: &Value) {
    let msg = &ev["message"];
    let id = msg["id"]
        .as_str()
        .or_else(|| ev["uuid"].as_str())
        .unwrap_or("claude-assistant")
        .to_owned();
    let mut texts = Vec::new();
    let mut thoughts = Vec::new();
    let mut tools = Vec::new();
    if let Some(blocks) = msg["content"].as_array() {
        for block in blocks {
            match block["type"].as_str() {
                Some("text") => {
                    if let Some(t) = block["text"].as_str() {
                        texts.push(t);
                    }
                }
                Some("thinking") => {
                    if let Some(t) = block["thinking"].as_str() {
                        thoughts.push(t);
                    }
                }
                Some("tool_use") => {
                    if let Some(tool) = parse_claude_tool_use(block) {
                        tools.push(tool);
                    }
                }
                _ => {}
            }
        }
    }
    store.apply_delta(
        key,
        SessionDelta::MessageUpsert {
            message: SessionMessage {
                id,
                role: "assistant".to_owned(),
                text: texts.join("\n"),
                thought: (!thoughts.is_empty()).then(|| thoughts.join("\n")),
                tool_calls: tools,
                turn_id: None,
                streaming: false,
                meta: Value::Null,
                updated_at_ms: now_ms(),
            },
        },
    );
}

fn project_user_tool_results(store: &SessionStore, key: &SessionKey, ev: &Value) {
    let Some(blocks) = ev["message"]["content"].as_array() else {
        return;
    };
    let Some(snapshot) = store.snapshot(key) else {
        return;
    };
    for block in blocks {
        if block["type"].as_str() != Some("tool_result") {
            continue;
        }
        let Some(tool_id) = block["tool_use_id"].as_str().filter(|s| !s.is_empty()) else {
            continue;
        };
        let is_error = block["is_error"].as_bool().unwrap_or(false);
        let output = extract_tool_result_text(&block["content"]);
        // Locate the assistant message owning this tool_use_id and update its status/output.
        if let Some((msg_id, existing_tool)) = snapshot.messages.iter().rev().find_map(|m| {
            m.tool_calls
                .iter()
                .find(|t| t.id == tool_id)
                .map(|t| (m.id.clone(), t.clone()))
        }) {
            let mut updated = existing_tool;
            updated.status = if is_error {
                "FAILED".to_owned()
            } else {
                "SUCCESS".to_owned()
            };
            updated.output = output;
            store.apply_delta(
                key,
                SessionDelta::ToolRecordUpsert {
                    message_id: msg_id,
                    turn_id: None,
                    tool: updated,
                },
            );
        }
    }
}

fn parse_claude_tool_use(block: &Value) -> Option<ToolRecord> {
    let id = block["id"].as_str().filter(|s| !s.is_empty())?.to_owned();
    let name = block["name"].as_str().unwrap_or("tool").to_owned();
    let kind = match name.as_str() {
        "Bash" => "bash",
        "Edit" | "Write" | "MultiEdit" => "edit_file",
        "Read" => "view_file",
        "WebSearch" | "WebFetch" => "search_web",
        _ => "mcp",
    }
    .to_owned();
    let command = block["input"]["command"]
        .as_str()
        .or_else(|| block["input"]["file_path"].as_str())
        .or_else(|| block["input"]["pattern"].as_str())
        .map(str::to_owned);
    Some(ToolRecord {
        id,
        kind,
        name,
        status: "RUNNING".to_owned(),
        command,
        output: String::new(),
        exit_code: None,
        meta: block["input"].clone(),
    })
}

fn extract_tool_result_text(content: &Value) -> String {
    if let Some(s) = content.as_str() {
        return s.to_owned();
    }
    if let Some(arr) = content.as_array() {
        return arr
            .iter()
            .filter_map(|b| b["text"].as_str())
            .collect::<Vec<_>>()
            .join("\n");
    }
    String::new()
}
