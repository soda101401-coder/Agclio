//! Projections from AGY Hub native protobuf JSON (`CascadeTrajectorySummary`,
//! `GetCascadeTrajectoryStepsResponse`, `StreamAgentStateUpdatesResponse`) and
//! legacy synthetic AGY events into `SessionStore`.

use super::execution::{self, Source};
#[path = "agy_usage_receipts.rs"] mod metering;
use super::approval_projection::{approval_from_step, resolve_interaction_type};
use crate::session_runtime::{
    store::SessionStore,
    types::{
        ContextWindowState, ProviderId, RunPhase, RunState, SessionDelta, SessionKey,
        SessionMessage, SessionSnapshot, now_ms,
    },
};
use serde_json::{Value, json};

/// Parses a proto3 `google.protobuf.Timestamp` (either RFC 3339 string or `{seconds, nanos}`).
pub(crate) use crate::session_runtime::native_history::protobuf as parse_timestamp_ms;

fn cascade_status_name(value: &Value) -> Option<&str> {
    match value.as_u64().or_else(|| value.as_str()?.parse::<u64>().ok()) {
        Some(0) => Some("CASCADE_RUN_STATUS_UNSPECIFIED"),
        Some(1) => Some("CASCADE_RUN_STATUS_IDLE"),
        Some(2) => Some("CASCADE_RUN_STATUS_RUNNING"),
        Some(3) => Some("CASCADE_RUN_STATUS_CANCELING"),
        Some(4) => Some("CASCADE_RUN_STATUS_BUSY"),
        _ => value.as_str(),
    }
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


fn native_error_text(error: &Value) -> Option<&str> {
    error.as_str().filter(|s| !s.trim().is_empty()).or_else(|| {
        ["userErrorMessage", "shortError", "modelErrorMessage", "message", "fullError"]
            .into_iter()
            .find_map(|field| error[field].as_str().filter(|s| !s.trim().is_empty()))
    })
}

fn native_step_error(step: &Value) -> Option<&str> {
    native_error_text(&step["errorMessage"]["error"])
        .or_else(|| native_error_text(&step["errorMessage"]))
        .or_else(|| native_error_text(&step["plannerResponse"]["error"]))
        .or_else(|| native_error_text(&step["error"]))
        .or_else(|| native_error_text(&step["executionError"]))
}

fn is_user_step(step: &Value) -> bool {
    step["type"] == "CORTEX_STEP_TYPE_USER_INPUT" || step.get("userInput").is_some()
}

pub(crate) use super::summary::project_summaries;

/// Projects `GetCascadeTrajectoryStepsResponse` (`steps: [...]`) into a `SessionSnapshot`.
#[allow(dead_code)]
pub(crate) fn snapshot_from_steps(
    key: &SessionKey,
    steps: &[Value],
    existing: Option<&SessionSnapshot>,
) -> SessionSnapshot {
    snapshot_from_steps_with_store(None, key, steps, existing)
}

pub(crate) fn snapshot_from_steps_with_store(
    store: Option<&SessionStore>,
    key: &SessionKey,
    steps: &[Value],
    existing: Option<&SessionSnapshot>,
) -> SessionSnapshot {
    let mut snapshot = existing
        .cloned()
        .unwrap_or_else(|| SessionSnapshot::empty(key.clone()));
    snapshot.messages.clear();
    // Trajectory history does not publish the account quota/token aggregate.
    // The common replacement path restores it only for the same history.
    snapshot.usage = Default::default();
    snapshot.subagents.clear();
    execution::discard_boundary(&mut snapshot);
    // A streamed task artifact can be newer than the last checkpoint. Replay
    // only new plan steps on resume, but rebuild from scratch after a rewind.
    let plan_start = snapshot.native_ext["stepCount"].as_u64()
        .filter(|&count| count <= steps.len() as u64 && !snapshot.plans.is_empty())
        .unwrap_or(0) as usize;
    if plan_start == 0 {
        snapshot.plans.clear();
    }
    snapshot.pending_approvals.clear();
    let trajectory_id = snapshot.native_ext["trajectoryId"]
        .as_str()
        .unwrap_or("")
        .to_owned();
    let mut active_assistant_idx: Option<usize> = None;
    let mut receipt_ids: std::collections::HashSet<&str> = existing.into_iter()
        .flat_map(|old| old.messages.iter())
        .filter(|row| crate::session_runtime::telemetry_recovery::has_reply_telemetry(row)
            && (metering::leaves(&row.meta).is_empty() || row.meta["responseDurationMs"].as_u64().is_some()
                || row.meta["turnUsage"]["quotaDeltaLabel"].as_str().is_some()
                || row.meta["turnUsage"]["durationMs"].as_u64().is_some()))
        .map(|row| row.id.as_str()).collect();
    if let Some(old) = existing.filter(|s| s.usage != Default::default()
        && !s.messages.iter().any(|m|!metering::leaves(&m.meta).is_empty())) {
        // Keep the final observed native reply identity of each turn, even
        // when the provider only reported a session-level receipt.
        let mut last = None;
        for row in &old.messages {
            if row.role == "user" {
                receipt_ids.extend(last.take());
            } else if row.role == "assistant" && !row.text.is_empty() {
                last = Some(row.id.as_str());
            }
        }
        receipt_ids.extend(last);
    }

    let pricing = store.and_then(SessionStore::pricing_service);
    let mut complete_native_usage = snapshot.history_window.is_none();
    let mut seen_responses = std::collections::HashSet::new();
    for (idx, step) in steps.iter().enumerate() {
        let native_usage = metering::receipt(step, idx, &key.conversation_id,&trajectory_id,pricing);
        if (step["type"] == "CORTEX_STEP_TYPE_PLANNER_RESPONSE" || step.get("plannerResponse").is_some())
            && (native_usage.is_none() || !metering::complete_generation_coverage(step)) { complete_native_usage = false; }
        let (native_usage,native_duplicate)=match native_usage {
            Some(r) if r["responseId"].as_str().is_some_and(|id|!seen_responses.insert(id.to_owned())) =>
                (None,Some(metering::duplicate_reference(&r))),
            other => (other,None),
        };
        execution::step(idx, step, Source::History, |delta| {
            if idx < plan_start && matches!(&delta,
                SessionDelta::PlanUpdated { .. } | SessionDelta::PlanRemoved { .. }
            ) {
                return;
            }
            let revision = snapshot.revision;
            crate::session_runtime::store::apply_delta_to_snapshot(&mut snapshot, &delta, revision, now_ms());
        });
        apply_step_to_snapshot(
            store,
            key,
            &mut snapshot,
            &mut active_assistant_idx,
            &receipt_ids,
            idx,
            step,
            &key.conversation_id,
            &trajectory_id,
            native_usage,
            native_duplicate,
        );
    }
    if !snapshot.native_ext.is_object() {
        snapshot.native_ext = json!({});
    }
    let usage = metering::native_summary(&snapshot);
    let old_window_covered=existing.is_none_or(|old|old.usage.total_tokens==0
        || old.native_ext["stepCount"].as_u64().is_some_and(|count|count>0 && count<=steps.len() as u64)
        || metering::covers_existing_ledger(old,&snapshot));
    if complete_native_usage && old_window_covered && usage.total_requests > 0 {
        snapshot.usage = usage;
        snapshot.native_ext["agyNativeUsageHistoryCoverage"]=json!("complete");
    } else {
        snapshot.native_ext["agyNativeUsageHistoryCoverage"]=json!("partial");
    }
    snapshot.native_ext["stepCount"] = json!(steps.len());

    if !snapshot.pending_approvals.is_empty() {
        snapshot.run_state.phase = RunPhase::WaitingApproval;
    }
    snapshot.updated_at_ms = now_ms();
    snapshot
}

fn apply_step_to_snapshot(
    store: Option<&SessionStore>,
    key: &SessionKey,
    snapshot: &mut SessionSnapshot,
    active_assistant_idx: &mut Option<usize>,
    receipt_ids: &std::collections::HashSet<&str>,
    step_idx: usize,
    step: &Value,
    cascade_id: &str,
    trajectory_id: &str,
    native_usage: Option<Value>,
    native_duplicate: Option<Value>,
) {
    let step_type = step["type"].as_str().unwrap_or("");
    let step_status = super::tool_projection::map_step_status(&step["status"]);
    let step_time=parse_timestamp_ms(&step["metadata"]["completedAt"])
        .or_else(||parse_timestamp_ms(&step["metadata"]["createdAt"])).unwrap_or(0);

    if step_type == "CORTEX_STEP_TYPE_USER_INPUT" || step.get("userInput").is_some() {
        let user_input = &step["userInput"];
        let text = extract_user_input_text(user_input);
        let tags = user_input["tags"].clone();
        let client_msg_id = user_input["clientMessageId"].as_str();
        let attachments = extract_user_input_attachments(store, key, user_input);
        let mut meta = json!({
            "stepIndex": step_idx,
            "tags": tags,
            "clientMessageId": client_msg_id,
        });
        if !attachments.is_empty() {
            meta["attachments"] = Value::Array(attachments);
        }
        snapshot.messages.push(SessionMessage {
            id: format!("step:{step_idx}"),
            role: "user".to_owned(),
            text,
            thought: None,
            tool_calls: Vec::new(),
            turn_id: Some(format!("turn:{step_idx}")),
            streaming: false,
            meta,
            updated_at_ms: step_time,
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
            "RUNNING"
        );
        // Live AGY identifies each planner step independently. Keep the
        // exact finalized row that owns an observed telemetry receipt.
        if let Some(pos) = *active_assistant_idx {
            if let Some(msg) = snapshot.messages.get_mut(pos).filter(|msg|
                !receipt_ids.contains(msg_id.as_str()) && !receipt_ids.contains(msg.id.as_str())) {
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
                msg.updated_at_ms = msg.updated_at_ms.max(step_time);
                if let Some(receipt)=native_usage {
                    let previous=metering::leaves(&msg.meta).to_vec();
                    metering::with_receipt(&mut msg.meta, &previous, receipt);
                }
                return;
            }
        }
        let mut meta=json!({"stepIndex":step_idx});
        if let Some(reference)=native_duplicate {meta["agyNativeDuplicate"]=reference;}
        if let Some(receipt)=native_usage {
            metering::with_receipt(&mut meta,&[],receipt);
        }
        snapshot.messages.push(SessionMessage {
            id: msg_id,
            role: "assistant".to_owned(),
            text,
            thought,
            tool_calls: Vec::new(),
            turn_id: Some(format!("step:{step_idx}")),
            streaming,
            meta,
            updated_at_ms: step_time,
            blocks: Vec::new(),
            content_rev: 0,
        });
        *active_assistant_idx = Some(snapshot.messages.len() - 1);
        return;
    }

    if step_type == "CORTEX_STEP_TYPE_NOTIFY_USER" || step.get("notifyUser").is_some() {
        if let Some(mut message) = super::deliverables::notification_message(step_idx, step) {
            message.updated_at_ms=step_time;
            snapshot.messages.push(message);
            *active_assistant_idx = Some(snapshot.messages.len() - 1);
        }
        return;
    }

    if step_type == "CORTEX_STEP_TYPE_ERROR_MESSAGE" || step.get("errorMessage").is_some() {
        let err_obj = step
            .get("errorMessage")
            .and_then(|e| e.get("error"))
            .or_else(|| step.get("error"));
        if let Some(msg) = err_obj.and_then(native_error_text).or_else(|| native_step_error(step)) {
            snapshot.run_state.error = Some(msg.to_owned());
        }
        return;
    }

    if let Some(tool) = tool_record_from_step(step_idx, step) {
        let native_row = format!("step:{step_idx}:turn");
        let pos = match *active_assistant_idx {
            Some(pos) if pos < snapshot.messages.len() && !receipt_ids.contains(native_row.as_str()) => pos,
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
                    updated_at_ms: step_time,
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

fn extract_user_input_attachments(
    store: Option<&SessionStore>,
    key: &SessionKey,
    user_input: &Value,
) -> Vec<Value> {
    let mut out = Vec::new();
    if let Some(media) = user_input["media"].as_array() {
        for (idx, item) in media.iter().enumerate() {
            let mime = item["mimeType"].as_str().unwrap_or("").trim();
            let uri = item["uri"].as_str().unwrap_or("").trim();
            let clean_uri = uri.strip_prefix("file://").unwrap_or(uri);
            let inline_data = item["inlineData"].as_str().unwrap_or("").trim();
            if mime.is_empty() && clean_uri.is_empty() && inline_data.is_empty() {
                continue;
            }
            let lower_uri = clean_uri.to_ascii_lowercase();
            let is_audio = mime.starts_with("audio/")
                || [".m4a", ".mp3", ".wav", ".ogg"].iter().any(|ext| lower_uri.ends_with(ext));
            let is_image = mime.starts_with("image/")
                || [".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg"].iter().any(|ext| lower_uri.ends_with(ext));
            let kind = if is_audio { "audio" } else if is_image { "image" } else { "document" };
            let name = item["displayName"]
                .as_str()
                .filter(|s| !s.is_empty() && !s.starts_with("attachment_"))
                .or_else(|| item["description"].as_str().filter(|s| !s.is_empty()))
                .or_else(|| clean_uri.rsplit('/').next().filter(|s| !s.is_empty()))
                .unwrap_or(if is_audio { "Voice Note" } else if is_image { "Image" } else { "attachment" });
            let resolved_mime = if !mime.is_empty() {
                mime
            } else if is_audio {
                "audio/mp4"
            } else if is_image {
                "image/jpeg"
            } else {
                ""
            };
            let mut desc = json!({
                "id": format!("media:{idx}"),
                "type": kind,
                "name": name,
                "mimeType": resolved_mime,
            });
            if !clean_uri.is_empty() {
                desc["path"] = json!(clean_uri);
            }
            if !inline_data.is_empty() {
                if let Some((rid, size)) = store.and_then(|s| crate::services::attachment_resources::capture_preview(s, key, inline_data)) {
                    desc["resourceId"] = json!(rid);
                    desc["size"] = json!(size);
                }
            }
            out.push(desc);
        }
    }
    if let Some(images) = user_input["images"].as_array() {
        for (idx, img) in images.iter().enumerate() {
            let uri = img["uri"].as_str().unwrap_or("").trim();
            let clean_uri = uri.strip_prefix("file://").unwrap_or(uri);
            let b64 = img["base64Data"].as_str().unwrap_or("").trim();
            if clean_uri.is_empty() && b64.is_empty() {
                continue;
            }
            let mime = img["mimeType"].as_str().filter(|s| !s.is_empty()).unwrap_or("image/jpeg");
            let name = img["caption"]
                .as_str()
                .filter(|s| !s.is_empty())
                .or_else(|| clean_uri.rsplit('/').next().filter(|s| !s.is_empty()))
                .unwrap_or("Image");
            let mut desc = json!({
                "id": format!("image:{idx}"),
                "type": "image",
                "name": name,
                "mimeType": mime,
            });
            if !clean_uri.is_empty() {
                desc["path"] = json!(clean_uri);
            }
            if !b64.is_empty() {
                if let Some((rid, size)) = store.and_then(|s| crate::services::attachment_resources::capture_preview(s, key, b64)) {
                    desc["resourceId"] = json!(rid);
                    desc["size"] = json!(size);
                }
            }
            out.push(desc);
        }
    }
    out.truncate(32);
    out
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

pub(super) use super::tool_projection::tool_record_from_step;

fn is_step_waiting_interaction(step: &Value) -> bool {
    let status = super::tool_projection::map_step_status(&step["status"]);
    let terminal = matches!(
        status,
        "SUCCESS" | "CANCELED" | "ERROR"
    );
    if terminal {
        return false;
    }
    status == "WAITING"
        || step
            .get("requestedInteraction")
            .is_some_and(|v| v.is_object() && !v.as_object().unwrap().is_empty())
        || step["type"].as_str() == Some("CORTEX_STEP_TYPE_ASK_QUESTION")
        || step["type"] == 138 || step["type"] == "138"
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
        || ev.get("backgroundTasksUpdate").is_some()
        || ev.get("artifactSnapshotsUpdate").is_some()
        || ev.get("contextWindowUsage").is_some()
        || ev.get("trajectoryId").is_some()
    {
        return project_agent_state_update(store, key, ev);
    }
    super::legacy::project_legacy_event(store, key, ev);
    None
}

fn agy_user_client_id(user: &SessionMessage) -> Option<&str> {
    user.meta["clientMessageId"].as_str().filter(|id| !id.is_empty()).or_else(|| {
        user.meta["tags"].as_array()?.iter().filter_map(Value::as_str)
            .find_map(|tag| tag.strip_prefix("client_msg:").filter(|id| !id.is_empty()))
    })
}

fn agy_user_is_steer(user: &SessionMessage) -> bool {
    user.meta["tags"].as_array().is_some_and(|tags| tags.iter().any(|tag| tag == super::interactions::STEERING_TAG))
}

// A confirmed idle ends the current native invocation. Its explicitly tagged
// steering echoes share the invocation only until a previous confirmed receipt
// or an unidentifiable user step is encountered. Ordinary users start new turns.
fn agy_receipt_users<'a>(snapshot: &'a SessionSnapshot, last: u64, runtime: &str, generation: &str) -> Vec<&'a SessionMessage> {
    let mut users = snapshot.messages.iter().filter(|m| m.role == "user"
        && m.meta["stepIndex"].as_u64().is_some_and(|i| i <= last)).collect::<Vec<_>>();
    users.sort_by_key(|message| message.meta["stepIndex"].as_u64());
    let Some(latest) = users.pop() else { return vec![]; };
    let Some(latest_id) = agy_user_client_id(latest) else { return vec![]; };
    let sealed = |id: &str| snapshot.native_ext["agyTerminalReceipts"].as_array().is_some_and(|ranges| ranges.iter().any(|receipt|
        receipt["runtimeId"] == runtime && receipt["generation"] == generation && receipt["turnId"] == id));
    // Replayed fullyIdle frames cannot convert an already confirmed grouped
    // receipt into a new standalone steering receipt.
    if sealed(latest_id) { return vec![]; }
    let mut group = vec![latest];
    while agy_user_is_steer(group.last().unwrap()) {
        let Some(previous) = users.pop() else { break; };
        let Some(id) = agy_user_client_id(previous) else { break; };
        if sealed(id) { break; }
        group.push(previous);
    }
    group.reverse();
    group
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
    if update["fullyIdle"]!=true{return;}
    let status_idle=cascade_status_name(&update["status"])==Some("CASCADE_RUN_STATUS_IDLE")
        || (update["status"].is_null()&&store.inspect_snapshot(key,|s|s.run_state.status_text.as_deref()==Some("CASCADE_RUN_STATUS_IDLE"))==Some(true));
    if !status_idle{return;}
    let Some(snapshot)=store.snapshot(key).filter(&owns)else{return};
    if !snapshot.pending_approvals.is_empty(){return;}
    let marker=&snapshot.native_ext["agyTeamLastStep"];
    if marker["trajectoryId"].as_str()!=Some(trajectory)||marker["totalLength"].as_u64()!=total||marker["runtimeId"].as_str()!=Some(runtime)||marker["generation"].as_u64()!=Some(generation){return;}
    let Some(last)=marker["stepIndex"].as_u64()else{return};
    let terminal=if update["mainTrajectoryUpdate"]["lastStepError"].is_object(){"FAILED"}else{match super::tool_projection::map_step_status(&marker["stepStatus"]){"SUCCESS"=>"COMPLETED","ERROR"=>"FAILED","CANCELED"=>"CANCELLED",_=>return}};
    let generation_text=generation.to_string();
    let users=agy_receipt_users(&snapshot,last,runtime,&generation_text);
    let Some(user)=users.first()else{return};
    let Some(turn)=agy_user_client_id(user)else{return};
    let user_idx=user.meta["stepIndex"].as_u64().unwrap_or(last);
    let summary=snapshot.messages.iter().filter(|m|m.role=="assistant"&&!m.streaming&&m.meta["stepIndex"].as_u64().is_some_and(|i|i>user_idx&&i<=last)).max_by_key(|m|m.meta["stepIndex"].as_u64()).map(|m|m.text.chars().take(4000).collect::<String>());
    let receipt=json!({"turnId":turn,"status":terminal,"summary":summary,"runtimeId":runtime,"generation":generation_text});
    // AGY's trajectory survives multiple native invocations and its message
    // turn IDs are projection-only step IDs. Retain the small, confirmed
    // native terminal ranges alongside the latest Team receipt, so a fast
    // later invocation cannot erase the original memory job's authority.
    let mut ranges = snapshot.native_ext["agyTerminalReceipts"].as_array().cloned().unwrap_or_default();
    ranges.retain(|r| r["runtimeId"].as_str()==Some(runtime) && r["generation"].as_str()==Some(generation_text.as_str()) &&
        !users.iter().any(|user| agy_user_client_id(user)==r["turnId"].as_str()));
    // Preserve the native receipt for each accepted supplement as well as
    // the original team turn. Memory extraction retains its own ambiguity check.
    for user in users {
        if let (Some(id),Some(start))=(agy_user_client_id(user),user.meta["stepIndex"].as_u64()) {
            ranges.push(json!({"turnId":id,"status":terminal,"runtimeId":runtime,"generation":generation_text,
                "userStepIndex":start,"lastStepIndex":last}));
        }
    }
    if ranges.len()>128 { ranges.drain(..ranges.len()-128); }
    let _=store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"teamTurnReceipt":receipt,"agyTerminalReceipts":ranges})},|current|current.is_some_and(|s|owns(s)&&s.revision==snapshot.revision&&(s.native_ext["teamTurnReceipt"]["turnId"].as_str()!=Some(turn)||s.native_ext["teamTurnReceipt"]["runtimeId"].as_str()!=Some(runtime)||s.native_ext["teamTurnReceipt"]["generation"].as_str()!=Some(generation_text.as_str()))));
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

    let previous_user = store.inspect_snapshot(key, |s| {
        s.messages.iter().filter(|m| m.role == "user")
            .filter_map(|m| m.meta["stepIndex"].as_u64()).max()
    }).flatten().map(|v| v as usize);
    let mut latest_user = previous_user;
    let mut last_step_error: Option<(usize, String)> = None;
    let mut max_step_idx: Option<usize> = None;
    let mut has_waiting = false;
    let mut native_usage_refresh: Option<bool> = None;
    let mut native_usage_changed = false;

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
                if max_step_idx.is_none_or(|max| step_idx >= max) {
                    last_step_error = native_step_error(step).map(|error| (step_idx, error.to_owned()));
                }
                max_step_idx = Some(max_step_idx.map_or(step_idx, |m| m.max(step_idx)));
                if is_user_step(step) {
                    latest_user = Some(latest_user.map_or(step_idx, |prior| prior.max(step_idx)));
                }
                execution::step(step_idx, step, Source::Live, |delta| {
                    store.apply_delta(key, delta);
                });
                let native_index_proved=indices.and_then(|arr|arr.get(pos)).and_then(Value::as_u64).is_some()
                    || steps_update["totalLength"].as_u64()==Some(steps.len() as u64)
                    || step["metadata"]["sourceTrajectoryStepInfo"]["stepIndex"].as_u64()==Some(step_idx as u64);
                project_live_step(store, key, step_idx, step, trajectory_id, &mut has_waiting,
                    native_index_proved, &mut native_usage_refresh, &mut native_usage_changed);
            }
        }
    }

    if native_usage_changed && native_usage_refresh == Some(true) {
        if let Some(usage) = store.inspect_snapshot(key, metering::native_summary) {
            store.apply_delta(key, SessionDelta::UsageUpdated { usage });
        }
    }
    execution::project_updates(store, key, update);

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
                        ..Default::default()
                    },
                },
            );
        }
    }

    // Native errors may live on the planner step instead of lastStepError.
    // Limit sparse/replayed step errors to the current trajectory tail and user turn.
    let total = update["mainTrajectoryUpdate"]["stepsUpdate"]["totalLength"].as_u64()
        .or_else(|| store.inspect_snapshot(key, |s| s.native_ext["stepCount"].as_u64()).flatten());
    let tail_error = last_step_error.filter(|(index, _)| {
        latest_user.is_none_or(|user| *index > user)
            && total.is_none_or(|count| *index as u64 + 1 == count)
    }).map(|(_, error)| error);
    let observed_error = native_error_text(&update["mainTrajectoryUpdate"]["lastStepError"])
        .map(str::to_owned).or(tail_error);
    let native_status=cascade_status_name(&update["status"]).or_else(|| {
        // Protobuf updates may publish fullyIdle separately from status.
        (update["fullyIdle"]==true && store.inspect_snapshot(key,|s|s.run_state.status_text.as_deref()==Some("CASCADE_RUN_STATUS_IDLE"))==Some(true))
            .then_some("CASCADE_RUN_STATUS_IDLE")
    });
    if let Some(status_str) = native_status {
        let err_msg = observed_error.or_else(|| {
                // A status-only native idle is liveness, not a new successful reply.
                if status_str == "CASCADE_RUN_STATUS_IDLE" && latest_user == previous_user
                    && max_step_idx.is_none() {
                    store.inspect_snapshot(key, |s| s.run_state.error.clone()).flatten()
                } else { None }
            });
        let phase = if err_msg.is_some() && status_str == "CASCADE_RUN_STATUS_IDLE" {
            RunPhase::Error
        } else {
            parse_run_phase(Some(status_str), has_waiting)
        };
        // A trajectory ID is a long-lived cascade identifier, not proof of
        // an active turn. Let the existing terminal projection seal all
        // completed tool/thought rows; otherwise they remain "streaming"
        // forever and reject the next native memory admission. Explicit
        // fullyIdle=false is not a terminal completion.
        let terminal = status_str == "CASCADE_RUN_STATUS_IDLE"
            && matches!(phase, RunPhase::Idle | RunPhase::Error)
            && store.inspect_snapshot(key,|s|s.native_ext["fullyIdle"].as_bool())!=Some(Some(false));
        store.apply_delta(
            key,
            SessionDelta::RunStateChanged {
                run_state: RunState {
                    phase,
                    active_turn_id: (!terminal && !trajectory_id.is_empty()).then(|| trajectory_id.to_owned()),
                    status_text: Some(status_str.to_owned()),
                    error: err_msg,
                },
            },
        );
    } else if let Some(error) = observed_error {
        // Native step-only frames can precede the status-only terminal frame.
        if let Some(mut run_state) = store.inspect_snapshot(key, |s| s.run_state.clone()) {
            if run_state.phase == RunPhase::Idle { run_state.phase = RunPhase::Error; }
            run_state.error = Some(error);
            store.apply_delta(key, SessionDelta::RunStateChanged { run_state });
        }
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
    native_index_proved: bool,
    native_usage_refresh: &mut Option<bool>,
    native_usage_changed: &mut bool,
) {
    let step_type = step["type"].as_str().unwrap_or("");
    let step_status = super::tool_projection::map_step_status(&step["status"]);

    if step_type == "CORTEX_STEP_TYPE_USER_INPUT" || step.get("userInput").is_some() {
        let user_input = &step["userInput"];
        let attachments = extract_user_input_attachments(Some(store), key, user_input);
        let mut meta = json!({
            "stepIndex": step_idx,
            "tags": user_input["tags"],
            "clientMessageId": user_input["clientMessageId"],
        });
        if !attachments.is_empty() {
            meta["attachments"] = Value::Array(attachments);
        }
        store.apply_delta(
            key,
            SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id: format!("step:{step_idx}"),
                    role: "user".to_owned(),
                    text: extract_user_input_text(user_input),
                    thought: None,
                    tool_calls: Vec::new(),
                    turn_id: Some(format!("turn:{step_idx}")),
                    streaming: false,
                    meta,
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
            "RUNNING"
        );
        let mut meta=json!({"stepIndex":step_idx});
        if let Some(receipt)=native_index_proved.then(||metering::receipt(step,step_idx,&key.conversation_id,trajectory_id,store.pricing_service())).flatten() {
            let (allowed,previous,can_refresh)=store.inspect_snapshot(key, |snapshot| {
                let row=snapshot.messages.iter().find(|row| row.id==msg_id && row.meta["stepIndex"].as_u64()==Some(step_idx as u64));
                (!metering::belongs_to_other_row(snapshot,&msg_id,&receipt),
                    row.map(|r| metering::leaves(&r.meta).to_vec()).unwrap_or_default(),
                    native_usage_refresh.is_some() || metering::can_refresh_live(snapshot,step_idx))
            }).unwrap_or((true,Vec::new(),true));
            if allowed {
                if !metering::complete_generation_coverage(step) { *native_usage_refresh=Some(false); }
                native_usage_refresh.get_or_insert(can_refresh);
                *native_usage_changed |= metering::with_receipt(&mut meta,&previous,receipt);
            } else { meta["agyNativeDuplicate"]=metering::duplicate_reference(&receipt); }
        } else if native_index_proved && step_status=="SUCCESS" {
            // Sparse final replays may omit modelUsage. Preserve only an
            // already-confirmed mirror reference for the exact same native row.
            if let Some(reference)=store.inspect_snapshot(key,|snapshot|snapshot.messages.iter().find(|row|
                row.id==msg_id && row.meta["stepIndex"].as_u64()==Some(step_idx as u64) && row.text==text
                && row.meta["agyNativeDuplicate"].is_object()).and_then(|row| {
                    let reference=&row.meta["agyNativeDuplicate"];
                    metering::belongs_to_other_row(snapshot,&msg_id,reference).then(||reference.clone())
                })).flatten() {meta["agyNativeDuplicate"]=reference;}
        }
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
                    meta,
                    updated_at_ms: now_ms(),
                    blocks: Vec::new(),
                    content_rev: 0,
                },
            },
        );
        return;
    }

    if step_type == "CORTEX_STEP_TYPE_NOTIFY_USER" || step.get("notifyUser").is_some() {
        if let Some(message) = super::deliverables::notification_message(step_idx, step) {
            store.apply_delta(key, SessionDelta::MessageUpsert { message });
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
        "SUCCESS" | "CANCELED" | "ERROR" | "RUNNING"
    ) {
        store.apply_delta(key, SessionDelta::ApprovalResolved { request_id: req_id });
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
    // The protobuf JSON serializer may emit enum numbers (also as strings).
    frame["update"]["status"]=json!(1);
    frame["update"]["mainTrajectoryUpdate"]["stepsUpdate"]["steps"][0]["userInput"]["clientMessageId"]=json!("m-2");
    frame["update"]["mainTrajectoryUpdate"]["stepsUpdate"]["steps"][0]["status"]=json!("3");
    frame["update"]["mainTrajectoryUpdate"]["stepsUpdate"]["steps"][1]["status"]=json!(3);
    project_agy_event_inner(&store,&key,&frame);
    project_agy_team_receipt(&store,&key,&frame,"app:termux",9);
    assert_eq!(store.snapshot(&key).unwrap().native_ext["teamTurnReceipt"]["turnId"],"m-2");
    assert_eq!(store.snapshot(&key).unwrap().native_ext["teamTurnReceipt"]["status"],"COMPLETED");
}

#[test]
fn native_numeric_waiting_input_remains_an_approval(){
    let step=json!({"type":138,"status":9,"askQuestion":{}});
    assert!(is_step_waiting_interaction(&step));
    assert_eq!(resolve_interaction_type(&step),"ask_question");
    assert!(!is_step_waiting_interaction(&json!({"type":138,"status":"3","askQuestion":{}})));
}

#[test]
fn native_planner_error_is_not_a_successful_idle() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Agy, "cascade").unwrap();
    store.replace_snapshot(SessionSnapshot::empty(key.clone()));
    let mut frame = json!({"update":{"conversationId":"cascade","trajectoryId":"trajectory",
        "status":"CASCADE_RUN_STATUS_IDLE","mainTrajectoryUpdate":{"stepsUpdate":{"totalLength":2,
        "indices":[0,1],"steps":[{"userInput":{"items":[{"text":"question"}]}},
        {"plannerResponse":{"error":{"modelErrorMessage":"Native quota exhausted"}},"status":"CORTEX_STEP_STATUS_ERROR"}]}}}});
    project_agy_event_inner(&store, &key, &frame);
    let snapshot = store.snapshot(&key).unwrap();
    assert_eq!(snapshot.run_state.phase, RunPhase::Error);
    assert_eq!(snapshot.run_state.error.as_deref(), Some("Native quota exhausted"));
    project_agy_event_inner(&store,&key,&json!({"update":{"conversationId":"cascade","trajectoryId":"trajectory","status":"CASCADE_RUN_STATUS_IDLE"}}));
    assert_eq!(store.snapshot(&key).unwrap().run_state.error.as_deref(), Some("Native quota exhausted"));
    frame["update"]["mainTrajectoryUpdate"]["stepsUpdate"] = json!({"totalLength":4,"indices":[2,3],"steps":[
        {"userInput":{"items":[{"text":"new question"}]}},
        {"plannerResponse":{"response":"real reply"},"status":"CORTEX_STEP_STATUS_DONE"}]});
    project_agy_event_inner(&store,&key,&frame);
    let next=store.snapshot(&key).unwrap();
    assert_eq!(next.run_state.phase,RunPhase::Idle);
    assert!(next.run_state.error.is_none());
    assert!(next.messages.iter().any(|m|m.text=="real reply"));
}

