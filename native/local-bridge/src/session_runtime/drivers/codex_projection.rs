//! Complete native Codex event & history projector into `SessionStore`.
//! Covers all Codex app-server item types (messages, reasoning, commandExecution,
//! fileChange, mcpToolCall, webSearch, dynamicToolCall, collabAgentToolCall,
//! subAgentActivity, plan, review, compaction) and turn/thread native events
//! (hooks, autoApprovalReview, mcpToolCall/progress, fileChange/patchUpdated,
//! model/rerouted, thread/compacted, settings -> ConfigUpdated, goals, queue, diff, usage).

use crate::session_runtime::{
    store::SessionStore,
    types::{
        now_ms, ApprovalItem, ApprovalOption, ConfigOption, ContextWindowState, ProviderId, RunPhase, RunState,
        SessionDelta, SessionKey, SessionMessage, SessionSnapshot, ToolRecord, UsageSummary,
    },
};
use serde_json::{json, Value};

#[path = "codex_reply.rs"]
mod reply;
#[path = "codex_realtime_display.rs"]
mod realtime;
pub(crate) use reply::hydrate_rollout_telemetry;
#[path = "codex_image_receipt.rs"]
mod image_receipt;
#[path = "codex_reasoning.rs"]
mod reasoning;
#[path = "codex_async_questions.rs"]
pub(crate) mod async_questions;

#[allow(dead_code)]
pub(crate) fn build_codex_snapshot(
    key: &SessionKey,
    result: &Value,
) -> SessionSnapshot {
    build_codex_snapshot_with_store(None, key, result)
}

pub(crate) fn build_codex_snapshot_with_store(
    store: Option<&SessionStore>,
    key: &SessionKey,
    result: &Value,
) -> SessionSnapshot {
    let mut snapshot = SessionSnapshot::empty(key.clone());
    let existing_times: std::collections::HashMap<_,_> = store.and_then(|store| {
        store.inspect_snapshot(key, |s| s.messages.iter()
            .map(|m| (m.id.clone(), m.updated_at_ms)).collect())
    }).unwrap_or_default();
    let thread_created = crate::session_runtime::native_history::seconds(&result["thread"]["createdAt"]);
    let thread_updated = crate::session_runtime::native_history::seconds(&result["thread"]["updatedAt"]);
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
                let first = snapshot.messages.len();
                let mut turn_msg_index: Option<usize> = None;
                let mut seen_user_in_turn = false;
                for item in items {
                    if item["type"] == "reasoning" {
                        snapshot.messages.extend(reasoning::summary_messages(item, turn_id.as_deref()));
                    } else if let Some(msg) = image_receipt::message(item, turn_id.as_deref(), result["thread"]["cwd"].as_str().or_else(|| result["cwd"].as_str()), false) {
                        snapshot.messages.push(msg);
                    } else if let Some(mut msg) = parse_codex_text_item_with_store(store, Some(key), item, turn_id.as_deref()) {
                        if msg.role == "user" {
                            if seen_user_in_turn {
                                if !msg.meta.is_object() {
                                    msg.meta = json!({});
                                }
                                msg.meta["isSupplement"] = json!(true);
                            }
                            seen_user_in_turn = true;
                        }
                        snapshot.messages.push(msg);
                    } else if let Some(tool) = parse_codex_tool_item(item) {
                        // Match the live ToolRecordUpsert owner (turn:<id>).
                        // Interleaved prose must not create another message with
                        // that same identity when the native history is reloaded.
                        let index = *turn_msg_index.get_or_insert_with(|| {
                            let index = snapshot.messages.len();
                            snapshot.messages.push(empty_turn_message(turn_id.as_deref().unwrap_or("codex-turn")));
                            index
                        });
                        upsert_tool_dedup(&mut snapshot.messages[index].tool_calls, tool);
                    }
                }
                let started=crate::session_runtime::native_history::seconds(&turn["startedAt"]);
                let completed=crate::session_runtime::native_history::seconds(&turn["completedAt"]);
                for message in &mut snapshot.messages[first..] {
                    let known=existing_times.get(message.id.as_str()).copied().filter(|ms| *ms>0 &&
                        started.is_none_or(|start|*ms>=start) && completed.is_none_or(|end|*ms<=end));
                    // Native per-item timestamps are not in app-server v2. Use
                    // real turn boundaries, with a previously observed in-turn
                    // receipt where available, not the history read clock.
                    message.updated_at_ms=known.or_else(||if message.role=="user"{started.or(completed)}else{completed.or(started)})
                        .or(thread_created).or(thread_updated).unwrap_or(0);
                }
                reply::settle_history(&mut snapshot.messages[first..], turn);
            }
        }
    }
    let cfg = if result["thread"].is_object() {
        let mut merged = extract_config_options(&result["thread"]);
        for option in extract_config_options(result) {
            if let Some(existing) = merged.iter_mut().find(|o| o.id == option.id) {
                if existing.value.is_null() && !option.value.is_null() {
                    existing.value = option.value;
                }
            } else {
                merged.push(option);
            }
        }
        merged
    } else {
        extract_config_options(result)
    };
    snapshot.config_options = cfg;
    // The complete native turn tree has already been projected into messages.
    // Copy only thread metadata, not the history that we immediately discard.
    let thread: serde_json::Map<String, Value> = result["thread"].as_object().into_iter()
        .flat_map(|fields| fields.iter()).filter(|(k,_)| k.as_str() != "turns")
        .map(|(k,v)| (k.clone(),v.clone())).collect();
    snapshot.native_ext=json!({"thread":thread,"cwd":result["thread"]["cwd"],"nativeStartSettings":super::codex::native_start_settings(result),"createdAtMs":thread_created,"updatedAtMs":thread_updated});
    async_questions::restore(store, &mut snapshot, turns.and_then(|turns| turns.last()));
    snapshot
}

