//! ACP initial session options and owner-scoped native catalog projection.
use super::{AcpDriver, project_acp_update};
use crate::session_runtime::{store::SessionStore,types::{ConfigOption, ProviderControlCatalog, ProviderId, SessionDelta, SessionKey, SessionSnapshot}};
use serde_json::{Map, Value, json};

/// Legacy mode/model descriptors are still genuine native capabilities. Prefer
/// modern configOptions whenever that category is present.
pub(crate) fn acp_catalog_options(snapshot: &SessionSnapshot) -> Vec<ConfigOption> {
    let mut options = snapshot.config_options.clone();
    for (catalog, rows, current, id_field, method, category, label) in [
        ("modes","availableModes","currentModeId","modeId","session/set_mode","mode","Mode"),
        ("models","availableModels","currentModelId","modelId","session/set_model","model","Model"),
    ] {
        if options.iter().any(|option| option.category == category || option.id == method) { continue; }
        let state = &snapshot.native_ext[catalog];
        let choices: Vec<_> = state[rows].as_array().into_iter().flatten().filter_map(|item| {
            // SessionMode.id is the native catalogue field; modeId is the
            // session/set_mode request field and older stored projection alias.
            let id = if category == "mode" {
                item["id"].as_str().filter(|id| !id.is_empty())
                    .or_else(|| item[id_field].as_str().filter(|id| !id.is_empty()))
            } else {
                item[id_field].as_str().filter(|id| !id.is_empty())
            }?;
            Some(json!({"value":id,"name":item["name"].as_str().unwrap_or(id),"description":item["description"]}))
        }).collect();
        if choices.is_empty() { continue; }
        if category == "mode" && options.iter().any(|option| option.category == "thought_level" &&
            option.choices.len() == choices.len() && choices.iter().all(|choice|
                option.choices.iter().any(|row| row["value"] == choice["value"]))) { continue; }
        let value = if category == "mode" { snapshot.native_ext["currentMode"].as_str().or_else(||state[current].as_str()) }
            else { state[current].as_str() };
        options.push(ConfigOption { id:method.into(), category:category.into(), label:label.into(),
            description:None, control_type:Some("select".into()),value:value.map_or(Value::Null, |v|json!(v)), choices });
    }
    options
}

pub(crate) fn acp_catalog_snapshot(store:&SessionStore,key:&SessionKey,runtime:Option<&str>,provider:Option<&str>,cwd:Option<&str>)->Option<SessionSnapshot>{
    let snapshot=store.snapshot(key)?;
    let preview=&snapshot.native_ext["acpOptionsPreview"];
    if preview.is_object() {
        if runtime!=snapshot.native_ext["runtimeId"].as_str() || provider!=snapshot.native_ext["acpProvider"].as_str() || cwd!=preview["cwd"].as_str(){return None}
        return Some(snapshot);
    }
    let alias=&snapshot.native_ext["acpNativeDraftAlias"];
    if alias.is_object() {
        let owner_runtime=alias["runtimeId"].as_str()?;
        let owner_provider=alias["providerId"].as_str()?;
        let owner_cwd=alias["cwd"].as_str()?;
        // A draft query must name the exact negotiated scope, not a generic ACP bucket.
        if runtime!=Some(owner_runtime)||provider!=Some(owner_provider)||cwd!=Some(owner_cwd){return None}
        let native_key=SessionKey::validated(&key.profile,ProviderId::Acp,alias["nativeId"].as_str()?).ok()?;
        let native=store.snapshot(&native_key)?;
        if native.native_ext["acpDraftLifecycle"]["draftId"]!=key.conversation_id ||
            native.native_ext["acpDraftLifecycle"]["state"]!="prepared" ||
            native.native_ext["executionId"]!=alias["executionId"] ||
            native.native_ext["runtimeId"]!=owner_runtime || native.native_ext["acpProvider"]!=owner_provider{return None}
        return Some(native)
    }
    if snapshot.native_ext["acpProvider"].as_str().is_none() ||
        runtime.is_some_and(|id|snapshot.native_ext["runtimeId"].as_str()!=Some(id)) ||
        provider.is_some_and(|id|snapshot.native_ext["acpProvider"].as_str()!=Some(id)){return None}
    Some(snapshot)
}