#[cfg(test)]
#[test]
fn agy_terminal_seals_tool_rows_but_partial_idle_does_not() {
    let store=SessionStore::new();
    let key=SessionKey::validated("default", ProviderId::Agy, "cascade").unwrap();
    store.replace_snapshot(SessionSnapshot::empty(key.clone()));
    let mut frame=json!({"update":{"conversationId":"cascade","trajectoryId":"trajectory",
        "status":"CASCADE_RUN_STATUS_IDLE","fullyIdle":false,
        "mainTrajectoryUpdate":{"stepsUpdate":{"totalLength":3,"indices":[0,1,2],"steps":[
            {"userInput":{"clientMessageId":"native","items":[{"text":"question"}]},"status":"CORTEX_STEP_STATUS_DONE"},
            {"type":"CORTEX_STEP_TYPE_RUN_COMMAND","runCommand":{"commandLine":"echo fixture"},"status":"CORTEX_STEP_STATUS_DONE"},
            {"plannerResponse":{"response":"done"},"status":"CORTEX_STEP_STATUS_DONE"}
        ]}}}});
    project_agy_event_inner(&store,&key,&frame);
    let partial=store.snapshot(&key).unwrap();
    assert_eq!(partial.run_state.active_turn_id.as_deref(),Some("trajectory"));
    assert!(partial.messages.iter().any(|m|!m.tool_calls.is_empty()&&m.streaming));
    // Status-only replay cannot erase the explicit native false; the
    // separate fullyIdle=true update closes the actual invocation.
    project_agy_event_inner(&store,&key,&json!({"update":{"conversationId":"cascade","trajectoryId":"trajectory","status":"CASCADE_RUN_STATUS_IDLE"}}));
    assert!(store.snapshot(&key).unwrap().messages.iter().any(|m|!m.tool_calls.is_empty()&&m.streaming));
    project_agy_event_inner(&store,&key,&json!({"update":{"conversationId":"cascade","trajectoryId":"trajectory","fullyIdle":true}}));
    let done=store.snapshot(&key).unwrap();
    assert_eq!(done.run_state.phase,RunPhase::Idle);
    assert!(done.run_state.active_turn_id.is_none());
    assert!(done.messages.iter().all(|m|!m.streaming));
    assert_eq!(done.native_ext["trajectoryId"],"trajectory");
}