pub(crate) async fn publish_codex_resume(
    store: &SessionStore,
    requests: &crate::codex_stdio::requests::NativeRequests,
    mut snapshot: SessionSnapshot,
    expected: Option<u64>,
) -> Option<SessionSnapshot> {
    let thread = snapshot.key.conversation_id.clone();
    requests.with_open(&thread, |running, open| {
        if !running {
            return None;
        }
        restore_open_codex_requests(&mut snapshot, open);
        store.replace_snapshot_at_revision(snapshot, expected)
    }).await.flatten()
}

fn restore_open_codex_requests(snapshot: &mut SessionSnapshot, open: Vec<&Value>) {
    snapshot.pending_approvals = open.into_iter().filter_map(|req| {
        Some(codex_approval(req["key"].as_str()?, req["method"].as_str()?, &req["params"]))
    }).collect();
    if snapshot.pending_approvals.iter().any(|a| crate::session_runtime::store::approval_blocks_run(ProviderId::Codex, a)) {
        snapshot.run_state.phase = RunPhase::WaitingApproval;
    }
}

fn upsert_tool_dedup(tools: &mut Vec<ToolRecord>, incoming: ToolRecord) {
    if let Some(existing) = tools.iter_mut().find(|t| t.id == incoming.id) {
        let prev_output = std::mem::take(&mut existing.output);
        let prev_cmd = existing.command.clone();
        *existing = incoming;
        if existing.output.is_empty() && !prev_output.is_empty() {
            existing.output = prev_output;
        }
        if existing.command.is_none() {
            existing.command = prev_cmd;
        }
    } else {
        tools.push(incoming);
    }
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
        blocks: Vec::new(),
        content_rev: 0,
    }
}

fn turn_message_id(params: &Value) -> String {
    params["turnId"]
        .as_str()
        .filter(|s| !s.is_empty())
        .map(|t| format!("turn:{t}"))
        .unwrap_or_else(|| "turn:live".to_owned())
}

