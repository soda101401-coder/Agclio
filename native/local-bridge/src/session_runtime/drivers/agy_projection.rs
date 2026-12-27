//! Projections from AGY Hub native protobuf JSON (`CascadeTrajectorySummary`,
//! `GetCascadeTrajectoryStepsResponse`, `StreamAgentStateUpdatesResponse`) and
//! legacy synthetic AGY events into `SessionStore`.

use crate::session_runtime::{
    store::SessionStore,
    types::{
        ApprovalItem, ApprovalOption, ContextWindowState, ProviderId, RunPhase, RunState, SessionDelta, SessionKey,
        SessionMessage, SessionSnapshot, SessionSummary, ToolRecord, UsageSummary, now_ms,
    },
};
use serde_json::{Value, json};

/// Parses a proto3 `google.protobuf.Timestamp` (either RFC 3339 string or `{seconds, nanos}`).
pub(crate) fn parse_timestamp_ms(val: &Value) -> Option<i64> {
    if let Some(s) = val.as_str().map(str::trim).filter(|s| !s.is_empty()) {
        if let Ok(dt) = chrono::DateTime::parse_from_rfc3339(s) {
            return Some(dt.timestamp_millis());
        }
    }
    let obj = val.as_object()?;
    let secs = obj.get("seconds").and_then(|v| {
        v.as_i64()
            .or_else(|| v.as_str().and_then(|s| s.parse::<i64>().ok()))
    })?;
    let nanos = obj
        .get("nanos")
        .and_then(|v| {
            v.as_i64()
                .or_else(|| v.as_str().and_then(|s| s.parse::<i64>().ok()))
        })
        .unwrap_or(0);
    Some(secs.saturating_mul(1000).saturating_add(nanos / 1_000_000))
}

pub(crate) fn parse_run_phase(status: Option<&str>, has_waiting: bool) -> RunPhase {
    if has_waiting {
        return RunPhase::WaitingApproval;
    }
    match status.unwrap_or("") {
        "CASCADE_RUN_STATUS_RUNNING" | "CASCADE_RUN_STATUS_BUSY" => RunPhase::Running,
        "CASCADE_RUN_STATUS_CANCELING" => RunPhase::Cancelling,
        _ => RunPhase::Idle,
    }
}

/// Maps `GetAllCascadeTrajectories` (`trajectorySummaries`) or `JetboxSubscribeToSummaries`
/// (`updates`) response into unified `SessionSummary` rows.
pub(crate) fn project_summaries(profile: &str, response: &Value) -> Vec<SessionSummary> {
    let map = response["trajectorySummaries"]
        .as_object()
        .or_else(|| response["updates"].as_object());
    let Some(map) = map else {
        return Vec::new();
    };
    let mut rows = Vec::with_capacity(map.len());
    for (cid, summary_obj) in map {
        if summary_obj["killed"].as_bool() == Some(true)
            && summary_obj["status"].as_str().unwrap_or("") == "CASCADE_RUN_STATUS_UNSPECIFIED"
        {
            continue;
        }
        let Ok(key) = SessionKey::validated(profile, ProviderId::Agy, cid) else {
            continue;
        };
        let annotations = &summary_obj["annotations"];
        let ann_title = annotations["title"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty());
        let raw_summary = summary_obj["summary"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty());
        let step_count = summary_obj["stepCount"].as_u64().unwrap_or(0);
        if ann_title.is_none() && raw_summary.is_none() && step_count == 0 {
            continue;
        }
        let title = ann_title
            .or(raw_summary)
            .unwrap_or("Conversation")
            .to_owned();
        let cwd = summary_obj["trajectoryMetadata"]["workspaceUris"]
            .as_array()
            .and_then(|a| a.first())
            .and_then(Value::as_str)
            .or_else(|| {
                summary_obj["workspaces"]
                    .as_array()
                    .and_then(|a| a.first())
                    .and_then(|w| w["workspaceFolderAbsoluteUri"].as_str())
            })
            .filter(|s| !s.is_empty())
            .map(|u| u.strip_prefix("file://").unwrap_or(u).to_owned());
        let updated_at_ms = parse_timestamp_ms(&summary_obj["lastModifiedTime"])
            .or_else(|| parse_timestamp_ms(&summary_obj["createdTime"]))
            .unwrap_or_else(now_ms);
        let waiting_steps = summary_obj["waitingSteps"]
            .as_array()
            .map(|a| a.len())
            .unwrap_or(0);
        let phase = parse_run_phase(summary_obj["status"].as_str(), waiting_steps > 0);
        let status_code = match phase { RunPhase::Running => "AGY_STATUS_RUNNING", RunPhase::WaitingApproval => "AGY_STATUS_WAITING_APPROVAL", RunPhase::Cancelling => "AGY_STATUS_CANCELING", _ => "AGY_STATUS_IDLE" };
        let native_ext = json!({
            "stepCount": step_count, "trajectoryId": summary_obj["trajectoryId"], "runStatus": summary_obj["status"],
            "statusCode": status_code, "titleKey": (ann_title.is_none() && raw_summary.is_none()).then_some("session.default_title"),
            "archived": annotations["archived"].as_bool().unwrap_or(false),
            "pinned": annotations["pinned"].as_bool().unwrap_or(false),
            "markedAsUnread": annotations["markedAsUnread"].as_bool().unwrap_or(false),
            "waitingStepCount": waiting_steps,
            "cloud": summary_obj["cloud"].as_bool().unwrap_or(false),
            "notFullyIdle": summary_obj["notFullyIdle"].as_bool().unwrap_or(false),
            "parentConversationId": summary_obj["trajectoryMetadata"]["parentConversationId"],
            "annotations": annotations,
        });
        rows.push(SessionSummary {
            key,
            title,
            cwd,
            updated_at_ms,
            phase,
            native_ext,
            pending_approval_count: 0,
            canonical_meta: Default::default(),
        });
    }
    rows.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
    rows
}