#[cfg(test)]
#[test]
fn agy_history_replay_keeps_final_planner_step_receipt() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Agy, "cascade").unwrap();
    let steps = vec![
        json!({"type":"CORTEX_STEP_TYPE_USER_INPUT","status":"CORTEX_STEP_STATUS_DONE","userInput":{"clientMessageId":"m-1","items":[{"text":"question"}]}}),
        json!({"type":"CORTEX_STEP_TYPE_PLANNER_RESPONSE","status":"CORTEX_STEP_STATUS_DONE","plannerResponse":{"messageId":"partial","response":"first"}}),
        json!({"type":"CORTEX_STEP_TYPE_PLANNER_RESPONSE","status":"CORTEX_STEP_STATUS_DONE","plannerResponse":{"messageId":"final","response":"second"}}),
    ];
    project_agy_event_inner(&store, &key, &json!({"trajectoryId":"native","mainTrajectoryUpdate":{"stepsUpdate":{"steps":steps.clone()}}}));
    let mut live = store.snapshot(&key).unwrap();
    live.run_state = Default::default();
    let row = live.messages.iter_mut().find(|m| m.id == "final").expect("live final planner step");
    row.meta["turnUsage"] = json!({"quotaDeltaLabel":"7d -1.2%"});
    let live = store.replace_snapshot(live);
    // The history endpoint may retain the original client tag without
    // returning the explicit clientMessageId from the live event.
    let mut history_steps = steps;
    history_steps[0]["userInput"].as_object_mut().unwrap().remove("clientMessageId");
    history_steps[0]["userInput"]["tags"] = json!(["client_msg:m-1"]);
    let history = snapshot_from_steps(&key, &history_steps, Some(&live));
    let resumed = store.replace_snapshot_at_revision(history, Some(live.revision)).unwrap();
    let final_row = resumed.messages.iter().find(|m|m.id=="final").expect("retained native receipt owner");
    assert_eq!(final_row.text, "second");
    assert_eq!(final_row.meta["turnUsage"]["quotaDeltaLabel"],"7d -1.2%");
}


