use super::*;

#[path = "claude_config.rs"]
mod config;
#[path = "claude_host_control.rs"]
mod host_control;

// Claude Code's streaming input supports a single native priority message from
// 2.1.286. Older/unknown native versions keep the established interrupt path.
fn priority_input(version: &Value, awaiting_approval: bool) -> Option<&'static str> {
    let text = version.as_str()?;
    let mut parts = text.split('.');
    let current = (parts.next()?.parse::<u32>().ok()?, parts.next()?.parse::<u32>().ok()?, parts.next()?.parse::<u32>().ok()?);
    (current >= (2, 1, 286)).then_some(if awaiting_approval { "later" } else { "now" })
}

impl ClaudeDriver {
    // The native interrupt response is the acknowledgement, not merely a successful pipe write.
    // Old CLIs return an empty success body; do not invent a queue snapshot for them.
    async fn interrupt_native(&self, key: &SessionKey, generation: Option<u64>) -> Result<Value, DriverError> {
        let receipt = self.host().session_control_at(
            &key.conversation_id, generation,
            json!({ "subtype": "interrupt" }),
            Duration::from_secs(10),
        ).await.map_err(map_io_err)?;
        if receipt["subtype"] != "success" {
            return Err(DriverError::unavailable(receipt["error"].as_str().unwrap_or("Claude native interrupt was rejected")));
        }
        // Only explicit, native cancellation receipts may clear known pending entries.
        // An omitted UUID is not evidence of cancellation; replay/outbox projection owns it.
        if let Some(cancelled) = receipt["response"]["cancelled"].as_array() {
            let mut removed = Map::new();
            if let Some(snapshot) = self.store.snapshot(key) {
                for id in cancelled.iter().filter_map(Value::as_str) {
                    if snapshot.native_ext["queuedMessages"].get(id).is_some() {
                        removed.insert(id.to_owned(), Value::Null);
                    }
                }
            }
            if !removed.is_empty() {
                self.store.apply_delta(key, SessionDelta::NativeExtPatched {
                    patch: json!({ "queuedMessages": removed }),
                });
            }
        }
        Ok(receipt["response"].clone())
    }

    // The Android supervisor owns actual launch paths and credentials. The driver owns
    // when to prepare a native session, with persisted logical owner and semantic intent.
    async fn ready_local_session(&self, ctx:&DriverContext,key:&SessionKey,params:&Value)->Result<(),DriverError>{
        if ctx.owner_pinned() || !ctx.has_host_requests() || !matches!(&self.source,ClaudeSource::Local{..}){return Ok(());}
        if ctx.profile!=key.profile{return Err(DriverError::conflict("Claude storage profile changed"));}
        // Own only the launch fields from the same snapshot revision before awaiting the host.
        let (owner,pending,intent,options)=self.store.inspect_snapshot(key,|snap|{
            let owner=snap.canonical_meta.runtime_id.clone();
            let pending=snap.native_ext["hostPreparePending"].as_bool()==Some(true);
            let intent=snap.native_ext["runtimeIntent"].as_str().filter(|id|!id.is_empty()).map(str::to_owned);
            let mut options=Map::new();
            let choose=|names:&[&str]| names.iter().find_map(|name|params.get(name).filter(|v|!v.is_null())).or_else(||names.iter().find_map(|name|snap.native_ext.get(name).filter(|v|!v.is_null()))).cloned();
            for (field,names) in [("cwd",&["cwd"][..]),("model",&["model"][..]),("effort",&["effort"][..]),("thinking",&["thinking"][..]),("permissionMode",&["permissionMode","permission_mode"][..]),("system_prompt",&["systemPrompt","system_prompt"][..]),("setting_sources",&["settingSources","setting_sources"][..]),("disallowed_tools",&["disallowedTools","disallowed_tools"][..]),("disable_slash_commands",&["disableSlashCommands","disable_slash_commands"][..])]{
                if let Some(value)=choose(names){options.insert(field.to_owned(),value);}
            }
            (owner,pending,intent,options)
        }).ok_or_else(||DriverError::conflict("Open the Claude session before sending"))?;
        let owner=owner.as_deref();
        let intent=intent.as_deref();
        if owner.or(intent).zip(ctx.runtime_id.as_deref()).is_some_and(|(a,b)|a!=b){return Err(DriverError::conflict("Claude session belongs to another runtime"));}
        let runtime=owner.or(intent).or(ctx.runtime_id.as_deref()).map(str::to_owned);
        if let Some((actual,generation))=self.host().live_session_identity(&key.conversation_id).await{
            let actual=actual.ok_or_else(||DriverError::conflict("Claude runtime did not attest owner"))?;
            if runtime.as_deref().is_some_and(|id|id!=actual){return Err(DriverError::conflict("Claude native owner changed"));}
            let mut scoped=ctx.clone();scoped.runtime_id=Some(actual);
            if self.confirm_runtime_owner(&scoped,key,true).await?!=Some(generation){return Err(DriverError::conflict("Claude generation changed"));}
            if pending{self.store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"hostPreparePending":false})});}
            return Ok(());
        }
        if !pending && runtime.is_none(){return Err(DriverError::conflict("Claude historical runtime is not established"));}
        if !pending && options.get("cwd").and_then(Value::as_str).is_none_or(str::is_empty){return Err(DriverError::bad_request("Claude resume requires its working directory"));}
        let receipt=ctx.request_host(crate::session_runtime::host_requests::HostRequest{provider:ProviderId::Claude,profile:key.profile.clone(),runtime_id:runtime.clone(),conversation_id:Some(key.conversation_id.clone()),kind:"prepare".into(),intent:json!({"operation":"send","existing":!pending,"options":options})}).await?;
        let actual_runtime=receipt["runtimeId"].as_str().filter(|id|!id.is_empty()).ok_or_else(||DriverError::unavailable("Claude host runtime missing"))?;
        let expected=receipt["generation"].as_u64().ok_or_else(||DriverError::unavailable("Claude host generation missing"))?;
        if runtime.as_deref().is_some_and(|id|id!=actual_runtime){return Err(DriverError::conflict("Claude native owner changed"));}
        let mut scoped=ctx.clone();scoped.runtime_id=Some(actual_runtime.to_owned());
        if self.confirm_runtime_owner(&scoped,key,true).await?!=Some(expected){return Err(DriverError::conflict("Claude generation changed before dispatch"));}
        self.store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"hostPreparePending":false})});
        Ok(())
    }


}

impl ProviderDriver for ClaudeDriver {
    fn pin_voice_owner<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey,params:&'a Value)->BoxFuture<'a,Result<DriverContext,DriverError>>{Box::pin(async move{
        let mut pinned=ctx.clone();
        if pinned.team_generation.is_none(){
            self.ready_local_session(&pinned,key,params).await?;self.ensure_remote_prepared(&key.conversation_id,params).await?;
            pinned.team_generation=self.confirm_runtime_owner(&pinned,key,true).await?;
        }
        pinned=self.pin_dispatch_owner(&pinned,key).await?;
        pinned.host_requests=None;pinned.team_dispatch=false;pinned.voice_pinned=true;Ok(pinned)
    })}

