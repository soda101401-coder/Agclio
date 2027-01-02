//! Session/follow baseline and the existing session/control stream share one DSH projection owner.
use super::*;

// These are rendered projections, not an execution allowlist. Missing keys in a
// live change frame are unchanged; missing keys in a full baseline are absent.
const CONTROL_KEYS: &[&str] = &[
    "modelSelection", "permissions", "plan", "agentPreset", "agentPresetSelectable",
    "userQuestions", "todos", "actionCards", "goal", "inbox", "title",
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
    CONTROL_KEYS.iter().filter(|&&name| name != "title" || values.contains_key(name)).map(|&name| {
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
    let previous = store.inspect_snapshot(key, |snapshot| snapshot.native_ext.clone());
    let owner = previous.as_ref().and_then(|ext| ext.get("dshOwner")).cloned();
    if let Some(previous) = previous {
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
    patch.insert("dshControlSeq".into(), json!(seq));
    // Sequence and todo-plan replacement commit inside one native reducer revision.
    let _ = store.apply_delta_if(key, SessionDelta::NativeExtPatched { patch: Value::Object(patch) },
        |current| match current {
            None => owner.is_none(),
            Some(snapshot) => snapshot.native_ext.get("dshOwner") == owner.as_ref() &&
                snapshot.native_ext["dshControlSeq"].as_u64().is_none_or(|seen| seen < seq),
        });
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
    fn todos_are_one_atomic_control_revision_and_never_a_second_native_ext_store() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Dsh, "atomic-todos").unwrap();
        let (mut rx, _) = store.subscribe(&key, None);
        project_control_baseline(&store, &key, &json!({"asOfSeq":10,"values":{
            "todos":[{"content":"review","status":"in_progress"}]
        }}));
        let event = rx.try_recv().expect("one native control event");
        let snapshot = store.snapshot(&key).unwrap();
        assert_eq!(event.revision, snapshot.revision);
        assert_eq!(event.resolved_plans.as_ref(), Some(&snapshot.plans));
        assert!(snapshot.native_ext.get("todos").is_none());
        assert!(matches!(&event.delta, SessionDelta::NativeExtPatched { patch } if patch.get("todos").is_none()));
        assert!(rx.try_recv().is_err());
        project_control_baseline(&store, &key, &json!({"asOfSeq":9,"values":{"todos":[]}}));
        assert!(rx.try_recv().is_err());
        assert_eq!(store.snapshot(&key).unwrap().plans[0].entries[0].content,"review");

        // Official turn/end leaves the standing todo projection; the next
        // turn/start control publication explicitly clears it.
        project_control_frame(&store, vec![key.clone()], &json!({"type":"projection","sessionId":"atomic-todos","seq":11,"changes":[
            {"key":"plan","val":{"active":false,"pending":false}}
        ]}));
        let unrelated = rx.try_recv().unwrap();
        assert!(unrelated.resolved_plans.is_none());
        assert_eq!(store.snapshot(&key).unwrap().plans.len(), 1);
        project_control_frame(&store, vec![key.clone()], &json!({"type":"projection","sessionId":"atomic-todos","seq":12,"changes":[
            {"key":"todos","val":null}
        ]}));
        let cleared = rx.try_recv().unwrap();
        assert_eq!(cleared.resolved_plans.as_ref().unwrap().len(), 0);
        assert!(store.snapshot(&key).unwrap().plans.is_empty());
        assert!(rx.try_recv().is_err());
    }

    #[test]
    fn native_title_projection_updates_same_session_and_rejects_older_baseline() {
        let store=SessionStore::new();
        let key=SessionKey::validated("default",ProviderId::Dsh,"s1").unwrap();
        store.apply_delta(&key,SessionDelta::NativeExtPatched{
            patch:json!({"title":"Manual title","modelSelection":{"next":{"model":"m"}}})
        });
        project_control_baseline(&store,&key,&json!({"asOfSeq":1,"values":{"goal":{"revision":1}}}));
        assert_eq!(store.snapshot(&key).unwrap().native_ext["title"],"Manual title");
        project_control_baseline(&store,&key,&json!({"asOfSeq":2,"values":{"title":"Fallback","goal":{"revision":1}}}));
        project_control_frame(&store,vec![key.clone()],&json!({"type":"projection","sessionId":"s1","seq":3,"changes":[
            {"key":"title","val":"New native title"},{"key":"goal","val":{"revision":2}}
        ]}));
        let owner=super::super::EndpointOwner::Hosted{runtime_id:"linux".into(),generation:"g1".into()};
        let mut chat=super::super::transcript::FollowTranscript::default();
        super::super::project_follow_frame(&store,&key,&json!({
            "type":"snapshot","projections":{"asOfSeq":2,"values":{"title":"Fallback"}}
        }),&owner,&mut chat);
        let snap=store.snapshot(&key).unwrap();
        assert_eq!(snap.native_ext["title"],"New native title");
        assert_eq!(snap.native_ext["goal"]["revision"],2);
        project_control_frame(&store,vec![key.clone()],&json!({"type":"projection","sessionId":"another","seq":4,"changes":[{"key":"title","val":"Foreign"}]}));
        assert_eq!(store.snapshot(&key).unwrap().native_ext["title"],"New native title");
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

pub(super) struct DshModelControlProjection {
    pub(super) model_choices: Vec<Value>,
    pub(super) effort_choices: Vec<Value>,
    pub(super) observed_effort: Value,
    pub(super) model_bound_controls: std::collections::BTreeMap<String, Vec<crate::session_runtime::types::ConfigOption>>,
    pub(super) model_control_meta: std::collections::BTreeMap<String, crate::session_runtime::types::ModelControlMeta>,
}

pub(super) fn project_model_controls(model_catalog: &Value, current: &Value, current_id: Option<&str>) -> DshModelControlProjection {
    let option=|id:&str,category:&str,label:&str,value:Value,choices:Vec<Value>|crate::session_runtime::types::ConfigOption{id:id.into(),category:category.into(),label:label.into(),description:None,control_type:Some("select".into()),value,choices};
 let mut model_choices=Vec::new(); let mut effort_choices=Vec::new(); let mut model_bound_controls=std::collections::BTreeMap::new(); let mut model_control_meta=std::collections::BTreeMap::new();  let mut observed_effort=current.get("reasoningEffort").or_else(||current.get("reasoning_effort")).cloned().unwrap_or(Value::Null);
for p in model_catalog["providers"].as_array().into_iter().flatten() {
    if p["available"]==false { continue; }
    for m in p["models"].as_array().into_iter().flatten() {
        let (Some(pid),Some(id))=(m["providerId"].as_str(),m["modelId"].as_str()) else { continue; };
        let target=format!("{pid}:{id}"); let mut efforts=m["reasoningEffortChoices"].as_array().cloned().unwrap_or_default();
        let default_effort=m["defaultReasoningEffort"].as_str().map(str::to_owned);
        if !efforts.is_empty()&&default_effort.is_none(){efforts.insert(0,json!({"id":"default","value":null,"label":"Provider default","nativeSelected":current_id==Some(target.as_str())&&observed_effort.is_null()}));}
        model_control_meta.insert(target.clone(),crate::session_runtime::types::ModelControlMeta{efforts_known:m["effortsKnown"].as_bool(),thinking_known:None,default_effort:default_effort.clone()});
        let mut bound=Vec::new(); if !efforts.is_empty(){bound.push(option("reasoningEffort","thought_level","Reasoning",default_effort.clone().map(|e|json!(e)).unwrap_or(Value::Null),efforts.clone()));}
        model_bound_controls.insert(target.clone(),bound); if current_id==Some(target.as_str()){if observed_effort.is_null(){if let Some(default)=default_effort.as_ref(){observed_effort=json!(default);}}effort_choices=efforts.clone();}
        model_choices.push(json!({"id":target,"value":target,"label":m["displayName"],"provider":pid,"providerLabel":m["providerName"],"reasoningEfforts":efforts,"defaultReasoningEffort":default_effort,"contextWindow":m["contextWindow"],"modelId":id,"maxOutputTokens":m["maxOutputTokens"],"supportsImages":m["supportsImages"]}));
    }
}
    DshModelControlProjection { model_choices, effort_choices, observed_effort, model_bound_controls, model_control_meta }
}

#[cfg(test)]
mod model_directory_projection_tests {
    use super::*;
    use crate::protocols::dsh_dtos;
    #[test]
    fn model_controls_use_the_same_directory_without_exposing_disabled_groups() {
        let catalog=dsh_dtos::normalize_model_catalog(&json!({"groups":[
            {"id":"p","models":[{"id":"m","reasoning":{"efforts":["low","high"],"defaultEffort":"high"}},{"id":"fallback","reasoning":{"efforts":["low"]}}]},
            {"id":"disabled","available":false,"models":[{"id":"hidden"}]}
        ],"failures":[]}));
        let controls=project_model_controls(&catalog,&json!({"provider":"p","model":"m"}),Some("p:m"));
        assert_eq!(controls.model_choices.iter().map(|m|m["id"].as_str().unwrap()).collect::<Vec<_>>(),vec!["p:m","p:fallback"]);
        assert_eq!(controls.observed_effort,"high");
        assert_eq!(controls.effort_choices[1]["id"],"high");
        assert_eq!(controls.model_control_meta["p:m"].default_effort.as_deref(),Some("high"));
        assert_eq!(controls.model_bound_controls["p:fallback"][0].choices[0]["id"],"default");
        assert_eq!(catalog["providers"][1]["models"][0]["modelId"],"hidden");
    }
}


// The official agentPresets/list roster already separates offered presets and
// unavailable aliases; older directories may carry availability on each row.
// These are presentation semantics, not restrictions on native calls.
pub(super) fn project_presets(v: &Value, agent: bool) -> Vec<Value> {
    fn local(v: &Value) -> Option<&str> {
        v.as_str().filter(|s| !s.is_empty())
            .or_else(|| v["zh"].as_str()).or_else(|| v["zh-CN"].as_str())
            .or_else(|| v["en"].as_str())
            .or_else(|| v.as_object().and_then(|m| m.values().find_map(Value::as_str)))
    }
    let default = v["defaultId"].as_str().or_else(|| v["selectedId"].as_str());
    let item = |p: &Value, key: Option<&str>| {
        let id = p.as_str().or_else(|| p["id"].as_str()).or_else(|| p["value"].as_str())
            .or_else(|| p["key"].as_str()).or_else(|| p["name"].as_str()).or(key)?;
        if id.trim().is_empty() { return None; }
        if agent {
            let disabled_legacy = v["legacyEnabled"] == false &&
                (p["availability"] == "legacy" || v["legacyIds"].as_array()
                    .is_some_and(|ids| ids.iter().any(|row| row.as_str() == Some(id))));
            if p["availability"] == "hidden" || disabled_legacy
                || p.get("broken").is_some_and(|reason| !reason.is_null())
                || v["unavailable"].get(id).is_some() { return None; }
        }
        let label = local(&p["label"]).or_else(|| local(&p["title"]))
            .or_else(|| local(&p["name"])).unwrap_or(id);
        Some(json!({"id": id, "value": id, "label": label,
            "localizedLabel": p.get("label").or_else(|| p.get("title")).or_else(|| p.get("name")),
            "description": p["description"],
            "isDefault": p["isDefault"] == true || Some(id) == default}))
    };
    if let Some(arr) = v.as_array().or_else(|| ["presets","items","catalog","options","values","entries"]
        .iter().find_map(|k| v[*k].as_array())) {
        return arr.iter().filter_map(|p| item(p, None)).collect();
    }
    v.get("presets").or_else(|| v.get("catalog")).unwrap_or(v).as_object()
        .into_iter().flatten().filter(|(_,p)| p.is_object())
        .filter_map(|(k,p)| item(p, Some(k.as_str()))).collect()
}

#[cfg(test)]
mod roster_tests {
    use super::*;
    fn ids(rows: Vec<Value>) -> Vec<String> {
        rows.iter().map(|r| r["id"].as_str().unwrap().to_owned()).collect()
    }
    #[test]
    fn picker_uses_native_roster_and_does_not_offer_hidden_alias_or_broken() {
        let roster = json!({
            "presets": [{"id":"ptc","isDefault":true},{"id":"chat"},{"id":"custom","name":"My Mode"},
                {"id":"standard"},{"id":"broken","broken":"failed"}],
            "legacyEnabled":false,"legacyIds":["standard","cordis"],
            "unavailable":{"minimal":{"id":"minimal"},"cordis":{"id":"standard"}}
        });
        assert_eq!(ids(project_presets(&roster, true)), ["ptc","chat","custom"]);
        let rows = project_presets(&roster, true);
        assert_eq!(rows[2]["label"], "My Mode");
        assert_eq!(rows[0]["isDefault"], true);
    }
    #[test]
    fn preserves_advertised_legacy_and_custom_and_permission_catalog() {
        assert_eq!(ids(project_presets(&json!([{"id":"standard"},{"id":"chat"},{"id":"ptc"},
            {"id":"minimal"},{"id":"cordis"},{"id":"user-defined"}]), true)),
            ["standard","chat","ptc","minimal","cordis","user-defined"]);
        let roster = json!({"presets":[{"id":"standard","availability":"legacy"},
            {"id":"minimal","availability":"hidden"}],"legacyEnabled":true});
        assert_eq!(ids(project_presets(&roster, true)), ["standard"]);
        assert_eq!(ids(project_presets(&roster, false)), ["standard","minimal"]);
    }
}