/// Projects `GetCascadeTrajectoryStepsResponse` (`steps: [...]`) into a `SessionSnapshot`.
pub(crate) fn snapshot_from_steps(
    key: &SessionKey,
    steps: &[Value],
    existing: Option<&SessionSnapshot>,
) -> SessionSnapshot {
    let mut snapshot = existing
        .cloned()
        .unwrap_or_else(|| SessionSnapshot::empty(key.clone()));
    snapshot.messages.clear();
    snapshot.pending_approvals.clear();
    let trajectory_id = snapshot.native_ext["trajectoryId"]
        .as_str()
        .unwrap_or("")
        .to_owned();
    let mut active_assistant_idx: Option<usize> = None;

    for (idx, step) in steps.iter().enumerate() {
        apply_step_to_snapshot(
            &mut snapshot,
            &mut active_assistant_idx,
            idx,
            step,
            &key.conversation_id,
            &trajectory_id,
        );
    }

    if !snapshot.native_ext.is_object() {
        snapshot.native_ext = json!({});
    }
    snapshot.native_ext["stepCount"] = json!(steps.len());

    if !snapshot.pending_approvals.is_empty() {
        snapshot.run_state.phase = RunPhase::WaitingApproval;
    }
    snapshot.updated_at_ms = now_ms();
    snapshot
}

fn apply_step_to_snapshot(
    snapshot: &mut SessionSnapshot,
    active_assistant_idx: &mut Option<usize>,
    step_idx: usize,
    step: &Value,
    cascade_id: &str,
    trajectory_id: &str,
) {
    let step_type = step["type"].as_str().unwrap_or("");
    let step_status = step["status"].as_str().unwrap_or("");

    if step_type == "CORTEX_STEP_TYPE_USER_INPUT" || step.get("userInput").is_some() {
        let text = extract_user_input_text(&step["userInput"]);
        let tags = step["userInput"]["tags"].clone();
        let client_msg_id = step["userInput"]["clientMessageId"].as_str();
        snapshot.messages.push(SessionMessage {
            id: format!("step:{step_idx}"),
            role: "user".to_owned(),
            text,
            thought: None,
            tool_calls: Vec::new(),
            turn_id: Some(format!("turn:{step_idx}")),
            streaming: false,
            meta: json!({
                "stepIndex": step_idx,
                "tags": tags,
                "clientMessageId": client_msg_id,
            }),
            updated_at_ms: now_ms(),
            blocks: Vec::new(),
            content_rev: 0,
        });
        *active_assistant_idx = None;
        return;
    }

    if step_type == "CORTEX_STEP_TYPE_PLANNER_RESPONSE" || step.get("plannerResponse").is_some() {
        let pr = &step["plannerResponse"];
        let text = pr["modifiedResponse"]
            .as_str()
            .filter(|s| !s.is_empty())
            .or_else(|| pr["response"].as_str())
            .unwrap_or("")
            .to_owned();
        let thought = pr["thinking"]
            .as_str()
            .filter(|s| !s.is_empty())
            .or_else(|| pr["rawThinking"].as_str().filter(|s| !s.is_empty()))
            .map(str::to_owned);
        let msg_id = pr["messageId"]
            .as_str()
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| format!("step:{step_idx}"));
        let streaming = matches!(
            step_status,
            "CORTEX_STEP_STATUS_RUNNING" | "CORTEX_STEP_STATUS_GENERATING"
        );
        if let Some(pos) = *active_assistant_idx {
            if let Some(msg) = snapshot.messages.get_mut(pos) {
                if !text.is_empty() {
                    if !msg.text.is_empty() {
                        msg.text.push('\n');
                    }
                    msg.text.push_str(&text);
                }
                if let Some(th) = thought {
                    msg.thought.get_or_insert_with(String::new).push_str(&th);
                }
                msg.streaming = streaming;
                msg.updated_at_ms = now_ms();
                return;
            }
        }
        snapshot.messages.push(SessionMessage {
            id: msg_id,
            role: "assistant".to_owned(),
            text,
            thought,
            tool_calls: Vec::new(),
            turn_id: Some(format!("step:{step_idx}")),
            streaming,
            meta: json!({ "stepIndex": step_idx }),
            updated_at_ms: now_ms(),
            blocks: Vec::new(),
            content_rev: 0,
        });
        *active_assistant_idx = Some(snapshot.messages.len() - 1);
        return;
    }

    if step_type == "CORTEX_STEP_TYPE_NOTIFY_USER" || step.get("notifyUser").is_some() {
        let text = step["notifyUser"]["notificationContent"]
            .as_str()
            .unwrap_or("")
            .to_owned();
        if !text.is_empty() {
            snapshot.messages.push(SessionMessage {
                id: format!("step:{step_idx}"),
                role: "assistant".to_owned(),
                text,
                thought: None,
                tool_calls: Vec::new(),
                turn_id: Some(format!("step:{step_idx}")),
                streaming: false,
                meta: json!({ "stepIndex": step_idx, "notifyUser": true }),
                updated_at_ms: now_ms(),
                blocks: Vec::new(),
                content_rev: 0,
            });
            *active_assistant_idx = Some(snapshot.messages.len() - 1);
        }
        return;
    }

    if step_type == "CORTEX_STEP_TYPE_ERROR_MESSAGE" || step.get("errorMessage").is_some() {
        let err_obj = step
            .get("errorMessage")
            .and_then(|e| e.get("error"))
            .or_else(|| step.get("error"));
        if let Some(msg) = err_obj.and_then(|e| {
            e["userErrorMessage"]
                .as_str()
                .filter(|s| !s.is_empty())
                .or_else(|| e["shortError"].as_str().filter(|s| !s.is_empty()))
                .or_else(|| e["fullError"].as_str().filter(|s| !s.is_empty()))
        }) {
            snapshot.run_state.error = Some(msg.to_owned());
        }
        return;
    }

    if let Some(tool) = tool_record_from_step(step_idx, step) {
        let pos = match *active_assistant_idx {
            Some(pos) if pos < snapshot.messages.len() => pos,
            _ => {
                snapshot.messages.push(SessionMessage {
                    id: format!("step:{step_idx}:turn"),
                    role: "assistant".to_owned(),
                    text: String::new(),
                    thought: None,
                    tool_calls: Vec::new(),
                    turn_id: Some(format!("step:{step_idx}")),
                    streaming: false,
                    meta: json!({ "stepIndex": step_idx }),
                    updated_at_ms: now_ms(),
                    blocks: Vec::new(),
                    content_rev: 0,
                });
                let new_pos = snapshot.messages.len() - 1;
                *active_assistant_idx = Some(new_pos);
                new_pos
            }
        };
        snapshot.messages[pos].tool_calls.push(tool);
    }

    if is_step_waiting_interaction(step) {
        let approval = approval_from_step(step_idx, step, cascade_id, trajectory_id);
        snapshot.pending_approvals.push(approval);
    }
}

