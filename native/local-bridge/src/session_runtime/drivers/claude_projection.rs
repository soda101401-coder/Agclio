//! Native Claude Code `stream-json` projector into `SessionStore`.
//! Covers text/thinking deltas, `input_json_delta` accumulation, `parent_tool_use_id`
//! subagent linking, `tool_use`/`tool_result` correlation, `permission_denied` and
//! auth/billing error detection, `command_lifecycle`, `config_options`, `compact_boundary`,
//! `control_request`/`control_response`/`cancel`, `rate_limit_event`, and final usage/result.

#[path = "claude_usage_sample.rs"]
pub(crate) mod usage_sample;

use crate::session_runtime::{
    store::SessionStore,
    types::{
        now_ms, ApprovalItem, ApprovalOption, ConfigOption, ContextWindowState, RunPhase, RunState, SessionDelta,
        SessionKey, SessionMessage, ToolRecord, UsageSummary,
    },
};
use serde_json::{json, Map, Value};

const PERMISSION_MODE_CHOICES: &[&str] = crate::permissions::claude::ALL_MODES;

// Bound to the subscription's actual native instance, not another lookup.
struct ClaudeEventStore<'a> {
    store: &'a SessionStore,
    owner: Option<(&'a str, u64)>,
    context_boundaries: bool,
}
impl ClaudeEventStore<'_> {
    fn accepts(&self, snapshot: &crate::session_runtime::types::SessionSnapshot) -> bool {
        self.owner.is_none_or(|(runtime, generation)| {
            let owner = &snapshot.native_ext["claudeOwner"];
            owner["runtimeId"].as_str() == Some(runtime) && owner["generation"].as_u64() == Some(generation)
        })
    }
    fn snapshot(&self, key: &SessionKey) -> Option<crate::session_runtime::types::SessionSnapshot> {
        self.store.snapshot(key).filter(|snapshot| self.accepts(snapshot))
    }
    fn inspect_snapshot<T>(&self, key: &SessionKey, f: impl FnOnce(&crate::session_runtime::types::SessionSnapshot) -> T) -> Option<T> {
        self.store.inspect_snapshot(key, |snapshot| self.accepts(snapshot).then(|| f(snapshot))).flatten()
    }
    fn apply_delta(&self, key: &SessionKey, delta: SessionDelta) {
        let _ = self.store.apply_delta_if(key, delta, |current| self.owner.is_none() || current.is_some_and(|snapshot| self.accepts(snapshot)));
    }
}

pub fn project_claude_stream_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    project_claude_stream_event_owned(store, key, ev, None);
}

pub(crate) fn project_claude_stream_event_owned(store: &SessionStore, key: &SessionKey, ev: &Value, owner: Option<(&str, u64)>) {
    project_claude_event_scoped(store,key,ev,owner,true)
}

pub(crate) fn project_claude_stream_event_replay(store:&SessionStore,key:&SessionKey,ev:&Value,owner:Option<(&str,u64)>) {
    project_claude_event_scoped(store,key,ev,owner,false)
}

fn project_claude_event_scoped(store:&SessionStore,key:&SessionKey,ev:&Value,owner:Option<(&str,u64)>,context_boundaries:bool) {
    let scoped = ClaudeEventStore { store, owner, context_boundaries };
    let store = &scoped;
    if let Some((runtime,generation))=owner{
        let native=&ev["_agclioTeamReceipt"];
        if let Some(turn)=native["turnId"].as_str().filter(|id|!id.is_empty()) {
            if matches!(native["status"].as_str(),Some("COMPLETED"|"FAILED"|"CANCELLED")){
                let generation_text=generation.to_string();let receipt=json!({"turnId":turn,"status":native["status"],"summary":native["summary"],"runtimeId":runtime,"generation":generation_text});
                let _=store.store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"teamTurnReceipt":receipt})},|current|current.is_some_and(|s|store.accepts(s)&&(s.native_ext["teamTurnReceipt"]["turnId"].as_str()!=Some(turn)||s.native_ext["teamTurnReceipt"]["runtimeId"].as_str()!=Some(runtime)||s.native_ext["teamTurnReceipt"]["generation"].as_str()!=Some(generation_text.as_str()))));
            }
        }
    }
    retry::clear_retry_on_progress(store,key,ev);
    match ev["type"].as_str() {
        Some("stream_event") => project_stream_event(store, key, ev),
        Some("assistant") => project_assistant_message(store, key, ev),
        Some("user") => project_user_event(store, key, ev),
        Some("command_lifecycle") => project_command_lifecycle(store, key, ev),
        Some("system") => project_system_event(store, key, ev),
        Some("control_request") => project_control_request(store, key, ev),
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
        Some("control_response") => project_control_response(store, key, ev),
        Some("rate_limit_event") => project_rate_limit(store, key, ev),
        Some("result") => project_result(store, key, ev),
        _ => {}
    }
}

