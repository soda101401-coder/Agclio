//! One exact worker operation receipt and a bounded read-only main-window card.
//! This never submits text to the source conversation or creates source messages.
use super::{
    store::SessionStore,
    types::{self, RunPhase, SessionDelta, SessionKey, SessionSnapshot},
    voice_worker_source,
};
use serde_json::{Value, json};

fn bounded(s: &str, max: usize) -> String {
    let mut end = s.len().min(max);
    while !s.is_char_boundary(end) {
        end -= 1;
    }
    s[..end].to_owned()
}
fn generation(v: &Value) -> Option<String> {
    v.as_str()
        .map(str::to_owned)
        .or_else(|| v.as_u64().map(|g| g.to_string()))
}
fn binding(s: &SessionSnapshot) -> Option<&Value> {
    let b = &s.native_ext["voiceWorker"];
    let source = &b["source"];
    if b["purpose"] != "operation"
        || source["key"]["profile"].as_str() != Some(&s.key.profile)
        || source["key"]["conversationId"]
            .as_str()
            .is_none_or(|id| id == s.key.conversation_id)
        || source["key"]["provider"].as_str().is_none()
        || source["runtimeId"].as_str().is_none()
        || b["runtimeId"].as_str() != s.canonical_meta.runtime_id.as_deref()
        || b["generation"].as_u64().is_none()
        || b["bridgeEpoch"].as_u64().is_none()
        || b["accountEpoch"].as_u64().is_none()
    {
        return None;
    }
    Some(b)
}
fn op(s: &SessionSnapshot) -> Option<&Value> {
    binding(s)?;
    let op = &s.native_ext["voiceOperation"];
    op["transactionId"]
        .as_str()
        .filter(|id| !id.is_empty())
        .map(|_| op)
}
fn owner_current(s: &SessionSnapshot, b: &Value) -> bool {
    b["bridgeEpoch"].as_u64() == Some(s.bridge_epoch)
        && b["runtimeId"] == s.native_ext["codexOwner"]["runtimeId"]
        && generation(&b["generation"]) == generation(&s.native_ext["codexOwner"]["generation"])
}
fn matches_terminal(b: &Value, turn: &str, receipt: &Value) -> bool {
    receipt["turnId"].as_str() == Some(turn)
        && receipt["runtimeId"] == b["runtimeId"]
        && generation(&receipt["generation"]).is_some()
        && generation(&receipt["generation"]) == generation(&b["generation"])
        && matches!(
            receipt["status"].as_str(),
            Some("COMPLETED" | "FAILED" | "CANCELLED")
        )
}
fn terminal_reference(receipt: &Value) -> Value {
    json!({"turnId":receipt["turnId"],"status":receipt["status"],"runtimeId":receipt["runtimeId"],"generation":receipt["generation"]})
}
fn status(receipt: &Value) -> Option<&'static str> {
    match receipt["status"].as_str()? {
        "COMPLETED" => Some("completed"),
        "FAILED" => Some("failed"),
        "CANCELLED" => Some("cancelled"),
        _ => None,
    }
}