pub(super) fn extract_user_input_text(user_input: &Value) -> String {
    if let Some(items) = user_input["items"].as_array() {
        let joined: String = items
            .iter()
            .filter_map(|i| i["text"].as_str())
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join("\n");
        if !joined.is_empty() {
            return joined;
        }
    }
    user_input["query"]
        .as_str()
        .or_else(|| user_input["userResponse"].as_str())
        .unwrap_or("")
        .to_owned()
}

fn map_step_status(status: &str) -> &'static str {
    match status {
        "CORTEX_STEP_STATUS_DONE" => "SUCCESS",
        "CORTEX_STEP_STATUS_ERROR" => "ERROR",
        "CORTEX_STEP_STATUS_CANCELED" | "CORTEX_STEP_STATUS_INTERRUPTED" => "CANCELED",
        "CORTEX_STEP_STATUS_WAITING" => "WAITING",
        "CORTEX_STEP_STATUS_PENDING" | "CORTEX_STEP_STATUS_QUEUED" => "PENDING",
        _ => "RUNNING",
    }
}

pub(super) fn tool_record_from_step(step_idx: usize, step: &Value) -> Option<ToolRecord> {
    let status = map_step_status(step["status"].as_str().unwrap_or("")).to_owned();
    if let Some(rc) = step.get("runCommand").filter(|v| v.is_object()) {
        let cmd = rc["commandLine"]
            .as_str()
            .filter(|s| !s.is_empty())
            .or_else(|| rc["proposedCommandLine"].as_str().filter(|s| !s.is_empty()))
            .or_else(|| rc["command"].as_str())
            .map(str::to_owned);
        let mut output = rc["stdout"].as_str().unwrap_or("").to_owned();
        if let Some(stderr) = rc["stderr"].as_str().filter(|s| !s.is_empty()) {
            if !output.is_empty() {
                output.push('\n');
            }
            output.push_str(stderr);
        }
        return Some(ToolRecord {
            id: format!("step:{step_idx}"),
            kind: "run_command".to_owned(),
            name: "run_command".to_owned(),
            status,
            command: cmd,
            output,
            exit_code: rc["exitCode"].as_i64().map(|v| v as i32),
            meta: json!({ "stepIndex": step_idx, "cwd": rc["cwd"] }),
        });
    }
    if let Some(mcp) = step.get("mcpTool").filter(|v| v.is_object()) {
        let name = mcp["toolCall"]["name"]
            .as_str()
            .or_else(|| mcp["serverName"].as_str())
            .unwrap_or("mcp_tool")
            .to_owned();
        return Some(ToolRecord {
            id: format!("step:{step_idx}"),
            kind: "mcp".to_owned(),
            name,
            status,
            command: None,
            output: mcp["resultString"].as_str().unwrap_or("").to_owned(),
            exit_code: None,
            meta: json!({ "stepIndex": step_idx, "serverName": mcp["serverName"] }),
        });
    }
    if let Some(aq) = step.get("askQuestion").filter(|v| v.is_object()) {
        return Some(ToolRecord {
            id: format!("step:{step_idx}"),
            kind: "ask_question".to_owned(),
            name: "ask_question".to_owned(),
            status,
            command: None,
            output: String::new(),
            exit_code: None,
            meta: json!({ "stepIndex": step_idx, "questions": aq["questions"] }),
        });
    }
    let step_type = step["type"].as_str().unwrap_or("");
    if matches!(
        step_type,
        "CORTEX_STEP_TYPE_CODE_ACTION"
            | "CORTEX_STEP_TYPE_VIEW_FILE"
            | "CORTEX_STEP_TYPE_GREP_SEARCH"
            | "CORTEX_STEP_TYPE_FIND"
            | "CORTEX_STEP_TYPE_LIST_DIRECTORY"
            | "CORTEX_STEP_TYPE_READ_URL_CONTENT"
            | "CORTEX_STEP_TYPE_SEARCH_WEB"
    ) {
        let name = step["metadata"]["toolCall"]["name"]
            .as_str()
            .unwrap_or(step_type)
            .to_owned();
        return Some(ToolRecord {
            id: format!("step:{step_idx}"),
            kind: step_type.to_ascii_lowercase(),
            name,
            status,
            command: None,
            output: step["metadata"]["toolSummary"]
                .as_str()
                .unwrap_or("")
                .to_owned(),
            exit_code: None,
            meta: json!({ "stepIndex": step_idx }),
        });
    }
    None
}

