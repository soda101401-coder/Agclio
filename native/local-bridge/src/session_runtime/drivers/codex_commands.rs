use super::*;
use super::super::codex_projection::merge_config_options_fenced;

#[path = "codex_auth_action.rs"]
mod auth_action;
#[path = "codex_account_quota.rs"]
pub(super) mod quota;
#[path = "codex_automatic_title.rs"]
mod title;
#[path = "codex_team_reuse.rs"]
mod team_reuse;

#[path = "codex_mcp_config.rs"]
mod mcp_config;

#[path = "codex_capabilities.rs"]
mod capabilities;

fn rejected_thin_resume(reply: &Value) -> bool {
    // Standard invalid-params is a pre-dispatch rejection. Retry only when
    // the native error explicitly names the unsupported thin-resume field.
    reply["success"] == false && reply["code"].as_i64() == Some(-32602)
        && reply["error"].as_str().is_some_and(|message| {
            let message = message.to_ascii_lowercase();
            message.contains("excludeturns")
                && (message.contains("unknown") || message.contains("unsupported")
                    || message.contains("unexpected") || message.contains("unrecognized"))
        })
}

fn check_control_owner(consent: Option<u64>, actual: Option<u64>) -> Result<(), DriverError> {
    if consent.is_some() && consent != actual {
        return Err(DriverError::conflict("Codex permission or plan scope changed; confirm the control again"));
    }
    Ok(())
}

fn permission_catalog_cwd<'a>(requested: Option<&'a str>, canonical: Option<&'a str>, live: bool) -> Result<Option<&'a str>, DriverError> {
    fn valid(path: &str) -> bool {
        std::path::Path::new(path).is_absolute() && !path.chars().any(char::is_control) &&
            !std::path::Path::new(path).components().any(|part| matches!(part, std::path::Component::ParentDir))
    }
    if requested.is_some_and(|p| !valid(p)) || canonical.is_some_and(|p| !valid(p)) {
        return Err(DriverError::bad_request("Invalid Codex catalog working directory"));
    }
    if live && requested.is_some() && requested != canonical {
        return Err(DriverError::conflict("Codex catalog working directory does not match the native thread"));
    }
    Ok(if live { canonical } else { requested })
}

impl CodexDriver {
    async fn ready_provider_context(&self,ctx:&DriverContext,allow_prepare:bool)->Result<DriverContext,DriverError>{
        let mut scoped=ctx.clone();
        let CodexSource::Hosted(host)=&self.source else{return Ok(scoped)};
        let explicit=scoped.runtime_selection().map(str::to_owned);
        let native=if explicit.is_none() && scoped.codex_generation.is_none() && ctx.has_host_requests(){None}else{match self.resolve_codex(&scoped){
            Ok(native)=>Some(native),
            Err(e) if e.status==axum::http::StatusCode::SERVICE_UNAVAILABLE && scoped.codex_generation.is_none()=>None,
            Err(e)=>return Err(e),
        }};
        let native=if let Some(native)=native{native}else{
            if !allow_prepare||!ctx.has_host_requests(){return Err(DriverError::unavailable("Codex selected runtime is not ready"));}
            let receipt=ctx.request_host(crate::session_runtime::host_requests::HostRequest{provider:ProviderId::Codex,profile:ctx.profile.clone(),runtime_id:explicit.clone(),conversation_id:None,kind:"prepare".into(),intent:json!({"operation":"providerRead"})}).await?;
            let runtime=receipt["runtimeId"].as_str().filter(|id|!id.is_empty()).ok_or_else(||DriverError::unavailable("Codex host did not confirm runtime"))?;
            if explicit.as_deref().is_some_and(|id|id!=runtime){return Err(DriverError::conflict("Codex host runtime changed"));}
            scoped.runtime_id=Some(runtime.to_owned());
            self.resolve_codex(&scoped)?
        };
        let runtime=host.runtime_for_generation(native.generation()).ok_or_else(||DriverError::conflict("Codex host runtime changed"))?;
        if explicit.as_deref().is_some_and(|id|id!=runtime){return Err(DriverError::conflict("Codex host runtime changed"));}
        scoped.codex_generation=Some(native.generation());scoped.runtime_id=Some(runtime);Ok(scoped)
    }

    async fn ready_session_context(&self,ctx:&DriverContext,key:&SessionKey)->Result<DriverContext,DriverError>{
        match self.session_context(ctx,key,true){
            Ok(scoped)=>Ok(scoped),
            Err(e) if e.status==axum::http::StatusCode::SERVICE_UNAVAILABLE && !ctx.team_dispatch && ctx.codex_generation.is_none() && ctx.has_host_requests()=>{
                // Only prepare the recorded original runtime (or explicit runtime for native history recovery).
                let owner=self.store.inspect_snapshot(key,|s|s.native_ext["codexOwner"]["runtimeId"].as_str().map(str::to_owned)).flatten();
                let explicit=ctx.runtime_selection().map(str::to_owned);
                if owner.as_ref().zip(explicit.as_ref()).is_some_and(|(a,b)|a!=b){return Err(DriverError::conflict("Codex session belongs to another runtime"));}
                let runtime=owner.or(explicit).ok_or_else(||DriverError::conflict("Codex session runtime has not been established"))?;
                let mut scoped=ctx.clone();scoped.runtime_id=Some(runtime);
                let prepared=self.ready_provider_context(&scoped,true).await?;
                self.session_context(&prepared,key,true)
            },Err(e)=>Err(e)
        }
    }

    fn stage_offline_config(&self, key: &SessionKey, normalized: &Value, owner: Option<(&str,u64)>) -> Result<Value,DriverError> {
        let snapshot = self.store.snapshot(key).ok_or_else(||DriverError::unavailable("Codex session is not ready"))?;
        let before = snapshot.native_ext["pendingConfig"].clone();
        let mut pending = before.as_object().cloned().unwrap_or_default();
        if let Some(obj) = normalized.as_object() {
            // Native profiles and direct sandbox policies are alternative settings.
            // An older pending profile must not be replayed over a newer sandbox choice.
            if obj.contains_key("permissions") {
                pending.remove("sandboxPolicy");
                pending.remove("sandbox");
                pending.remove("sandboxMode");
            } else if obj.contains_key("sandboxPolicy") || obj.contains_key("sandbox") || obj.contains_key("sandboxMode") {
                pending.remove("permissions");
            }
            for (k, v) in obj {
                if k != "threadId" { pending.insert(k.clone(), v.clone()); }
            }
        }
        let merged = Value::Object(pending);
        // NativeExtPatched uses JSON merge-patch, so removals need explicit tombstones.
        let mut patch = merged.as_object().cloned().unwrap_or_default();
        for field in before.as_object().into_iter().flat_map(|o|o.keys()) {
            if !patch.contains_key(field) { patch.insert(field.clone(), Value::Null); }
        }
        // Every deferred choice is only intent; keep the last observed settings.
        self.store.apply_delta_if(
            key,
            SessionDelta::NativeExtPatched { patch: json!({ "pendingConfig": patch }) },
            |s|s.is_some_and(|s|s.native_ext["pendingConfig"]==before &&
                owner.is_none_or(|(runtime,generation)|s.native_ext["codexOwner"]["runtimeId"].as_str()==Some(runtime)&&s.native_ext["codexOwner"]["generation"].as_u64()==Some(generation))),
        ).ok_or_else(||DriverError::conflict("Codex session controls changed before preparation"))?;
        Ok(merged)
    }

    async fn lock_control_binding(&self, ctx:&DriverContext)
        -> Result<Option<(tokio::sync::OwnedMutexGuard<()>,bool)>,DriverError> {
        let CodexSource::Hosted(host)=&self.source else{return Ok(None)};
        let runtime=ctx.runtime_selection().ok_or_else(||DriverError::conflict("Codex control runtime is not established"))?;
        let generation=ctx.codex_generation.ok_or_else(||DriverError::conflict("Codex control generation is not established"))?;
        host.lock_controls(runtime,generation,&ctx.profile).await.map(Some).map_err(|err|
            if err.kind()==std::io::ErrorKind::InvalidInput {DriverError::conflict(err.to_string())} else {DriverError::unavailable(err.to_string())})
    }

    async fn flush_pending_config(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        override_pending: Option<Value>,
    ) {
        let pending = override_pending.or_else(|| {
            self.store
                .snapshot(key)
                .and_then(|s| s.native_ext.get("pendingConfig").cloned())
        });
        let Some(mut payload) = pending.filter(|v| v.as_object().is_some_and(|m| !m.is_empty())) else {
            return;
        };
        let pending_receipt=payload.clone();
        payload["threadId"] = json!(key.conversation_id);
        if let Ok(reply) = self
            .rpc(ctx, "thread/settings/update", payload.clone(), Duration::from_secs(15))
            .await
        {
            if let Ok(result) = extract_rpc_result(&reply) {
                // An empty native ACK is acceptance, not an observed selection.
                // The existing thread/settings/updated notification owns that state.
                merge_config_options(&self.store, key, extract_config_options(&result["threadSettings"]));
                self.store.apply_delta_if(
                    key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "pendingConfig": Value::Null }),
                    },
                    |s|s.is_some_and(|s|s.native_ext["pendingConfig"]==pending_receipt),
                );
            }
        }
    }
}

impl ProviderDriver for CodexDriver {
    fn pin_voice_worker_runtime<'a>(&'a self,ctx:&'a DriverContext)->BoxFuture<'a,Result<DriverContext,DriverError>> {
        Box::pin(self.ready_provider_context(ctx,true))
    }

