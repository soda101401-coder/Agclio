//! AGY session lifecycle and interaction commands.

use super::*;

impl ProviderDriver for AgyDriver {
    fn pin_voice_owner<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey,params:&'a Value)->BoxFuture<'a,Result<DriverContext,DriverError>>{Box::pin(async move{
        let mut pinned=ctx.clone();
        if pinned.team_generation.is_none(){
            pinned=self.ready_session_context(&pinned,key,params).await?;
            if let Some((runtime,old))=self.persisted_binding(key){
                let target=self.resolve_session_target(&pinned,key,params,true).await?;
                if target.runtime_binding.as_ref().is_some_and(|(_,g)|*g!=old){self.resume_session(&pinned,key,json!({"runtimeId":runtime})).await?;}
            }
            pinned.team_generation=self.persisted_binding(key).map(|(_,g)|g);
        }
        pinned=self.pin_dispatch_owner(&pinned,key).await?;pinned.host_requests=None;pinned.team_dispatch=false;pinned.voice_pinned=true;Ok(pinned)
    })}

    fn pin_dispatch_owner<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey)->BoxFuture<'a,Result<DriverContext,DriverError>> {
        Box::pin(async move {
            if key.profile!=ctx.profile || key.provider!=ProviderId::Agy || self.persisted_binding(key).is_none(){return Err(DriverError::conflict("Team AGY session is not published"));}
            let mut wanted=ctx.clone();if let Some(runtime)=ctx.runtime_selection(){wanted.runtime_id=Some(runtime.to_owned());}
            let target=self.resolve_session_target(&wanted,key,&json!({}),false).await?;
            let (runtime,generation)=target.runtime_binding.ok_or_else(||DriverError::conflict("Team AGY owner is not live"))?;
            if ctx.team_generation!=Some(generation) {return Err(DriverError::conflict("Team AGY generation changed"));}
            let mut scoped=wanted;scoped.runtime_id=Some(runtime);scoped.team_generation=Some(generation);Ok(scoped)
        })
    }

    fn id(&self) -> ProviderId {
        ProviderId::Agy
    }

    fn capabilities(&self) -> crate::session_runtime::types::ProviderCapabilities {
        crate::session_runtime::types::ProviderCapabilities {
            provider: ProviderId::Agy,
            protocol: "connect-rpc".to_owned(),
            permission_model: "agy_cascade_steps".to_owned(),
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
                supports_memory: true,
                ..Default::default()
            },
            native_actions: vec![
                "CancelCascadeSteps".to_owned(),
                "ResolveOutstandingSteps".to_owned(),
                "DeleteAgentMessage".to_owned(),
                "SendAllQueuedMessages".to_owned(),
                "SendQueuedMessageNow".to_owned(),
                "DeleteQueuedMessage".to_owned(),
                "RetryUserMessage".to_owned(),
                "RewindUserMessage".to_owned(),
                "ContinueAfterTermination".to_owned(),
                "GetAvailableModels".to_owned(),
                "GetCascadeModelConfigs".to_owned(),
                "GetSlashCommands".to_owned(),
                "GetTrajectoryFileDiffs".to_owned(),
                "AskSideQuestion".to_owned(),
                "WarmUpEnvironment".to_owned(),
                "FetchSandboxPort".to_owned(),
                "cloud_extensions".to_owned(),
                "GetAvailableCascadePlugins".to_owned(),
                "GetAllPlugins".to_owned(),
                "GetBuildWithGooglePlugins".to_owned(),
                "GetAllSkills".to_owned(),
                "DownloadBuildWithGooglePlugin".to_owned(),
                "DeletePlugin".to_owned(),
                "GetMcpServerStates".to_owned(),
                "ToggleMcpServer".to_owned(),
                "RefreshMcpServers".to_owned(),
                "PrepareMcpOAuth".to_owned(),
                "CompleteMcpOAuth".to_owned(),
                "ListTerminals".to_owned(),
                "CloseTerminal".to_owned(),
                "GetUserStatus".to_owned(),
                "RetrieveUserQuotaSummary".to_owned(),
                "UpdateConversationAnnotations".to_owned(),
                "get_available_models".to_owned(),
                "get_cascade_model_configs".to_owned(),
                "retrieve_user_quota_summary".to_owned(),
                "get_user_status".to_owned(),
                "get_slash_commands".to_owned(),
                "get_trajectory_file_diffs".to_owned(),
                "send_all_queued_messages".to_owned(),
                "delete_agent_message".to_owned(),
                "get_mcp_server_states".to_owned(),
                "toggle_mcp_server".to_owned(),
                "refresh_mcp_servers".to_owned(),
                "complete_mcp_oauth".to_owned(),
                "list_terminals".to_owned(),
                "close_terminal".to_owned(),
                "cancel_cascade_steps".to_owned(),
                "resolve_outstanding_steps".to_owned(),
                "pin".to_owned(),
                "mark_unread".to_owned(),
            ],
        }
    }

    fn probe_auth<'a>(&'a self,ctx:&'a DriverContext)->BoxFuture<'a,Result<crate::session_runtime::auth_catalog::ProviderAuthStatus,DriverError>>{
        Box::pin(async move{
            use crate::session_runtime::auth_catalog::{AuthPhase,ProviderAuthStatus,QuotaWindow};
            let scoped=self.ready_catalog_context(ctx).await?;let ctx=&scoped;
            let key=SessionKey {profile:ctx.profile.clone(),provider:ProviderId::Agy,conversation_id:"provider-auth".into()};
            let target=self.resolve_catalog_target(ctx,&key,&json!({})).await?;
            let raw=self.rpc(&target,"GetAuthStatus",&json!({}),DEFAULT_RPC_TIMEOUT).await?;
            let signed_in=agy_hub_rpc::auth_result(&raw).ok_or_else(||DriverError::unavailable("AGY did not confirm native authentication"))?;
            let mut status=ProviderAuthStatus::unknown(&ctx.profile,ProviderId::Agy);status.runtime_id=target.runtime_binding.as_ref().map(|(id,_)|id.clone());
            if let Some((_,generation))=target.runtime_binding.as_ref(){status.native_ext=json!({"generation":generation});}
            status.phase=if signed_in{AuthPhase::SignedIn}else{AuthPhase::SignedOut};
            if signed_in{
                let user_body=json!({"metadata":{}});let quota_body=json!({"forceRefresh":false});
                let(user,quota)=tokio::join!(self.rpc(&target,"GetUserStatus",&user_body,DEFAULT_RPC_TIMEOUT),self.rpc(&target,"RetrieveUserQuotaSummary",&quota_body,DEFAULT_RPC_TIMEOUT));
                if let Ok(user)=user{let u=&user["userStatus"];status.account_label=u["name"].as_str().map(str::to_owned);status.email=u["email"].as_str().map(str::to_owned);status.plan=u["planStatus"]["planInfo"]["planName"].as_str().or_else(||u["planInfo"]["planName"].as_str()).map(str::to_owned);}
                if let Ok(quota)=quota{for (g,group) in quota["response"]["groups"].as_array().into_iter().flatten().enumerate(){for (b,bucket) in group["buckets"].as_array().into_iter().flatten().enumerate(){
                    let Some(remaining)=bucket["remainingFraction"].as_f64().filter(|n|(0.0..=1.0).contains(n))else{continue;};
                    let window=bucket["window"].as_str().unwrap_or("");let reset=&bucket["resetTime"];
                    let reset_ms=reset.as_str().and_then(|s|chrono::DateTime::parse_from_rfc3339(s).ok()).map(|d|d.timestamp_millis()).or_else(||{let sec=reset["seconds"].as_i64().or_else(||reset["seconds"].as_str()?.parse().ok())?;let nanos=reset["nanos"].as_i64().unwrap_or(0);sec.checked_mul(1000)?.checked_add(nanos/1_000_000)});
                    status.quotas.push(QuotaWindow{id:format!("{}:{}:{g}:{b}",group["displayName"].as_str().unwrap_or("group"),window),label:bucket["displayName"].as_str().map(str::to_owned),used_percent:Some((1.0-remaining)*100.0),remaining_percent:Some(remaining*100.0),window_duration_mins:if window.to_ascii_lowercase().contains("5h"){Some(300)}else if window.to_ascii_lowercase().contains("7d")||window.to_ascii_lowercase().contains("week"){Some(10080)}else{None},resets_at_ms:reset_ms,delta_used_percent:None});
                }}}
            }
            let current=self.resolve_catalog_target(ctx,&key,&json!({})).await?;
            if current.runtime_binding!=target.runtime_binding || current.base_url!=target.base_url || current.csrf!=target.csrf{return Err(DriverError::conflict("AGY account runtime changed"));}
            Ok(status)
        })
    }

    fn auth_action<'a>(&'a self,ctx:&'a DriverContext,action:&'a str,_params:Value)->BoxFuture<'a,Result<Value,DriverError>>{
        Box::pin(async move{
            let action=match action{"login"|"loginStart"|"login-start"|"login_start"=>"login","logout"=>"logout","status"|"loginStatus"|"login-state"|"login_state"=>return serde_json::to_value(self.probe_auth(ctx).await?).map_err(|_|DriverError::internal("Cannot encode AGY auth status")),_=>return Err(DriverError::not_implemented("AGY authentication is cancelled by closing its native auth stream"))};
            let scoped=self.ready_catalog_context(ctx).await?;
            let key=SessionKey{profile:ctx.profile.clone(),provider:ProviderId::Agy,conversation_id:"provider-auth".into()};
            let target=self.resolve_catalog_target(&scoped,&key,&json!({})).await?;
            let (runtime,generation)=target.runtime_binding.as_ref().ok_or_else(||DriverError::unavailable("AGY auth runtime missing"))?;
            Ok(json!({"executionMode":"nativeInteractiveStream","streamPath":"/api/v2/auth/stream","provider":"agy","profile":ctx.profile,"runtimeId":runtime,"generation":generation,"action":action}))
        })
    }

    fn control_catalog<'a>(&'a self,ctx:&'a DriverContext,key:Option<&'a SessionKey>, _cwd: Option<&'a str>)->BoxFuture<'a,Result<crate::session_runtime::types::ProviderControlCatalog,DriverError>> {
        Box::pin(async move {
            let scoped=if key.is_none(){self.ready_catalog_context(ctx).await?}else{ctx.clone()};let ctx=&scoped;
            let catalog_key=SessionKey { profile:ctx.profile.clone(),provider:ProviderId::Agy,conversation_id:"provider-catalog".into() };
            let target=self.resolve_catalog_target(ctx,key.unwrap_or(&catalog_key),&json!({})).await?;
            let models=self.rpc(&target,"GetAvailableModels",&json!({"forceRefresh":false}),DEFAULT_RPC_TIMEOUT).await?;
            let configs=self.rpc(&target,"GetCascadeModelConfigs",&json!({"metadata":{},"filter":true}),DEFAULT_RPC_TIMEOUT).await.ok();
            let models=&models["response"];
            let projection=crate::services::agy_extras::project_native_models(models,configs.as_ref().unwrap_or(&Value::Null)).ok_or_else(||DriverError::unavailable("AGY did not return a native model catalog"))?;
            let choices=projection.iter().map(|m|json!({"id":m["id"],"value":m["id"],"label":m["displayName"],"catalogKey":m["key"],"description":m["description"],"native":m})).collect::<Vec<_>>();
            let snapshot=key.and_then(|k|self.store.snapshot(k));
            let value=|id:&str| snapshot.as_ref().and_then(|s|s.config_options.iter().find(|o|o.id==id)).map(|o|o.value.clone()).filter(|v|!v.is_null()).unwrap_or_else(|| match id {
                "model" => models["defaultAgentModelId"].clone(),
                "planningMode" => json!(false),
                "autoExecutionPolicy" => json!(config::DEFAULT_AUTO_EXECUTION_POLICY),
                _ => Value::Null,
            });
            let selected = value("model");
            let active = choices.iter().find(|m| m["id"] == selected).or_else(|| {
                let mut matches = choices.iter().filter(|m| selected.is_string() && m["catalogKey"] == selected);
                let first = matches.next()?;
                matches.next().is_none().then_some(first)
            });
            let thinking = active.is_some_and(|m| m["native"]["supportsThinking"] == true);
            let selected = active.map(|m| m["id"].clone()).unwrap_or(selected);
            let option=|id:&str,category:&str,label:&str,choices:Vec<Value>| ConfigOption{id:id.into(),category:category.into(),label:label.into(),description:None,control_type:Some((if id=="planningMode"||id=="thinking" {"boolean"}else{"select"}).into()),value:if id=="model"{selected.clone()}else{value(id)},choices};
            let mut options=vec![option("model","model","Model",choices),option("planningMode","mode","Planning Mode",vec![json!(true),json!(false)]),option("autoExecutionPolicy","permission","Auto Execution Policy",["CASCADE_COMMANDS_AUTO_EXECUTION_OFF","CASCADE_COMMANDS_AUTO_EXECUTION_AUTO","CASCADE_COMMANDS_AUTO_EXECUTION_EAGER","CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX"].into_iter().map(|s|json!(s)).collect())];
            if thinking || !value("thinking").is_null(){let mut control=option("thinking","reasoning","Thinking",if thinking{vec![json!(true),json!(false)]}else{Vec::new()});if !thinking{control.control_type=Some("select".into());}options.push(control);}
            let current=self.resolve_catalog_target(ctx,key.unwrap_or(&catalog_key),&json!({})).await?;
            if current.runtime_binding!=target.runtime_binding || current.base_url!=target.base_url || current.csrf!=target.csrf || current.framed_header!=target.framed_header {return Err(DriverError::conflict("AGY catalog binding changed"));}
            let mut model_bound_controls=std::collections::BTreeMap::new();
            let mut model_control_meta=std::collections::BTreeMap::new();
            for m in &projection {
                let Some(id)=m["id"].as_str() else{continue};
                let thinking_known=m["key"].as_str().is_some_and(|key|models["models"][key]["supportsThinking"].is_boolean());
                model_control_meta.insert(id.to_owned(),crate::session_runtime::types::ModelControlMeta{efforts_known:None,thinking_known:Some(thinking_known),default_effort:None});
                let mut bound=Vec::new();
                if m["supportsThinking"]==true {
                    bound.push(ConfigOption{id:"thinking".into(),category:"reasoning".into(),label:"Thinking".into(),description:None,control_type:Some("boolean".into()),value:Value::Null,choices:vec![json!(true),json!(false)]});
                }
                model_bound_controls.insert(id.to_owned(),bound);
            }
            Ok(crate::session_runtime::types::ProviderControlCatalog{provider:ProviderId::Agy,config_options:options,native_ext:json!({"defaultModelId":models["defaultAgentModelId"],"models":projection,"configAppliesOnNextTurn":true}),model_bound_controls,model_control_meta})
        })
    }

    fn list_sessions<'a>(&'a self, ctx: &'a DriverContext) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        self.list_sessions_native(ctx)
    }

    fn create_session<'a>(&'a self, ctx: &'a DriverContext, params: Value) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        self.create_session_native(ctx, params)
    }

    fn resume_session<'a>(&'a self, ctx: &'a DriverContext, key: &'a SessionKey, params: Value) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        self.resume_session_native(ctx, key, params)
    }

    fn send_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        attachments: Vec<SessionAttachment>,
        params: Value,
        timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let scoped=self.ready_session_context(ctx,key,&params).await?;let ctx=&scoped;
            if !ctx.owner_pinned() { if let Some((runtime, generation)) = self.persisted_binding(key) {
                if params["generation"].is_null() && params["runtimeId"].as_str().is_none_or(|requested| requested == runtime) {
                    let binding = json!({ "runtimeId": runtime });
                    let target = self.resolve_session_target(ctx, key, &binding, true).await?;
                    if target.runtime_binding.as_ref().is_some_and(|(_, current)| *current != generation) {
                        self.resume_session(ctx, key, binding).await?;
                    }
                }
            } }
            let target = self.resolve_session_target(ctx, key, &params, false).await?;
            let mut params = params;
            if params["queued"].is_null() && params["deliveryStrategy"].is_null()
                && params["steer"] != true && params["isSupplement"] != true
                && params["deliveryMode"].as_str() != Some("steer")
                && self.store.inspect_snapshot(key, |snapshot| matches!(snapshot.run_state.phase,
                    RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling)) == Some(true) {
                if !params.is_object() { params = json!({}); }
                params["queued"] = json!(true);
            }
            let native_items = if params["agyNativeSlash"] == true {
                let text = input.as_str().ok_or_else(|| DriverError::bad_request("AGY slash input must be text"))?;
                let mut slash_scope = params.clone();
                let native_cfg = self.session_config(key);
                if native_cfg.cloud {
                    if let Some(obj) = slash_scope.as_object_mut() { obj.remove("workspaceUri"); obj.remove("projectId"); if let Some(id)=native_cfg.cloud_project_id { obj.insert("projectId".into(),json!(id)); } }
                } else if slash_scope["workspaceUri"].is_null() && slash_scope["projectId"].is_null() {
                    if let Some(Some(cwd)) = self.store.inspect_snapshot(key, |snap| snap.canonical_meta.cwd.clone()) {
                        slash_scope["workspaceUri"] = json!(cwd);
                    }
                }
                let definitions = self.read_slash_definitions(&target, &key.conversation_id, &slash_scope).await
                    .map_err(|e| DriverError::unavailable(e.message))?;
                Some(super::interactions::resolve_native_slash_items(&definitions, text)?)
            } else { None };
            let cfg = self.session_config(key);
            let (client_message_id, req_body) = build_send_message_request(
                &key.conversation_id,
                &input,
                &attachments,
                &params,
                &cfg,
                native_items,
            );
            let before_send = self.store.inspect_snapshot(key, |snapshot| snapshot.revision);
            let timeout = timeout_ms
                .map(Duration::from_millis)
                .unwrap_or(DEFAULT_RPC_TIMEOUT);
            let resp = self
                .rpc(&target, "SendUserCascadeMessage", &req_body, timeout)
                .await?;
            let is_queued = req_body["deliveryStrategy"] == "MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE";
            if !is_queued {
                self.store.apply_delta_if(
                    key,
                    SessionDelta::RunStateChanged {
                        run_state: RunState {
                            phase: RunPhase::Running,
                            active_turn_id: Some(client_message_id.clone()),
                            status_text: Some("CASCADE_RUN_STATUS_RUNNING".to_owned()),
                            error: None,
                        },
                    },
                    |snapshot| snapshot.map(|snapshot| snapshot.revision) == before_send,
                );
            }
            if self.store.inspect_snapshot(key, |snapshot| snapshot.native_ext["agclioFirstTitlePending"] == true) == Some(true) {
                let seed = input.as_str().map(crate::session_runtime::sync::clean_history_title)
                    .map(|text| crate::session_runtime::sync::automatic_title_seed(&text))
                    .filter(|title| crate::session_runtime::sync::has_cjk_title_text(title));
                self.store.apply_delta_if(key, SessionDelta::NativeExtPatched {
                    patch: json!({"agclioFirstTitlePending": false, "agclioAutoTitleSeed": seed}),
                }, |snapshot| snapshot.is_some_and(|s| s.native_ext["agclioFirstTitlePending"] == true));
            }
            if params["attachStream"].as_bool().unwrap_or(true) {
                self.ensure_state_stream(ctx, key, &target);
            }
            Ok(json!({
                "cascadeId": key.conversation_id,
                "clientMessageId": client_message_id,
                "response": resp,
            }))
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let empty = json!({});
            let target = self.resolve_session_target(ctx, key, &empty, false).await?;
            let body = json!({
                "cascadeId": key.conversation_id,
                "killBackgroundTasks": true
            });
            let resp = self
                .rpc(
                    &target,
                    "CancelCascadeInvocation",
                    &body,
                    DEFAULT_RPC_TIMEOUT,
                )
                .await?;
            Ok(json!({
                "cascadeId": key.conversation_id,
                "cancelRequested": true,
                "response": resp,
            }))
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
            let pending = self.store.inspect_snapshot(key, |snapshot| snapshot.pending_approvals.clone())
                .unwrap_or_default();
            let dispatch = build_approval_dispatch(
                &key.conversation_id,
                request_id,
                result.as_ref(),
                error.as_ref(),
                &pending,
            )?;
            let empty = json!({});
            let params = result.as_ref().filter(|value| value.is_object()).unwrap_or(&empty);
            let target = self.resolve_session_target(ctx, key, params, false).await?;

            match dispatch {
                ApprovalDispatch::Single {
                    request_id: rid,
                    rpc_body,
                } => {
                    let resp = self
                        .rpc(
                            &target,
                            "HandleCascadeUserInteraction",
                            &rpc_body,
                            DEFAULT_RPC_TIMEOUT,
                        )
                        .await?;
                    self.store.apply_delta(
                        key,
                        SessionDelta::ApprovalResolved {
                            request_id: rid.clone(),
                        },
                    );
                    Ok(json!({ "resolved": rid, "response": resp }))
                }
                ApprovalDispatch::Batch(items) => {
                    let mut resolved = Vec::with_capacity(items.len());
                    for (rid, rpc_body) in items {
                        let resp = self
                            .rpc(
                                &target,
                                "HandleCascadeUserInteraction",
                                &rpc_body,
                                DEFAULT_RPC_TIMEOUT,
                            )
                            .await?;
                        self.store.apply_delta(
                            key,
                            SessionDelta::ApprovalResolved {
                                request_id: rid.clone(),
                            },
                        );
                        resolved.push(json!({ "requestId": rid, "response": resp }));
                    }
                    Ok(json!({ "batch": true, "resolved": resolved }))
                }
                ApprovalDispatch::Terminate {
                    request_id: rid,
                    step_indices,
                } => {
                    let body = json!({
                        "cascadeId": key.conversation_id,
                        "stepIndices": step_indices
                    });
                    let resp = self
                        .rpc(&target, "CancelCascadeSteps", &body, DEFAULT_RPC_TIMEOUT)
                        .await?;
                    self.store.apply_delta(
                        key,
                        SessionDelta::ApprovalResolved {
                            request_id: rid.clone(),
                        },
                    );
                    Ok(json!({
                        "terminated": true,
                        "stepIndices": step_indices,
                        "response": resp
                    }))
                }
                ApprovalDispatch::TerminateAndContinue {
                    request_id: rid,
                    step_indices,
                    continue_prompt,
                    params,
                } => {
                    let cancel_body = json!({
                        "cascadeId": key.conversation_id,
                        "stepIndices": step_indices
                    });
                    let cancel_resp = self
                        .rpc(
                            &target,
                            "CancelCascadeSteps",
                            &cancel_body,
                            DEFAULT_RPC_TIMEOUT,
                        )
                        .await?;
                    self.store.apply_delta(
                        key,
                        SessionDelta::ApprovalResolved {
                            request_id: rid.clone(),
                        },
                    );
                    let cfg = self.session_config(key);
                    let (client_message_id, send_body) = build_send_message_request(
                        &key.conversation_id,
                        &json!(continue_prompt),
                        &[],
                        &params,
                        &cfg,
                        None,
                    );
                    let send_resp = self
                        .rpc(
                            &target,
                            "SendUserCascadeMessage",
                            &send_body,
                            DEFAULT_RPC_TIMEOUT,
                        )
                        .await?;
                    Ok(json!({
                        "terminated": true,
                        "continued": true,
                        "stepIndices": step_indices,
                        "clientMessageId": client_message_id,
                        "cancelResponse": cancel_resp,
                        "sendResponse": send_resp
                    }))
                }
            }
        })
    }

    fn set_config<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let patch=if let Some(id)=patch["configId"].as_str(){
                let owner=self.persisted_binding(key).ok_or_else(||DriverError::conflict("Open the AGY session before changing controls"))?;
                if ctx.profile!=key.profile || ctx.runtime_selection().is_some_and(|r|r!=owner.0){return Err(DriverError::conflict("AGY session runtime changed"));}
                let value=patch.get("value").cloned().ok_or_else(||DriverError::bad_request("Configuration value is missing"))?;
                let valid=match id{"model"|"autoExecutionPolicy"=>value.as_str().is_some_and(|s|!s.trim().is_empty()),"planningMode"|"thinking"=>value.is_boolean(),_=>false};
                if !valid{return Err(DriverError::bad_request("Invalid AGY native control value"));}
                if matches!(id,"model"|"thinking"){
                    let catalog=self.control_catalog(ctx,Some(key),None).await?;
                    if !catalog.config_options.iter().find(|o|o.id==id).is_some_and(|o|o.choices.iter().any(|c|c==&value || c.get("value")==Some(&value) || c.get("id")==Some(&value))){return Err(DriverError::bad_request("AGY did not advertise this native choice"));}
                }
                if self.persisted_binding(key).as_ref()!=Some(&owner){return Err(DriverError::conflict("AGY native owner changed during control validation"));}
                json!({(id):value})
            }else{patch};
            let mut annotations_response = Value::Null;
            if let Some((ann_patch, merge)) = extract_annotations_patch(&patch) {
                let target = self.resolve_session_target(ctx, key, &patch, false).await?;
                annotations_response = self
                    .update_annotations(&target, key, &ann_patch, merge)
                    .await?;
            }
            let mut patch = patch;
            // A control change may select a model, not move an existing session between backends.
            if let Some(obj) = patch.as_object_mut() { obj.remove("cloud"); }
            let cfg = self.update_session_config(key, &patch);
            let mut native_patch = json!({"config": cfg.to_config_summary()});
            cfg.publish_cloud(&mut native_patch);
            let options = build_config_options(&cfg);
            if !options.is_empty() {
                self.store.apply_delta(
                    key,
                    SessionDelta::ConfigUpdated {
                        config_options: options,
                    },
                );
            }
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: native_patch,
                },
            );

            Ok(json!({
                "config": cfg.to_config_summary(),
                "configAppliesOnNextTurn": true,
                "annotationsResponse": annotations_response
            }))
        })
    }

    fn delete_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let empty = json!({});
            let target = self.resolve_session_target(ctx, key, &empty, false).await?;
            let resp = self
                .rpc(
                    &target,
                    "DeleteCascadeTrajectory",
                    &json!({ "cascadeId": key.conversation_id }),
                    DEFAULT_RPC_TIMEOUT,
                )
                .await?;
            stop_keyed_stream(&self.active_streams, key);
            self.session_configs
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .remove(key);
            self.cached_annotations
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .remove(key);
            Ok(json!({ "deleted": true, "cascadeId": key.conversation_id, "response": resp }))
        })
    }

    fn repair_automatic_title<'a>(
        &'a self, ctx: &'a DriverContext, summary: &'a SessionSummary,
    ) -> BoxFuture<'a, Result<(), DriverError>> {
        Box::pin(async move {
            let key = &summary.key;
            let Some(seed) = self.store.inspect_snapshot(key, |s|
                s.native_ext["agclioAutoTitleSeed"].as_str().map(str::to_owned)).flatten() else { return Ok(()); };
            let source = summary.native_ext["titleSource"].as_str();
            if !matches!(source, Some("annotation" | "summary")) { return Ok(()); }
            // Consume the new-session candidate once. The runtime holds the existing
            // per-session command lock, so an App rename cannot race this operation.
            if self.store.apply_delta_if(key, SessionDelta::NativeExtPatched {
                patch: json!({"agclioAutoTitleSeed": null}),
            }, |s| s.is_some_and(|s| s.native_ext["agclioAutoTitleSeed"].as_str() == Some(seed.as_str()))).is_none() {
                return Ok(());
            }
            if source != Some("summary") || crate::session_runtime::sync::has_cjk_title_text(&summary.title) {
                return Ok(());
            }
            let target = self.resolve_session_target(ctx, key, &json!({}), false).await?;
            let request = if self.session_config(key).cloud { json!({"backend":"BACKEND_TYPE_REMOTE_AICODE"}) } else { json!({}) };
            let read = || agy_hub_rpc::first_stream_frame(&target.base_url, target.framed_header.clone(),
                &target.csrf, "JetboxSubscribeToSummaries", &request, STREAM_FIRST_FRAME_TIMEOUT);
            let frame = read().await.map_err(map_rpc_error)?;
            let Some(native) = frame["updates"].get(&key.conversation_id) else { return Ok(()); };
            // Never infer automatic provenance from title language. A native annotation
            // is a custom title; only the unchanged unannotated native summary qualifies.
            if native["annotations"]["title"].as_str().is_some_and(|s| !s.trim().is_empty())
                || native["summary"].as_str().map(str::trim) != Some(summary.title.as_str()) {
                return Ok(());
            }
            let live = self.resolve_session_target(ctx, key, &json!({}), false).await?;
            if live.runtime_binding != target.runtime_binding || live.base_url != target.base_url
                || live.csrf != target.csrf || live.framed_header != target.framed_header { return Ok(()); }
            self.update_annotations(&target, key, &json!({"title": seed}), true).await?;
            let confirmed = read().await.map_err(map_rpc_error)?;
            let live = self.resolve_session_target(ctx, key, &json!({}), false).await?;
            if live.runtime_binding == target.runtime_binding && live.base_url == target.base_url
                && live.csrf == target.csrf && live.framed_header == target.framed_header
                && confirmed["updates"].get(&key.conversation_id).and_then(|v| v["annotations"]["title"].as_str()) == Some(seed.as_str()) {
                self.store.apply_delta_if(key, SessionDelta::NativeExtPatched {
                    patch: json!({"title": seed}),
                }, |s| s.is_some());
                if let Some(sync) = self.store.sync() { sync.sync_rename(key, &seed); }
            }
            Ok(())
        })
    }

    fn rename_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        title: String,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let empty = json!({});
            let target = self.resolve_session_target(ctx, key, &empty, false).await?;
            let ann = json!({ "title": title });
            let body = json!({
                "cascadeId": key.conversation_id,
                "cascadeIds": [key.conversation_id],
                "annotations": ann,
                "mergeAnnotations": true
            });
            let resp = self
                .rpc(
                    &target,
                    "UpdateConversationAnnotations",
                    &body,
                    DEFAULT_RPC_TIMEOUT,
                )
                .await?;
            self.cache_annotations_patch(key, &ann, false);
            self.store.apply_delta_if(key, SessionDelta::NativeExtPatched {
                patch: json!({"agclioFirstTitlePending": false, "agclioAutoTitleSeed": null}),
            }, |s| s.is_some());
            Ok(json!({ "renamed": true, "title": title, "response": resp }))
        })
    }

    fn archive_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        archived: bool,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let empty = json!({});
            let target = self.resolve_session_target(ctx, key, &empty, false).await?;
            let patch = json!({
                "archived": archived,
                "archivalStatusTimestamp": rfc3339_now()
            });
            let resp = self.update_annotations(&target, key, &patch, false).await?;
            Ok(json!({ "archived": archived, "response": resp }))
        })
    }

    fn fork_session<'a>(&'a self, ctx: &'a DriverContext, key: &'a SessionKey, params: Value) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        self.fork_session_native(ctx, key, params)
    }

    fn revert_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let target = self.resolve_session_target(ctx, key, &params, false).await?;
            let target_step: i32 = if let Some(idx) = params["stepIndex"].as_i64() {
                if idx < 0 {
                    return Err(DriverError::bad_request("stepIndex must be >= 0"));
                }
                i32::try_from(idx)
                    .map_err(|_| DriverError::bad_request("stepIndex out of range"))?
            } else {
                let steps_resp = self
                    .rpc(
                        &target,
                        "GetCascadeTrajectorySteps",
                        &json!({
                            "cascadeId": key.conversation_id,
                            "trajectoryVerbosity": "CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_UNSPECIFIED"
                        }),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await?;
                let steps = steps_resp["steps"]
                    .as_array()
                    .map(Vec::as_slice)
                    .unwrap_or(&[]);
                let user_idx = steps.iter().rposition(|s| {
                    s["type"].as_str() == Some("CORTEX_STEP_TYPE_USER_INPUT")
                        || s.get("userInput").is_some()
                });
                let Some(user_step) = user_idx else {
                    return Err(DriverError::conflict(
                        "No user input step found to revert in AGY trajectory",
                    ));
                };
                if user_step == 0 {
                    let resp = self
                        .rpc(
                            &target,
                            "DeleteCascadeTrajectory",
                            &json!({ "cascadeId": key.conversation_id }),
                            DEFAULT_RPC_TIMEOUT,
                        )
                        .await?;
                    stop_keyed_stream(&self.active_streams, key);
                    self.session_configs
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .remove(key);
                    self.cached_annotations
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .remove(key);
                    return Ok(json!({
                        "revertedToStep": -1,
                        "deleted": true,
                        "response": resp
                    }));
                }
                (user_step - 1) as i32
            };

            let conversation_only = params["conversationOnly"].as_bool().unwrap_or(true);
            let mut req = Map::new();
            req.insert("cascadeId".to_owned(), json!(key.conversation_id));
            req.insert("stepIndex".to_owned(), json!(target_step));
            req.insert("conversationOnly".to_owned(), json!(conversation_only));
            if let Some(model) = params["model"]
                .as_str()
                .or_else(|| params["modelEnum"].as_str())
                .filter(|s| !s.is_empty())
            {
                req.insert(
                    "overrideConfig".to_owned(),
                    json!({ "plannerConfig": { "requestedModel": { "model": model } } }),
                );
            }
            let resp = self
                .rpc(
                    &target,
                    "RevertToCascadeStep",
                    &Value::Object(req),
                    DEFAULT_RPC_TIMEOUT,
                )
                .await?;
            Ok(json!({ "revertedToStep": target_step, "response": resp }))
        })
    }

    fn compact_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let force = params["force"].as_bool().unwrap_or(false);
            if !force {
                if let Some(snap) = self.store.snapshot(key) {
                    if matches!(
                        snap.run_state.phase,
                        RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling
                    ) {
                        return Err(DriverError::conflict(
                            "Cannot compact AGY session while turn is active or awaiting approval",
                        ));
                    }
                }
            }
            let target = self.resolve_session_target(ctx, key, &params, false).await?;
            let slash_resp = self.read_slash_definitions(&target, &key.conversation_id, &params).await?;
            let compact_item = resolve_native_compact_item(&slash_resp)?;
            let cfg = self.session_config(key);
            let (client_message_id, send_body) = build_send_message_request(
                &key.conversation_id,
                &json!("/compact"),
                &[],
                &params,
                &cfg,
                Some(vec![compact_item]),
            );
            let resp = self
                .rpc(
                    &target,
                    "SendUserCascadeMessage",
                    &send_body,
                    DEFAULT_RPC_TIMEOUT,
                )
                .await?;
            Ok(json!({
                "compacted": true,
                "cascadeId": key.conversation_id,
                "clientMessageId": client_message_id,
                "response": resp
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
        self.execute_native_action(ctx, key, action, params)
    }
}
