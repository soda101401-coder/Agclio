//! Display-only projection of a native realtime handoff. Never change raw text or
//! infer the source from XML alone: legacy typed user content may look identical.
use super::*;
use sha2::{Digest, Sha256};

pub(super) fn raw_digest(text: &str) -> String {
    format!("{:x}", Sha256::digest(text.as_bytes()))
}

fn decode(value: &str) -> Option<String> {
    let decoded = value
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&");
    let encoded = decoded
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;");
    (encoded == value).then_some(decoded)
}

fn delegation(text: &str) -> Option<(String, String)> {
    let body = text
        .trim()
        .strip_prefix("<realtime_delegation>")?
        .strip_suffix("</realtime_delegation>")?
        .trim();
    let body = body.strip_prefix("<input>")?;
    let (input, rest) = body.split_once("</input>")?;
    let input = decode(input)?;
    if input.trim().is_empty() {
        return None;
    }
    let rest = rest.trim();
    let transcript = if rest.is_empty() {
        String::new()
    } else {
        decode(
            rest.strip_prefix("<transcript_delta>")?
                .strip_suffix("</transcript_delta>")?,
        )?
    };
    Some((input, transcript))
}

fn fingerprint(input: &str, transcript: &str) -> String {
    raw_digest(&json!([input, transcript]).to_string())
}

fn legacy_receipt(item: &Value, turn: &str) -> Option<Value> {
    if item["type"] != "handoff_request" {
        return None;
    }
    let id = item["handoff_id"]
        .as_str()
        .filter(|id| !id.is_empty() && id.len() <= 256)?;
    let input = item["input_transcript"]
        .as_str()
        .filter(|s| !s.trim().is_empty())?;
    let transcript = item["active_transcript"]
        .as_array()?
        .iter()
        .map(|entry| {
            let role = entry["role"].as_str()?;
            if !matches!(role, "user" | "assistant") {
                return None;
            }
            Some(format!("{role}: {}", entry["text"].as_str()?))
        })
        .collect::<Option<Vec<_>>>()?
        .join("\n");
    Some(json!({"handoffId":id,"turnId":turn,"fingerprint":fingerprint(input,&transcript)}))
}

fn set_presentation(message: &mut SessionMessage, source: &str, mode: Option<&str>) -> bool {
    if message.role != "user" {
        return false;
    }
    let Some((display, _)) = delegation(&message.text) else {
        return false;
    };
    if !message.meta.is_object() {
        message.meta = json!({});
    }
    message.meta["codexRealtimePresentation"] =
        json!({"source":source,"displayText":display,"rawDigest":raw_digest(&message.text)});
    if mode == Some("steer") {
        message.meta["isSupplement"] = json!(true)
    }
    true
}

/// Native live evidence can arrive before or after the ordinary user item. Match
/// the complete native handoff fields and the exact active turn, once, with no
/// caller-chosen client ID. Unknown/ambiguous historical XML stays literal.
pub(super) fn observe_handoff(
    store: &SessionStore,
    key: &SessionKey,
    item: &Value,
    apply: &impl Fn(&SessionKey, SessionDelta),
) {
    let Some(snapshot) = store.snapshot(key) else {
        return;
    };
    if !matches!(
        snapshot.run_state.phase,
        RunPhase::Running | RunPhase::WaitingApproval
    ) {
        return;
    }
    let Some(turn) = snapshot.run_state.active_turn_id.as_deref() else {
        return;
    };
    let Some(receipt) = legacy_receipt(item, turn) else {
        return;
    };
    let mut proofs = snapshot.native_ext["codexRealtimeProofs"]
        .as_array()
        .cloned()
        .unwrap_or_default();
    proofs.retain(|p| p["turnId"] == turn);
    if proofs
        .iter()
        .any(|p| p["handoffId"] == receipt["handoffId"])
    {
        return;
    }
    if proofs.len() >= 64 {
        return;
    }
    proofs.push(receipt);
    apply(
        key,
        SessionDelta::NativeExtPatched {
            patch: json!({"codexRealtimeProofs":proofs}),
        },
    );
    reconcile(store, key, apply);
}

