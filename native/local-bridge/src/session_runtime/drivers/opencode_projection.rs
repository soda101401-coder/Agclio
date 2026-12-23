//! Native OpenCode HTTP & `/api/event` SSE projector into `SessionStore`.
//! Supports both OpenCode v2 (`data` envelope, `session.execution.*`, `session.step.*`,
//! `session.text.*`, `session.reasoning.*`, `session.tool.*`, `session.compaction.*`,
//! `session.inbox.*`, `permission.asked`, `form.created`) and v1 (`properties` envelope,
//! `message.part.updated`, `permission.updated`, `question.asked`).

use crate::session_runtime::{
    store::SessionStore,
    types::{
        now_ms, ApprovalItem, ApprovalOption, ContextWindowState, PlanEntry, ProviderId, RunPhase, RunState,
        SessionDelta, SessionKey, SessionMessage, SessionPlan, SessionSnapshot, ToolRecord, UsageSummary,
    },
};
use serde_json::{json, Value};

pub(crate) fn parse_opencode_messages(key: &SessionKey, items: &[Value]) -> SessionSnapshot {
    let mut snap = SessionSnapshot::empty(key.clone());
    let mut total_in = 0u64;
    let mut total_out = 0u64;
    let mut total_cached = 0u64;
    let mut latest_ctx = 0u64;
    let mut latest_todos: Option<Vec<PlanEntry>> = None;

    for item in items {
        if item["info"].is_object() {
            let (msg, usage) = parse_v1_message(item);
            if let Some(entries) = extract_latest_todowrite_from_tools(&msg.tool_calls) {
                latest_todos = Some(entries);
            }
            if let Some((inp, out, cached, ctx)) = usage {
                total_in = total_in.saturating_add(inp);
                total_out = total_out.saturating_add(out);
                total_cached = total_cached.saturating_add(cached);
                if ctx > 0 {
                    latest_ctx = ctx;
                }
            }
            snap.messages.push(msg);
        } else if let Some((msg, usage)) = parse_v2_message(item) {
            if let Some(entries) = extract_latest_todowrite_from_tools(&msg.tool_calls) {
                latest_todos = Some(entries);
            }
            if let Some((inp, out, cached, ctx)) = usage {
                total_in = total_in.saturating_add(inp);
                total_out = total_out.saturating_add(out);
                total_cached = total_cached.saturating_add(cached);
                if ctx > 0 {
                    latest_ctx = ctx;
                }
            }
            snap.messages.push(msg);
        }
    }

    if total_in > 0 || total_out > 0 || total_cached > 0 {
        snap.usage = UsageSummary {
            input_tokens: total_in,
            output_tokens: total_out,
            cached_input_tokens: total_cached,
            total_tokens: total_in.saturating_add(total_out),
        };
    }
    if latest_ctx > 0 {
        snap.context_state.used_tokens = latest_ctx;
    }
    if let Some(entries) = latest_todos.filter(|items| !items.is_empty()) {
        snap.plans.push(SessionPlan {
            plan_id: "opencode-todos".to_owned(),
            kind: "items".to_owned(),
            explanation: None,
            entries,
            markdown: None,
            path: None,
        });
    }
    snap
}

fn parse_v1_message(item: &Value) -> (SessionMessage, Option<(u64, u64, u64, u64)>) {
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
    let mut usage = extract_token_tuple(&info["tokens"]);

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
                Some("step-finish") => {
                    if usage.is_none() {
                        usage = extract_token_tuple(&part["tokens"]);
                    }
                }
                _ => {}
            }
        }
    }

    let msg = SessionMessage {
        id,
        role,
        text: texts.join("\n"),
        thought: (!thoughts.is_empty()).then(|| thoughts.join("\n")),
        tool_calls: tools,
        turn_id: None,
        streaming: false,
        meta: Value::Null,
        updated_at_ms: info["time"]["created"].as_i64().unwrap_or_else(now_ms),
        blocks: Vec::new(),
        content_rev: 0,
    };
    (msg, usage)
}

