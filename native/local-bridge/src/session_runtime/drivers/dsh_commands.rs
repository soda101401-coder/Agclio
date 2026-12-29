use super::*;
use crate::protocols::dsh_dtos;

fn goal_projection(reply: &Value) -> Result<Value, DriverError> {
    let goal = reply.get("goal").unwrap_or(reply);
    if goal.is_null() || goal.as_object().is_some_and(|map|map.is_empty()) { return Ok(Value::Null); }
    let mut goal = goal.as_object().cloned().ok_or_else(||DriverError::internal("Malformed DSH goal reply"))?;
    if !goal.get("id").and_then(Value::as_str).is_some_and(|id|!id.is_empty()) ||
        !goal.get("revision").is_some_and(|rev|rev.as_i64().is_some()) {
        return Err(DriverError::internal("Incomplete DSH goal receipt"));
    }
    if !goal.contains_key("activation") {
        if let Some(activation)=reply.get("activation") { goal.insert("activation".to_owned(),activation.clone()); }
    }
    Ok(Value::Object(goal))
}

impl ProviderDriver for DshDriver {
    fn pin_voice_owner<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey,params:&'a Value)->BoxFuture<'a,Result<DriverContext,DriverError>>{Box::pin(async move{
        let mut pinned=ctx.clone();
        let original=session_owner(&self.store,key).ok_or_else(||DriverError::conflict("DSH voice owner unavailable"))?;
        let retained=if !ctx.voice_pinned {
            match &original{
              EndpointOwner::Hosted{runtime_id,generation} if ctx.instance_id.as_deref().is_none_or(|id|id==runtime_id)=>self.resolve_session_endpoint(ctx,key,Some(params),true).await?.owner,
              _=>original,
            }
        }else{original};
        match &retained{
          EndpointOwner::Hosted{runtime_id,generation}=>{
            if pinned.instance_id.as_deref().is_some_and(|id|id!=generation&&id!=runtime_id)||pinned.runtime_id.as_deref().is_some_and(|id|id!=runtime_id){return Err(DriverError::conflict("DSH voice generation changed"));}
            pinned.runtime_id=Some(runtime_id.clone());pinned.instance_id=Some(generation.clone());
            pinned=self.pin_dispatch_owner(&pinned,key).await?;
          }
          EndpointOwner::Direct{generation,..}=>{
            if pinned.instance_id.as_deref().is_some_and(|id|id!=generation){return Err(DriverError::conflict("DSH voice endpoint changed"));}
            pinned.instance_id=Some(generation.clone());pinned.host_requests=None;self.resolve_session_endpoint(&pinned,key,None,false).await?;
          }
        }pinned.team_dispatch=false;pinned.voice_pinned=true;Ok(pinned)
    })}

    fn id(&self) -> ProviderId {
        ProviderId::Dsh
    }

