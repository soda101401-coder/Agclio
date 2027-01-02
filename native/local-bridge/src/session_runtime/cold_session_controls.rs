//! Read only the existing durable session observation. A provider catalog
//! supplies choices, not another conversation's selected settings.
use super::types::{ConfigOption, ProviderControlCatalog, ProviderId, SessionSnapshot};
use serde_json::{Map, Value, json};

pub(super) fn observed_options(snapshot: &SessionSnapshot) -> Vec<ConfigOption> {
    let mut options = snapshot.config_options.clone();
    if snapshot.key.provider != ProviderId::Dsh {
        return options;
    }
    // DSH publishes replacement control projections in nativeExt, rather
    // than ConfigUpdated. Preserve that native source even when its CLI sleeps.
    let ext = &snapshot.native_ext;
    let next = &ext["modelSelection"]["next"];
    let text = |v: &Value| v.as_str().filter(|s| !s.is_empty()).map(|s| json!(s));
    let model = next["provider"]
        .as_str()
        .zip(next["model"].as_str())
        .filter(|(p, m)| !p.is_empty() && !m.is_empty())
        .map(|(p, m)| json!(format!("{p}:{m}")));
    let effort = model.as_ref().map(|_| {
        next.get("reasoningEffort")
            .or_else(|| next.get("reasoning_effort"))
            .cloned()
            .unwrap_or(Value::Null)
    });
    let mode = ext["plan"]["active"]
        .as_bool()
        .map(|active| json!(if active { "plan" } else { "normal" }));
    let agent = if ext["agentPresetSelectable"] != false {
        text(&ext["agentPreset"])
            .or_else(|| text(&ext["agentPreset"]["id"]))
            .or_else(|| text(&ext["agentPreset"]["currentValue"]))
    } else {
        None
    };
    for (id, category, label, value) in [
        ("model", "model", "Model", model),
        ("reasoningEffort", "thought_level", "Reasoning", effort),
        (
            "permissionPreset",
            "permission",
            "Permission",
            text(&ext["permissions"]["currentValue"]),
        ),
        ("agentPreset", "agent_preset", "Agent preset", agent),
        ("mode", "mode", "Mode", mode),
    ] {
        if let Some(value) = value {
            if let Some(option) = options.iter_mut().find(|o| o.id == id) {
                option.value = value;
            } else {
                options.push(ConfigOption {
                    id: id.into(),
                    category: category.into(),
                    label: label.into(),
                    description: None,
                    control_type: Some("select".into()),
                    value,
                    choices: Vec::new(),
                });
            }
        } else {
            options.retain(|o| o.id != id);
        }
    }
    options
}

pub(super) fn values(snapshot: &SessionSnapshot) -> Map<String, Value> {
    observed_options(snapshot)
        .into_iter()
        .map(|o| (o.id, o.value))
        .collect()
}

pub(super) fn from_snapshot(snapshot: &SessionSnapshot) -> Option<ProviderControlCatalog> {
    let config_options = observed_options(snapshot);
    (!config_options.is_empty()).then_some(ProviderControlCatalog {
        provider: snapshot.key.provider,
        config_options,
        native_ext: Value::Null,
        model_bound_controls: Default::default(),
        model_control_meta: Default::default(),
    })
}

pub(super) fn overlay_cached(catalog: &mut ProviderControlCatalog, snapshot: &SessionSnapshot) {
    let observed = observed_options(snapshot);
    if snapshot.key.provider == ProviderId::Dsh
        && snapshot.native_ext["agentPresetSelectable"] == false
    {
        catalog.config_options.retain(|o| o.id != "agentPreset");
        for rows in catalog.model_bound_controls.values_mut() {
            rows.retain(|o| o.id != "agentPreset");
        }
    }
    for row in &mut catalog.config_options {
        let actual = observed.iter().find(|o| o.id == row.id);
        row.value = actual.map(|o| o.value.clone()).unwrap_or(Value::Null);
        if row.choices.is_empty() {
            if let Some(actual) = actual {
                row.choices = actual.choices.clone();
            }
        }
        // The cache may carry a different draft's default-selection marker.
        // Null is an observed default only with an actual session option.
        for choice in row.choices.iter_mut().filter_map(Value::as_object_mut) {
            if choice.get("value").is_some_and(Value::is_null) {
                choice.remove("nativeSelected");
                if actual.is_some()
                    && row.value.is_null()
                    && matches!(
                        (snapshot.key.provider, row.id.as_str()),
                        (ProviderId::Dsh, "reasoningEffort") | (ProviderId::Opencode, "variant")
                    )
                {
                    choice.insert("nativeSelected".into(), json!(true));
                }
            }
        }
    }
    for option in observed {
        if !catalog.config_options.iter().any(|row| row.id == option.id) {
            catalog.config_options.push(option);
        }
    }
}