fn parse_v2_message(item: &Value) -> Option<(SessionMessage, Option<(u64, u64, u64, u64)>)> {
    let id = item["id"].as_str().filter(|s| !s.is_empty())?.to_owned();
    let updated_at_ms = item["time"]["created"].as_i64().unwrap_or_else(now_ms);
    match item["type"].as_str()? {
        "user" => {
            let text = item["text"]
                .as_str()
                .or_else(|| item["payload"]["text"].as_str())
                .unwrap_or("")
                .to_owned();
            Some((
                SessionMessage {
                    id,
                    role: "user".to_owned(),
                    text,
                    thought: None,
                    tool_calls: Vec::new(),
                    turn_id: None,
                    streaming: false,
                    meta: Value::Null,
                    updated_at_ms,
                    blocks: Vec::new(),
                    content_rev: 0,
                },
                None,
            ))
        }
        "assistant" => {
            let mut texts = Vec::new();
            let mut thoughts = Vec::new();
            let mut tools = Vec::new();
            if let Some(content) = item["content"].as_array() {
                for entry in content {
                    match entry["type"].as_str() {
                        Some("text") => {
                            if let Some(t) = entry["text"].as_str() {
                                texts.push(t);
                            }
                        }
                        Some("reasoning") => {
                            if let Some(t) = entry["text"].as_str() {
                                thoughts.push(t);
                            }
                        }
                        Some("tool") => {
                            if let Some(t) = parse_v2_tool_content(entry) {
                                tools.push(t);
                            }
                        }
                        _ => {}
                    }
                }
            }
            let usage = extract_token_tuple(&item["tokens"]);
            Some((
                SessionMessage {
                    id,
                    role: "assistant".to_owned(),
                    text: texts.join("\n"),
                    thought: (!thoughts.is_empty()).then(|| thoughts.join("\n")),
                    tool_calls: tools,
                    turn_id: None,
                    streaming: false,
                    meta: Value::Null,
                    updated_at_ms,
                    blocks: Vec::new(),
                    content_rev: 0,
                },
                usage,
            ))
        }
        "compaction" | "summary" => Some((
            SessionMessage {
                id,
                role: "summary".to_owned(),
                text: item["text"]
                    .as_str()
                    .or_else(|| item["summary"].as_str())
                    .unwrap_or("Context compacted")
                    .to_owned(),
                thought: None,
                tool_calls: Vec::new(),
                turn_id: None,
                streaming: false,
                meta: json!({ "itemType": "compaction" }),
                updated_at_ms,
                blocks: Vec::new(),
                content_rev: 0,
            },
            None,
        )),
        _ => None,
    }
}

/// Projects a native OpenCode `/api/event` (or legacy `/event`) SSE JSON payload into `SessionStore`.
fn event_payload(event: &Value) -> &Value {
    if event["properties"].is_object() { &event["properties"] }
    else if event["data"].is_object() { &event["data"] }
    else { event }
}

pub(super) fn opencode_event_key(profile: &str, ev: &Value) -> Option<SessionKey> {
    let props = event_payload(ev);
    let session_id = props["sessionID"].as_str()
        .or_else(|| props["part"]["sessionID"].as_str())
        .or_else(|| props["info"]["sessionID"].as_str())
        .or_else(|| props["form"]["sessionID"].as_str())
        .or_else(|| props["session"]["id"].as_str())?;
    SessionKey::validated(profile, ProviderId::Opencode, session_id).ok()
}