    fn pin_dispatch_owner<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey)->BoxFuture<'a,Result<DriverContext,DriverError>>{Box::pin(async move{
        if ctx.profile!=key.profile || key.provider!=ProviderId::Dsh{return Err(DriverError::conflict("DSH Team scope changed"));}
        let Some(EndpointOwner::Hosted{runtime_id,generation})=session_owner(&self.store,key) else{return Err(DriverError::conflict("DSH Team requires its existing hosted session"));};
        if ctx.instance_id.as_deref()!=Some(generation.as_str()) || ctx.runtime_id.as_deref().is_some_and(|id|id!=runtime_id){return Err(DriverError::conflict("DSH Team generation changed"));}
        let mut pinned=ctx.clone();pinned.runtime_id=Some(runtime_id);pinned.host_requests=None;pinned.team_dispatch=true;
        self.resolve_session_endpoint(&pinned,key,None,false).await?;Ok(pinned)
    })}
    fn capabilities(&self) -> crate::session_runtime::types::ProviderCapabilities {
        crate::session_runtime::types::ProviderCapabilities {
            provider: ProviderId::Dsh,
            protocol: "dsh-rpc".to_owned(),
            permission_model: "dsh_host_events".to_owned(),
            supports_delete: true,
            supports_rename: true,
            supports_archive: true,
            supports_fork: true,
            supports_compact: false,
            supports_revert: false,
            supports_steer: false,
            supports_queue: true,
            supports_slash_commands: false,
            supports_mcp: false,
            native_actions_complete: true,
            settings: crate::session_runtime::types::ProviderSettingsCapabilities {
                supports_schedules: true,
                supports_web_console: true,
                supports_instructions: true,
                ..Default::default()
            },
            native_actions: vec![
                "estimate_token_pricing".to_owned(),
                "list_models".to_owned(),
                "initialize_default_model".to_owned(),
                "update_queue".to_owned(),
                "resume_queue".to_owned(),
                "action_card".to_owned(),
                "describe_credentials".to_owned(),
                "set_api_key".to_owned(),
                "clear_api_key".to_owned(),
                "account_snapshot".to_owned(),
                "account_state".to_owned(),
                "account_profile".to_owned(),
                "account_balance".to_owned(),
                "account_notifications".to_owned(),
                "account_start_sign_in".to_owned(),
                "account_cancel_sign_in".to_owned(),
                "account_sign_out".to_owned(),
                "login_launch_token".to_owned(),
                "connect_remote".to_owned(),
                "disconnect_remote".to_owned(),
                "fork_edit_message".to_owned(),
                "regenerate_message".to_owned(),
                "goal_get".to_owned(),
                "goal_edit".to_owned(),
                "goal_pause".to_owned(),
                "goal_resume".to_owned(),
                "goal_clear".to_owned(),
                "job_kill".to_owned(),
                "agent_team_set_enabled".to_owned(),
                "session_ref_candidates".to_owned(),
                "session_mark_unread".to_owned(),
                "settings_owner".to_owned(), "plugin_bundles".to_owned(), "plugin_entries".to_owned(), "plugin_registries".to_owned(),"plugin_market_indexes".to_owned(),"plugin_market_search".to_owned(),"plugin_cancel_install".to_owned(),"connector_start".to_owned(),"connector_cancel".to_owned(),
                "mcp_configured".to_owned(),"mcp_upsert".to_owned(),"mcp_rename".to_owned(),"mcp_remove".to_owned(),"mcp_enabled".to_owned(),"mcp_probe".to_owned(),"mcp_restart".to_owned(),
                "plugins_list".to_owned(),
                "plugin_set_enabled".to_owned(),
                "plugin_install".to_owned(),
                "plugin_remove".to_owned(),
                "plugin_update".to_owned(),
                "schedules_list".to_owned(),
                "schedule_create".to_owned(),
                "schedule_set_active".to_owned(),
                "schedule_delete".to_owned(),
                "schedule_run".to_owned(),
                "schedule_history".to_owned(),
                "schedules_delete_inactive".to_owned(),
                "list_commands".to_owned(),
                "execute_command".to_owned(),
                "list_skills".to_owned(),
                "list_permission_presets".to_owned(),
                "list_agent_presets".to_owned(),
                "list_providers".to_owned(),
                "list_configurable_providers".to_owned(),
                "discover_provider_models".to_owned(),
                "team_scope_probe".to_owned(),"team_scope_attach".to_owned(),"team_close".to_owned(),
                "settings_describe".to_owned(),
                "settings_mutate".to_owned(),
            ],
        }
    }

    fn auth_action<'a>(&'a self,ctx:&'a DriverContext,action:&'a str,params:Value)->BoxFuture<'a,Result<Value,DriverError>>{Box::pin(async move{
      let native=match action{"account_snapshot"=>"account_snapshot","status"|"account_state"=>"account_state","account_profile"=>"account_profile","account_balance"=>"account_balance","account_notifications"=>"account_notifications","initialize_default_model"=>"initialize_default_model","sign_in"|"account_start_sign_in"=>"account_start_sign_in","cancel_sign_in"|"account_cancel_sign_in"=>"account_cancel_sign_in","sign_out"|"account_sign_out"=>"account_sign_out","set_api_key"=>"set_api_key","clear_api_key"=>"clear_api_key","describe_credentials"=>"describe_credentials",_=>return Err(DriverError::not_implemented("Unsupported DSH authentication operation"))};
      let key=SessionKey::validated(&ctx.profile,ProviderId::Dsh,"settings").map_err(DriverError::bad_request)?;
      self.native_action(ctx,&key,native,params).await
    })}
    fn native_auth_stream(self:Arc<Self>,mut ctx:DriverContext,action:String,ws:axum::extract::ws::WebSocketUpgrade)->BoxFuture<'static,axum::response::Response>{
        Box::pin(async move{
            use axum::{extract::ws::Message, response::IntoResponse};
            let (path,frame_type)=match action.as_str(){"account-watch"=>("account/watch","account"),"connector-watch"=>("connectorAccounts/watch","connector"),"mcp-watch"=>("mcpManager/watch","mcp"),_=>return crate::session_runtime::err_response(DriverError::not_implemented("Unsupported DSH authentication stream"))};
            ctx.host_requests=None;
            let ep=match self.resolve_endpoint(&ctx,None).await{Ok(ep)=>ep,Err(e)=>return crate::session_runtime::err_response(e)};
            let initial=if path=="account/watch"{match self.call_rpc(&ep,"account/getState",json!({})).await{Ok(v)=>Some(v),Err(e)=>return crate::session_runtime::err_response(e)}}else{None};
            let mux=match self.ensure_mux(&ep).await{Ok(m)=>m,Err(e)=>return crate::session_runtime::err_response(e)};
            let id=next_id("native-watch");let frame=match encode_mux_open(&id,path,json!({})){Ok(v)=>v,Err(_)=>return crate::session_runtime::err_response(DriverError::internal("Bad DSH watch request"))};
            let (tx,mut rx)=mpsc::channel(32);
            mux.native_watchers.lock().unwrap_or_else(|e|e.into_inner()).insert(id.clone(),tx);
            struct WatchDrop{mux:Arc<MuxHandle>,id:String}
            impl Drop for WatchDrop{fn drop(&mut self){self.mux.native_watchers.lock().unwrap_or_else(|e|e.into_inner()).remove(&self.id);let _=self.mux.tx.send(encode_mux_cancel(&self.id));}}
            let guard=WatchDrop{mux:mux.clone(),id};
            if mux.tx.send(frame).is_err(){return crate::session_runtime::err_response(DriverError::unavailable("DSH account stream closed"))}
            ws.on_upgrade(move|mut socket|async move{
                let _guard=guard;
                let generation=match &ep.owner{EndpointOwner::Hosted{generation,..}|EndpointOwner::Direct{generation,..}=>generation.clone()};
                if self.check_endpoint_live(&ep).await.is_err(){return}
                if let Some(initial)=initial{if socket.send(Message::Text(json!({"type":frame_type,"generation":generation,"view":initial}).to_string().into())).await.is_err(){return}}
                let mut heartbeat=tokio::time::interval(Duration::from_secs(2));
                loop{tokio::select!{
                    _=heartbeat.tick()=>{if self.check_endpoint_live(&ep).await.is_err(){break}},
                    message=socket.recv()=>{match message{None|Some(Err(_))|Some(Ok(Message::Close(_)))=>break,_=>{}}},
                    event=rx.recv()=>{
                        if self.check_endpoint_live(&ep).await.is_err(){break}
                        match event{
                            Some(DshMuxFrame::Item{value,..})=>{let view=match frame_type{"connector"=>json!(dsh_dtos::normalize_connector_accounts(&value)),"mcp"=>json!(dsh_dtos::normalize_mcp_server_views(&value)),_=>value};if socket.send(Message::Text(json!({"type":frame_type,"generation":generation,"view":view}).to_string().into())).await.is_err(){break}},
                            Some(DshMuxFrame::Error{code,message,..})=>{let _=socket.send(Message::Text(json!({"type":"error","generation":generation,"code":code,"message":message}).to_string().into())).await;break},
                            Some(DshMuxFrame::End{..})|None=>break,
                        }
                    }
                }}
            }).into_response()
        })
    }
    fn probe_auth<'a>(&'a self,ctx:&'a DriverContext)->BoxFuture<'a,Result<crate::session_runtime::auth_catalog::ProviderAuthStatus,DriverError>> {Box::pin(async move {
        use crate::session_runtime::auth_catalog::{AuthPhase,ProviderAuthStatus};
        let ep=self.resolve_endpoint(ctx,None).await?; let state=self.call_rpc(&ep,"account/getState",json!({})).await?; let mut out=ProviderAuthStatus::unknown(&ctx.profile,ProviderId::Dsh); out.runtime_id=ctx.runtime_id.clone();
        let active=matches!(state["attempt"]["phase"].as_str(),Some("initializing"|"waiting-browser"|"exchanging"|"committing")); out.phase=if active {AuthPhase::SigningIn}else{match state["status"].as_str(){Some("credential-stored")=>AuthPhase::SignedIn,Some("signed-out")=>AuthPhase::SignedOut,_=>AuthPhase::Unknown}};
        if out.phase==AuthPhase::SignedIn { let meta=json!({"client":{"version":"1.0.0","locale":"zh-CN","timezoneOffsetSeconds":28800}}); if let Ok(profile)=self.call_rpc(&ep,"account/getProfile",meta.clone()).await{if profile["status"].as_str().is_none_or(|s|s=="ready") {let p=profile.get("value").unwrap_or(&profile);out.account_label=p["name"].as_str().or_else(||p["contact"].as_str()).map(str::to_owned);}} if let Ok(balance)=self.call_rpc(&ep,"account/getBalance",meta).await{if balance["status"].as_str().is_none_or(|s|s=="ready"){let wallets=|v:&Value|->Vec<Value>{v.as_array().into_iter().flatten().filter_map(|w|Some(json!({"currency":w["currency"].as_str()?,"balance":w["balance"].as_str()?}))).collect()};out.balance=Some(json!({"recharge":wallets(&balance["value"]),"bonus":wallets(&balance["bonusWallets"])}));}} }
        out.native_ext=json!({"accountState":state["status"],"attemptPhase":state["attempt"]["phase"]}); Ok(out)
    })}
    fn control_catalog<'a>(&'a self,ctx:&'a DriverContext,key:Option<&'a SessionKey>, _cwd: Option<&'a str>)->BoxFuture<'a,Result<crate::session_runtime::types::ProviderControlCatalog,DriverError>> {Box::pin(async move {
use crate::session_runtime::types::{ProviderControlCatalog,ConfigOption};
let settings_key=SessionKey{profile:ctx.profile.clone(),provider:ProviderId::Dsh,conversation_id:"settings".into()}; let target=key.unwrap_or(&settings_key); let captured_owner=key.and_then(|k|session_owner(&self.store,k)); let (models,perms,agents)=tokio::join!(self.native_action(ctx,target,"list_models",json!({})),self.native_action(ctx,target,"list_permission_presets",json!({})),self.native_action(ctx,target,"list_agent_presets",json!({}))); let models=models?; let mut diagnostics=Vec::new();
let snap=key.and_then(|k|self.store.snapshot(k)); let ext=snap.as_ref().map(|s|&s.native_ext).unwrap_or(&Value::Null); let default=models.get("default").or_else(||models.get("defaultModel")).unwrap_or(&Value::Null); let current=if key.is_some(){ext["modelSelection"].get("next").filter(|v|!v.is_null()).unwrap_or(&Value::Null)}else{default}; let current_id=current["provider"].as_str().zip(current["model"].as_str()).map(|(p,m)|format!("{p}:{m}"));
let option=|id:&str,category:&str,label:&str,value:Value,choices:Vec<Value>|ConfigOption{id:id.into(),category:category.into(),label:label.into(),description:None,control_type:Some("select".into()),value,choices}; let mut model_choices=Vec::new(); let mut effort_choices=Vec::new(); let mut model_bound_controls=std::collections::BTreeMap::new(); let mut model_control_meta=std::collections::BTreeMap::new(); let complete_native_catalog=models["groups"].is_array()&&models["failures"].is_array(); let failed_providers:Vec<String>=models["failures"].as_array().into_iter().flatten().filter_map(|f|f["id"].as_str().map(str::to_owned)).collect(); let mut observed_effort=current.get("reasoningEffort").or_else(||current.get("reasoning_effort")).cloned().unwrap_or(Value::Null);
for p in models.get("groups").or_else(||models.get("providers")).and_then(Value::as_array).into_iter().flatten(){ let Some(pid)=p["id"].as_str().or_else(||p["provider"].as_str())else{continue}; if p["available"]==false{continue} for m in p["models"].as_array().into_iter().flatten(){ let Some(id)=m["id"].as_str()else{continue};let target=format!("{pid}:{id}");let levels=m["reasoning"].get("efforts").or_else(||m["reasoning"].get("levels")).or_else(||m.get("reasoningEfforts")).or_else(||m.get("reasoning_efforts")).or_else(||m.get("thinkingLevels")).or_else(||m.get("effortLevels")).and_then(Value::as_array); let mut efforts:Vec<_>=levels.into_iter().flatten().filter_map(|v|v.as_str().or_else(||v["id"].as_str()).or_else(||v["value"].as_str()).or_else(||v["level"].as_str()).map(|id|json!({"id":id,"value":id,"label":v["name"].as_str().or_else(||v["label"].as_str()).unwrap_or(id)}))).collect(); let default_effort=m["reasoning"]["defaultEffort"].as_str().or_else(||m["reasoning"]["default_effort"].as_str()).filter(|s|efforts.iter().any(|e|e["id"].as_str()==Some(*s))).map(str::to_owned); if !efforts.is_empty()&&default_effort.is_none(){efforts.insert(0,json!({"id":"default","value":null,"label":"Provider default","nativeSelected":current_id.as_deref()==Some(target.as_str())&&observed_effort.is_null()}));} model_control_meta.insert(target.clone(),crate::session_runtime::types::ModelControlMeta{efforts_known:Some(levels.is_some()||complete_native_catalog),thinking_known:None,default_effort:default_effort.clone()}); let mut bound=Vec::new(); if !efforts.is_empty(){bound.push(option("reasoningEffort","thought_level","Reasoning",default_effort.clone().map(|e|json!(e)).unwrap_or(Value::Null),efforts.clone()));} model_bound_controls.insert(target.clone(),bound); if current_id.as_deref()==Some(target.as_str()){if observed_effort.is_null(){if let Some(default)=default_effort.as_ref(){observed_effort=json!(default);}}effort_choices=efforts.clone();} let inputs=m.get("inputModalities").or_else(||m.get("input_modalities")).or_else(||m.get("input")).or_else(||m["capabilities"].get("inputModalities")).or_else(||m["modalities"].get("input")).and_then(Value::as_array); let images=m["supportsImages"].as_bool().or_else(||m["supports_images"].as_bool()).or_else(||m["imageInput"].as_bool()).or_else(||m["image_input"].as_bool()).or_else(||m["capabilities"]["image"].as_bool()).or_else(||m["capabilities"]["vision"].as_bool()).or_else(||m["capabilities"]["supportsImages"].as_bool()).or_else(||inputs.filter(|v|!v.is_empty()).map(|v|v.iter().any(|x|x.as_str().is_some_and(|s|s.trim().eq_ignore_ascii_case("image"))))); model_choices.push(json!({"id":target,"value":target,"label":m["name"].as_str().or_else(||m["displayName"].as_str()).or_else(||m["label"].as_str()).unwrap_or(id),"provider":pid,"providerLabel":p["name"].as_str().or_else(||p["displayName"].as_str()).unwrap_or(pid),"reasoningEfforts":efforts,"defaultReasoningEffort":default_effort,"contextWindow":m["contextWindow"].as_i64().or_else(||m["context_window"].as_i64()),"modelId":id,"maxOutputTokens":m["maxOutputTokens"].as_i64().or_else(||m["max_output_tokens"].as_i64()).or_else(||m["maxTokens"].as_i64()),"supportsImages":images})); }}
fn presets(v:&Value)->Vec<Value> {
  fn local(v:&Value)->Option<&str>{v.as_str().filter(|s|!s.is_empty()).or_else(||v["zh"].as_str()).or_else(||v["zh-CN"].as_str()).or_else(||v["en"].as_str()).or_else(||v.as_object().and_then(|m|m.values().find_map(Value::as_str)))}
  let default=v["defaultId"].as_str().or_else(||v["selectedId"].as_str());
  let item=|p:&Value,key:Option<&str>|{let id=p.as_str().or_else(||p["id"].as_str()).or_else(||p["value"].as_str()).or_else(||p["key"].as_str()).or_else(||p["name"].as_str()).or(key)?; if id.trim().is_empty(){return None} let label=local(&p["label"]).or_else(||local(&p["title"])).or_else(||local(&p["name"])).unwrap_or(id); Some(json!({"id":id,"value":id,"label":label,"localizedLabel":p.get("label").or_else(||p.get("title")).or_else(||p.get("name")),"description":p["description"],"isDefault":p["isDefault"]==true||Some(id)==default}))};
  if let Some(arr)=v.as_array().or_else(||["presets","items","catalog","options","values","entries"].iter().find_map(|k|v[*k].as_array())){return arr.iter().filter_map(|p|item(p,None)).collect()}
  v.get("presets").or_else(||v.get("catalog")).unwrap_or(v).as_object().into_iter().flatten().filter(|(_,p)|p.is_object()).filter_map(|(k,p)|item(p,Some(k.as_str()))).collect()
}
let mut options=vec![option("model","model","Model",json!(current_id),model_choices)];match perms {Ok(perms)=>options.push(option("permissionPreset","permission","Permission",ext["permissions"]["currentValue"].clone(),presets(&perms))),Err(e)=>diagnostics.push(json!({"control":"permissionPreset","message":e.message}))}; if ext["agentPresetSelectable"]!=false {match agents{Ok(agents)=>options.push(option("agentPreset","agent_preset","Agent preset",ext["agentPreset"].as_str().or_else(||ext["agentPreset"]["id"].as_str()).or_else(||ext["agentPreset"]["currentValue"].as_str()).map(|id|json!(id)).unwrap_or(Value::Null),presets(&agents))),Err(e)=>diagnostics.push(json!({"control":"agentPreset","message":e.message}))};} if let Some(active)=ext["plan"]["active"].as_bool(){options.push(option("mode","mode","Mode",json!(if active{"plan"}else{"normal"}),vec![json!({"id":"normal","value":"normal","label":"Execute"}),json!({"id":"plan","value":"plan","label":"Plan"})]));} if !effort_choices.is_empty(){options.push(option("reasoningEffort","thought_level","Reasoning",observed_effort,effort_choices));} if let Some(key)=key.filter(|k|captured_owner.is_some()&&captured_owner==session_owner(&self.store,k)){
    if let Some(permission)=options.iter().find(|v|v.id=="permissionPreset"){
        let catalog=json!(permission.choices);
        if self.store.snapshot(key).is_some_and(|s|s.native_ext["dshApprovalPresets"]!=catalog){self.store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"dshApprovalPresets":catalog})});}
        let choices=dsh_permission_options(&self.store,key);
        if let Some(snap)=self.store.snapshot(key){for mut pending in snap.pending_approvals.into_iter().filter(|p|p.kind=="dsh_permission"){
            if pending.options!=choices{pending.options=choices.clone();self.store.apply_delta(key,SessionDelta::ApprovalAdded{approval:pending});}
        }}
    }
} Ok(ProviderControlCatalog{provider:ProviderId::Dsh,config_options:options,native_ext:json!({"diagnostics":diagnostics,"failedModelProviders":if complete_native_catalog{json!(failed_providers)}else{Value::Null}}),model_bound_controls,model_control_meta}) })}

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let ep = self.resolve_endpoint(ctx, None).await?;
            let res = self.call_rpc(&ep, "session/list", json!({ "_request": {} })).await?;
            let items = res["items"].as_array().cloned().unwrap_or_default();
            let mut out = Vec::with_capacity(items.len());
            for item in items {
                let Some(id) = item["sessionId"].as_str().or_else(|| item["id"].as_str()).filter(|s| !s.is_empty()) else { continue };
                let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Dsh, id) else { continue };
                if session_owner(&self.store, &key).is_some_and(|owner| !owner.same_origin(&ep.owner)) { continue; }
                let title = item["title"]
                    .as_str()
                    .or_else(|| item["projections"]["values"]["title"].as_str())
                    .filter(|s| !s.is_empty())
                    .unwrap_or(id)
                    .to_owned();
                let phase = if item["running"].as_bool() == Some(true) {
                    RunPhase::Running
                } else {
                    self.store.snapshot(&key).map_or(RunPhase::Idle, |s| s.run_state.phase)
                };
                out.push(SessionSummary {
                    key,
                    title,
                    cwd: item["cwd"].as_str().map(str::to_owned),
                    updated_at_ms: item["updatedAt"].as_i64().or_else(|| item["lastActivityAt"].as_i64()).unwrap_or_else(now_ms),
                    phase,
                    native_ext: item,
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
            let ep = self.resolve_endpoint(ctx, Some(&params)).await?;
            let draft = &params["dshDraft"];
            let model = params["model"].as_str().filter(|value| !value.is_empty()).or_else(|| draft["reasoningModel"].as_str());
            let effort = draft["reasoningEffort"].as_str().filter(|_| model.is_some() && draft["reasoningModel"].as_str() == model);
            // A missing draft effort is not an explicit provider-default reset.
            let fallback = match (model, effort) {
                (Some(model), Some(effort)) => json!({ "model": model, "reasoningEffort": effort }),
                (Some(model), None) => json!({ "model": model }),
                (None, _) => json!({}),
            };
            let selection = model_selection_request(params.get("modelSelection").unwrap_or(&fallback), || None)?;
            let mut req_body = serde_json::Map::new();
            for field in ["cwd", "workspaceId", "agentPreset", "sessionId"] {
                if let Some(val) = params[field].as_str().filter(|s| !s.is_empty()) {
                    req_body.insert(field.to_owned(), Value::String(val.to_owned()));
                }
            }
            if let Some(preset) = draft["agentPreset"].as_str().filter(|val| !val.is_empty()) {
                req_body.insert("agentPreset".to_owned(), json!(preset));
            }
            if req_body.contains_key("workspaceId") && req_body.contains_key("cwd") {
                return Err(DriverError::bad_request("DSH requires either a native workspaceId or cwd, not both"));
            }
            let res = self.call_rpc(&ep, "session/create", json!({ "request": Value::Object(req_body) })).await?;
            let id = res["sessionId"]
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("DSH session/create returned no sessionId"))?;
            let key = SessionKey::validated(&ctx.profile, ProviderId::Dsh, id).map_err(DriverError::bad_request)?;
            let setup=async {
            self.record_session_owner(&key, &ep, None).await?;
            if let Some(preset) = res["agentPreset"].as_str() {
                self.store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({ "agentPreset": preset }) });
            }
            if let Some(expected) = draft["agentPreset"].as_str().filter(|s| !s.is_empty()) {
                if res["agentPreset"].as_str() != Some(expected) {
                    self.set_config(ctx, &key, json!({"agentPreset":expected})).await?;
                }
            }
            self.ensure_session_follow(&ep, &key).await?;
            if let Some(preset) = draft["permissionPreset"].as_str().filter(|val| !val.is_empty()) {
                let applied = self.call_rpc(&ep, "permissionPresets/set", json!({
                    "request": {"sessionId": key.conversation_id, "preset": preset}
                })).await?;
                if applied["currentValue"].as_str() != Some(preset) {
                    return Err(DriverError::conflict("DSH did not apply the draft permission preset"));
                }
            }
            if let Some(mut selection) = selection {
                selection["sessionId"] = json!(key.conversation_id);
                let expected_provider=selection["provider"].clone();let expected_model=selection["model"].clone();
                let selected = self.call_rpc(&ep, "session/selectModel", json!({ "request": selection })).await?;
                validate_selected_model(&selected)?;
                if selected["selected"]["provider"]!=expected_provider || selected["selected"]["model"]!=expected_model ||
                    effort.is_some_and(|effort| selected["selected"]["reasoningEffort"].as_str()!=Some(effort)) {
                    return Err(DriverError::conflict("DSH did not confirm the draft model or reasoning effort"));
                }
            }
            if let Some(mode) = draft.get("mode") {
                self.set_config(ctx, &key, json!({"mode":mode})).await?;
            }
            Ok::<(),DriverError>(()) }.await;
            if let Err(error)=setup{let _=self.call_rpc(&ep,"workspace/archiveSession",json!({"request":{"sessionId":key.conversation_id,"stopActivity":true}})).await;return Err(error);}
            Ok(self.store.snapshot_or_empty(&key))
        })
    }

    fn resume_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let ep = self.resolve_session_endpoint(ctx, key, Some(&params), true).await?;
            self.ensure_session_follow(&ep, key).await?;
            Ok(self.store.snapshot_or_empty(key))
        })
    }

    fn send_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        attachments: Vec<SessionAttachment>,
        params: Value,
        _timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let owned_runtime = self.store.inspect_snapshot(key, |snapshot| {
                snapshot.native_ext["dshOwner"]["runtimeId"].as_str().map(str::to_owned)
            }).flatten();
            let wake = owned_runtime.as_deref().is_some_and(|owner|
                ctx.runtime_selection().is_none_or(|requested| requested == owner));
            let ep = self.resolve_session_endpoint(ctx, key, Some(&params), wake).await?;
            let mux = self.ensure_session_follow(&ep, key).await?;
            let mut content = Vec::new();
            if let Some(text) = input.as_str().or_else(|| input["text"].as_str()) {
                if !text.is_empty() {
                    content.push(json!({ "type": "text", "text": text }));
                }
            }
            for att in attachments {
                let mime = att.mime_type.as_deref().unwrap_or("application/octet-stream");
                if (att.is_image || mime.starts_with("image/")) && att.base64.as_deref().is_some_and(|s| !s.is_empty()) {
                    let mut block = json!({ "type": "image", "mediaType": mime, "data": att.base64 });
                    if !att.name.is_empty() {
                        block["name"] = Value::String(att.name);
                    }
                    content.push(block);
                } else {
                    let raw_bytes = if let Some(b64) = att.base64.as_deref().filter(|s| !s.is_empty()) {
                        BASE64.decode(b64).map_err(|e| DriverError::bad_request(format!("Invalid attachment base64: {e}")))?
                    } else if !att.path.is_empty() {
                        tokio::fs::read(&att.path).await.map_err(|e| DriverError::bad_request(format!("Cannot read attachment: {e}")))?
                    } else {
                        continue;
                    };
                    let name = if att.name.is_empty() { None } else { Some(att.name.as_str()) };
                    let receipt_id = self.upload_file(&ep, &key.conversation_id, &raw_bytes, name).await?;
                    content.push(json!({ "type": "file", "receiptId": receipt_id }));
                }
            }
            let request_id = params["requestId"].as_str().map(str::to_owned).unwrap_or_else(|| next_id("req"));
            let mode = params["mode"].as_str().unwrap_or("queue");
            let child = subagents::is_native_child(&self.store, key);
            let (method, args) = interaction::prompt(&key.conversation_id, child, &request_id, mode, content,
                params["clientTimeZone"].as_str().filter(|s| !s.is_empty()));
            // Mount only this hosted native session. Failure does not gate ordinary prompts.
            self.prepare_phone(&ep, key, &mux).await;
            // The prompt receipt means inbox admission. Native follow owns turn state.
            let res = self.call_rpc(&ep, method, args).await?;
            if !interaction::prompt_admitted(child, &res) {
                return Err(DriverError::internal("DSH did not confirm prompt inbox admission"));
            }
            Ok(json!({ "requestId": request_id, "result": res }))
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let ep = self.resolve_session_endpoint(ctx, key, None, false).await?;
            self.cancel_phone(&ep, key).await;
            let (method, args) = interaction::cancel(&key.conversation_id, subagents::is_native_child(&self.store, key));
            let res = self.call_rpc(&ep, method, args).await?;
            if res["accepted"].as_bool() != Some(true) {
                return Err(DriverError::internal("DSH did not confirm cancellation admission"));
            }
            // Acknowledgement admits cancellation; only native observed state decides when the run is idle.
            Ok(res)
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
            let ep = self.resolve_session_endpoint(ctx, key, None, false).await?;
            let result = result.as_ref().unwrap_or(&Value::Null);
            let continued=self.store.snapshot(key).and_then(|snap|snap.native_ext["userQuestions"]["active"].as_array().and_then(|rows|rows.iter().find(|row|row["state"]=="continued"&&row["callId"]==request_id).cloned()));
            if result["continued"].as_bool() == Some(true)||continued.is_some()&&self.store.snapshot(key).is_some_and(|snap|!snap.pending_approvals.iter().any(|row|row.request_id==request_id)) {
                let native=continued.ok_or_else(||DriverError::conflict("DSH continued question no longer exists"))?;
                if result["continued"]==true&&result["callId"]!=request_id{return Err(DriverError::bad_request("DSH continued question requires its native callId"));}
                if error.is_some(){return Err(DriverError::bad_request("DSH continued question has no native dismiss operation"));}
                let presentation=dsh_question_presentation(&native,request_id,false).ok_or_else(||DriverError::conflict("DSH continued questions changed"))?;
                let answers=dsh_structured_answers(&presentation,result)?;
                let reply = self.call_rpc(&ep, "userQuestions/answer", json!({
                    "agentId": key.conversation_id, "callId": request_id, "answer": { "answers": answers }
                })).await?;
                if reply.as_bool() != Some(true) {
                    return Err(DriverError::conflict("DSH continued question is no longer accepting answers"));
                }
                return Ok(reply);
            }
            let pending = self.store.snapshot(key).and_then(|snapshot| {
                snapshot.pending_approvals.into_iter().find(|item| item.request_id == request_id)
            }).ok_or_else(|| DriverError::conflict("DSH request is no longer pending for this session"))?;
            let outcome = approval_outcome(&pending, result, error.as_ref())?;
            let auto_preset = if error.is_none()&&pending.payload["event"]=="approval/request"{result["decision"].as_str().or_else(||result["choiceId"].as_str()).and_then(|v|v.strip_prefix("allow_and_set:")).map(str::to_owned)}else{None};
            let mux = self.ensure_mux(&ep).await?;
            let client_id = mux.client_id.borrow().clone().ok_or_else(|| {
                DriverError::unavailable("DSH mux $events clientId not ready")
            })?;
            if pending.payload["ownerClientId"].as_str() != Some(client_id.as_str()) {
                return Err(DriverError::conflict("DSH request belongs to a previous native connection"));
            }
            let event_id = pending.payload["nativeEventId"].as_str().filter(|id| !id.is_empty())
                .ok_or_else(|| DriverError::conflict("DSH request has no native event identity"))?;
            let reply = self.call_rpc(&ep, HOST_EVENTS_RESULT_ENDPOINT, json!({
                "clientId": client_id, "eventId": event_id, "outcome": outcome
            })).await?;
            {let _commit = self.owner_commit.lock().unwrap_or_else(|e| e.into_inner());
            if session_owner(&self.store, key).as_ref() == Some(&ep.owner) {
                self.store.apply_delta(key, SessionDelta::ApprovalResolved { request_id: request_id.to_owned() });
            }}
            if let Some(preset)=auto_preset{
                if session_owner(&self.store,key).as_ref()!=Some(&ep.owner){return Err(DriverError::conflict("DSH approval succeeded but preset owner changed"));}
                self.check_endpoint_live(&ep).await?;
                let observed=self.call_rpc(&ep,"permissionPresets/set",json!({"request":{"sessionId":key.conversation_id,"preset":preset}})).await?;
                if observed["currentValue"].as_str()!=Some(preset.as_str()){return Err(DriverError::conflict("DSH approval succeeded but permission preset was not confirmed"));}
            }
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
            let patch=if let Some(id)=patch["configId"].as_str(){if !matches!(id,"model"|"reasoningEffort"|"permissionPreset"|"agentPreset"|"mode"){return Err(DriverError::bad_request("Unknown DSH config option"))} let mut p=patch.as_object().cloned().ok_or_else(||DriverError::bad_request("Invalid config patch"))?;p.remove("configId");let v=p.remove("value").ok_or_else(||DriverError::bad_request("Missing config option value"))?;p.insert(id.to_owned(),v);Value::Object(p)}else{patch};
            let ep = self.resolve_session_endpoint(ctx, key, Some(&patch), false).await?;
            self.ensure_session_follow(&ep, key).await?;
            let current = self.store.inspect_snapshot(key, |snapshot| snapshot.native_ext["modelSelection"]["next"].clone());
            if let Some(expected) = patch["expectedModel"].as_str() {
                let selected = current.as_ref().and_then(|value| {
                    Some(format!("{}:{}", value["provider"].as_str()?, value["model"].as_str()?))
                });
                if selected.as_deref() != Some(expected) {
                    return Err(DriverError::conflict("DSH model changed; reopen its controls"));
                }
            }
            let selection = model_selection_request(&patch, || current)?;
            let mut results = serde_json::Map::new();
            if let Some(preset) = patch["permissionPreset"].as_str().map(str::trim).filter(|s| !s.is_empty()) {
                let applied = self.call_rpc(&ep, "permissionPresets/set", json!({
                    "request": { "sessionId": key.conversation_id, "preset": preset }
                })).await?;
                if applied["currentValue"].as_str()!=Some(preset){return Err(DriverError::conflict("DSH did not confirm the requested permission preset"));}
                results.insert("permissionPreset".into(), applied);
            }
            if let Some(mut selection) = selection {
                selection["sessionId"] = json!(key.conversation_id);
                let selected = self.call_rpc(&ep, "session/selectModel", json!({ "request": selection })).await?;
                validate_selected_model(&selected)?;
                if selected["selected"]["provider"]!=selection["provider"]||selected["selected"]["model"]!=selection["model"]||selection.get("reasoningEffort").is_some_and(|effort|selected["selected"]["reasoningEffort"]!=*effort){return Err(DriverError::conflict("DSH did not confirm the requested model or reasoning effort"));}
                results.insert("selectedModel".into(), selected);
            }
            if let Some(preset_id) = patch["agentPreset"].as_str().filter(|s| !s.is_empty()) {
                let res = self.call_rpc(&ep, "agentPresets/select", json!({
                    "agentId": key.conversation_id, "agentPreset": preset_id
                })).await?;
                if res.as_str()!=Some(preset_id){return Err(DriverError::conflict("DSH did not confirm the requested Agent preset"));}
                results.insert("agentPreset".into(), res);
            }
            if let Some(value) = patch.get("planMode").or_else(|| patch.get("mode")) {
                let active = value.as_bool().or_else(|| match value.as_str() {
                    Some("on" | "plan") => Some(true),
                    Some("off" | "normal") => Some(false),
                    _ => None,
                }).ok_or_else(|| DriverError::bad_request("DSH plan mode requires on or off"))?;
                let line = if active { "/plan" } else { "/plan off" };
                let res = self.call_rpc(&ep, "commands/execute", json!({
                    "agentId": key.conversation_id, "line": line, "submittedAttachments": []
                })).await?;
                if res["result"]["kind"].as_str() != Some("success") {
                    let message = res["result"]["text"].as_str().unwrap_or("DSH mode change was not confirmed");
                    return Err(DriverError::internal(message));
                }
                results.insert("mode".into(), res);
            }
            if results.is_empty() {
                return Err(DriverError::bad_request("DSH set_config requires permissionPreset, provider+model, agentPreset, or mode"));
            }
            Ok(Value::Object(results))
        })
    }

    fn fork_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let ep = self.resolve_session_endpoint(ctx, key, Some(&params), false).await?;
            let mut req = json!({ "sessionId": key.conversation_id });
            if let Some(at_seq) = params["atSeq"].as_i64() {
                req["atSeq"] = json!(at_seq);
            }
            let res = self.call_rpc(&ep, "session/fork", json!({ "request": req })).await?;
            let new_id = res["sessionId"].as_str().filter(|id| !id.is_empty() && *id != key.conversation_id)
                .ok_or_else(|| DriverError::internal("DSH session/fork did not return a new session"))?;
            let new_key = SessionKey::validated(&ctx.profile, ProviderId::Dsh, new_id).map_err(DriverError::bad_request)?;
            self.record_session_owner(&new_key, &ep, None).await?;
            Ok(self.store.snapshot_or_empty(&new_key))
        })
    }

    fn delete_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let ep = self.resolve_session_endpoint(ctx, key, None, false).await?;
            self.call_rpc(&ep, "workspace/archiveSession", json!({
                "request": { "sessionId": key.conversation_id, "stopActivity": true }
            })).await
        })
    }

    fn rename_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        title: String,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let ep = self.resolve_session_endpoint(ctx, key, None, false).await?;
            self.call_rpc(&ep, "session/rename", json!({
                "request": { "sessionId": key.conversation_id, "title": title }
            })).await
        })
    }

    fn archive_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        archived: bool,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let ep = self.resolve_session_endpoint(ctx, key, None, false).await?;
            if archived {
                self.call_rpc(&ep, "workspace/archiveSession", json!({
                    "request": { "sessionId": key.conversation_id, "stopActivity": true }
                })).await
            } else {
                self.call_rpc(&ep, "workspace/unarchiveSession", json!({
                    "request": { "sessionId": key.conversation_id }
                })).await
            }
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
            if action == "estimate_token_pricing" {
                return estimate_deepseek_token_pricing(&params);
            }
            if action == "connect_remote" {
                return self.connect_remote(ctx, &params).await;
            }
            if action == "disconnect_remote" {
                return self.disconnect_remote(ctx).await;
            }
            // Native catalog/account actions can use an unbound settings key. Actions that
            // name a conversation always require its owner; a bound chat keeps using
            // that same owner for its account/catalog calls as well.
            let scoped_team=matches!(action,"team_scope_probe"|"team_scope_attach"|"team_close");
            let mut pinned=ctx.clone();if scoped_team||params.get("generation").is_some(){pinned.host_requests=None;}let ctx=&pinned;
            let session_action = matches!(action, "team_scope_attach"|"team_close"|"action_card" | "update_queue" | "resume_queue" | "goal_get" | "goal_edit" |
                "goal_pause" | "goal_resume" | "goal_clear" | "job_kill" | "agent_team_set_enabled" | "session_ref_candidates" | "list_commands" | "execute_command" | "list_skills" |
                "fork_edit_message" | "regenerate_message");
            let ep = if action == "session_mark_unread" {
                // Catalog rows may never have been opened. Establish native proof of the
                // row at the explicitly selected endpoint, without adopting a new session owner.
                let ep = if ctx.runtime_id.is_none() && ctx.instance_id.is_none() && session_owner(&self.store,key).is_some() {
                    self.resolve_session_endpoint(ctx,key,Some(&params),false).await?
                } else { self.resolve_endpoint(ctx, Some(&params)).await? };
                if session_owner(&self.store,key).is_some_and(|owner| !owner.same_origin(&ep.owner)) {
                    return Err(DriverError::conflict("DSH session belongs to another endpoint"));
                }
                ep
            } else if session_action || session_owner(&self.store, key).is_some() {
                let ep = self.resolve_session_endpoint(ctx, key, Some(&params), false).await?;
                if session_action { self.ensure_session_follow(&ep, key).await?; }
                ep
            } else {
                self.resolve_endpoint(ctx, Some(&params)).await?
            };
            if let Some(expected)=params.get("generation") {
                let actual=match &ep.owner{EndpointOwner::Hosted{generation,..}|EndpointOwner::Direct{generation,..}=>generation};
                if expected.as_str()!=Some(actual.as_str()){return Err(DriverError::conflict("DSH native owner changed"));}
            }
            let client_meta = json!({ "version": "1.0.0", "locale": params["locale"].as_str().unwrap_or("zh-CN"), "timezoneOffsetSeconds": 28800 });
            match action {
                "fork_edit_message" | "regenerate_message" => {
                    let id = params["messageId"].as_str().filter(|id| !id.is_empty())
                        .ok_or_else(|| DriverError::bad_request("A native DSH message is required"))?;
                    self.recover_message(ctx, key, id, action == "regenerate_message").await
                }
                "login_launch_token" => {
                    let tok = params["token"].as_str().or(ep.launch_token.as_deref())
                        .ok_or_else(|| DriverError::bad_request("login_launch_token requires token"))?;
                    let cookie = self.exchange_launch_token(&ep, tok).await?;
                    Ok(json!({ "authenticated": true, "cookieName": cookie.split('=').next().unwrap_or("") }))
                }
                "account_snapshot" => {
                    let view=self.call_rpc(&ep,"account/getState",json!({})).await?;
                    self.check_endpoint_live(&ep).await?;
                    let generation=match &ep.owner{EndpointOwner::Hosted{generation,..}|EndpointOwner::Direct{generation,..}=>generation};
                    Ok(json!({"generation":generation,"view":view}))
                }
                "account_state" => self.call_rpc(&ep, "account/getState", json!({})).await,
                "account_start_sign_in" => {
                    let origin = loopback_callback_origin(params["callbackOrigin"].as_str().or(Some(ep.base_url.as_str())))
                        .ok_or_else(|| DriverError::bad_request("account_start_sign_in requires loopback callbackOrigin"))?;
                    let source = params["loginSource"].as_str().unwrap_or("web");
                    self.call_rpc(&ep, "account/startSignIn", json!({ "client": client_meta, "callbackOrigin": origin, "loginSource": source })).await
                }
                "account_cancel_sign_in" => self.call_rpc(&ep, "account/cancelSignIn", json!({ "attemptId": params["attemptId"] })).await,
                "account_sign_out" => self.call_rpc(&ep, "account/signOut", json!({ "client": client_meta })).await,
                "account_profile" => self.call_rpc(&ep, "account/getProfile", json!({ "client": client_meta })).await,
                "account_balance" => self.call_rpc(&ep, "account/getBalance", json!({ "client": client_meta })).await,
                "account_notifications" => self.call_rpc(&ep, "account/getNotifications", json!({ "client": client_meta })).await.map(|v| json!(dsh_dtos::normalize_account_notifications(&v))),
                "initialize_default_model" => match self.call_rpc(&ep, "models/initializeDefaultModel", json!({})).await {
                    Ok(v) => Ok(v),
                    Err(e) if e.message.starts_with("[gateway/invocation-unavailable]") || e.message.starts_with("DSH models/initializeDefaultModel HTTP 404:") => self.call_rpc(&ep, "session/initializeDefaultModel", json!({})).await,
                    Err(e)=>Err(e),
                },
                "set_api_key" => {
                    let key_val = params["apiKey"].as_str().map(str::trim).filter(|s| !s.is_empty())
                        .ok_or_else(|| DriverError::bad_request("set_api_key requires non-empty apiKey"))?;
                    let ref_name = params["ref"].as_str().unwrap_or("DEEPSEEK_API_KEY");
                    self.call_rpc(&ep, "credentials/set", json!({ "ref": ref_name, "value": key_val })).await
                        .map(|_| Value::Null)
                        .map_err(|error| private_dsh_failure(error, "DSH could not save the credential"))
                }
                "clear_api_key" => self.call_rpc(&ep, "credentials/unset", json!({ "ref": params["ref"].as_str().unwrap_or("DEEPSEEK_API_KEY") })).await.map(|_| Value::Null),
                "describe_credentials" => self.call_rpc(&ep, "credentials/describe", json!({ "refs": params["refs"].as_array().cloned().unwrap_or_else(|| vec![json!("DEEPSEEK_API_KEY")]) })).await.map(|v| json!(dsh_dtos::normalize_credential_map(&v))),
                "list_models" => match self.call_rpc(&ep, "session/modelCatalog", json!({})).await {
                    Ok(v) => Ok(v),
                    Err(_) => self.call_rpc(&ep, "models/catalog", json!({})).await,
                },
                "action_card" => self.call_rpc(&ep, "actionCards/act", json!({
                    "agentId": key.conversation_id, "cardId": params["cardId"], "verb": params["verb"], "payload": params.get("payload").cloned().unwrap_or(Value::Null)
                })).await,
                "update_queue" => {
                    let reply = self.call_rpc(&ep, "session/updateQueue", json!({
                        "request": { "sessionId": key.conversation_id, "itemId": params["itemId"], "action": params["action"] }
                    })).await?;
                    if reply["accepted"].as_bool() != Some(true) {
                        return Err(DriverError::internal("DSH did not confirm the queue change"));
                    }
                    Ok(reply)
                }
                "resume_queue" => {
                    let (method, args) = interaction::resume_queue(&key.conversation_id);
                    let reply = self.call_rpc(&ep, method, args).await?;
                    if reply["accepted"].as_bool() != Some(true) {
                        return Err(DriverError::internal("DSH did not confirm queue resume"));
                    }
                    Ok(reply)
                }
                "goal_get" | "goal_edit" | "goal_pause" | "goal_resume" | "goal_clear" => {
                    let previous = self.store.inspect_snapshot(key, |snapshot| snapshot.native_ext["goal"].clone()).unwrap_or(Value::Null);
                    if action != "goal_get" {
                        let id = params["id"].as_str().filter(|value| !value.is_empty())
                            .ok_or_else(|| DriverError::bad_request("DSH goal id is required"))?;
                        let revision = params["revision"].as_i64()
                            .ok_or_else(|| DriverError::bad_request("DSH goal revision is required"))?;
                        let method = match action {
                            "goal_edit" => "goals/edit",
                            "goal_pause" => "goals/pause",
                            "goal_resume" => "goals/resume",
                            _ => "goals/clear",
                        };
                        let mut args = json!({"agentId":key.conversation_id,"ref":{"id":id,"revision":revision}});
                        if action == "goal_edit" { args["request"] = json!({"objective":params["objective"]}); }
                        self.call_rpc(&ep, method, args).await?;
                    }
                    // Refresh after an accepted mutation; never synthesize a goal or claim
                    // that an uncertain receipt cleared it. Only this owned session is updated.
                    self.check_endpoint_live(&ep).await?;
                    let reply = self.call_rpc(&ep, "goals/get", json!({"sessionId":key.conversation_id})).await?;
                    self.check_endpoint_live(&ep).await?;
                    let projected = goal_projection(&reply)?;
                    let expected_owner = serde_json::to_value(&ep.owner).map_err(|_|DriverError::internal("DSH owner serialization failed"))?;
                    self.store.apply_delta_if(key, SessionDelta::NativeExtPatched { patch:json!({"goal":projected}) },
                        |current| current.is_some_and(|snapshot| snapshot.native_ext["dshOwner"] == expected_owner &&
                            snapshot.native_ext["goal"] == previous));
                    Ok(projected)
                }
                "job_kill" => self.call_rpc(&ep, "job/kill", json!({ "request": { "sessionId": key.conversation_id, "jobId": params["jobId"] } })).await,
                "agent_team_set_enabled" => {
                    let enabled = params["enabled"].as_bool().ok_or_else(||DriverError::bad_request("DSH team state required"))?;
                    let previous = self.store.inspect_snapshot(key, |snapshot| snapshot.native_ext["agentTeam"].clone()).unwrap_or(Value::Null);
                    self.call_rpc(&ep,"agentTeams/setEnabled",json!({"sessionId":key.conversation_id,"enabled":enabled})).await?;
                    self.check_endpoint_live(&ep).await?;
                    let reply=self.call_rpc(&ep,"session/projections",json!({"request":{"sessionId":key.conversation_id}})).await?;
                    self.check_endpoint_live(&ep).await?;
                    let team=reply["values"]["agentTeam"].clone();
                    if team["enabled"].as_bool()!=Some(enabled) { return Err(DriverError::conflict("DSH did not confirm the team setting")); }
                    let owner=serde_json::to_value(&ep.owner).map_err(|_|DriverError::internal("DSH owner serialization failed"))?;
                    self.store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"agentTeam":team})},
                        |current|current.is_some_and(|snapshot|snapshot.native_ext["dshOwner"]==owner && snapshot.native_ext["agentTeam"]==previous));
                    Ok(team)
                }
                "session_ref_candidates" => self.call_rpc(&ep,"sessionReferenceResolver/candidates",json!({
                    "sessionId":key.conversation_id,"query":params["query"].as_str().unwrap_or("")
                })).await.map(|v| json!(dsh_dtos::normalize_session_ref_candidates(&v))),
                "session_mark_unread" => {
                    let catalog=self.call_rpc(&ep,"session/list",json!({"_request":{}})).await?;
                    let present=catalog["items"].as_array().is_some_and(|rows|rows.iter().any(|item|
                        item["sessionId"].as_str().or_else(||item["id"].as_str())==Some(key.conversation_id.as_str())));
                    if !present || session_owner(&self.store,key).is_some_and(|owner|!owner.same_origin(&ep.owner)) {
                        return Err(DriverError::conflict("DSH session is not in this catalog"));
                    }
                    self.check_endpoint_live(&ep).await?;
                    self.call_rpc(&ep,"sessionStatus/mark",json!({"sessionId":key.conversation_id,"action":{"type":"unread"}})).await
                }
                "settings_owner" => { self.check_endpoint_live(&ep).await?;let generation=match &ep.owner{EndpointOwner::Hosted{generation,..}|EndpointOwner::Direct{generation,..}=>generation};Ok(json!({"generation":generation})) },
                "plugin_bundles" => self.call_rpc(&ep,"pluginManager/listBundles",json!({})).await.map(|v| json!(dsh_dtos::normalize_plugin_bundles(&v))),
                "plugin_entries" => self.call_rpc(&ep,"pluginManager/listPlugins",json!({})).await.map(|v| json!(dsh_dtos::normalize_plugin_entries(&v))),
                "plugin_registries" => self.call_rpc(&ep,"pluginManager/registries",json!({})).await.map(|v| json!(dsh_dtos::normalize_plugin_registries(&v))),
                "plugin_market_indexes" => self.call_rpc(&ep,"pluginMarket/listIndexes",json!({})).await.map(|v| json!(dsh_dtos::normalize_market_indexes(&v))),
                "plugin_market_search" => self.call_rpc(&ep,"pluginMarket/search",json!({"url":params["url"],"query":params["query"]})).await.map(|v| json!(dsh_dtos::normalize_market_search_results(&v))),
                "plugin_cancel_install" => self.call_rpc(&ep,"pluginManager/cancelInstall",json!({"requestId":params["requestId"]})).await,
                "connector_start" => self.call_rpc(&ep,"connectorAccounts/start",json!({"key":params["key"],"operation":params["operation"]})).await,
                "connector_cancel" => self.call_rpc(&ep,"connectorAccounts/cancel",json!({"key":params["key"],"id":params["id"]})).await,
                "plugins_list" => {
                    let bundles = self.call_rpc(&ep, "pluginManager/listBundles", json!({})).await?;
                    let plugins = self.call_rpc(&ep, "pluginManager/listPlugins", json!({})).await?;
                    Ok(json!({ "bundles": bundles, "plugins": plugins }))
                }
                "plugin_set_enabled" => {
                    let endpoint = if params.get("id").is_some() { "pluginManager/setPluginEnabled" } else { "pluginManager/setBundleEnabled" };
                    let args=if params.get("id").is_some(){json!({"id":params["id"],"enabled":params["enabled"]})}else{json!({"name":params["name"],"enabled":params["enabled"]})};
                    self.call_rpc(&ep, endpoint, args).await.map(|v| json!(dsh_dtos::normalize_plugin_operation_result(&v)))
                }
                "plugin_install" => self.call_rpc(&ep, "pluginManager/installBundle", json!({"spec":params["spec"],"options":params["options"]})).await.map(|v| json!(dsh_dtos::normalize_plugin_operation_result(&v))),
                "plugin_remove" => self.call_rpc(&ep, "pluginManager/removeBundle", json!({ "name": params["name"] })).await.map(|v| json!(dsh_dtos::normalize_plugin_operation_result(&v))),
                "plugin_update" => self.call_rpc(&ep, "pluginManager/updateBundle", json!({ "name": params["name"], "version": params["version"] })).await.map(|v| json!(dsh_dtos::normalize_plugin_operation_result(&v))),
                "schedules_list" => self.call_rpc(&ep, "schedule/catalog", json!({})).await.map(|v| json!(dsh_dtos::normalize_schedule_catalog(&v))),
                "schedule_create" => self.call_rpc(&ep, "schedule/create", json!({ "request": params })).await.map(|v| dsh_dtos::normalize_schedule_entry(&v).map(|e| json!(e)).unwrap_or(v)),
                "schedule_set_active" | "schedule_delete" => {
                    let mut request = if action == "schedule_set_active" {
                        json!({ "id": params["id"], "action": "update", "patch": { "active": params["active"] } })
                    } else {
                        json!({ "id": params["id"], "action": "delete" })
                    };
                    // Omission and explicit null are distinct native revision guards.
                    if let Some(revision) = params.get("expectedUpdatedAt") {
                        request["expectedUpdatedAt"] = revision.clone();
                    }
                    self.call_rpc(&ep, "schedule/edit", json!({ "request": request })).await.map(|v| if action == "schedule_set_active" { dsh_dtos::normalize_schedule_entry(&v).map(|e| json!(e)).unwrap_or(v) } else { v })
                }
                "schedule_run" => {
                    let receipt = self.call_rpc(&ep, "schedule/run", json!({ "request": { "id": params["id"] } })).await?;
                    if receipt["id"] != params["id"] || receipt.get("code").is_some() {
                        return Err(DriverError::conflict("DSH did not confirm the scheduled run"));
                    }
                    Ok(receipt)
                }
                "schedules_delete_inactive" => self.call_rpc(&ep, "schedule/deleteInactive", json!({})).await.map(|v| dsh_dtos::normalize_schedule_cleanup_count(&v).map(|deleted| json!({"deleted": deleted})).unwrap_or(v)),
                "schedule_history" => self.call_rpc(&ep, "schedule/history", json!({ "request": { "id": params["id"], "limit": params["limit"].as_i64().unwrap_or(15) } })).await.map(|v| json!(dsh_dtos::normalize_schedule_history(&v))),
                "list_commands" => self.call_rpc(&ep, "commands/list", json!({ "agentId": key.conversation_id })).await.map(|v| json!(dsh_dtos::normalize_commands(&v))),
                "execute_command" => self.call_rpc(&ep, "commands/execute", json!({ "agentId": key.conversation_id, "line": params["line"], "submittedAttachments": [] })).await,
                "list_skills" => self.call_rpc(&ep, "skills/list", json!({ "request": { "sessionId": key.conversation_id } })).await,
                "list_permission_presets" => self.call_rpc(&ep, "permissionPresets/catalog", json!({})).await,
                "list_agent_presets" => self.call_rpc(&ep, "agentPresets/list", json!({})).await,
                "team_scope_probe"=>self.call_team_scope(&ep,json!({"action":"probe"})).await,
                "team_scope_attach"=>{
                    let Some((team,listener))=self.native_team.as_ref() else{return Err(DriverError::unavailable("Native Team enrollment unavailable"));};
                    let EndpointOwner::Hosted{runtime_id,generation}=&ep.owner else{return Err(DriverError::conflict("Hosted DSH Team owner required"));};
                    if params["generation"].as_str()!=Some(generation.as_str()){return Err(DriverError::conflict("DSH Team generation changed"));}
                    let actor=params["actor"].as_str().filter(|a|!a.is_empty()).ok_or_else(||DriverError::bad_request("Team actor required"))?;
                    let actor_token=params["actorToken"].as_str().filter(|a|!a.is_empty()).ok_or_else(||DriverError::bad_request("Team actor capability required"))?;
                    let host=self.host.clone().ok_or_else(||DriverError::unavailable("DSH host disappeared"))?;let store=self.store.clone();let owner=ep.owner.clone();let runtime=runtime_id.clone();let native_generation=generation.clone();let exact=key.clone();
                    let guard=Arc::new(move|candidate:&SessionKey,write:bool|{if candidate!=&exact||!host.is_generation_live(&runtime,&native_generation)||session_owner(&store,candidate).as_ref()!=Some(&owner){return false}if !write{return true}store.inspect_snapshot(candidate,|s|matches!(s.run_state.phase,RunPhase::Running|RunPhase::WaitingApproval)&&s.native_ext["plan"]["active"]!=true&&s.native_ext["plan"]["target"]!=true&&s.native_ext["permissions"]["currentValue"].as_str().is_some_and(|p|p!="read-only")&&s.native_ext["permissions"]["sandboxMode"]!="read-only").unwrap_or(false)});
                    if !team.bind_native_member(actor,actor_token,key.clone(),runtime_id,generation,guard){return Err(DriverError::conflict("Native Team actor enrollment changed"));}
                    let payload=json!({"action":"attach","sessionId":key.conversation_id,"actor":actor,"actorToken":actor_token,"url":format!("http://{listener}/api/mcp/team")});
                    match self.call_team_scope(&ep,payload).await{Ok(receipt)=>Ok(receipt),Err(err)=>{
                        if let Ok(receipt)=self.call_team_scope(&ep,json!({"action":"status","sessionId":key.conversation_id,"actor":actor})).await{return Ok(receipt)}
                        team.retire_native_member(key,runtime_id,generation);Err(err)
                    }}
                }
                "team_close"=>{
                    let Some(EndpointOwner::Hosted{runtime_id,generation})=session_owner(&self.store,key) else{return Err(DriverError::conflict("DSH Team requires hosted owner"));};
                    if params["generation"].as_str()!=Some(generation.as_str()) || !matches!(&ep.owner,EndpointOwner::Hosted{generation:g,..} if g==&generation){return Err(DriverError::conflict("DSH Team owner changed"));}
                    if let Some((team,_))=self.native_team.as_ref(){team.retire_native_member(key,&runtime_id,&generation);}
                    if let Some(actor)=params["actor"].as_str(){let _=self.call_team_scope(&ep,json!({"action":"detach","sessionId":key.conversation_id,"actor":actor})).await;}
                    self.call_rpc(&ep,"workspace/archiveSession",json!({"request":{"sessionId":key.conversation_id,"stopActivity":true}})).await?;
                    Ok(json!({"confirmed":true}))
                }
                "mcp_configured"|"mcp_upsert"|"mcp_rename"|"mcp_remove"|"mcp_enabled"=>{
                    let ns="mcp-manager";let catalog=self.call_rpc(&ep,"settings/describe",json!({})).await?;
                    let before=dsh_namespace(&catalog,ns).ok_or_else(||DriverError::unavailable("DSH MCP settings unavailable"))?;
                    if action=="mcp_configured"{return before["value"]["servers"].as_object().map(|v|Value::Object(v.clone())).ok_or_else(||DriverError::unavailable("DSH MCP catalog unavailable"));}
                    if catalog["writable"]==false||before["writable"]==false{return Err(DriverError::conflict("DSH MCP settings are read-only"));}
                    let revision=before["revision"].as_i64().ok_or_else(||DriverError::conflict("DSH settings revision unavailable"))?;
                    if params.get("expectedRevision").is_some_and(|value|value.as_i64()!=Some(revision)){return Err(DriverError::conflict("DSH MCP revision changed"));}
                    let ops=prepare_dsh_mcp_edit(before,action,&params)?;
                    if ops.is_empty(){return Ok(json!({"confirmed":true}));}
                    let receipt=self.call_rpc(&ep,"settings/mutate",json!({"ns":ns,"ops":ops,"expectedRevision":revision})).await.map_err(|e|private_dsh_failure(e,"DSH MCP settings update was not confirmed"))?;
                    let after=if confirmed_dsh_namespace(&receipt,ns){receipt}else{let catalog=self.call_rpc(&ep,"settings/describe",json!({})).await.map_err(|e|private_dsh_failure(e,"DSH MCP settings readback failed"))?;dsh_namespace(&catalog,ns).cloned().ok_or_else(||DriverError::internal("DSH MCP settings readback unavailable"))?};
                    if !confirmed_dsh_mcp_edit(&after,action,&params){return Err(DriverError::internal("DSH MCP settings readback unconfirmed"));}
                    Ok(json!({"confirmed":true,"revision":after["revision"]}))
                },
                "mcp_probe"=>self.call_rpc(&ep,"mcpManager/probe",json!({"name":params["name"]})).await.map(|v| json!(dsh_dtos::normalize_mcp_probe_result(&v))),
                "mcp_restart"=>self.call_rpc(&ep,"mcpManager/restart",json!({"name":params["name"]})).await,
                "settings_describe" => self.call_rpc(&ep, "settings/describe", json!({})).await.map(|v| json!(dsh_dtos::normalize_settings_namespaces(&v))),
                "settings_mutate" => {
                    let ns = params["ns"].as_str().filter(|ns| !ns.is_empty())
                        .ok_or_else(|| DriverError::bad_request("DSH settings namespace is required"))?.to_owned();
                    let receipt = self.call_rpc(&ep, "settings/mutate", params).await?;
                    if confirmed_dsh_namespace(&receipt, &ns) {
                        return Ok(receipt);
                    }
                    // Some native versions acknowledge a mutation without its descriptor.
                    // Read back once on the same owner; never replay the write.
                    let unconfirmed = || DriverError::internal("DSH settings were not confirmed by the selected runtime");
                    let catalog = self.call_rpc(&ep, "settings/describe", json!({})).await.map_err(|_| unconfirmed())?;
                    let rows = catalog["namespaces"].as_array().or_else(|| catalog["items"].as_array()).or_else(|| catalog.as_array());
                    let mut confirmed = rows.and_then(|rows| rows.iter().find(|row| confirmed_dsh_namespace(row, &ns)))
                        .cloned().ok_or_else(unconfirmed)?;
                    if catalog["writable"].as_bool() == Some(false) {
                        confirmed["writable"] = json!(false);
                    }
                    Ok(confirmed)
                }
                "list_providers" => self.call_rpc(&ep, "llm/listProviders", json!({})).await.map(|v| json!(dsh_dtos::normalize_provider_list(&v))),
                "list_configurable_providers" => self.call_rpc(&ep, "llm/listConfigurableProviders", json!({})).await.map(|v| json!(dsh_dtos::normalize_configurable_providers(&v))),
                "discover_provider_models" => {
                    let has_unsaved_key = params["request"]["apiKey"].as_str().is_some_and(|key| !key.is_empty());
                    self.call_rpc(&ep, "llm/discoverModels", params).await.map(|v| json!(dsh_dtos::normalize_discovered_models(&v))).map_err(|error| {
                        if has_unsaved_key { private_dsh_failure(error, "DSH could not discover models with the supplied credential") }
                        else { error }
                    })
                }
                _ => Err(DriverError::not_implemented(format!("Unsupported DSH action '{action}'"))),
            }
        })
    }
}