fn scalar(v:&Value)->Option<&str>{v.as_str().filter(|s|!s.is_empty())}
fn choice_id(v:&Value)->Option<&str>{scalar(&v["id"]).or_else(||scalar(&v["value"])).or_else(||scalar(v))}
fn rows(v:&Value)->Vec<Value>{v.as_array().cloned().unwrap_or_default()}
fn resolve_model<'a>(options:&'a [Value], id:&str)->Option<&'a Value>{
    let mut exact=options.iter().filter(|v|v.is_object()&&choice_id(v)==Some(id));
    if let Some(first)=exact.next(){return exact.next().is_none().then_some(first);}
    let mut alias=options.iter().filter(|v|v.is_object()&&v["catalogKey"].as_str()==Some(id));
    let first=alias.next()?;alias.next().is_none().then_some(first)
}
fn set_option(rows:&mut Vec<ConfigOption>,option:ConfigOption){
    if let Some(pos)=rows.iter().position(|o|o.id==option.id){rows[pos]=option;}else{rows.push(option);}
}
fn contains_value(row:&Value,value:&Value)->bool{
    row==value || row.get("id")==Some(value)||row.get("value")==Some(value)
}
fn observed_value(option:&mut ConfigOption,value:Option<&Value>,null_default:bool){
    option.value=value.cloned().unwrap_or(Value::Null);
    for row in option.choices.iter_mut().filter_map(Value::as_object_mut){
        if row.get("value").is_some_and(Value::is_null){
            row.remove("nativeSelected");
            if value.is_some_and(Value::is_null)&&null_default{row.insert("nativeSelected".into(),json!(true));}
        }
    }
}

/// The same native capability authority used for session choices. A known
/// empty capability can retire an old control; unknown is not unsupported.
pub(super) fn unsupported_session_controls(catalog:&ProviderControlCatalog,snapshot:&SessionSnapshot)->Vec<String>{
    let actual=observed_options(snapshot);
    let selected=actual.iter().find(|o|o.id=="model"||o.category=="model").and_then(|o|scalar(&o.value))
        .map(str::to_owned).or_else(||super::at_rest_catalog::selected_catalog_model(catalog)).unwrap_or_default();
    let model=catalog.config_options.iter().find(|o|o.id=="model"||o.category=="model")
        .and_then(|o|resolve_model(&o.choices,&selected)).and_then(choice_id).unwrap_or(&selected);
    let bound=catalog.model_bound_controls.get(model).map(Vec::as_slice).unwrap_or(&[]);
    let meta=catalog.model_control_meta.get(model);
    ["effort","reasoningEffort","variant","thinking"].into_iter().filter(|id|{
        if catalog.provider==ProviderId::Agy && *id=="thinking"{return true;}
        !bound.iter().any(|o|o.id==*id&&!o.choices.is_empty()) && super::at_rest_catalog::model_control_known(meta,id)
    }).map(str::to_owned).collect()
}

