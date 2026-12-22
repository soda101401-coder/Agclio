//! Clean native OpenCode HTTP & `/event` SSE projector into `SessionStore`.
//! Covers text/reasoning/tool/patch/compaction parts, session lifecycle,
//! permissions (updated/replied), and native questions.

use crate::session_runtime::{
    store::SessionStore,
    types::{
        now_ms, ApprovalItem, ProviderId, RunPhase, RunState, SessionDelta, SessionKey,
        SessionMessage, SessionSnapshot, ToolRecord,
    },
};
use serde_json::{json, Value};

pub(crate) fn parse_opencode_messages(key: &SessionKey, items: &[Value]) -> SessionSnapshot {
    let mut snap = SessionSnapshot::empty(key.clone());
    for item in items {
        let info = &item["info"];
        let id = info["id"]
            .as_str()
            .filter(|s| !s.is_empty())
            .unwrap_or("opencode-msg")
            .to_owned();
        let role = info["role"].as_str().unwrap_or("assistant").to_owned();
        let mut texts = Vec::new();
        let mut thoughts = Vec::new();
        let mut tools = Vec::new();
        if let Some(parts) = item["parts"].as_array() {
            for part in parts {
                match part["type"].as_str() {
                    Some("text") => {
                        if let Some(t) = part["text"].as_str() {
                            texts.push(t);
                        }
                    }
                    Some("reasoning") => {
                        if let Some(t) = part["text"].as_str() {
                            thoughts.push(t);
                        }
                    }
                    Some("tool") => {
                        if let Some(t) = parse_opencode_tool_part(part) {
                            tools.push(t);
                        }
                    }
                    Some("patch") => {
                        if let Some(t) = parse_opencode_patch_part(part) {
                            tools.push(t);
                        }
                    }
                    _ => {}
                }
            }
        }
        snap.messages.push(SessionMessage {
            id,
            role,
            text: texts.join("\n"),
            thought: (!thoughts.is_empty()).then(|| thoughts.join("\n")),
            tool_calls: tools,
            turn_id: None,
            streaming: false,
            meta: Value::Null,
            updated_at_ms: info["time"]["created"].as_i64().unwrap_or_else(now_ms),
        });
    }
    snap
}

/// Projects a native OpenCode `/event` SSE JSON payload directly into `SessionStore`.
pub(crate) fn project_opencode_sse_event(store: &SessionStore, profile: &str, ev: &Value) {
    let props = &ev["properties"];
    let session_id = props["sessionID"]
        .as_str()
        .or_else(|| props["part"]["sessionID"].as_str())
        .or_else(|| props["info"]["sessionID"].as_str())
        .filter(|s| !s.is_empty());
    let Some(session_id) = session_id else {
        return;
    };
    let Ok(key) = SessionKey::validated(profile, ProviderId::Opencode, session_id) else {
        return;
    };

    match ev["type"].as_str() {
        Some("message.part.updated") => project_part_updated(store, &key, props),
        Some("session.status") => {
            let status_type = props["status"]["type"].as_str().unwrap_or("idle");
            let phase = match status_type {
                "busy" | "running" => RunPhase::Running,
                "error" => RunPhase::Error,
                _ => RunPhase::Idle,
            };
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase,
                        active_turn_id: None,
                        status_text: None,
                        error: props["status"]["message"].as_str().map(str::to_owned),
                    },
                },
            );
        }
        Some("session.idle") => {
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState::default(),
                },
            );
        }
        Some("session.error") => {
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Error,
                        active_turn_id: None,
                        status_text: None,
                        error: props["error"]["message"]
                            .as_str()
                            .or_else(|| props["message"].as_str())
                            .map(str::to_owned),
                    },
                },
            );
        }
        Some("session.compacted") => {
            store.apply_delta(
                &key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id: format!("opencode-compact-{}", now_ms()),
                        role: "summary".to_owned(),
                        text: "Context compacted".to_owned(),
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: None,
                        streaming: false,
                        meta: json!({ "itemType": "compaction", "properties": props }),
                        updated_at_ms: now_ms(),
                    },
                },
            );
        }
        Some("permission.updated") | Some("question.asked") => {
            if let Some(request_id) = props["id"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    &key,
                    SessionDelta::ApprovalAdded {
                        approval: ApprovalItem {
                            request_id: request_id.to_owned(),
                            kind: ev["type"].as_str().unwrap_or("opencode_permission").to_owned(),
                            title: props["title"]
                                .as_str()
                                .or_else(|| props["question"].as_str())
                                .unwrap_or("Permission")
                                .to_owned(),
                            payload: props.clone(),
                        },
                    },
                );
            }
        }
        Some("permission.replied") => {
            if let Some(request_id) = props["permissionID"]
                .as_str()
                .or_else(|| props["id"].as_str())
                .filter(|s| !s.is_empty())
            {
                store.apply_delta(
                    &key,
                    SessionDelta::ApprovalResolved {
                        request_id: request_id.to_owned(),
                    },
                );
            }
        }
        _ => {}
    }
}

