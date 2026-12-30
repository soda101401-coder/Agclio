//! Native Codex async question items are messages, not blocking server requests.
use super::*;
use crate::session_runtime::driver::DriverError;
use std::collections::HashSet;

const PREFIX: &str = "codex-async-question:";
const START: &str = "<send_user_message_question_reply>";
const END: &str = "</send_user_message_question_reply>";

pub(crate) fn is_request(id: &str) -> bool { id.starts_with(PREFIX) }

pub(super) fn questions(item: &Value) -> Option<Value> {
    if item["type"] != "agentMessage" || item["delivery"] != "async" { return None; }
    let id = item["id"].as_str().filter(|id| !id.is_empty())?;
    let rows = item["questions"].as_array().filter(|rows| !rows.is_empty())?;
    let questions = rows.iter().enumerate().map(|(i, row)| {
        let title = row["title"].as_str().filter(|s| !s.trim().is_empty())?;
        let qid = json!(["request_user_input_async", id, i]).to_string();
        let options = match &row["options"] {
            Value::Null => Vec::new(),
            Value::Array(rows) => rows.iter().enumerate().map(|(i, option)| {
                let label = option.as_str().filter(|s| !s.trim().is_empty())?;
                Some(json!({"id":i.to_string(),"label":label}))
            }).collect::<Option<Vec<_>>>()?,
            _ => return None,
        };
        Some(json!({"id":qid,"question":title,"options":options,"allowCustomAnswer":true}))
    }).collect::<Option<Vec<_>>>()?;
    Some(json!(questions))
}

pub(super) fn native_reply(parts: &[Value]) -> Option<Value> {
    let mut content = parts.iter().filter(|part| !matches!(part["type"].as_str(), Some("skill" | "mention")));
    let first = content.next()?;
    if first["type"] != "text" || content.next().is_some() { return None; }
    let mut text = first["text"].as_str()?.trim();
    if text.starts_with("# Context from my IDE setup:\n") {
        text = text.rsplit_once("\n## My request for Codex:\n")?.1.trim();
    }
    let body = text.strip_prefix(START)?.strip_suffix(END)?;
    let parsed: Value = serde_json::from_str(body).ok()?;
    let answers = match parsed {
        Value::Object(_) => vec![parsed],
        Value::Array(rows) => rows,
        _ => return None,
    };
    if answers.is_empty() || answers.iter().any(|row| {
        row["questionItemId"].as_str().is_none() || row["question"].as_str().is_none() || row["answer"].as_str().is_none()
    }) { return None; }
    Some(json!(answers))
}

fn requests(snapshot: &SessionSnapshot, window: &Value, claims: &Value) -> Vec<Value> {
    let Some(turn) = window["turnId"].as_str() else { return vec![]; };
    if !matches!(window["status"].as_str(), Some("inProgress" | "completed")) { return vec![]; }
    let claimed = claims.as_array().map(Vec::as_slice).unwrap_or_default();
    let answered: HashSet<&str> = snapshot.messages.iter().filter(|m| m.role == "user")
        .filter_map(|m| m.meta["codexAsyncQuestionAnswers"].as_array())
        .flatten().filter_map(|row| row["questionItemId"].as_str()).collect();
    snapshot.messages.iter().filter(|m| m.role == "assistant" && m.turn_id.as_deref() == Some(turn))
        .filter_map(|m| {
            let request_id = format!("{PREFIX}{}", m.id);
            if claimed.iter().any(|claim| claim.as_str() == Some(request_id.as_str())) { return None; }
            let questions: Vec<Value> = m.meta["codexAsyncQuestions"].as_array()?.iter()
                .filter(|q| !answered.contains(q["id"].as_str().unwrap_or_default()) && !answered.contains(m.id.as_str()))
                .cloned().collect();
            if questions.is_empty() { return None; }
            Some(json!(ApprovalItem {
                request_id, kind: "codex_async_question".to_owned(),
                title: questions[0]["question"].as_str().unwrap_or_default().to_owned(),
                preview: None, options: vec![],
                payload: json!({"threadId":snapshot.key.conversation_id,"turnId":turn,"itemId":m.id,
                    "questions":questions,"isBlocking":false,"allowCustomNote":false}),
            }))
        }).collect()
}