#[cfg(test)]
#[test]
fn agy_team_terminal_groups_native_steers_without_crossing_a_closed_or_normal_user() {
    let key=SessionKey::validated("default",ProviderId::Agy,"cascade").unwrap();
    let user=|id:&str,index:u64,steer:bool|serde_json::from_value::<SessionMessage>(json!({
        "id":format!("step:{index}"),"role":"user","text":id,
        "meta":{"stepIndex":index,"clientMessageId":id,"tags":if steer {json!([super::interactions::STEERING_TAG])}else{json!([])}}})).unwrap();
    let mut snap=SessionSnapshot::empty(key);
    snap.messages=vec![user("old",0,false),user("root",4,false),user("steer",9,true),user("other-steer",15,true)];
    let ids=|snap:&SessionSnapshot|agy_receipt_users(snap,16,"runtime","7").iter().filter_map(|row|agy_user_client_id(row).map(str::to_owned)).collect::<Vec<_>>();
    assert_eq!(ids(&snap),vec!["root","steer","other-steer"]);
    snap.native_ext=json!({"agyTerminalReceipts":[{"runtimeId":"runtime","generation":"7","turnId":"root","lastStepIndex":8}]});
    assert_eq!(ids(&snap),vec!["steer","other-steer"]);
    snap.native_ext["agyTerminalReceipts"].as_array_mut().unwrap().push(json!({"runtimeId":"runtime","generation":"7","turnId":"other-steer","lastStepIndex":16}));
    assert!(ids(&snap).is_empty());
    snap.messages.push(user("normal",16,false));
    assert_eq!(ids(&snap),vec!["normal"]);
}