fn is_step_waiting_interaction(step: &Value) -> bool {
    let status = step["status"].as_str().unwrap_or("");
    let terminal = matches!(
        status,
        "CORTEX_STEP_STATUS_DONE"
            | "CORTEX_STEP_STATUS_CANCELED"
            | "CORTEX_STEP_STATUS_ERROR"
            | "CORTEX_STEP_STATUS_INTERRUPTED"
    );
    if terminal {
        return false;
    }
    status == "CORTEX_STEP_STATUS_WAITING"
        || step
            .get("requestedInteraction")
            .is_some_and(|v| v.is_object() && !v.as_object().unwrap().is_empty())
        || step["type"].as_str() == Some("CORTEX_STEP_TYPE_ASK_QUESTION")
}

fn resolve_interaction_type(step: &Value) -> &'static str {
    if let Some(ri) = step.get("requestedInteraction").and_then(Value::as_object) {
        for (field, kind) in [
            ("askQuestion", "ask_question"),
            ("runCommand", "run_command"),
            ("sendCommandInput", "send_command_input"),
            ("filePermission", "file_permission"),
            ("permission", "permission"),
            ("mcp", "mcp"),
            ("approvalInteraction", "approval_interaction"),
            ("readUrlContent", "read_url_content"),
            ("elicitation", "elicitation"),
            ("deploy", "deploy"),
            ("browserAction", "browser_action"),
            ("openBrowserUrl", "open_browser_url"),
            ("executeBrowserJavascript", "execute_browser_javascript"),
            ("captureBrowserScreenshot", "capture_browser_screenshot"),
            ("clickBrowserPixel", "click_browser_pixel"),
            ("openBrowserSetup", "open_browser_setup"),
            ("confirmBrowserSetup", "confirm_browser_setup"),
        ] {
            if ri.contains_key(field) {
                return kind;
            }
        }
    }
    if step.get("askQuestion").is_some() {
        "ask_question"
    } else if step.get("runCommand").is_some() {
        "run_command"
    } else if step.get("mcpTool").is_some() {
        "mcp"
    } else if step.get("readUrlContent").is_some() {
        "read_url_content"
    } else {
        "permission"
    }
}

fn approval_from_step(
    step_idx: usize,
    step: &Value,
    cascade_id: &str,
    trajectory_id: &str,
) -> ApprovalItem {
    let kind = resolve_interaction_type(step);
    let ri = &step["requestedInteraction"];
    let title = ri["permission"]["actionDescription"]
        .as_str()
        .filter(|s| !s.is_empty())
        .or_else(|| {
            ri["filePermission"]["absolutePathUri"]
                .as_str()
                .filter(|s| !s.is_empty())
        })
        .or_else(|| {
            ri["elicitation"]["message"]
                .as_str()
                .filter(|s| !s.is_empty())
        })
        .or_else(|| {
            step["runCommand"]["proposedCommandLine"]
                .as_str()
                .filter(|s| !s.is_empty())
        })
        .or_else(|| {
            step["runCommand"]["commandLine"]
                .as_str()
                .filter(|s| !s.is_empty())
        })
        .or_else(|| {
            step["metadata"]["toolSummary"]
                .as_str()
                .filter(|s| !s.is_empty())
        })
        .unwrap_or("Approval")
        .to_owned();
    let mut options=Vec::new();
    if !matches!(kind,"ask_question"|"elicitation"){
        let permission=&ri["permission"];
        let scopes=super::interactions::offered_permission_scopes(permission);
        if let Some(scopes)=scopes {
            for scope in scopes {options.push(ApprovalOption{id:format!("scope:{scope}"),label:scope.trim_start_matches("PERMISSION_SCOPE_").to_ascii_lowercase(),kind:Some(if scope=="PERMISSION_SCOPE_ONCE"{"allow_once"}else{"allow_always"}.into())});}
        }else{options.push(ApprovalOption{id:"allow".into(),label:"Allow".into(),kind:Some("allow_once".into())});}
        options.push(ApprovalOption{id:"deny".into(),label:"Deny".into(),kind:Some("reject_once".into())});
    }
    ApprovalItem {
        request_id: format!("step:{step_idx}"),
        kind: kind.to_owned(),
        title,
        preview: None,
        options,
        payload: json!({
            "cascadeId": cascade_id,
            "trajectoryId": trajectory_id,
            "stepIndex": step_idx,
            "interactionType": kind,
            "proposedCommandLine": step["runCommand"]["proposedCommandLine"].as_str().or_else(||step["runCommand"]["commandLine"].as_str()),
            "requestedInteraction": ri,
        }),
    }
}

