use super::*;

impl ProviderDriver for DshDriver {
    fn id(&self) -> ProviderId {
        ProviderId::Dsh
    }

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
            native_actions_complete: false,
            native_actions: vec![
                "list_models".to_owned(),
                "initialize_default_model".to_owned(),
                "update_queue".to_owned(),
                "action_card".to_owned(),
                "describe_credentials".to_owned(),
                "set_api_key".to_owned(),
                "clear_api_key".to_owned(),
                "account_state".to_owned(),
                "account_profile".to_owned(),
                "account_balance".to_owned(),
                "account_notifications".to_owned(),
                "account_start_sign_in".to_owned(),
                "account_cancel_sign_in".to_owned(),
                "account_sign_out".to_owned(),
                "login_launch_token".to_owned(),
                "goal_get".to_owned(),
                "goal_edit".to_owned(),
                "goal_pause".to_owned(),
                "goal_resume".to_owned(),
                "goal_clear".to_owned(),
                "job_kill".to_owned(),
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
                "list_commands".to_owned(),
                "execute_command".to_owned(),
                "list_skills".to_owned(),
                "list_permission_presets".to_owned(),
                "list_agent_presets".to_owned(),
                "settings_describe".to_owned(),
                "settings_mutate".to_owned(),
            ],
        }
    }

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
            let mut req_body = serde_json::Map::new();
            for field in ["cwd", "workspaceId", "agentPreset", "sessionId"] {
                if let Some(val) = params[field].as_str().filter(|s| !s.is_empty()) {
                    req_body.insert(field.to_owned(), Value::String(val.to_owned()));
                }
            }
            let res = self.call_rpc(&ep, "session/create", json!({ "request": Value::Object(req_body) })).await?;
            let id = res["sessionId"]
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("DSH session/create returned no sessionId"))?;
            let key = SessionKey::validated(&ctx.profile, ProviderId::Dsh, id).map_err(DriverError::bad_request)?;
            self.store.replace_snapshot(SessionSnapshot::empty(key.clone()));
            if let Some(preset) = res["agentPreset"].as_str() {
                self.store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({ "agentPreset": preset }) });
            }
            let _ = self.ensure_session_follow(&ep, &key).await;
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
            let ep = self.resolve_endpoint(ctx, Some(&params)).await?;
            let mux = self.ensure_session_follow(&ep, key).await?;
            let notified = mux.snapshot_notify.notified();
            let _ = tokio::time::timeout(Duration::from_millis(500), notified).await;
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
            let ep = self.resolve_endpoint(ctx, Some(&params)).await?;
            let _ = self.ensure_session_follow(&ep, key).await;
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
            let mut req_obj = json!({
                "requestId": request_id,
                "sessionId": key.conversation_id,
                "mode": mode,
                "content": content,
            });
            if let Some(tz) = params["clientTimeZone"].as_str().filter(|s| !s.is_empty()) {
                req_obj["clientTimeZone"] = Value::String(tz.to_owned());
            }
            // The prompt receipt means inbox admission. Native follow owns turn state.
            let res = self.call_rpc(&ep, "session/prompt", json!({ "request": req_obj })).await?;
            Ok(json!({ "requestId": request_id, "result": res }))
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let ep = self.resolve_endpoint(ctx, None).await?;
            let res = self.call_rpc(&ep, "session/cancel", json!({ "request": { "sessionId": key.conversation_id } })).await?;
            self.store.apply_delta(key, SessionDelta::RunStateChanged { run_state: RunState::default() });
            Ok(json!({ "cancelled": true, "result": res }))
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
            let ep = self.resolve_endpoint(ctx, result.as_ref()).await?;
            let res_val = result.unwrap_or(Value::Null);
            if res_val["continued"].as_bool() == Some(true) {
                let call_id = res_val["callId"].as_str().unwrap_or(request_id);
                let answers = res_val["answers"].as_array().cloned().unwrap_or_default();
                let reply = self.call_rpc(&ep, "userQuestions/answer", json!({
                    "agentId": key.conversation_id, "callId": call_id, "answer": { "answers": answers }
                })).await?;
                self.store.apply_delta(key, SessionDelta::ApprovalResolved { request_id: request_id.to_owned() });
                return Ok(reply);
            }
            let mux = self.ensure_mux(&ep, &ctx.profile).await?;
            let client_id = mux.client_id.borrow().clone().ok_or_else(|| {
                DriverError::unavailable("DSH mux $events clientId not ready")
            })?;
            let outcome = if let Some(err) = error {
                json!({ "kind": "rejected", "error": { "name": "UserQuestionError", "message": err["message"].as_str().unwrap_or("declined") } })
            } else if res_val["answers"].is_array() {
                json!({ "kind": "result", "value": { "answers": res_val["answers"] } })
            } else {
                let decision = res_val["decision"].as_str().or_else(|| res_val.as_str()).unwrap_or("allowed-once");
                if decision == "next" {
                    json!({ "kind": "next" })
                } else {
                    json!({ "kind": "result", "value": decision })
                }
            };
            let reply = self.call_rpc(&ep, HOST_EVENTS_RESULT_ENDPOINT, json!({
                "clientId": client_id, "eventId": request_id, "outcome": outcome
            })).await?;
            self.store.apply_delta(key, SessionDelta::ApprovalResolved { request_id: request_id.to_owned() });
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
            let ep = self.resolve_endpoint(ctx, Some(&patch)).await?;
            let mut results = serde_json::Map::new();
            if let Some(preset) = patch["permissionPreset"].as_str().map(str::trim).filter(|s| !s.is_empty()) {
                let cmd_res = self.call_rpc(&ep, "commands/execute", json!({
                    "agentId": key.conversation_id, "line": format!("/permission {preset}"), "submittedAttachments": []
                })).await;
                let applied = match cmd_res {
                    Ok(v) if v["result"]["kind"].as_str() == Some("success") => v,
                    _ => self.call_rpc(&ep, "permissionPresets/set", json!({
                        "request": { "sessionId": key.conversation_id, "preset": preset }
                    })).await?,
                };
                results.insert("permissionPreset".into(), applied);
            }
            if let (Some(provider), Some(model)) = (
                patch["provider"].as_str().filter(|s| !s.is_empty()),
                patch["model"].as_str().filter(|s| !s.is_empty()),
            ) {
                let mut req = json!({ "sessionId": key.conversation_id, "provider": provider, "model": model });
                if let Some(eff) = patch["reasoningEffort"].as_str().filter(|s| !s.is_empty()) {
                    req["reasoningEffort"] = Value::String(eff.to_owned());
                }
                let selected = self.call_rpc(&ep, "session/selectModel", json!({ "request": req })).await?;
                results.insert("selectedModel".into(), selected);
            }
            if let Some(preset_id) = patch["agentPreset"].as_str().filter(|s| !s.is_empty()) {
                let res = self.call_rpc(&ep, "agentPresets/select", json!({
                    "agentId": key.conversation_id, "presetId": preset_id
                })).await?;
                results.insert("agentPreset".into(), res);
            }
            if let Some(mode) = patch["planMode"].as_str().or_else(|| patch["mode"].as_str()).filter(|s| !s.is_empty()) {
                let res = self.call_rpc(&ep, "commands/execute", json!({
                    "agentId": key.conversation_id, "line": format!("/mode {mode}"), "submittedAttachments": []
                })).await?;
                results.insert("mode".into(), res);
            }
            if results.is_empty() {
                return Err(DriverError::bad_request("DSH set_config requires permissionPreset, provider+model, agentPreset, or mode"));
            }
            self.store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "dshControl": patch }) });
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
            let ep = self.resolve_endpoint(ctx, Some(&params)).await?;
            let mut req = json!({ "sessionId": key.conversation_id });
            if let Some(at_seq) = params["atSeq"].as_i64() {
                req["atSeq"] = json!(at_seq);
            }
            let res = self.call_rpc(&ep, "session/fork", json!({ "request": req })).await?;
            let new_id = res["sessionId"].as_str().filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("DSH session/fork returned no sessionId"))?;
            let new_key = SessionKey::validated(&ctx.profile, ProviderId::Dsh, new_id).map_err(DriverError::bad_request)?;
            Ok(self.store.replace_snapshot(SessionSnapshot::empty(new_key)))
        })
    }

    fn delete_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let ep = self.resolve_endpoint(ctx, None).await?;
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
            let ep = self.resolve_endpoint(ctx, None).await?;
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
            let ep = self.resolve_endpoint(ctx, None).await?;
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
            let ep = self.resolve_endpoint(ctx, Some(&params)).await?;
            let client_meta = json!({ "version": "1.0.0", "locale": params["locale"].as_str().unwrap_or("zh-CN"), "timezoneOffsetSeconds": 28800 });
            match action {
                "login_launch_token" => {
                    let tok = params["token"].as_str().or(ep.launch_token.as_deref())
                        .ok_or_else(|| DriverError::bad_request("login_launch_token requires token"))?;
                    let cookie = self.exchange_launch_token(&ep, tok).await?;
                    Ok(json!({ "authenticated": true, "cookieName": cookie.split('=').next().unwrap_or("") }))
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
                "account_notifications" => self.call_rpc(&ep, "account/getNotifications", json!({ "client": client_meta })).await,
                "initialize_default_model" => match self.call_rpc(&ep, "models/initializeDefaultModel", json!({})).await {
                    Ok(v) => Ok(v),
                    Err(_) => self.call_rpc(&ep, "session/initializeDefaultModel", json!({})).await,
                },
                "set_api_key" => {
                    let key_val = params["apiKey"].as_str().map(str::trim).filter(|s| !s.is_empty())
                        .ok_or_else(|| DriverError::bad_request("set_api_key requires non-empty apiKey"))?;
                    let ref_name = params["ref"].as_str().unwrap_or("DEEPSEEK_API_KEY");
                    self.call_rpc(&ep, "credentials/set", json!({ "ref": ref_name, "value": key_val })).await
                }
                "clear_api_key" => self.call_rpc(&ep, "credentials/unset", json!({ "ref": params["ref"].as_str().unwrap_or("DEEPSEEK_API_KEY") })).await,
                "describe_credentials" => self.call_rpc(&ep, "credentials/describe", json!({ "refs": params["refs"].as_array().cloned().unwrap_or_else(|| vec![json!("DEEPSEEK_API_KEY")]) })).await,
                "list_models" => match self.call_rpc(&ep, "session/modelCatalog", json!({})).await {
                    Ok(v) => Ok(v),
                    Err(_) => self.call_rpc(&ep, "models/catalog", json!({})).await,
                },
                "action_card" => self.call_rpc(&ep, "actionCards/act", json!({
                    "agentId": key.conversation_id, "cardId": params["cardId"], "verb": params["verb"], "payload": params.get("payload").cloned().unwrap_or(Value::Null)
                })).await,
                "update_queue" => self.call_rpc(&ep, "session/updateQueue", json!({
                    "request": { "sessionId": key.conversation_id, "itemId": params["itemId"], "action": params["action"] }
                })).await,
                "goal_get" => self.call_rpc(&ep, "goals/get", json!({ "sessionId": key.conversation_id })).await,
                "goal_edit" => self.call_rpc(&ep, "goals/edit", json!({
                    "agentId": key.conversation_id, "ref": { "id": params["id"], "revision": params["revision"] }, "request": { "objective": params["objective"] }
                })).await,
                "goal_pause" => self.call_rpc(&ep, "goals/pause", json!({ "agentId": key.conversation_id, "ref": { "id": params["id"], "revision": params["revision"] } })).await,
                "goal_resume" => self.call_rpc(&ep, "goals/resume", json!({ "agentId": key.conversation_id, "ref": { "id": params["id"], "revision": params["revision"] } })).await,
                "goal_clear" => self.call_rpc(&ep, "goals/clear", json!({ "agentId": key.conversation_id, "ref": { "id": params["id"], "revision": params["revision"] } })).await,
                "job_kill" => self.call_rpc(&ep, "job/kill", json!({ "request": { "sessionId": key.conversation_id, "jobId": params["jobId"] } })).await,
                "plugins_list" => {
                    let bundles = self.call_rpc(&ep, "pluginManager/listBundles", json!({})).await?;
                    let plugins = self.call_rpc(&ep, "pluginManager/listPlugins", json!({})).await?;
                    Ok(json!({ "bundles": bundles, "plugins": plugins }))
                }
                "plugin_set_enabled" => {
                    let endpoint = if params.get("id").is_some() { "pluginManager/setPluginEnabled" } else { "pluginManager/setBundleEnabled" };
                    self.call_rpc(&ep, endpoint, params).await
                }
                "plugin_install" => self.call_rpc(&ep, "pluginManager/installBundle", params).await,
                "plugin_remove" => self.call_rpc(&ep, "pluginManager/removeBundle", json!({ "name": params["name"] })).await,
                "plugin_update" => self.call_rpc(&ep, "pluginManager/updateBundle", json!({ "name": params["name"], "version": params["version"] })).await,
                "schedules_list" => self.call_rpc(&ep, "schedule/catalog", json!({})).await,
                "schedule_create" => self.call_rpc(&ep, "schedule/create", json!({ "request": params })).await,
                "schedule_set_active" => self.call_rpc(&ep, "schedule/edit", json!({
                    "request": { "id": params["id"], "action": "update", "patch": { "active": params["active"] }, "expectedUpdatedAt": params["expectedUpdatedAt"] }
                })).await,
                "schedule_delete" => self.call_rpc(&ep, "schedule/edit", json!({
                    "request": { "id": params["id"], "action": "delete", "expectedUpdatedAt": params["expectedUpdatedAt"] }
                })).await,
                "schedule_run" => self.call_rpc(&ep, "schedule/run", json!({ "request": { "id": params["id"] } })).await,
                "schedule_history" => self.call_rpc(&ep, "schedule/history", json!({ "request": { "id": params["id"], "limit": params["limit"].as_i64().unwrap_or(15) } })).await,
                "list_commands" => self.call_rpc(&ep, "commands/list", json!({ "agentId": key.conversation_id })).await,
                "execute_command" => self.call_rpc(&ep, "commands/execute", json!({ "agentId": key.conversation_id, "line": params["line"], "submittedAttachments": [] })).await,
                "list_skills" => self.call_rpc(&ep, "skills/list", json!({ "request": { "sessionId": key.conversation_id } })).await,
                "list_permission_presets" => self.call_rpc(&ep, "permissionPresets/catalog", json!({})).await,
                "list_agent_presets" => self.call_rpc(&ep, "agentPresets/list", json!({})).await,
                "settings_describe" => self.call_rpc(&ep, "settings/describe", json!({})).await,
                "settings_mutate" => self.call_rpc(&ep, "settings/mutate", params).await,
                _ => Err(DriverError::not_implemented(format!("Unsupported DSH action '{action}'"))),
            }
        })
    }
}