#[cfg(test)]
#[test]
fn agy_fully_idle_receipt_keeps_root_and_supplement_memory_identity_on_replay() {
    let store=SessionStore::new();
    let key=SessionKey::validated("default",ProviderId::Agy,"cascade").unwrap();
    let mut snapshot=SessionSnapshot::empty(key.clone());
    snapshot.native_ext=json!({"agyHub":{"runtimeId":"runtime","generation":7},"trajectoryId":"trajectory","stepCount":17});
    snapshot.messages=[
        json!({"id":"step:4","role":"user","text":"start","meta":{"stepIndex":4,"clientMessageId":"root"}}),
        json!({"id":"step:9","role":"user","text":"change","meta":{"stepIndex":9,"clientMessageId":"steer","tags":[super::interactions::STEERING_TAG]}}),
        json!({"id":"step:16","role":"assistant","text":"answer","meta":{"stepIndex":16}})
    ].into_iter().map(|value|serde_json::from_value::<SessionMessage>(value).unwrap()).collect();
    store.replace_snapshot(snapshot);
    let frame=json!({"conversationId":"cascade","trajectoryId":"trajectory","fullyIdle":true,
        "status":"CASCADE_RUN_STATUS_IDLE","mainTrajectoryUpdate":{"stepsUpdate":{"totalLength":17,"indices":[16],"steps":[{"status":"CORTEX_STEP_STATUS_DONE"}]}}});
    project_agy_team_receipt(&store,&key,&frame,"runtime",7);
    let got=store.snapshot(&key).unwrap();
    assert_eq!(got.native_ext["teamTurnReceipt"]["turnId"],"root");
    assert_eq!(got.native_ext["teamTurnReceipt"]["summary"],"answer");
    let ranges=got.native_ext["agyTerminalReceipts"].as_array().unwrap();
    assert_eq!(ranges.len(),2);
    assert_eq!(ranges[0]["turnId"],"root");
    assert_eq!(ranges[1]["turnId"],"steer");
    assert_eq!(ranges[1]["userStepIndex"],9);
    project_agy_team_receipt(&store,&key,&frame,"runtime",7);
    let replay=store.snapshot(&key).unwrap();
    assert_eq!(replay.native_ext["teamTurnReceipt"]["turnId"],"root");
    assert_eq!(replay.native_ext["agyTerminalReceipts"],got.native_ext["agyTerminalReceipts"]);
}