/// Projects either a native `StreamAgentStateUpdatesResponse` (`{ "update": ... }`)
/// / `AgentStateUpdate` OR a legacy synthetic AGY event into `SessionStore`.
/// Returns an optional resume cursor (highest observed step index).
pub(crate) fn project_agy_event_inner(
    store: &SessionStore,
    key: &SessionKey,
    ev: &Value,
) -> Option<String> {
    if let Some(update) = ev.get("update").filter(|v| v.is_object()) {
        return project_agent_state_update(store, key, update);
    }
    if ev.get("mainTrajectoryUpdate").is_some()
        || ev.get("contextWindowUsage").is_some()
        || ev.get("trajectoryId").is_some()
    {
        return project_agent_state_update(store, key, ev);
    }
    project_legacy_event(store, key, ev);
    None
}

// A native cascade can coalesce input and sparse step updates. Never equate its
// trajectory ID (long-lived) or generic idle with a particular completed Team turn.
pub(super) fn project_agy_team_receipt(store:&SessionStore,key:&SessionKey,frame:&Value,runtime:&str,generation:u64){
    let update=frame.get("update").filter(|v|v.is_object()).unwrap_or(frame);
    if update["conversationId"].as_str().is_some_and(|id|!id.is_empty()&&id!=key.conversation_id){return;}
    let owns=|s:&SessionSnapshot|s.native_ext["agyHub"]["runtimeId"].as_str()==Some(runtime)&&s.native_ext["agyHub"]["generation"].as_u64()==Some(generation);
    let Some(snapshot)=store.snapshot(key).filter(&owns)else{return};
    let Some(trajectory)=update["trajectoryId"].as_str().filter(|id|!id.is_empty()).or_else(||snapshot.native_ext["trajectoryId"].as_str().filter(|id|!id.is_empty())) else{return};
    let step_update=&update["mainTrajectoryUpdate"]["stepsUpdate"];
    let total=step_update["totalLength"].as_u64().or_else(||snapshot.native_ext["stepCount"].as_u64());
    if let Some(total)=total.filter(|len|*len>0){
        let last=total-1;
        if let Some(step)=step_update["steps"].as_array().and_then(|rows|rows.iter().enumerate().find_map(|(position,step)|{
            let index=step_update["indices"].as_array().and_then(|indices|indices.get(position)).and_then(Value::as_u64).unwrap_or(position as u64);
            (index==last).then_some(step)
        })){
            let marker=json!({"trajectoryId":trajectory,"totalLength":total,"stepIndex":last,"stepStatus":step["status"],"runtimeId":runtime,"generation":generation});
            let _=store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"agyTeamLastStep":marker})},|current|current.is_some_and(|s|owns(s)&&s.native_ext["trajectoryId"].as_str()==Some(trajectory)));
        }
    }
    if update["status"]!="CASCADE_RUN_STATUS_IDLE" || update["fullyIdle"]!=true{return;}
    let Some(snapshot)=store.snapshot(key).filter(&owns)else{return};
    if !snapshot.pending_approvals.is_empty(){return;}
    let marker=&snapshot.native_ext["agyTeamLastStep"];
    if marker["trajectoryId"].as_str()!=Some(trajectory)||marker["totalLength"].as_u64()!=total||marker["runtimeId"].as_str()!=Some(runtime)||marker["generation"].as_u64()!=Some(generation){return;}
    let Some(last)=marker["stepIndex"].as_u64()else{return};
    let terminal=if update["mainTrajectoryUpdate"]["lastStepError"].is_object(){"FAILED"}else{match marker["stepStatus"].as_str(){Some("CORTEX_STEP_STATUS_DONE")=>"COMPLETED",Some("CORTEX_STEP_STATUS_ERROR")=>"FAILED",Some("CORTEX_STEP_STATUS_CANCELED"|"CORTEX_STEP_STATUS_INTERRUPTED")=>"CANCELLED",_=>return}};
    let Some(user)=snapshot.messages.iter().filter(|m|m.role=="user"&&m.meta["stepIndex"].as_u64().is_some_and(|i|i<=last)).max_by_key(|m|m.meta["stepIndex"].as_u64())else{return};
    let Some(turn)=user.meta["clientMessageId"].as_str().filter(|id|!id.is_empty()).or_else(||user.meta["tags"].as_array()?.iter().filter_map(Value::as_str).find_map(|tag|tag.strip_prefix("client_msg:").filter(|id|!id.is_empty())))else{return};
    let user_idx=user.meta["stepIndex"].as_u64().unwrap_or(last);
    let summary=snapshot.messages.iter().filter(|m|m.role=="assistant"&&!m.streaming&&m.meta["stepIndex"].as_u64().is_some_and(|i|i>user_idx&&i<=last)).max_by_key(|m|m.meta["stepIndex"].as_u64()).map(|m|m.text.chars().take(4000).collect::<String>());
    let generation_text=generation.to_string();let receipt=json!({"turnId":turn,"status":terminal,"summary":summary,"runtimeId":runtime,"generation":generation_text});
    let _=store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"teamTurnReceipt":receipt})},|current|current.is_some_and(|s|owns(s)&&s.revision==snapshot.revision&&(s.native_ext["teamTurnReceipt"]["turnId"].as_str()!=Some(turn)||s.native_ext["teamTurnReceipt"]["runtimeId"].as_str()!=Some(runtime)||s.native_ext["teamTurnReceipt"]["generation"].as_str()!=Some(generation_text.as_str()))));
}

