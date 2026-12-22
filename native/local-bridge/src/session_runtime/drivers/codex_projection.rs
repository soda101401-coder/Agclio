//! Complete native Codex event & history projector into `SessionStore`.
//! Covers all Codex app-server item types (messages, reasoning, commandExecution,
//! fileChange, mcpToolCall, webSearch, dynamicToolCall, plan, review, compaction)
//! and turn-level native events (hooks, autoApprovalReview, goals, queue, diff, usage).

use crate::session_runtime::{
    store::SessionStore,
    types::{
        now_ms, ApprovalItem, ContextWindowState, ProviderId, RunPhase, RunState, SessionDelta,
        SessionKey, SessionMessage, SessionSnapshot, ToolRecord, UsageSummary,
    },
};
use serde_json::{json, Value};

pub(crate) fn build_codex_snapshot(
    key: &SessionKey,
    result: &Value,
    pending: &[Value],
) -> SessionSnapshot {
    let mut snapshot = SessionSnapshot::empty(key.clone());
    let turns = result["thread"]["turns"]
        .as_array()
        .or_else(|| result["turns"].as_array());
    if let Some(turns) = turns {
        for turn in turns {
            let turn_id = turn["id"].as_str().map(str::to_owned);
            if turn["status"].as_str() == Some("inProgress") {
                snapshot.run_state = RunState {
                    phase: RunPhase::Running,
                    active_turn_id: turn_id.clone(),
                    status_text: None,
                    error: None,
                };
            }
            if let Some(items) = turn["items"].as_array() {
                let mut turn_msg: Option<SessionMessage> = None;
                for item in items {
                    if let Some(msg) = parse_codex_text_item(item, turn_id.as_deref()) {
                        if let Some(prev) = turn_msg.take() {
                            snapshot.messages.push(prev);
                        }
                        snapshot.messages.push(msg);
                    } else if let Some(tool) = parse_codex_tool_item(item) {
                        let target = turn_msg.get_or_insert_with(|| {
                            empty_turn_message(turn_id.as_deref().unwrap_or("codex-turn"))
                        });
                        target.tool_calls.push(tool);
                    } else if item["type"].as_str() == Some("reasoning") {
                        let thought = extract_reasoning_text(item);
                        if !thought.is_empty() {
                            let target = turn_msg.get_or_insert_with(|| {
                                empty_turn_message(turn_id.as_deref().unwrap_or("codex-turn"))
                            });
                            target.thought.get_or_insert_with(String::new).push_str(&thought);
                        }
                    }
                }
                if let Some(prev) = turn_msg.take() {
                    snapshot.messages.push(prev);
                }
            }
        }
    }
    for req in pending {
        let req_thread = req["payload"]["params"]["threadId"].as_str();
        if req_thread == Some(key.conversation_id.as_str()) {
            if let Some(item) = parse_pending_approval(req) {
                snapshot.pending_approvals.push(item);
            }
        }
    }
    if !snapshot.pending_approvals.is_empty() {
        snapshot.run_state.phase = RunPhase::WaitingApproval;
    }
    snapshot
}

fn empty_turn_message(turn_id: &str) -> SessionMessage {
    SessionMessage {
        id: format!("turn:{turn_id}"),
        role: "assistant".to_owned(),
        text: String::new(),
        thought: None,
        tool_calls: Vec::new(),
        turn_id: Some(turn_id.to_owned()),
        streaming: false,
        meta: Value::Null,
        updated_at_ms: now_ms(),
    }
}

fn turn_message_id(params: &Value) -> String {
    params["turnId"]
        .as_str()
        .filter(|s| !s.is_empty())
        .map(|t| format!("turn:{t}"))
        .unwrap_or_else(|| "turn:live".to_owned())
}

fn extract_reasoning_text(item: &Value) -> String {
    if let Some(summary) = item["summary"].as_array() {
        let joined = summary
            .iter()
            .filter_map(|s| s.as_str().or_else(|| s["text"].as_str()))
            .collect::<Vec<_>>()
            .join("\n");
        if !joined.is_empty() {
            return joined;
        }
    }
    item["text"].as_str().unwrap_or("").to_owned()
}

