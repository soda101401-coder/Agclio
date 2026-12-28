//! Read the already-published source projection, never ask or wake the main model.
//! The returned references are not file-access grants or terminal evidence by themselves.
use super::types::{ProviderId, RunPhase, SessionSnapshot};
use serde_json::{Value, json};

fn active(phase: RunPhase) -> bool {
    matches!(
        phase,
        RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling
    )
}
fn generation(value: &Value) -> Option<String> {
    value
        .as_str()
        .map(str::to_owned)
        .or_else(|| value.as_u64().map(|n| n.to_string()))
}
fn native_terminal(snapshot: &SessionSnapshot, turn: &str) -> Option<&'static str> {
    let ext = &snapshot.native_ext;
    let r = &ext["teamTurnReceipt"];
    let runtime = snapshot.canonical_meta.runtime_id.as_deref()?;
    if r["turnId"].as_str() != Some(turn) || r["runtimeId"].as_str() != Some(runtime) {
        return None;
    }
    let owner = match snapshot.key.provider {
        ProviderId::Codex => &ext["codexOwner"],
        ProviderId::Claude => &ext["claudeOwner"],
        ProviderId::Agy => &ext["agyHub"],
        // Other native protocols need their own exact terminal identities. Their
        // current running state and visible output remain available without claiming completion.
        _ => return None,
    };
    if owner["runtimeId"].as_str() != Some(runtime)
        || generation(&owner["generation"]).is_none()
        || generation(&owner["generation"]) != generation(&r["generation"])
    {
        return None;
    }
    match r["status"].as_str()? {
        "COMPLETED" => Some("completed"),
        "FAILED" => Some("failed"),
        "CANCELLED" => Some("cancelled"),
        _ => None,
    }
}
fn append_bounded(out: &mut String, text: &str, limit: usize) {
    if text.is_empty() || out.len() >= limit {
        return;
    }
    if !out.is_empty() {
        out.push_str("\n\n");
    }
    let remaining = limit.saturating_sub(out.len());
    let mut end = text.len().min(remaining);
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    out.push_str(&text[..end]);
}
pub(super) fn artifacts_for_turn(snapshot: &SessionSnapshot, turn: Option<&str>) -> Vec<Value> {
    let mut artifacts = Vec::new();
    for m in snapshot
        .messages
        .iter()
        .filter(|m| m.role == "assistant" && turn.is_some() && m.turn_id.as_deref() == turn)
    {
        if m.streaming {
            continue;
        }
        // Explicit native delivery, not a tool write or backend path guess.
        let files = m.meta["presentedFiles"].as_array().or_else(|| {
            (snapshot.key.provider == ProviderId::Dsh
                && m.id
                    .strip_prefix("dsh-delivery-")
                    .is_some_and(|n| n.parse::<u64>().is_ok()))
            .then(|| m.meta["dshPresentedFiles"].as_array())
            .flatten()
        });
        for f in files.into_iter().flatten() {
            if artifacts.len() >= 8 {
                break;
            }
            if let (Some(name), Some(path)) = (f["name"].as_str(), f["path"].as_str()) {
                if !name.is_empty()
                    && name.len() <= 256
                    && path.starts_with('/')
                    && path.len() <= 2048
                {
                    artifacts.push(json!({"messageId":m.id,"name":name,"path":path,"requiresWorkspaceVerification":true}));
                }
            }
        }
        for f in m.meta["attachments"].as_array().into_iter().flatten() {
            if artifacts.len() >= 8 {
                break;
            }
            if let (Some(name), Some(resource)) = (
                f["name"].as_str(),
                f["rustResourceId"]
                    .as_str()
                    .or_else(|| f["resourceId"].as_str()),
            ) {
                if !name.is_empty()
                    && name.len() <= 256
                    && resource.len() == 64
                    && resource.bytes().all(|b| b.is_ascii_hexdigit())
                {
                    artifacts.push(json!({"messageId":m.id,"name":name,"resourceId":resource,"requiresWorkspaceVerification":true}));
                }
            }
        }
    }
    artifacts
}

pub(super) fn visible_text_for_turn(
    snapshot: &SessionSnapshot,
    turn: Option<&str>,
    limit: usize,
) -> String {
    let mut text = String::new();
    for m in snapshot
        .messages
        .iter()
        .filter(|m| m.role == "assistant" && turn.is_some() && m.turn_id.as_deref() == turn)
    {
        if m.meta["phase"] != "commentary" {
            append_bounded(&mut text, &m.text, limit);
        }
    }
    text
}