fn dsh_namespace<'a>(catalog:&'a Value,ns:&str)->Option<&'a Value>{catalog["namespaces"].as_array().or_else(||catalog["items"].as_array()).or_else(||catalog.as_array())?.iter().find(|row|confirmed_dsh_namespace(row,ns))}
fn prepare_dsh_mcp_edit(before:&Value,action:&str,params:&Value)->Result<Vec<Value>,DriverError>{
    let servers=before["value"]["servers"].as_object().ok_or_else(||DriverError::unavailable("DSH MCP catalog unavailable"))?;
    let name=params["name"].as_str().filter(|x|!x.is_empty()).ok_or_else(||DriverError::bad_request("DSH MCP name required"))?;
    let present=servers.get(name).is_some_and(Value::is_object);
    let inherited=|key:&str|->Result<bool,DriverError>{let base=before["base"].as_object().ok_or_else(||DriverError::conflict("DSH MCP inheritance unknown"))?;Ok(base.get("servers").and_then(Value::as_object).is_some_and(|rows|rows.contains_key(key)))};
    let config=||params["config"].as_object().map(|v|Value::Object(v.clone())).ok_or_else(||DriverError::bad_request("DSH MCP configuration required"));
    let set=|key:&str,value:Value|json!({"op":"set","path":["servers",key],"value":value});
    let unset=|key:&str|json!({"op":"unset","path":["servers",key]});
    Ok(match action{
        "mcp_upsert"=>{let replace=params["replaceExisting"].as_bool().ok_or_else(||DriverError::bad_request("DSH MCP replace intent required"))?;if (replace&&!present)||(!replace&&servers.contains_key(name)){return Err(DriverError::conflict("DSH MCP name changed"));}vec![set(name,config()?)]},
        "mcp_rename"=>{let old=params["previousName"].as_str().ok_or_else(||DriverError::bad_request("DSH MCP source required"))?;if !servers.get(old).is_some_and(Value::is_object)||servers.contains_key(name)||inherited(old)?{return Err(DriverError::conflict("DSH MCP rename conflict or inherited source"));}vec![set(name,config()?),unset(old)]},
        "mcp_remove"=>{if !servers.contains_key(name){vec![]}else{if inherited(name)?{return Err(DriverError::conflict("Cannot remove inherited DSH MCP; disable it instead"));}vec![unset(name)]}},
        "mcp_enabled"=>{if !present{return Err(DriverError::conflict("DSH MCP source missing"));}let enabled=params["enabled"].as_bool().ok_or_else(||DriverError::bad_request("DSH MCP enabled required"))?;vec![json!({"op":"set","path":["servers",name,"enabled"],"value":enabled})]},
        _=>return Err(DriverError::bad_request("Unsupported DSH MCP operation")),
    })
}
fn confirmed_dsh_mcp_edit(after:&Value,action:&str,params:&Value)->bool{
    let Some(servers)=after["value"]["servers"].as_object()else{return false};let Some(name)=params["name"].as_str()else{return false};
    let effective=servers.get(name).and_then(Value::as_object);let saved=after["user"]["servers"].get(name).and_then(Value::as_object).or(effective);
    match action{
        "mcp_upsert"|"mcp_rename"=>effective.is_some()&&saved.zip(params["config"].as_object()).is_some_and(|(saved,requested)|requested.iter().all(|(k,v)|saved.get(k)==Some(v)))&&(action!="mcp_rename"||params["previousName"].as_str().is_some_and(|old|!servers.contains_key(old))),
        "mcp_remove"=>!servers.contains_key(name),"mcp_enabled"=>effective.and_then(|row|row.get("enabled"))==params.get("enabled"),_=>false,
    }
}
#[cfg(test)]mod dsh_mcp_management_tests{use super::*;#[test]fn exact_revision_edit_preserves_inheritance_and_name_conflicts(){let before=json!({"ns":"mcp-manager","revision":4,"value":{"servers":{"base":{"enabled":true},"user":{"enabled":true}}},"base":{"servers":{"base":{"enabled":true}}}});assert!(prepare_dsh_mcp_edit(&before,"mcp_remove",&json!({"name":"base"})).is_err());assert!(prepare_dsh_mcp_edit(&before,"mcp_upsert",&json!({"name":"user","replaceExisting":false,"config":{}})).is_err());assert_eq!(prepare_dsh_mcp_edit(&before,"mcp_enabled",&json!({"name":"base","enabled":false})).unwrap(),vec![json!({"op":"set","path":["servers","base","enabled"],"value":false})]);assert!(!confirmed_dsh_mcp_edit(&before,"mcp_enabled",&json!({"name":"base","enabled":false})));}}
fn confirmed_dsh_namespace(receipt: &Value, ns: &str) -> bool {
    ["ns", "namespace", "id"].iter().find_map(|name| receipt[*name].as_str()) == Some(ns)
        && receipt["revision"].as_i64().is_some_and(|rev| i32::try_from(rev).is_ok())
        && receipt["value"].is_object()
}