fn project_system_event(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    match ev["subtype"].as_str() {
        Some("api_retry") => retry::project_retry(store,key,ev),
        Some("session_title_changed") => {
            // The native stream reports the actual title; do not issue another rename.
            if ev["parent_tool_use_id"].is_null()
                && ev["session_id"].as_str().is_none_or(|id| id == key.conversation_id)
            {
                if let Some(title) = ev["title"].as_str().map(str::trim).filter(|title| !title.is_empty()) {
                    let _ = store.store.apply_delta_if(
                        key, SessionDelta::NativeExtPatched { patch: json!({"title":title}) },
                        |current| current.is_some_and(|snapshot| store.accepts(snapshot)
                            && snapshot.native_ext["title"].as_str() != Some(title)),
                    );
                }
            }
        }
        Some("init") => {
            let options = build_config_options(store, key, ev);
            if !options.is_empty() {
                store.apply_delta(
                    key,
                    SessionDelta::ConfigUpdated {
                        config_options: options,
                    },
                );
            }
            let mut ext = Map::new();
            // This is the actual streaming CLI version, not an installed-path guess.
            ext.insert("claudeCodeVersion".to_owned(), ev["claude_code_version"].clone());
            if let Some(m) = ev["model"].as_str().filter(|s| !s.is_empty()) {
                ext.insert("model".to_owned(), json!(m));
            }
            if let Some(mode) = ev["permissionMode"].as_str().filter(|s| !s.is_empty()) {
                ext.insert("permissionMode".to_owned(), json!(mode));
            }
            if let Some(cmds) = ev
                .get("slash_commands")
                .or_else(|| ev.get("commands"))
                .filter(|v| v.is_array())
            {
                let parsed = parse_claude_slash_commands(cmds);
                if !parsed.is_empty() {
                    store.apply_delta(
                        key,
                        SessionDelta::SlashCommandsUpdated {
                            slash_commands: parsed,
                        },
                    );
                }
                ext.insert("slashCommands".to_owned(), cmds.clone());
            }
            if let Some(caps) = ev.get("capabilities").filter(|v| v.is_array()) {
                ext.insert("capabilities".to_owned(), caps.clone());
            }
            if let Some(mcp) = ev.get("mcp_servers").filter(|v| v.is_array()) {
                ext.insert("mcpServers".to_owned(), mcp.clone());
            }
            if !ext.is_empty() {
                store.apply_delta(
                    key,
                    SessionDelta::NativeExtPatched {
                        patch: Value::Object(ext),
                    },
                );
            }
        }
        Some("status") => {
            let options = build_config_options(store, key, ev);
            if !options.is_empty() {
                store.apply_delta(
                    key,
                    SessionDelta::ConfigUpdated {
                        config_options: options,
                    },
                );
            }
            if ev["status"].as_str() == Some("compacting") {
                store.apply_delta(
                    key,
                    SessionDelta::RunStateChanged {
                        run_state: RunState {
                            phase: RunPhase::Running,
                            active_turn_id: None,
                            status_text: Some("Compacting context".to_owned()),
                            error: None,
                        },
                    },
                );
            }
        }
        Some("compact_boundary") => {
            if store.context_boundaries && ev["compact_metadata"].is_object() && ev["parent_tool_use_id"].is_null()
                && ev["session_id"].as_str().is_none_or(|id|id==key.conversation_id) {
                if let Some(id)=ev["uuid"].as_str().filter(|id|!id.is_empty()) {
                    crate::session_runtime::memory_context_boundary::commit(store.store,key,id,None,
                        |s|store.accepts(s),|s|s.messages.iter().any(|m|m.id==id
                            && m.meta["itemType"]=="compact_boundary" && m.meta["metadata"].is_object()));
                }
            }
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
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
        }
        Some("command_lifecycle") => project_command_lifecycle(store, key, ev),
        Some("permission_denied") => project_permission_denied(store, key, ev),
        Some("local_command") => {
            if let Some(raw) = ev["content"].as_str() {
                let text = strip_local_command_tags(raw);
                if !text.is_empty() {
                    let id = ev["uuid"]
                        .as_str()
                        .filter(|s| !s.is_empty())
                        .map(str::to_owned)
                        .unwrap_or_else(|| format!("local-cmd-{}", now_ms()));
                    store.apply_delta(
                        key,
                        SessionDelta::MessageUpsert {
                            message: SessionMessage {
                                id,
                                role: "system".to_owned(),
                                text,
                                thought: None,
                                tool_calls: Vec::new(),
                                turn_id: None,
                                streaming: false,
                                meta: json!({ "itemType": "local_command" }),
                                updated_at_ms: now_ms(),
                                blocks: Vec::new(),
                                content_rev: 0,
                            },
                        },
                    );
                }
            }
        }
        Some("task_started" | "task_progress" | "task_updated" | "task_notification") => {
            project_task_event(store, key, ev);
        }
        Some(hook_sub @ ("hook_started" | "hook_progress" | "hook_response")) => {
            store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({
                        "lastHookEvent": {
                            "subtype": hook_sub,
                            "hookName": ev["hook_name"],
                            "hookEvent": ev["hook_event"],
                            "output": ev["output"],
                            "exitCode": ev["exit_code"],
                        }
                    }),
                },
            );
        }
        _ => {}
    }
}