    fn pin_voice_owner<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey,_params:&'a Value)->BoxFuture<'a,Result<DriverContext,DriverError>>{Box::pin(async move{
        let mut pinned=ctx.clone();
        if ctx.voice_pinned && crate::session_runtime::voice_worker::is_worker(&self.store,key) {
            if !crate::session_runtime::voice_worker::pinned_worker(&self.store,key,ctx) {
                return Err(DriverError::conflict("Independent voice worker owner changed"));
            }
            let mut scoped=self.session_context(ctx,key,false)?;
            let native=self.resolve_codex(&scoped)?;
            if scoped.codex_generation!=Some(native.generation()) {
                return Err(DriverError::conflict("Independent voice worker generation changed"));
            }
            scoped.host_requests=None;scoped.team_dispatch=false;scoped.voice_pinned=true;
            return Ok(scoped);
        }
        if matches!(&self.source,CodexSource::Hosted(_)) && pinned.codex_generation.is_none(){
            pinned=self.ready_session_context(&pinned,key).await?;
            let previous=self.store.inspect_snapshot(key,|s|s.native_ext["codexOwner"]["generation"].as_u64()).flatten();
            if pinned.codex_generation!=previous{self.resume_session(&pinned,key,json!({})).await?;}
        }
        let live=self.resolve_codex(&pinned)?;
        if pinned.codex_generation.is_some_and(|g|g!=live.generation()){return Err(DriverError::conflict("Codex voice generation changed"));}
        pinned.codex_generation=Some(live.generation());
        pinned=self.pin_dispatch_owner(&pinned,key).await?;
        pinned.host_requests=None;pinned.team_dispatch=false;pinned.voice_pinned=true;Ok(pinned)
    })}