fn private_dsh_failure(mut error: DriverError, message: &'static str) -> DriverError {
    // Native body/diagnostics may repeat a supplied write-only value.
    error.message = message.to_owned();
    error
}

// session/follow supplies the opening projection cut. A single session/control
// stream on the same mux supplies exact live updates, including other clients' choices.
const CONTROL_KEYS: &[&str] = &[
    "modelSelection", "permissions", "plan", "agentPreset", "agentPresetSelectable", "userQuestions",
];

pub(super) fn project_control_baseline(store: &SessionStore, key: &SessionKey, baseline: &Value) {
    let (Some(seq), Some(values)) = (baseline["asOfSeq"].as_u64(), baseline["values"].as_object()) else { return };
    let patch = CONTROL_KEYS.iter().map(|&name| {
        (name.to_owned(), values.get(name).cloned().unwrap_or(Value::Null))
    }).collect();
    project_controls(store, key, seq, patch);
}

pub(super) fn project_control_frame(
    store: &SessionStore,
    keys: Vec<SessionKey>,
    frame: &Value,
) {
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
            let patch = changes.iter().filter_map(|change| {
                let name = change["key"].as_str()?;
                if !CONTROL_KEYS.contains(&name) { return None; }
                Some((name.to_owned(), change.get("val")?.clone()))
            }).collect();
            project_controls(store, key, seq, patch);
        }
        _ => {}
    }
}

