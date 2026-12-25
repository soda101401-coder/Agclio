//! AGY native capability commands.

use super::*;

impl AgyDriver {
    pub(super) async fn read_slash_definitions(&self, target: &AgyHubTarget, cascade: &str, params: &Value) -> Result<Value, DriverError> {
        let mut request = json!({"cascadeId":cascade,"enablePersonal":params["enablePersonal"].as_bool().unwrap_or(true)});
        if let Some(project) = params["projectId"].as_str().filter(|s| !s.is_empty()) {
            request["projectId"] = json!(project);
        } else if let Some(uris) = params["workspaceUris"].as_array().filter(|v| !v.is_empty()) {
            request["workspaceUris"] = json!(uris);
        } else if let Some(uri) = params["workspaceUri"].as_str().and_then(super::interactions::normalize_workspace_uri) {
            request["workspaceUris"] = json!([uri]);
        }
        self.rpc(target, "GetSlashCommands", &request, DEFAULT_RPC_TIMEOUT).await
    }
    pub(super) fn execute_native_action<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        action: &'a str,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            match action {
                "RewindUserMessage" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    self.recover_message(ctx, key, &target, &params, false).await
                }
                "RetryUserMessage" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    self.recover_message(ctx, key, &target, &params, true).await
                }
                "ContinueAfterTermination" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    self.continue_after_termination(ctx, key, &target, &params).await
                }
                "SendQueuedMessageNow" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    self.mutate_queued_message(ctx, key, &target, &params, true).await
                }
                "DeleteQueuedMessage" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    self.mutate_queued_message(ctx, key, &target, &params, false).await
                }
                "GetAvailableModels" | "get_available_models" => {
                    let target = self.resolve_catalog_target(ctx,key,&params).await?;
                    let body = json!({
                        "forceRefresh": params["forceRefresh"].as_bool().unwrap_or(false)
                    });
                    self.rpc(&target, "GetAvailableModels", &body, DEFAULT_RPC_TIMEOUT)
                        .await
                }
                "GetCascadeModelConfigs" | "get_cascade_model_configs" => {
                    let target = self.resolve_catalog_target(ctx,key,&params).await?;
                    let body = json!({
                        "metadata": params.get("metadata").cloned().unwrap_or_else(|| json!({})),
                        "filter": params["filter"].as_bool().unwrap_or(true)
                    });
                    self.rpc(
                        &target,
                        "GetCascadeModelConfigs",
                        &body,
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                }
                "RetrieveUserQuotaSummary" | "retrieve_user_quota_summary" => {
                    let target = self.resolve_catalog_target(ctx,key,&params).await?;
                    let body = json!({
                        "forceRefresh": params["forceRefresh"].as_bool().unwrap_or(false)
                    });
                    self.rpc(
                        &target,
                        "RetrieveUserQuotaSummary",
                        &body,
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                }
                "GetUserStatus" | "get_user_status" => {
                    let target = self.resolve_catalog_target(ctx,key,&params).await?;
                    let body = json!({
                        "metadata": params.get("metadata").cloned().unwrap_or_else(|| json!({}))
                    });
                    self.rpc(&target, "GetUserStatus", &body, DEFAULT_RPC_TIMEOUT)
                        .await
                }
                "GetSlashCommands" | "get_slash_commands" => {
                    let draft = key.conversation_id == "provider-defaults";
                    let scoped = if draft && ctx.runtime_selection().is_some() {
                        self.ready_catalog_context(ctx).await?
                    } else { ctx.clone() };
                    let target = if draft && scoped.runtime_selection().is_none() && params["runtimeId"].is_null() {
                        self.resolve_target(&scoped, &params).await?
                    } else if draft { self.resolve_catalog_target(&scoped, key, &params).await? }
                    else { self.resolve_session_target(&scoped, key, &params, false).await? };
                    let mut result = self.read_slash_definitions(&target,
                        if draft { "" } else { &key.conversation_id }, &params).await?;
                    if !result.is_object() { return Err(DriverError::unavailable("Invalid AGY slash catalog")); }
                    result["catalog"] = json!(super::interactions::project_slash_catalog(&result));
                    Ok(result)
                }
                "GetTrajectoryFileDiffs" | "get_trajectory_file_diffs" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    let mut req = Map::new();
                    req.insert("conversationId".to_owned(), json!(key.conversation_id));
                    if let Some(uris) = params["fileUris"].as_array().filter(|a| !a.is_empty()) {
                        req.insert("fileUris".to_owned(), Value::Array(uris.clone()));
                    }
                    self.rpc(
                        &target,
                        "GetTrajectoryFileDiffs",
                        &Value::Object(req),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                }
                "SendAllQueuedMessages" | "send_all_queued_messages" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    let mut cfg = self.session_config(key);
                    cfg.merge_patch(&params);
                    let body = json!({
                        "cascadeId": key.conversation_id,
                        "cascadeConfig": cfg.to_proto_json()
                    });
                    self.rpc(&target, "SendAllQueuedMessages", &body, DEFAULT_RPC_TIMEOUT)
                        .await
                }
                "DeleteAgentMessage" | "delete_agent_message" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    let msg_id = params["messageId"]
                        .as_str()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .ok_or_else(|| {
                            DriverError::bad_request("DeleteAgentMessage requires messageId")
                        })?;
                    let body = json!({
                        "messageId": msg_id,
                        "recipient": params["recipient"]
                            .as_str()
                            .filter(|s| !s.is_empty())
                            .unwrap_or(&key.conversation_id)
                    });
                    self.rpc(&target, "DeleteAgentMessage", &body, DEFAULT_RPC_TIMEOUT)
                        .await
                }
                "GetMcpServerStates" | "get_mcp_server_states" => {
                    let target = self.resolve_catalog_target(ctx,key,&params).await?;
                    self.rpc(
                        &target,
                        "GetMcpServerStates",
                        &json!({}),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                }
                "ToggleMcpServer" | "toggle_mcp_server" => {
                    let target = self.resolve_catalog_target(ctx,key,&params).await?;
                    let name = params["serverName"]
                        .as_str()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .ok_or_else(|| {
                            DriverError::bad_request("ToggleMcpServer requires serverName")
                        })?;
                    let enabled = params["enabled"].as_bool().ok_or_else(|| {
                        DriverError::bad_request("ToggleMcpServer requires enabled")
                    })?;
                    let body = json!({ "serverName": name, "enabled": enabled });
                    self.rpc(&target, "ToggleMcpServer", &body, DEFAULT_RPC_TIMEOUT)
                        .await
                }
                "RefreshMcpServers" | "refresh_mcp_servers" => {
                    let target = self.resolve_catalog_target(ctx,key,&params).await?;
                    let mut req = Map::new();
                    if let Some(shallow) = params["shallow"].as_bool() {
                        req.insert("shallow".to_owned(), json!(shallow));
                    }
                    if let Some(name) = params["serverName"].as_str().filter(|s| !s.is_empty()) {
                        req.insert("serverName".to_owned(), json!(name));
                    }
                    self.rpc(
                        &target,
                        "RefreshMcpServers",
                        &Value::Object(req),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                }
                "CompleteMcpOAuth" | "complete_mcp_oauth" => {
                    let target = self.resolve_catalog_target(ctx,key,&params).await?;
                    let name = params["serverName"]
                        .as_str()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .ok_or_else(|| {
                            DriverError::bad_request("CompleteMcpOAuth requires serverName")
                        })?;
                    let code = params["authorizationCode"]
                        .as_str()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .ok_or_else(|| {
                            DriverError::bad_request("CompleteMcpOAuth requires authorizationCode")
                        })?;
                    let body = json!({
                        "serverName": name,
                        "authorizationCode": code
                    });
                    self.rpc(&target, "CompleteMcpOAuth", &body, DEFAULT_RPC_TIMEOUT)
                        .await
                }
                "ListTerminals" | "list_terminals" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    let mut req = Map::new();
                    req.insert("conversationId".to_owned(), json!(key.conversation_id));
                    if let Some(pid) = params["projectId"].as_str().filter(|s| !s.is_empty()) {
                        req.insert("projectId".to_owned(), json!(pid));
                    }
                    if let Some(uri) = params["workspaceUri"].as_str().filter(|s| !s.is_empty()) {
                        req.insert("workspaceUri".to_owned(), json!(uri));
                    }
                    self.rpc(
                        &target,
                        "ListTerminals",
                        &Value::Object(req),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                }
                "CloseTerminal" | "close_terminal" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    let terminal_id = params["terminalId"]
                        .as_str()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .ok_or_else(|| {
                            DriverError::bad_request("CloseTerminal requires terminalId")
                        })?;
                    let body = json!({
                        "terminalId": terminal_id,
                        "force": params["force"].as_bool().unwrap_or(false)
                    });
                    self.rpc(&target, "CloseTerminal", &body, DEFAULT_RPC_TIMEOUT)
                        .await
                }
                "CancelCascadeSteps" | "cancel_cascade_steps" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    let indices: Vec<u32> = params["stepIndices"]
                        .as_array()
                        .into_iter()
                        .flatten()
                        .filter_map(|v| v.as_u64().and_then(|n| u32::try_from(n).ok()))
                        .collect();
                    if indices.is_empty() {
                        return Err(DriverError::bad_request(
                            "CancelCascadeSteps requires non-empty stepIndices",
                        ));
                    }
                    let body = json!({
                        "cascadeId": key.conversation_id,
                        "stepIndices": indices
                    });
                    self.rpc(&target, "CancelCascadeSteps", &body, DEFAULT_RPC_TIMEOUT)
                        .await
                }
                "ResolveOutstandingSteps" | "resolve_outstanding_steps" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    self.rpc(
                        &target,
                        "ResolveOutstandingSteps",
                        &json!({ "cascadeId": key.conversation_id }),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                }
                "UpdateConversationAnnotations" | "pin" | "mark_unread" => {
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    let Some((ann, merge)) = extract_annotations_patch(&params) else {
                        return Err(DriverError::bad_request(
                            "UpdateConversationAnnotations requires annotation fields",
                        ));
                    };
                    self.update_annotations(&target, key, &ann, merge).await
                }
                other => Err(DriverError::not_implemented(format!(
                    "Unsupported AGY native action '{other}'"
                ))),
            }
        })
    }
}