fn project_agent_state_update(
    store: &SessionStore,
    key: &SessionKey,
    update: &Value,
) -> Option<String> {
    if let Some(conversation_id) = update["conversationId"]
        .as_str()
        .filter(|id| !id.is_empty())
    {
        if conversation_id != key.conversation_id {
            return None;
        }
    }
    let trajectory_id = update["trajectoryId"].as_str().unwrap_or("");
    let mut ext_patch = serde_json::Map::new();
    if !trajectory_id.is_empty() {
        ext_patch.insert("trajectoryId".to_owned(), json!(trajectory_id));
    }
    if let Some(v) = update["fullyIdle"].as_bool() {
        ext_patch.insert("fullyIdle".to_owned(), json!(v));
    }
    if let Some(v) = update["openElsewhere"].as_bool() {
        ext_patch.insert("openElsewhere".to_owned(), json!(v));
    }
    if let Some(pending) = update
        .get("pendingAgentMessagesUpdate")
        .filter(|v| v.is_object())
    {
        super::queue::project_queued_messages(store, key, pending, &mut ext_patch);
    }
    if let Some(bg) = update
        .get("backgroundTasksUpdate")
        .filter(|v| v.is_object())
    {
        ext_patch.insert("backgroundTasksUpdate".to_owned(), bg.clone());
    }
    if let Some(diffs) = update
        .get("trajectoryFileDiffsUpdate")
        .filter(|v| v.is_object())
    {
        ext_patch.insert("trajectoryFileDiffsUpdate".to_owned(), diffs.clone());
    }
    if let Some(total) = update["mainTrajectoryUpdate"]["stepsUpdate"]["totalLength"].as_u64() {
        ext_patch.insert("stepCount".to_owned(), json!(total));
    }
    if !ext_patch.is_empty() {
        store.apply_delta(
            key,
            SessionDelta::NativeExtPatched {
                patch: Value::Object(ext_patch),
            },
        );
    }

    let mut max_step_idx: Option<usize> = None;
    let mut has_waiting = false;

    if let Some(steps_update) = update
        .get("mainTrajectoryUpdate")
        .and_then(|m| m.get("stepsUpdate"))
    {
        if let Some(steps) = steps_update["steps"].as_array() {
            let indices = steps_update["indices"].as_array();
            for (pos, step) in steps.iter().enumerate() {
                let step_idx = indices
                    .and_then(|arr| arr.get(pos))
                    .and_then(Value::as_u64)
                    .map(|v| v as usize)
                    .unwrap_or(pos);
                max_step_idx = Some(max_step_idx.map_or(step_idx, |m| m.max(step_idx)));
                project_live_step(store, key, step_idx, step, trajectory_id, &mut has_waiting);
            }
        }
    }

    if let Some(ctx) = update.get("contextWindowUsage").filter(|v| v.is_object()) {
        let used = ctx["estimatedTokensUsed"].as_u64().unwrap_or(0);
        let max_tokens = ctx["maxContextTokens"].as_u64().unwrap_or(0);
        if max_tokens > 0 {
            store.apply_delta(
                key,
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

    if let Some(status_str) = update["status"].as_str() {
        let err_msg = update["mainTrajectoryUpdate"]["lastStepError"]["userErrorMessage"]
            .as_str()
            .or_else(|| update["mainTrajectoryUpdate"]["lastStepError"]["shortError"].as_str())
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        let phase = if err_msg.is_some() && status_str == "CASCADE_RUN_STATUS_IDLE" {
            RunPhase::Error
        } else {
            parse_run_phase(Some(status_str), has_waiting)
        };
        store.apply_delta(
            key,
            SessionDelta::RunStateChanged {
                run_state: RunState {
                    phase,
                    active_turn_id: (!trajectory_id.is_empty()).then(|| trajectory_id.to_owned()),
                    status_text: Some(status_str.to_owned()),
                    error: err_msg,
                },
            },
        );
    }

    max_step_idx.map(|idx| idx.to_string())
}

fn project_live_step(
    store: &SessionStore,
    key: &SessionKey,
    step_idx: usize,
    step: &Value,
    trajectory_id: &str,
    has_waiting: &mut bool,
) {
    let step_type = step["type"].as_str().unwrap_or("");
    let step_status = step["status"].as_str().unwrap_or("");

    if step_type == "CORTEX_STEP_TYPE_USER_INPUT" || step.get("userInput").is_some() {
        store.apply_delta(
            key,
            SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id: format!("step:{step_idx}"),
                    role: "user".to_owned(),
                    text: extract_user_input_text(&step["userInput"]),
                    thought: None,
                    tool_calls: Vec::new(),
                    turn_id: Some(format!("turn:{step_idx}")),
                    streaming: false,
                    meta: json!({
                        "stepIndex": step_idx,
                        "tags": step["userInput"]["tags"],
                        "clientMessageId": step["userInput"]["clientMessageId"],
                    }),
                    updated_at_ms: now_ms(),
                    blocks: Vec::new(),
                    content_rev: 0,
                },
            },
        );
        return;
    }

    if step_type == "CORTEX_STEP_TYPE_PLANNER_RESPONSE" || step.get("plannerResponse").is_some() {
        let pr = &step["plannerResponse"];
        let text = pr["modifiedResponse"]
            .as_str()
            .filter(|s| !s.is_empty())
            .or_else(|| pr["response"].as_str())
            .unwrap_or("")
            .to_owned();
        let thought = pr["thinking"]
            .as_str()
            .filter(|s| !s.is_empty())
            .or_else(|| pr["rawThinking"].as_str().filter(|s| !s.is_empty()))
            .map(str::to_owned);
        let msg_id = pr["messageId"]
            .as_str()
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| format!("step:{step_idx}"));
        let streaming = matches!(
            step_status,
            "CORTEX_STEP_STATUS_RUNNING" | "CORTEX_STEP_STATUS_GENERATING"
        );
        store.apply_delta(
            key,
            SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id: msg_id,
                    role: "assistant".to_owned(),
                    text,
                    thought,
                    tool_calls: Vec::new(),
                    turn_id: Some(format!("step:{step_idx}")),
                    streaming,
                    meta: json!({ "stepIndex": step_idx }),
                    updated_at_ms: now_ms(),
                    blocks: Vec::new(),
                    content_rev: 0,
                },
            },
        );
        return;
    }

    if step_type == "CORTEX_STEP_TYPE_NOTIFY_USER" || step.get("notifyUser").is_some() {
        let text = step["notifyUser"]["notificationContent"]
            .as_str()
            .unwrap_or("")
            .to_owned();
        if !text.is_empty() {
            store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id: format!("step:{step_idx}"),
                        role: "assistant".to_owned(),
                        text,
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: Some(format!("step:{step_idx}")),
                        streaming: false,
                        meta: json!({ "stepIndex": step_idx, "notifyUser": true }),
                        updated_at_ms: now_ms(),
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
        }
        return;
    }

    if let Some(tool) = tool_record_from_step(step_idx, step) {
        store.apply_delta(
            key,
            SessionDelta::ToolRecordUpsert {
                message_id: format!("step:{step_idx}:turn"),
                turn_id: Some(format!("step:{step_idx}")),
                tool,
            },
        );
    }

    let req_id = format!("step:{step_idx}");
    if is_step_waiting_interaction(step) {
        *has_waiting = true;
        store.apply_delta(
            key,
            SessionDelta::ApprovalAdded {
                approval: approval_from_step(step_idx, step, &key.conversation_id, trajectory_id),
            },
        );
    } else if matches!(
        step_status,
        "CORTEX_STEP_STATUS_DONE"
            | "CORTEX_STEP_STATUS_CANCELED"
            | "CORTEX_STEP_STATUS_ERROR"
            | "CORTEX_STEP_STATUS_RUNNING"
    ) {
        store.apply_delta(key, SessionDelta::ApprovalResolved { request_id: req_id });
    }
}