pub(crate) fn parse_codex_text_item(item: &Value, turn_id: Option<&str>) -> Option<SessionMessage> {
    let item_type = item["type"].as_str()?;
    let id = item["id"].as_str().filter(|s| !s.is_empty())?.to_owned();
    let (role, text, meta) = match item_type {
        "userMessage" => {
            let text = item["content"]
                .as_array()
                .map(|parts| {
                    parts
                        .iter()
                        .filter_map(|p| p["text"].as_str())
                        .collect::<Vec<_>>()
                        .join("\n")
                })
                .unwrap_or_default();
            ("user", text, Value::Null)
        }
        "agentMessage" => (
            "assistant",
            item["text"].as_str().unwrap_or("").to_owned(),
            Value::Null,
        ),
        "plan" => (
            "assistant",
            item["text"].as_str().unwrap_or("").to_owned(),
            json!({ "itemType": "plan" }),
        ),
        "contextCompaction" => (
            "summary",
            item["summary"]
                .as_str()
                .or_else(|| item["text"].as_str())
                .unwrap_or("Context compacted")
                .to_owned(),
            json!({ "itemType": "contextCompaction" }),
        ),
        "enteredReviewMode" | "exitedReviewMode" => (
            "system",
            item["review"]
                .as_str()
                .or_else(|| item["text"].as_str())
                .unwrap_or(item_type)
                .to_owned(),
            json!({ "itemType": item_type }),
        ),
        _ => return None,
    };
    Some(SessionMessage {
        id,
        role: role.to_owned(),
        text,
        thought: None,
        tool_calls: Vec::new(),
        turn_id: turn_id.map(str::to_owned),
        streaming: false,
        meta,
        updated_at_ms: now_ms(),
    })
}

pub(crate) fn parse_codex_tool_item(item: &Value) -> Option<ToolRecord> {
    let item_type = item["type"].as_str()?;
    let id = item["id"].as_str().filter(|s| !s.is_empty())?.to_owned();
    let status = normalize_status(item["status"].as_str());
    match item_type {
        "commandExecution" => Some(ToolRecord {
            id,
            kind: "bash".to_owned(),
            name: "commandExecution".to_owned(),
            status,
            command: item["command"].as_str().map(str::to_owned),
            output: item["aggregatedOutput"].as_str().unwrap_or("").to_owned(),
            exit_code: item["exitCode"].as_i64().map(|v| v as i32),
            meta: json!({ "cwd": item["cwd"] }),
        }),
        "fileChange" => {
            let paths: Vec<String> = item["changes"]
                .as_array()
                .map(|arr| {
                    arr.iter()
                        .filter_map(|c| c["path"].as_str().map(str::to_owned))
                        .collect()
                })
                .unwrap_or_default();
            Some(ToolRecord {
                id,
                kind: "edit_file".to_owned(),
                name: "fileChange".to_owned(),
                status,
                command: paths.first().cloned(),
                output: item["diff"].as_str().unwrap_or("").to_owned(),
                exit_code: None,
                meta: json!({ "paths": paths, "changes": item["changes"] }),
            })
        }
        "mcpToolCall" | "dynamicToolCall" | "collabToolCall" => {
            let server = item["server"].as_str().unwrap_or("");
            let tool = item["tool"].as_str().unwrap_or(item_type);
            let name = if server.is_empty() {
                tool.to_owned()
            } else {
                format!("{server}/{tool}")
            };
            Some(ToolRecord {
                id,
                kind: "mcp".to_owned(),
                name,
                status,
                command: item["arguments"].as_str().map(str::to_owned),
                output: item["result"]
                    .as_str()
                    .map(str::to_owned)
                    .or_else(|| (!item["result"].is_null()).then(|| item["result"].to_string()))
                    .unwrap_or_default(),
                exit_code: None,
                meta: json!({ "itemType": item_type, "arguments": item["arguments"] }),
            })
        }
        "webSearch" => Some(ToolRecord {
            id,
            kind: "search_web".to_owned(),
            name: "webSearch".to_owned(),
            status,
            command: item["query"].as_str().map(str::to_owned),
            output: String::new(),
            exit_code: None,
            meta: item.clone(),
        }),
        "imageView" => Some(ToolRecord {
            id,
            kind: "view_file".to_owned(),
            name: "imageView".to_owned(),
            status,
            command: item["path"].as_str().map(str::to_owned),
            output: String::new(),
            exit_code: None,
            meta: Value::Null,
        }),
        _ => None,
    }
}

