//! AGY native capability commands.

use super::*;

#[path = "agy_mcp_actions.rs"]
mod mcp_actions;
#[path = "agy_plugin_actions.rs"]
mod plugin_actions;
#[path = "agy_cloud_actions.rs"]
mod cloud_actions;
#[path = "agy_terminals.rs"]
mod terminals;


// This is the former APP 30-second directory receipt, now owned by the
// native driver. Keep only one observation, just as the prior UI projection.
#[derive(Clone, PartialEq)]
struct SlashCatalogOwner {
    key: SessionKey,
    runtime: String,
    generation: u64,
    base_url: String,
    account: String,
    auth_observed: i64,
    request: Value,
}

#[derive(Default)]
pub(super) struct SlashCatalogReceipt {
    revision: u64,
    receipt: Option<(SlashCatalogOwner, std::time::Instant, Value)>,
}
impl SlashCatalogReceipt {
    fn read(&self, owner: &SlashCatalogOwner, now: std::time::Instant) -> Option<Value> {
        self.receipt.as_ref().filter(|(key, at, _)| key == owner &&
            now.saturating_duration_since(*at) < Duration::from_secs(30)).map(|(_, _, value)| value.clone())
    }
    fn begin(&mut self) -> u64 {
        self.revision = self.revision.wrapping_add(1);
        self.receipt = None;
        self.revision
    }
    fn publish(&mut self, revision: u64, owner: SlashCatalogOwner, now: std::time::Instant, result: Value) {
        if self.revision == revision { self.receipt = Some((owner, now, result)); }
    }
}

impl AgyDriver {
    async fn read_receipt(
        &self, target: &AgyHubTarget, method: &str, body: &Value, timeout: Duration,
    ) -> Result<Value, DriverError> {
        agy_hub_rpc::unary_rpc_with_body(&target.base_url, target.framed_header.clone(),
            &target.csrf, method, body, timeout).await.map_err(map_rpc_error)
    }

    fn slash_request(cascade: &str, params: &Value) -> Value {
        let mut request = json!({"cascadeId":cascade,"enablePersonal":params["enablePersonal"].as_bool().unwrap_or(true)});
        if let Some(project) = params["projectId"].as_str().filter(|s| !s.is_empty()) {
            request["projectId"] = json!(project);
        } else if let Some(uris) = params["workspaceUris"].as_array().filter(|v| !v.is_empty()) {
            request["workspaceUris"] = json!(uris);
        } else if let Some(uri) = params["workspaceUri"].as_str().and_then(super::interactions::normalize_workspace_uri) {
            request["workspaceUris"] = json!([uri]);
        }
        request
    }

    pub(super) async fn read_slash_definitions(&self, target: &AgyHubTarget, cascade: &str, params: &Value) -> Result<Value, DriverError> {
        // Execution continues to verify the live native command contract;
        // a displayed catalog is not authorization to execute a stale command.
        self.rpc(target, "GetSlashCommands", &Self::slash_request(cascade, params), DEFAULT_RPC_TIMEOUT).await
    }
    fn slash_owner(&self, key: &SessionKey, target: &AgyHubTarget, request: &Value) -> Option<SlashCatalogOwner> {
        let (runtime, generation) = target.runtime_binding.as_ref()?;
        let mut status = self.auth_catalog.as_ref()?.get_for_runtime(&key.profile, ProviderId::Agy, Some(runtime))?;
        if status.phase != crate::session_runtime::auth_catalog::AuthPhase::SignedIn { return None; }
        status.sync_canonical_meta();
        let meta = status.canonical_meta.as_ref()?;
        if meta.generation.as_deref()? != generation.to_string().as_str() { return None; }
        let account = meta.account_id.as_ref().or(status.email.as_ref())?.trim();
        if account.is_empty() { return None; }
        Some(SlashCatalogOwner { key: key.clone(), runtime: runtime.clone(), generation: *generation,
            base_url: target.base_url.clone(), account: account.to_owned(), auth_observed: status.updated_at_ms,
            request: request.clone() })
    }