fn project_legacy_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    match ev["type"].as_str() {
        Some("message_delta") => {
            if let Some(delta) = ev["delta"].as_str() {
                store.apply_delta(
                    key,
                    SessionDelta::MessageAppend {
                        message_id: ev["id"].as_str().unwrap_or("agy-live").to_owned(),
                        role: ev["role"].as_str().unwrap_or("assistant").to_owned(),
                        turn_id: ev["turnId"].as_str().map(str::to_owned),
                        delta: delta.to_owned(),
                    },
                );
            }
        }
        Some("thinking_delta") => {
            if let Some(delta) = ev["delta"].as_str() {
                store.apply_delta(
                    key,
                    SessionDelta::ThoughtAppend {
                        message_id: ev["id"].as_str().unwrap_or("agy-live").to_owned(),
                        turn_id: ev["turnId"].as_str().map(str::to_owned),
                        delta: delta.to_owned(),
                    },
                );
            }
        }
        Some("tool_call") => {
            if let Some(tool_id) = ev["toolId"].as_str().or_else(|| ev["id"].as_str()) {
                store.apply_delta(
                    key,
                    SessionDelta::ToolRecordUpsert {
                        message_id: ev["messageId"].as_str().unwrap_or("agy-live").to_owned(),
                        turn_id: ev["turnId"].as_str().map(str::to_owned),
                        tool: ToolRecord {
                            id: tool_id.to_owned(),
                            kind: ev["kind"].as_str().unwrap_or("mcp").to_owned(),
                            name: ev["name"].as_str().unwrap_or("tool").to_owned(),
                            status: ev["status"].as_str().unwrap_or("RUNNING").to_owned(),
                            command: ev["command"].as_str().map(str::to_owned),
                            output: ev["output"].as_str().unwrap_or("").to_owned(),
                            exit_code: ev["exitCode"].as_i64().map(|v| v as i32),
                            meta: ev["meta"].clone(),
                        },
                    },
                );
            }
        }
        Some("message") => {
            let id = ev["id"].as_str().unwrap_or("agy-msg").to_owned();
            let role = ev["role"].as_str().unwrap_or("assistant").to_owned();
            let text = ev["text"].as_str().unwrap_or("").to_owned();
            store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id,
                        role,
                        text,
                        thought: ev["thought"].as_str().map(str::to_owned),
                        tool_calls: Vec::new(),
                        turn_id: ev["turnId"].as_str().map(str::to_owned),
                        streaming: ev["streaming"].as_bool().unwrap_or(false),
                        meta: ev["meta"].clone(),
                        updated_at_ms: now_ms(),
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
        }
        Some("approval") => {
            if let Some(request_id) = ev["requestId"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    key,
                    SessionDelta::ApprovalAdded {
                        approval: ApprovalItem {
                            request_id: request_id.to_owned(),
                            kind: ev["kind"].as_str().unwrap_or("agy_interaction").to_owned(),
                            title: ev["title"].as_str().unwrap_or("Approval").to_owned(),
                            preview: ev["preview"].as_str().map(str::to_owned),
                            options: Vec::new(),
                            payload: ev["payload"].clone(),
                        },
                    },
                );
            }
        }
        Some("approval_resolved") => {
            if let Some(request_id) = ev["requestId"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    key,
                    SessionDelta::ApprovalResolved {
                        request_id: request_id.to_owned(),
                    },
                );
            }
        }
        Some("usage") => {
            let input = ev["inputTokens"].as_u64().unwrap_or(0);
            let output = ev["outputTokens"].as_u64().unwrap_or(0);
            let cached = ev["cachedInputTokens"].as_u64().unwrap_or(0);
            let total = ev["totalTokens"].as_u64().unwrap_or(input + output);
            store.apply_delta(
                key,
                SessionDelta::UsageUpdated {
                    usage: UsageSummary {
                        input_tokens: input,
                        output_tokens: output,
                        cached_input_tokens: cached,
                        total_tokens: total,
                    },
                },
            );
            if let Some(max_tokens) = ev["maxTokens"].as_u64().filter(|&m| m > 0) {
                store.apply_delta(
                    key,
                    SessionDelta::ContextUpdated {
                        context_state: ContextWindowState {
                            used_tokens: total,
                            max_tokens,
                            percent: Some(((total as f64 / max_tokens as f64) * 100.0) as f32),
                        },
                    },
                );
            }
        }
        _ => {}
    }
}

