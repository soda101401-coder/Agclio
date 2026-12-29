//! Session/follow baseline and the existing session/control stream share one DSH projection owner.
use super::*;

// These are rendered projections, not an execution allowlist. Missing keys in a
// live change frame are unchanged; missing keys in a full baseline are absent.
const CONTROL_KEYS: &[&str] = &[
    "modelSelection", "permissions", "plan", "agentPreset", "agentPresetSelectable",
    "userQuestions", "todos", "actionCards", "goal", "inbox",
];

fn action_cards(view: &Value) -> Value {
    let Some(proposals) = view["proposals"].as_object() else {
        return if view.is_array() { view.clone() } else { Value::Null };
    };
    let mut cards: Vec<_> = proposals.iter().filter_map(|(id, proposal)| {
        let mut row = proposal.as_object()?.clone();
        if row.get("cardId").and_then(Value::as_str) != Some(id.as_str()) { return None; }
        let decision = &view["decisions"][id];
        if decision["cardId"].as_str() == Some(id.as_str()) && decision["action"] == proposal["action"] {
            row.insert("phase".into(), decision["phase"].clone());
            row.insert("decision".into(), decision.clone());
        }
        Some(Value::Object(row))
    }).collect();
    cards.sort_by_key(|row| row["turn"].as_u64().unwrap_or(0));
    Value::Array(cards)
}

fn projection_value(name: &str, value: &Value) -> Value {
    if name == "actionCards" { action_cards(value) } else { value.clone() }
}

fn baseline_patch(values: &serde_json::Map<String, Value>) -> serde_json::Map<String, Value> {
    CONTROL_KEYS.iter().map(|&name| {
        (name.to_owned(), projection_value(name, values.get(name).unwrap_or(&Value::Null)))
    }).collect()
}

fn changes_patch(changes: &[Value]) -> serde_json::Map<String, Value> {
    changes.iter().filter_map(|change| {
        let name = change["key"].as_str()?;
        if !CONTROL_KEYS.contains(&name) { return None; }
        Some((name.to_owned(), projection_value(name, change.get("val")?)))
    }).collect()
}

pub(super) fn project_control_baseline(store: &SessionStore, key: &SessionKey, baseline: &Value) {
    let (Some(seq), Some(values)) = (baseline["asOfSeq"].as_u64(), baseline["values"].as_object()) else { return };
    project_controls(store, key, seq, baseline_patch(values));
}

pub(super) fn project_control_frame(store: &SessionStore, keys: Vec<SessionKey>, frame: &Value) {
    match frame["type"].as_str() {
        Some("baseline") => {
            let Some(projections) = frame["value"]["projections"].as_object() else { return };
            for key in keys {
                if let Some(baseline) = projections.get(&key.conversation_id) {
                    project_control_baseline(store, &key, baseline);
                }
            }
        }
        Some("projection") => {
            let (Some(session_id), Some(seq), Some(changes)) =
                (frame["sessionId"].as_str(), frame["seq"].as_u64(), frame["changes"].as_array()) else { return };
            let Some(key) = keys.iter().find(|key| key.conversation_id == session_id) else { return };
            project_controls(store, key, seq, changes_patch(changes));
        }
        _ => {}
    }
}

fn project_controls(store: &SessionStore, key: &SessionKey, seq: u64, mut patch: serde_json::Map<String, Value>) {
    if patch.is_empty() { return; }
    if let Some(previous) = store.snapshot(key).map(|snapshot| snapshot.native_ext) {
        if previous["dshControlSeq"].as_u64().is_some_and(|seen| seen >= seq) { return; }
        // Native publishes replacement values; the shared delta applies a merge patch.
        for (name, next) in &mut patch {
            clear_absent_fields(&previous[name], next);
        }
    }
    if let Some(questions) = patch.get("userQuestions") {
        let requests = commands::dsh_continued_requests(store, key, questions);
        patch.insert("interactionRequests".into(), requests);
    }
    let todos = patch.get("todos").cloned();
    patch.insert("dshControlSeq".into(), json!(seq));
    let applied = store.apply_delta_if(key, SessionDelta::NativeExtPatched { patch: Value::Object(patch) },
        |current| current.is_none_or(|snapshot| snapshot.native_ext["dshControlSeq"].as_u64().is_none_or(|seen| seen < seq)));
    if applied.is_some() {
        if let Some(todos) = todos {
            super::super::subagent_projection::project_dsh_todos(store, key, &todos);
        }
    }
}