    async fn confirm_read_owner(&self, ctx: &DriverContext, original: &AgyHubTarget) -> Result<(), DriverError> {
        let (runtime, generation) = original.runtime_binding.as_ref()
            .ok_or_else(|| DriverError::unavailable("AGY read has no runtime owner"))?;
        let live = self.resolve_target(ctx, &json!({"runtimeId":runtime,"generation":generation})).await?;
        if live.runtime_binding != original.runtime_binding || live.base_url != original.base_url ||
            live.csrf != original.csrf || live.framed_header != original.framed_header {
            return Err(DriverError::conflict("AGY Hub changed during read"));
        }
        Ok(())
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
                "cloud_extensions" => {
                    if key.profile != ctx.profile {
                        return Err(DriverError::conflict("AGY cloud profile changed"));
                    }
                    crate::services::agy_extras::cloud_extensions::execute(
                        &ctx.profile, ctx.runtime_selection(), params).await
                }
                "AskSideQuestion" | crate::session_runtime::drivers::side_question::ACTION => self.ask_side_question(ctx, key, &params).await,
                "WarmUpEnvironment" | "FetchSandboxPort" => self.cloud_session_action(ctx, key, action, &params).await,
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
                    let request = Self::slash_request(if draft { "" } else { &key.conversation_id }, &params);
                    // A remote/anonymous native owner is deliberately never cached.
                    let owner = self.slash_owner(key, &target, &request);
                    let (revision, cached) = {
                        let mut cache = self.slash_catalog.lock().unwrap_or_else(|e| e.into_inner());
                        let cached = if params["forceRefresh"] == true { None } else {
                            owner.as_ref().and_then(|scope| cache.read(scope, std::time::Instant::now()))
                        };
                        let revision = if cached.is_none() { cache.begin() } else { cache.revision };
                        (revision, cached)
                    };
                    if let Some(result) = cached {
                        self.confirm_read_owner(&scoped, &target).await?;
                        if self.slash_owner(key, &target, &request) != owner {
                            return Err(DriverError::conflict("AGY account changed during slash catalog read"));
                        }
                        return Ok(result);
                    }
                    let mut result = self.rpc(&target, "GetSlashCommands", &request, DEFAULT_RPC_TIMEOUT).await?;
                    if !result.is_object() { return Err(DriverError::unavailable("Invalid AGY slash catalog")); }
                    if target.runtime_binding.is_some() { self.confirm_read_owner(&scoped, &target).await?; }
                    if self.slash_owner(key, &target, &request) != owner {
                        return Err(DriverError::conflict("AGY account changed during slash catalog read"));
                    }
                    result["catalog"] = json!(super::interactions::project_slash_catalog(&result));
                    if let Some(owner) = owner {
                        self.slash_catalog.lock().unwrap_or_else(|e| e.into_inner()).publish(
                            revision, owner, std::time::Instant::now(), result.clone());
                    }
                    Ok(result)
                }
                "GetTrajectoryFileDiffs" | "get_trajectory_file_diffs" => {
                    if key.profile != ctx.profile {
                        return Err(DriverError::conflict("AGY session belongs to another profile"));
                    }
                    let target = self.resolve_session_target(ctx,key,&params,false).await?;
                    let mut req = Map::new();
                    req.insert("conversationId".to_owned(), json!(key.conversation_id));
                    if let Some(uris) = params["fileUris"].as_array().filter(|a| !a.is_empty()) {
                        req.insert("fileUris".to_owned(), Value::Array(uris.clone()));
                    }
                    let diffs_request = Value::Object(req);
                    if params["includeTurnMetadata"].as_bool() != Some(true) {
                        return self.rpc(&target, "GetTrajectoryFileDiffs", &diffs_request, DEFAULT_RPC_TIMEOUT).await;
                    }
                    let steps_request = json!({"cascadeId":key.conversation_id,"stepOffset":0});
                    let (diffs, steps) = tokio::join!(
                        self.read_receipt(&target, "GetTrajectoryFileDiffs", &diffs_request, DEFAULT_RPC_TIMEOUT),
                        // Turn grouping is secondary; never hold up a usable file receipt for too long.
                        self.read_receipt(&target, "GetCascadeTrajectorySteps", &steps_request, Duration::from_secs(8)),
                    );
                    self.confirm_read_owner(ctx, &target).await?;
                    project_review(diffs?, steps.ok())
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
                "GetMcpServerTemplates" | "GetRemoteControlInfo" => {
                    if key.conversation_id != "provider-defaults" || key.profile != ctx.profile {
                        return Err(DriverError::bad_request("AGY discovery requires the selected provider profile"));
                    }
                    let catalog = action == "GetMcpServerTemplates";
                    let target = if ctx.runtime_selection().is_some() {
                        let scoped = if catalog { self.ready_catalog_context(ctx).await? } else { ctx.clone() };
                        self.resolve_catalog_target(&scoped, key, &params).await?
                    } else {
                        // Desktop/remote single-Hub route. The resolver refuses ambiguity.
                        self.resolve_target(ctx, &params).await?
                    };
                    let result = self.read_receipt(&target, action, &json!({}), DEFAULT_RPC_TIMEOUT).await?;
                    self.confirm_read_owner(ctx, &target).await?;
                    if catalog { project_mcp_templates(result) } else { project_remote_control(result) }
                }
                "GetAvailableCascadePlugins" | "GetAllPlugins" | "GetBuildWithGooglePlugins" |
                "GetAllSkills" | "DownloadBuildWithGooglePlugin" | "DeletePlugin" =>
                    plugin_actions::execute(self,ctx,key,action,params).await,
                "GetMcpServerStates" | "get_mcp_server_states" |
                "ToggleMcpServer" | "toggle_mcp_server" |
                "RefreshMcpServers" | "refresh_mcp_servers" =>
                    mcp_actions::execute(self, ctx, key, action, params).await,
                "PrepareMcpOAuth" => mcp_actions::execute(self,ctx,key,action,params).await,
                "CompleteMcpOAuth" | "complete_mcp_oauth" if params.get("expectedAuthUrl").is_some() =>
                    mcp_actions::execute(self,ctx,key,action,params).await,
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
                    let result = self.read_receipt(&target, "ListTerminals", &Value::Object(req), DEFAULT_RPC_TIMEOUT).await?;
                    self.confirm_read_owner(ctx, &target).await?;
                    let inventory = terminals::project(&result, &key.conversation_id)?;
                    let mut receipt = result;
                    receipt["inventory"] = inventory;
                    Ok(receipt)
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
                    // The UI supplies the actual listed terminal identity. A native caller
                    // using the existing action without a snapshot retains its original contract.
                    if let Some(expected) = params.get("expectedTerminal") {
                        let request = json!({"conversationId":key.conversation_id});
                        let before = self.read_receipt(&target, "ListTerminals", &request, DEFAULT_RPC_TIMEOUT).await?;
                        terminals::validate_close(&before, &key.conversation_id, terminal_id, expected)?;
                        self.confirm_read_owner(ctx, &target).await?;
                        self.resolve_session_target(ctx,key,&params,false).await?;
                        self.rpc(&target, "CloseTerminal", &body, DEFAULT_RPC_TIMEOUT).await?;
                        let after = self.read_receipt(&target, "ListTerminals", &request, DEFAULT_RPC_TIMEOUT).await?;
                        self.confirm_read_owner(ctx, &target).await?;
                        self.resolve_session_target(ctx,key,&params,false).await?;
                        return Ok(json!({"inventory":terminals::project(&after,&key.conversation_id)?,
                            "stillListed":terminals::still_listed(&after,terminal_id)?}));
                    }
                    self.rpc(&target, "CloseTerminal", &body, DEFAULT_RPC_TIMEOUT).await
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

// These projections are read-only. They must not publish raw trajectory data,
// configured environment secret values, or remote companion identity.
fn repeated<'a>(object: &'a Value, field: &str) -> Option<&'a [Value]> {
    match object.as_object()?.get(field) {
        None => Some(&[]), // protobuf JSON omits empty repeated fields
        Some(value) => value.as_array().map(Vec::as_slice),
    }
}