// Record only the original standalone user's command plus exact source reference.
// No copied source text or other native chat payload enters this metadata.
pub(super) struct OperationLink {
    value: Value,
}
impl OperationLink {
    pub(super) fn new(
        binding: &Value,
        source: &Value,
        input: &str,
        transaction: &str,
        source_account_epoch: u64,
    ) -> Option<Self> {
        if binding["purpose"] != "operation"
            || source["runtimeId"].as_str().is_none()
            || source["key"] != binding["source"]["key"]
            || source["runtimeId"] != binding["source"]["runtimeId"]
        {
            return None;
        }
        Some(Self {
            value: json!({"transactionId":transaction,"operationName":bounded(input,200),"sourceTurnId":source["turnId"],"sourceRevision":source["revision"],"sourceEpoch":source["bridgeEpoch"],"sourceGeneration":source["ownerGeneration"],"sourceAccountEpoch":source_account_epoch,"submittedAtMs":types::now_ms(),"workerTurnId":null,"terminalReceipt":null,"error":null,"phase":"submitting"}),
        })
    }
    pub(super) fn admit(&self, store: &SessionStore, key: &SessionKey) {
        let _ = store.apply_delta_if(
            key,
            SessionDelta::NativeExtPatched {
                patch: json!({"voiceOperation":self.value}),
            },
            |s| s.and_then(binding).is_some(),
        );
    }
    fn update(&self, store: &SessionStore, key: &SessionKey, mut update: Value) {
        let txn = self.value["transactionId"].clone();
        let Some(patch) = store
            .inspect_snapshot(key, |s| {
                let current = op(s)?;
                if current["transactionId"] != txn {
                    return None;
                }
                let b = binding(s)?;
                if let Some(turn) = update["workerTurnId"].as_str() {
                    let received = &s.native_ext["teamTurnReceipt"];
                    if matches_terminal(b, turn, received) {
                        update["terminalReceipt"] = terminal_reference(received);
                    }
                }
                Some(update)
            })
            .flatten()
        else {
            return;
        };
        let _ = store.apply_delta_if(
            key,
            SessionDelta::NativeExtPatched {
                patch: json!({"voiceOperation":patch}),
            },
            |s| {
                s.and_then(op)
                    .is_some_and(|current| current["transactionId"] == txn)
            },
        );
    }
    pub(super) fn accepted(&self, store: &SessionStore, key: &SessionKey, result: &Value) {
        // Native turn ID, not merely a successful HTTP envelope.
        let turn = result["turnId"]
            .as_str()
            .or_else(|| result["result"]["turn"]["id"].as_str())
            .or_else(|| result["turn"]["id"].as_str())
            .filter(|s| !s.is_empty());
        let phase = if result["accepted"] == false || result["written"] == false {
            "failed"
        } else if turn.is_some() {
            "accepted"
        } else {
            "unconfirmed"
        };
        self.update(store, key, json!({"phase":phase,"workerTurnId":turn}));
    }
    pub(super) fn rejected(
        &self,
        store: &SessionStore,
        key: &SessionKey,
        known: bool,
        error: &str,
    ) {
        self.update(
            store,
            key,
            json!({"phase":if known{"failed"}else{"unconfirmed"},"error":bounded(error,384)}),
        );
    }
}