fn project_permission_denied(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    let raw_msg = ev["message"]
        .as_str()
        .or_else(|| ev["decision_reason"].as_str())
        .unwrap_or("Permission denied");
    let clean_msg = raw_msg.split(" IMPORTANT:").next().unwrap_or(raw_msg).trim();
    let tool_name = ev["tool_name"].as_str().filter(|s| !s.is_empty());
    let tool_use_id = ev["tool_use_id"].as_str().filter(|s| !s.is_empty());
    let blocked_path = ev["blocked_path"].as_str().filter(|s| !s.is_empty());

    if let (Some(tid), Some(snapshot)) = (tool_use_id, store.snapshot(key)) {
        if let Some((msg_id, mut tool)) = find_tool_by_id(&snapshot.messages, tid) {
            tool.status = "REJECTED".to_owned();
            if tool.output.is_empty() && !clean_msg.is_empty() {
                tool.output = clean_msg.to_owned();
            }
            let obj = ensure_meta_object(&mut tool.meta);
            obj.insert("permissionDenied".to_owned(), json!(true));
            if let Some(path) = blocked_path {
                obj.insert("blockedPath".to_owned(), json!(path));
            }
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

    store.apply_delta(
        key,
        SessionDelta::NativeExtPatched {
            patch: json!({
                "permissionDenied": true,
                "errorCategory": "permission_denied",
                "lastPermissionDenied": {
                    "message": clean_msg,
                    "toolName": tool_name,
                    "toolUseId": tool_use_id,
                    "blockedPath": blocked_path,
                }
            }),
        },
    );

    if !clean_msg.is_empty() {
        let id = ev["uuid"]
            .as_str()
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| format!("perm-denied-{}", tool_use_id.unwrap_or("notice")));
        store.apply_delta(
            key,
            SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id,
                    role: "system".to_owned(),
                    text: clean_msg.to_owned(),
                    thought: None,
                    tool_calls: Vec::new(),
                    turn_id: None,
                    streaming: false,
                    meta: json!({
                        "itemType": "permission_denied",
                        "toolName": tool_name,
                        "toolUseId": tool_use_id,
                        "blockedPath": blocked_path,
                    }),
                    updated_at_ms: now_ms(),
                    blocks: Vec::new(),
                    content_rev: 0,
                },
            },
        );
    }
}