#[cfg(test)]
#[test]
fn team_native_receipt_requires_echo_terminal_and_same_hub(){
    let store=SessionStore::new();let key=SessionKey::validated("default",ProviderId::Agy,"cascade").unwrap();
    let mut snapshot=SessionSnapshot::empty(key.clone());snapshot.native_ext=json!({"agyHub":{"runtimeId":"app:termux","generation":9}});store.replace_snapshot(snapshot);
    let mut frame=json!({"update":{"conversationId":"cascade","trajectoryId":"trajectory","status":"CASCADE_RUN_STATUS_IDLE","fullyIdle":false,"mainTrajectoryUpdate":{"stepsUpdate":{"totalLength":2,"indices":[0,1],"steps":[{"type":"CORTEX_STEP_TYPE_USER_INPUT","status":"CORTEX_STEP_STATUS_DONE","userInput":{"clientMessageId":"m-1","items":[{"text":"question"}]}},{"type":"CORTEX_STEP_TYPE_PLANNER_RESPONSE","status":"CORTEX_STEP_STATUS_DONE","plannerResponse":{"response":"answer"}}]}}}});
    project_agy_event_inner(&store,&key,&frame);project_agy_team_receipt(&store,&key,&frame,"app:termux",9);
    assert!(store.snapshot(&key).unwrap().native_ext.get("teamTurnReceipt").is_none());
    frame["update"]["fullyIdle"]=json!(true);
    project_agy_team_receipt(&store,&key,&frame,"app:termux",8);
    assert!(store.snapshot(&key).unwrap().native_ext.get("teamTurnReceipt").is_none());
    project_agy_team_receipt(&store,&key,&frame,"app:termux",9);
    let receipt=store.snapshot(&key).unwrap().native_ext["teamTurnReceipt"].clone();assert_eq!(receipt["turnId"],"m-1");assert_eq!(receipt["status"],"COMPLETED");assert_eq!(receipt["runtimeId"],"app:termux");assert_eq!(receipt["generation"],"9");
}