/// Preserve the real original native terminal receipt within the same atomic
/// delta/replay event, not a second completion state machine or extra write.
pub(super) fn capture_terminal(s: &SessionSnapshot, patch: &mut Value) {
    let Some(b) = binding(s) else {
        return;
    };
    let Some(op) = op(s) else {
        return;
    };
    let incoming_turn = patch["voiceOperation"]["workerTurnId"].as_str();
    let Some(turn) = incoming_turn.or_else(|| op["workerTurnId"].as_str()) else {
        return;
    };
    let receipt = if patch.get("teamTurnReceipt").is_some() {
        &patch["teamTurnReceipt"]
    } else if incoming_turn.is_some() {
        &s.native_ext["teamTurnReceipt"]
    } else {
        return;
    };
    if matches_terminal(b, turn, receipt) {
        let terminal = terminal_reference(receipt);
        if let Some(obj) = patch.as_object_mut() {
            let entry = obj.entry("voiceOperation").or_insert_with(|| json!({}));
            if let Some(fields) = entry.as_object_mut() {
                fields.insert("terminalReceipt".into(), terminal);
            }
        }
    }
}
pub(super) fn affects_observation(s: &SessionSnapshot, delta: &SessionDelta) -> bool {
    op(s).is_some()
        && match delta {
            SessionDelta::ToolRecordUpsert { .. } | SessionDelta::MessageFinish { .. } => true,
            SessionDelta::MessageUpsert { message } => !message.streaming,
            _ => false,
        }
}
// Current directory excludes historical owner epochs and changed accounts.
// Durable links remain on the independent worker for explicit history.
pub(super) fn current_scope(s: &SessionSnapshot, worker_account: u64, source_account: u64) -> bool {
    let Some(b) = binding(s) else {
        return false;
    };
    let Some(o) = op(s) else {
        return false;
    };
    owner_current(s, b)
        && b["accountEpoch"].as_u64() == Some(worker_account)
        && o["sourceAccountEpoch"].as_u64() == Some(source_account)
        && o["sourceEpoch"].as_u64() == Some(s.bridge_epoch)
        && (b["source"]["key"]["provider"] != "codex"
            || b["source"]["runtimeId"] != b["runtimeId"]
            || generation(&o["sourceGeneration"]) == generation(&b["generation"]))
}
pub(super) fn observation(s: &SessionSnapshot) -> Option<(Value, Value)> {
    let b = binding(s)?;
    let link = op(s)?;
    let turn = link["workerTurnId"].as_str();
    let live = owner_current(s, b);
    let terminal = turn.and_then(|turn| {
        let saved = &link["terminalReceipt"];
        if matches_terminal(b, turn, saved) {
            status(saved)
        } else if matches_terminal(b, turn, &s.native_ext["teamTurnReceipt"]) {
            status(&s.native_ext["teamTurnReceipt"])
        } else {
            None
        }
    });
    let active = s.run_state.active_turn_id.as_deref();
    let phase = if let Some(done) = terminal {
        done
    } else if !live {
        "unconfirmed"
    } else if turn.is_some() && turn == active {
        match s.run_state.phase {
            RunPhase::Starting => "accepted",
            RunPhase::Running => "running",
            RunPhase::WaitingApproval => "waitingApproval",
            RunPhase::Cancelling => "cancelling",
            RunPhase::Error => "unconfirmed",
            RunPhase::Idle => "accepted",
        }
    } else if active.is_some() && turn.is_some() {
        "unconfirmed"
    } else {
        match link["phase"].as_str()? {
            "submitting" => "submitting",
            "accepted" => "accepted",
            "failed" => "failed",
            "unconfirmed" => "unconfirmed",
            _ => "unconfirmed",
        }
    };
    let mut last_step = Value::Null;
    let mut final_result = String::new();
    let mut artifacts = Vec::new();
    if let Some(turn) = turn {
        // The current operation's actual latest tool receipt, no streaming output.
        if let Some(tool) = s
            .messages
            .iter()
            .rev()
            .filter(|m| m.turn_id.as_deref() == Some(turn))
            .find_map(|m| m.tool_calls.last())
        {
            last_step = json!({"id":tool.id,"name":bounded(&tool.name,160),"status":tool.status});
            if matches!(
                tool.status.to_ascii_lowercase().as_str(),
                "success"
                    | "completed"
                    | "failed"
                    | "error"
                    | "cancelled"
                    | "canceled"
                    | "done"
                    | "succeeded"
            ) && !tool.output.is_empty()
            {
                last_step["result"] = json!(bounded(&tool.output, 512));
            }
        }
        // Explicit native attachment refs only, identical to the existing source
        // data read model. Do not carry the whole native reply across runDirectory.
        artifacts = voice_worker_source::artifacts_for_turn(s, Some(turn));
        if terminal.is_some() {
            final_result = voice_worker_source::visible_text_for_turn(s, Some(turn), 1024);
        }
    }
    let worker = json!({"purpose":"operation","source":b["source"],"runtimeId":b["runtimeId"],"generation":b["generation"],"bridgeEpoch":b["bridgeEpoch"],"accountEpoch":b["accountEpoch"]});
    let mut row = json!({"transactionId":link["transactionId"],"operationName":link["operationName"],"sourceTurnId":link["sourceTurnId"],"sourceRevision":link["sourceRevision"],"sourceEpoch":link["sourceEpoch"],"sourceGeneration":link["sourceGeneration"],"sourceAccountEpoch":link["sourceAccountEpoch"],"submittedAtMs":link["submittedAtMs"],"workerTurnId":turn,"phase":phase,"artifacts":artifacts});
    if !last_step.is_null() {
        row["lastStep"] = last_step;
    }
    if !final_result.is_empty() {
        row["result"] = json!(final_result);
    }
    if matches!(phase, "failed" | "unconfirmed") {
        if let Some(error) = link["error"].as_str() {
            row["error"] = json!(bounded(error, 384));
        }
    }
    Some((worker, row))
}
#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::{ProviderId, RunState};
    fn snap() -> SessionSnapshot {
        let k = SessionKey::validated("work", ProviderId::Codex, "worker").unwrap();
        let mut s = SessionSnapshot::empty(k);
        s.bridge_epoch = 7;
        s.revision = 3;
        s.canonical_meta.runtime_id = Some("rt".into());
        s.native_ext = json!({"codexOwner":{"runtimeId":"rt","generation":2},"voiceWorker":{"purpose":"operation","source":{"key":{"profile":"work","provider":"codex","conversationId":"main"},"runtimeId":"rt"},"runtimeId":"rt","generation":2,"bridgeEpoch":7,"accountEpoch":0},
 "voiceOperation":{"transactionId":"tx","operationName":"open file","sourceTurnId":"source-turn","sourceRevision":4,"sourceEpoch":7,"sourceGeneration":2,"sourceAccountEpoch":0,"workerTurnId":"worker-turn","phase":"accepted","submittedAtMs":123}});
        s.run_state = RunState {
            phase: RunPhase::Running,
            active_turn_id: Some("worker-turn".into()),
            ..Default::default()
        };
        s.messages=serde_json::from_value(json!([
 {"id":"old","role":"assistant","text":"old secret","thought":"hidden","turnId":"old-turn","streaming":false,"meta":{"presentedFiles":[{"name":"old.txt","path":"/tmp/old"}]}},
 {"id":"assistant","role":"assistant","text":"streaming data","thought":"hidden","turnId":"worker-turn","streaming":true,"toolCalls":[{"id":"tool","kind":"phone","name":"android_tap","status":"RUNNING","output":"3k partial output"}]}
 ])).unwrap();
        s
    }
    #[test]
    fn current_card_contains_exact_task_not_transcript() {
        let s = snap();
        let (worker, row) = observation(&s).expect("linked worker");
        assert_eq!(worker["source"]["key"]["conversationId"], "main");
        assert_eq!(row["phase"], "running");
        assert_eq!(row["workerTurnId"], "worker-turn");
        assert_eq!(row["lastStep"]["name"], "android_tap");
        assert!(row["result"].is_null());
        assert!(row["lastStep"]["result"].is_null());
        assert_eq!(row["artifacts"], json!([]));
        assert!(!row.to_string().contains("old secret"));
        assert!(!row.to_string().contains("hidden"));
        let mut s = s;
        s.messages[1].text.push_str("more tokens");
        s.messages[1].tool_calls[0]
            .output
            .push_str("more streaming");
        assert_eq!(observation(&s).unwrap().1, row);
    }
    #[test]
    fn unlinked_voice_chat_and_cross_profile_are_not_projected() {
        let mut s = snap();
        s.native_ext["voiceWorker"]["purpose"] = json!("voiceTalk");
        assert!(observation(&s).is_none());
        s.native_ext["voiceWorker"]["purpose"] = json!("operation");
        s.native_ext["voiceWorker"]["source"]["key"]["profile"] = json!("other");
        assert!(observation(&s).is_none());
    }
    #[test]
    fn actual_terminal_is_preserved_in_same_native_patch() {
        let mut s = snap();
        let mut patch = json!({"teamTurnReceipt":{"turnId":"worker-turn","status":"COMPLETED","runtimeId":"rt","generation":"2"}});
        capture_terminal(&s, &mut patch);
        assert_eq!(
            patch["voiceOperation"]["terminalReceipt"]["status"],
            "COMPLETED"
        );
        s.native_ext["voiceOperation"]["terminalReceipt"] =
            patch["voiceOperation"]["terminalReceipt"].clone();
        s.run_state = RunState::default();
        s.messages[1].streaming = false;
        s.messages[1].text = "done".into();
        s.messages[1].meta = json!({"presentedFiles":[{"name":"done.txt","path":"/tmp/done"}]});
        let row = observation(&s).unwrap().1;
        assert_eq!(row["phase"], "completed");
        assert_eq!(row["result"], "done");
        assert_eq!(row["artifacts"][0]["messageId"], "assistant");
    }
    #[test]
    fn stale_account_and_generation_do_not_appear_in_current_directory() {
        let mut s = snap();
        assert!(current_scope(&s, 0, 0));
        assert!(!current_scope(&s, 1, 0));
        assert!(!current_scope(&s, 0, 1));
        s.native_ext["codexOwner"]["generation"] = json!(3);
        assert!(!current_scope(&s, 0, 0));
    }
    #[test]
    fn idle_without_native_receipt_is_not_complete() {
        let mut s = snap();
        s.run_state = RunState::default();
        s.messages[1].streaming = false;
        assert_ne!(observation(&s).unwrap().1["phase"], "completed");
        s.bridge_epoch = 8;
        assert_eq!(observation(&s).unwrap().1["phase"], "unconfirmed");
    }
}