#[cfg(test)]
mod native_generation_usage_tests {
    use super::*;

    fn key() -> SessionKey { SessionKey::validated("default", ProviderId::Agy,"metering").unwrap() }
    fn step(id:&str, response_id:&str, model:&str, input:u64) -> Value {
        json!({"type":"CORTEX_STEP_TYPE_PLANNER_RESPONSE","status":"CORTEX_STEP_STATUS_DONE",
            "plannerResponse":{"messageId":id,"response":id},
            "metadata":{"modelUsage":{"responseId":response_id,"model":model,
                "inputTokens":input.to_string(),"outputTokens":"7","thinkingOutputTokens":"2",
                "responseOutputTokens":"5","cacheReadTokens":"20","cacheWriteTokens":"3"}}})
    }
    fn frame(steps:Vec<Value>,indices:Vec<usize>) -> Value {
        json!({"update":{"conversationId":"metering","trajectoryId":"trajectory",
          "mainTrajectoryUpdate":{"stepsUpdate":{"steps":steps,"indices":indices,"totalLength":3}}}})
    }

    #[test]
    fn live_native_generation_replay_and_late_counter_revision_are_not_additive() {
        let store=SessionStore::new(); let key=key();
        let first=step("one","response-1","model-one",10);
        let second=step("two","response-2","model-two",30);
        let duplicate=step("mirror","response-2","model-two",30);
        let update=frame(vec![first.clone(),second.clone(),duplicate],vec![0,1,2]);
        project_agy_event_inner(&store,&key,&update);
        let snap=store.snapshot(&key).unwrap();
        assert_eq!(snap.usage.total_tokens,100);
        assert_eq!(snap.usage.input_tokens,40);
        assert_eq!(snap.usage.output_tokens,10);
        assert_eq!(snap.usage.reasoning_tokens,4);
        assert_eq!(snap.usage.cached_input_tokens,40);
        assert_eq!(snap.usage.cache_write_input_tokens,6);
        assert_eq!(snap.usage.total_requests,2);
        assert_eq!(snap.usage.model_records.len(),2);
        let mut newer=step("two","response-2","model-two",31);
        newer["metadata"]["stepGenerationVersion"]=json!(2);
        let revised=frame(vec![newer],vec![1]);
        project_agy_event_inner(&store,&key,&revised);
        project_agy_event_inner(&store,&key,&revised);
        let snap=store.snapshot(&key).unwrap();
        assert_eq!(snap.usage.total_tokens,101);
        assert_eq!(snap.usage.total_requests,2);
        let mut stale=step("two","response-2","model-two",30);
        stale["metadata"]["stepGenerationVersion"]=json!(1);
        project_agy_event_inner(&store,&key,&frame(vec![stale],vec![1]));
        let stale=store.snapshot(&key).unwrap();
        assert_eq!(stale.usage.total_tokens,101);
        assert_eq!(stale.messages.iter().find(|r|r.id=="two").unwrap().meta["turnUsage"]["totalTokens"],61);
        let mut foreign=step("foreign","resp-foreign","model-one",100);
        foreign["metadata"]["sourceTrajectoryStepInfo"]=json!({"cascadeId":"other","trajectoryId":"other","stepIndex":2});
        project_agy_event_inner(&store,&key,&frame(vec![foreign],vec![2]));
        let foreign=store.snapshot(&key).unwrap();
        assert_eq!(foreign.usage.total_tokens,101);
        assert!(foreign.messages.iter().find(|r|r.id=="foreign").unwrap().meta["turnUsage"].is_null());
    }