/// Standard ACP auth account labels are not stable identities. Persist user
/// intent only under an actual session/draft receipt, never another agent's
/// or unknown account's defaults.
pub(crate) fn acp_defaults_scope(store:&SessionStore,snapshot:&SessionSnapshot)->Option<String>{
    let ext=&snapshot.native_ext;
    let runtime=ext["runtimeId"].as_str()?;
    let agent=ext["acpProvider"].as_str()?;
    let draft=ext["acpDraftLifecycle"]["draftId"].as_str();
    let cwd=if let Some(id)=draft {
        let alias=store.snapshot(&SessionKey::validated(&snapshot.key.profile,ProviderId::Acp,id).ok()?)?;
        let owner=&alias.native_ext["acpNativeDraftAlias"];
        if owner["nativeId"]!=snapshot.key.conversation_id || owner["runtimeId"]!=runtime || owner["providerId"]!=agent{return None}
        owner["cwd"].as_str()?.to_owned()
    }else{ ext["acpOptionsPreview"]["cwd"].as_str().or_else(||ext["cwd"].as_str())?.to_owned() };
    let material=serde_json::to_vec(&(agent,runtime,cwd,draft.unwrap_or(&snapshot.key.conversation_id))).ok()?;
    use sha2::{Digest,Sha256};
    Some(format!("acp-owned:{}",hex::encode(Sha256::digest(material))))
}
pub(crate) fn acp_catalog(snapshot:&SessionSnapshot)->ProviderControlCatalog{
    ProviderControlCatalog{provider:ProviderId::Acp,config_options:acp_catalog_options(snapshot),native_ext:Value::Null,model_bound_controls:Default::default(),model_control_meta:Default::default()}
}
impl AcpDriver {
    pub(super) fn apply_session_setup_response(&self, key: &SessionKey, result: &Value) {
        if let Some(options) = result.get("configOptions").filter(|v| v.is_array()) {
            project_acp_update(
                &self.store,
                key,
                &json!({ "sessionUpdate": "config_option_update", "configOptions": options }),
            );
        }
        if let Some(commands) = result.get("availableCommands").filter(|v| v.is_array()) {
            project_acp_update(
                &self.store,
                key,
                &json!({ "sessionUpdate": "available_commands_update", "availableCommands": commands }),
            );
        }
        if let Some(modes) = result.get("modes") {
            let mut patch = Map::new();
            patch.insert("modes".into(), modes.clone());
            if let Some(cur) = modes["currentModeId"].as_str() {
                patch.insert("currentMode".into(), Value::String(cur.to_owned()));
            }
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: Value::Object(patch),
                },
            );
        }
        if let Some(models) = result.get("models") {
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "models": models }),
                },
            );
        }
    }


}

#[cfg(test)]
mod tests {
    use super::*;
    fn key(id:&str)->SessionKey {SessionKey::validated("work",ProviderId::Acp,id).unwrap()}
    fn install(store:&SessionStore,id:&str,agent:&str,dir:&str,model:&str)->SessionKey{
        let native=key(id);let alias=key(&format!("draft-{id}"));
        let mut snap=SessionSnapshot::empty(native.clone());
        snap.native_ext=json!({"runtimeId":"runtime","acpProvider":agent,"cwd":dir,"executionId":id,
            "acpDraftLifecycle":{"draftId":alias.conversation_id,"state":"prepared"},
            "models":{"currentModelId":model,"availableModels":[{"modelId":model,"name":model}]},
            "modes":{"currentModeId":"ask","availableModes":[{"modeId":"ask","name":"Ask"}]}});
        store.replace_snapshot(snap);
        let mut draft=SessionSnapshot::empty(alias.clone());
        draft.native_ext=json!({"acpNativeDraftAlias":{"nativeId":id,"runtimeId":"runtime","providerId":agent,"cwd":dir,"executionId":id}});
        store.replace_snapshot(draft);alias
    }
    #[test]
    fn scoped_cache_never_borrows_another_agent_or_workspace_and_legacy_is_a_real_choice(){
        let store=SessionStore::new();
        let a=install(&store,"a","first","/a","model-a");
        let b=install(&store,"b","second","/a","model-b");
        let c=install(&store,"c","first","/b","model-c");
        let d=install(&store,"d","first","/a","other-unknown-account");
        let aa=acp_catalog_snapshot(&store,&a,Some("runtime"),Some("first"),Some("/a")).unwrap();
        assert!(acp_catalog_snapshot(&store,&a,Some("runtime"),Some("second"),Some("/a")).is_none());
        assert!(acp_catalog_snapshot(&store,&a,Some("runtime"),Some("first"),Some("/b")).is_none());
        assert!(acp_catalog_snapshot(&store,&a,Some("other"),Some("first"),Some("/a")).is_none());
        assert!(acp_catalog_snapshot(&store,&a,Some("runtime"),None,Some("/a")).is_none());
        assert_eq!(acp_catalog(&aa).config_options[1].value,"model-a");
        let bb=acp_catalog_snapshot(&store,&b,Some("runtime"),Some("second"),Some("/a")).unwrap();
        let cc=acp_catalog_snapshot(&store,&c,Some("runtime"),Some("first"),Some("/b")).unwrap();
        assert_eq!(acp_catalog(&bb).config_options[1].value,"model-b");
        assert_ne!(acp_defaults_scope(&store,&aa),acp_defaults_scope(&store,&bb));
        assert_ne!(acp_defaults_scope(&store,&aa),acp_defaults_scope(&store,&cc));
        let dd=acp_catalog_snapshot(&store,&d,Some("runtime"),Some("first"),Some("/a")).unwrap();
        assert_ne!(acp_defaults_scope(&store,&aa),acp_defaults_scope(&store,&dd));
        let mut modern=aa.clone();modern.config_options.push(ConfigOption{id:"native-model".into(),category:"model".into(),label:"Model".into(),
            description:None,control_type:Some("select".into()),value:json!("modern"),choices:vec![json!({"value":"modern","name":"Modern"})]});
        let projected=acp_catalog_options(&modern);
        assert_eq!(projected.iter().filter(|o|o.category=="model").count(),1);
        assert!(projected.iter().any(|o|o.id=="native-model"));
    }