fn project_command_lifecycle(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    let state = ev["state"].as_str().unwrap_or("unknown");
    let uuid = ev["command_uuid"]
        .as_str()
        .or_else(|| ev["uuid"].as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("cmd");
    let command = ev["command"]
        .as_str()
        .or_else(|| ev["command_name"].as_str())
        .or_else(|| ev["name"].as_str())
        .filter(|s| !s.is_empty());
    let args = ev["args"].as_str().filter(|s| !s.is_empty());
    let output = ev["output"]
        .as_str()
        .or_else(|| ev["message"].as_str())
        .filter(|s| !s.is_empty());
    let ts = now_ms();

    // A native started lifecycle marks which user prompt actually owns the
    // run. In priority steering the previous prompt is cancelled before this.
    if state == "started" && command.is_none() && ev["parent_tool_use_id"].is_null()
        && store.inspect_snapshot(key, |s| s.native_ext["commandsByUuid"][uuid]["state"] == "queued").unwrap_or(false) {
        store.apply_delta(key, SessionDelta::RunStateChanged { run_state: RunState {
            phase: RunPhase::Running, active_turn_id: Some(uuid.to_owned()), ..RunState::default()
        }});
    }
    let entry = json!({
        "commandUuid": uuid,
        "state": state,
        "command": command,
        "args": args,
        "output": output,
        "updatedAtMs": ts,
    });
    let queue_entry = if state == "queued" {
        json!({
            "id": uuid,
            "command": command,
            "args": args,
            "state": state,
            "updatedAtMs": ts,
        })
    } else {
        Value::Null
    };
    store.apply_delta(
        key,
        SessionDelta::NativeExtPatched {
            patch: json!({
                "commandLifecycle": entry,
                "commandsByUuid": { uuid: entry },
                "queuedMessages": { uuid: queue_entry },
            }),
        },
    );

    if let Some(cmd_name) = command {
        if cmd_name.starts_with('/') || output.is_some() {
            let text = match (output, args) {
                (Some(out), _) => out.to_owned(),
                (None, Some(a)) => format!("{cmd_name} {a} ({state})"),
                (None, None) => format!("{cmd_name} ({state})"),
            };
            store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id: format!("cmd-{uuid}"),
                        role: "system".to_owned(),
                        text,
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: None,
                        streaming: matches!(state, "queued" | "started"),
                        meta: json!({
                            "itemType": "command_lifecycle",
                            "commandUuid": uuid,
                            "command": cmd_name,
                            "args": args,
                            "state": state,
                        }),
                        updated_at_ms: ts,
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
        }
    }
}

fn project_control_request(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    let Some(request_id) = ev["request_id"].as_str().filter(|s| !s.is_empty()) else {
        return;
    };
    let req = &ev["request"];
    let kind = req["subtype"]
        .as_str()
        .unwrap_or("control_request")
        .to_owned();
    let title = req["tool_name"]
        .as_str()
        .or_else(|| req["title"].as_str())
        .unwrap_or(&kind)
        .to_owned();
    let preview = [
        req["input"]["command"].as_str(), req["input"]["file_path"].as_str(), req["input"]["path"].as_str(),
        req["decision_reason"].as_str(), req["blocked_path"].as_str(), req["description"].as_str(),
    ].into_iter().flatten().next().map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned);
    let option = |id: &str, label: &str, kind: &str| ApprovalOption {
        id: id.to_owned(), label: label.to_owned(), kind: Some(kind.to_owned()),
    };
    let mut options = Vec::new();
    if kind == "can_use_tool" && title == "ExitPlanMode" {
        options.push(option("plan:acceptEdits", "Approve plan and accept edits", "allow_once"));
        options.push(option("plan:default", "Approve plan and review edits", "allow_once"));
        options.push(option("keep_planning", "Keep planning", "reject_once"));
    } else if kind == "can_use_tool" && title != "AskUserQuestion" {
        options.push(option("allow", "Allow", "allow_once"));
        if let Some(arr)=req["permission_suggestions"].as_array(){
            for (idx,suggestion) in arr.iter().enumerate().filter(|(_,v)|v.is_object()){
                // Preserve the original first-suggestion wire ID; expose every additional native suggestion separately.
                let id=if idx==0 {"alwaysAllow".to_owned()} else {format!("suggestion:{idx}")};
                let label=if idx==0 {"Always allow".to_owned()}else{suggestion["description"].as_str().map(str::to_owned).unwrap_or_else(||format!("Apply permission suggestion {}",idx+1))};
                options.push(option(&id,&label,"allow_always"));
            }
        }
        options.push(option("deny", "Deny", "reject_once"));
    } else if kind != "can_use_tool" {
        if let Some(arr) = req["options"].as_array() {
            for item in arr {
                if let Some(opt_id) = item["id"].as_str().or_else(|| item["optionId"].as_str()).filter(|s| !s.is_empty()) {
                    let label = item["label"].as_str().or_else(|| item["name"].as_str()).unwrap_or(opt_id);
                    let opt_kind = item["kind"].as_str().unwrap_or("custom");
                    options.push(option(opt_id, label, opt_kind));
                }
            }
        }
        if options.is_empty() && kind.to_ascii_lowercase().contains("elicitation") {
            options.push(option("accept", "Accept", "allow_once"));
            options.push(option("decline", "Decline", "reject_once"));
        }
    }
    store.apply_delta(
        key,
        SessionDelta::ApprovalAdded {
            approval: ApprovalItem {
                request_id: request_id.to_owned(),
                title,
                kind,
                preview,
                options,
                payload: if req["tool_name"] == "AskUserQuestion" { let mut raw=req.clone();raw["presentation"]=super::super::question_intent::question_presentation(&req["input"]);raw } else { req.clone() },
            },
        },
    );
}