pub(crate) fn extract_subagent_child_id(item: &Value) -> Option<String> {
    let sender = item["senderThreadId"].as_str();
    let candidate = match item["type"].as_str()? {
        "subAgentActivity" => item["agentThreadId"]
            .as_str()
            .or_else(|| item["childThreadId"].as_str())
            .or_else(|| item["subAgentThreadId"].as_str())
            .or_else(|| item["threadId"].as_str()),
        "collabAgentToolCall" | "collabToolCall" => item["receiverThreadIds"]
            .as_array()
            .and_then(|arr| arr.iter().find_map(|v| v.as_str().filter(|s| !s.is_empty())))
            .or_else(|| {
                item["receiverAgents"].as_array().and_then(|arr| {
                    arr.iter()
                        .find_map(|a| a["threadId"].as_str().filter(|s| !s.is_empty()))
                })
            })
            .or_else(|| item["childThreadId"].as_str())
            .or_else(|| item["subAgentThreadId"].as_str()),
        _ => None,
    }?;
    (!candidate.is_empty() && Some(candidate) != sender).then(|| candidate.to_owned())
}

fn extract_codex_user_attachments(
    store: Option<&SessionStore>,
    key: Option<&SessionKey>,
    parts: &[Value],
) -> Vec<Value> {
    let mut out = Vec::new();
    for (idx, part) in parts.iter().enumerate() {
        match part["type"].as_str() {
            Some("image") => {
                let Some(url) = part["url"].as_str().map(str::trim).filter(|u| !u.is_empty()) else { continue };
                let mut desc = json!({ "id": format!("img:{idx}"), "type": "image", "name": "Image" });
                if let Some(rest) = url.strip_prefix("data:") {
                    if let Some((header, data)) = rest.split_once(',') {
                        let mime = header.split(';').next().filter(|m| !m.is_empty()).unwrap_or("image/png");
                        desc["mimeType"] = json!(mime);
                        if header.contains(";base64") {
                            if let (Some(s), Some(k)) = (store, key) {
                                if let Some((rid, size)) = crate::services::attachment_resources::capture_preview(s, k, data) {
                                    desc["resourceId"] = json!(rid);
                                    desc["size"] = json!(size);
                                }
                            }
                        }
                    }
                }
                out.push(desc);
            }
            Some("localImage") => {
                let Some(path) = part["path"].as_str().map(str::trim).filter(|p| !p.is_empty()) else { continue };
                let name = path.rsplit('/').next().filter(|s| !s.is_empty()).unwrap_or("Image");
                let mut desc = json!({ "id": format!("local_img:{idx}"), "type": "image", "name": name, "path": path });
                if let (Some(s), Some(k)) = (store, key) {
                    if let Some((rid, size)) = crate::services::attachment_resources::capture_preview_file(s, k, std::path::Path::new(path)) {
                        desc["resourceId"] = json!(rid);
                        desc["size"] = json!(size);
                    }
                }
                out.push(desc);
            }
            Some("localAudio") => {
                let Some(path) = part["path"].as_str().map(str::trim).filter(|p| !p.is_empty()) else { continue };
                let name = path.rsplit('/').next().filter(|s| !s.is_empty()).unwrap_or("Audio");
                let mut desc = json!({ "id": format!("local_aud:{idx}"), "type": "audio", "name": name, "path": path });
                if let (Some(s), Some(k)) = (store, key) {
                    if let Some((rid, size)) = crate::services::attachment_resources::capture_preview_file(s, k, std::path::Path::new(path)) {
                        desc["resourceId"] = json!(rid);
                        desc["size"] = json!(size);
                    }
                }
                out.push(desc);
            }
            _ => {}
        }
    }
    out.truncate(32);
    out
}

