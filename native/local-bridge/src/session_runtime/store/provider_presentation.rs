//! Pure UI projection; native provider records remain authoritative. No scan
//! of messages, no new state machine, and no synthesized terminal receipts.
use crate::session_runtime::types::{CanonicalDshControls,ProviderId,SessionProviderPresentation,SessionSnapshot};
use serde_json::Value;

// Keep the old JsonPrimitive string compatibility, including numeric/bool
// primitives from older providers. Explicit nonblank preserves original raw
// object labels; the old scalar notice/suggestion branches trimmed them.
fn primitive(value:&Value)->Option<String>{
    match value {Value::String(s)=>Some(s.clone()),Value::Number(n)=>Some(n.to_string()),Value::Bool(b)=>Some(b.to_string()),_=>None}
}
fn nonblank(value:&Value)->Option<String>{primitive(value).filter(|s|!s.trim().is_empty())}
fn trimmed(value:&Value)->Option<String>{primitive(value).map(|s|s.trim().to_owned()).filter(|s|!s.is_empty())}
fn boolean(value:&Value)->bool{value.as_bool()==Some(true)||value.as_str()==Some("true")}
fn int_code(value:&Value)->Option<i32>{value.as_i64().or_else(||value.as_str().and_then(|s|s.trim().parse::<i64>().ok())).and_then(|n|i32::try_from(n).ok())}
fn quota_code(value:&Value)->bool{int_code(value)==Some(-32003)}

pub(super) fn derive(snapshot:&SessionSnapshot)->Option<SessionProviderPresentation>{
    derive_from_ext(snapshot.key.provider, &snapshot.native_ext)
}

pub(crate) fn derive_from_ext(provider: ProviderId, ext: &Value)->Option<SessionProviderPresentation>{
    let mut projection=SessionProviderPresentation::default();
    match provider {
        ProviderId::Acp=>{
            projection.acp_provider=trimmed(&ext["acpProvider"]).or_else(||trimmed(&ext["providerId"]));
            projection.acp_provider_name=trimmed(&ext["acpProviderName"]).or_else(||trimmed(&ext["providerName"]));
            projection.acp_options_preview=ext["acpOptionsPreview"].is_object();
            let has_acp_provider=ext.get("acpProvider").and_then(Value::as_str).is_some_and(|s|!s.trim().is_empty());
            let has_execution_id=ext.get("executionId").and_then(Value::as_str).is_some_and(|s|!s.trim().is_empty());
            let has_draft_alias=ext.get("acpNativeDraftAlias").is_some_and(|v|!v.is_null());
            let has_preview=ext.get("acpOptionsPreview").is_some_and(|v|!v.is_null());
            let draft_ok=match ext.get("acpDraftLifecycle"){
                None|Some(Value::Null)=>true,
                Some(v)=>v.get("state").and_then(Value::as_str)==Some("sent"),
            };
            projection.acp_owns_session_controls=has_acp_provider&&has_execution_id&&!has_draft_alias&&!has_preview&&draft_ok;
            let notice=&ext["lastNotice"];
            projection.session_notice=if notice.is_object(){nonblank(&notice["message"]).or_else(||nonblank(&notice["text"])).or_else(||nonblank(&notice["title"]))}else{trimmed(notice)};
            if notice.is_object() {
                projection.session_notice_is_toast=notice["sessionUpdate"].as_str()==Some("notice");
                projection.session_notice_severity=trimmed(&notice["severity"]);
                projection.session_notice_detail=nonblank(&notice["description"]);
            }
            if let Some(suggestions)=ext["promptSuggestions"].as_array(){
                for suggestion in suggestions{
                    let text=if suggestion.is_object(){nonblank(&suggestion["prompt"]).or_else(||nonblank(&suggestion["text"])).or_else(||nonblank(&suggestion["label"])).map(|s|s.trim().to_owned())}else{trimmed(suggestion)};
                    if let Some(text)=text{if !projection.prompt_suggestions.contains(&text){projection.prompt_suggestions.push(text);if projection.prompt_suggestions.len()==4{break}}}
                }
            }
        }
        ProviderId::Claude=>{
            let hook=&ext["lastHookEvent"];
            if matches!(hook["subtype"].as_str(),Some("hook_started"|"hook_progress")){
                projection.active_hook_notice=nonblank(&hook["hookName"]).or_else(||nonblank(&hook["hookEvent"]));
            }
        }
        ProviderId::Opencode=>{
            projection.last_error_code=int_code(&ext["lastErrorCode"]);
            projection.quota_exhausted=boolean(&ext["quotaExhausted"])||quota_code(&ext["lastErrorCode"]);
            projection.shell_active=boolean(&ext["shellActive"]);
            projection.revert_staged=boolean(&ext["revertStaged"]);
        }
        ProviderId::Agy=>{
            projection.background_activity=ext["fullyIdle"].as_bool()==Some(false)||ext["fullyIdle"].as_str()==Some("false")||ext["notFullyIdle"].as_bool()==Some(true);
            projection.cloud=ext["cloud"].as_bool();
            if boolean(&ext["cloud"]) {
                projection.cloud_project_id=trimmed(&ext["cloudProjectId"]);
            }
            projection.cloud_account=trimmed(&ext["cloudAccount"]);
        }
        ProviderId::Codex=>{
            projection.cloud=ext["cloud"].as_bool();
            if boolean(&ext["cloud"]) {
                projection.cloud_project_id=trimmed(&ext["cloudProjectId"]);
            }
            projection.cloud_account=trimmed(&ext["cloudAccount"]);
        }
        ProviderId::Dsh=>{
            let next=ext.get("modelSelection").and_then(|v|v.get("next"));
            let selected_model=next.and_then(|n|{
                let p=trimmed(&n["provider"])?;
                let m=trimmed(&n["model"])?;
                Some(format!("{p}:{m}"))
            });
            let reasoning_effort=if selected_model.is_some(){
                next.and_then(|n|n.get("reasoningEffort").or_else(||n.get("reasoning_effort")))
                    .and_then(primitive)
            }else{None};
            let agent_preset_selectable=ext.get("agentPresetSelectable").and_then(Value::as_bool);
            let agent_preset=if agent_preset_selectable==Some(false){None}else{
                trimmed(&ext["agentPreset"])
                    .or_else(||trimmed(&ext["agentPreset"]["id"]))
                    .or_else(||trimmed(&ext["agentPreset"]["currentValue"]))
            };
            let dsh=CanonicalDshControls{
                selected_model,
                reasoning_effort,
                permission_preset:trimmed(&ext["permissions"]["currentValue"]),
                plan_active:ext.get("plan").and_then(|p|p.get("active")).and_then(Value::as_bool),
                agent_preset,
                agent_preset_selectable,
                owner_kind:trimmed(&ext["dshOwner"]["kind"]),
            };
            if dsh!=CanonicalDshControls::default(){
                projection.dsh_controls=Some(dsh);
            }
        }
    }
    // Presence distinguishes a new projection cleared to false/null/[] from
    // an old wire snapshot that does not support these fields.
    Some(projection)
}