fn project_control_response(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    let resp = &ev["response"];
    if resp["subtype"].as_str() != Some("success") {
        return;
    }
    let body = &resp["response"];
    if !body.is_object() {
        return;
    }
    let source = if body["applied"].is_object() {
        &body["applied"]
    } else {
        body
    };
    let options = build_config_options(store, key, source);
    if !options.is_empty() {
        store.apply_delta(
            key,
            SessionDelta::ConfigUpdated {
                config_options: options,
            },
        );
    }
    if let (Some(total), Some(max)) = (
        body["totalTokens"].as_u64(),
        body["maxTokens"].as_u64().filter(|m| *m > 0),
    ) {
        let pct = body["percentage"]
            .as_f64()
            .map(|p| p as f32)
            .unwrap_or_else(|| (total as f32 / max as f32) * 100.0);
        store.apply_delta(
            key,
            SessionDelta::ContextUpdated {
                context_state: ContextWindowState {
                    used_tokens: total,
                    max_tokens: max,
                    percent: Some(pct),
                    ..Default::default()
                },
            },
        );
    }
}

fn project_rate_limit(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    // The generation-bound event is a refresh hint, not an account quota
    // receipt. It may carry windows from a CLI process using an old login.
    if !compute_quota_groups(None, Some(ev)).is_empty() {
        store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({"rateLimit": ev}) });
    }
}

fn project_result(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    let is_error = ev["is_error"].as_bool().unwrap_or(false);
    let snap = store.snapshot(key);
    let (next_usage, updated_msg, next_ctx) =
        usage_sample::project_result_telemetry(snap.as_ref(), ev, store.store.pricing_service());
    if let Some(message) = updated_msg {
        store.apply_delta(key, SessionDelta::MessageUpsert { message });
    }
    if let Some(usage) = next_usage {
        store.apply_delta(key, SessionDelta::UsageUpdated { usage });
    }
    if let Some(context_state) = next_ctx {
        store.apply_delta(key, SessionDelta::ContextUpdated { context_state });
    }
    let options = build_config_options(store, key, ev);
    if !options.is_empty() {
        store.apply_delta(
            key,
            SessionDelta::ConfigUpdated {
                config_options: options,
            },
        );
    }
    // A delayed result for the old, interrupted prompt cannot settle a newer
    // native started prompt. Results without a native UUID keep legacy behavior.
    if snap.as_ref().and_then(|s| s.run_state.active_turn_id.as_deref()).is_some_and(|active| {
        let ids = ev["user_message_uuids"].as_array();
        if let Some(ids) = ids.filter(|ids| !ids.is_empty()) {
            !ids.iter().any(|id| id.as_str() == Some(active))
        } else { ev["user_message_uuid"].as_str().is_some_and(|id| id != active) }
    }) { return; }
    let run_state = if is_error && ev["terminal_reason"] == "aborted_streaming" {
        RunState::default()
    } else if is_error {
        let errors_joined = ev["errors"]
            .as_array()
            .map(|arr| {
                arr.iter()
                    .filter_map(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .collect::<Vec<_>>()
                    .join("\n")
            })
            .filter(|s| !s.is_empty());
        let msg = errors_joined
            .or_else(|| ev["result"].as_str().filter(|s| !s.is_empty()).map(str::to_owned))
            .or_else(|| ev["subtype"].as_str().filter(|s| !s.is_empty()).map(str::to_owned))
            .unwrap_or_else(|| "Claude error".to_owned());
        let api_status = ev["api_error_status"].as_u64();
        let (category, title) = classify_claude_error(
            ev["error"].as_str(),
            ev["subtype"].as_str(),
            &msg,
            api_status,
        );
        let mut ext = json!({
            "errorCategory": category,
            "lastError": {
                "category": category,
                "title": title,
                "message": msg,
                "apiStatus": api_status,
                "subtype": ev["subtype"],
            }
        });
        if category == "auth" {
            ext["needsLogin"] = json!(true);
        }
        if category == "billing" {
            ext["billingError"] = json!(true);
        }
        if category == "permission_denied" {
            ext["permissionDenied"] = json!(true);
        }
        if let Some(earlier) = ev["earlier_results"].as_array().filter(|a| !a.is_empty()) {
            ext["earlierResults"] = Value::Array(earlier.clone());
        }
        store.apply_delta(key, SessionDelta::NativeExtPatched { patch: ext });
        RunState {
            phase: RunPhase::Error,
            active_turn_id: None,
            status_text: Some(title.to_owned()),
            error: Some(msg),
        }
    } else {
        if let Some(earlier) = ev["earlier_results"].as_array().filter(|a| !a.is_empty()) {
            store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "earlierResults": earlier }),
                },
            );
        }
        RunState::default()
    };
    store.apply_delta(key, SessionDelta::RunStateChanged { run_state });
}