fn project_controls(store: &SessionStore, key: &SessionKey, seq: u64, mut patch: serde_json::Map<String, Value>) {
    if patch.is_empty() {
        return;
    }
    if let Some(previous) = store.snapshot(key).map(|snapshot| snapshot.native_ext) {
        if previous["dshControlSeq"].as_u64().is_some_and(|seen| seen >= seq) {
            return;
        }
        // Native publishes replacement values, while NativeExtPatched is a merge patch.
        for (name, next) in &mut patch {
            clear_absent_fields(&previous[name], next);
        }
    }
    if let Some(questions)=patch.get("userQuestions"){let requests=dsh_continued_requests(store,key,questions);patch.insert("interactionRequests".into(),requests);}
    patch.insert("dshControlSeq".into(), json!(seq));
    store.apply_delta(key, SessionDelta::NativeExtPatched { patch: Value::Object(patch) });
}

fn clear_absent_fields(previous: &Value, next: &mut Value) {
    if let (Some(previous), Some(next)) = (previous.as_object(), next.as_object_mut()) {
        for (field, prior) in previous {
            clear_absent_fields(prior, next.entry(field.clone()).or_insert(Value::Null));
        }
    }
}

pub(super) fn native_waterfall_key(client_id: &str, event_id: &str) -> String {
    // A reconnect can reuse event IDs. Bridge cards must not share a closing identity.
    format!("{}:{client_id}{event_id}", client_id.len())
}