pub(crate) fn project(snapshot: &SessionSnapshot, requested_turn: Option<&str>) -> Value {
    let current = snapshot.run_state.active_turn_id.as_deref();
    let running = active(snapshot.run_state.phase);
    let most_recent = snapshot
        .messages
        .iter()
        .rev()
        .find(|m| m.role == "user" || m.role == "assistant");
    let turn = requested_turn.or(current).or_else(|| {
        (!running)
            .then(|| most_recent.and_then(|m| m.turn_id.as_deref()))
            .flatten()
    });
    let is_current = (turn.is_some() && turn == current)
        || (running && requested_turn.is_none() && current.is_none());
    let terminal = turn.and_then(|t| native_terminal(snapshot, t));
    let phase = if running && is_current {
        match snapshot.run_state.phase {
            RunPhase::Starting => "starting",
            RunPhase::WaitingApproval => "waitingApproval",
            RunPhase::Cancelling => "cancelling",
            _ => "running",
        }
    } else {
        terminal.unwrap_or("unconfirmed")
    };
    // Only this exact turn's published assistant text. If the native turn ID is
    // absent, do not guess from older history or read another thread.
    let text = visible_text_for_turn(snapshot, turn, 6000);
    let artifacts = artifacts_for_turn(snapshot, turn);
    json!({"key":snapshot.key,"runtimeId":snapshot.canonical_meta.runtime_id,"cwd":snapshot.canonical_meta.cwd,"bridgeEpoch":snapshot.bridge_epoch,"revision":snapshot.revision,"turnId":turn,"phase":phase,"terminalConfirmed":terminal.is_some()&&!(running&&is_current),"text":text,"partial":!(terminal.is_some()&&!(running&&is_current)),"statusText":if running&&is_current{snapshot.run_state.status_text.as_ref()}else{None},"artifacts":artifacts})
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::{RunState, SessionKey};
    fn main_snapshot() -> SessionSnapshot {
        let key = SessionKey::validated("work", ProviderId::Codex, "main-high").unwrap();
        let mut s = SessionSnapshot::empty(key);
        s.bridge_epoch = 7;
        s.revision = 11;
        s.run_state = RunState {
            phase: RunPhase::Running,
            active_turn_id: Some("current".into()),
            ..Default::default()
        };
        s.canonical_meta.runtime_id = Some("native".into());
        s.canonical_meta.cwd = Some("/workspace".into());
        s.native_ext = json!({"codexOwner":{"runtimeId":"native","generation":5},"teamTurnReceipt":{"turnId":"old","status":"COMPLETED","runtimeId":"native","generation":"5"}});
        s.messages=serde_json::from_value(json!([
   {"id":"old_answer","role":"assistant","text":"old result","thought":"SECRET","turnId":"old","streaming":false,"meta":{"presentedFiles":[{"name":"old.txt","path":"/workspace/old.txt"}]}},
   {"id":"live","role":"assistant","text":"live partial","thought":"PRIVATE","turnId":"current","streaming":true,"meta":{"presentedFiles":[{"name":"new.txt","path":"/workspace/new.txt"}]}}
  ])).unwrap();
        s
    }
    #[test]
    fn running_never_returns_old_result_or_unconfirmed_delivery() {
        let s = main_snapshot();
        let x = project(&s, None);
        assert_eq!(x["phase"], "running");
        assert_eq!(x["turnId"], "current");
        assert_eq!(x["text"], "live partial");
        assert_eq!(x["artifacts"], json!([]));
        assert!(!x.to_string().contains("old result"));
        assert!(!x.to_string().contains("PRIVATE"));
    }
    #[test]
    fn exact_previous_turn_gets_one_scoped_receipt() {
        let s = main_snapshot();
        let x = project(&s, Some("old"));
        assert_eq!(x["phase"], "completed");
        assert_eq!(x["text"], "old result");
        assert_eq!(x["artifacts"][0]["messageId"], "old_answer");
        assert_eq!(x["artifacts"][0]["requiresWorkspaceVerification"], true);
    }
    #[test]
    fn starting_without_native_id_never_falls_back_to_old_text() {
        let mut s = main_snapshot();
        s.run_state.phase = RunPhase::Starting;
        s.run_state.active_turn_id = None;
        let x = project(&s, None);
        assert_eq!(x["phase"], "starting");
        assert!(x["turnId"].is_null());
        assert_eq!(x["text"], "");
        assert_eq!(x["artifacts"], json!([]));
    }
    #[test]
    fn idle_after_recovery_is_not_native_completion() {
        let mut s = main_snapshot();
        s.run_state.phase = RunPhase::Idle;
        s.run_state.active_turn_id = None;
        s.messages[1].streaming = false;
        let x = project(&s, Some("current"));
        assert_eq!(x["phase"], "unconfirmed");
        assert_eq!(x["text"], "live partial");
    }
}