#[path = "claude_message_events.rs"]
mod live;
#[path = "claude_tool_diff.rs"]
mod tool_diff;
#[path = "claude_retry.rs"]
mod retry;
#[path = "claude_config_projection.rs"]
mod config_projection;
#[path = "claude_plan_projection.rs"]
mod plan_projection;
pub(crate) use plan_projection::recover_legacy_plans;
use config_projection::build_config_options;
pub(crate) use config_projection::{native_claude_model,native_claude_efforts};
use live::*;

pub(crate) fn upsert_config_option(options: &mut Vec<ConfigOption>, next: ConfigOption) {
    if let Some(existing) = options.iter_mut().find(|o| o.id == next.id) {
        let prev_choices = std::mem::take(&mut existing.choices);
        *existing = next;
        if existing.choices.is_empty() && !prev_choices.is_empty() {
            existing.choices = prev_choices;
        }
    } else {
        options.push(next);
    }
}

/// Computes Claude 5-hour and 7-day plan quota groups (including model-scoped weekly shares),
/// Live-event grammar is only used to recognize observations; account receipts come from get_usage.
pub(crate) fn compute_quota_groups(usage: Option<&Value>, live_rate_limit: Option<&Value>) -> Vec<Value> {
    let live = live_rate_limit.and_then(|v| v.get("rate_limit_info").or_else(|| v.get("rateLimitInfo")));
    let rl = usage.and_then(|u| u.get("rate_limits")).filter(|v| v.is_object());
    let observed = |field: &str, label| {
        let live_window = |w: &Value| {
            let used = observed_quota_ratio(&w["utilization"], 1.0)?;
            Some(quota_window(label, used, w["resetsAt"].as_i64().map(iso_utc)))
        };
        live.and_then(|info| live_window(&info["unifiedWindows"][field]).or_else(|| {
            (info["rateLimitType"].as_str() == Some(field)).then(|| live_window(info)).flatten()
        })).or_else(|| {
            let w = rl?.get(field)?;
            let used = observed_quota_ratio(&w["utilization"], 100.0)?;
            Some(quota_window(label, used, w["resets_at"].as_str().map(str::to_owned)))
        })
    };
    let five = observed("five_hour", "5h");
    let week = observed("seven_day", "7d");

    let mut scoped: Vec<(String, f64, Option<String>)> = Vec::new();
    let mut seen = std::collections::HashSet::new();
    let mut push_scoped = |name: &str, used: f64, resets_at: Option<String>| {
        let key = name.to_ascii_lowercase();
        if !name.is_empty() && seen.insert(key) {
            scoped.push((name.to_owned(), used, resets_at));
        }
    };
    if let Some(rl) = rl {
        if let Some(limits) = rl["limits"].as_array() {
            for e in limits {
                if e["kind"].as_str() == Some("weekly_scoped") {
                    if let (Some(name), Some(used)) = (e["scope"]["model"]["display_name"].as_str(), observed_quota_ratio(&e["percent"], 100.0)) {
                        push_scoped(
                            name,
                            used,
                            e["resets_at"].as_str().map(str::to_owned),
                        );
                    }
                }
            }
        }
        if let Some(model_scoped) = rl["model_scoped"].as_array() {
            for s in model_scoped {
                if let (Some(name), Some(used)) = (s["display_name"].as_str(), observed_quota_ratio(&s["utilization"], 100.0)) {
                    push_scoped(
                        name,
                        used,
                        s["resets_at"].as_str().map(str::to_owned),
                    );
                }
            }
        }
        for (field, label) in [("seven_day_opus", "Opus"), ("seven_day_sonnet", "Sonnet")] {
            if let Some((w, used)) = rl.get(field).and_then(|w| Some((w, observed_quota_ratio(&w["utilization"], 100.0)?))) {
                push_scoped(
                    label,
                    used,
                    w["resets_at"].as_str().map(str::to_owned),
                );
            }
        }
    }

    if five.is_none() && week.is_none() && scoped.is_empty() {
        return Vec::new();
    }

    let mut groups = vec![json!({
        "id": "all",
        "title": "All models",
        "fiveHour": five,
        "weekly": week.iter().cloned().collect::<Vec<_>>(),
    })];
    for (name, used, resets_at) in scoped {
        let mut weekly = vec![quota_window("7d", used, resets_at)];
        if let Some(mut all_week) = week.clone() {
            all_week["label"] = json!("7d all");
            weekly.push(all_week);
        }
        groups.push(json!({
            "id": format!("model:{}", name.to_ascii_lowercase()),
            "title": name,
            "fiveHour": five,
            "weekly": weekly,
        }));
    }
    groups
}