#[cfg(test)]
mod tests{
    use super::*;
    use crate::session_runtime::{store::SessionStore,types::{SessionCanonicalMeta,SessionDelta,SessionKey}};
    use serde_json::json;
    fn key(provider:ProviderId)->SessionKey{SessionKey::validated("default",provider,"presentation").unwrap()}
    #[test]
    fn native_projection_updates_and_explicitly_clears_only_with_own_provider(){
        let store=SessionStore::new();let acp=key(ProviderId::Acp);
        let event=store.apply_delta(&acp,SessionDelta::NativeExtPatched{patch:json!({"lastNotice":{"message":"  indexed  "},"promptSuggestions":[" A ",{"prompt":"A"},{"text":"B"},3,{"label":"C"},"ignored"],"acpOptionsPreview":{"cwd":"/tmp"},"shellActive":true})});
        let presentation=event.canonical_meta.as_ref().unwrap().provider_presentation.as_ref().unwrap();
        assert_eq!(presentation.session_notice.as_deref(),Some("  indexed  "));
        assert_eq!(presentation.prompt_suggestions,vec!["A","B","3","C"]);
        assert!(presentation.acp_options_preview);
        assert!(!presentation.shell_active);
        let event=store.apply_delta(&acp,SessionDelta::NativeExtPatched{patch:json!({"lastNotice":null,"promptSuggestions":[],"acpOptionsPreview":null})});
        let cleared=event.canonical_meta.as_ref().unwrap().provider_presentation.as_ref().unwrap();
        assert_eq!(cleared,&SessionProviderPresentation::default());
        // A canonical-only payload may update existing canonical fields, but
        // can never manufacture a provider chrome value detached from native.
        let mut meta=SessionCanonicalMeta::default();meta.provider_presentation=Some(SessionProviderPresentation{session_notice:Some("fake".into()),..Default::default()});
        let event=store.apply_delta(&acp,SessionDelta::CanonicalMetaUpdated{canonical_meta:meta});
        let SessionDelta::CanonicalMetaUpdated{canonical_meta}=&event.delta else{panic!("unexpected delta")};
        assert_eq!(canonical_meta.provider_presentation.as_ref(),Some(&SessionProviderPresentation::default()));
        assert_eq!(store.snapshot(&acp).unwrap().canonical_meta.provider_presentation,canonical_meta.provider_presentation);
    }
    #[test]
    fn hook_end_and_opencode_false_remove_earlier_chrome(){
        let store=SessionStore::new();let claude=key(ProviderId::Claude);let oc=key(ProviderId::Opencode);
        store.apply_delta(&claude,SessionDelta::NativeExtPatched{patch:json!({"lastHookEvent":{"subtype":"hook_started","hookName":"lint"}})});
        assert_eq!(store.snapshot(&claude).unwrap().canonical_meta.provider_presentation.unwrap().active_hook_notice.as_deref(),Some("lint"));
        store.apply_delta(&claude,SessionDelta::NativeExtPatched{patch:json!({"lastHookEvent":{"subtype":"hook_response"}})});
        assert_eq!(store.snapshot(&claude).unwrap().canonical_meta.provider_presentation.unwrap().active_hook_notice,None);
        store.apply_delta(&oc,SessionDelta::NativeExtPatched{patch:json!({"lastErrorCode":"-32003","shellActive":"true","revertStaged":true})});
        let p=store.snapshot(&oc).unwrap().canonical_meta.provider_presentation.unwrap();assert!(p.quota_exhausted&&p.shell_active&&p.revert_staged);
        store.apply_delta(&oc,SessionDelta::NativeExtPatched{patch:json!({"lastErrorCode":null,"quotaExhausted":false,"shellActive":false,"revertStaged":false})});
        assert_eq!(store.snapshot(&oc).unwrap().canonical_meta.provider_presentation,Some(SessionProviderPresentation::default()));
    }
    #[test]
    fn old_wire_absence_and_recovered_snapshot_are_distinct_and_native_compaction_stays_raw(){
        let old:SessionCanonicalMeta=serde_json::from_value(json!({"title":"old"})).unwrap();
        assert!(old.provider_presentation.is_none());
        let home=tempfile::tempdir().unwrap();let key=key(ProviderId::Acp);
        let store=SessionStore::with_home_dir(home.path().to_owned());
        store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"compaction":{"compactionId":"native","status":"in_progress"},"lastNotice":{"title":"restored"}})});
        store.apply_delta(&key,SessionDelta::RunStateChanged{run_state:Default::default()});
        let recovered=SessionStore::with_home_dir(home.path().to_owned()).snapshot(&key).unwrap();
        assert_eq!(recovered.native_ext["compaction"]["status"],"in_progress","display projection must not forge native completion");
        assert_eq!(recovered.canonical_meta.provider_presentation.unwrap().session_notice.as_deref(),Some("restored"));
    }
    #[test]
    fn agy_cloud_background_and_opencode_error_project_and_clear(){
        let store=SessionStore::new();
        let agy=key(ProviderId::Agy);
        store.apply_delta(&agy,SessionDelta::NativeExtPatched{patch:json!({"fullyIdle":false,"cloud":true,"cloudProjectId":"proj-42"})});
        let p=store.snapshot(&agy).unwrap().canonical_meta.provider_presentation.unwrap();
        assert!(p.background_activity);
        assert_eq!(p.cloud_project_id.as_deref(),Some("proj-42"));
        store.apply_delta(&agy,SessionDelta::NativeExtPatched{patch:json!({"fullyIdle":true,"cloud":false})});
        assert_eq!(store.snapshot(&agy).unwrap().canonical_meta.provider_presentation,Some(SessionProviderPresentation{cloud:Some(false),..Default::default()}));
        let oc=key(ProviderId::Opencode);
        store.apply_delta(&oc,SessionDelta::NativeExtPatched{patch:json!({"lastErrorCode":-32003})});
        let op=store.snapshot(&oc).unwrap().canonical_meta.provider_presentation.unwrap();
        assert_eq!(op.last_error_code,Some(-32003));
        assert!(op.quota_exhausted);
    }
    #[test]
    fn dsh_controls_and_acp_control_ownership_project_strictly(){
        let store=SessionStore::new();
        let dsh=key(ProviderId::Dsh);
        store.apply_delta(&dsh,SessionDelta::NativeExtPatched{patch:json!({
            "modelSelection":{"next":{"provider":"deepseek","model":"r1","reasoningEffort":"high"}},
            "permissions":{"currentValue":"read"},
            "plan":{"active":true},
            "agentPreset":{"id":"coder"},
            "agentPresetSelectable":true,
            "dshOwner":{"kind":"hosted","runtimeId":"debian","generation":"7"}
        })});
        let c=store.snapshot(&dsh).unwrap().canonical_meta.provider_presentation.unwrap().dsh_controls.unwrap();
        assert_eq!(c.selected_model.as_deref(),Some("deepseek:r1"));
        assert_eq!(c.reasoning_effort.as_deref(),Some("high"));
        assert_eq!(c.permission_preset.as_deref(),Some("read"));
        assert_eq!(c.plan_active,Some(true));
        assert_eq!(c.agent_preset.as_deref(),Some("coder"));
        assert_eq!(c.agent_preset_selectable,Some(true));
        assert_eq!(c.owner_kind.as_deref(),Some("hosted"));
        let acp=key(ProviderId::Acp);
        store.apply_delta(&acp,SessionDelta::NativeExtPatched{patch:json!({"acpProvider":"codex","executionId":"exec-1","runtimeId":"rt-1"})});
        assert!(store.snapshot(&acp).unwrap().canonical_meta.provider_presentation.unwrap().acp_owns_session_controls);
        store.apply_delta(&acp,SessionDelta::NativeExtPatched{patch:json!({"acpOptionsPreview":{"cwd":"/tmp"}})});
        assert!(!store.snapshot(&acp).unwrap().canonical_meta.provider_presentation.unwrap().acp_owns_session_controls);
    }
}
