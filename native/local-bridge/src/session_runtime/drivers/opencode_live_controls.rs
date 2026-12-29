//! OpenCode native durable control changes and inventory invalidations.
use super::*;

/// Native events carry the full replacement value for the affected control,
/// not a request to change the CLI. Preserve unrelated controls.
fn native_selection(event: &Value, cfg: &mut OpenCodeSessionConfig) -> bool {
    let data = &event["data"];
    match event["type"].as_str() {
        Some("session.model.selected") => {
            let model = &data["model"];
            let Some((provider,id)) = model["providerID"].as_str().zip(model["id"].as_str()) else {return false};
            if provider.is_empty() || id.is_empty() || model.get("variant").is_some_and(|v| !v.is_null() && !v.is_string()) {return false}
            cfg.model=Some(format!("{provider}/{id}"));
            cfg.variant=model["variant"].as_str().map(str::to_owned);
        }
        Some("session.agent.selected") => {
            let Some(agent)=data["agent"].as_str().filter(|v| !v.is_empty()) else{return false};
            cfg.agent=Some(agent.to_owned());
        }
        Some("session.permissions") => {
            let Some(rules)=data["permissions"].as_array() else{return false};
            cfg.permission_mode=opencode_perms::MODES.iter().find(|mode|
                json!(opencode_perms::session_rules(mode,cfg.agent.as_deref().unwrap_or("")).unwrap_or_default())==json!(rules)
            ).map(|mode|(*mode).to_owned());
        }
        _=>return false,
    }
    true
}

fn inventory_kind(event: &Value) -> Option<&'static str> {
    match event["type"].as_str()? {
        "model.updated"|"config.updated"|"provider.updated"|"agent.updated"|"integration.updated"|"credential.updated"|"credential.switched"=>Some("openCodeCatalogChange"),
        "skill.updated"|"command.updated"=>Some("openCodeSlashChange"),
        "mcp.status.changed"|"mcp.tools.changed"|"mcp.resources.changed"=>Some("openCodeMcpChange"),
        "plugin.updated"=>Some("openCodePluginChange"),
        _=>None,
    }
}

/// Scope is supplied by the admitted native SSE transport, not by event data.
pub(super) fn inventory_marker(event:&Value, runtime:Option<&str>, generation:Option<&str>) -> Option<(&'static str,Value)> {
    let field=inventory_kind(event)?;
    let id=event["id"].as_str().filter(|id|!id.is_empty())?;
    let location=event.get("location").filter(|v|!v.is_null());
    let directory=location.and_then(|v|v["directory"].as_str());
    if location.is_some()&&directory.is_none(){return None}
    Some((field,json!({"id":id,"field":field,"eventType":event["type"],"generation":generation,
        "runtimeId":runtime,"directory":directory})))
}

pub(super) fn project_inventory(
    store:&SessionStore, owners:&Mutex<HashMap<SessionKey,OpenCodeOwner>>,
    profile:&str, generation:Option<&str>, event:&Value,
) -> bool {
    let Some(field)=inventory_kind(event) else{return false};
    // Public ephemeral frames have native id and optional location. Never
    // attribute a scoped location to another workspace.
    let Some((_,observed))=inventory_marker(event,None,generation) else{return true};
    let directory=observed["directory"].as_str();
    let keys:Vec<_>=match generation{
        Some(g)=>owners.lock().unwrap().iter().filter(|(k,o)|k.profile==profile&&o.generation==g)
            .map(|(k,o)|(k.clone(),o.runtime_id.clone())).collect(),
        None=>store.list_keys_for(profile,Some(ProviderId::Opencode)).into_iter().map(|k|(k,None)).collect(),
    };
    for (key,runtime) in keys {
        let mut marker=observed.clone(); marker["runtimeId"]=json!(runtime);
        let mut patch=serde_json::Map::new();patch.insert(field.to_owned(),marker.clone());
        store.apply_delta_if(&key,SessionDelta::NativeExtPatched{patch:Value::Object(patch)},|snap|snap.is_some_and(|s|{
            let owned=match generation{
                Some(g)=>s.native_ext["openCodeRuntimeId"].as_str()==runtime.as_deref()
                    &&owners.lock().unwrap().get(&key).is_some_and(|o|o.generation==g&&o.runtime_id==runtime),
                None=>s.native_ext["openCodeRuntimeId"].is_null()&&!owners.lock().unwrap().contains_key(&key),
            };
            owned&&directory.is_none_or(|d|super::super::opencode_approvals::session_directory(s)==Some(d))
                &&s.native_ext[field]!=marker
        }));
    }
    true
}