pub fn project_opencode_sse_event(store: &SessionStore, profile: &str, ev: &Value) {
    let Some(key) = opencode_event_key(profile, ev) else { return; };
    let props = event_payload(ev);

    let Some(ev_type) = ev["type"].as_str() else {
        return;
    };

    match ev_type {
        "message.part.updated" => project_part_updated(store, &key, props),
        "message.updated" => {
            let info = &props["info"];
            emit_usage_and_context(store, &key, &info["tokens"], info);
        }
        "session.execution.started" => {
            let turn_id = ev["id"]
                .as_str()
                .or_else(|| props["turnID"].as_str())
                .or_else(|| props["executionID"].as_str())
                .filter(|s| !s.is_empty())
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
        "session.execution.succeeded" | "session.idle" => {
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState::default(),
                },
            );
        }
        "session.execution.interrupted" => {
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Idle,
                        active_turn_id: None,
                        status_text: Some("Interrupted".to_owned()),
                        error: None,
                    },
                },
            );
        }
        "session.execution.failed" | "session.error" => {
            emit_error_code_patch(store, &key, props);
            let msg = props["error"]["message"]
                .as_str()
                .or_else(|| props["message"].as_str())
                .map(str::to_owned);
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Error,
                        active_turn_id: None,
                        status_text: None,
                        error: msg,
                    },
                },
            );
        }
        "session.status" => {
            let status = if props["status"].is_object() {
                &props["status"]
            } else {
                props
            };
            let status_type = status["type"].as_str().unwrap_or("idle");
            let (phase, status_text, error) = match status_type {
                "busy" | "running" => (RunPhase::Running, None, None),
                "retry" => (
                    RunPhase::Running,
                    status["message"]
                        .as_str()
                        .map(str::to_owned)
                        .or_else(|| Some("Retrying".to_owned())),
                    None,
                ),
                "error" => (
                    RunPhase::Error,
                    None,
                    status["message"].as_str().map(str::to_owned),
                ),
                _ => (RunPhase::Idle, None, None),
            };
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase,
                        active_turn_id: None,
                        status_text,
                        error,
                    },
                },
            );
        }
        "session.retry.scheduled" => {
            let detail = props["error"]["message"]
                .as_str()
                .or_else(|| props["message"].as_str())
                .unwrap_or("Retrying model request");
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Running,
                        active_turn_id: None,
                        status_text: Some(detail.to_owned()),
                        error: None,
                    },
                },
            );
        }
        "session.step.started" | "step.started" => {
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Running,
                        active_turn_id: props["assistantMessageID"].as_str().map(str::to_owned),
                        status_text: None,
                        error: None,
                    },
                },
            );
            if props["model"].is_object() || props["agent"].is_string() {
                store.apply_delta(
                    &key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({
                            "step": {
                                "model": props["model"],
                                "agent": props["agent"],
                            }
                        }),
                    },
                );
            }
        }
        "session.step.ended" | "step.ended" | "step.finish" => {
            if let Some(msg_id) = props["assistantMessageID"]
                .as_str()
                .or_else(|| props["messageID"].as_str())
                .filter(|s| !s.is_empty())
            {
                store.apply_delta(
                    &key,
                    SessionDelta::MessageFinish {
                        message_id: msg_id.to_owned(),
                        final_text: None,
                    },
                );
            }
            emit_usage_and_context(store, &key, &props["tokens"], props);
        }
        "session.step.failed" | "step.failed" => {
            emit_error_code_patch(store, &key, props);
            if let Some(msg_id) = props["assistantMessageID"]
                .as_str()
                .or_else(|| props["messageID"].as_str())
                .filter(|s| !s.is_empty())
            {
                store.apply_delta(
                    &key,
                    SessionDelta::MessageFinish {
                        message_id: msg_id.to_owned(),
                        final_text: None,
                    },
                );
            }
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
        "session.usage" | "usage.updated" => {
            let tokens = if props["tokens"].is_object() {
                &props["tokens"]
            } else {
                props
            };
            emit_usage_and_context(store, &key, tokens, props);
        }
        "session.text.started" | "session.text.delta" | "session.text.ended" | "text.delta"
        | "text.ended" => {
            let msg_id = assistant_message_id(props);
            if ev_type.ends_with(".delta") {
                if let Some(delta) = props["delta"].as_str().filter(|s| !s.is_empty()) {
                    store.apply_delta(
                        &key,
                        SessionDelta::MessageAppend {
                            message_id: msg_id,
                            role: "assistant".to_owned(),
                            turn_id: None,
                            delta: delta.to_owned(),
                        },
                    );
                }
            } else if ev_type.ends_with(".ended") {
                store.apply_delta(
                    &key,
                    SessionDelta::MessageFinish {
                        message_id: msg_id,
                        final_text: props["text"].as_str().map(str::to_owned),
                    },
                );
            }
        }
        "session.reasoning.started"
        | "session.reasoning.delta"
        | "session.reasoning.ended"
        | "reasoning.started"
        | "reasoning.delta"
        | "reasoning.ended" => {
            let msg_id = assistant_message_id(props);
            let chunk = if ev_type.ends_with(".delta") {
                props["delta"].as_str()
            } else if ev_type.ends_with(".ended") {
                // Only emit ended text if not already streamed as deltas.
                let already_has_thought = store
                    .snapshot(&key)
                    .and_then(|s| s.messages.into_iter().find(|m| m.id == msg_id))
                    .and_then(|m| m.thought)
                    .is_some_and(|t| !t.is_empty());
                if already_has_thought {
                    None
                } else {
                    props["text"].as_str()
                }
            } else {
                None
            };
            if let Some(delta) = chunk.filter(|s| !s.is_empty()) {
                store.apply_delta(
                    &key,
                    SessionDelta::ThoughtAppend {
                        message_id: msg_id,
                        turn_id: None,
                        delta: delta.to_owned(),
                    },
                );
            }
        }
        "session.tool.input.started"
        | "session.tool.input.ended"
        | "session.tool.called"
        | "session.tool.progress"
        | "session.tool.success"
        | "session.tool.failed" => project_v2_tool_event(store, &key, ev_type, props),
        "todo.updated" | "session.todo.updated" => {
            project_opencode_todos(store, &key, props.get("todos"));
        }
        "session.compaction.started" | "compaction.started" => {
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Running,
                        active_turn_id: None,
                        status_text: Some("Compacting context".to_owned()),
                        error: None,
                    },
                },
            );
            store.apply_delta(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "compacting": true }),
                },
            );
        }
        "session.compacted"
        | "session.compaction.ended"
        | "compaction.ended"
        | "compaction.completed" => {
            let summary_text = props["summary"]
                .as_str()
                .or_else(|| props["text"].as_str())
                .unwrap_or("Context compacted")
                .to_owned();
            store.apply_delta(
                &key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id: format!("opencode-compact-{}", now_ms()),
                        role: "summary".to_owned(),
                        text: summary_text,
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: None,
                        streaming: false,
                        meta: json!({ "itemType": "compaction", "properties": props }),
                        updated_at_ms: now_ms(),
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
            store.apply_delta(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "compacting": false }),
                },
            );
            if props["tokens"].is_object()
                || props["afterTokens"].is_u64()
                || props["estimatedTotal"].is_u64()
            {
                emit_usage_and_context(store, &key, &props["tokens"], props);
            }
        }
        "session.compaction.failed" | "compaction.failed" => {
            emit_error_code_patch(store, &key, props);
            store.apply_delta(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "compacting": false }),
                },
            );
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
        "session.inbox.enqueued"
        | "session.inbox.delivery.changed"
        | "session.inbox.delivered"
        | "session.inbox.cancelled" => project_inbox_event(store, &key, ev_type, props),
        "session.renamed" => {
            if let Some(title) = props["title"].as_str() {
                store.apply_delta(
                    &key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "title": title }),
                    },
                );
            }
        }
        "session.asset.added" | "session.asset.updated" | "session.asset.removed" => {
            store.apply_delta(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "lastAssetEvent": { "type": ev_type, "data": props } }),
                },
            );
        }
        "session.revert.staged" | "session.revert.cleared" => {
            let staged = ev_type == "session.revert.staged";
            store.apply_delta(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "revertStaged": staged, "assetsStale": true }),
                },
            );
        }
        "experimental.job.updated" => {
            store.apply_delta(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "lastJobUpdate": props }),
                },
            );
        }
        "shell.started" | "shell.ended" => {
            store.apply_delta(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "shellActive": ev_type == "shell.started" }),
                },
            );
        }
        "session.archived" | "session.unarchived" => {
            store.apply_delta(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "archived": ev_type == "session.archived" }),
                },
            );
        }
        "session.moved" => {
            let dir = props["directory"]
                .as_str()
                .or_else(|| props["location"]["directory"].as_str());
            if let Some(dir) = dir {
                store.apply_delta(
                    &key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "directory": dir }),
                    },
                );
            }
        }
        "permission.asked" | "permission.updated" => {
            if let Some(request_id) = props["id"].as_str().filter(|s| !s.is_empty()) {
                let title = props["title"]
                    .as_str()
                    .or_else(|| props["action"].as_str())
                    .unwrap_or("Permission")
                    .to_owned();
                let preview = props["message"]
                    .as_str()
                    .or_else(|| props["pattern"].as_str())
                    .or_else(|| props["resources"][0].as_str())
                    .or_else(|| props["patterns"][0].as_str())
                    .or_else(|| props["metadata"]["command"].as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned);
                let options = vec![
                    ApprovalOption {
                        id: "once".to_owned(),
                        label: "Allow once".to_owned(),
                        kind: Some("allow_once".to_owned()),
                    },
                    ApprovalOption {
                        id: "always".to_owned(),
                        label: "Always allow".to_owned(),
                        kind: Some("allow_always".to_owned()),
                    },
                    ApprovalOption {
                        id: "reject".to_owned(),
                        label: "Reject".to_owned(),
                        kind: Some("reject_once".to_owned()),
                    },
                ];
                store.apply_delta(
                    &key,
                    SessionDelta::ApprovalAdded {
                        approval: ApprovalItem {
                            request_id: request_id.to_owned(),
                            kind: ev_type.to_owned(),
                            title,
                            preview,
                            options,
                            payload: props.clone(),
                        },
                    },
                );
            }
        }
        "question.asked" => {
            if let Some(request_id) = props["id"].as_str().filter(|s| !s.is_empty()) {
                let title = props["title"]
                    .as_str()
                    .or_else(|| props["question"].as_str())
                    .or_else(|| props["questions"][0]["question"].as_str())
                    .unwrap_or("Question")
                    .to_owned();
                let preview = props["question"]
                    .as_str()
                    .or_else(|| props["questions"][0]["question"].as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned);
                store.apply_delta(
                    &key,
                    SessionDelta::ApprovalAdded {
                        approval: ApprovalItem {
                            request_id: request_id.to_owned(),
                            kind: "question.asked".to_owned(),
                            title,
                            preview,
                            options: Vec::new(),
                            payload: props.clone(),
                        },
                    },
                );
            }
        }
        "permission.replied" => {
            if let Some(request_id) = props["requestID"]
                .as_str()
                .or_else(|| props["permissionID"].as_str())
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
        "question.replied" | "question.rejected" => {
            if let Some(request_id) = props["requestID"]
                .as_str()
                .or_else(|| props["questionID"].as_str())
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
        "form.created" => {
            let form = if props["form"].is_object() {
                &props["form"]
            } else {
                props
            };
            if let Some(request_id) = form["id"].as_str().filter(|s| !s.is_empty()) {
                let preview = form["description"]
                    .as_str()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned);
                store.apply_delta(
                    &key,
                    SessionDelta::ApprovalAdded {
                        approval: ApprovalItem {
                            request_id: request_id.to_owned(),
                            kind: "form.created".to_owned(),
                            title: form["title"].as_str().unwrap_or("Form").to_owned(),
                            preview,
                            options: Vec::new(),
                            payload: form.clone(),
                        },
                    },
                );
            }
        }
        "form.replied" | "form.cancelled" => {
            if let Some(request_id) = props["formID"]
                .as_str()
                .or_else(|| props["id"].as_str())
                .or_else(|| props["form"]["id"].as_str())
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

#[path = "opencode_message_parts.rs"]
mod live;
use live::*;


fn emit_error_code_patch(store: &SessionStore, key: &SessionKey, props: &Value) {
    if let Some(code) = props["error"]["code"]
        .as_i64()
        .or_else(|| props["code"].as_i64())
    {
        store.apply_delta(
            key,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "lastErrorCode": code,
                    "quotaExhausted": code == -32003,
                }),
            },
        );
    }
}

#[cfg(test)]
#[path = "opencode_projection_tests.rs"]
mod tests;
