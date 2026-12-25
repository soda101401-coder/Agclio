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
            supports_steer: false,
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
                "GetMcpServerStates".to_owned(),
                "ToggleMcpServer".to_owned(),
                "RefreshMcpServers".to_owned(),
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
            let signed_in=raw["authResult"]["hasValidAuth"].as_bool().ok_or_else(||DriverError::unavailable("AGY did not confirm native authentication"))?;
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
                    status.quotas.push(QuotaWindow{id:format!("{}:{}:{g}:{b}",group["displayName"].as_str().unwrap_or("group"),window),label:bucket["displayName"].as_str().map(str::to_owned),used_percent:Some((1.0-remaining)*100.0),remaining_percent:Some(remaining*100.0),window_duration_mins:if window.to_ascii_lowercase().contains("5h"){Some(300)}else if window.to_ascii_lowercase().contains("7d")||window.to_ascii_lowercase().contains("week"){Some(10080)}else{None},resets_at_ms:reset_ms});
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
                "autoExecutionPolicy" => json!("CASCADE_COMMANDS_AUTO_EXECUTION_AUTO"),
                _ => Value::Null,
            });
            let option=|id:&str,category:&str,label:&str,choices:Vec<Value>| ConfigOption{id:id.into(),category:category.into(),label:label.into(),description:None,control_type:Some((if id=="planningMode"||id=="thinking" {"boolean"}else{"select"}).into()),value:value(id),choices};
            let selected=value("model");
            let thinking=choices.iter().any(|m|m["id"]==selected && m["native"]["supportsThinking"]==true);
            let mut options=vec![option("model","model","Model",choices),option("planningMode","mode","Planning Mode",vec![json!(true),json!(false)]),option("autoExecutionPolicy","permission","Auto Execution Policy",["CASCADE_COMMANDS_AUTO_EXECUTION_OFF","CASCADE_COMMANDS_AUTO_EXECUTION_AUTO","CASCADE_COMMANDS_AUTO_EXECUTION_EAGER","CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX"].into_iter().map(|s|json!(s)).collect())];
            if thinking || !value("thinking").is_null(){let mut control=option("thinking","reasoning","Thinking",if thinking{vec![json!(true),json!(false)]}else{Vec::new()});if !thinking{control.control_type=Some("select".into());}options.push(control);}
            let current=self.resolve_catalog_target(ctx,key.unwrap_or(&catalog_key),&json!({})).await?;
            if current.runtime_binding!=target.runtime_binding || current.base_url!=target.base_url || current.csrf!=target.csrf || current.framed_header!=target.framed_header {return Err(DriverError::conflict("AGY catalog binding changed"));}
            Ok(crate::session_runtime::types::ProviderControlCatalog{provider:ProviderId::Agy,config_options:options,native_ext:json!({"defaultModelId":models["defaultAgentModelId"],"models":projection,"configAppliesOnNextTurn":true})})
        })
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let empty = json!({});
            let target = self.resolve_target(ctx, &empty).await?;
            let resp = agy_hub_rpc::first_stream_frame(
                &target.base_url,
                target.framed_header.clone(),
                &target.csrf,
                "JetboxSubscribeToSummaries",
                &empty,
                STREAM_FIRST_FRAME_TIMEOUT,
            )
            .await
            .map_err(map_rpc_error)?;
            let mut summaries = project_summaries(&ctx.profile, &resp);
            summaries.retain(|s| self.observe_inventory_hub(&s.key, &target));
            for s in &summaries {
                let annotations = s.native_ext["annotations"]
                    .as_object()
                    .cloned()
                    .unwrap_or_default();
                self.cache_annotations_patch(&s.key, &Value::Object(annotations), true);
            }
            Ok(summaries)
        })
    }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let scoped=self.ready_creation_context(ctx,&params).await?;let ctx=&scoped;
            let target = self.resolve_target(ctx, &params).await?;
            let (requested_id, req_body) = build_start_cascade_request(&params);
            let resp = self
                .rpc(&target, "StartCascade", &req_body, DEFAULT_RPC_TIMEOUT)
                .await?;
            let cascade_id = resp["cascadeId"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .unwrap_or(requested_id);
            let key = SessionKey::validated(&ctx.profile, ProviderId::Agy, cascade_id)
                .map_err(DriverError::bad_request)?;
            let cfg = self.update_session_config(&key, &params);
            let mut snap = SessionSnapshot::empty(key.clone());
            snap.config_options = build_config_options(&cfg);
            snap.native_ext = json!({
                "workspaceUris": req_body.get("workspaceUris").cloned().unwrap_or(Value::Null),
                "parentConversationId": req_body.get("parentConversationId").cloned().unwrap_or(Value::Null),
                "trajectoryType": req_body.get("trajectoryType").cloned().unwrap_or(Value::Null),
                "projectEnvInfo": resp.get("projectEnvInfo").cloned().unwrap_or(Value::Null),
                "config": cfg.to_config_summary(),
            });
            self.record_hub(ctx, &mut snap, &target).await?;
            let stored = self.store.replace_snapshot(snap);
            if params["startStream"].as_bool().unwrap_or(false) {
                self.ensure_state_stream(ctx, &key, &target);
            }
            Ok(stored)
        })
    }

    fn resume_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let scoped=self.ready_session_context(ctx,key,&params).await?;let ctx=&scoped;
            let target = self.resolve_session_target(ctx, key, &params, true).await?;
            let mut req = Map::new();
            req.insert("cascadeId".to_owned(), json!(key.conversation_id));
            req.insert(
                "trajectoryVerbosity".to_owned(),
                json!(
                    params["trajectoryVerbosity"]
                        .as_str()
                        .filter(|s| !s.is_empty())
                        .unwrap_or("CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_PROD_UI")
                ),
            );
            if let Some(dr) = params["disableRehydration"].as_bool() {
                req.insert("disableRehydration".to_owned(), json!(dr));
            }
            let existing = self.store.snapshot(key);
            let expected = existing.as_ref().map_or(0, |s| s.revision);
            let resp = self
                .rpc(
                    &target,
                    "GetCascadeTrajectorySteps",
                    &Value::Object(req),
                    DEFAULT_RPC_TIMEOUT,
                )
                .await?;
            let steps = resp["steps"].as_array().ok_or_else(|| DriverError::unavailable("AGY Hub did not confirm this session's history"))?;
            if steps.iter().any(|step| !step.is_object()) || existing.as_ref().is_some_and(|old| {
                let observed = old.native_ext["stepCount"].as_u64().unwrap_or(0);
                (steps.len() as u64) < observed || (steps.is_empty() && !old.messages.is_empty())
            }) {
                return Err(DriverError::conflict("AGY history response is incomplete; retain observed session"));
            }
            let mut snapshot = snapshot_from_steps(key, steps, existing.as_ref());
            if let Some(old) = &existing {
                let lost_user = old.messages.iter().filter(|m| m.role == "user" && !m.text.is_empty()).any(|m| {
                    !snapshot.messages.iter().any(|n| n.role == "user" && n.id == m.id && !n.text.is_empty())
                });
                let lost_tool = old.messages.iter().flat_map(|m| &m.tool_calls).any(|tool| {
                    !snapshot.messages.iter().flat_map(|m| &m.tool_calls).any(|new| new.id == tool.id)
                });
                if lost_user || lost_tool || (!old.messages.is_empty() && snapshot.messages.is_empty()) {
                    return Err(DriverError::conflict("AGY history omits observed messages or tools"));
                }
            }
            let current_binding = self.persisted_binding(key);
            if current_binding.as_ref().zip(target.runtime_binding.as_ref()).is_some_and(|(active, resumed)| active.0 != resumed.0) {
                return Err(DriverError::conflict("AGY session owner changed during resume"));
            }
            self.record_hub(ctx, &mut snapshot, &target).await?;
            let stored = self.store.replace_snapshot_at_revision(snapshot, Some(expected))
                .ok_or_else(|| DriverError::conflict("AGY live history advanced during resume; retain newer session"))?;
            if current_binding != target.runtime_binding {
                stop_keyed_stream(&self.active_streams, key);
            }
            if params["attachStream"].as_bool().unwrap_or(true) {
                self.ensure_state_stream(ctx, key, &target);
            }
            Ok(stored)
        })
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
                && self.store.inspect_snapshot(key, |snapshot| matches!(snapshot.run_state.phase,
                    RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling)) == Some(true) {
                if !params.is_object() { params = json!({}); }
                params["queued"] = json!(true);
            }
            let native_items = if params["agyNativeSlash"] == true {
                let text = input.as_str().ok_or_else(|| DriverError::bad_request("AGY slash input must be text"))?;
                let mut slash_scope = params.clone();
                if slash_scope["workspaceUri"].is_null() && slash_scope["projectId"].is_null() {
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
            let params_ref = result.as_ref().filter(|v| v.is_object());
            let fallback_empty = json!({});
            let target = self
                .resolve_session_target(ctx, key, params_ref.unwrap_or(&fallback_empty), false)
                .await?;
            let pending = self.store.snapshot(key).and_then(|snap| {
                snap.pending_approvals
                    .into_iter()
                    .find(|a| a.request_id == request_id)
            });
            let dispatch = build_approval_dispatch(
                &key.conversation_id,
                request_id,
                result.as_ref(),
                error.as_ref(),
                pending.as_ref(),
            )?;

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
            let cfg = self.update_session_config(key, &patch);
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
                    patch: json!({ "config": cfg.to_config_summary() }),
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

    fn fork_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let target = self.resolve_session_target(ctx, key, &params, false).await?;
            let target_step = if let Some(step) = params["forkAtStepIndex"]
                .as_i64()
                .or_else(|| params["stepIndex"].as_i64())
            {
                if step < 0 {
                    return Err(DriverError::bad_request("forkAtStepIndex must be >= 0"));
                }
                i32::try_from(step)
                    .map_err(|_| DriverError::bad_request("forkAtStepIndex out of range"))?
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
                let count = steps_resp["steps"].as_array().map(Vec::len).unwrap_or(0);
                if count == 0 {
                    return Err(DriverError::conflict(
                        "Cannot fork AGY conversation with zero trajectory steps",
                    ));
                }
                (count - 1) as i32
            };

            let mut req = Map::new();
            req.insert("sourceCascadeId".to_owned(), json!(key.conversation_id));
            req.insert("forkAtStepIndex".to_owned(), json!(target_step));
            if let Some(ws_target) = params["targetForkWorkspace"]
                .as_str()
                .filter(|s| !s.is_empty())
            {
                req.insert("targetForkWorkspace".to_owned(), json!(ws_target));
            }
            if let Some(uris) = params["sourceWorkspaceUris"]
                .as_array()
                .filter(|a| !a.is_empty())
            {
                req.insert("sourceWorkspaceUris".to_owned(), Value::Array(uris.clone()));
            }
            let resp = self
                .rpc(
                    &target,
                    "ForkConversation",
                    &Value::Object(req),
                    DEFAULT_RPC_TIMEOUT,
                )
                .await?;
            let new_id = resp["newCascadeId"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| {
                    DriverError::internal("AGY ForkConversation returned no newCascadeId")
                })?
                .to_owned();
            let new_key = SessionKey::validated(&ctx.profile, ProviderId::Agy, new_id)
                .map_err(DriverError::bad_request)?;
            let mut snap = SessionSnapshot::empty(new_key);
            snap.native_ext = json!({
                "forkedFrom": key.conversation_id,
                "forkedAtStepIndex": resp["forkedAtStepIndex"].as_i64().unwrap_or(target_step as i64),
                "newWorkspaceUri": resp["newWorkspaceUri"],
                "warnings": resp["warnings"],
            });
            self.record_hub(ctx, &mut snap, &target).await?;
            Ok(self.store.replace_snapshot(snap))
        })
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