    #[test]
    fn standard_legacy_mode_catalog_reads_id_and_preserves_modern_priority() {
        let mut snapshot = SessionSnapshot::empty(key("legacy-mode"));
        snapshot.native_ext = json!({"modes":{
            "currentModeId":"default","availableModes":[
                {"id":"default","name":"Default"},
                {"id":"bypassPermissions","name":"Full access"},
                {"modeId":"plan","name":"Plan"}
            ]
        }});
        let projected = acp_catalog_options(&snapshot);
        assert_eq!(projected.len(), 1);
        assert_eq!(projected[0].id, "session/set_mode");
        assert_eq!(projected[0].value, "default");
        assert_eq!(projected[0].choices.iter().map(|row| row["value"].as_str().unwrap()).collect::<Vec<_>>(),
            vec!["default", "bypassPermissions", "plan"]);
        snapshot.config_options.push(ConfigOption{id:"native-mode".into(),category:"mode".into(),label:"Mode".into(),
            description:None,control_type:Some("select".into()),value:json!("default"),choices:vec![json!({"value":"default","name":"Default"})]});
        let modern = acp_catalog_options(&snapshot);
        assert_eq!(modern.len(), 1);
        assert_eq!(modern[0].id,"native-mode");
        assert_eq!(modern[0].choices.len(),1);
    }
    #[test]
    fn readonly_options_preview_scope_is_exact_and_matches_future_draft_scope() {
        let store=SessionStore::new();
        let alias=key("draft-modern");
        let mut snapshot=SessionSnapshot::empty(alias.clone());
        snapshot.native_ext=json!({"runtimeId":"runtime","acpProvider":"agent","cwd":"/mapped","executionId":"owner","acpOptionsPreview":{"cwd":"/requested"}});
        store.replace_snapshot(snapshot.clone());
        let preview=acp_catalog_snapshot(&store,&alias,Some("runtime"),Some("agent"),Some("/requested")).unwrap();
        let scope=acp_defaults_scope(&store,&preview).unwrap();
        assert!(acp_catalog_snapshot(&store,&alias,Some("runtime"),Some("other"),Some("/requested")).is_none());
        assert!(acp_catalog_snapshot(&store,&alias,Some("runtime"),Some("agent"),Some("/mapped")).is_none());
        let native=key("created");
        let mut actual=SessionSnapshot::empty(native.clone());
        actual.native_ext=json!({"runtimeId":"runtime","acpProvider":"agent","cwd":"/mapped","executionId":"owner","acpDraftLifecycle":{"draftId":alias.conversation_id,"state":"prepared"}});
        let mut binding=SessionSnapshot::empty(alias.clone());
        binding.native_ext=json!({"acpNativeDraftAlias":{"nativeId":"created","runtimeId":"runtime","providerId":"agent","cwd":"/requested","executionId":"owner"}});
        store.replace_snapshot(binding);
        store.replace_snapshot(actual.clone());
        assert_eq!(acp_defaults_scope(&store,&actual).unwrap(),scope);
    }

}