fn text(value: &Value) -> &str { value.as_str().unwrap_or_default() }
fn clipped(value: &Value, limit: usize) -> String { text(value).chars().take(limit).collect() }

fn project_review(diffs: Value, steps: Option<Value>) -> Result<Value, DriverError> {
    use std::collections::{HashMap, HashSet};
    let items = repeated(&diffs, "diffs").ok_or_else(|| DriverError::unavailable("Invalid AGY diff receipt"))?;
    let missing = repeated(&diffs, "unavailableUris").ok_or_else(|| DriverError::unavailable("Invalid AGY diff receipt"))?;
    let mut counts = HashMap::new();
    for diff in items.iter().filter(|d| d["isNoop"].as_bool() != Some(true)) {
        *counts.entry(text(&diff["uri"])).or_insert(0u32) += 1;
    }
    let mut remaining: usize = 384 * 1024;
    let mut omitted = 0;
    let kept: Vec<_> = items.iter().filter(|d| d["isNoop"].as_bool() != Some(true)).filter_map(|d| {
        let uri = text(&d["uri"]);
        let before = text(&d["originalContent"]);
        let after = text(&d["modifiedContent"]);
        let bytes = before.len().saturating_add(after.len());
        if uri.trim().is_empty() || uri.len() > 4096 || counts[uri] != 1 || bytes > (64 * 1024).min(remaining)
            || before == after || before.contains('\0') || after.contains('\0') {
            omitted += 1;
            return None;
        }
        remaining -= bytes;
        Some(json!({"uri":uri,"originalContent":before,"modifiedContent":after}))
    }).collect();
    let mut seen = HashSet::new();
    let missing: Vec<_> = missing.iter().filter_map(Value::as_str)
        .filter(|uri| !uri.is_empty() && uri.len() <= 4096 && seen.insert(*uri)).take(100).collect();
    let complete_steps = steps.as_ref().and_then(|v| repeated(v, "steps"))
        .filter(|items| items.len() <= 10_000);
    let (steps, complete) = complete_steps.map_or((Vec::new(), false), project_review_steps);
    Ok(json!({"diffs":kept,"unavailableUris":missing,"omitted":omitted,
        "reviewSteps":steps,"turnMetadataAvailable":complete}))
}