    fn pin_dispatch_owner<'a>(&'a self, ctx:&'a DriverContext, key:&'a SessionKey) -> BoxFuture<'a,Result<DriverContext,DriverError>> {
        Box::pin(team_reuse::pin(self,ctx,key,false))
    }

    fn supports_completed_team_resume(&self) -> bool { matches!(&self.source,CodexSource::Hosted(_)) }
    fn pin_completed_team_owner<'a>(&'a self, ctx:&'a DriverContext, key:&'a SessionKey)
        -> Option<BoxFuture<'a,Result<DriverContext,DriverError>>> {
        Some(Box::pin(team_reuse::pin(self,ctx,key,true)))
    }

    fn id(&self) -> ProviderId {
        ProviderId::Codex
    }

    fn capabilities(&self) -> crate::session_runtime::types::ProviderCapabilities {
        capabilities::declared()
    }

    fn probe_auth<'a>(&'a self, ctx: &'a DriverContext) -> BoxFuture<'a, Result<crate::session_runtime::auth_catalog::ProviderAuthStatus, DriverError>> {
        Box::pin(quota::probe(self, ctx))
    }

    fn auth_action<'a>(&'a self, ctx: &'a DriverContext, action: &'a str, params: Value) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(auth_action::dispatch(self, ctx, action, params))
    }

    fn native_auth_stream(self:Arc<Self>,ctx:DriverContext,action:String,ws:axum::extract::ws::WebSocketUpgrade)->BoxFuture<'static,axum::response::Response>{Box::pin(async move{
        use axum::extract::ws::Message;
        if action!="login-watch"{return crate::session_runtime::err_response(DriverError::not_implemented("Unsupported Codex auth stream"))}
        let scope=match self.ready_provider_context(&ctx,true).await{Ok(v)=>v,Err(e)=>return crate::session_runtime::err_response(e)};
        let native=match self.resolve_codex(&scope){Ok(v)=>v,Err(e)=>return crate::session_runtime::err_response(e)};
        if ctx.codex_generation.is_some_and(|g|g!=native.generation()){return crate::session_runtime::err_response(DriverError::conflict("Codex auth owner changed"))}
        let mut events=native.subscribe_events();let first=native.login_transaction().await;
        ws.on_upgrade(move|mut socket|async move{
            let mut timer=tokio::time::interval(Duration::from_secs(2));let mut last=first.clone();
            if socket.send(Message::Text(json!({"type":"transaction","transaction":first}).to_string().into())).await.is_err(){return}
            loop{tokio::select!{
                _=timer.tick()=>{if !native.is_running_fast(){break}},
                inbound=socket.recv()=>{if matches!(inbound,None|Some(Err(_))|Some(Ok(Message::Close(_)))){break}},
                event=events.recv()=>{let changed=match event{Ok(frame)=>{let Ok(frame)=serde_json::from_str::<Value>(frame.as_str())else{continue};matches!(frame["data"]["method"].as_str(),Some("account/updated"|"mcpServer/oauthLogin/completed"))},Err(tokio::sync::broadcast::error::RecvError::Lagged(_))=>true,Err(_)=>break};
                    let transaction=native.login_transaction().await;
                    if transaction==last&&!changed{continue}last=transaction.clone();
                    if socket.send(Message::Text(json!({"type":"transaction","transaction":transaction,"accountChanged":changed}).to_string().into())).await.is_err(){break}
                }
            }}
        })
    })}

    fn control_catalog<'a>(&'a self, ctx: &'a DriverContext, key: Option<&'a SessionKey>, cwd: Option<&'a str>) -> BoxFuture<'a, Result<crate::session_runtime::types::ProviderControlCatalog,DriverError>> {
        Box::pin(async move {
            use crate::session_runtime::types::{ConfigOption,ProviderControlCatalog};
            let scoped=if let Some(key)=key{self.session_context(ctx,key,false)?}else{self.ready_provider_context(ctx,true).await?};
            let binding = self.lock_control_binding(&scoped).await?;
            if binding.as_ref().is_some_and(|(_,live)|!*live) {
                return Err(DriverError::unavailable("Codex native controls are not currently live"));
            }
            let (model_provider, native_cwd)=if let Some(key)=key {
                let reply=self.rpc(&scoped,"thread/read",json!({"threadId":key.conversation_id}),Duration::from_secs(30)).await?;
                let r=extract_rpc_result(&reply)?;
                (r["thread"]["modelProvider"].as_str().or_else(||r["modelProvider"].as_str()).filter(|m|!m.is_empty()&&*m!="null").map(str::to_owned),
                 r["thread"]["cwd"].as_str().filter(|cwd| !cwd.is_empty()).map(str::to_owned))
            }else{(None,None)};
            let models=self.native_model_catalog(&scoped,model_provider.as_deref()).await?;
            let snapshot=key.and_then(|key|self.store.snapshot(key));
            let canonical_cwd=native_cwd.as_deref().or_else(||snapshot.as_ref().and_then(|s|s.canonical_meta.cwd.as_deref()));
            let permissions_cwd=permission_catalog_cwd(cwd, canonical_cwd, key.is_some())?;
            let observed=|id:&str| snapshot.as_ref().and_then(|s|s.config_options.iter().find(|o|o.id==id)).map(|o|o.value.clone()).unwrap_or(Value::Null);
            let current_model=observed("model");
            let selected=current_model.as_str().or_else(||models.iter().find(|m|m["isDefault"]==true).and_then(codex_model_slug));
            let model_value=if current_model.is_null() && key.is_none() { selected.map(|s|json!(s)).unwrap_or(Value::Null) } else { current_model.clone() };
            let mut opts=Vec::new();
            let option=|id:&str,category:&str,label:&str,value:Value,choices:Vec<Value>|ConfigOption{id:id.into(),category:category.into(),label:label.into(),description:None,control_type:Some("select".into()),value,choices};
            opts.push(option("model","model","Model",model_value,models.iter().filter_map(|m|{let slug=codex_model_slug(m)?;Some(json!({"id":slug,"label":m["displayName"].as_str().unwrap_or(slug),"native":m}))}).collect()));
            if let Some(model)=models.iter().find(|m|codex_model_slug(m)==selected) {
                let efforts=model["supportedReasoningEfforts"].as_array().map(|rows|rows.iter().filter_map(|r|{let id=r["reasoningEffort"].as_str()?;Some(json!({"id":id,"label":id,"native":r}))}).collect::<Vec<_>>()).unwrap_or_default();
                let effort_value=observed("effort");
                let effort_value=if effort_value.is_null() && key.is_none() { model["defaultReasoningEffort"].as_str().filter(|s|!s.is_empty()).map(|s|json!(s)).unwrap_or(Value::Null) } else { effort_value };
                if !efforts.is_empty(){opts.push(option("effort","thought_level","Reasoning Effort",effort_value,efforts));}
            }
            let mut errors=Vec::new();let mut modes=Vec::new();
            match self.rpc(&scoped,"collaborationMode/list",json!({}),Duration::from_secs(30)).await.and_then(|r|extract_rpc_result(&r).cloned()) {
                Ok(body)=>{modes=body["data"].as_array().cloned().unwrap_or_default();let choices=modes.iter().filter_map(|m|{let id=m["mode"].as_str()?;Some(json!({"id":id,"label":m["name"].as_str().unwrap_or(id),"native":m}))}).collect::<Vec<_>>();let mode_value=observed("collaborationMode");let mode_value=if mode_value.is_null() && key.is_none() && choices.iter().any(|c|c["id"]=="default") { json!("default") } else { mode_value };if !choices.is_empty(){opts.push(option("collaborationMode","mode","Mode",mode_value,choices));}}
                Err(e)=>errors.push(json!({"control":"mode","message":e.message})),
            }
            let policy_response=match self.rpc(&scoped,"configRequirements/read",json!({}),Duration::from_secs(30)).await.and_then(|r|extract_rpc_result(&r).cloned()) {Ok(b)=>Some(b),Err(e)=>{errors.push(json!({"control":"permissions","message":e.message}));None}};
            let policy=policy_response.as_ref().map(|b|b["requirements"].clone()).unwrap_or(Value::Null);
            let mut tiers_by_model=serde_json::Map::new();
            if models.iter().any(|m|m["serviceTiers"].as_array().is_some()) {
                if let Some(policy_reply)=policy_response.as_ref() {
                    let mut flags=std::collections::HashMap::new(); let mut cursor=None::<String>; let mut seen=HashSet::new(); let mut complete=false;
                    for _ in 0..10 {
                        let mut args=json!({"limit":100}); if let Some(cursor)=cursor.as_ref(){args["cursor"]=json!(cursor);}
                        match self.rpc(&scoped,"experimentalFeature/list",args,Duration::from_secs(10)).await.and_then(|r|extract_rpc_result(&r).cloned()) {
                            Ok(body)=>{let Some(rows)=body["data"].as_array().filter(|rows|rows.len()<=100) else{break}; for row in rows {if let Some((name,enabled))=row["name"].as_str().zip(row["enabled"].as_bool()){flags.insert(name.to_owned(),enabled);}} cursor=body["nextCursor"].as_str().filter(|v|!v.is_empty()&&*v!="null").map(str::to_owned);if let Some(next)=cursor.as_ref(){if !seen.insert(next.clone()){break;}}else{complete=true;break;}},
                            Err(e)=>{errors.push(json!({"control":"serviceTier","message":e.message}));break;}
                        }
                    }
                    if complete {
                        let required=&policy["featureRequirements"];
                        let fast=flags.get("fast_mode")==Some(&true)&&required["fast_mode"]!=false;
                        let ultra=flags.get("ultrafast_mode")==Some(&true)&&required["ultrafast_mode"]!=false&&(policy_reply["supportsIndependentSpeedModes"]==true||required["fast_mode"]!=false);
                        let matches=|actual:&Value,id:&str| actual.as_str().is_some_and(|s|s==id||(s=="fast"&&id=="priority")||(s=="priority"&&id=="fast"));
                        for model in &models {
                            let Some(model_id)=codex_model_slug(model) else{continue}; let mut seen=HashSet::new(); let default_tier=&model["defaultServiceTier"];
                            let mut choices=Vec::new(); for m in model["serviceTiers"].as_array().into_iter().flatten(){let Some(id)=m["id"].as_str()else{continue};let permitted=match id {"flex"=>true,"ultrafast"=>ultra,_=>fast};if !permitted||id=="default"||!seen.insert(id.to_owned()){continue;}choices.push(json!({"id":id,"value":id,"label":m["name"].as_str().unwrap_or(id),"description":m["description"],"catalogDefault":matches(default_tier,id)}));}
                            if !choices.is_empty(){choices.insert(0,json!({"id":"default","value":"default","label":"Standard","catalogDefault":default_tier.is_null()||matches(default_tier,"default")})); tiers_by_model.insert(model_id.to_owned(),Value::Array(choices));}
                        }
                    }else{errors.push(json!({"control":"serviceTier","message":"Native feature catalog incomplete"}));}
                }
            }
            if let Some(choices)=selected.and_then(|id|tiers_by_model.get(id)).and_then(Value::as_array) {opts.push(option("serviceTier","speed","Speed",observed("serviceTier"),choices.clone()));}
            let mut profiles=Vec::new();let mut cursor=None::<String>;let mut seen=HashSet::new();
            loop {
                let mut params=json!({"limit":100});if let Some(token)=cursor.as_ref(){params["cursor"]=json!(token);}
                if let Some(cwd)=permissions_cwd { params["cwd"]=json!(cwd); }
                match self.rpc(&scoped,"permissionProfile/list",params,Duration::from_secs(30)).await.and_then(|r|extract_rpc_result(&r).cloned()) {
                    Ok(body)=>{let Some(rows)=body["data"].as_array() else {errors.push(json!({"control":"permissionProfile","message":"Invalid permission profile catalog"}));profiles.clear();break;};profiles.extend(rows.iter().filter(|r|r["allowed"]==true && r["id"].as_str().is_some()).cloned());cursor=body["nextCursor"].as_str().filter(|s|!s.is_empty()&&*s!="null").map(str::to_owned);if let Some(token)=cursor.as_ref(){if !seen.insert(token.clone()){errors.push(json!({"control":"permissionProfile","message":"Repeated native cursor"}));profiles.clear();break;}}else{break;}},
                    Err(e)=>{errors.push(json!({"control":"permissionProfile","message":e.message}));profiles.clear();break;}
                }
            }
            if !profiles.is_empty(){opts.push(option("permissionProfile","permission","Permission Profile",observed("permissionProfile"),profiles.iter().map(|r|json!({"id":r["id"],"label":r["id"],"description":r["description"]})).collect()));}
            for (id,field,label) in [("approvalPolicy","allowedApprovalPolicies","Approval Policy"),("sandboxMode","allowedSandboxModes","Sandbox")] { if let Some(rows)=policy[field].as_array() { let choices=rows.iter().filter(|row|row.is_string()).cloned().collect::<Vec<_>>();if !choices.is_empty(){opts.push(option(id,"permission",label,observed(id),choices));} } }
            let mut model_bound_controls=std::collections::BTreeMap::new();
            let mut model_control_meta=std::collections::BTreeMap::new();
            for model in &models {
                let Some(model_id)=codex_model_slug(model) else{continue};
                let efforts_arr=model["supportedReasoningEfforts"].as_array();
                let efforts:Vec<Value>=efforts_arr.map(|rows|rows.iter().filter_map(|r|{let id=r["reasoningEffort"].as_str()?;Some(json!({"id":id,"label":id,"native":r}))}).collect()).unwrap_or_default();
                let default_effort=model["defaultReasoningEffort"].as_str().filter(|s|!s.is_empty()).map(str::to_owned);
                model_control_meta.insert(model_id.to_owned(),crate::session_runtime::types::ModelControlMeta{efforts_known:Some(efforts_arr.is_some()),thinking_known:None,default_effort:default_effort.clone()});
                let mut bound=Vec::new();
                if !efforts.is_empty(){bound.push(option("effort","thought_level","Reasoning Effort",default_effort.map(|e|json!(e)).unwrap_or(Value::Null),efforts));}
                if let Some(tier_choices)=tiers_by_model.get(model_id).and_then(Value::as_array){if !tier_choices.is_empty(){bound.push(option("serviceTier","speed","Speed",Value::Null,tier_choices.clone()));}}
                model_bound_controls.insert(model_id.to_owned(),bound);
            }
            if binding.is_some() { self.resolve_codex(&scoped)?; }
            Ok(ProviderControlCatalog{provider:ProviderId::Codex,config_options:opts,native_ext:json!({"models":models,"modes":modes,"permissionProfiles":profiles,"serviceTiersByModel":tiers_by_model,"chatDefaults":self.chat_defaults(&scoped).ok(),"diagnostics":errors}),model_bound_controls,model_control_meta})
        })
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            // One explicit refresh must collect the whole native catalog on the
            // same app-server generation. A failed later page is not an empty
            // or partially successful directory.
            let mut scoped = ctx.clone();
            let mut cold = std::collections::HashMap::new();
            let mut cold_read_confirmed=false;
            if let CodexSource::Hosted(host) = &self.source {
                match self.resolve_codex(ctx) {
                    Ok(native) => {
                        scoped.codex_generation = Some(native.generation());
                        scoped.runtime_id = host.runtime_for_generation(native.generation());
                        // The current local native DB contains other model
                        // providers/archives omitted by the native default list.
                        // This is the same explicit directory read, never a wake.
                        if crate::bootstrap::android().is_some() {
                            match super::cold_history::read_profile(&ctx.profile).await {
                                Ok(rows) => {cold_read_confirmed=true;cold.extend(rows.into_iter().map(|row|(row.key.conversation_id.clone(),row)));},
                                Err(err) => eprintln!("agclio: Codex cold catalog unavailable: {:?}",err.kind()),
                            }
                        }
                    }
                    Err(err) if err.status == axum::http::StatusCode::SERVICE_UNAVAILABLE &&
                        ctx.codex_generation.is_none() && !ctx.owner_pinned() && crate::bootstrap::android().is_some() => {
                        // A sleeping CLI is not an empty history. Read its exact
                        // profile-owned DB without starting another process.
                        return super::cold_history::read_profile(&ctx.profile).await.map(|mut rows|{
                            for row in &mut rows{super::cold_history::preserve_native_owner(host,&self.store,row);}
                            rows
                        }).map_err(|failure|DriverError::unavailable(format!("Codex native history unavailable ({:?})",failure.kind())));
                    }
                    Err(err) => return Err(err),
                }
            }
            let ctx = &scoped;
            let native:Result<Vec<Value>,DriverError>=async {
                let mut rows = Vec::new();
                let mut cursor: Option<String> = None;
                let mut pages = NativeCursor::default();
                loop {
                    let mut params = json!({"modelProviders":[]});
                    if let Some(cursor) = cursor.as_deref() { params["cursor"] = json!(cursor); }
                    let reply = self.rpc(ctx, "thread/list", params, Duration::from_secs(30)).await?;
                    let result = extract_rpc_result(&reply)?;
                    let page = result["data"].as_array().or_else(|| result["threads"].as_array())
                        .ok_or_else(|| DriverError::internal("Codex returned an invalid thread list page"))?;
                    rows.extend(page.iter().cloned());
                    cursor = pages.next(&result["nextCursor"])?;
                    if cursor.is_none() { break; }
                }
                Ok(rows)
            }.await;
            let rows=match native{
                Ok(rows)=>rows,
                Err(err) if cold_read_confirmed=>{
                    // The complete read-only native database is a separate
                    // true receipt, not the partial app-server pages.
                    eprintln!("agclio: Codex native directory RPC unavailable ({}); retaining SQLite history",err.status);
                    Vec::new()
                }
                Err(err)=>return Err(err),
            };
            let mut summaries = Vec::with_capacity(rows.len());
            let mut seen_ids = std::collections::HashSet::with_capacity(rows.len());
            for row in rows {
                let Some(id) = row["id"].as_str().filter(|s| !s.is_empty()) else {
                    continue;
                };
                if !seen_ids.insert(id.to_owned()) { continue; }
                let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Codex, id) else {
                    continue;
                };
                let stored = cold.remove(id);
                let raw_title = row["name"].as_str().filter(|s|!s.is_empty())
                    .or_else(||stored.as_ref().map(|s|s.title.as_str()).filter(|s|!s.is_empty()))
                    .or_else(||row["preview"].as_str())
                    .or_else(||row["title"].as_str()).unwrap_or("Codex");
                let cleaned_title = crate::session_runtime::sync::clean_history_title(raw_title);
                let title = if cleaned_title.is_empty() {"Codex".to_owned()}else{cleaned_title};
                let cwd = row["cwd"].as_str().map(str::to_owned).or_else(||stored.as_ref()?.cwd.clone());
                let created_at_ms = codex_timestamp_ms(&row["createdAt"])
                    .or_else(||stored.as_ref()?.native_ext["createdAtMs"].as_i64());
                let updated_at_ms = codex_timestamp_ms(&row["updatedAt"])
                    .or_else(||stored.as_ref()?.native_ext["updatedAtMs"].as_i64())
                    .or(created_at_ms)
                    .or_else(||self.store.inspect_snapshot(&key, |s|crate::session_runtime::native_history::snapshot_times(s).1))
                    .unwrap_or(0);
                let phase = self.store.history_phase(&key).unwrap_or(RunPhase::Idle);
                summaries.push(SessionSummary {
                    key,
                    title,
                    cwd,
                    updated_at_ms,
                    phase,
                    native_ext: json!({
                        "model": row.get("model").filter(|v|!v.is_null()).or_else(||stored.as_ref().map(|s|&s.native_ext["model"])).cloned(),
                        "archived": row["archived"].as_bool().unwrap_or(false),
                        "createdAtMs": created_at_ms,
                        "updatedAtMs": updated_at_ms,
                        "preview":row["preview"].as_str().or_else(||stored.as_ref()?.native_ext["preview"].as_str()),
                        "pinned":stored.as_ref().and_then(|s|s.native_ext["pinned"].as_bool()),
                        "hideFromConversationList":stored.as_ref().and_then(|s|s.native_ext["hideFromConversationList"].as_bool()),
                        "codexOwner": ctx.runtime_selection().zip(ctx.codex_generation).map(|(runtime,generation)|json!({"runtimeId":runtime,"generation":generation})),
                    }),
                    pending_approval_count: 0,
                    canonical_meta: Default::default(),
                });
            }
            let mut live_summaries = Vec::new();
            for key in self.store.list_keys_for(&ctx.profile, Some(ProviderId::Codex)) {
                if seen_ids.contains(&key.conversation_id) {
                    continue;
                }
                let Some(snap) = self.store.snapshot(&key) else {
                    continue;
                };
                if super::super::codex_cloud::is_cloud_session(&self.store,&key,&Value::Null) {
                    continue;
                }
                let is_active = matches!(
                    snap.run_state.phase,
                    RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling
                );
                if !is_active && (snap.messages.is_empty() || snap.canonical_meta.archived) {
                    continue;
                }
                if matches!(&self.source, CodexSource::Hosted(_))
                    && ctx.codex_generation.is_some()
                    && snap.native_ext["codexOwner"]["generation"].as_u64() != ctx.codex_generation
                {
                    continue;
                }
                let raw_title = snap
                    .canonical_meta
                    .title
                    .as_deref()
                    .filter(|s| !s.trim().is_empty())
                    .or_else(|| {
                        snap.messages.iter().find_map(|m| {
                            if m.role == "user" && !m.text.trim().is_empty() {
                                Some(m.text.as_str())
                            } else {
                                None
                            }
                        })
                    })
                    .unwrap_or("Codex");
                let cleaned = crate::session_runtime::sync::clean_history_title(raw_title);
                let title = if cleaned.is_empty() { "Codex".to_owned() } else { cleaned };
                let (created,updated)=crate::session_runtime::native_history::snapshot_times(&snap);
                let previous=cold.remove(&key.conversation_id);
                let mut ext=previous.as_ref().map(|s|s.native_ext.clone()).unwrap_or_else(||json!({}));
                if !ext.is_object(){ext=json!({});}
                ext["model"]=snap.native_ext["model"].clone();
                ext["archived"]=json!(snap.canonical_meta.archived);
                if created>0 {ext["createdAtMs"]=json!(created);}
                if updated>0 {ext["updatedAtMs"]=json!(updated);}
                ext["historySource"]=json!("nativeLive");
                live_summaries.push(SessionSummary {
                    key,
                    title,
                    cwd: snap.canonical_meta.cwd.clone().or_else(||previous.as_ref()?.cwd.clone()),
                    updated_at_ms: updated.max(previous.as_ref().map(|s|s.updated_at_ms).unwrap_or(0)),
                    phase: snap.run_state.phase,
                    native_ext: ext,
                    pending_approval_count: snap.pending_approvals.len() as u32,
                    canonical_meta: snap.canonical_meta.clone(),
                });
            }
            // Preserve native page order and the established live-first
            // projection. The shared history endpoint owns final UI sorting.
            if !live_summaries.is_empty(){
                live_summaries.sort_by(|a,b|b.updated_at_ms.cmp(&a.updated_at_ms));
                live_summaries.append(&mut summaries);
                summaries=live_summaries;
            }
            // SQLite-only summaries are durable native metadata, never proof
            // of an active turn. The common catalogue joins and fences them.
            if let CodexSource::Hosted(host)=&self.source{
                for row in cold.values_mut(){super::cold_history::preserve_native_owner(host,&self.store,row);}
            }
            let mut cold_rows:Vec<_>=cold.into_values().collect();
            cold_rows.sort_by(|a,b|b.updated_at_ms.cmp(&a.updated_at_ms).then_with(||a.key.conversation_id.cmp(&b.key.conversation_id)));
            summaries.extend(cold_rows);
            Ok(summaries)
        })
    }

    fn supports_automatic_title(&self) -> bool { matches!(&self.source, CodexSource::Hosted(_)) }

    fn automatic_title<'a>(&'a self, ctx: &'a DriverContext, key: &'a SessionKey, description: &'a str) -> Option<BoxFuture<'a, Result<Option<String>, DriverError>>> {
        Some(Box::pin(title::generate(self, ctx, key, description)))
    }

    fn create_session<'a>(&'a self, ctx: &'a DriverContext, params: Value) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            if super::super::codex_cloud::is_cloud_params(&params) { return super::super::codex_cloud::create_cloud_session(&self.store, ctx, params); }
            let scoped=self.ready_provider_context(ctx,true).await?;let ctx=&scoped;
            let mut params = if params.is_object() { params } else { json!({}) };
            // Create uses the same consent fence as send. It is not a routing
            // generation and cannot reach thread/start.
            let consent=params.as_object_mut().and_then(|map|map.remove("agclioControlOwner"))
                .map(|raw|raw.as_u64().ok_or_else(||DriverError::bad_request("Invalid Codex control owner"))).transpose()?;
            check_control_owner(consent,ctx.codex_generation)?;
            self.apply_chat_defaults(ctx,&mut params).await?;
            apply_permission_overrides(&mut params, false)?;
            let (reply, team) = self.team_launch_rpc(ctx, "thread/start", params).await?;
            let result = extract_rpc_result(&reply)?;
            let thread_id = result["thread"]["id"]
                .as_str()
                .or_else(|| result["threadId"].as_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("Codex thread/start returned no thread id"))?;
            let key = SessionKey::validated(&ctx.profile, ProviderId::Codex, thread_id)
                .map_err(DriverError::internal)?;
            let mut snapshot = SessionSnapshot::empty(key);
            snapshot.config_options = extract_config_options(result);
            snapshot.native_ext = json!({ "thread": result["thread"], "cwd": result["thread"]["cwd"], "nativeStartSettings":native_start_settings(result),
                "createdAtMs":codex_timestamp_ms(&result["thread"]["createdAt"]), "updatedAtMs":codex_timestamp_ms(&result["thread"]["updatedAt"]) });
            if let Some((codex, launch)) = team {
                let expected = self.stamp_owner(&codex, &mut snapshot).map_err(|error| DriverError { outcome: None, ..error })?;
                if snapshot.native_ext["codexOwner"].is_object() {
                    if let Some(epoch)=reply["account_epoch"].as_u64() {
                        snapshot.native_ext["codexOwner"]["accountEpoch"]=json!(epoch);
                    }
                }
                let created_key = snapshot.key.clone();
                let newly_admitted = self.attach_team_projection(&codex, &mut snapshot, result, launch).await;
                if let Some(published) = self.store.replace_snapshot_at_revision(snapshot, expected) { self.refresh_queue(&codex,&created_key); return Ok(published); }
                self.release_unpublished_team_root(&codex, &created_key, newly_admitted).await;
                return Err(DriverError::internal("Codex native session created but publication conflicted; refresh sessions"));
            }
            Ok(self.store.replace_snapshot(snapshot))
        })
    }

    fn resume_session<'a>(&'a self, ctx: &'a DriverContext, key: &'a SessionKey, mut params: Value) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            if super::super::codex_cloud::is_cloud_session(&self.store, key, &params) {
                return Ok(self.store.snapshot(key).unwrap_or_else(|| SessionSnapshot::empty(key.clone())));
            }
            let scoped = self.ready_session_context(ctx,key).await?; let ctx = &scoped;
            if let Some(live) = self.store.snapshot(key).filter(|s| {
                matches!(
                    s.run_state.phase,
                    RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling
                ) && match &self.source {
                    CodexSource::Hosted(_) => {
                        ctx.codex_generation.is_some()
                            && s.native_ext["codexOwner"]["generation"].as_u64() == ctx.codex_generation
                    }
                    _ => true,
                }
            }) {
                return Ok(live);
            }
            if !params.is_object() {
                params = json!({});
            }
            params["threadId"] = json!(key.conversation_id);
            // Fence the history refresh BEFORE sending native resume. A
            // notification projected while that request is in flight wins.
            let expected_revision = self.store.snapshot_or_empty(key).revision;
            let epoch_before = match &self.source {
                #[cfg(test)]
                CodexSource::Mock(..) => None,
                _ => Some(self.resolve_codex(ctx)?.account_epoch().await),
            };
            params["excludeTurns"] = json!(true);
            let (mut reply, mut team) = self.team_launch_rpc(ctx, "thread/resume", params.clone()).await?;
            let mut thin = true;
            if rejected_thin_resume(&reply) {
                // Release the original provisional Team lease before retrying.
                drop(team);
                params.as_object_mut().unwrap().remove("excludeTurns");
                (reply, team) = self.team_launch_rpc(ctx, "thread/resume", params).await?;
                thin = false;
            }
            let result = extract_rpc_result(&reply)?;
            if result["thread"]["id"].as_str() != Some(key.conversation_id.as_str()) {
                return Err(DriverError::internal("Codex resumed an unexpected thread"));
            }
            history::ensure_history_epoch(epoch_before, &reply)?;
            let receipt_epoch = reply["account_epoch"].as_u64();
            let native_result = reply["result"].take();
            let hydrated = self.hydrate_resume_history(ctx, key, native_result, thin, receipt_epoch).await?;
            let result = &hydrated;
            #[cfg(test)]
            if matches!(&self.source, CodexSource::Mock(..)) {
                return Ok(self.store.replace_snapshot_at_revision(
                    build_codex_snapshot_with_store(Some(&self.store), key, result),Some(expected_revision))
                    .unwrap_or_else(|| self.store.snapshot_or_empty(key)));
            }
            let (codex, launch) = team.ok_or_else(|| DriverError::internal("Missing Codex runtime"))?;
            if Some(codex.account_epoch().await) != receipt_epoch {
                return Err(DriverError::conflict("Codex account changed during the native history read"));
            }
            let prior_pending = self
                .store
                .inspect_snapshot(key, |s| s.native_ext.get("pendingConfig").cloned())
                .flatten()
                .filter(|v| v.as_object().is_some_and(|m| !m.is_empty()));
            let mut snapshot = build_codex_snapshot_with_store(Some(&self.store), key, result);
            if let (Some(paths), Some(rollout_path)) = (
                self.rollout_paths(ctx),
                result["thread"]["path"].as_str().filter(|p| !p.is_empty()).map(std::path::PathBuf::from),
            ) {
                if let Ok(Ok(rollout)) = tokio::task::spawn_blocking(move || paths.read(&rollout_path)).await {
                    crate::session_runtime::drivers::codex_projection::hydrate_rollout_telemetry(
                        &mut snapshot,
                        &rollout,
                        self.store.pricing_service(),
                    );
                }
            }
            // Preserve the exact queued intent if native resume succeeded but its settings write fails.
            if let Some(pending)=prior_pending.as_ref(){snapshot.native_ext["pendingConfig"]=pending.clone();}
            self.stamp_owner(&codex, &mut snapshot).map_err(|error| DriverError { outcome: None, ..error })?;
            let expected=Some(expected_revision);
            let newly_admitted = self.attach_team_projection(&codex, &mut snapshot, result, launch).await;
            if Some(codex.account_epoch().await) != receipt_epoch {
                self.release_unpublished_team_root(&codex, key, newly_admitted).await;
                return Err(DriverError::conflict("Codex account changed during the native history read"));
            }
            let Some(published) = publish_codex_resume(&self.store, &codex.native_requests(), snapshot, expected).await else {
                self.release_unpublished_team_root(&codex, key, newly_admitted).await;
                if let Some(live) = self.store.snapshot(key).filter(|s| {
                    matches!(
                        s.run_state.phase,
                        RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling
                    ) && s.native_ext["codexOwner"]["generation"].as_u64() == Some(codex.generation())
                }) {
                    return Ok(live);
                }
                return Err(DriverError::internal("Codex native resume received but publication conflicted; reopen session"));
            };
            self.refresh_queue(&codex,key);
            if let Some(pending) = prior_pending {
                self.flush_pending_config(ctx, key, Some(pending)).await;
                return Ok(self.store.snapshot(key).unwrap_or(published));
            }
            Ok(published)
        })
    }

    fn send_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        attachments: Vec<SessionAttachment>,
        mut params: Value,
        timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            if super::super::codex_cloud::is_cloud_session(&self.store, key, &params) {
                let scoped = self.ready_provider_context(ctx, true).await?;
                let launch = self.resolve_codex(&scoped)?.cloud_launch().ok_or_else(|| DriverError::unavailable("Codex CLI launch unavailable for Codex Cloud"))?;
                return super::super::codex_cloud::send_cloud_turn(self.store.clone(), &scoped, launch, key.clone(), input, params).await;
            }
            let consent = params.as_object_mut().and_then(|map|map.remove("agclioControlOwner"))
                .map(|raw|raw.as_u64().ok_or_else(||DriverError::bad_request("Invalid Codex control owner"))).transpose()?;
            // Team dispatch is generation-pinned; ordinary UI may prove replacement by native resume.
            if !ctx.owner_pinned() && matches!(&self.source, CodexSource::Hosted(_)) {
                let live = self.ready_session_context(ctx,key).await?;
                let previous = self.store.inspect_snapshot(key, |s| s.native_ext["codexOwner"]["generation"].as_u64()).flatten();
                check_control_owner(consent, live.codex_generation)?;
                if live.codex_generation != previous { self.resume_session(&live, key, json!({})).await?; }
            }
            let scoped = self.session_context(ctx, key, false)?;
            check_control_owner(consent, scoped.codex_generation)?;
            let ctx = &scoped;
            if !params.is_object() {
                params = json!({});
            }
            let rollout = self.rollout_paths(ctx);
            let inputs = build_codex_turn_inputs(&input, &attachments, &params, rollout).await?;
            if inputs.is_empty() { return Err(DriverError::bad_request("Codex send requires non-empty input or attachments")); }
            if ctx.team_dispatch && params["teamDeliveryMode"].as_str().is_some_and(|mode| matches!(mode,"queue"|"interrupt")) {
                let receipt=params["receiptId"].as_str().filter(|id|!id.is_empty()).ok_or_else(||DriverError::bad_request("Missing Team queue receipt id"))?;
                let completed_epoch=if params["teamResumeCompleted"]==true {
                    Some(self.store.inspect_snapshot(key,|s|s.native_ext["codexOwner"]["accountEpoch"].as_u64()).flatten()
                        .ok_or_else(||DriverError::conflict("Original completed Team account unavailable"))?)
                } else {None};
                let mut queue=json!({"threadId":key.conversation_id,"clientUserMessageId":receipt,"input":inputs});
                if let Some(epoch)=completed_epoch {queue["_agclio_team_resume_epoch"]=json!(epoch);}
                let queued=self.rpc(ctx,"thread/queue/add",queue,Duration::from_secs(30)).await?;
                extract_rpc_result(&queued)?;
                let read=self.rpc(ctx,"thread/read",json!({"threadId":key.conversation_id}),Duration::from_secs(15)).await;
                let idle=read.as_ref().ok().and_then(|reply|extract_rpc_result(reply).ok()).is_some_and(|r|r["thread"]["id"].as_str()==Some(key.conversation_id.as_str())&&r["thread"]["status"]["type"]=="idle");
                let wake=if idle {
                    let mut start=json!({"threadId":key.conversation_id});
                    if let Some(epoch)=completed_epoch {start["_agclio_team_resume_epoch"]=json!(epoch);}
                    match self.rpc(ctx,"thread/queue/start",start,Duration::from_secs(30)).await {Ok(reply)=>Some(extract_rpc_result(&reply).is_ok()),Err(_)=>Some(false)}
                }
                else if params["teamDeliveryMode"]=="interrupt" {Some(self.cancel_turn(ctx,key).await.is_ok())}else{None};
                return Ok(json!({"accepted":true,"wakeConfirmed":wake,"receiptId":receipt}));
            }
            let running_turn = self.store.inspect_snapshot(key, |s| {
                (s.run_state.phase, s.run_state.active_turn_id.clone())
            });
            let active = running_turn.as_ref().is_some_and(|(phase, _)| {
                matches!(phase, RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling)
            });
            let delivery_mode = params["deliveryMode"].as_str();
            let wants_steer = delivery_mode == Some("steer") || params["steer"].as_bool().unwrap_or(false);
            let wants_queue = delivery_mode == Some("followUp") || (active && !wants_steer);
            let client_id = params["clientUserMessageId"].as_str()
                .filter(|id| !id.is_empty()).or_else(|| params["clientTxnId"].as_str().filter(|id| !id.is_empty()));
            if wants_steer {
                // An explicit same-turn input must never become a fresh turn on a race.
                let expected_turn_id = running_turn.as_ref()
                    .filter(|(phase, _)| matches!(phase, RunPhase::Running | RunPhase::WaitingApproval))
                    .and_then(|(_, id)| id.as_deref()).filter(|id| !id.is_empty())
                    .ok_or_else(|| DriverError::conflict("Codex active turn changed; send a new message or queue a follow-up"))?;
                if params.get("expectedTurnId").is_some_and(|id| id.as_str() != Some(expected_turn_id)) {
                    return Err(DriverError::conflict("Codex steering target turn changed before dispatch"));
                }
                let limit = Duration::from_millis(timeout_ms.unwrap_or(120_000).clamp(1, 600_000));
                let mut steer = json!({
                    "threadId": key.conversation_id,
                    "expectedTurnId": expected_turn_id,
                    "input": inputs,
                });
                if let Some(id) = client_id { steer["clientUserMessageId"] = json!(id); }
                let reply = self.rpc(ctx, "turn/steer", steer, limit).await?;
                let result = extract_rpc_result(&reply)?;
                if result["turnId"].as_str() != Some(expected_turn_id) {
                    return Err(DriverError::internal("Codex native steering delivery is unconfirmed"));
                }
                return Ok(reply);
            }
            if wants_queue {
                // Native queue remains queue even if the previous turn ended.
                let limit = Duration::from_millis(timeout_ms.unwrap_or(30_000).clamp(1, 600_000));
                let mut q_params = json!({
                    "threadId": key.conversation_id,
                    "input": inputs,
                });
                if let Some(id) = client_id { q_params["clientUserMessageId"] = json!(id); }
                let queued = self.rpc(ctx, "thread/queue/add", q_params, limit).await?;
                let result = extract_rpc_result(&queued)?;
                let submission = &result["queuedSubmission"];
                if !submission["id"].as_str().is_some_and(|id| !id.is_empty()) ||
                    client_id.is_some_and(|id| submission["clientUserMessageId"].as_str() != Some(id)) {
                    return Err(DriverError::internal("Codex native follow-up queue delivery is unconfirmed"));
                }
                // The confirmed add is also an observation trigger. Do not
                // depend exclusively on the lightweight queue invalidation
                // arriving after a reconnect (or between registration events).
                if let Ok(native) = self.resolve_codex(ctx) {
                    self.refresh_queue(&native, key);
                }
                return Ok(json!({ "accepted": true, "queued": true, "queuedSubmissionId": submission["id"] }));
            }
            // Flush any settings changed while Codex was sleeping before starting the turn.
            let pending_before = self.store
                .inspect_snapshot(key, |s| s.native_ext.get("pendingConfig").cloned())
                .flatten()
                .filter(|v| v.as_object().is_some_and(|m| !m.is_empty()));
            if let Some(ref pending) = pending_before {
                self.flush_pending_config(ctx, key, Some(pending.clone())).await;
                if let (Some(p_obj), Some(src)) = (params.as_object_mut(), pending.as_object()) {
                    for field in ["model", "effort", "approvalPolicy", "sandboxPolicy", "collaborationMode"] {
                        if !p_obj.contains_key(field) {
                            if let Some(val) = src.get(field) {
                                p_obj.insert(field.to_owned(), val.clone());
                            }
                        }
                    }
                }
            }
            params["threadId"] = json!(key.conversation_id);
            params["input"] = Value::Array(inputs);
            if params.get("planMode").is_some() {
                self.store.inspect_snapshot(key, |snapshot| {
                    for field in ["model", "effort"] {
                        if params.get(field).is_none() {
                            if let Some(option) = snapshot.config_options.iter().find(|o| o.id == field && o.value.as_str().is_some_and(|v| !v.is_empty())) {
                                params[field] = option.value.clone();
                            }
                        }
                    }
                });
            }
            apply_permission_overrides(&mut params, true)?;
            self.note_team_turn_policy(ctx, key, &params);
            // Only native turn notifications may change the run state; the RPC
            // can fail before dispatch or return after the native turn has ended.
            let limit = Duration::from_millis(timeout_ms.unwrap_or(120_000).clamp(1, 600_000));
            let reply = self.rpc(ctx, "turn/start", params, limit).await?;
            let result = extract_rpc_result(&reply)?;
            if !result["turn"]["id"].as_str().is_some_and(|id| !id.trim().is_empty()) {
                // A successful RPC envelope without its native turn receipt does
                // not establish delivery. Preserve the reserved transaction.
                return Err(DriverError::internal("Codex native turn delivery is unconfirmed; check the conversation before retrying"));
            }
            Ok(reply)
        })
    }

    fn cancel_turn<'a>(&'a self, ctx: &'a DriverContext, key: &'a SessionKey) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            if super::super::codex_cloud::cancel_cloud_turn(key) { return Ok(json!({ "cancelled": true })); }
            let scoped = self.session_context(ctx, key, false)?; let ctx = &scoped;
            let codex = self.resolve_codex(ctx)?;
            let turn = self.store.inspect_snapshot(key, |snap| {
                (snap.revision, snap.run_state.active_turn_id.clone())
            });
            let deadline = Instant::now() + Duration::from_secs(30);
            let reply = codex_stdio::session_routes::cancel_turn(
                &codex,
                &key.conversation_id,
                deadline,
            )
            .await;
            if reply["success"] != true {
                return Err(DriverError::internal(
                    reply["error"].as_str().unwrap_or("Codex cancel failed"),
                ));
            }
            if reply["result"]["status"].as_str() == Some("alreadyIdle") {
                if let Some((revision, _)) = turn {
                    self.store.apply_delta_if(
                        key,
                        SessionDelta::RunStateChanged {
                            run_state: RunState::default(),
                        },
                        |snapshot| {
                            snapshot.is_some_and(|snap| {
                                snap.revision == revision
                                    && matches!(
                                        snap.run_state.phase,
                                        RunPhase::Starting
                                            | RunPhase::Running
                                            | RunPhase::WaitingApproval
                                            | RunPhase::Cancelling
                                    )
                            })
                        },
                    );
                }
            } else {
                self.store.mark_turn_cancelling(key, turn);
            }
            Ok(reply)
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
            let scoped = self.session_context(ctx, key, false)?;
            let ctx = &scoped;
            use crate::session_runtime::drivers::codex_projection::async_questions as questions;
            if questions::is_request(request_id) {
                let owner = ctx.runtime_selection().zip(ctx.codex_generation);
                // Resolve the actual native binding before claiming the choice.
                let _ = self.resolve_codex(ctx)?;
                let dismissed = error.as_ref().is_some_and(|e| e["cancelled"] == true);
                if error.is_some() && !dismissed {
                    return Err(DriverError::bad_request("Unsupported Codex question response"));
                }
                let (turn, text, active) = questions::claim(&self.store, key, owner, request_id, result.as_ref(), dismissed)?;
                if dismissed { return Ok(json!({"dismissed":true})); }
                let mut params = json!({"threadId":key.conversation_id,"input":[{"type":"text","text":text,"text_elements":[]}]});
                let method = if active { params["expectedTurnId"] = json!(turn); "turn/steer" } else { "turn/start" };
                let reply = match self.rpc(ctx, method, params, Duration::from_secs(120)).await {
                    Ok(reply) => reply,
                    Err(err) => {
                        questions::release_not_dispatched(&self.store,key,owner,&turn,request_id);
                        return Err(err);
                    }
                };
                let result = match extract_rpc_result(&reply) {
                    Ok(result) => result,
                    Err(err) => {
                        if matches!(err.outcome, Some("notDispatched" | "notSupported")) {
                            questions::release_not_dispatched(&self.store,key,owner,&turn,request_id);
                        }
                        return Err(err);
                    }
                };
                if (active && result["turnId"].as_str() != Some(turn.as_str())) ||
                    (!active && result["turn"]["id"].as_str().is_none_or(|id|id.is_empty())) {
                    return Err(DriverError::internal("Codex question answer delivery is unconfirmed"));
                }
                return Ok(reply);
            }
            let codex = self.resolve_codex(ctx)?;
            let reply = codex.reply_request(
                request_id.to_owned(), Some(key.conversation_id.clone()), result, error,
            ).await;
            if reply["outcome"].as_str() == Some("notDispatched") {
                return Err(DriverError::bad_request(reply["error"].as_str().unwrap_or("Codex reply not sent")));
            }
            extract_rpc_result(&reply)?;
            // The write acknowledgement does not settle the native request.
            Ok(reply)
        })
    }

    fn set_config<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let scoped = self.session_context(ctx, key, false)?;
            let ctx = &scoped;
            let binding = self.lock_control_binding(ctx).await?;
            let owner = binding.as_ref().and_then(|_|ctx.runtime_selection().zip(ctx.codex_generation));
            let patch=if let Some(id)=patch["configId"].as_str(){
                let value=patch.get("value").cloned().ok_or_else(||DriverError::bad_request("Configuration value is missing"))?;
                match id {
                    "permissionProfile"=>{let profile=value.as_str().filter(|s|!s.is_empty()).ok_or_else(||DriverError::bad_request("Native permission profile id is required"))?;json!({"permissionMode":format!("native:{profile}")})},
                    "collaborationMode"=>{
                        let mode=value.as_str().filter(|s|!s.is_empty()).ok_or_else(||DriverError::bad_request("Native collaboration mode is required"))?;
                        let snapshot=self.store.snapshot(key).ok_or_else(||DriverError::unavailable("Codex session is not ready"))?;
                        let current=|id:&str|snapshot.config_options.iter().find(|o|o.id==id).map(|o|o.value.clone()).unwrap_or(Value::Null);
                        let model=current("model");
                        if model.as_str().is_none_or(|s|s.is_empty()){return Err(DriverError::unavailable("Codex has not confirmed the current model"));}
                        json!({"collaborationMode":{"mode":mode,"settings":{"model":model,"reasoning_effort":current("effort"),"developer_instructions":Value::Null}}})
                    },
                    "model"|"effort"|"sandboxMode"|"serviceTier"|"cwd"=>{
                        if value.as_str().is_none_or(|s|s.is_empty()){return Err(DriverError::bad_request("Native Codex option id is required"));}json!({(id):value})
                    },
                    "approvalPolicy"=>json!({"approvalPolicy":value}),
                    _=>return Err(DriverError::not_implemented("No native Codex write command for this control")),
                }
            }else{patch};
            let mut normalized = normalize_codex_config_patch(&patch)?;
            if super::team::turn_denies_team(&normalized) { self.note_team_turn_policy(ctx, key, &normalized); }
            if let Some(cwd)=normalized.get("cwd"){if cwd.as_str().is_none_or(|s|s.trim().is_empty()||s.chars().any(char::is_control)){return Err(DriverError::bad_request("Invalid Codex working directory"));}}
            normalized["threadId"] = json!(key.conversation_id);
            if binding.as_ref().is_some_and(|(_,live)|!*live) {
                if normalized.get("cwd").is_some() || ctx.owner_pinned() {
                    return Err(DriverError::unavailable("Codex native session is not currently live"));
                }
                let pending = self.stage_offline_config(key, &normalized, owner)?;
                return Ok(json!({"success":true,"deferred":true,"appliedWhen":"next_wake","pendingConfig":pending}));
            }
            let reply = match self
                .rpc(
                    ctx,
                    "thread/settings/update",
                    normalized.clone(),
                    Duration::from_secs(30),
                )
                .await
            {
                Ok(r) => r,
                Err(err) if err.status == axum::http::StatusCode::SERVICE_UNAVAILABLE && normalized.get("cwd").is_none() => {
                    let pending = self.stage_offline_config(key, &normalized, owner)?;
                    return Ok(json!({
                        "success": true,
                        "deferred": true,
                        "appliedWhen": "next_wake",
                        "pendingConfig": pending,
                    }));
                }
                Err(err) => return Err(err),
            };
            let result = extract_rpc_result(&reply)?;
            if normalized.get("cwd").is_some(){
                let receipt=self.rpc(ctx,"thread/read",json!({"threadId":key.conversation_id}),Duration::from_secs(30)).await?;
                let observed=extract_rpc_result(&receipt)?;
                let thread=&observed["thread"];
                if thread["id"].as_str()!=Some(key.conversation_id.as_str()){return Err(DriverError::conflict("Codex cwd readback belongs to another thread"));}
                let actual=thread["cwd"].as_str().filter(|s|!s.is_empty()).ok_or_else(||DriverError::unavailable("Codex did not confirm working directory"))?;
                self.store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"cwd":actual,"thread":{"cwd":actual}})});
            }
            // Current Codex returns {} and publishes actual settings via the
            // native event. Older servers may include an observed threadSettings.
            merge_config_options_fenced(&self.store, key, extract_config_options(&result["threadSettings"]), owner);
            Ok(reply)
        })
    }

    fn delete_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let scoped = self.session_context(ctx, key, false)?;
            let ctx = &scoped;
            let params = json!({ "threadId": key.conversation_id });
            let mut reply = self
                .rpc(ctx, "thread/delete", params.clone(), Duration::from_secs(30))
                .await?;
            if reply["success"] != true && is_method_not_found(&reply) {
                reply = self
                    .rpc(ctx, "thread/archive", params, Duration::from_secs(30))
                    .await?;
            }
            extract_rpc_result(&reply)?;
            Ok(reply)
        })
    }

    fn rename_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        title: String,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let scoped = self.session_context(ctx, key, false)?;
            let ctx = &scoped;
            let reply = self
                .rpc(
                    ctx,
                    "thread/name/set",
                    json!({ "threadId": key.conversation_id, "name": title }),
                    Duration::from_secs(30),
                )
                .await?;
            extract_rpc_result(&reply)?;
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "title": title }),
                },
            );
            Ok(reply)
        })
    }

    fn archive_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        archived: bool,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let scoped = self.session_context(ctx, key, false)?;
            let ctx = &scoped;
            let method = if archived {
                "thread/archive"
            } else {
                "thread/unarchive"
            };
            let reply = self
                .rpc(
                    ctx,
                    method,
                    json!({ "threadId": key.conversation_id }),
                    Duration::from_secs(30),
                )
                .await?;
            extract_rpc_result(&reply)?;
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "archived": archived }),
                },
            );
            Ok(reply)
        })
    }

    fn fork_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        mut params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let scoped = self.session_context(ctx, key, false)?;
            let ctx = &scoped;
            if !params.is_object() {
                params = json!({});
            }
            params["threadId"] = json!(key.conversation_id);
            let reply = self
                .rpc(ctx, "thread/fork", params, Duration::from_secs(60))
                .await?;
            let result = extract_rpc_result(&reply)?;
            let new_id = result["thread"]["id"]
                .as_str()
                .or_else(|| result["threadId"].as_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("Codex thread/fork returned no thread id"))?;
            let new_key = SessionKey::validated(&ctx.profile, ProviderId::Codex, new_id)
                .map_err(DriverError::internal)?;
            let mut snap = SessionSnapshot::empty(new_key);
            snap.config_options = extract_config_options(result);
            snap.native_ext = json!({ "thread": result["thread"] });
            let expected = if matches!(&self.source, CodexSource::Hosted(_)) { self.stamp_owner(&self.resolve_codex(ctx)?, &mut snap).map_err(|error| DriverError { outcome: None, ..error })? } else { None };
            self.store.replace_snapshot_at_revision(snap,expected).ok_or_else(|| DriverError::internal("Codex native fork received but publication conflicted; refresh sessions"))
        })
    }

    fn compact_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        _params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let scoped = self.session_context(ctx, key, false)?;
            let ctx = &scoped;
            let reply = self.rpc(ctx, "thread/compact/start",
                json!({"threadId": key.conversation_id}), Duration::from_secs(60)).await?;
            // An empty native response only acknowledges the request. The
            // existing contextCompaction and token-usage events own UI state.
            extract_rpc_result(&reply)?;
            Ok(reply)
        })
    }

    fn revert_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let scoped = self.session_context(ctx, key, false)?;
            let ctx = &scoped;
            if self.store.snapshot(key).is_some_and(|s| matches!(s.run_state.phase,
                RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling)) {
                return Err(DriverError::conflict("请先停止 Codex 当前回复。"));
            }
            let before = if let Some(id) = params.get("beforeTurnId") {
                id.as_str().filter(|id| !id.is_empty()).ok_or_else(|| DriverError::bad_request("Invalid Codex turn ID"))?.to_owned()
            } else {
                // Compatibility with older public callers that supplied an exact count:
                // resolve the boundary from native descending history, never local message order.
                let count = params["numTurns"].as_u64().filter(|n| (1..=100).contains(n))
                    .ok_or_else(|| DriverError::bad_request("Codex revert requires beforeTurnId or 1–100 numTurns"))? as usize;
                let (turns, _) = self.native_history_page(ctx, key, count, None).await?;
                if turns.len() != count || turns.iter().any(|turn| !matches!(turn["status"].as_str(), Some("completed" | "failed" | "interrupted" | "cancelled" | "canceled"))) {
                    return Err(DriverError::conflict("Cannot confirm Codex revert boundary"));
                }
                let ids: Option<Vec<&str>> = turns.iter().map(|turn| turn["id"].as_str().filter(|id| !id.is_empty())).collect();
                let ids = ids.ok_or_else(|| DriverError::conflict("Cannot confirm Codex revert boundary"))?;
                if ids.iter().collect::<std::collections::HashSet<_>>().len() != count {
                    return Err(DriverError::conflict("Cannot confirm Codex revert boundary"));
                }
                ids[count-1].to_owned()
            };
            // The actual protocol uses beforeTurnId. Sending a legacy unknown
            // method can return an uncorrelated error without an RPC ID, so
            // never probe a destructive operation or retry an unknown outcome.
            let reply = self.rpc(ctx, "thread/revert", json!({
                "threadId": key.conversation_id, "beforeTurnId": before
            }), Duration::from_secs(30)).await?;
            extract_rpc_result(&reply)?;
            Ok(reply)
        })
    }

    fn handles_shared_mcp_batch(&self)->bool{true}
    fn shared_mcp_batch<'a>(&'a self,ctx:&'a DriverContext,intents:Vec<crate::session_runtime::shared_mcp_native::NativeMcpIntent>)->BoxFuture<'a,Result<crate::session_runtime::shared_mcp_native::NativeMcpRows,DriverError>>{
        Box::pin(mcp_config::shared_batch_for_driver(self,ctx,intents))
    }
    fn handles_shared_mcp_native(&self)->bool{true}
    fn shared_mcp_native<'a>(&'a self,ctx:&'a DriverContext,intent:crate::session_runtime::shared_mcp_native::NativeMcpIntent)->BoxFuture<'a,Result<Value,DriverError>>{Box::pin(mcp_config::shared_for_driver(self,ctx,intent))}

    fn native_action<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        action: &'a str,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            match action {
                crate::session_runtime::drivers::side_question::ACTION =>
                    return self.ask_native_side_question(ctx,key,&params).await,
                mcp_config::READ | mcp_config::UPDATE => {
                    if key.profile != ctx.profile || key.conversation_id != mcp_config::SCOPE {
                        return Err(DriverError::bad_request("Use Codex MCP configuration scope"));
                    }
                    let scope = self.ready_provider_context(ctx, false).await?;
                    let native = self.resolve_codex(&scope)?;
                    return mcp_config::on_binding(native, action, params).await;
                }
                "runtime/prepare"=>{
                    if key.profile!=ctx.profile || key.conversation_id!="provider-defaults" {return Err(DriverError::bad_request("Use Codex provider scope for native readiness"));}
                    let CodexSource::Hosted(host)=&self.source else{return Err(DriverError::unavailable("Managed Codex host is unavailable"))};
                    let target=params["conversationId"].as_str().filter(|id|!id.is_empty()).map(|id|SessionKey::validated(&ctx.profile,ProviderId::Codex,id).map_err(DriverError::bad_request)).transpose()?;
                    let scoped=if let Some(target)=target.as_ref(){self.ready_session_context(ctx,target).await?}else{self.ready_provider_context(ctx,true).await?};
                    let native=self.resolve_codex(&scoped)?;
                    let runtime=host.runtime_for_generation(native.generation()).ok_or_else(||DriverError::conflict("Codex runtime changed"))?;
                    return Ok(json!({"runtimeId":runtime,"generation":native.generation()}));
                },
                "chat/defaults/read"|"chat/defaults/update"|"chat/defaults/importAndroidLegacy"=>{
                    if key.profile!=ctx.profile || key.conversation_id!="provider-defaults" {return Err(DriverError::bad_request("Use provider scope for Codex chat defaults"));}
                    return self.chat_defaults_action(ctx,action,&params);
                },
                inventory::CHILDREN | inventory::TERMINALS | inventory::TERMINATE | inventory::CLEAN =>
                    return self.native_inventory(ctx, key, action, &params).await,
                history::READ_ACTION => return self.read_history(ctx, key, &params).await,
                history::EXPORT_ACTION => return self.export_history(&self.session_context(ctx, key, false)?, key).await,
                history::EDIT_ACTION => return self.edit_history_message(&self.session_context(ctx, key, false)?, key, &params).await,
                _ => {}
            }
            if matches!(action, "team_deliver" | "team_release") {
                return self.team_action(&self.session_context(ctx, key, false)?, key, action, &params).await;
            }
            if action == "send_queued_now" {
                let id = params["id"].as_str().filter(|s| !s.is_empty()).ok_or_else(|| DriverError::bad_request("Missing queued submission id"))?;
                return self.send_queued_now(ctx, key, id).await;
            }
            let (action,params)=if action=="delete_queued" {
                let id=params["id"].as_str().filter(|s|!s.is_empty()).ok_or_else(||DriverError::bad_request("Missing queued submission id"))?;
                let snapshot=self.store.snapshot(key).ok_or_else(||DriverError::unavailable("Native queue is not loaded"))?;
                let row=snapshot.canonical_meta.queued_items.iter().find(|r|r.id==id).ok_or_else(||DriverError::conflict("Queue changed; refresh before editing"))?;
                if !row.can_delete{return Err(DriverError::conflict("Queue operation not currently available"));}
                ("queue_delete",json!({"queuedSubmissionId":id}))
            }else{(action,params)};
            let (method, rpc_params, timeout) = resolve_codex_native_action(action, &key.conversation_id, params)?;
            let thread = rpc_params["threadId"].as_str();
            if thread.is_some_and(|id| id != key.conversation_id) {
                return Err(DriverError::conflict("Codex action belongs to another session"));
            }
            let known = self.store.inspect_snapshot(key, |s| s.native_ext["codexOwner"]["runtimeId"].is_string()).unwrap_or(false);
            let scoped = if thread.is_some() || known {
                self.session_context(ctx, key, false)?
            } else {
                if matches!(&self.source, CodexSource::Hosted(_)) && ctx.runtime_selection().is_none() && ctx.codex_generation.is_none() {
                    return Err(DriverError::bad_request("Codex provider action requires the selected runtime"));
                }
                ctx.clone()
            };
            if matches!(method, "thread/goal/get" | "thread/goal/set" | "thread/goal/clear") {
                return dispatch_native_goal(method, rpc_params, &key.conversation_id,
                    |native_method, native_params| self.rpc(&scoped, native_method, native_params, timeout)).await;
            }
            let reply = self.rpc(&scoped, method, rpc_params, timeout).await?;
            extract_rpc_result(&reply)?;
            if matches!(method,"thread/queue/start"|"thread/queue/delete"|"thread/queue/add"){
                if let Ok(native)=self.resolve_codex(&scoped){self.refresh_queue(&native,key);}
            }
            Ok(reply)
        })
    }
}