fn clear_absent_fields(previous: &Value, next: &mut Value) {
    if let (Some(previous), Some(next)) = (previous.as_object(), next.as_object_mut()) {
        for (field, prior) in previous {
            clear_absent_fields(prior, next.entry(field.clone()).or_insert(Value::Null));
        }
    }
}

pub(super) fn confirm_card_result(reply: &Value, card_id: &Value) -> Result<(), DriverError> {
    match reply["status"].as_str() {
        Some("accepted") => Ok(()),
        Some("settled") if reply["decision"]["cardId"] == *card_id && reply["decision"]["phase"].is_string() => {
            let decision = &reply["decision"];
            match decision["phase"].as_str() {
                Some("failed" | "unconfirmed") => Err(DriverError::internal(format!("DSH action card {}: {}",
                    decision["phase"].as_str().unwrap_or("unknown"), decision["data"]["errorCode"].as_str().unwrap_or("see native decision")))),
                _ => Ok(()),
            }
        },
        Some("refused") => Err(DriverError::conflict(format!("DSH action card refused: {}",
            reply["reason"].as_str().unwrap_or("no reason")))),
        Some("unconfirmed") => Err(DriverError::internal(format!("DSH action card outcome unconfirmed: {}",
            reply["reason"].as_str().unwrap_or("no reason")))),
        _ => Err(DriverError::internal("DSH did not confirm this action card")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn live_projection_replaces_all_changed_values_and_preserves_others() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Dsh, "s1").unwrap();
        project_control_baseline(&store,&key,&json!({"asOfSeq":1,"values":{
            "todos":[{"content":"old","status":"pending"}],"goal":{"id":"g","revision":1},
            "inbox":{"old":true},"actionCards":{"proposals":{},"decisions":{}}
        }}));
        project_control_frame(&store,vec![key.clone()],&json!({"type":"projection","sessionId":"s1","seq":2,"changes":[
            {"key":"todos","val":[{"content":"new","status":"completed"}]},
            {"key":"actionCards","val":{"proposals":{"c":{"cardId":"c","turn":2,"action":"enable_official_plugin","title":"Plugin","brief":"b","details":{"name":"p"}}},"decisions":{"c":{"cardId":"c","action":"enable_official_plugin","phase":"enabled"}}}},
            {"key":"goal","val":{"id":"g","revision":2}}
        ]}));
        let snap = store.snapshot(&key).unwrap();
        assert_eq!(snap.plans[0].entries[0].content,"new");
        assert_eq!(snap.native_ext["actionCards"][0]["phase"],"enabled");
        assert_eq!(snap.native_ext["goal"]["revision"],2);
        assert_eq!(snap.native_ext["inbox"]["old"],true);
        project_control_baseline(&store,&key,&json!({"asOfSeq":1,"values":{}}));
        assert_eq!(store.snapshot(&key).unwrap().plans[0].entries[0].content,"new");
        project_control_frame(&store,vec![key.clone()],&json!({"type":"projection","sessionId":"s1","seq":3,"changes":[
            {"key":"todos","val":null},{"key":"actionCards","val":{"proposals":{},"decisions":{}}},{"key":"goal","val":null}
        ]}));
        let snap = store.snapshot(&key).unwrap();
        assert!(snap.plans.is_empty());
        assert!(snap.native_ext["goal"].is_null());
        assert_eq!(snap.native_ext["actionCards"],json!([]));
        assert_eq!(snap.native_ext["inbox"]["old"],true);
    }

    #[test]
    fn actual_card_receipts_are_not_fake_success() {
        assert!(confirm_card_result(&json!({"status":"accepted"}),&json!("c")).is_ok());
        assert!(confirm_card_result(&json!({"status":"settled","decision":{"cardId":"c","phase":"enabled"}}),&json!("c")).is_ok());
        for reply in [
            json!({"status":"refused","reason":"not-live-root"}),
            json!({"status":"unconfirmed","reason":"closing"}),
            json!({"status":"settled","decision":{"cardId":"other","phase":"enabled"}}),json!({"accepted":true})] {
            assert!(confirm_card_result(&reply,&json!("c")).is_err());
        }
    }
}
