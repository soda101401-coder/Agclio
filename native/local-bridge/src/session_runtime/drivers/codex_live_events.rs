use super::*;
use crate::codex_stdio::requests::NativeRequests;

const AUTH_RECOVERY_LABEL: &str = "正在恢复模型认证";

pub(crate) async fn project_owned_codex_frame(
    store: &SessionStore,
    profile: &str,
    requests: &NativeRequests,
    frame: &Value,
    owner: Option<(&str, u64)>,
) {
    let apply = |key: &SessionKey, delta: SessionDelta| apply_frame_delta(store, key, delta, owner);
    let data = &frame["data"];
    let resolved = data["method"].as_str() == Some("serverRequest/resolved");
    if let Some(request_id) = frame["key"].as_str() {
        let Some(thread_id) = data["params"]["threadId"].as_str()
            .or_else(|| data["params"]["thread"]["id"].as_str())
        else { return; };
        let Ok(key) = SessionKey::validated(profile, ProviderId::Codex, thread_id) else { return; };
        let _ = requests.with_open(thread_id, |running, open| {
            let native = open.into_iter().find(|req| req["key"].as_str() == Some(request_id));
            let projected = store.snapshot(&key).is_some_and(|snapshot|
                snapshot.pending_approvals.iter().any(|approval| approval.request_id == request_id));
            if resolved {
                if native.is_none() && projected {
                    apply(&key, SessionDelta::ApprovalResolved { request_id: request_id.to_owned() });
                }
            } else if let Some(req) = native.filter(|_| running && !projected) {
                if let Some(method) = req["method"].as_str() {
                    let approval = codex_approval(request_id, method, &req["params"]);
                    apply(&key, SessionDelta::ApprovalAdded { approval });
                }
            }
        }).await;
        return;
    }
    project_codex_bridge_frame_fenced(store, profile, frame, owner);
}

fn owns_frame(current: Option<&SessionSnapshot>, owner: Option<(&str, u64)>) -> bool {
    owner.is_none_or(|(runtime, generation)| current.is_some_and(|snapshot| {
        let stored = &snapshot.native_ext["codexOwner"];
        stored["runtimeId"].as_str() == Some(runtime) && stored["generation"].as_u64() == Some(generation)
    }))
}

fn apply_frame_delta(store: &SessionStore, key: &SessionKey, delta: SessionDelta, owner: Option<(&str, u64)>) {
    let _ = store.apply_delta_if(key, delta, |current| owns_frame(current, owner));
}

pub(crate) fn project_codex_owner_exit(
    store: &SessionStore, profile: &str, owner: Option<(&str, u64)>, reason: &str,
) {
    for key in store.list_keys_for(profile, Some(ProviderId::Codex)) {
        if super::super::codex_cloud::is_cloud_session(store, &key, &Value::Null) { continue; }
        store.native_owner_disconnected(&key, reason, |s| owns_frame(Some(s), owner));
    }
}

/// Projects a raw `bridge_line` frame from `codex_stdio` directly into `SessionStore`.
pub fn project_codex_bridge_frame(store: &SessionStore, profile: &str, frame: &Value) {
    project_codex_bridge_frame_fenced(store, profile, frame, None);
}