pub(super) fn reconcile(
    store: &SessionStore,
    key: &SessionKey,
    apply: &impl Fn(&SessionKey, SessionDelta),
) {
    if !store
        .inspect_snapshot(key, |snapshot| {
            snapshot.native_ext["codexRealtimeProofs"]
                .as_array()
                .is_some_and(|proofs| proofs.iter().any(|proof| proof["messageId"].is_null()))
        })
        .unwrap_or(false)
    {
        return;
    }
    let Some(snapshot) = store.snapshot(key) else {
        return;
    };
    let Some(mut proofs) = snapshot.native_ext["codexRealtimeProofs"]
        .as_array()
        .cloned()
    else {
        return;
    };
    let mut changed = false;
    let all_proofs = proofs.clone();
    for proof in proofs.iter_mut() {
        if proof["messageId"].is_string() {
            continue;
        }
        let Some(turn) = proof["turnId"].as_str() else {
            continue;
        };
        let Some(expected) = proof["fingerprint"].as_str() else {
            continue;
        };
        if all_proofs.iter().any(|other| {
            other["handoffId"] != proof["handoffId"]
                && other["turnId"] == turn
                && other["fingerprint"] == expected
        }) {
            continue;
        }
        let candidates = snapshot
            .messages
            .iter()
            .filter(|msg| {
                msg.role == "user"
                    && msg.turn_id.as_deref() == Some(turn)
                    && msg.meta["clientMessageId"].as_str().is_none()
                    && delegation(&msg.text)
                        .is_some_and(|(input, delta)| fingerprint(&input, &delta) == expected)
            })
            .collect::<Vec<_>>();
        if let [message] = candidates.as_slice() {
            let mut message = (**message).clone();
            if set_presentation(&mut message, "legacyHandoffReceipt", None) {
                proof["messageId"] = json!(message.id);
                apply(key, SessionDelta::MessageUpsert { message });
                changed = true;
            }
        }
    }
    if changed {
        apply(
            key,
            SessionDelta::NativeExtPatched {
                patch: json!({"codexRealtimeProofs":proofs}),
            },
        );
    }
}

pub(super) fn preserve(previous: &SessionMessage, message: &mut SessionMessage) {
    if previous.id != message.id
        || previous.turn_id != message.turn_id
        || previous.text != message.text
    {
        return;
    }
    let proof = &previous.meta["codexRealtimePresentation"];
    if proof.is_object() && proof["rawDigest"].as_str() == Some(raw_digest(&message.text).as_str())
    {
        if !message.meta.is_object() {
            message.meta = json!({});
        }
        message.meta["codexRealtimePresentation"] = proof.clone();
    }
}

/// Rollout evidence is native metadata aligned to the exact item and turn, with
/// the raw content digest checked against the app-server history projection.
pub(super) fn hydrate(
    snapshot: &mut SessionSnapshot,
    rollout: &std::collections::BTreeMap<String, Value>,
) {
    for message in &mut snapshot.messages {
        let Some(turn) = message.turn_id.as_deref() else {
            continue;
        };
        let Some(receipt) = rollout
            .get(turn)
            .and_then(|row| row["realtimePresentationItems"].get(&message.id))
        else {
            continue;
        };
        if receipt["rawDigest"].as_str() == Some(raw_digest(&message.text).as_str()) {
            set_presentation(message, "rolloutReceipt", receipt["mode"].as_str());
        }
    }
}

pub(super) fn mark_live_supplement(snapshot: &SessionSnapshot, message: &mut SessionMessage) {
    if message.role != "user" {
        return;
    }
    let Some(turn) = message.turn_id.as_deref() else {
        return;
    };
    let index = snapshot
        .messages
        .iter()
        .position(|old| old.id == message.id)
        .unwrap_or(snapshot.messages.len());
    if snapshot.messages[..index]
        .iter()
        .any(|old| old.role == "user" && old.turn_id.as_deref() == Some(turn))
    {
        if !message.meta.is_object() {
            message.meta = json!({});
        }
        message.meta["isSupplement"] = json!(true);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn msg(id: &str, turn: &str, text: &str) -> SessionMessage {
        SessionMessage {
            id: id.into(),
            role: "user".into(),
            text: text.into(),
            turn_id: Some(turn.into()),
            thought: None,
            tool_calls: vec![],
            blocks: vec![],
            content_rev: 0,
            streaming: false,
            meta: Value::Null,
            updated_at_ms: 0,
        }
    }
    #[test]
    fn exact_receipt_decodes_only_user_field_without_changing_native_text() {
        let raw="<realtime_delegation>\n  <input>你 &amp; &lt;x&gt;</input>\n  <transcript_delta>user: 你 &amp; &lt;x&gt;\nassistant: hidden</transcript_delta>\n</realtime_delegation>";
        let receipt=legacy_receipt(&json!({"type":"handoff_request","handoff_id":"h","input_transcript":"你 & <x>",
            "active_transcript":[{"role":"user","text":"你 & <x>"},{"role":"assistant","text":"hidden"}]}),"turn").unwrap();
        let (input, delta) = delegation(raw).unwrap();
        assert_eq!(receipt["fingerprint"], fingerprint(&input, &delta));
        let mut typed = msg("i", "turn", raw);
        assert!(set_presentation(
            &mut typed,
            "rolloutReceipt",
            Some("steer")
        ));
        assert_eq!(
            typed.meta["codexRealtimePresentation"]["displayText"],
            "你 & <x>"
        );
        assert_eq!(typed.text, raw);
        assert_eq!(typed.meta["isSupplement"], true);
        assert!(delegation(
            "<realtime_delegation><input>typed</input><extra/></realtime_delegation>"
        )
        .is_none());
    }
}