pub(super) fn restore(store: Option<&SessionStore>, snapshot: &mut SessionSnapshot, last_turn: Option<&Value>) {
    let window = last_turn.and_then(|turn| {
        let id = turn["id"].as_str()?;
        let status = turn["status"].as_str()?;
        if !matches!(status, "inProgress" | "completed") { return None; }
        snapshot.messages.iter().any(|m| m.turn_id.as_deref() == Some(id) && m.meta["codexAsyncQuestions"].is_array())
            .then(|| json!({"turnId":id,"status":status}))
    }).unwrap_or(Value::Null);
    if window.is_null() { return; }
    let claims = store.and_then(|store| store.inspect_snapshot(&snapshot.key, |p| {
        (p.native_ext["codexAsyncWindow"]["turnId"] == window["turnId"])
            .then(|| p.native_ext["codexAsyncClaims"].clone())
    }).flatten()).unwrap_or(json!([]));
    let pending = requests(snapshot, &window, &claims);
    snapshot.native_ext["codexAsyncWindow"] = window;
    snapshot.native_ext["codexAsyncClaims"] = claims;
    snapshot.native_ext["interactionRequests"] = json!(pending);
}

#[derive(Clone, Copy)]
pub(super) enum Change<'a> {
    Started(&'a str),
    Terminal(&'a str, &'a str),
    Question(&'a str),
    Answer,
}

fn owner_matches(snapshot: &SessionSnapshot, owner: Option<(&str, u64)>) -> bool {
    owner.is_none_or(|(runtime, generation)| snapshot.native_ext["codexOwner"]["runtimeId"].as_str() == Some(runtime)
        && snapshot.native_ext["codexOwner"]["generation"].as_u64() == Some(generation))
}

/// Project only actual question events, not every text delta or periodic poll.
pub(super) fn refresh(store: &SessionStore, key: &SessionKey, owner: Option<(&str, u64)>, change: Change<'_>) {
    loop {
        let computed = store.inspect_snapshot(key, |s| {
            if !owner_matches(s, owner) { return None; }
            let old = &s.native_ext["codexAsyncWindow"];
            let old_id = old["turnId"].as_str();
            let window = match change {
                Change::Started(id) if old_id.is_some() && old_id != Some(id) => Value::Null,
                Change::Started(_) => return None,
                Change::Terminal(id, status) if old_id == Some(id) => {
                    if status == "completed" { json!({"turnId":id,"status":status}) } else { Value::Null }
                }
                Change::Terminal(..) => return None,
                Change::Question(id) if old_id == Some(id) => old.clone(),
                Change::Question(id) if s.run_state.active_turn_id.as_deref() == Some(id) =>
                    json!({"turnId":id,"status":"inProgress"}),
                Change::Question(_) => return None,
                Change::Answer if old_id.is_some() => old.clone(),
                Change::Answer => return None,
            };
            let claims = if window["turnId"] == old["turnId"] { s.native_ext["codexAsyncClaims"].clone() } else { json!([]) };
            let pending = json!(requests(s, &window, &claims));
            if *old == window && s.native_ext["codexAsyncClaims"] == claims && s.native_ext["interactionRequests"] == pending {
                return None;
            }
            Some((s.revision, json!({"codexAsyncWindow":window,"codexAsyncClaims":claims,"interactionRequests":pending})))
        }).flatten();
        let Some((revision, patch)) = computed else { return; };
        if store.apply_delta_if(key, SessionDelta::NativeExtPatched { patch }, |s|
            s.is_some_and(|s| s.revision == revision && owner_matches(s, owner))).is_some() { return; }
    }
}

fn model_field(value: &str) -> String {
    json!(value).to_string().replace('$', r"\u0024").replace('@', r"\u0040")
}

fn title_prefix(title: &str) -> &str {
    let mut end = title.len().min(512);
    while !title.is_char_boundary(end) { end -= 1; }
    &title[..end]
}

pub(crate) fn answer_text(request: &Value, result: &Value) -> Result<String, DriverError> {
    let questions = request["payload"]["questions"].as_array().ok_or_else(|| DriverError::conflict("Codex question changed"))?;
    let responses = result["responses"].as_array().ok_or_else(|| DriverError::bad_request("Missing Codex question responses"))?;
    let rows = crate::session_runtime::question_intent::ordered_responses(questions, responses)?;
    let entries = rows.into_iter().map(|(q,r)| {
        let ids = r["selectedOptionIds"].as_array().unwrap();
        let custom = r["customText"].as_str().filter(|text| !text.trim().is_empty());
        if r["skipped"] == true || ids.len() + (custom.is_some() as usize) != 1 {
            return Err(DriverError::bad_request("Choose one answer for each Codex question"));
        }
        let answer = if let Some(custom) = custom { custom } else {
            q["options"].as_array().and_then(|opts| opts.iter().find(|o| o["id"] == ids[0]))
                .and_then(|o| o["label"].as_str()).ok_or_else(|| DriverError::bad_request("Codex question option changed"))?
        };
        let id = q["id"].as_str().unwrap_or_default();
        let title = title_prefix(q["question"].as_str().unwrap_or_default());
        // A native ID too long for the tagged envelope uses Codex's ordinary
        // quoted-question fallback, without inventing a truncated identity.
        let prefix = if title.contains(['$', '@']) { "> Re: " } else { "> " };
        let plain = format!("{prefix}{}\n\n{answer}", title.replace('\r', " ").lines().collect::<Vec<_>>().join("\n> "));
        let tagged = format!("{{\"answer\":{},\"question\":{},\"questionItemId\":{}}}",
            json!(answer), model_field(&title.replace('\r', " ")), model_field(if id.len() <= 512 { id } else { "" }));
        Ok((id.len() <= 512, tagged, plain))
    }).collect::<Result<Vec<_>, DriverError>>()?;
    if entries.iter().any(|e| e.0) {
        Ok(format!("{START}\n[{}]\n{END}", entries.into_iter().map(|e| e.1).collect::<Vec<_>>().join(",")))
    } else { Ok(entries.into_iter().map(|e| e.2).collect::<Vec<_>>().join("\n\n")) }
}

/// Claim an exact still-visible source before dispatch so duplicate clicks
/// cannot replay an answer. A claim is not an answered receipt.
pub(crate) fn claim(store: &SessionStore, key: &SessionKey, owner: Option<(&str,u64)>, id: &str,
    result: Option<&Value>, dismissed: bool) -> Result<(String, String, bool), DriverError> {
    let s = store.snapshot(key).filter(|s| owner_matches(s, owner))
        .ok_or_else(|| DriverError::conflict("Codex question owner changed"))?;
    let requests = s.native_ext["interactionRequests"].as_array().ok_or_else(|| DriverError::conflict("Codex question expired"))?;
    let request = requests.iter().find(|r| r["requestId"].as_str() == Some(id) && r["kind"] == "codex_async_question")
        .ok_or_else(|| DriverError::conflict("Codex question expired or already submitted"))?;
    let turn = request["payload"]["turnId"].as_str().ok_or_else(|| DriverError::conflict("Codex question has no source turn"))?;
    let active = s.run_state.active_turn_id.as_deref() == Some(turn) && matches!(s.run_state.phase, RunPhase::Running | RunPhase::WaitingApproval);
    let idle = s.run_state.active_turn_id.is_none() && s.run_state.phase == RunPhase::Idle && s.native_ext["codexAsyncWindow"]["status"] == "completed";
    if !active && !idle { return Err(DriverError::conflict("Codex question source turn changed")); }
    let text = if dismissed { String::new() } else { answer_text(request, result.ok_or_else(|| DriverError::bad_request("Missing Codex question answer"))?)? };
    let mut claims = s.native_ext["codexAsyncClaims"].as_array().cloned().unwrap_or_default();
    claims.push(json!(id));
    let pending = requests.iter().filter(|r| r["requestId"].as_str() != Some(id)).cloned().collect::<Vec<_>>();
    let patch = json!({"codexAsyncClaims":claims,"interactionRequests":pending});
    store.apply_delta_if(key, SessionDelta::NativeExtPatched { patch }, |current| {
        current.is_some_and(|v| v.revision == s.revision && owner_matches(v, owner))
    }).ok_or_else(|| DriverError::conflict("Codex question changed before dispatch"))?;
    Ok((turn.to_owned(), text, active))
}

pub(crate) fn release_not_dispatched(store: &SessionStore, key: &SessionKey, owner: Option<(&str,u64)>, turn: &str, id: &str) {
    loop {
        let computed = store.inspect_snapshot(key, |s| {
            if !owner_matches(s, owner) || s.native_ext["codexAsyncWindow"]["turnId"].as_str() != Some(turn) { return None; }
            let claims = s.native_ext["codexAsyncClaims"].as_array()?.iter().filter(|v| v.as_str() != Some(id)).cloned().collect::<Vec<_>>();
            let claims = json!(claims);
            let pending = requests(s, &s.native_ext["codexAsyncWindow"], &claims);
            Some((s.revision, json!({"codexAsyncClaims":claims,"interactionRequests":pending})))
        }).flatten();
        let Some((revision, patch)) = computed else { return; };
        if store.apply_delta_if(key, SessionDelta::NativeExtPatched { patch }, |s| s.is_some_and(|s| s.revision == revision && owner_matches(s, owner))).is_some() { return; }
    }
}