fn project_codex_bridge_frame_fenced(store: &SessionStore, profile: &str, frame: &Value, owner: Option<(&str, u64)>) {
    let apply = |key: &SessionKey, delta: SessionDelta| apply_frame_delta(store, key, delta, owner);
    if frame["type"].as_str() != Some("bridge_line") {
        return;
    }
    let (payload, request_key) = match frame.get("data") {
        Some(data) => (data, frame["key"].as_str()),
        None => (&frame["payload"], frame["requestKey"].as_str()),
    };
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

    if method != "serverRequest/resolved" {
        if let Some(request_id) = request_key {
            let approval = codex_approval(request_id, method, params);
            apply(&key, SessionDelta::ApprovalAdded { approval });
            return;
        }
    }

    match method {
        "modelProvider/authRecoveryStarted" | "modelProvider/authRecoveryCompleted" => {
            let Some(turn) = params["turnId"].as_str().filter(|id| !id.is_empty()) else { return; };
            let Some(mut state) = store.inspect_snapshot(&key, |snapshot| snapshot.run_state.clone()) else { return; };
            if state.active_turn_id.as_deref() != Some(turn)
                || !matches!(state.phase, RunPhase::Running | RunPhase::Starting) {
                return;
            }
            let before = state.clone();
            if method == "modelProvider/authRecoveryStarted" {
                state.status_text = Some(AUTH_RECOVERY_LABEL.to_owned());
            } else if state.status_text.as_deref() == Some(AUTH_RECOVERY_LABEL) {
                state.status_text = None;
            } else { return; }
            if state == before { return; }
            // A delayed completion cannot overwrite another turn, phase, or owner.
            let _ = store.apply_delta_if(&key, SessionDelta::RunStateChanged { run_state: state }, |current|
                current.is_some_and(|s| s.run_state == before && owner.is_none_or(|(runtime, generation)|
                    s.native_ext["codexOwner"]["runtimeId"].as_str() == Some(runtime)
                    && s.native_ext["codexOwner"]["generation"].as_u64() == Some(generation))));
        }
        "turn/started" => {
            let turn_id = params["turn"]["id"]
                .as_str()
                .or_else(|| params["turnId"].as_str())
                .map(str::to_owned);
            if let Some(id) = turn_id.as_deref() {
                async_questions::refresh(store, &key, owner, async_questions::Change::Started(id));
            }
            apply(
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
        "thread/status/changed" => {
            let status = &params["status"];
            let flags = status["activeFlags"].as_array();
            let waiting_input = flags.is_some_and(|rows| rows.iter().any(|row| row == "waitingOnUserInput"));
            let waiting_approval = flags.is_some_and(|rows| rows.iter().any(|row| row == "waitingOnApproval"));
            // Native flags expose waiting/running only, not a terminal turn receipt.
            if waiting_input || waiting_approval || status["type"] == "active" {
                if let Some((mut state, known_nonblocking_only)) = store.inspect_snapshot(&key, |snapshot| {
                    let blocking = |a: &ApprovalItem| crate::session_runtime::store::approval_blocks_run(ProviderId::Codex, a);
                    (snapshot.run_state.clone(), !snapshot.pending_approvals.is_empty()
                        && !snapshot.pending_approvals.iter().any(blocking))
                }) {
                    if state.active_turn_id.is_some() && state.phase != RunPhase::Cancelling {
                        // Native app-server counts every input request in this
                        // flag. A known non-blocking-only set is not a run stop.
                        let waiting_input = waiting_input && !known_nonblocking_only;
                        state.phase = if waiting_input || waiting_approval { RunPhase::WaitingApproval } else { RunPhase::Running };
                        state.status_text = if waiting_approval { Some("waitingOnApproval".to_owned()) }
                            else if waiting_input { Some("waitingOnUserInput".to_owned()) }
                            else { state.status_text.take().filter(|text| text == AUTH_RECOVERY_LABEL) };
                        apply(&key, SessionDelta::RunStateChanged { run_state: state });
                    }
                }
            }
        }

        "turn/completed" => {
            // v2 requires a native turn identity and a real terminal status.
            // Unknown/missing/inProgress is not completion.
            let Some(status) = params["turn"]["status"].as_str().or_else(|| params["status"].as_str())
                .filter(|status| crate::codex_stdio::terminal_turn_status(status)) else { return; };
            let Some(native_turn) = params["turn"]["id"].as_str()
                .or_else(|| params["turnId"].as_str()).filter(|id| !id.is_empty()) else { return; };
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
            let turn = &params["turn"];
            if let Some(message) = store.inspect_snapshot(&key, |snapshot| {
                reply::completed_reply(snapshot, native_turn, turn)
            }).flatten() {
                apply(&key, SessionDelta::MessageUpsert { message });
            }
            // Late completion can finish its own reply text. It cannot clear a
            // different active turn, its approvals, or its current tool flags.
            if !store.settle_native_turn(&key, native_turn, run_state, |current| owns_frame(current, owner)) {
                return;
            }
            async_questions::refresh(store, &key, owner, async_questions::Change::Terminal(native_turn, status));
            let terminal=params["turn"]["status"].as_str().or_else(||params["status"].as_str()).and_then(|status|match status{"completed"=>Some("COMPLETED"),"failed"=>Some("FAILED"),"interrupted"|"cancelled"=>Some("CANCELLED"),_=>None});
            if let (Some(status),Some((runtime,generation)))=(terminal,owner){
                let turn = native_turn;
                let owns=|s:&SessionSnapshot|s.native_ext["codexOwner"]["runtimeId"].as_str()==Some(runtime)&&s.native_ext["codexOwner"]["generation"].as_u64()==Some(generation);
                let summary=store.inspect_snapshot(&key,|s|if owns(s){s.messages.iter().rev().find(|m|m.role=="assistant"&&!m.streaming&&m.turn_id.as_deref()==Some(turn)).map(|m|m.text.chars().take(4000).collect::<String>())}else{None}).flatten();
                let generation_text=generation.to_string();let receipt=json!({"turnId":turn,"status":status,"summary":summary,"runtimeId":runtime,"generation":generation_text});
                let _=store.apply_delta_if(&key,SessionDelta::NativeExtPatched{patch:json!({"teamTurnReceipt":receipt})},|current|current.is_some_and(|s|owns(s)&&(s.native_ext["teamTurnReceipt"]["turnId"].as_str()!=Some(turn)||s.native_ext["teamTurnReceipt"]["runtimeId"].as_str()!=Some(runtime)||s.native_ext["teamTurnReceipt"]["generation"].as_str()!=Some(generation_text.as_str()))));
            }
            if store.inspect_snapshot(&key, |s| s.native_ext["compacting"] == true) == Some(true) {
                apply(&key, SessionDelta::NativeExtPatched { patch: json!({"compacting": false}) });
            }
            if store.inspect_snapshot(&key, |s| s.native_ext["mcpToolProgress"].as_object().is_some_and(|m| !m.is_empty())) == Some(true) {
                apply(&key, SessionDelta::NativeExtPatched { patch: json!({"mcpToolProgress": Value::Null}) });
            }
        }
        "error" => {
            // ErrorNotification carries both turnId and willRetry. A retry or
            // an unidentified transport warning is not a terminal turn receipt.
            if params["willRetry"].as_bool() != Some(false) && params["willRetry"].as_str() != Some("false") { return; }
            let Some(id) = params["turnId"].as_str().filter(|id| !id.is_empty()) else { return; };
            let msg = params["error"]["message"]
                .as_str()
                .or_else(|| params["message"].as_str())
                .map(str::to_owned);
            if store.settle_native_turn(&key, id, RunState {
                phase: RunPhase::Error, active_turn_id: None, status_text: None, error: msg,
            }, |current| owns_frame(current, owner)) {
                async_questions::refresh(store, &key, owner, async_questions::Change::Terminal(id, "failed"));
            }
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
            apply(
                &key,
                SessionDelta::MessageAppend {
                    message_id,
                    role: "assistant".to_owned(),
                    turn_id,
                    delta: delta.to_owned(),
                },
            );
        }
        "item/reasoning/summaryTextDelta" => {
            if let Some(delta) = reasoning::summary_delta(params) {
                apply(&key, delta);
            }
        }
        // A part-added notification alone contains no text; its index is
        // carried by every subsequent summary delta. Raw content is not a summary.
        "item/reasoning/summaryPartAdded" | "item/reasoning/textDelta" => {}
        "item/started" => {
            let item = &params["item"];
            if let Some(message) = image_receipt::message(item, params["turnId"].as_str(), None, true) {
                apply(&key, SessionDelta::MessageUpsert { message });
                return;
            }
            // Carry commentary through the first text delta, before item/completed.
            if item["type"] == "agentMessage" && item["phase"] == "commentary" {
                if let Some(mut message) = parse_codex_text_item_with_store(
                    Some(store), Some(&key), item, params["turnId"].as_str(),
                ) {
                    let exists = store.inspect_snapshot(&key, |s| s.messages.iter().any(|m| m.id == message.id));
                    if exists != Some(true) {
                        message.streaming = true;
                        apply(&key, SessionDelta::MessageUpsert { message });
                    }
                }
            }
            if item["type"].as_str() == Some("contextCompaction") {
                apply(
                    &key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "compacting": true }),
                    },
                );
            }
            if let Some(tool) = parse_codex_tool_item(item) {
                let tid = params["turnId"].as_str();
                if let Some(subagent) = crate::session_runtime::drivers::subagent_projection::build_tool_subagent(&tool, tid) {
                    apply(&key, SessionDelta::SubagentUpdated { subagent });
                }
                apply(
                    &key,
                    SessionDelta::ToolRecordUpsert {
                        message_id: turn_message_id(params),
                        turn_id: tid.map(str::to_owned),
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
            apply(
                &key,
                SessionDelta::ToolOutputAppend {
                    message_id: turn_message_id(params),
                    tool_id: tool_id.to_owned(),
                    delta: delta.to_owned(),
                },
            );
        }
        "item/mcpToolCall/progress" => {
            let Some(tool_id) = params["itemId"].as_str().filter(|s| !s.is_empty()) else {
                return;
            };
            let Some(msg) = params["message"].as_str().filter(|s| !s.trim().is_empty()) else {
                return;
            };
            let message_id = turn_message_id(params);
            let exists = store.snapshot(&key).is_some_and(|snap| {
                snap.messages
                    .iter()
                    .find(|m| m.id == message_id)
                    .is_some_and(|m| m.tool_calls.iter().any(|t| t.id == tool_id))
            });
            apply(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({
                        "mcpToolProgress": {
                            tool_id: {
                                "itemId": tool_id,
                                "message": msg,
                                "turnId": params["turnId"],
                            }
                        }
                    }),
                },
            );
            let line = format!("{msg}\n");
            if exists {
                apply(
                    &key,
                    SessionDelta::ToolOutputAppend {
                        message_id,
                        tool_id: tool_id.to_owned(),
                        delta: line,
                    },
                );
            } else {
                apply(
                    &key,
                    SessionDelta::ToolRecordUpsert {
                        message_id,
                        turn_id: params["turnId"].as_str().map(str::to_owned),
                        tool: ToolRecord {
                            id: tool_id.to_owned(),
                            kind: "mcp".to_owned(),
                            name: params["tool"].as_str().unwrap_or("mcpToolCall").to_owned(),
                            status: "RUNNING".to_owned(),
                            command: None,
                            output: line,
                            exit_code: None,
                            meta: json!({ "itemType": "mcpToolCall" }),
                        },
                    },
                );
            }
        }
        "item/fileChange/patchUpdated" => {
            let Some(tool_id) = params["itemId"].as_str().filter(|s| !s.is_empty()) else {
                return;
            };
            let paths = extract_file_change_paths(&params["changes"]);
            apply(
                &key,
                SessionDelta::ToolRecordUpsert {
                    message_id: turn_message_id(params),
                    turn_id: params["turnId"].as_str().map(str::to_owned),
                    tool: ToolRecord {
                        id: tool_id.to_owned(),
                        kind: "edit_file".to_owned(),
                        name: "fileChange".to_owned(),
                        status: "RUNNING".to_owned(),
                        command: paths.first().cloned(),
                        output: params["diff"].as_str().unwrap_or("").to_owned(),
                        exit_code: None,
                        meta: json!({ "paths": paths, "changes": params["changes"] }),
                    },
                },
            );
        }
        "item/autoApprovalReview/started" | "item/autoApprovalReview/completed" => {
            let review_id = params["reviewId"]
                .as_str()
                .or_else(|| params["targetItemId"].as_str())
                .filter(|s| !s.is_empty())
                .unwrap_or("review")
                .to_owned();
            let action = &params["action"];
            let action_desc = action["command"]
                .as_str()
                .or_else(|| action["toolName"].as_str())
                .or_else(|| action["host"].as_str())
                .or_else(|| action["type"].as_str())
                .unwrap_or("action");
            let started = method == "item/autoApprovalReview/started";
            let patch = if started {
                json!({
                    "autoApprovalReviews": {
                        &review_id: {
                            "reviewId": &review_id,
                            "targetItemId": params["targetItemId"],
                            "action": action,
                            "status": "running",
                            "label": format!("Auto-approval review: {action_desc}"),
                        }
                    }
                })
            } else {
                json!({ "autoApprovalReviews": { &review_id: Value::Null } })
            };
            apply(&key, SessionDelta::NativeExtPatched { patch });
            let status = if started {
                "RUNNING".to_owned()
            } else {
                normalize_status(
                    params["decision"]
                        .as_str()
                        .or_else(|| params["status"].as_str())
                        .or(Some("completed")),
                )
            };
            apply(
                &key,
                SessionDelta::ToolRecordUpsert {
                    message_id: turn_message_id(params),
                    turn_id: params["turnId"].as_str().map(str::to_owned),
                    tool: ToolRecord {
                        id: format!("review:{review_id}"),
                        kind: "auto_approval_review".to_owned(),
                        name: "autoApprovalReview".to_owned(),
                        status,
                        command: Some(action_desc.to_owned()),
                        output: params["reason"]
                            .as_str()
                            .or_else(|| params["decision"].as_str())
                            .unwrap_or("")
                            .to_owned(),
                        exit_code: None,
                        meta: params.clone(),
                    },
                },
            );
        }
        "item/completed" => {
            let item = &params["item"];
            let turn_id = params["turnId"].as_str();
            if item["type"].as_str() == Some("contextCompaction") {
                apply(
                    &key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "compacting": false }),
                    },
                );
            }
            if let Some(item_id) = item["id"].as_str().filter(|s| !s.is_empty()) {
                if store.inspect_snapshot(&key, |s| s.native_ext["mcpToolProgress"].get(item_id).is_some()) == Some(true) {
                    apply(
                        &key,
                        SessionDelta::NativeExtPatched {
                            patch: json!({ "mcpToolProgress": { item_id: Value::Null } }),
                        },
                    );
                }
            }
            if item["type"] == "reasoning" {
                for message in reasoning::summary_messages(item, turn_id) {
                    apply(&key, SessionDelta::MessageUpsert { message });
                }
                return;
            }
            let cwd = store.inspect_snapshot(&key, |s| s.canonical_meta.cwd.clone()).flatten();
            if let Some(message) = image_receipt::message(item, turn_id, cwd.as_deref(), false) {
                apply(&key, SessionDelta::MessageUpsert { message });
                return;
            }
            if let Some(msg) = parse_codex_text_item_with_store(Some(store), Some(&key), item, turn_id) {
                let question = msg.meta["codexAsyncQuestions"].is_array();
                let answer = msg.meta["codexAsyncQuestionAnswers"].is_array();
                apply(&key, SessionDelta::MessageUpsert { message: msg });
                if question {
                    if let Some(id) = turn_id { async_questions::refresh(store, &key, owner, async_questions::Change::Question(id)); }
                } else if answer { async_questions::refresh(store, &key, owner, async_questions::Change::Answer); }
            } else if let Some(tool) = parse_codex_tool_item(item) {
                if let Some(subagent) = crate::session_runtime::drivers::subagent_projection::build_tool_subagent(&tool, turn_id) {
                    apply(&key, SessionDelta::SubagentUpdated { subagent });
                }
                apply(
                    &key,
                    SessionDelta::ToolRecordUpsert {
                        message_id: turn_message_id(params),
                        turn_id: turn_id.map(str::to_owned),
                        tool,
                    },
                );
            } else if let Some(id) = item["id"].as_str().filter(|s| !s.is_empty()) {
                apply(
                    &key,
                    SessionDelta::MessageFinish {
                        message_id: id.to_owned(),
                        final_text: item["text"].as_str().map(str::to_owned),
                    },
                );
            }
        }
        "model/rerouted" => {
            let Some(to_model) = params["toModel"].as_str().filter(|s| !s.is_empty()) else {
                return;
            };
            apply(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({
                        "modelReroute": {
                            "turnId": params["turnId"],
                            "fromModel": params["fromModel"],
                            "toModel": to_model,
                            "reason": params["reason"],
                        },
                        "activeModel": to_model,
                    }),
                },
            );
            merge_config_options_fenced(
                store,
                &key,
                vec![ConfigOption {
                    id: "model".to_owned(),
                    category: "model".to_owned(),
                    label: "Model".to_owned(),
                    description: None,
                    control_type: None,
                    value: json!(to_model),
                    choices: Vec::new(),
                }], owner,
            );
        }
        "thread/compacted" => {
            apply(
                &key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id: format!("codex-compact-{}", now_ms()),
                        role: "summary".to_owned(),
                        text: params["summary"]
                            .as_str()
                            .unwrap_or("Context compacted")
                            .to_owned(),
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: params["turnId"].as_str().map(str::to_owned),
                        streaming: false,
                        meta: json!({ "itemType": "contextCompaction", "params": params }),
                        updated_at_ms: now_ms(),
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
            apply(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "compacting": false }),
                },
            );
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
            apply(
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
            if let Some(request_id) = request_key.or_else(||
                frame.get("data").is_none().then(|| params["requestKey"].as_str()).flatten()
            ) {
                apply(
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
            apply(&key, SessionDelta::NativeExtPatched { patch });
        }
        "thread/settings/updated" => {
            apply(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ method: params }),
                },
            );
            let settings = if params["threadSettings"].is_object() {
                &params["threadSettings"]
            } else {
                params
            };
            merge_config_options_fenced(store, &key, extract_config_options(settings), owner);
        }
        "thread/name/updated" => {
            if let Some(name) = params["threadName"].as_str().or_else(|| params["name"].as_str()) {
                apply(
                    &key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "title": name }),
                    },
                );
            }
        }
        "thread/archived" | "thread/unarchived" => {
            apply(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "archived": method == "thread/archived" }),
                },
            );
        }
        "turn/plan/updated" => {
            let plan_id = params["turnId"]
                .as_str()
                .filter(|s| !s.is_empty())
                .unwrap_or("codex_turn")
                .to_owned();
            let explanation = params["explanation"]
                .as_str()
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            let entries = params["plan"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(|item| {
                    let obj = item.as_object()?;
                    let step = obj.get("step").and_then(Value::as_str)?.trim();
                    if step.is_empty() {
                        return None;
                    }
                    let status = match obj.get("status").and_then(Value::as_str).unwrap_or("pending") {
                        "inProgress" => "in_progress",
                        other => other,
                    }
                    .to_owned();
                    Some(crate::session_runtime::types::PlanEntry {
                        content: step.to_owned(),
                        status,
                        priority: None,
                    })
                })
                .collect();
            apply(
                &key,
                SessionDelta::PlanUpdated {
                    plan: crate::session_runtime::types::SessionPlan {
                        plan_id,
                        kind: "items".to_owned(),
                        explanation,
                        entries,
                        markdown: None,
                        path: None,
                    },
                },
            );
            apply(
                &key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ method: params }),
                },
            );
        }
        "turn/diff/updated"
        | "thread/queue/changed"
        | "model/safetyBuffering/updated" => {
            apply(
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
            apply(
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
                apply(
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