    fn pin_dispatch_owner<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey)->BoxFuture<'a,Result<DriverContext,DriverError>> {
        Box::pin(async move {
            if key.profile!=ctx.profile || key.provider!=ProviderId::Claude || self.store.snapshot(key).is_none(){return Err(DriverError::conflict("Team Claude session is not published"));}
            let mut wanted=ctx.clone();
            if let Some(runtime)=ctx.runtime_selection(){wanted.runtime_id=Some(runtime.to_owned());}
            let generation=self.confirm_runtime_owner(&wanted,key,false).await?.ok_or_else(||DriverError::conflict("Team Claude session is not live"))?;
            let (runtime,live)=self.host().live_session_identity(&key.conversation_id).await.ok_or_else(||DriverError::conflict("Team Claude session is not live"))?;
            if generation!=live || ctx.team_generation!=Some(generation) {return Err(DriverError::conflict("Team Claude generation changed"));}
            let mut scoped=wanted;
            if let Some(runtime)=runtime{scoped.runtime_id=Some(runtime);}
            scoped.team_generation=Some(generation);Ok(scoped)
        })
    }

    fn id(&self) -> ProviderId {
        ProviderId::Claude
    }

    fn capabilities(&self) -> crate::session_runtime::types::ProviderCapabilities {
        crate::session_runtime::types::ProviderCapabilities {
            provider: ProviderId::Claude,
            protocol: "stream-json".to_owned(),
            permission_model: "claude_permission_modes".to_owned(),
            supports_delete: true,
            supports_rename: true,
            supports_archive: true,
            supports_fork: true,
            supports_compact: true,
            supports_revert: true,
            supports_steer: true,
            supports_queue: true,
            supports_slash_commands: true,
            supports_mcp: true,
            native_actions_complete: true,
            settings: crate::session_runtime::types::ProviderSettingsCapabilities {
                supports_hooks: true,
                supports_custom_providers: true,
                supports_instructions: true,
                supports_memory: true,
                ..Default::default()
            },
            native_actions: vec![
                "steer".to_owned(),
                "queue_message".to_owned(),
                "cancel_queued".to_owned(),
                "rewind_files".to_owned(),
                "stop_task".to_owned(),
                "context_usage".to_owned(),
                "export".to_owned(),
                "auto_title".to_owned(),
                "mcp".to_owned(),
                "prepare".to_owned(),
                "info".to_owned(),
                "status".to_owned(),
                "usage".to_owned(),
                "login".to_owned(),
                "login_status".to_owned(),
                "login_code".to_owned(),
                "login_cancel".to_owned(),
                "logout".to_owned(),
                "auth_status".to_owned(),
                "login_start".to_owned(),
                "login_state".to_owned(),
                "login_callback".to_owned(),
                "quota".to_owned(),
                "quota_groups".to_owned(),
                "mcp_status".to_owned(),
                "enqueue".to_owned(),
                "send_queued_now".to_owned(),
                "delete_queued".to_owned(),
                "export_conversation".to_owned(),
                "generate_session_title".to_owned(),
                "get_context_usage".to_owned(),
            ],
        }
    }

    fn probe_auth<'a>(&'a self,ctx:&'a DriverContext)->BoxFuture<'a,Result<crate::session_runtime::auth_catalog::ProviderAuthStatus,DriverError>> {
        Box::pin(async move{
            use crate::session_runtime::auth_catalog::{AuthPhase,ProviderAuthStatus,QuotaWindow};
            let managed=self.managed_profile_config(&ctx.profile)?.is_some();
            let control=self.host().control();
            let receipt=if managed { Some(self.request_claude_host(ctx,None,"authStatus",json!({"operation":"status"})).await?) } else { None };
            if !managed && ctx.runtime_id.is_some(){return Err(DriverError::unavailable("Claude auth needs its trusted host control plan"));}
            let native=if let Some(receipt)=receipt.as_ref(){receipt["status"].clone()}else{control.status(self.resolve_control_plan(&json!({}))?,false).await.map_err(map_io_err)?};
            let auth=&native["auth"];
            let logged=auth["loggedIn"].as_bool().ok_or_else(||DriverError::unavailable("Claude did not confirm authentication"))?;
            let mut status=ProviderAuthStatus::unknown(&ctx.profile,ProviderId::Claude);
            status.runtime_id=receipt.as_ref().and_then(|v|v["runtimeId"].as_str()).map(str::to_owned);
            status.phase=if logged{AuthPhase::SignedIn}else{AuthPhase::SignedOut};
            status.email=auth["email"].as_str().map(str::to_owned);status.plan=auth["subscriptionType"].as_str().map(str::to_owned);status.auth_mode=auth["authMethod"].as_str().map(str::to_owned);
            let mut ext = serde_json::Map::new();
            if let Some(org) = auth["orgName"].as_str().map(str::trim).filter(|s| !s.is_empty()) {
                ext.insert("orgName".into(), json!(org));
            }
            if logged{
                let quota_receipt = if managed {
                    let mut usage_ctx = ctx.clone(); usage_ctx.runtime_id = status.runtime_id.clone();
                    self.request_claude_host(&usage_ctx,None,"authStatus",json!({"operation":"usage"})).await.ok()
                } else {
                    control.query_kind(self.resolve_control_plan(&json!({}))?, "usage").await.ok()
                };
                if let Some(usage) = quota_receipt.as_ref().filter(|receipt| {
                    auth["email"].as_str().zip(receipt["quotaAccount"].as_str()).is_some_and(|(a,b)| a.trim().eq_ignore_ascii_case(b.trim()))
                        && auth["orgName"].as_str().filter(|name| !name.trim().is_empty())
                            .is_none_or(|name| receipt["quotaOrganization"].as_str().is_some_and(|org| name.trim() == org.trim()))
                }).and_then(|receipt| receipt.get("usage")) {
                    let rl=&usage["rate_limits"];
                    let mut push=|id:String,label:String,used:Option<f64>,reset:&Value,mins:i64|{if let Some(used)=used.filter(|n|(0.0..=100.0).contains(n)){
                        status.quotas.push(QuotaWindow{id,label:Some(label),used_percent:Some(used),remaining_percent:Some(100.0-used),window_duration_mins:Some(mins),resets_at_ms:reset.as_str().and_then(|s|chrono::DateTime::parse_from_rfc3339(s).ok()).map(|d|d.timestamp_millis()),delta_used_percent:None,observed_at_ms:None,});
                    }};
                    for (field,label,mins) in [("five_hour","5h",300),("seven_day","7d",10080),("seven_day_opus","Opus",10080),("seven_day_sonnet","Sonnet",10080)]{let w=&rl[field];push(field.into(),label.into(),w["utilization"].as_f64(),&w["resets_at"],mins);}
                    for (i,m) in rl["model_scoped"].as_array().into_iter().flatten().enumerate(){if let Some(name)=m["display_name"].as_str(){push(format!("model:{i}:{name}"),name.into(),m["utilization"].as_f64(),&m["resets_at"],10080);}}
                    for (i,m) in rl["limits"].as_array().into_iter().flatten().enumerate(){if m["kind"]=="weekly_scoped"{if let Some(name)=m["scope"]["model"]["display_name"].as_str(){push(format!("scoped:{i}:{name}"),name.into(),m["percent"].as_f64(),&m["resets_at"],10080);}}}
                    let groups = usage.get("quotaGroups")
                        .and_then(Value::as_array)
                        .filter(|arr| !arr.is_empty())
                        .cloned()
                        .unwrap_or_else(|| crate::session_runtime::drivers::claude_projection::compute_quota_groups(Some(usage), None));
                    if !groups.is_empty() {
                        ext.insert("claudeQuotaGroups".into(), Value::Array(groups));
                    }
                }
            }
            if !ext.is_empty() {
                status.native_ext = Value::Object(ext);
            }
            Ok(status)
        })
    }

    fn auth_action<'a>(&'a self,ctx:&'a DriverContext,action:&'a str,params:Value)->BoxFuture<'a,Result<Value,DriverError>> {
        Box::pin(async move {
            let operation = match action {
                "login" | "login_start" | "login-start" | "loginStart" => "login-start",
                "login_status" | "login_state" | "login-state" | "loginState" => "login-state",
                "login_code" | "login_callback" | "login-code" | "loginCode" => "login-code",
                "login_cancel" | "login-cancel" | "loginCancel" => "login-cancel",
                "logout" => "logout",
                _ => return Err(DriverError::not_implemented("Unsupported Claude auth action")),
            };
            let id=params.get("id").or_else(||params.get("loginId")).or_else(||params.get("login_id"))
                .and_then(|v|v.as_u64().or_else(||v.as_str().and_then(|s|s.parse::<u64>().ok()))).filter(|id|*id>0);
            let managed=self.managed_profile_config(&ctx.profile)?.is_some();
            let method=params["method"].as_str().unwrap_or("claudeai");
            let code=params["code"].as_str().filter(|s|!s.trim().is_empty());
            if operation=="login-code" && (code.is_none() || id.is_none()) {return Err(DriverError::bad_request("Claude login-code requires loginId and code"));}
            if managed {
                if params.get("plan").is_some() || params.get("binary").is_some() || params.get("usage").is_some() {return Err(DriverError::bad_request("Claude managed auth does not accept caller execution plans or usage receipts"));}
                if matches!(operation,"login-state"|"login-cancel") && id.is_none(){return Err(DriverError::bad_request("Claude login continuation requires loginId"));}
                let mut intent=json!({"operation":operation});
                match operation {
                    "login-start"=>intent["method"]=json!(method),
                    "login-code"=>{intent["id"]=json!(id.expect("validated").to_string());intent["code"]=json!(code.expect("validated"));},
                    "login-state"|"login-cancel"=>intent["id"]=json!(id.expect("validated").to_string()),
                    _=>{}
                }
                return self.request_claude_host(ctx,None,"authAction",intent).await;
            }
            let control=self.host().control();
            match operation {
                "login-start"=>control.start_login_flow(self.resolve_control_plan(&json!({}))?,method.to_owned()).await.map_err(map_io_err),
                "login-state"=>control.login_status(id).await.map_err(map_io_err),
                "login-code"=>control.submit_login_code(id.expect("validated"),code.expect("validated").to_owned()).await.map_err(map_io_err),
                "login-cancel"=>control.cancel_login_flow(id).await.map_err(map_io_err),
                "logout"=>control.logout(self.resolve_control_plan(&json!({}))?).await.map_err(map_io_err),
                _=>unreachable!(),
            }
        })
    }

    fn control_catalog<'a>(&'a self,ctx:&'a DriverContext,key:Option<&'a SessionKey>, cwd: Option<&'a str>)->BoxFuture<'a,Result<crate::session_runtime::types::ProviderControlCatalog,DriverError>> {
        Box::pin(async move {
            if let Some(key)=key{self.confirm_runtime_owner(ctx,key,false).await?;}
            let snapshot=key.and_then(|k|self.store.snapshot(k));
            let mut options=snapshot.as_ref().map(|s|s.config_options.clone()).unwrap_or_default();
            let managed=self.managed_profile_config(&ctx.profile)?.is_some();
            let mut models:Vec<Value>=options.iter().find(|o|o.id=="model").map(|o|o.choices.iter().map(super::super::claude_projection::native_claude_model).cloned().collect()).unwrap_or_default();
            let mut discovery=if managed{"initializedSession"}else{"fixedHost"};
            let mut observed_runtime=None::<String>;
            if models.is_empty() && managed {
                let target_cwd=snapshot.as_ref().and_then(|s|s.canonical_meta.cwd.as_deref()).or(cwd);
                let reply=self.request_claude_host(ctx,key,"controlCatalog",json!({"operation":"info","cwd":target_cwd})).await?;
                models=reply["info"]["models"].as_array().cloned().unwrap_or_default();
                if reply["success"]!=true || !reply["info"].is_object(){return Err(DriverError::unavailable("Claude native model discovery did not succeed"));}
                observed_runtime=reply["runtimeId"].as_str().map(str::to_owned);
                discovery="preparedHost";
                if key.is_none(){
                    // Successful native initialize exposes the same CLI permission-mode
                    // contract used by a live turn; do not wait for a user prompt.
                    let mode=reply["info"]["current_permission_mode"].as_str().or_else(||reply["default_mode"].as_str())
                        .filter(|m|VALID_PERMISSION_MODES.contains(m));
                    upsert_config_option(&mut options,ConfigOption{id:"permission_mode".into(),category:"permission".into(),label:"Permission Mode".into(),description:None,control_type:Some("select".into()),value:json!(mode),choices:VALID_PERMISSION_MODES.iter().map(|m|json!(m)).collect()});
                    let default_model=reply["info"]["currentModel"].as_str().or_else(||reply["info"]["current_model"].as_str())
                        .or_else(||models.iter().find(|model|model["isDefault"]==true).and_then(|m|m["value"].as_str().or_else(||m["id"].as_str())))
                        .filter(|id|models.iter().any(|m|m["value"].as_str().or_else(||m["id"].as_str())==Some(*id)));
                    if let Some(id)=default_model {
                        upsert_config_option(&mut options,ConfigOption{id:"model".into(),category:"model".into(),label:"Model".into(),description:None,control_type:Some("select".into()),value:json!(id),choices:Vec::new()});
                    }
                }
            }else if models.is_empty() && key.is_none() && ctx.runtime_id.is_none(){
                let plan=self.resolve_control_plan(&json!({}))?;
                let reply=self.host().control().query_kind(plan,"info").await.map_err(map_io_err)?;
                models=reply["info"]["models"].as_array().cloned().unwrap_or_default();
            }
            if models.is_empty() && options.is_empty(){return Err(DriverError::unavailable("Claude native catalog requires an initialized host/session"));}
            let selected=options.iter().find(|o|o.id=="model").and_then(|o|o.value.as_str()).map(str::to_owned);
            let selected_info=selected.as_deref().and_then(|id|models.iter().find(|m| m["value"].as_str().or_else(||m["id"].as_str())==Some(id))).cloned();
            let base_permission=options.iter().find(|o|o.id=="permission_mode").cloned();
            let base_fast=options.iter().find(|o|o.id=="fast_mode").cloned();
            let mut model_bound_controls=std::collections::BTreeMap::new();
            let mut model_control_meta=std::collections::BTreeMap::new();
            let choices:Vec<Value>=models.into_iter().filter(|m|m["disabled"]!=true).filter_map(|m|{
                let id=m.as_str().or_else(||m["value"].as_str()).or_else(||m["id"].as_str())?;
                if id.is_empty(){return None;}
                let label=m["displayName"].as_str().unwrap_or(id);
                let native_efforts=super::super::claude_projection::native_claude_efforts(&m);
                let efforts=native_efforts.clone().unwrap_or_default();
                model_control_meta.insert(id.to_owned(),crate::session_runtime::types::ModelControlMeta{efforts_known:Some(native_efforts.is_some()),thinking_known:None,default_effort:None});
                let mut bound=Vec::new();
                if !efforts.is_empty(){bound.push(ConfigOption{id:"effort".into(),category:"thought_level".into(),label:"Effort".into(),description:None,control_type:None,value:Value::Null,choices:efforts});}
                if let Some(mut perm)=base_permission.clone(){
                    if m["supportsAutoMode"]==false{perm.choices.retain(|c|c.as_str()!=Some("auto"));}
                    bound.push(perm);
                }
                if let Some(mut fast)=base_fast.clone(){
                    if m["supportsFastMode"]!=false{bound.push(fast);}else{fast.choices.clear();fast.control_type=Some("select".into());}
                }
                model_bound_controls.insert(id.to_owned(),bound);
                Some(json!({"id":id,"label":label,"native":m}))
            }).collect();
            if !choices.is_empty(){
                upsert_config_option(&mut options,ConfigOption{id:"model".into(),category:"model".into(),label:"Model".into(),description:None,control_type:None,value:selected.as_ref().map(|s|json!(s)).unwrap_or(Value::Null),choices});
            }
            if let Some(effort_levels)=selected_info.as_ref().and_then(super::super::claude_projection::native_claude_efforts) {
                if effort_levels.is_empty(){options.retain(|o|o.id!="effort");}
                else if let Some(option)=options.iter_mut().find(|o|o.id=="effort"){option.choices=effort_levels;}
                else {options.push(ConfigOption{id:"effort".into(),category:"thought_level".into(),label:"Effort".into(),description:None,control_type:None,value:Value::Null,choices:effort_levels});}
            }
            if let Some(option)=options.iter_mut().find(|o|o.id=="permission_mode"){
                if selected_info.as_ref().is_some_and(|m|m["supportsAutoMode"]==false){option.choices.retain(|c|c.as_str()!=Some("auto"));}
            }
            if let Some(option)=options.iter_mut().find(|o|o.id=="fast_mode"){
                if selected_info.as_ref().is_some_and(|m|m["supportsFastMode"]==false){option.choices.clear();option.control_type=Some("select".into());}
            }
            Ok(crate::session_runtime::types::ProviderControlCatalog{provider:ProviderId::Claude,config_options:options,native_ext:json!({"nativeModelDiscovery":discovery,"runtimeId":observed_runtime}),model_bound_controls,model_control_meta})
        })
    }
    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let mut out = Vec::new();
            let mut seen = HashSet::new();

            if let Ok(dir) = self.resolve_config_dir(&ctx.profile, None, None).await {
                if let Ok((rows, _rev)) =
                    claude_stdio::history::list_sessions(self.host(), dir).await
                {
                    for row in rows {
                        let Some(id) = row["id"].as_str().filter(|s| !s.is_empty()) else {
                            continue;
                        };
                        let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Claude, id)
                        else {
                            continue;
                        };
                        seen.insert(id.to_owned());
                        let busy = row["busy"].as_bool().unwrap_or(false);
                        let phase = self.store.history_phase(&key).map_or_else(
                            || if busy { RunPhase::Running } else { RunPhase::Idle },
                            |phase| {
                                if phase == RunPhase::Idle && busy { RunPhase::Running } else { phase }
                            },
                        );
                        let title = row["title"]
                            .as_str()
                            .filter(|s| !s.is_empty())
                            .unwrap_or(id)
                            .to_owned();
                        let cwd = row["cwd"]
                            .as_str()
                            .filter(|s| !s.is_empty())
                            .map(str::to_owned);
                        let created_at_ms=crate::session_runtime::native_history::millis(&row["created_at"]);
                        let updated_at_ms=crate::session_runtime::native_history::millis(&row["updated_at"])
                            .or(created_at_ms).unwrap_or(0);
                        out.push(SessionSummary {
                            key,
                            title,
                            cwd,
                            updated_at_ms,
                            phase,
                            native_ext: json!({
                                "archived": row["archived"],
                                "live": row["live"],
                                "busy": busy,
                                "project": row["project"],
                                "subagent": row["subagent"],
                                "parentId": row["parent_id"],
                                "rootSessionId": row["root_session_id"],
                                "agentType": row["agent_type"],
                                "createdAt": row["created_at"],
                                "createdAtMs":created_at_ms,"updatedAtMs":updated_at_ms,
                                "sizeBytes": row["size_bytes"],
                                "lastPrompt": row["last_prompt"],
                            }),
                            pending_approval_count: 0,
                            canonical_meta: Default::default(),
                        });
                    }
                }
            }

            for id in self.host().session_ids().await {
                if self.assert_managed_live_owner(&ctx.profile, &id).await.is_err() || !seen.insert(id.clone()) {
                    continue;
                }
                let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Claude, &id) else {
                    continue;
                };
                let phase = self
                    .store
                    .snapshot(&key)
                    .map_or(RunPhase::Idle, |s| s.run_state.phase);
                out.push(SessionSummary {
                    title: id.clone(),
                    key,
                    cwd: None,
                    updated_at_ms: now_ms(),
                    phase,
                    native_ext: json!({ "live": true }),
                    pending_approval_count: 0,
                    canonical_meta: Default::default(),
                });
            }
            Ok(out)
        })
    }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let id = params["conversationId"]
                .as_str()
                .or_else(|| params["id"].as_str())
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .unwrap_or_else(new_uuid_v4);
            let key = SessionKey::validated(&ctx.profile, ProviderId::Claude, &id)
                .map_err(DriverError::bad_request)?;
            let managed=ctx.has_host_requests() && matches!(&self.source,ClaudeSource::Local{..});
            // An already-published draft can be replayed by the same caller; never erase the native session.
            if let Some(existing)=self.store.snapshot(&key){if managed && params["prepare"]==true{self.ready_local_session(ctx,&key,&params).await?;self.ensure_event_bridge(&key).await;return Ok(self.store.snapshot(&key).unwrap_or(existing));}return Ok(existing);}
            let mut snapshot = SessionSnapshot::empty(key);
            let mut ext = Map::new();
            if managed{ext.insert("hostPreparePending".into(),json!(true));if let Some(runtime)=ctx.runtime_id.as_ref(){ext.insert("runtimeIntent".into(),json!(runtime));}}
            if let Some(cwd) = params["cwd"].as_str().filter(|s| !s.is_empty()) {
                ext.insert("cwd".to_owned(), json!(cwd));
            }
            if let Some(title) = params["title"].as_str().filter(|s| !s.is_empty()) {
                ext.insert("title".to_owned(), json!(title));
            }
            if let Some(model) = params["model"].as_str().filter(|s| !s.is_empty()) {
                ext.insert("model".to_owned(), json!(model));
            }
            if !ext.is_empty() {
                snapshot.native_ext = Value::Object(ext);
            }
            if managed {
                let stored=self.store.replace_snapshot(snapshot);
                if params["prepare"]==true {self.ready_local_session(ctx,&stored.key,&params).await?;self.ensure_event_bridge(&stored.key).await;return Ok(self.store.snapshot(&stored.key).unwrap_or(stored));}
                return Ok(stored);
            }
            if params["prepare"].as_bool() == Some(true) {
                self.ensure_remote_prepared(&id, &params).await?;
                self.ensure_event_bridge(&snapshot.key).await;
            }
            Ok(self.store.replace_snapshot(snapshot))
        })
    }

    fn resume_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let generation = self.confirm_runtime_owner(ctx, key, true).await?;
            let full = params["full"].as_bool().unwrap_or(false);
            let snapshot = self
                .hydrate_from_history_and_live(key, Some(&params), full)
                .await;
            if params["prepare"]==true { self.ready_local_session(ctx,key,&params).await?; }
            self.ensure_event_bridge(key).await;
            if self.host().session_config_dir(&key.conversation_id).await.is_some() {
                let generation=if params["prepare"]==true {self.confirm_runtime_owner(ctx,key,true).await?}else{generation};
                self.flush_pending_config(key, generation).await;
                return Ok(self.store.snapshot(key).unwrap_or(snapshot));
            }
            Ok(snapshot)
        })
    }

    fn send_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        attachments: Vec<SessionAttachment>,
        mut params: Value,
        _timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let initial_controls = params.as_object_mut().and_then(|args| args.remove("agclioClaudeInitialControls"));
            let msg_uuid = params["uuid"]
                .as_str()
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .unwrap_or_else(new_uuid_v4);
            self.confirm_runtime_owner(ctx, key, true).await?;
            let recalled = params["recalledMemory"]
                .as_str()
                .filter(|s| !s.trim().is_empty());
            let queue_text = input.as_str().map(str::to_owned);
            let mut frame = build_user_turn_frame(&msg_uuid, input, &attachments, &params, recalled)?;

            if !ctx.owner_pinned() { self.ready_local_session(ctx,key,&params).await?;self.ensure_remote_prepared(&key.conversation_id, &params).await?; }
            let generation = self.confirm_runtime_owner(ctx, key, !ctx.owner_pinned()).await?;
            if let Some(controls) = initial_controls {
                let applied = self.set_config(ctx, key, controls).await.map_err(|mut error| {
                    // No user message has been written, even if a control acknowledgment failed.
                    error.outcome = Some("notDispatched");
                    error
                })?;
                if applied["written"] != true || applied["deferred"] == true {
                    let mut error = DriverError::unavailable("Claude has not confirmed the selected first-turn controls");
                    error.outcome = Some("notDispatched");
                    return Err(error);
                }
                if self.confirm_runtime_owner(ctx, key, false).await? != generation {
                    let mut error = DriverError::conflict("Claude runtime changed while confirming first-turn controls");
                    error.outcome = Some("notDispatched");
                    return Err(error);
                }
            }
            // Register the actual local SDK MCP server once, before writing the
            // native user prompt. Ordinary sends never depend on its availability.
            self.host().prepare_phone_for(key, generation, &self.store).await;
            let active = self.store.inspect_snapshot(key, |s| {
                (matches!(s.run_state.phase, RunPhase::Running | RunPhase::WaitingApproval),
                    priority_input(&s.native_ext["claudeCodeVersion"], !s.pending_approvals.is_empty()))
            });
            let was_running = active.is_some_and(|(running, _)| running);
            let team_priority = ctx.team_dispatch && params["teamDeliveryMode"].as_str()
                .is_some_and(|mode| matches!(mode, "steer" | "interrupt"));
            let is_steer = was_running && (team_priority
                || params["deliveryMode"].as_str() == Some("steer")
                || params["steer"].as_bool().unwrap_or(false));
            let priority = if is_steer { active.and_then(|(_, priority)| priority) } else { None };
            if let Some(priority) = priority { frame["priority"] = json!(priority); }
            let track_as_queued = was_running && (!is_steer || priority == Some("later"));
            if track_as_queued {
                self.store.apply_delta(
                    key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({
                            "queuedMessages": {
                                &msg_uuid: {
                                    "id": &msg_uuid,
                                    "text": queue_text,
                                    "state": "queued",
                                    "attachmentCount": attachments.len(),
                                    "updatedAtMs": now_ms(),
                                }
                            }
                        }),
                    },
                );
            } else if !was_running {
                self.store.apply_delta(
                    key,
                    SessionDelta::RunStateChanged {
                        run_state: RunState {
                            phase: RunPhase::Running,
                            active_turn_id: Some(msg_uuid.clone()),
                            status_text: None,
                            error: None,
                        },
                    },
                );
            }
            self.ensure_event_bridge(key).await;
            self.flush_pending_config(key, generation).await;
            if let Err(error) = self.host().send_frame_at(&key.conversation_id, generation, frame).await {
                if track_as_queued {
                    self.store.apply_delta(key, SessionDelta::NativeExtPatched {
                        patch: json!({ "queuedMessages": { &msg_uuid: Value::Null } }),
                    });
                } else if !was_running {
                    self.store.apply_delta_if(key, SessionDelta::RunStateChanged {
                        run_state: RunState { phase: RunPhase::Error, error: Some(error.to_string()), ..RunState::default() },
                    }, |snapshot| snapshot.is_some_and(|snapshot| {
                        snapshot.run_state.phase == RunPhase::Running
                            && snapshot.run_state.active_turn_id.as_deref() == Some(msg_uuid.as_str())
                    }));
                }
                return Err(map_io_err(error));
            }
            // A modern priority input is atomic at the CLI. A second interrupt
            // could abort the very prompt we just delivered. The pipe write is
            // not evidence of injection; lifecycle/echo remains authoritative.
            if let Some(priority) = priority {
                return Ok(json!({"written":true,"uuid":msg_uuid,"queued":track_as_queued,
                    "priorityRequested":priority,"interruptConfirmed":Value::Null}));
            }
            let should_interrupt = is_steer;
            let mut reply = json!({ "written": true, "uuid": msg_uuid, "queued": track_as_queued, "steered": false, "interruptConfirmed": Value::Null });
            if should_interrupt {
                match self.interrupt_native(key, generation).await {
                    Ok(receipt) => {
                        reply["interruptConfirmed"] = json!(true);
                        reply["interruptReceipt"] = receipt.clone();
                        if receipt["still_queued"].as_array().is_some_and(|ids| ids.iter().any(|id| id.as_str() == Some(msg_uuid.as_str()))) {
                            reply["queued"] = json!(true);
                            self.store.apply_delta_if(key, SessionDelta::NativeExtPatched { patch: json!({
                                "queuedMessages": { &msg_uuid: {
                                    "id": &msg_uuid, "text": queue_text, "state": "queued",
                                    "attachmentCount": attachments.len(), "updatedAtMs": now_ms()
                                } }
                            }) }, |snapshot| snapshot.is_some_and(|s| !s.messages.iter().any(|message| message.id == msg_uuid)));
                        }
                    }
                    Err(error) => {
                        // The user prompt already crossed the pipe; never return a retryable
                        // send error or imply it was not delivered when the interrupt is uncertain.
                        reply["interruptError"] = json!(error.message);
                    }
                }
            }
            Ok(reply)
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let generation = self.confirm_runtime_owner(ctx, key, false).await?;
            let turn = self.store.snapshot(key).map(|snap| (snap.revision, snap.run_state.active_turn_id));
            let receipt = self.interrupt_native(key, generation).await?;
            self.store.mark_turn_cancelling(key, turn);
            Ok(json!({ "interruptRequested": true, "interruptConfirmed": true, "interruptReceipt": receipt }))
        })
    }

    fn respond_approval<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        request_id: &'a str,
        result: Option<Value>,
        error: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let generation = self.confirm_runtime_owner(ctx, key, false).await?;
            let pending = self.store.snapshot(key).and_then(|s| {
                s.pending_approvals
                    .into_iter()
                    .find(|a| a.request_id == request_id)
            }).ok_or_else(|| DriverError::bad_request("Claude approval is no longer pending in this session"))?;
            let (response_frame, followup_mode_frame, _) =
                build_approval_frames(Some(&pending), request_id, result, error)?;
            self.ensure_event_bridge(key).await;
            self.host()
                .send_frame_at(&key.conversation_id, generation, response_frame)
                .await
                .map_err(map_io_err)?;
            self.store.apply_delta(
                key,
                SessionDelta::ApprovalResolved {
                    request_id: request_id.to_owned(),
                },
            );
            let mut next_mode = Value::Null;
            if let Some(mode_frame) = followup_mode_frame {
                let req = &mode_frame["request"];
                let receipt = self.host().session_control_at(&key.conversation_id, generation, req.clone(), Duration::from_secs(15))
                    .await.map_err(map_io_err)?;
                let confirmed = acknowledged_claude_control(req, &receipt)?;
                next_mode = confirmed["mode"].clone();
                apply_config_patch_to_store(&self.store, key, &[confirmed]);
            }
            Ok(json!({ "resolved": request_id, "permissionMode": next_mode }))
        })
    }

    fn set_config<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let generation = self.confirm_runtime_owner(ctx, key, false).await?;
            let scoped = patch.get("configId").is_some() || patch.get("planEnabled").is_some();
            let patch=if scoped {
                let mut snapshot=self.store.snapshot(key).ok_or_else(||DriverError::unavailable("Claude session is not ready"))?;
                if patch.get("configId").is_some(){snapshot.config_options=self.control_catalog(ctx,Some(key),None).await?.config_options;}
                native_session_config_patch(&snapshot,&patch)?
            }else{patch};
            let requests = build_config_control_requests(&patch)?;
            self.ensure_event_bridge(key).await;
            let mut responses = Vec::new();
            let mut deferred_effort=false;
            for req in &requests {
                let previous_mode = if req["subtype"] == "set_permission_mode" {
                    self.store.snapshot(key).and_then(|snap| {
                        snap.config_options.into_iter().find(|opt| opt.id == "permission_mode")
                            .and_then(|opt| opt.value.as_str().map(str::to_owned))
                    })
                } else {
                    None
                };
                let resp = match self
                    .host()
                    .session_control_at(&key.conversation_id, generation, req.clone(), Duration::from_secs(15))
                    .await
                    .map_err(map_io_err)
                {
                    Ok(r) => r,
                    Err(err)
                        if err.status == axum::http::StatusCode::SERVICE_UNAVAILABLE
                            && responses.is_empty() =>
                    {
                        let pending = self.stage_offline_config(key, &requests);
                        return Ok(json!({
                            "written": false,
                            "deferred": true,
                            "appliedWhen": "next_wake",
                            "requests": requests,
                            "pendingConfig": pending,
                        }));
                    }
                    Err(err) => return Err(err),
                };
                let confirmed = acknowledged_claude_control(req, &resp)?;
                let needs_settings=self.needs_ultracode_observation(key,req,&confirmed);
                deferred_effort |= self.project_confirmed_config(key, req, confirmed, previous_mode.as_deref());
                if needs_settings { self.observe_ultracode(key,generation).await; }
                if let Some(sub)=req["subtype"].as_str() {
                    self.store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"pendingConfigRejected":{(sub):Value::Null}})},
                        |snap|snap.is_some_and(|s|!s.native_ext["pendingConfigRejected"][sub].is_null()));
                }
                responses.push(resp);
            }
            Ok(json!({
                "written": true,
                "deferred": deferred_effort,
                "requests": requests,
                "responses": responses,
            }))
        })
    }

    fn delete_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.confirm_runtime_owner(ctx, key, false).await?;
            let dir = self
                .resolve_config_dir(&key.profile, Some(&key.conversation_id), None)
                .await?;
            claude_stdio::history::mutate_session(
                self.host(),
                dir,
                "delete",
                key.conversation_id.clone(),
                None,
                None,
                None,
            )
            .await
            .map_err(map_history_err)?;
            Ok(json!({ "success": true, "deleted": true }))
        })
    }

    fn supports_automatic_title(&self) -> bool { true }

    fn automatic_title<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey,description:&'a str)
        -> Option<BoxFuture<'a,Result<Option<String>,DriverError>>> {
        Some(Box::pin(async move {
            let generation=self.confirm_runtime_owner(ctx,key,false).await?;
            // Native SDK metadata generation; no main-session user/assistant message.
            // Request a suggestion so a concurrent user rename still wins.
            let receipt=self.host().session_control_at(&key.conversation_id,generation,
                json!({"subtype":"generate_session_title","description":description,"persist":false}),
                Duration::from_secs(30)).await.map_err(map_io_err)?;
            if self.confirm_runtime_owner(ctx,key,false).await? != generation {
                return Err(DriverError::conflict("Claude title generation owner changed"));
            }
            if receipt["subtype"]!="success" {
                return Err(DriverError::unavailable(receipt["error"].as_str().unwrap_or("Claude title request rejected")));
            }
            Ok(receipt["response"]["title"].as_str().map(str::trim)
                .filter(|title| !title.is_empty()).map(str::to_owned))
        }))
    }

    fn rename_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        title: String,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.confirm_runtime_owner(ctx, key, false).await?;
            let clean = title.trim().to_owned();
            if clean.is_empty() {
                return Err(DriverError::bad_request("Claude session title is required"));
            }
            let dir = self
                .resolve_config_dir(&key.profile, Some(&key.conversation_id), None)
                .await?;
            claude_stdio::history::mutate_session(
                self.host(),
                dir,
                "rename",
                key.conversation_id.clone(),
                Some(clean.clone()),
                None,
                None,
            )
            .await
            .map_err(map_history_err)?;
            Ok(json!({ "success": true, "renamed": true, "title": clean }))
        })
    }

    fn archive_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        archived: bool,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.confirm_runtime_owner(ctx, key, false).await?;
            let dir = self
                .resolve_config_dir(&key.profile, Some(&key.conversation_id), None)
                .await?;
            claude_stdio::history::archive_session(
                self.host(),
                dir,
                key.conversation_id.clone(),
                archived,
            )
            .await
            .map_err(map_history_err)
        })
    }

    fn fork_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            self.confirm_runtime_owner(ctx, key, false).await?;
            let new_id = params["newId"]
                .as_str()
                .or_else(|| params["new_id"].as_str())
                .or_else(|| params["conversationId"].as_str())
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .unwrap_or_else(new_uuid_v4);
            let title = params["title"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            let dir = self
                .resolve_config_dir(&key.profile, Some(&key.conversation_id), Some(&params))
                .await?;
            claude_stdio::history::mutate_session(
                self.host(),
                dir,
                "fork",
                key.conversation_id.clone(),
                title.clone(),
                None,
                Some(new_id.clone()),
            )
            .await
            .map_err(map_history_err)?;
            let new_key = SessionKey::validated(&ctx.profile, ProviderId::Claude, &new_id)
                .map_err(DriverError::bad_request)?;
            let mut snap = self
                .hydrate_from_history_and_live(&new_key, Some(&params), true)
                .await;
            if let Some(t) = title {
                self.store.apply_delta(
                    &new_key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "title": t }),
                    },
                );
                snap = self.store.snapshot_or_empty(&new_key);
            }
            Ok(snap)
        })
    }

    fn compact_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.confirm_runtime_owner(ctx, key, false).await?;
            let instructions = params["instructions"]
                .as_str()
                .or_else(|| params["prompt"].as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty());
            let command = match instructions {
                Some(extra) => format!("/compact {extra}"),
                None => "/compact".to_owned(),
            };
            let uuid = new_uuid_v4();
            let frame = json!({
                "type": "user",
                "uuid": uuid,
                "message": { "role": "user", "content": command }
            });
            self.ensure_remote_prepared(&key.conversation_id, &params)
                .await?;
            let generation = self.confirm_runtime_owner(ctx, key, true).await?;
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Running,
                        active_turn_id: Some(uuid.clone()),
                        status_text: Some("Compacting context".to_owned()),
                        error: None,
                    },
                },
            );
            self.ensure_event_bridge(key).await;
            self.host()
                .send_frame_at(&key.conversation_id, generation, frame)
                .await
                .map_err(map_io_err)?;
            Ok(json!({ "written": true, "command": command, "uuid": uuid }))
        })
    }

    fn revert_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.confirm_runtime_owner(ctx, key, false).await?;
            let raw_before = params["before"]
                .as_str()
                .or_else(|| params["userMessageId"].as_str())
                .or_else(|| params["messageId"].as_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::bad_request("Claude rewind requires 'before' prompt UUID"))?;
            let before = raw_before.strip_prefix("user_").unwrap_or(raw_before).to_owned();
            let restore_code = params["restoreCode"]
                .as_bool()
                .or_else(|| params["restore_code"].as_bool())
                .unwrap_or(false);
            let dry_run = params["dryRun"]
                .as_bool()
                .or_else(|| params["dry_run"].as_bool())
                .unwrap_or(false);

            let mut file_rewind = Value::Null;
            if restore_code || dry_run {
                if !ctx.owner_pinned() {
                    self.ready_local_session(ctx, key, &params).await?;
                    self.ensure_remote_prepared(&key.conversation_id, &params).await?;
                }
                let generation = self.confirm_runtime_owner(ctx, key, !ctx.owner_pinned()).await?;
                file_rewind = self
                    .host()
                    .session_control_at(&key.conversation_id, generation,
                        json!({
                            "subtype": "rewind_files",
                            "user_message_id": before,
                            "dry_run": dry_run,
                        }),
                        Duration::from_secs(30),
                    )
                    .await
                    .map_err(map_io_err)?;
                if file_rewind["subtype"] != "success" {
                    return Err(DriverError::unavailable(file_rewind["error"].as_str().unwrap_or("Claude native file rewind was rejected")));
                }
                if file_rewind["response"]["canRewind"] != true {
                    return Err(DriverError::unavailable(file_rewind["response"]["error"].as_str().unwrap_or("Claude native file checkpoint is unavailable")));
                }
                // A preview must never change conversation history, even after a cold resume.
                // Report incomplete file restores rather than claiming code and chat were restored.
                if dry_run {
                    return Ok(json!({ "success": true, "dryRun": true, "fileRewind": file_rewind }));
                }
                if ["skippedLinks", "skippedForFailedBackup"].iter().any(|field| file_rewind["response"][*field].as_u64().unwrap_or(0) > 0) {
                    return Err(DriverError::unavailable("Claude restored only some files; conversation history was not changed"));
                }
            }

            let dir = self
                .resolve_config_dir(&key.profile, Some(&key.conversation_id), Some(&params))
                .await?;
            claude_stdio::history::mutate_session(
                self.host(),
                dir,
                "rewind",
                key.conversation_id.clone(),
                None,
                Some(before.clone()),
                None,
            )
            .await
            .map_err(map_history_err)?;
            let _ = self
                .hydrate_from_history_and_live(key, Some(&params), true)
                .await;
            Ok(json!({
                "success": true,
                "rewound": true,
                "before": before,
                "fileRewind": file_rewind,
            }))
        })
    }

    fn native_action<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        action: &'a str,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.assert_managed_live_owner(&key.profile, &key.conversation_id).await?;
            if ctx.profile != key.profile { return Err(DriverError::conflict("Claude storage profile changed")); }
            if self.managed_profile_config(&ctx.profile)?.is_some() {
                if params.get("plan").is_some() || params.get("binary").is_some() || params.get("usage").is_some() {
                    return Err(DriverError::bad_request("Claude managed control does not accept caller execution plans or usage receipts"));
                }
                let scope=if self.store.snapshot(key).is_some(){Some(key)}else{None};
                if matches!(action,"login"|"login_start"|"login_status"|"login_state"|"login_code"|"login_callback"|"login_cancel"|"logout") {
                    let mut owner=ctx.clone(); owner.runtime_id=self.scoped_host_runtime(ctx,scope)?;
                    return self.auth_action(&owner,action,params).await;
                }
                if matches!(action,"status"|"auth_status") {
                    let reply=self.request_claude_host(ctx,scope,"authStatus",json!({"operation":"status","includeVersion":action=="status"})).await?;
                    return Ok(reply["status"].clone());
                }
                if action=="info" || (matches!(action,"mcp"|"mcp_status") && !(params["live"].as_bool()==Some(true) && self.host().has_live_session(&key.conversation_id).await)) {
                    let operation=if action=="info"{"info"}else{"mcp"};
                    return self.request_claude_host(ctx,scope,"controlCatalog",json!({"operation":operation,"cwd":params["cwd"].as_str()})).await;
                }
                if matches!(action,"usage"|"quota"|"quota_groups") {
                    let generation = if scope.is_some() { self.confirm_runtime_owner(ctx, key, false).await? } else { None };
                    let mut reply=self.request_claude_host(ctx,scope,"authStatus",json!({"operation":"usage"})).await?;
                    if scope.is_some() && self.confirm_runtime_owner(ctx, key, false).await? != generation {
                        return Err(DriverError::conflict("Claude native owner changed during quota refresh"));
                    }
                    if !reply["usage"].is_object(){return Err(DriverError::unavailable("Claude native usage unavailable"));}
                    let groups=reply["usage"]["quotaGroups"].clone();
                    reply["success"]=json!(true);
                    reply["quotaGroups"]=groups;
                    return Ok(reply);
                }
            }
            let control = self.host().control();
            match action {
                "status" | "auth_status" => {
                    let plan = self.resolve_control_plan(&params)?;
                    control.status(plan,action=="status").await.map_err(map_io_err)
                }
                "login" | "login_start" => {
                    let plan = self.resolve_control_plan(&params)?;
                    let method = params["method"]
                        .as_str()
                        .unwrap_or("claudeai")
                        .to_owned();
                    control
                        .start_login_flow(plan, method)
                        .await
                        .map_err(map_io_err)
                }
                "login_status" | "login_state" => {
                    let id = params["loginId"]
                        .as_u64()
                        .or_else(|| params["login_id"].as_u64())
                        .or_else(|| {
                            params["loginId"]
                                .as_str()
                                .or_else(|| params["login_id"].as_str())
                                .and_then(|s| s.parse::<u64>().ok())
                        });
                    control.login_status(id).await.map_err(map_io_err)
                }
                "login_code" | "login_callback" => {
                    let id = params["loginId"]
                        .as_u64()
                        .or_else(|| params["login_id"].as_u64())
                        .or_else(|| {
                            params["loginId"]
                                .as_str()
                                .or_else(|| params["login_id"].as_str())
                                .and_then(|s| s.parse::<u64>().ok())
                        })
                        .ok_or_else(|| DriverError::bad_request("login_code requires loginId"))?;
                    let code = params["code"]
                        .as_str()
                        .filter(|s| !s.trim().is_empty())
                        .ok_or_else(|| DriverError::bad_request("login_code requires code"))?
                        .to_owned();
                    control
                        .submit_login_code(id, code)
                        .await
                        .map_err(map_io_err)
                }
                "login_cancel" => {
                    let id = params["loginId"]
                        .as_u64()
                        .or_else(|| params["login_id"].as_u64());
                    control.cancel_login_flow(id).await.map_err(map_io_err)
                }
                "logout" => {
                    let plan = self.resolve_control_plan(&params)?;
                    control.logout(plan).await.map_err(map_io_err)
                }
                "info" => {
                    let plan = self.resolve_control_plan(&params)?;
                    control.query_kind(plan, "info").await.map_err(map_io_err)
                }
                "usage" | "quota" | "quota_groups" => {
                    if params.get("usage").is_some() {
                        return Err(DriverError::bad_request("Claude quota requires a native usage receipt"));
                    }
                    let generation = self.confirm_runtime_owner(ctx, key, false).await?;
                    let mut resp = control.query_kind(self.resolve_control_plan(&json!({}))?, "usage").await.map_err(map_io_err)?;
                    if self.confirm_runtime_owner(ctx, key, false).await? != generation {
                        return Err(DriverError::conflict("Claude native owner changed during quota refresh"));
                    }
                    let groups = resp["usage"]["quotaGroups"].clone();
                    resp["quotaGroups"] = groups;
                    Ok(resp)
                }
                "mcp" | "mcp_status" => {
                    if params["live"].as_bool() == Some(true)
                        && self.host().has_live_session(&key.conversation_id).await
                    {
                        let generation = self.confirm_runtime_owner(ctx, key, false).await?;
                        self.host()
                            .session_control_at(&key.conversation_id, generation,
                                json!({ "subtype": "mcp_status" }),
                                Duration::from_secs(30),
                            )
                            .await
                            .map_err(map_io_err)
                    } else {
                        let plan = self.resolve_control_plan(&params)?;
                        control.query_kind(plan, "mcp").await.map_err(map_io_err)
                    }
                }
                "queue_message" | "enqueue" => {
                    let generation = self.confirm_runtime_owner(ctx, key, false).await?;
                    let text = params["text"]
                        .as_str()
                        .or_else(|| params["message"].as_str())
                        .filter(|s| !s.trim().is_empty())
                        .ok_or_else(|| DriverError::bad_request("queue_message requires text"))?;
                    let uuid = params["uuid"]
                        .as_str()
                        .filter(|s| !s.is_empty())
                        .map(str::to_owned)
                        .unwrap_or_else(new_uuid_v4);
                    let frame = json!({
                        "type": "user",
                        "uuid": uuid,
                        "message": { "role": "user", "content": text }
                    });
                    self.ensure_event_bridge(key).await;
                    self.host()
                        .send_frame_at(&key.conversation_id, generation, frame)
                        .await
                        .map_err(map_io_err)?;
                    self.store.apply_delta(
                        key,
                        SessionDelta::NativeExtPatched {
                            patch: json!({
                                "queuedMessages": {
                                    &uuid: { "id": &uuid, "text": text, "state": "queued", "updatedAtMs": now_ms() }
                                }
                            }),
                        },
                    );
                    Ok(json!({ "queued": true, "uuid": uuid }))
                }
                "steer" | "send_queued_now" => {
                    let generation = self.confirm_runtime_owner(ctx, key, false).await?;
                    self.ensure_event_bridge(key).await;
                    let mut steered_uuid = params["messageUuid"]
                        .as_str()
                        .or_else(|| params["id"].as_str())
                        .map(str::to_owned);
                    let mut wrote_prompt = false;
                    if let Some(text) = params["text"]
                        .as_str()
                        .or_else(|| params["message"].as_str())
                        .filter(|s| !s.trim().is_empty())
                    {
                        let uuid = steered_uuid.unwrap_or_else(new_uuid_v4);
                        let priority = self.store.inspect_snapshot(key, |s| {
                            matches!(s.run_state.phase, RunPhase::Running | RunPhase::WaitingApproval)
                                .then(|| priority_input(&s.native_ext["claudeCodeVersion"], !s.pending_approvals.is_empty())).flatten()
                        }).flatten();
                        let mut frame = json!({"type":"user","uuid":uuid,"message":{"role":"user","content":text}});
                        if let Some(priority) = priority { frame["priority"] = json!(priority); }
                        self.host().send_frame_at(&key.conversation_id,generation,frame).await.map_err(map_io_err)?;
                        if let Some(priority) = priority {
                            return Ok(json!({"written":true,"uuid":uuid,"priorityRequested":priority,
                                "queued":priority=="later","interruptConfirmed":Value::Null}));
                        }
                        steered_uuid = Some(uuid);
                        wrote_prompt = true;
                    }
                    match self.interrupt_native(key, generation).await {
                        Ok(receipt) => Ok(json!({ "steered": true, "uuid": steered_uuid, "interruptConfirmed": true, "interruptReceipt": receipt })),
                        Err(error) if wrote_prompt => Ok(json!({ "written": true, "steered": false, "uuid": steered_uuid, "interruptConfirmed": Value::Null, "interruptError": error.message })),
                        Err(error) => Err(error),
                    }
                }
                "cancel_queued" | "delete_queued" => {
                    let generation = self.confirm_runtime_owner(ctx, key, false).await?;
                    let message_uuid = params["messageUuid"]
                        .as_str()
                        .or_else(|| params["message_uuid"].as_str())
                        .or_else(|| params["id"].as_str())
                        .filter(|s| !s.is_empty())
                        .ok_or_else(|| {
                            DriverError::bad_request("cancel_queued requires messageUuid")
                        })?;
                    let resp = self
                        .host()
                        .session_control_at(&key.conversation_id, generation,
                            json!({
                                "subtype": "cancel_async_message",
                                "message_uuid": message_uuid,
                            }),
                            Duration::from_secs(10),
                        )
                        .await
                        .map_err(map_io_err)?;
                    if resp["subtype"] == "success" && resp["response"]["cancelled"] == true {
                        self.store.apply_delta(
                            key,
                            SessionDelta::NativeExtPatched {
                                patch: json!({ "queuedMessages": { message_uuid: Value::Null } }),
                            },
                        );
                    }
                    Ok(resp)
                }
                crate::session_runtime::drivers::side_question::ACTION => {
                    use crate::session_runtime::drivers::side_question as side;
                    let question=side::question(&params)?;
                    let generation=self.confirm_runtime_owner(ctx,key,false).await?
                        .ok_or_else(||DriverError::unavailable("Claude session is not active"))?;
                    let reply=self.host().session_control_at(&key.conversation_id,Some(generation),
                        json!({"subtype":"side_question","question":question}),side::TIMEOUT)
                        .await.map_err(|e|DriverError::internal(format!("Claude side answer was not confirmed: {e}")))?;
                    if self.confirm_runtime_owner(ctx,key,false).await.map_err(|e| DriverError::internal(e.message))?!=Some(generation){
                        return Err(DriverError::internal("Claude native owner changed during the side question"))
                    }
                    side::claude_answer(&reply,&key.conversation_id)
                }
                "export" | "export_conversation" => {
                    let generation = self.confirm_runtime_owner(ctx, key, false).await?;
                    self.host()
                    .session_control_at(&key.conversation_id, generation,
                        json!({ "subtype": "export_conversation" }),
                        Duration::from_secs(30),
                    )
                    .await
                    .map_err(map_io_err)
                }
                "auto_title" | "generate_session_title" => {
                    let generation = self.confirm_runtime_owner(ctx, key, false).await?;
                    let description = params["description"]
                        .as_str()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(str::to_owned)
                        .or_else(|| {
                            self.store.snapshot(key).and_then(|s| {
                                s.messages
                                    .iter()
                                    .find(|m| m.role == "user" && !m.text.trim().is_empty())
                                    .map(|m| m.text.clone())
                            })
                        })
                        .ok_or_else(|| {
                            DriverError::bad_request("auto_title requires description or user message")
                        })?;
                    let description=crate::session_runtime::sync::native_title_description(&description)
                        .ok_or_else(||DriverError::bad_request("auto_title requires visible user text"))?;
                    let persist = params["persist"].as_bool().unwrap_or(true);
                    let resp = self
                        .host()
                        .session_control_at(&key.conversation_id, generation,
                            json!({
                                "subtype": "generate_session_title",
                                "description": description,
                                "persist": persist,
                            }),
                            Duration::from_secs(60),
                        )
                        .await
                        .map_err(map_io_err)?;
                    if let Some(title) = resp["response"]["title"]
                        .as_str()
                        .map(str::trim)
                        .filter(|s| persist && resp["subtype"]=="success" && !s.is_empty())
                    {
                        self.store.apply_delta(
                            key,
                            SessionDelta::NativeExtPatched {
                                patch: json!({ "title": title }),
                            },
                        );
                        if let Some(sync) = self.store.sync() {
                            sync.sync_rename(key, title);
                        }
                    }
                    Ok(resp)
                }
                "stop_task" => {
                    let generation = self.confirm_runtime_owner(ctx, key, false).await?;
                    let task_id = params["taskId"].as_str().or_else(|| params["task_id"].as_str())
                        .filter(|id| !id.is_empty()).ok_or_else(|| DriverError::bad_request("Claude stop_task requires a native task ID"))?;
                    let receipt = self.host().session_control_at(&key.conversation_id, generation,
                        json!({ "subtype": "stop_task", "task_id": task_id }), Duration::from_secs(15))
                        .await.map_err(map_io_err)?;
                    if receipt["subtype"] != "success" {
                        return Err(DriverError::unavailable(receipt["error"].as_str().unwrap_or("Claude native task stop was rejected")));
                    }
                    // Acknowledged request; task_notification/task_updated remain authoritative for terminal status.
                    Ok(json!({ "stopRequested": true, "taskId": task_id, "nativeReceipt": receipt["response"] }))
                }
                "context_usage" | "get_context_usage" => {
                    let generation = self.confirm_runtime_owner(ctx, key, false).await?;
                    let resp = self
                        .host()
                        .session_control_at(&key.conversation_id, generation,
                            json!({ "subtype": "get_context_usage" }),
                            Duration::from_secs(15),
                        )
                        .await
                        .map_err(map_io_err)?;
                    if let (Some(total), Some(max)) = (
                        resp["response"]["totalTokens"].as_u64(),
                        resp["response"]["maxTokens"].as_u64().filter(|m| *m > 0),
                    ) {
                        let pct = resp["response"]["percentage"]
                            .as_f64()
                            .map(|p| p as f32)
                            .unwrap_or_else(|| (total as f32 / max as f32) * 100.0);
                        self.store.apply_delta(
                            key,
                            SessionDelta::ContextUpdated {
                                context_state: ContextWindowState {
                                    used_tokens: total,
                                    max_tokens: max,
                                    percent: Some(pct),
                                    ..Default::default()
                                },
                            },
                        );
                    }
                    Ok(resp)
                }
                "rewind_files" => {
                    let generation = self.confirm_runtime_owner(ctx, key, false).await?;
                    let user_message_id = params["userMessageId"]
                        .as_str()
                        .or_else(|| params["user_message_id"].as_str())
                        .or_else(|| params["before"].as_str())
                        .filter(|s| !s.is_empty())
                        .ok_or_else(|| {
                            DriverError::bad_request("rewind_files requires userMessageId")
                        })?;
                    let dry_run = params["dryRun"]
                        .as_bool()
                        .or_else(|| params["dry_run"].as_bool())
                        .unwrap_or(false);
                    self.host()
                        .session_control_at(&key.conversation_id, generation,
                            json!({
                                "subtype": "rewind_files",
                                "user_message_id": user_message_id,
                                "dry_run": dry_run,
                            }),
                            Duration::from_secs(30),
                        )
                        .await
                        .map_err(map_io_err)
                }
                "prepare" => {
                    if let ClaudeSource::Remote(remote) = &self.source {
                        let res = remote
                            .prepare_session(&key.conversation_id, params)
                            .await
                            .map_err(map_io_err)?;
                        self.ensure_event_bridge(key).await;
                        Ok(res)
                    } else {
                        Err(DriverError::bad_request(
                            "prepare action is only supported in remote Claude mode",
                        ))
                    }
                }
                other => Err(DriverError::not_implemented(format!(
                    "native action '{other}' not implemented for provider 'claude'"
                ))),
            }
        })
    }
}