fn project_review_steps(steps: &[Value]) -> (Vec<Value>, bool) {
    let mut output = Vec::new();
    let mut remaining: usize = 192 * 1024;
    for step in steps {
        let input = &step["userInput"];
        let row = if input.is_object() || text(&step["type"]) == "CORTEX_STEP_TYPE_USER_INPUT" {
            let items = repeated(input, "items").unwrap_or_default();
            let words: String = items.iter().flat_map(|i| text(&i["text"]).chars()).take(4096).collect();
            let raw = [words.as_str(), text(&input["query"]), text(&input["userResponse"])]
                .into_iter().find(|s| !s.trim().is_empty()).unwrap_or_default();
            let line = raw.lines().find(|s| !s.trim().is_empty()).unwrap_or_default().trim();
            let prompt = if line.chars().count() <= 64 { line.to_owned() } else {
                let mut short: String = line.chars().take(63).collect();
                short.push('…');
                short
            };
            json!({"isUserInput":true,"prompt":prompt})
        } else {
            let spec = &step["codeAction"]["actionSpec"];
            let mut paths = Vec::new();
            for source in [&spec["command"]["file"], &spec["createFile"]["path"], &spec["deleteFile"]["path"], &spec["sed"]["path"]] {
                paths.extend([text(&source["absoluteUri"]), text(&source["absolutePathMigrateMeToUri"])]);
            }
            paths.extend([text(&step["writeToFile"]["targetFileUri"]), text(&step["fileChange"]["absolutePathUri"]),
                text(&step["move"]["srcAbsolutePathUri"]), text(&step["move"]["dstAbsolutePathUri"])]);
            paths.retain(|p| !p.trim().is_empty() && p.len() <= 4096);
            if paths.is_empty() { continue; }
            json!({"touchedPaths":paths})
        };
        let bytes = row.to_string().len();
        if bytes > remaining { return (Vec::new(), false); }
        remaining -= bytes;
        output.push(row);
    }
    (output, true)
}