    #[test]
    fn native_history_preserves_visible_grouping_and_metering_multiple_models() {
        let key=key();
        let steps=[step("one","response-1","model-one",10),step("two","response-2","model-two",30),
            step("mirror","response-2","model-two",30)];
        let snap=snapshot_from_steps(&key,&steps,None);
        assert_eq!(snap.messages.len(),1);
        assert_eq!(snap.messages[0].text,"one\ntwo\nmirror");
        assert_eq!(metering::leaves(&snap.messages[0].meta).len(),2);
        assert_eq!(snap.usage.total_tokens,100);
        assert!(snap.messages[0].meta["turnUsage"]["model"].is_null());
        let mut prior_without_count=snap.clone(); prior_without_count.native_ext.as_object_mut().unwrap().remove("stepCount");
        let replay=snapshot_from_steps(&key,&steps,Some(&prior_without_count));
        assert_eq!(replay.messages.len(),1);
        assert_eq!(replay.usage.total_tokens,100);
        let store=SessionStore::new(); store.replace_snapshot(snap);
        let restored=store.snapshot(&key).unwrap();
        assert_eq!(restored.usage.total_tokens,100);
        assert_eq!(restored.usage.model_records.len(),2);
    }

    #[test]
    fn history_native_summary_requires_known_old_window_before_replacing_old_aggregate() {
        let key=key();
        let steps=[step("one","response-1","model-one",10)];
        let mut old=SessionSnapshot::empty(key.clone());
        old.usage=crate::session_runtime::types::UsageSummary{input_tokens:777,total_tokens:777,..Default::default()};
        let partial=snapshot_from_steps(&key,&steps,Some(&old));
        assert_eq!(partial.usage.total_tokens,0,"unproven slice must not claim an authoritative total");
        assert_eq!(partial.native_ext["agyNativeUsageHistoryCoverage"],"partial");
        old.native_ext=json!({"stepCount":2});
        let partial=snapshot_from_steps(&key,&steps,Some(&old));
        assert_eq!(partial.usage.total_tokens,0);
        old.native_ext["stepCount"]=json!(1);
        let complete=snapshot_from_steps(&key,&steps,Some(&old));
        assert_eq!(complete.usage.total_tokens,40);
        assert_eq!(complete.native_ext["agyNativeUsageHistoryCoverage"],"complete");
    }