pub(crate) fn parse_codex_text_item_with_store(
    store: Option<&SessionStore>,
    key: Option<&SessionKey>,
    item: &Value,
    turn_id: Option<&str>,
) -> Option<SessionMessage> {
    let item_type = item["type"].as_str()?;
    let id = item["id"].as_str().filter(|s| !s.is_empty())?.to_owned();
    let (role, text, meta) = match item_type {
        "userMessage" => {
            let parts = item["content"].as_array().map(Vec::as_slice).unwrap_or(&[]);
            let text = parts
                .iter()
                .filter_map(|p| p["text"].as_str())
                .collect::<Vec<_>>()
                .join("\n");
            let attachments = extract_codex_user_attachments(store, key, parts);
            let client_id = item["clientId"].as_str().filter(|id| !id.is_empty());
            let native_answers = async_questions::native_reply(parts);
            let meta = if client_id.is_none() && attachments.is_empty() && native_answers.is_none() {
                Value::Null
            } else {
                let mut obj = serde_json::Map::new();
                if let Some(cid) = client_id {
                    obj.insert("clientMessageId".to_owned(), json!(cid));
                }
                if !attachments.is_empty() {
                    obj.insert("attachments".to_owned(), Value::Array(attachments));
                }
                if let Some(answers) = native_answers { obj.insert("codexAsyncQuestionAnswers".to_owned(), answers); }
                Value::Object(obj)
            };
            ("user", text, meta)
        }
        "agentMessage" | "plan" => (
            "assistant",
            item["text"].as_str().unwrap_or("").to_owned(),
            reply::text_meta(item),
        ),
        "contextCompaction" => (
            "summary",
            item["summary"]
                .as_str()
                .or_else(|| item["text"].as_str())
                .unwrap_or("Context compacted")
                .to_owned(),
            json!({ "itemType": "contextCompaction", "labelKey": "session.context_compacted" }),
        ),
        "enteredReviewMode" | "exitedReviewMode" => (
            "system",
            item["review"]
                .as_str()
                .or_else(|| item["text"].as_str())
                .unwrap_or(item_type)
                .to_owned(),
            json!({
                "itemType": item_type,
                "labelKey": if item_type == "enteredReviewMode" { "session.review_entered" } else { "session.review_exited" }
            }),
        ),
        _ => return None,
    };
    let mut projected=SessionMessage {
        id,
        role: role.to_owned(),
        text,
        thought: None,
        tool_calls: Vec::new(),
        turn_id: turn_id.map(str::to_owned),
        streaming: false,
        meta,
        updated_at_ms: now_ms(),
        blocks: Vec::new(),
        content_rev: 0,
    };
    if role=="user" && projected.text.trim_start().starts_with("<realtime_delegation>") {
        if let Some(previous)=store.zip(key).and_then(|(store,key)|store.inspect_snapshot(key,|s|
            s.messages.iter().find(|old|old.id==projected.id).cloned()).flatten()){
            realtime::preserve(&previous,&mut projected);
        }
    }
    Some(projected)
}