/// Session-only projection. All inputs are already scoped by get_provider_controls:
/// the current native snapshot and its provider catalog. This does not mutate the
/// native session, wake a driver, or seed draft defaults.
pub(super) fn session_options(catalog:&ProviderControlCatalog,snapshot:&SessionSnapshot,cached:bool)->Vec<ConfigOption>{
    let actual=observed_options(snapshot);
    let mut result=Vec::new();
    for option in &catalog.config_options{set_option(&mut result,option.clone());}
    let Some(base)=catalog.config_options.iter().find(|o|o.id=="model") else{return result;};
    let observed=base.value.as_str().map(str::to_owned).or_else(||super::at_rest_catalog::selected_catalog_model(catalog));
    let observed_model=observed.as_deref().and_then(|id|resolve_model(&base.choices,id)).and_then(choice_id)
        .or(observed.as_deref()).unwrap_or("");
    let selected=actual.iter().find(|o|o.id=="model"||o.category=="model").and_then(|o|scalar(&o.value)).unwrap_or(observed_model);
    let model=resolve_model(&base.choices,selected);
    let model_id=model.and_then(choice_id).unwrap_or(selected);
    let raw=model.map(|m|&m["native"]).unwrap_or(&Value::Null);
    let bound=catalog.model_bound_controls.get(model_id).map(Vec::as_slice).unwrap_or(&[]);
    let meta=catalog.model_control_meta.get(model_id);
    if catalog.provider==ProviderId::Agy {
        if let Some(id)=model.and_then(choice_id){let mut option=base.clone();option.value=json!(id);set_option(&mut result,option);}
    }
    let project=|result:&mut Vec<ConfigOption>,id:&str,category:&str,label:&str,legacy:Vec<Value>,kind:&str,known:bool|{
        let structured=bound.iter().rev().find(|o|o.id==id);
        let authority=super::at_rest_catalog::model_control_known(meta,id);
        let prior=result.iter().find(|o|o.id==id).cloned();
        let advertised=structured.filter(|o|!o.choices.is_empty()).map(|o|o.choices.clone())
            .unwrap_or_else(||if authority{Vec::new()}else{legacy});
        let choices:Vec<_>=advertised.into_iter().map(|mut row|{
            let marker=prior.as_ref().filter(|_|model_id==observed_model).and_then(|p|
                p.choices.iter().find(|r|choice_id(r)==choice_id(&row))).and_then(|r|r.get("nativeSelected"));
            if let (Some(mark),Some(obj))=(marker,row.as_object_mut()){obj.insert("nativeSelected".into(),mark.clone());}
            row
        }).collect();
        if choices.is_empty(){
            if known||model_id!=observed_model||prior.as_ref().is_none_or(|p|p.choices.is_empty()){
                result.retain(|o|o.id!=id);
            }
            return;
        }
        let value=prior.as_ref().filter(|_|model_id==observed_model).map(|o|&o.value)
            .filter(|v|!v.is_null()&&choices.iter().any(|row|contains_value(row,v))).cloned().unwrap_or(Value::Null);
        let mut option=structured.cloned().or(prior).unwrap_or(ConfigOption{
            id:id.into(),category:category.into(),label:label.into(),description:None,control_type:None,value:Value::Null,choices:Vec::new()});
        option.value=value;option.choices=choices;
        option.control_type=structured.and_then(|o|o.control_type.clone()).or_else(||Some(kind.into()));
        set_option(result,option);
    };
    let effort_known=meta.and_then(|m|m.efforts_known);
    match catalog.provider{
        ProviderId::Claude=>{
            project(&mut result,"effort","thought_level","Effort",rows(&raw["supportedEffortLevels"]),"select",effort_known.unwrap_or(raw["supportedEffortLevels"].is_array()));
            if raw["supportsAutoMode"]!=true{
                if let Some(permission)=result.iter_mut().find(|o|o.id=="permission_mode"){
                    permission.choices.retain(|row|choice_id(row)!=Some("auto"));
                }
            }
        },
        ProviderId::Codex=>{
            let efforts=rows(&raw["supportedReasoningEfforts"]).into_iter().filter_map(|r|r.get("reasoningEffort").filter(|v|scalar(v).is_some()).cloned()).collect();
            project(&mut result,"effort","thought_level","Reasoning Effort",efforts,"select",effort_known.unwrap_or(raw["supportedReasoningEfforts"].is_array()));
            project(&mut result,"serviceTier","speed","Speed",Vec::new(),"select",false);
        },
        ProviderId::Opencode=>{
            let variants=model.map(|m|rows(&m["variants"])).unwrap_or_default();
            let choices=if variants.is_empty(){vec![]}else{std::iter::once(json!({"id":"default","label":"Default","value":null})).chain(variants).collect()};
            project(&mut result,"variant","thought_level","Variant",choices,"select",effort_known.unwrap_or(model.is_some_and(|m|m["variants"].is_array())));
        },
        ProviderId::Dsh=>project(&mut result,"reasoningEffort","thought_level","Reasoning",model.map(|m|rows(&m["reasoningEfforts"])).unwrap_or_default(),"select",effort_known.unwrap_or(model.is_some_and(|m|m["reasoningEfforts"].is_array()))),
        ProviderId::Agy=>result.retain(|o|o.id!="thinking"),
        _=>{}
    }
    for o in bound.iter().filter(|o|!o.choices.is_empty() && !(catalog.provider==ProviderId::Agy&&o.id=="thinking")){
        project(&mut result,&o.id,&o.category,&o.label,vec![],o.control_type.as_deref().unwrap_or("select"),false);
    }
    let dsh_hidden=catalog.provider==ProviderId::Dsh && snapshot.native_ext["agentPresetSelectable"]==false;
    result.retain(|o|!dsh_hidden||o.id!="agentPreset");
    if cached{
        for candidate in &mut result{
            let observed=actual.iter().find(|o|o.id==candidate.id);
            if candidate.choices.is_empty(){if let Some(o)=observed{candidate.choices=o.choices.clone();}}
            let value=observed.map(|o|&o.value);
            let default=if catalog.provider==ProviderId::Dsh&&candidate.id=="reasoningEffort"&&value.is_some_and(Value::is_null){
                meta.and_then(|m|m.default_effort.as_ref()).map(|s|json!(s))
            }else{None};
            let null_default=matches!((catalog.provider,candidate.id.as_str()),(ProviderId::Dsh,"reasoningEffort")|(ProviderId::Opencode,"variant"));
            observed_value(candidate,default.as_ref().or(value),null_default);
        }
    }
    for option in actual{
        let explicitly_unsupported=(catalog.provider==ProviderId::Agy&&option.id=="thinking") ||
            (!bound.iter().any(|o|o.id==option.id&&!o.choices.is_empty()) && super::at_rest_catalog::model_control_known(meta,&option.id));
        if !explicitly_unsupported && !result.iter().any(|o|o.id==option.id){result.push(option);}
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::SessionKey;
    #[test]
    fn every_provider_can_display_its_saved_controls_without_a_directory() {
        for provider in [
            ProviderId::Codex,
            ProviderId::Claude,
            ProviderId::Opencode,
            ProviderId::Agy,
        ] {
            let mut snapshot =
                SessionSnapshot::empty(SessionKey::validated("work", provider, "s").unwrap());
            snapshot.config_options.push(ConfigOption {
                id: "model".into(),
                category: "model".into(),
                label: "Model".into(),
                description: None,
                control_type: None,
                value: json!("saved"),
                choices: vec![json!("saved")],
            });
            assert_eq!(
                from_snapshot(&snapshot).unwrap().config_options[0].value,
                "saved"
            );
            assert_eq!(values(&snapshot)["model"], "saved");
        }
    }
    #[test]
    fn dsh_uses_durable_native_selection_not_draft_defaults() {
        let mut snapshot =
            SessionSnapshot::empty(SessionKey::validated("work", ProviderId::Dsh, "s").unwrap());
        snapshot.native_ext = json!({"modelSelection":{"next":{"provider":"p","model":"m","reasoningEffort":"high"}},
            "permissions":{"currentValue":"read"},"plan":{"active":true},"agentPresetSelectable":false});
        let mut catalog = from_snapshot(&snapshot).unwrap();
        assert_eq!(values(&snapshot)["model"], "p:m");
        assert_eq!(values(&snapshot)["permissionPreset"], "read");
        assert_eq!(values(&snapshot)["mode"], "plan");
        assert_eq!(values(&snapshot)["reasoningEffort"], "high");
        catalog.config_options[0].value = json!("other:model");
        // A draft default may be selected, but isn't evidence of the session's choice.
        catalog.config_options[1].choices = vec![
            json!({"id":"default","value":null,"nativeSelected":true}),
            json!("high"),
        ];
        overlay_cached(&mut catalog, &snapshot);
        assert_eq!(catalog.config_options[0].value, "p:m");
        assert_eq!(catalog.config_options[1].value, "high");
        assert_eq!(
            catalog.config_options[1].choices[0].get("nativeSelected"),
            None
        );
        snapshot.native_ext["modelSelection"]["next"]
            .as_object_mut()
            .unwrap()
            .remove("reasoningEffort");
        overlay_cached(&mut catalog, &snapshot);
        assert_eq!(catalog.config_options[1].value, Value::Null);
        assert_eq!(catalog.config_options[1].choices[0]["nativeSelected"], true);
    }

    #[test]
    fn session_projection_uses_exact_model_and_observed_cached_values() {
        let mut snapshot=SessionSnapshot::empty(SessionKey::validated("work",ProviderId::Codex,"thread").unwrap());
        let option=|id:&str,value:Value,choices:Vec<Value>|ConfigOption{id:id.into(),category:if id=="model"{"model".into()}else{"thought_level".into()},label:id.into(),description:None,control_type:Some("select".into()),value,choices};
        snapshot.config_options=vec![option("model",json!("m"),vec![]),option("effort",json!("low"),vec![])];
        let mut catalog=ProviderControlCatalog{provider:ProviderId::Codex,config_options:vec![
            option("model",json!("m"),vec![json!({"id":"m"}),json!({"id":"other"})]),
            option("effort",json!("high"),vec![json!("high")])],native_ext:Value::Null,
            model_bound_controls:Default::default(),model_control_meta:Default::default()};
        catalog.model_bound_controls.insert("m".into(),vec![option("effort",Value::Null,vec![json!("low"),json!("high")])]);
        let cached=session_options(&catalog,&snapshot,true);
        let effort=cached.iter().find(|o|o.id=="effort").unwrap();
        assert_eq!(effort.value,"low");
        assert_eq!(effort.choices,vec![json!("low"),json!("high")]);
        assert_eq!(session_options(&catalog,&snapshot,false).iter().find(|o|o.id=="effort").unwrap().value,"high");
        catalog.model_bound_controls.clear();
        catalog.model_control_meta.insert("m".into(),crate::session_runtime::types::ModelControlMeta{efforts_known:Some(true),..Default::default()});
        assert!(!session_options(&catalog,&snapshot,true).iter().any(|o|o.id=="effort"));
    }
}