pub(crate) fn usage_with_quota_groups(mut usage: Value) -> Option<Value> {
    if !usage.is_object() { return None; }
    let groups = compute_quota_groups(Some(&usage), None);
    usage["quotaGroups"] = json!(groups);
    Some(usage)
}

fn observed_quota_ratio(value: &Value, scale: f64) -> Option<f64> {
    let observed = value.as_f64()?;
    (0.0..=scale).contains(&observed).then_some(observed / scale)
}

fn quota_window(label: &str, used: f64, resets_at: Option<String>) -> Value {
    let remaining = (1.0 - used).clamp(0.0, 1.0);
    json!({
        "label": label,
        "remaining": remaining,
        "usedPercent": (1.0 - remaining) * 100.0,
        "resetIso": resets_at,
        "resetsAt": resets_at,
    })
}

fn iso_utc(epoch_seconds: i64) -> String {
    chrono::DateTime::from_timestamp(epoch_seconds, 0)
        .map(|dt| dt.format("%Y-%m-%dT%H:%M:%SZ").to_string())
        .unwrap_or_default()
}

fn classify_claude_error(
    error_code: Option<&str>,
    subtype: Option<&str>,
    text: &str,
    api_status: Option<u64>,
) -> (&'static str, &'static str) {
    let lower = text.to_ascii_lowercase();
    if error_code == Some("authentication_failed")
        || api_status == Some(401)
        || lower.contains("/login")
        || lower.contains("not logged in")
        || lower.contains("authentication_error")
        || lower.contains("failed to authenticate")
        || lower.contains("oauth")
        || lower.contains("invalid api key")
        || lower.contains("invalid x-api-key")
    {
        return ("auth", "Sign-in Required");
    }
    if error_code == Some("billing_error")
        || api_status == Some(402)
        || lower.contains("credit balance")
        || lower.contains("insufficient")
        || lower.contains("billing")
        || lower.contains("payment required")
        || lower.contains("spending limit")
    {
        return ("billing", "Billing Error");
    }
    if error_code == Some("permission_denied")
        || api_status == Some(403)
        || lower.contains("permission_denied")
        || lower.contains("permission denied")
    {
        return ("permission_denied", "Permission Denied");
    }
    if error_code == Some("rate_limit")
        || api_status == Some(429)
        || lower.contains("rate_limit")
        || lower.contains("rate limit")
        || lower.contains("too many requests")
        || lower.contains("overloaded")
    {
        return ("rate_limit", "Usage Limit Reached");
    }
    if subtype == Some("error_max_turns") {
        return ("max_turns", "Turn Limit Reached");
    }
    ("error", "Claude Error")
}

fn extract_parent_tool_use_id(ev: &Value) -> Option<&str> {
    ev["parent_tool_use_id"]
        .as_str()
        .or_else(|| ev["parentToolUseId"].as_str())
        .filter(|s| !s.is_empty())
}