fn normalize_status(raw: Option<&str>) -> String {
    match raw {
        Some("completed" | "success" | "succeeded") => "SUCCESS".to_owned(),
        Some("failed" | "error") => "FAILED".to_owned(),
        Some("declined" | "interrupted" | "cancelled") => "TERMINATED".to_owned(),
        _ => "RUNNING".to_owned(),
    }
}

pub(crate) fn parse_pending_approval(frame: &Value) -> Option<ApprovalItem> {
    let request_id = frame["requestKey"].as_str()?.to_owned();
    let method = frame["payload"]["method"].as_str().unwrap_or("approval");
    Some(ApprovalItem {
        request_id,
        kind: method.to_owned(),
        title: method.to_owned(),
        payload: frame["payload"]["params"].clone(),
    })
}

/// Projects a raw `bridge_line` frame from `codex_stdio` directly into `SessionStore`.
pub(crate) fn project_codex_bridge_frame(store: &SessionStore, profile: &str, frame: &Value) {
    if frame["type"].as_str() != Some("bridge_line") {
        return;
    }
    let payload = &frame["payload"];
    let Some(method) = payload["method"].as_str() else {
        return;
    };
    let params = &payload["params"];
    let Some(thread_id) = params["threadId"]
        .as_str()
        .or_else(|| params["thread"]["id"].as_str())
        .filter(|s| !s.is_empty())
    else {
        return;
    };
    let Ok(key) = SessionKey::validated(profile, ProviderId::Codex, thread_id) else {
        return;
    };

    if let Some(approval) = parse_pending_approval(frame) {
        store.apply_delta(&key, SessionDelta::ApprovalAdded { approval });
        return;
    }

    match method {
        "turn/started" => {
            let turn_id = params["turn"]["id"]
                .as_str()
                .or_else(|| params["turnId"].as_str())
                .map(str::to_owned);
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Running,
                        active_turn_id: turn_id,
                        status_text: None,
                        error: None,
                    },
                },
            );
        }
        "turn/completed" => {
            let status = params["turn"]["status"]
                .as_str()
                .or_else(|| params["status"].as_str())
                .unwrap_or("completed");
            let run_state = if status == "failed" {
                RunState {
                    phase: RunPhase::Error,
                    active_turn_id: None,
                    status_text: None,
                    error: params["turn"]["error"]["message"]
                        .as_str()
                        .or_else(|| params["error"]["message"].as_str())
                        .map(str::to_owned),
                }
            } else {
                RunState::default()
            };
            store.apply_delta(&key, SessionDelta::RunStateChanged { run_state });
        }
        "item/agentMessage/delta" | "item/plan/delta" => {
            let Some(delta) = params["delta"].as_str() else {
                return;
            };
            let message_id = params["itemId"]
                .as_str()
                .filter(|s| !s.is_empty())
                .unwrap_or("assistant-live")
                .to_owned();
            let turn_id = params["turnId"].as_str().map(str::to_owned);
            store.apply_delta(
                &key,
                SessionDelta::MessageAppend {
                    message_id,
                    role: "assistant".to_owned(),
                    turn_id,
                    delta: delta.to_owned(),
                },
            );
        }
        "item/reasoning/summaryTextDelta" | "item/reasoning/textDelta" => {
            let Some(delta) = params["delta"].as_str() else {
                return;
            };
            store.apply_delta(
                &key,
                SessionDelta::ThoughtAppend {
                    message_id: turn_message_id(params),
                    turn_id: params["turnId"].as_str().map(str::to_owned),
                    delta: delta.to_owned(),
                },
            );
        }
        "item/started" => {
            let item = &params["item"];
            if let Some(tool) = parse_codex_tool_item(item) {
                store.apply_delta(
                    &key,
                    SessionDelta::ToolRecordUpsert {
                        message_id: turn_message_id(params),
                        turn_id: params["turnId"].as_str().map(str::to_owned),
                        tool,
                    },
                );
            }
        }
        "item/commandExecution/outputDelta" | "item/fileChange/outputDelta" => {
            let Some(tool_id) = params["itemId"].as_str().filter(|s| !s.is_empty()) else {
                return;
            };
            let Some(delta) = params["delta"].as_str() else {
                return;
            };
            store.apply_delta(
                &key,
                SessionDelta::ToolOutputAppend {
                    message_id: turn_message_id(params),
                    tool_id: tool_id.to_owned(),
                    delta: delta.to_owned(),
                },
            );
        }
        "item/completed" => {
            let item = &params["item"];
            let turn_id = params["turnId"].as_str();
            if let Some(msg) = parse_codex_text_item(item, turn_id) {
                store.apply_delta(&key, SessionDelta::MessageUpsert { message: msg });
            } else if let Some(tool) = parse_codex_tool_item(item) {
                store.apply_delta(
                    &key,
                    SessionDelta::ToolRecordUpsert {
                        message_id: turn_message_id(params),
                        turn_id: turn_id.map(str::to_owned),
                        tool,
                    },
                );
            } else if let Some(id) = item["id"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    &key,
                    SessionDelta::MessageFinish {
                        message_id: id.to_owned(),
                        final_text: item["text"].as_str().map(str::to_owned),
                    },
                );
            }
        }
        "hook/started" | "hook/completed" => {
            let hook_id = params["hookId"]
                .as_str()
                .or_else(|| params["id"].as_str())
                .unwrap_or("codex-hook")
                .to_owned();
            let status = if method == "hook/started" {
                "RUNNING".to_owned()
            } else {
                normalize_status(params["status"].as_str().or(Some("completed")))
            };
            store.apply_delta(
                &key,
                SessionDelta::ToolRecordUpsert {
                    message_id: turn_message_id(params),
                    turn_id: params["turnId"].as_str().map(str::to_owned),
                    tool: ToolRecord {
                        id: format!("hook:{hook_id}"),
                        kind: "hook".to_owned(),
                        name: params["hookName"]
                            .as_str()
                            .or_else(|| params["event"].as_str())
                            .unwrap_or("Hook")
                            .to_owned(),
                        status,
                        command: params["command"].as_str().map(str::to_owned),
                        output: params["output"]
                            .as_str()
                            .or_else(|| params["message"].as_str())
                            .unwrap_or("")
                            .to_owned(),
                        exit_code: params["exitCode"].as_i64().map(|v| v as i32),
                        meta: params.clone(),
                    },
                },
            );
        }
        "serverRequest/resolved" => {
            if let Some(request_id) = params["requestKey"]
                .as_str()
                .or_else(|| params["requestId"].as_str())
            {
                store.apply_delta(
                    &key,
                    SessionDelta::ApprovalResolved {
                        request_id: request_id.to_owned(),
                    },
                );
            }
        }
        "thread/goal/updated" | "thread/goal/cleared" => {
            let patch = if method == "thread/goal/cleared" {
                json!({ "goal": Value::Null })
            } else {
                json!({ "goal": params })
            };
            store.apply_delta(&key, SessionDelta::NativeExtPatched { patch });
        }
        "turn/diff/updated" | "turn/plan/updated" | "thread/queue/changed" | "thread/settings/updated" => {
            store.apply_delta(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ method: params }),
                },
            );
        }
        "thread/tokenUsage/updated" => {
            let info = &params["tokenUsage"];
            let input_tokens = info["last"]["inputTokens"]
                .as_u64()
                .or_else(|| info["total"]["inputTokens"].as_u64())
                .unwrap_or(0);
            let output_tokens = info["last"]["outputTokens"]
                .as_u64()
                .or_else(|| info["total"]["outputTokens"].as_u64())
                .unwrap_or(0);
            let cached_input_tokens = info["last"]["cachedInputTokens"]
                .as_u64()
                .or_else(|| info["total"]["cachedInputTokens"].as_u64())
                .unwrap_or(0);
            let total_tokens = info["total"]["totalTokens"]
                .as_u64()
                .unwrap_or(input_tokens + output_tokens);
            store.apply_delta(
                &key,
                SessionDelta::UsageUpdated {
                    usage: UsageSummary {
                        input_tokens,
                        output_tokens,
                        cached_input_tokens,
                        total_tokens,
                    },
                },
            );
            if let Some(max_tokens) = info["modelContextWindow"].as_u64().filter(|&v| v > 0) {
                let used = info["last"]["totalTokens"].as_u64().unwrap_or(total_tokens);
                store.apply_delta(
                    &key,
                    SessionDelta::ContextUpdated {
                        context_state: ContextWindowState {
                            used_tokens: used,
                            max_tokens,
                            percent: Some(((used as f64 / max_tokens as f64) * 100.0) as f32),
                        },
                    },
                );
            }
        }
        _ => {}
    }
}