fn model_selection_request(
    patch: &Value,
    current: impl FnOnce() -> Option<Value>,
) -> Result<Option<Value>, DriverError> {
    let provider = patch["provider"].as_str().filter(|s| !s.is_empty());
    let model = patch["model"].as_str().filter(|s| !s.is_empty());
    let effort = patch["reasoningEffort"].as_str().filter(|s| !s.is_empty());
    if provider.is_none() && model.is_none() && effort.is_none() && !patch.get("reasoningEffort").is_some_and(Value::is_null) {
        return Ok(None);
    }
    let mut selection = if let Some(model) = model {
        let (provider, model) = match provider {
            Some(provider) => (provider, model.strip_prefix(provider)
                .and_then(|tail| tail.strip_prefix(':')).unwrap_or(model)),
            None => model.split_once(':')
                .ok_or_else(|| DriverError::bad_request("DSH model selection requires provider and model"))?,
        };
        if provider.is_empty() || model.is_empty() {
            return Err(DriverError::bad_request("DSH model selection requires provider and model"));
        }
        json!({"provider": provider, "model": model})
    } else {
        if provider.is_some() {
            return Err(DriverError::bad_request("DSH model selection requires the exact model"));
        }
        let selected = current().unwrap_or(Value::Null);
        let (Some(provider), Some(model)) = (selected["provider"].as_str(), selected["model"].as_str()) else {
            return Err(DriverError::conflict("DSH has no observed native model for this effort change"));
        };
        json!({"provider": provider, "model": model})
    };
    if let Some(effort) = effort {
        selection["reasoningEffort"] = json!(effort);
    }
    Ok(Some(selection))
}