fn ensure_meta_object(meta: &mut Value) -> &mut Map<String, Value> {
    if !meta.is_object() {
        *meta = json!({});
    }
    meta.as_object_mut().unwrap()
}

fn attach_parent_meta(meta: &mut Value, parent_id: Option<&str>) {
    let Some(pid) = parent_id else {
        return;
    };
    let obj = ensure_meta_object(meta);
    obj.insert("parent_tool_use_id".to_owned(), json!(pid));
    obj.insert("parentToolUseId".to_owned(), json!(pid));
}

fn attach_parent_to_message(store: &ClaudeEventStore<'_>, key: &SessionKey, msg_id: &str, parent_id: &str) {
    let Some(snap) = store.snapshot(key) else {
        return;
    };
    let Some(mut msg) = snap.messages.into_iter().find(|m| m.id == msg_id) else {
        return;
    };
    if msg.meta.get("parent_tool_use_id").and_then(Value::as_str) == Some(parent_id) {
        return;
    }
    attach_parent_meta(&mut msg.meta, Some(parent_id));
    store.apply_delta(key, SessionDelta::MessageUpsert { message: msg });
}

fn find_tool_by_id(messages: &[SessionMessage], tool_id: &str) -> Option<(String, ToolRecord)> {
    messages.iter().rev().find_map(|m| {
        m.tool_calls
            .iter()
            .find(|t| t.id == tool_id)
            .map(|t| (m.id.clone(), t.clone()))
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

fn extract_user_text(content: &Value) -> String {
    if let Some(s) = content.as_str() {
        return s.trim().to_owned();
    }
    if let Some(arr) = content.as_array() {
        return arr
            .iter()
            .filter(|b| b["type"].as_str() == Some("text"))
            .filter_map(|b| b["text"].as_str())
            .collect::<Vec<_>>()
            .join("\n")
            .trim()
            .to_owned();
    }
    String::new()
}

fn extract_native_attachments(store:&ClaudeEventStore<'_>,key:&SessionKey,content:&Value)->Vec<Value>{
    let Some(arr)=content.as_array() else{return Vec::new();};
    let current=store.owner.is_none()||store.inspect_snapshot(key,|_|()).is_some();
    arr.iter().filter_map(|b| {
        let kind=b["type"].as_str()?;
        if !matches!(kind,"image"|"document"|"audio"){return None;}
        let source=&b["source"];
        let mut descriptor=json!({"type":kind,"mediaType":source["media_type"],"title":b["title"]});
        if current&&source["type"]=="base64"{
            if let Some((id,size))=source["data"].as_str().and_then(|data|crate::services::attachment_resources::capture_preview(store.store,key,data)){
                descriptor["resourceId"]=json!(id);
                descriptor["size"]=json!(size);
            }
        }
        Some(descriptor)
    }).take(32).collect()
}

fn strip_local_command_tags(raw: &str) -> String {
    raw.replace("<local-command-stdout>", "")
        .replace("</local-command-stdout>", "")
        .replace("<local-command-stderr>", "")
        .replace("</local-command-stderr>", "")
        .trim()
        .to_owned()
}

#[cfg(test)]
#[path = "claude_projection_tests.rs"]
mod tests;

fn parse_claude_slash_commands(value: &Value) -> Vec<crate::session_runtime::types::SlashCommand> {
    let Some(items) = value.as_array() else {
        return Vec::new();
    };
    items
        .iter()
        .filter_map(|item| {
            if let Some(raw) = item.as_str() {
                let name = raw.trim().trim_start_matches('/');
                if name.is_empty() {
                    return None;
                }
                return Some(crate::session_runtime::types::SlashCommand {
                    name: name.to_owned(),
                    description: String::new(),
                    argument_hint: None,
                    source: Some("claude".to_owned()),
                });
            }
            let obj = item.as_object()?;
            let name = obj
                .get("name")
                .and_then(Value::as_str)?
                .trim()
                .trim_start_matches('/');
            if name.is_empty() {
                return None;
            }
            let description = obj
                .get("description")
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_owned();
            let argument_hint = obj
                .get("argumentHint")
                .or_else(|| obj.get("argument_hint"))
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            let source = obj
                .get("source")
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .or_else(|| Some("claude".to_owned()));
            Some(crate::session_runtime::types::SlashCommand {
                name: name.to_owned(),
                description,
                argument_hint,
                source,
            })
        })
        .collect()
}