fn project_part_updated(store: &SessionStore, key: &SessionKey, props: &Value) {
    let part = &props["part"];
    let msg_id = part["messageID"]
        .as_str()
        .or_else(|| part["id"].as_str())
        .unwrap_or("opencode-live")
        .to_owned();
    match part["type"].as_str() {
        Some("text") => {
            if let Some(delta) = props["delta"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    key,
                    SessionDelta::MessageAppend {
                        message_id: msg_id,
                        role: "assistant".to_owned(),
                        turn_id: None,
                        delta: delta.to_owned(),
                    },
                );
            } else if let Some(text) = part["text"].as_str() {
                store.apply_delta(
                    key,
                    SessionDelta::MessageUpsert {
                        message: SessionMessage {
                            id: msg_id,
                            role: "assistant".to_owned(),
                            text: text.to_owned(),
                            thought: None,
                            tool_calls: Vec::new(),
                            turn_id: None,
                            streaming: true,
                            meta: Value::Null,
                            updated_at_ms: now_ms(),
                        },
                    },
                );
            }
        }
        Some("reasoning") => {
            let chunk = props["delta"]
                .as_str()
                .or_else(|| part["text"].as_str())
                .filter(|s| !s.is_empty());
            if let Some(delta) = chunk {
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
        Some("tool") => {
            if let Some(tool) = parse_opencode_tool_part(part) {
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
        Some("patch") => {
            if let Some(tool) = parse_opencode_patch_part(part) {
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
        _ => {}
    }
}

fn parse_opencode_tool_part(part: &Value) -> Option<ToolRecord> {
    let id = part["callID"]
        .as_str()
        .or_else(|| part["id"].as_str())
        .filter(|s| !s.is_empty())?
        .to_owned();
    let name = part["tool"].as_str().unwrap_or("tool").to_owned();
    let state = &part["state"];
    let status = match state["status"].as_str() {
        Some("completed") => "SUCCESS",
        Some("error") => "FAILED",
        _ => "RUNNING",
    }
    .to_owned();
    let kind = match name.as_str() {
        "bash" | "shell" => "bash",
        "edit" | "write" | "patch" => "edit_file",
        "read" | "view" => "view_file",
        "websearch" | "webfetch" => "search_web",
        _ => "mcp",
    }
    .to_owned();
    let command = state["input"]["command"]
        .as_str()
        .or_else(|| state["input"]["filePath"].as_str())
        .or_else(|| state["title"].as_str())
        .map(str::to_owned);
    let output = state["output"]
        .as_str()
        .or_else(|| state["error"].as_str())
        .unwrap_or("")
        .to_owned();
    Some(ToolRecord {
        id,
        kind,
        name,
        status,
        command,
        output,
        exit_code: None,
        meta: state["input"].clone(),
    })
}

fn parse_opencode_patch_part(part: &Value) -> Option<ToolRecord> {
    let id = part["id"].as_str().filter(|s| !s.is_empty())?.to_owned();
    let files: Vec<String> = part["files"]
        .as_array()
        .map(|arr| {
            arr.iter()
                .filter_map(|v| v.as_str().map(str::to_owned))
                .collect()
        })
        .unwrap_or_default();
    Some(ToolRecord {
        id,
        kind: "edit_file".to_owned(),
        name: "patch".to_owned(),
        status: "SUCCESS".to_owned(),
        command: files.first().cloned(),
        output: files.join("\n"),
        exit_code: None,
        meta: json!({ "files": files }),
    })
}