fn validate_selected_model(reply: &Value) -> Result<(), DriverError> {
    let selected = &reply["selected"];
    if selected["provider"].as_str().filter(|v| !v.is_empty()).is_some()
        && selected["model"].as_str().filter(|v| !v.is_empty()).is_some() {
        Ok(())
    } else {
        Err(DriverError::internal("DSH did not confirm a native model selection"))
    }
}

pub(super) fn dsh_question_presentation(native:&Value,request_id:&str,blocking:bool)->Option<Value>{
    let mut rows=Vec::new();let mut ids=std::collections::HashSet::new();
    let questions=native["questions"].as_array().filter(|q|!q.is_empty());
    let fallback=vec![native.clone()];let source=questions.unwrap_or(&fallback);
    for (idx,q) in source.iter().enumerate(){
        let default_id=if questions.is_some(){format!("q-{idx}")}else{native["callId"].as_str().filter(|s|!s.is_empty()).unwrap_or(request_id).into()};
        let id=q["id"].as_str().filter(|s|!s.is_empty()).unwrap_or(&default_id);
        let prompt=q["question"].as_str().or_else(||q["prompt"].as_str()).or_else(||q["message"].as_str())?;
        if !ids.insert(id.to_owned()){return None;}
        let mut choices=Vec::new();for o in q["options"].as_array().into_iter().flatten(){let label=o.as_str().or_else(||o["label"].as_str()).or_else(||o["value"].as_str())?;choices.push(json!({"id":label,"label":label,"description":o["description"]}));}
        let detail=[q["header"].as_str(),q["detail"].as_str()].into_iter().flatten().filter(|s|!s.is_empty()).collect::<Vec<_>>().join("\n\n");
        rows.push(json!({"id":id,"question":prompt,"description":detail,"options":choices,"multiSelect":q["multiSelect"]==true,"allowCustomAnswer":true,"intent":q["intent"]}));
    }
    Some(json!({"kind":"question","questions":rows,"isBlocking":blocking,"allowCustomNote":true}))
}
pub(super) fn dsh_permission_options(store:&SessionStore,key:&SessionKey)->Vec<crate::session_runtime::types::ApprovalOption>{
    use crate::session_runtime::types::ApprovalOption;
    let mut options=vec![ApprovalOption{id:"allowed-once".into(),label:"Allow once".into(),kind:Some("allow_once".into())},ApprovalOption{id:"rejected".into(),label:"Reject".into(),kind:Some("reject_once".into())}];
    if let Some(snap)=store.snapshot(key){let active=snap.native_ext["permissions"]["currentValue"].as_str();
        if active.is_some_and(|a|!a.eq_ignore_ascii_case("auto")&&!a.eq_ignore_ascii_case("danger-full-access")){
            let presets=snap.native_ext["dshApprovalPresets"].as_array();
            if let Some(preset)=presets.and_then(|p|p.iter().find(|r|r["id"].as_str().is_some_and(|id|id.eq_ignore_ascii_case("auto"))).or_else(||p.iter().find(|r|r["id"].as_str().is_some_and(|id|id.eq_ignore_ascii_case("danger-full-access"))))){
                let id=preset["id"].as_str().unwrap();options.push(ApprovalOption{id:format!("allow_and_set:{id}"),label:preset["label"].as_str().unwrap_or(id).into(),kind:Some("allow_always".into())});
            }
        }
    }options
}
fn dsh_structured_answers(presentation:&Value,result:&Value)->Result<Value,DriverError>{
    if result["answers"].is_array(){return Ok(result["answers"].clone())} // old native typed caller
    let rows=presentation["questions"].as_array().ok_or_else(||DriverError::conflict("DSH native questions are unavailable"))?;
    let responses=result["responses"].as_array().ok_or_else(||DriverError::bad_request("DSH request requires structured answers"))?;
    if rows.len()!=responses.len(){return Err(DriverError::bad_request("DSH question count changed"));}
    let mut out=Vec::new();for q in rows{
        let id=q["id"].as_str().ok_or_else(||DriverError::conflict("DSH native question ID is unavailable"))?;
        let matching:Vec<_>=responses.iter().filter(|r|r["questionId"]==id).collect();
        if matching.len()!=1{return Err(DriverError::bad_request("DSH question ID changed"));}let r=matching[0];
        let selected=r["selectedOptionIds"].as_array().filter(|a|a.iter().all(Value::is_string)).ok_or_else(||DriverError::bad_request("DSH selected options are invalid"))?;
        let choices=q["options"].as_array().ok_or_else(||DriverError::conflict("DSH native choices unavailable"))?;
        if (q["multiSelect"]!=true&&selected.len()>1)||selected.iter().any(|v|!choices.iter().any(|o|o["id"]==*v)){return Err(DriverError::bad_request("DSH selected option changed"));}
        let mut answer=json!({"id":id,"selected":selected});if let Some(custom)=r["customText"].as_str().filter(|s|!s.trim().is_empty()){answer["custom"]=json!(custom);}out.push(answer);
    }Ok(json!(out))
}
fn dsh_continued_requests(store:&SessionStore,key:&SessionKey,questions:&Value)->Value{
    let pending=store.snapshot(key).map(|s|s.pending_approvals).unwrap_or_default();
    let requests:Vec<_>=questions["active"].as_array().into_iter().flatten().filter_map(|row|{
        let id=row["callId"].as_str().filter(|s|!s.is_empty())?;
        if row["state"]!="continued"||pending.iter().any(|p|p.payload["payload"]["callId"]==id||p.payload["payload"]["wait"]["callId"]==id){return None}
        let presentation=dsh_question_presentation(row,id,false)?;
        Some(ApprovalItem{request_id:id.into(),kind:"dsh_continued_question".into(),title:presentation["questions"][0]["question"].as_str().unwrap_or("Question").into(),preview:None,options:vec![],payload:json!({"continued":true,"callId":id,"presentation":presentation})})
    }).collect();json!(requests)
}
#[cfg(test)]
mod unified_dsh_requests_tests {
 use super::*;
 #[test]fn dsh_question_keeps_exact_ids_and_custom_answers(){let view=dsh_question_presentation(&json!({"questions":[{"id":"native","question":"?","options":[{"label":"A"}]}]}),"r",true).unwrap();let answers=dsh_structured_answers(&view,&json!({"responses":[{"questionId":"native","selectedOptionIds":["A"],"customText":"note"}]})).unwrap();assert_eq!(answers,json!([{"id":"native","selected":["A"],"custom":"note"}]));assert!(dsh_structured_answers(&view,&json!({"responses":[{"questionId":"wrong","selectedOptionIds":[]}]})).is_err());}
}