pub(super) fn project_selection(
    store:&SessionStore, configs:&Mutex<HashMap<SessionKey,OpenCodeSessionConfig>>,
    owners:&Mutex<HashMap<SessionKey,OpenCodeOwner>>, key:&SessionKey, generation:Option<&str>, event:&Value,
) {
    let Some(kind)=event["type"].as_str().filter(|k|matches!(*k,"session.model.selected"|"session.agent.selected"|"session.permissions"))else{return};
    let Some(seq)=event["durable"]["seq"].as_u64() else{return};
    if event["durable"]["aggregateID"].as_str()!=Some(key.conversation_id.as_str()){return}
    let Some(snap)=store.snapshot(key) else{return};
    let owns=|s:&SessionSnapshot|match generation{
        Some(g)=>owners.lock().unwrap().get(key).is_some_and(|o|o.generation==g&&o.runtime_id.as_deref()==s.native_ext["openCodeRuntimeId"].as_str()),
        None=>!owners.lock().unwrap().contains_key(key)&&s.native_ext["openCodeRuntimeId"].is_null(),
    };
    if !owns(&snap){return}
    let prior=&snap.native_ext["openCodeControlEvents"][kind];
    if prior["generation"]==json!(generation)&&prior["seq"].as_u64().is_some_and(|old|old>=seq){return}
    let mut rows=configs.lock().unwrap();
    let option=|id:&str|snap.config_options.iter().find(|o|o.id==id).and_then(|o|o.value.as_str()).map(str::to_owned);
    let mut cfg=rows.get(key).cloned().unwrap_or_else(||OpenCodeSessionConfig{
        model:option("model"),variant:option("variant"),agent:option("agent"),permission_mode:option("permission"),
    });
    if !native_selection(event,&mut cfg){return}
    let marker=json!({"seq":seq,"generation":generation});
    let mut updates=serde_json::Map::new();updates.insert(kind.into(),marker);
    if store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"openCodeControlEvents":updates})},
        |current|current.is_some_and(|s|owns(s)&&s.bridge_epoch==snap.bridge_epoch&&s.native_ext["openCodeRuntimeId"]==snap.native_ext["openCodeRuntimeId"]&&s.native_ext["openCodeControlEvents"][kind]==*prior)).is_none(){return}
    let options=OpenCodeDriver::config_options(&cfg);
    rows.insert(key.clone(),cfg);
    store.apply_delta_if(key,SessionDelta::ConfigUpdated{config_options:options},|current|current.is_some_and(|s|
        owns(s)&&s.bridge_epoch==snap.bridge_epoch&&s.native_ext["openCodeRuntimeId"]==snap.native_ext["openCodeRuntimeId"]
        &&s.native_ext["openCodeControlEvents"][kind]["seq"].as_u64()==Some(seq)));
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn native_model_change_replaces_variant_preserves_other_controls() {
        let mut cfg=OpenCodeSessionConfig{model:Some("old/model".into()),variant:Some("high".into()),agent:Some("build".into()),permission_mode:Some("ask".into())};
        assert!(native_selection(&json!({"type":"session.model.selected","data":{"model":{"providerID":"native","id":"new"}}}),&mut cfg));
        assert_eq!(cfg.model.as_deref(),Some("native/new"));assert_eq!(cfg.variant,None);
        assert_eq!(cfg.agent.as_deref(),Some("build"));assert_eq!(cfg.permission_mode.as_deref(),Some("ask"));
        assert!(native_selection(&json!({"type":"session.model.selected","data":{"model":{"providerID":"native","id":"new","variant":"low"}}}),&mut cfg));
        assert_eq!(cfg.variant.as_deref(),Some("low"));
        assert!(!native_selection(&json!({"type":"session.model.selected","data":{"model":{"providerID":"native","id":"new","variant":2}}}),&mut cfg));
    }
    #[test]
    fn native_inventory_events_invalidate_only_their_own_view() {
        for kind in ["model.updated","config.updated","provider.updated","agent.updated","integration.updated","credential.updated","credential.switched"] {assert_eq!(inventory_kind(&json!({"type":kind})),Some("openCodeCatalogChange"))}
        for kind in ["skill.updated","command.updated"] {assert_eq!(inventory_kind(&json!({"type":kind})),Some("openCodeSlashChange"))}
        for kind in ["mcp.status.changed","mcp.resources.changed","mcp.tools.changed"] {assert_eq!(inventory_kind(&json!({"type":kind})),Some("openCodeMcpChange"))}
        assert_eq!(inventory_kind(&json!({"type":"plugin.updated"})),Some("openCodePluginChange"));
        assert_eq!(inventory_kind(&json!({"type":"session.execution.succeeded"})),None);
    }

    #[test]
    fn inventory_markers_are_independent_of_session_and_ignore_invalid_location() {
        let event=json!({"id":"native-1","type":"skill.updated","location":{"directory":"/project"}});
        let (field,marker)=inventory_marker(&event,Some("runtime-a"),Some("generation-a")).unwrap();
        assert_eq!(field,"openCodeSlashChange");
        assert_eq!(marker["runtimeId"],"runtime-a"); assert_eq!(marker["generation"],"generation-a");
        assert_eq!(marker["directory"],"/project"); assert_eq!(marker["eventType"],"skill.updated");
        assert!(inventory_marker(&json!({"id":"x","type":"skill.updated","location":{"workspaceID":"other"}}),Some("r"),Some("g")).is_none());
        assert!(inventory_marker(&json!({"type":"skill.updated"}),Some("r"),Some("g")).is_none());
    }
}