#[cfg(test)]
mod control_owner_fence_tests {
    use super::*;
    #[test]
    fn user_consent_never_redirects_or_survives_generation_change() {
        assert!(check_control_owner(None,Some(9)).is_ok());
        assert!(check_control_owner(None,None).is_ok());
        assert!(check_control_owner(Some(8),Some(8)).is_ok());
        assert!(check_control_owner(Some(8),Some(9)).is_err());
        assert!(check_control_owner(Some(8),None).is_err());
    }
}


#[cfg(test)]
mod permission_catalog_cwd_tests {
    use super::permission_catalog_cwd;

    #[test]
    fn draft_and_live_use_the_same_working_directory() {
        let root = std::env::current_dir().unwrap();
        let a = root.join("workspace").join("a");
        let b = root.join("workspace").join("b");
        let (a, b) = (a.to_str().unwrap(), b.to_str().unwrap());
        for work in [a, b] {
            assert_eq!(permission_catalog_cwd(Some(work), None, false).unwrap(), Some(work));
            assert_eq!(permission_catalog_cwd(None, Some(work), true).unwrap(), Some(work));
        }
        assert!(permission_catalog_cwd(Some(b), Some(a), true).is_err());
        assert!(permission_catalog_cwd(Some("../a"), None, false).is_err());
        let traversal = root.join("workspace").join("..").join("a");
        assert!(permission_catalog_cwd(traversal.to_str(), None, false).is_err());
    }
}