fn project_mcp_templates(value: Value) -> Result<Value, DriverError> {
    use std::collections::HashMap;
    let items = repeated(&value, "templates").ok_or_else(|| DriverError::unavailable("Invalid AGY MCP catalog receipt"))?;
    let mut counts = HashMap::new();
    for item in items { *counts.entry(text(&item["id"])).or_insert(0u32) += 1; }
    let mut remaining: usize = 512 * 1024;
    let templates: Vec<_> = items.iter().filter_map(|item| {
        let id = text(&item["id"]);
        if id.trim().is_empty() || id.len() > 256 || counts[id] != 1 { return None; }
        let variants: Vec<_> = item["commands"].as_object().into_iter().flatten().take(16).map(|(platform, command)| {
            let body = &command["template"];
            let args: Vec<_> = repeated(body, "args").unwrap_or_default().iter().take(64).map(|a| clipped(a, 512)).collect();
            let mut keys: Vec<_> = body["env"].as_object().into_iter().flatten()
                .map(|(key, _)| key).filter(|key| key.len() <= 256).take(64).collect();
            keys.sort_unstable();
            let variables: Vec<_> = repeated(command, "variables").unwrap_or_default().iter().take(64).map(|v|
                json!({"name":clipped(&v["name"],256),"title":clipped(&v["title"],256),"description":clipped(&v["description"],1000)})).collect();
            json!({"platform":platform.chars().take(100).collect::<String>(), "executable":clipped(&body["command"],512),
                "arguments":args, "environmentKeys":keys, "variables":variables})
        }).collect();
        let link = text(&item["link"]);
        let documentation = (link.len() <= 2048).then(|| reqwest::Url::parse(link).ok()).flatten()
            .filter(|u| u.scheme() == "https" && u.username().is_empty() && u.password().is_none()
                && u.query().is_none() && u.fragment().is_none()).map(|u| u.to_string());
        let title = clipped(&item["title"],256);
        let entry = json!({"id":id,"title":if title.trim().is_empty() {id} else {title.as_str()},
            "description":clipped(&item["description"],4000),"documentation":documentation,"variants":variants});
        let bytes = entry.to_string().len();
        if bytes > remaining { return None; }
        remaining -= bytes;
        Some(entry)
    }).take(200).collect();
    Ok(json!({"omitted":items.len() - templates.len(),"templates":templates}))
}

fn project_remote_control(raw: Value) -> Result<Value, DriverError> {
    let response = raw.as_object().ok_or_else(|| DriverError::unavailable("Invalid AGY Remote Control receipt"))?;
    let enabled = match response.get("enabled") {
        None => false, // protobuf JSON omits false
        Some(value) => value.as_bool().ok_or_else(|| DriverError::unavailable("Invalid AGY Remote Control state"))?,
    };
    Ok(json!({"enabled":enabled,"hasInstance":!text(&raw["instanceId"]).trim().is_empty()}))
}


#[cfg(test)]
mod slash_catalog_receipt_tests {
    use super::*;
    #[test]
    fn freshness_and_scope_do_not_reuse_another_account_or_workspace() {
        let owner = SlashCatalogOwner {
            key: SessionKey { profile: "work".into(), provider: ProviderId::Agy, conversation_id: "room".into() },
            runtime: "native".into(), generation: 1, base_url: "http://fixture".into(),
            account: "one".into(), auth_observed: 10, request: json!({"workspaceUris":["file:///a"]}),
        };
        let now = std::time::Instant::now();
        let mut receipt = SlashCatalogReceipt::default();
        let revision = receipt.begin();
        receipt.publish(revision, owner.clone(), now, json!({"catalog":[]}));
        assert_eq!(receipt.read(&owner, now + Duration::from_secs(29)), Some(json!({"catalog":[]})));
        assert_eq!(receipt.read(&owner, now + Duration::from_secs(30)), None);
        let mut foreign = owner.clone();
        foreign.account = "two".into();
        assert!(receipt.read(&foreign, now).is_none());
        foreign = owner.clone(); foreign.generation += 1;
        assert!(receipt.read(&foreign, now).is_none());
        foreign = owner.clone(); foreign.request = json!({"workspaceUris":["file:///b"]});
        assert!(receipt.read(&foreign, now).is_none());
        foreign = owner.clone(); foreign.auth_observed += 1;
        assert!(receipt.read(&foreign, now).is_none());
        let refresh_revision = receipt.begin();
        assert!(receipt.read(&owner, now).is_none());
        receipt.publish(revision, owner.clone(), now, json!({"catalog":["stale"]}));
        assert!(receipt.read(&owner, now).is_none());
        receipt.publish(refresh_revision, owner.clone(), now, json!({"catalog":["fresh"]}));
        assert_eq!(receipt.read(&owner, now), Some(json!({"catalog":["fresh"]})));
    }
}
