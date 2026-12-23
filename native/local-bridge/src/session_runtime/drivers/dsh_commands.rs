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
            let fallback = json!({ "model": model, "reasoningEffort": effort });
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
            self.record_session_owner(&key, &ep, None).await?;
            if let Some(preset) = res["agentPreset"].as_str() {
                self.store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({ "agentPreset": preset }) });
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
                let selected = self.call_rpc(&ep, "session/selectModel", json!({ "request": selection })).await?;
                validate_selected_model(&selected)?;
            }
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
            let wake = owned_runtime.as_deref().zip(ctx.instance_id.as_deref())
                .is_some_and(|(owner, requested)| owner == requested);
            let ep = self.resolve_session_endpoint(ctx, key, Some(&params), wake).await?;
            self.ensure_session_follow(&ep, key).await?;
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
            if res["accepted"].as_bool() != Some(true) {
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
            let res = self.call_rpc(&ep, "session/cancel", json!({ "request": { "sessionId": key.conversation_id } })).await?;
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
            if result["continued"].as_bool() == Some(true) {
                let call_id = result["callId"].as_str().filter(|id| *id == request_id)
                    .ok_or_else(|| DriverError::bad_request("DSH continued question requires its native callId"))?;
                if error.is_some() || !result["answers"].is_array() {
                    return Err(DriverError::bad_request("DSH continued question requires structured answers"));
                }
                let reply = self.call_rpc(&ep, "userQuestions/answer", json!({
                    "agentId": key.conversation_id, "callId": call_id, "answer": { "answers": result["answers"] }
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
            let _commit = self.owner_commit.lock().unwrap_or_else(|e| e.into_inner());
            if session_owner(&self.store, key).as_ref() == Some(&ep.owner) {
                self.store.apply_delta(key, SessionDelta::ApprovalResolved { request_id: request_id.to_owned() });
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
                if applied["currentValue"].as_str().filter(|value| !value.is_empty()).is_none() {
                    return Err(DriverError::internal("DSH permission result did not report its effective preset"));
                }
                results.insert("permissionPreset".into(), applied);
            }
            if let Some(mut selection) = selection {
                selection["sessionId"] = json!(key.conversation_id);
                let selected = self.call_rpc(&ep, "session/selectModel", json!({ "request": selection })).await?;
                validate_selected_model(&selected)?;
                results.insert("selectedModel".into(), selected);
            }
            if let Some(preset_id) = patch["agentPreset"].as_str().filter(|s| !s.is_empty()) {
                let res = self.call_rpc(&ep, "agentPresets/select", json!({
                    "agentId": key.conversation_id, "agentPreset": preset_id
                })).await?;
                if res.as_str().filter(|value| !value.is_empty()).is_none() {
                    return Err(DriverError::internal("DSH did not report its effective Agent preset"));
                }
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
            let session_action = matches!(action, "action_card" | "update_queue" | "goal_get" | "goal_edit" |
                "goal_pause" | "goal_resume" | "goal_clear" | "job_kill" | "list_commands" | "execute_command" | "list_skills" |
                "fork_edit_message" | "regenerate_message");
            let ep = if session_action || session_owner(&self.store, key).is_some() {
                let ep = self.resolve_session_endpoint(ctx, key, Some(&params), false).await?;
                if session_action { self.ensure_session_follow(&ep, key).await?; }
                ep
            } else {
                self.resolve_endpoint(ctx, Some(&params)).await?
            };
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
                        .map(|_| Value::Null)
                        .map_err(|error| private_dsh_failure(error, "DSH could not save the credential"))
                }
                "clear_api_key" => self.call_rpc(&ep, "credentials/unset", json!({ "ref": params["ref"].as_str().unwrap_or("DEEPSEEK_API_KEY") })).await.map(|_| Value::Null),
                "describe_credentials" => self.call_rpc(&ep, "credentials/describe", json!({ "refs": params["refs"].as_array().cloned().unwrap_or_else(|| vec![json!("DEEPSEEK_API_KEY")]) })).await,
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
                    self.call_rpc(&ep, "schedule/edit", json!({ "request": request })).await
                }
                "schedule_run" => {
                    let receipt = self.call_rpc(&ep, "schedule/run", json!({ "request": { "id": params["id"] } })).await?;
                    if receipt["id"] != params["id"] || receipt.get("code").is_some() {
                        return Err(DriverError::conflict("DSH did not confirm the scheduled run"));
                    }
                    Ok(receipt)
                }
                "schedules_delete_inactive" => self.call_rpc(&ep, "schedule/deleteInactive", json!({})).await,
                "schedule_history" => self.call_rpc(&ep, "schedule/history", json!({ "request": { "id": params["id"], "limit": params["limit"].as_i64().unwrap_or(15) } })).await,
                "list_commands" => self.call_rpc(&ep, "commands/list", json!({ "agentId": key.conversation_id })).await,
                "execute_command" => self.call_rpc(&ep, "commands/execute", json!({ "agentId": key.conversation_id, "line": params["line"], "submittedAttachments": [] })).await,
                "list_skills" => self.call_rpc(&ep, "skills/list", json!({ "request": { "sessionId": key.conversation_id } })).await,
                "list_permission_presets" => self.call_rpc(&ep, "permissionPresets/catalog", json!({})).await,
                "list_agent_presets" => self.call_rpc(&ep, "agentPresets/list", json!({})).await,
                "settings_describe" => self.call_rpc(&ep, "settings/describe", json!({})).await,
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
                "list_providers" => self.call_rpc(&ep, "llm/listProviders", json!({})).await,
                "list_configurable_providers" => self.call_rpc(&ep, "llm/listConfigurableProviders", json!({})).await,
                "discover_provider_models" => {
                    let has_unsaved_key = params["request"]["apiKey"].as_str().is_some_and(|key| !key.is_empty());
                    self.call_rpc(&ep, "llm/discoverModels", params).await.map_err(|error| {
                        if has_unsaved_key { private_dsh_failure(error, "DSH could not discover models with the supplied credential") }
                        else { error }
                    })
                }
                _ => Err(DriverError::not_implemented(format!("Unsupported DSH action '{action}'"))),
            }
        })
    }
}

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
    if provider.is_none() && model.is_none() && effort.is_none() {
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

fn approval_outcome(pending: &ApprovalItem, result: &Value, error: Option<&Value>) -> Result<Value, DriverError> {
    let decision = result["decision"].as_str().or_else(|| result.as_str());
    match pending.payload["event"].as_str() {
        Some("approval/request") => match (decision, error) {
            (_, Some(_)) => Ok(json!({ "kind": "result", "value": "rejected" })),
            (Some("next"), None) => Ok(json!({ "kind": "next" })),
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
            if result["answers"].is_array() {
                return Ok(json!({ "kind": "result", "value": { "answers": result["answers"] } }));
            }
            Err(DriverError::bad_request("DSH question requires structured answers"))
        }
        _ => Err(DriverError::conflict("DSH interaction was not observed on a native event stream")),
    }
}