pub(crate) fn parse_codex_tool_item(item: &Value) -> Option<ToolRecord> {
    let item_type = item["type"].as_str()?;
    let raw_id = item["id"].as_str().filter(|s| !s.is_empty());
    let status = normalize_status(item["status"].as_str());
    match item_type {
        "commandExecution" => Some(ToolRecord {
            id: raw_id?.to_owned(),
            kind: "bash".to_owned(),
            name: "commandExecution".to_owned(),
            status,
            command: item["command"].as_str().map(str::to_owned),
            output: item["aggregatedOutput"].as_str().unwrap_or("").to_owned(),
            exit_code: item["exitCode"].as_i64().map(|v| v as i32),
            meta: json!({ "cwd": item["cwd"] }),
        }),
        "fileChange" => {
            let paths = extract_file_change_paths(&item["changes"]);
            Some(ToolRecord {
                id: raw_id?.to_owned(),
                kind: "edit_file".to_owned(),
                name: "fileChange".to_owned(),
                status,
                command: paths.first().cloned(),
                output: item["diff"].as_str().unwrap_or("").to_owned(),
                exit_code: None,
                meta: json!({ "paths": paths, "changes": item["changes"] }),
            })
        }
        "subAgentActivity" | "collabAgentToolCall" | "collabToolCall" => {
            if let Some(child_id) = extract_subagent_child_id(item) {
                let sub_status = if item_type == "subAgentActivity" {
                    match item["kind"].as_str() {
                        Some("completed") => "SUCCESS".to_owned(),
                        Some("interrupted" | "cancelled") => "TERMINATED".to_owned(),
                        Some("failed" | "error") => "FAILED".to_owned(),
                        _ => "RUNNING".to_owned(),
                    }
                } else {
                    item["agentsStates"]
                        .get(&child_id)
                        .and_then(|st| st["status"].as_str())
                        .map(|s| match s {
                            "errored" => "FAILED".to_owned(),
                            "shutdown" => "TERMINATED".to_owned(),
                            other => normalize_status(Some(other)),
                        })
                        .unwrap_or_else(|| {
                            if item["tool"].as_str() == Some("spawn_agent") && status == "SUCCESS" {
                                "RUNNING".to_owned()
                            } else {
                                status
                            }
                        })
                };
                let role = item["agentNickname"]
                    .as_str()
                    .or_else(|| item["agentRole"].as_str())
                    .or_else(|| item["agentPath"].as_str())
                    .or_else(|| item["receiverAgents"][0]["agentNickname"].as_str())
                    .or_else(|| item["receiverAgents"][0]["agentRole"].as_str())
                    .unwrap_or("subagent")
                    .to_owned();
                let output = item["result"]
                    .as_str()
                    .or_else(|| item["summary"].as_str())
                    .or_else(|| {
                        item["agentsStates"]
                            .get(&child_id)
                            .and_then(|st| st["message"].as_str())
                    })
                    .unwrap_or("")
                    .to_owned();
                return Some(ToolRecord {
                    id: format!("subagent:{child_id}"),
                    kind: "subagent".to_owned(),
                    name: role,
                    status: sub_status,
                    command: item["prompt"].as_str().map(str::to_owned),
                    output,
                    exit_code: None,
                    meta: json!({
                        "childThreadId": child_id,
                        "itemType": item_type,
                        "nativeItemId": raw_id,
                        "kind": item["kind"],
                    }),
                });
            }
            let id = raw_id?.to_owned();
            let tool = item["tool"].as_str().unwrap_or(item_type).to_owned();
            Some(ToolRecord {
                id,
                kind: "mcp".to_owned(),
                name: tool,
                status,
                command: item["prompt"]
                    .as_str()
                    .or_else(|| item["arguments"].as_str())
                    .map(str::to_owned),
                output: item["result"]
                    .as_str()
                    .map(str::to_owned)
                    .or_else(|| (!item["result"].is_null()).then(|| item["result"].to_string()))
                    .unwrap_or_default(),
                exit_code: None,
                meta: json!({ "itemType": item_type, "arguments": item["arguments"] }),
            })
        }
        "mcpToolCall" | "dynamicToolCall" => {
            let server = item["server"].as_str().unwrap_or("");
            let tool = item["tool"].as_str().unwrap_or(item_type);
            let name = if server.is_empty() {
                tool.to_owned()
            } else {
                format!("{server}/{tool}")
            };
            Some(ToolRecord {
                id: raw_id?.to_owned(),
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
            id: raw_id?.to_owned(),
            kind: "search_web".to_owned(),
            name: "webSearch".to_owned(),
            status,
            command: item["query"].as_str().map(str::to_owned),
            output: String::new(),
            exit_code: None,
            meta: item.clone(),
        }),
        "imageView" => Some(ToolRecord {
            id: raw_id?.to_owned(),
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

fn extract_file_change_paths(changes: &Value) -> Vec<String> {
    changes
        .as_array()
        .map(|arr| {
            arr.iter()
                .filter_map(|c| c["path"].as_str().map(str::to_owned))
                .collect()
        })
        .unwrap_or_default()
}

fn normalize_status(raw: Option<&str>) -> String {
    match raw {
        Some("completed" | "success" | "succeeded" | "approved" | "allow") => "SUCCESS".to_owned(),
        Some("failed" | "error" | "errored" | "denied" | "reject") => "FAILED".to_owned(),
        Some("declined" | "interrupted" | "cancelled" | "canceled" | "shutdown") => {
            "TERMINATED".to_owned()
        }
        _ => "RUNNING".to_owned(),
    }
}

pub(crate) fn extract_config_options(settings: &Value) -> Vec<ConfigOption> {
    let Some(obj) = settings.as_object() else {
        return Vec::new();
    };
    let mut out = Vec::new();
    if let Some(model) = obj.get("model").and_then(Value::as_str).filter(|s| !s.is_empty()) {
        out.push(ConfigOption {
            id: "model".to_owned(),
            category: "model".to_owned(),
            label: "Model".to_owned(),
            description: None,
            control_type: None,
            value: json!(model),
            choices: Vec::new(),
        });
    }
    if let Some(effort) = obj
        .get("effort")
        .or_else(|| obj.get("reasoningEffort"))
        .filter(|v| v.is_null() || v.as_str().is_some_and(|s| !s.is_empty()))
    {
        out.push(ConfigOption {
            id: "effort".to_owned(),
            category: "thought_level".to_owned(),
            label: "Reasoning Effort".to_owned(),
            description: None,
            control_type: None,
            value: effort.clone(),
            choices: Vec::new(),
        });
    }
    if let Some(approval) = obj.get("approvalPolicy").filter(|v| !v.is_null()) {
        let val = match approval {
            Value::String(s) => json!(s),
            Value::Object(_) => json!("granular"),
            other => other.clone(),
        };
        out.push(ConfigOption {
            id: "approvalPolicy".to_owned(),
            category: "permission".to_owned(),
            label: "Approval Policy".to_owned(),
            description: None,
            control_type: None,
            value: val,
            choices: Vec::new(),
        });
    }
    if let Some(sandbox) = obj
        .get("sandboxPolicy")
        .or_else(|| obj.get("sandbox"))
        .or_else(|| obj.get("sandboxMode"))
        .filter(|v| !v.is_null())
    {
        let raw_type = sandbox
            .get("type")
            .and_then(Value::as_str)
            .or_else(|| sandbox.as_str());
        let val = match raw_type {
            Some("readOnly" | "read-only") => json!("read-only"),
            Some("workspaceWrite" | "workspace-write") => json!("workspace-write"),
            Some("dangerFullAccess" | "danger-full-access") => json!("danger-full-access"),
            Some(other) => json!(other),
            None => sandbox.clone(),
        };
        out.push(ConfigOption {
            id: "sandboxMode".to_owned(),
            category: "permission".to_owned(),
            label: "Sandbox".to_owned(),
            description: None,
            control_type: None,
            value: val,
            choices: Vec::new(),
        });
    }
    if let Some(profile) = obj
        .get("activePermissionProfile")
        .and_then(|p| p.get("id"))
        .or_else(|| obj.get("permissions"))
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
    {
        out.push(ConfigOption {
            id: "permissionProfile".to_owned(),
            category: "permission".to_owned(),
            label: "Permission Profile".to_owned(),
            description: None,
            control_type: None,
            value: json!(profile),
            choices: Vec::new(),
        });
    }
    if let Some(mode) = obj
        .get("collaborationMode")
        .and_then(|c| c.get("mode"))
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
    {
        out.push(ConfigOption {
            id: "collaborationMode".to_owned(),
            category: "mode".to_owned(),
            label: "Mode".to_owned(),
            description: None,
            control_type: None,
            value: json!(mode),
            choices: Vec::new(),
        });
    }
    if let Some(tier) = obj.get("serviceTier") {
        out.push(ConfigOption {
            id: "serviceTier".to_owned(),
            category: "speed".to_owned(),
            label: "Service Tier".to_owned(),
            description: None,
            control_type: None,
            value: tier.clone(),
            choices: Vec::new(),
        });
    }
    if let Some(reviewer) = obj.get("approvalsReviewer").filter(|v| !v.is_null()) {
        out.push(ConfigOption {
            id: "approvalsReviewer".to_owned(),
            category: "review".to_owned(),
            label: "Approvals Reviewer".to_owned(),
            description: None,
            control_type: Some("select".to_owned()),
            value: reviewer.clone(),
            choices: vec![json!("user"), json!("guardian_subagent")],
        });
    }
    if let Some(verbosity) = obj.get("verbosity").filter(|v| !v.is_null()) {
        out.push(ConfigOption {
            id: "verbosity".to_owned(),
            category: "output".to_owned(),
            label: "Verbosity".to_owned(),
            description: None,
            control_type: Some("select".to_owned()),
            value: verbosity.clone(),
            choices: vec![json!("low"), json!("medium"), json!("high")],
        });
    }
    if let Some(summary) = obj.get("reasoningSummary").filter(|v| !v.is_null()) {
        out.push(ConfigOption {
            id: "reasoningSummary".to_owned(),
            category: "thought_level".to_owned(),
            label: "Reasoning Summary".to_owned(),
            description: None,
            control_type: Some("select".to_owned()),
            value: summary.clone(),
            choices: vec![json!("auto"), json!("concise"), json!("detailed"), json!("none")],
        });
    }
    if let Some(web_search) = obj.get("webSearch").filter(|v| !v.is_null()) {
        out.push(ConfigOption {
            id: "webSearch".to_owned(),
            category: "tools".to_owned(),
            label: "Web Search".to_owned(),
            description: None,
            control_type: Some("boolean".to_owned()),
            value: web_search.clone(),
            choices: Vec::new(),
        });
    }
    out
}

pub(crate) fn merge_config_options(store: &SessionStore, key: &SessionKey, updates: Vec<ConfigOption>) {
    merge_config_options_fenced(store, key, updates, None);
}
pub(crate) fn merge_config_options_fenced(store: &SessionStore, key: &SessionKey, updates: Vec<ConfigOption>, owner: Option<(&str,u64)>) {
    if updates.is_empty() {
        return;
    }
    let mut merged = store
        .snapshot(key)
        .map(|s| s.config_options)
        .unwrap_or_default();
    for opt in updates {
        if let Some(existing) = merged.iter_mut().find(|c| c.id == opt.id) {
            *existing = opt;
        } else {
            merged.push(opt);
        }
    }
    let _ = store.apply_delta_if(key, SessionDelta::ConfigUpdated { config_options: merged }, |s| owner.is_none_or(|(runtime,generation)| s.is_some_and(|s| s.native_ext["codexOwner"]["runtimeId"].as_str()==Some(runtime) && s.native_ext["codexOwner"]["generation"].as_u64()==Some(generation))));
}

fn codex_decision_option(decision: &str) -> Option<ApprovalOption> {
    match decision {
        "accept" => Some(ApprovalOption {
            id: "accept".to_owned(),
            label: "Allow".to_owned(),
            kind: Some("allow_once".to_owned()),
        }),
        "acceptForSession" => Some(ApprovalOption {
            id: "acceptForSession".to_owned(),
            label: "Allow for session".to_owned(),
            kind: Some("allow_always".to_owned()),
        }),
        "decline" => Some(ApprovalOption {
            id: "decline".to_owned(),
            label: "Decline".to_owned(),
            kind: Some("reject_once".to_owned()),
        }),
        "cancel" => Some(ApprovalOption {
            id: "cancel".to_owned(),
            label: "Cancel turn".to_owned(),
            kind: Some("reject_always".to_owned()),
        }),
        _ => None,
    }
}

fn codex_approval(request_id: &str, method: &str, params: &Value) -> ApprovalItem {
    let title = match method {
        "item/commandExecution/requestApproval" | "execCommandApproval" => "Run command",
        "item/fileChange/requestApproval" | "applyPatchApproval" => "Apply file changes",
        "item/permissions/requestApproval" => "Grant permissions",
        _ => method,
    }
    .to_owned();
    let preview = params["command"]
        .as_str()
        .or_else(|| params["reason"].as_str())
        .or_else(|| params["grantRoot"].as_str())
        .or_else(|| params["description"].as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    let mut options: Vec<ApprovalOption> = params["availableDecisions"]
        .as_array()
        .map(|items| {
            items
                .iter()
                .filter_map(Value::as_str)
                .filter_map(codex_decision_option)
                .collect()
        })
        .unwrap_or_default();
    if options.is_empty()
        && matches!(
            method,
            "item/commandExecution/requestApproval"
                | "item/fileChange/requestApproval"
                | "execCommandApproval"
                | "applyPatchApproval"
        )
    {
        options = ["accept", "acceptForSession", "decline", "cancel"]
            .into_iter()
            .filter_map(codex_decision_option)
            .collect();
    }
    ApprovalItem {
        request_id: request_id.to_owned(),
        kind: method.to_owned(),
        title,
        preview,
        options,
        payload: params.clone(),
    }
}

#[path = "codex_live_events.rs"]
mod live;
pub(crate) use live::{project_codex_bridge_frame, project_codex_owner_exit, project_owned_codex_frame};

#[cfg(test)]
#[path = "codex_projection_tests.rs"]
mod tests;