#[cfg(test)]
mod host_scope_tests {
    use super::*;
    #[tokio::test]
    async fn managed_discovery_never_substitutes_another_runtime() {
        let (_tx,rx)=tokio::sync::watch::channel(false);
        let store=SessionStore::new();
        let driver=ClaudeDriver::new(claude_stdio::Host::new_for_test(rx),store.clone());
        let key=SessionKey{profile:"work".into(),provider:ProviderId::Claude,conversation_id:"native-key".into()};
        let mut snapshot=SessionSnapshot::empty(key.clone());
        snapshot.native_ext=json!({"claudeOwner":{"runtimeId":"app:linux:debian","generation":1}});
        store.replace_snapshot(snapshot);
        let ctx=DriverContext{profile:"work".into(),..Default::default()};
        assert_eq!(driver.scoped_host_runtime(&ctx,Some(&key)).unwrap().as_deref(),Some("app:linux:debian"));
        let changed=DriverContext{runtime_id:Some("app:linux:ubuntu".into()),..ctx.clone()};
        assert!(driver.scoped_host_runtime(&changed,Some(&key)).is_err());
        let personal=DriverContext{profile:"personal".into(),..Default::default()};
        assert!(driver.scoped_host_runtime(&personal,Some(&key)).is_err());
        let unknown=SessionKey{conversation_id:"unknown".into(),..key.clone()};
        assert!(driver.scoped_host_runtime(&changed,Some(&unknown)).is_err());
        assert_eq!(driver.scoped_host_runtime(&changed,None).unwrap().as_deref(),Some("app:linux:ubuntu"));
    }
}