#[cfg(test)]
mod offline_control_receipt_tests {
    use super::*;
    #[tokio::test]
    async fn sleeping_native_owner_keeps_last_observation_and_prepares_controls() {
        let file=tempfile::NamedTempFile::new().unwrap();
        let (_shutdown, rx)=tokio::sync::watch::channel(false);
        let (_,host)=crate::codex_host::routes::<()>(file.path().to_owned(),rx,None).unwrap();
        let store=SessionStore::new();
        let key=SessionKey::validated("default",ProviderId::Codex,"sleeping-control").unwrap();
        let driver=CodexDriver::new(CodexSource::Hosted(host),store.clone());
        merge_config_options(&store,&key,extract_config_options(&json!({
            "model":"model-a","effort":"low","collaborationMode":{"mode":"default"},
            "activePermissionProfile":{"id":":read-only"},"sandboxPolicy":{"type":"readOnly"}
        })));
        store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({
            "codexOwner":{"runtimeId":"runtime-a","generation":41}
        })});
        let ctx=DriverContext{profile:"default".into(),runtime_id:Some("runtime-a".into()),..Default::default()};
        let plan=driver.set_config(&ctx,&key,json!({"configId":"collaborationMode","value":"plan"})).await.unwrap();
        let access=driver.set_config(&ctx,&key,json!({"configId":"permissionProfile","value":":workspace"})).await.unwrap();
        assert_eq!(plan["deferred"],true);
        assert_eq!(access["deferred"],true);
        let snap=store.snapshot(&key).unwrap();
        assert_eq!(snap.config_options.iter().find(|o|o.id=="collaborationMode").unwrap().value,"default");
        assert_eq!(snap.config_options.iter().find(|o|o.id=="permissionProfile").unwrap().value,":read-only");
        assert_eq!(snap.native_ext["pendingConfig"]["collaborationMode"]["mode"],"plan");
        assert_eq!(snap.native_ext["pendingConfig"]["permissions"],":workspace");
        let foreign=DriverContext{runtime_id:Some("runtime-b".into()),..ctx.clone()};
        assert!(driver.set_config(&foreign,&key,json!({"configId":"collaborationMode","value":"default"})).await.is_err());
        let stale=DriverContext{codex_generation:Some(40),..ctx};
        assert!(driver.set_config(&stale,&key,json!({"configId":"collaborationMode","value":"default"})).await.is_err());
        assert_eq!(store.snapshot(&key).unwrap().native_ext["pendingConfig"],snap.native_ext["pendingConfig"]);
        let sandbox=DriverContext{profile:"default".into(),runtime_id:Some("runtime-a".into()),..Default::default()};
        driver.set_config(&sandbox,&key,json!({"configId":"sandboxMode","value":"workspace-write"})).await.unwrap();
        let pending=store.snapshot(&key).unwrap().native_ext["pendingConfig"].clone();
        assert!(pending.get("permissions").is_none());
        assert_eq!(pending["sandboxPolicy"]["type"],"workspaceWrite");
    }

    #[test]
    fn offline_model_and_effort_stay_pending_until_native_observed() {
        let store=SessionStore::new();
        let key=SessionKey::validated("default",ProviderId::Codex,"offline-config").unwrap();
        let driver=CodexDriver::new(CodexSource::Mock(Arc::new(|_,_|panic!("offline staging must not send RPC")),None),store.clone());
        merge_config_options(&store,&key,extract_config_options(&json!({"model":"old","effort":"medium"})));
        let pending=driver.stage_offline_config(&key,&json!({"threadId":"offline-config","model":"new","effort":"high"}),None).unwrap();
        let snap=store.snapshot(&key).unwrap();
        assert_eq!(snap.config_options.iter().find(|o|o.id=="model").unwrap().value,"old");
        assert_eq!(snap.config_options.iter().find(|o|o.id=="effort").unwrap().value,"medium");
        assert_eq!(snap.native_ext["pendingConfig"],pending);
        assert_eq!(snap.native_ext["pendingConfig"]["model"],"new");
        assert_eq!(snap.native_ext["pendingConfig"]["effort"],"high");
    }
}