fn approval_outcome(pending: &ApprovalItem, result: &Value, error: Option<&Value>) -> Result<Value, DriverError> {
    let decision = result["decision"].as_str().or_else(||result["choiceId"].as_str()).or_else(|| result.as_str());
    match pending.payload["event"].as_str() {
        Some("approval/request") => match (decision, error) {
            (_, Some(_)) => Ok(json!({ "kind": "result", "value": "rejected" })),
            (Some("next"), None) => Ok(json!({ "kind": "next" })),
            (Some(choice),None) if choice.starts_with("allow_and_set:")&&pending.options.iter().any(|o|o.id==choice)=>Ok(json!({"kind":"result","value":"allowed-once"})),
            (Some(decision @ ("allowed-once" | "rejected" | "cancelled" | "unavailable")), None) =>
                Ok(json!({ "kind": "result", "value": decision })),
            _ => Err(DriverError::bad_request("DSH approval requires an explicit native decision")),
        },
        Some("user-questions/request") => {
            if let Some(error) = error {
                return Ok(json!({ "kind": "rejected", "error": {
                    "name": "UserQuestionError",
                    "message": error["message"].as_str().unwrap_or("declined"),
                } }));
            }
            if decision == Some("next") {
                return Ok(json!({ "kind": "next" }));
            }
            let presentation=pending.payload.get("presentation").filter(|v|v.is_object()).cloned().or_else(||dsh_question_presentation(&pending.payload["payload"],&pending.request_id,true)).unwrap_or(Value::Null);
            let answers=dsh_structured_answers(&presentation,result)?;
            Ok(json!({"kind":"result","value":{"answers":answers}}))
        }
        _ => Err(DriverError::conflict("DSH interaction was not observed on a native event stream")),
    }
}

#[cfg(test)]
mod dsh_goal_projection_tests {
    use super::*;
    #[test]
    fn native_provider_default_reset_omits_reasoning_effort() {
        assert_eq!(model_selection_request(&json!({"reasoningEffort":null}),||Some(json!({"provider":"p","model":"m","reasoningEffort":"high"}))).unwrap(),Some(json!({"provider":"p","model":"m"})));
        assert_eq!(model_selection_request(&json!({"permissionPreset":"x"}),||panic!("no model read")).unwrap(),None);
    }
    #[test]
    fn preserves_native_goal_revision_and_explicit_absence() {
        assert_eq!(goal_projection(&json!({"goal":{"id":"g","revision":4,"objective":"do it"},"activation":"now"})).unwrap(),
            json!({"id":"g","revision":4,"objective":"do it","activation":"now"}));
        assert_eq!(goal_projection(&json!({"goal":null})).unwrap(),Value::Null);
        assert!(goal_projection(&json!({"goal":{"id":"g"}})).is_err());
        assert!(goal_projection(&json!({"success":true})).is_err());
    }
}