    #[test]
    fn partial_history_append_preserves_old_total_only_for_exact_owner_and_prefix() {
        let key=key();
        let user=|id:&str|json!({"type":"CORTEX_STEP_TYPE_USER_INPUT","status":"CORTEX_STEP_STATUS_DONE",
            "userInput":{"clientMessageId":id,"items":[{"text":id}]}});
        let first=[user("u1"),step("one","response-1","model-one",10)];
        let all=[first[0].clone(),first[1].clone(),user("u2"),step("two","response-2","model-two",30)];
        let mut old=snapshot_from_steps(&key,&first,None);
        old.native_ext=json!({"agyHub":{"runtimeId":"local","generation":7},"cloudAccount":"account"});
        old.usage=crate::session_runtime::types::UsageSummary{input_tokens:777,total_tokens:777,..Default::default()};
        old.messages[1].meta["turnUsage"]=json!({"totalTokens":777});
        let next=snapshot_from_steps(&key,&all,Some(&old));
        assert_eq!(next.native_ext["agyNativeUsageHistoryCoverage"],"partial");
        let store=SessionStore::new(); store.replace_snapshot(old.clone());
        store.replace_snapshot(next.clone());
        assert_eq!(store.snapshot(&key).unwrap().usage.total_tokens,777);
        let other=SessionStore::new(); other.replace_snapshot(old);
        let mut changed=next; changed.native_ext["cloudAccount"]=json!("other-account");
        other.replace_snapshot(changed);
        assert_ne!(other.snapshot(&key).unwrap().usage.total_tokens,777);
    }

    #[test]
    fn native_fragment_does_not_replace_old_unscoped_cumulative() {
        let store=SessionStore::new(); let key=key();
        store.apply_delta(&key,SessionDelta::UsageUpdated{usage:crate::session_runtime::types::UsageSummary{
            input_tokens:777,total_tokens:777,..Default::default()}});
        project_agy_event_inner(&store,&key,&frame(vec![step("one","r1","model-one",10)],vec![0]));
        let snap=store.snapshot(&key).unwrap();
        assert_eq!(snap.usage.total_tokens,777);
        assert_eq!(snap.messages[0].meta["turnUsage"]["totalTokens"],40);
        // Old synthetic usage cannot overwrite a native receipt or its
        // independently preserved aggregate.
        project_agy_event_inner(&store,&key,&json!({"type":"usage","inputTokens":999,"totalTokens":999}));
        let snap=store.snapshot(&key).unwrap();
        assert_eq!(snap.usage.total_tokens,777);
        assert_eq!(snap.messages[0].meta["turnUsage"]["totalTokens"],40);
    }
}
