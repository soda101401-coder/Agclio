//! Paseo agent operations on the owned daemon's native WebSocket.
#[path = "paseo_connection.rs"]
pub(crate) mod connection;
#[path = "paseo_workspace.rs"]
mod workspace;

use crate::{
    protocols::paseo::{self, PaseoAgentSettings, PaseoRequestSpec},
    services::paseo_connection::PaseoConnectionManager,
    session_runtime::{
        driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
        store::SessionStore,
        types::{
            ApprovalItem, ProviderId, RunPhase, RunState, SessionAttachment, SessionDelta, SessionKey,
            SessionMessage, SessionSnapshot, SessionSummary, now_ms,
        },
    },
};
use connection::{Connection, REQUEST_TIMEOUT};
use serde_json::{Value, json};
use std::{
    collections::{BTreeMap, HashMap, HashSet},
    sync::Arc,
    time::Duration,
};
use tokio::sync::Mutex;
use workspace::workspace_target;

type Connections = HashMap<(String, String, Option<SessionKey>), Arc<Connection>>;

pub struct PaseoDriver {
    manager: PaseoConnectionManager,
    store: SessionStore,
    connections: Arc<Mutex<Connections>>,
}

impl PaseoDriver {
    pub(crate) fn with_manager(manager: PaseoConnectionManager, store: SessionStore) -> Self {
        let connections: Arc<Mutex<Connections>> = Arc::default();
        let evict_target = connections.clone();
        manager.register_evict_hook(Arc::new(move || {
            if let Ok(mut guard) = evict_target.try_lock() {
                guard.clear();
            } else {
                let target = evict_target.clone();
                tokio::spawn(async move {
                    target.lock().await.clear();
                });
            }
        }));
        Self {
            manager,
            store,
            connections,
        }
    }

    async fn connection(
        &self,
        ctx: &DriverContext,
        key: Option<&SessionKey>,
    ) -> Result<Arc<Connection>, DriverError> {
        let endpoint = self
            .manager
            .resolve_endpoint(ctx.instance_id.as_deref())
            .await
            .map_err(|err| DriverError::unavailable(err.to_string()))?;
        let slot = (
            ctx.profile.clone(),
            endpoint.runtime_id.clone(),
            key.cloned(),
        );
        let mut connections = self.connections.lock().await;
        connections.retain(|_, conn| conn.live());
        if let Some(conn) = connections
            .get(&slot)
            .filter(|conn| conn.execution_id == endpoint.execution_id)
        {
            return Ok(conn.clone());
        }
        let conn = Arc::new(
            Connection::open(endpoint, Some(self.store.clone()), key.cloned()).await?,
        );
        connections.insert(slot, conn.clone());
        Ok(conn)
    }

    async fn subscribe(&self, conn: &Connection, key: &SessionKey) -> Result<(), DriverError> {
        conn.call(
            request(
                "agent.timeline.set_subscription.request",
                "agent.timeline.set_subscription.response",
                json!({"agentIds":[key.conversation_id]}),
            ),
            REQUEST_TIMEOUT,
        )
        .await?;
        Ok(())
    }

    async fn agent_call(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        kind: &str,
        expected: &str,
        mut fields: Value,
    ) -> Result<Value, DriverError> {
        fields["agentId"] = json!(key.conversation_id);
        self.connection(ctx, Some(key))
            .await?
            .call(request(kind, expected, fields), REQUEST_TIMEOUT)
            .await
    }

    async fn uploads(
        &self,
        conn: &Connection,
        attachments: &[SessionAttachment],
    ) -> Result<Vec<Value>, DriverError> {
        let mut files = Vec::new();
        for attachment in attachments {
            files.push(conn.upload(attachment).await?);
        }
        Ok(files)
    }
}

fn request(kind: &str, expected: &str, fields: Value) -> PaseoRequestSpec {
    PaseoRequestSpec::new(
        kind,
        expected,
        fields.as_object().cloned().unwrap_or_default(),
    )
}

fn required<'a>(data: &'a Value, field: &str) -> Result<&'a str, DriverError> {
    data[field]
        .as_str()
        .filter(|value| !value.trim().is_empty())
        .ok_or_else(|| DriverError::bad_request(format!("Paseo requires {field}")))
}

fn settings(data: &Value, provider: &str) -> PaseoAgentSettings {
    PaseoAgentSettings {
        provider: provider.to_owned(),
        model: data["modelId"]
            .as_str()
            .or_else(|| data["model"].as_str())
            .map(str::to_owned),
        mode_id: data["modeId"].as_str().map(str::to_owned),
        thinking_option_id: data["thinkingOptionId"].as_str().map(str::to_owned),
        features: data["options"].as_object().cloned().unwrap_or_default(),
    }
}

impl ProviderDriver for PaseoDriver {
    fn id(&self) -> ProviderId {
        ProviderId::Paseo
    }

    fn capabilities(&self) -> crate::session_runtime::types::ProviderCapabilities {
        crate::session_runtime::types::ProviderCapabilities {
            provider: ProviderId::Paseo,
            protocol: "paseo-ws".to_owned(),
            permission_model: "paseo_permissions".to_owned(),
            supports_delete: true,
            supports_rename: true,
            supports_archive: true,
            supports_fork: false,
            supports_compact: false,
            supports_revert: false,
            supports_steer: true,
            supports_queue: true,
            supports_slash_commands: false,
            supports_mcp: false,
            native_actions_complete: true,
            native_actions: vec![
                "listHosts".to_owned(),
                "listWorkspaces".to_owned(),
                "renameWorkspace".to_owned(),
                "promoteQueueItem".to_owned(),
                "withdrawQueueItem".to_owned(),
            ],
        }
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let conn = self.connection(ctx, None).await?;
            let mut sessions = Vec::new();
            let mut cursor = Value::Null;
            for _ in 0..100 {
                let mut page = json!({"limit":200});
                if !cursor.is_null() {
                    page["cursor"] = cursor.clone();
                }
                let payload = conn.call(request("fetch_agents_request", "fetch_agents_response",
                    json!({"includeBackground":true,"filter":{"includeArchived":true},"page":page})), REQUEST_TIMEOUT).await?;
                let entries = payload["entries"].as_array().ok_or_else(|| {
                    DriverError::internal("Paseo returned no agent directory entries")
                })?;
                for entry in entries {
                    let agent = entry.get("agent").unwrap_or(entry);
                    if agent["internal"] == true {
                        continue;
                    }
                    let Some(id) = agent["id"].as_str() else {
                        continue;
                    };
                    let Ok(key) =
                        SessionKey::validated(&ctx.profile, ProviderId::Paseo, id.to_owned())
                    else {
                        continue;
                    };
                    sessions.push(SessionSummary {
                        key,
                        title: agent["title"]
                            .as_str()
                            .or_else(|| agent["name"].as_str())
                            .unwrap_or(id)
                            .into(),
                        cwd: agent["cwd"].as_str().map(str::to_owned),
                        updated_at_ms: agent["updatedAt"]
                            .as_str()
                            .and_then(|raw| chrono::DateTime::parse_from_rfc3339(raw).ok())
                            .map_or(0, |at| at.timestamp_millis()),
                        phase: native_phase(agent["status"].as_str()),
                        native_ext: agent.clone(),
                        pending_approval_count: 0,
                        canonical_meta: Default::default(),
                    });
                }
                let next = &payload["pageInfo"]["nextCursor"];
                if payload["pageInfo"]["hasMore"] != true {
                    return Ok(sessions);
                }
                if next.is_null() || next == &cursor {
                    break;
                }
                cursor = next.clone();
            }
            Err(DriverError::internal(
                "Paseo agent directory pagination did not complete",
            ))
        })
    }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let provider = required(&params, "provider")?;
            let requested_cwd = params["cwd"].as_str().filter(|value| !value.trim().is_empty());
            let requested_workspace = params["workspaceId"].as_str().filter(|value| !value.trim().is_empty());
            let prompt = params["initialPrompt"].as_str().unwrap_or("");
            let attachments: Vec<SessionAttachment> = params
                .get("attachments")
                .cloned()
                .map(serde_json::from_value)
                .transpose()
                .map_err(|_| DriverError::bad_request("Invalid Paseo attachments"))?
                .unwrap_or_default();
            if prompt.trim().is_empty() && attachments.is_empty() {
                return Err(DriverError::bad_request(
                    "Paseo requires initialPrompt or attachments",
                ));
            }
            let conn = self.connection(ctx, None).await?;
            if let Some(expected) = params["expectedServerId"].as_str() {
                if conn.server_info.server_id.as_deref() != Some(expected) {
                    return Err(DriverError::conflict("Paseo daemon changed; refresh its workspace directory"));
                }
            }
            let native_directory;
            let (cwd, workspace) = if let Some(cwd) = requested_cwd {
                (cwd, requested_workspace)
            } else {
                native_directory = conn.call(paseo::workspace_list(false), REQUEST_TIMEOUT).await?;
                let (cwd, id) = workspace_target(&native_directory, requested_workspace)?;
                (cwd, Some(id))
            };
            let files = self.uploads(&conn, &attachments).await?;
            let labels = params
                .get("labels")
                .cloned()
                .map(serde_json::from_value)
                .transpose()
                .map_err(|_| DriverError::bad_request("Invalid Paseo agent labels"))?
                .unwrap_or_else(BTreeMap::new);
            let mut spec = paseo::agent_create(
                provider,
                cwd,
                params["title"].as_str().unwrap_or(""),
                workspace,
                prompt,
                &settings(&params, provider),
                labels,
                files,
                params["subscribe"].as_bool().unwrap_or(false),
            );
            for field in [
                "clientMessageId",
                "callerAgentId",
                "idempotencyKey",
                "background",
                "detached",
            ] {
                if let Some(value) = params.get(field) {
                    spec.fields.insert(field.into(), value.clone());
                }
            }
            let reply = conn.call(spec, REQUEST_TIMEOUT).await?;
            let agent = reply
                .get("agent")
                .or_else(|| reply.get("snapshot"))
                .unwrap_or(&reply);
            let id = agent["id"]
                .as_str()
                .or_else(|| reply["agentId"].as_str())
                .ok_or_else(|| DriverError::internal("Paseo did not return a created agent ID"))?;
            let key = SessionKey::validated(&ctx.profile, ProviderId::Paseo, id.to_owned())
                .map_err(DriverError::bad_request)?;
            let mut snapshot = SessionSnapshot::empty(key.clone());
            snapshot.native_ext = agent.clone();
            snapshot.run_state.phase = native_phase(agent["status"].as_str());
            let snapshot = self.store.replace_snapshot(snapshot);
            // The create receipt remains authoritative even if timeline hydration fails.
            Ok(self
                .resume_session(ctx, &key, Value::Null)
                .await
                .unwrap_or(snapshot))
        })
    }

    fn resume_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        _params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let conn = self.connection(ctx, Some(key)).await?;
            self.subscribe(&conn, key).await?;
            let reply = conn.call(request("fetch_agent_timeline_request", "fetch_agent_timeline_response",
                json!({"agentId":key.conversation_id,"direction":"tail","limit":0,"projection":"projected"})), REQUEST_TIMEOUT).await?;
            for entry in reply["entries"].as_array().into_iter().flatten() {
                project_timeline_row(
                    &self.store,
                    key,
                    entry.get("item").unwrap_or(entry),
                    entry["seqStart"].as_u64(),
                );
            }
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
        timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let text = input
                .as_str()
                .or_else(|| input["text"].as_str())
                .unwrap_or("");
            if text.trim().is_empty() && attachments.is_empty() {
                return Err(DriverError::bad_request(
                    "Paseo requires text or attachments",
                ));
            }
            let conn = self.connection(ctx, Some(key)).await?;
            self.subscribe(&conn, key).await?;
            let files = self.uploads(&conn, &attachments).await?;
            let reply = conn
                .call(
                    paseo::send_prompt(
                        &key.conversation_id,
                        text,
                        params["messageId"].as_str(),
                        params["activeTurnBehavior"].as_str(),
                        files,
                    ),
                    timeout_ms
                        .map(|ms| Duration::from_millis(ms.clamp(1, 600_000)))
                        .unwrap_or(REQUEST_TIMEOUT),
                )
                .await?;
            if let Some(disposition) = reply["disposition"].as_str().filter(|s| !s.is_empty()) {
                self.store.apply_delta(
                    key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "lastSendDisposition": disposition }),
                    },
                );
                if disposition == "turn_started" {
                    self.store.apply_delta(
                        key,
                        SessionDelta::RunStateChanged {
                            run_state: RunState {
                                phase: RunPhase::Running,
                                active_turn_id: reply["turnId"].as_str().map(str::to_owned),
                                status_text: None,
                                error: None,
                            },
                        },
                    );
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
        Box::pin(self.agent_call(
            ctx,
            key,
            "cancel_agent_request",
            "cancel_agent_response",
            json!({}),
        ))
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
            let response = match (result, error) {
                (Some(result), None) if result.is_object() => result,
                (None, Some(_)) => json!({"behavior":"deny"}),
                _ => {
                    return Err(DriverError::bad_request(
                        "Paseo requires a native permission response",
                    ));
                }
            };
            let conn = self.connection(ctx, Some(key)).await?;
            self.subscribe(&conn, key).await?;
            conn.permission(&key.conversation_id, request_id, response).await
        })
    }

    fn set_config<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let provider = patch["expectedProvider"]
                .as_str()
                .or_else(|| patch["provider"].as_str())
                .filter(|provider| !provider.is_empty())
                .ok_or_else(|| DriverError::bad_request("Paseo requires the native provider ID"))?;
            self.connection(ctx, Some(key))
                .await?
                .call(
                    paseo::agent_config_apply(&key.conversation_id, &settings(&patch, provider)),
                    REQUEST_TIMEOUT,
                )
                .await
        })
    }

    fn delete_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(self.agent_call(ctx, key, "delete_agent_request", "agent_deleted", json!({})))
    }

    fn rename_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        title: String,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(self.agent_call(
            ctx,
            key,
            "update_agent_request",
            "update_agent_response",
            json!({"name":title}),
        ))
    }

    fn archive_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        archived: bool,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            if !archived {
                return self
                    .agent_call(
                        ctx,
                        key,
                        "agent.unarchive.request",
                        "agent.unarchive.response",
                        json!({}),
                    )
                    .await;
            }
            self.agent_call(
                ctx,
                key,
                "archive_agent_request",
                "agent_archived",
                json!({}),
            )
            .await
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
            let spec = match action {
                "listHosts" => paseo::host_list(false),
                "listWorkspaces" => paseo::workspace_list(params["includeBackground"] == true),
                "renameWorkspace" => paseo::workspace_rename(
                    required(&params, "workspaceId")?,
                    params["title"].as_str(),
                ),
                "promoteQueueItem" => {
                    paseo::promote_queue_item(&key.conversation_id, required(&params, "messageId")?)
                }
                "withdrawQueueItem" => paseo::withdraw_queue_item(
                    &key.conversation_id,
                    required(&params, "messageId")?,
                ),
                _ => {
                    return Err(DriverError::not_implemented(
                        "Unsupported Paseo native action",
                    ));
                }
            };
            self.connection(ctx, Some(key))
                .await?
                .call(spec, REQUEST_TIMEOUT)
                .await
        })
    }
}

fn native_phase(status: Option<&str>) -> RunPhase {
    match status {
        Some("initializing") => RunPhase::Starting,
        Some("running") => RunPhase::Running,
        Some("error" | "failed") => RunPhase::Error,
        _ => RunPhase::Idle,
    }
}

fn project_daemon_message(store: &SessionStore, key: &SessionKey, msg: &Value) {
    let payload = &msg["payload"];
    if msg["type"] == "agent_status" && payload["info"]["id"] == key.conversation_id {
        let info = &payload["info"];
        project_paseo_event(
            store,
            key,
            &json!({"type":"agent_status", "status":if info["running"] == true {
                Value::String("running".into())
            } else {
                info["status"].clone()
            }}),
        );
        let mut status_patch = serde_json::Map::new();
        if let Some(settled) = info["lastSettledTurnId"].as_str().filter(|s| !s.is_empty()) {
            status_patch.insert("lastSettledTurnId".into(), json!(settled));
        }
        if !info["waitingOn"].is_null() {
            status_patch.insert("waitingOn".into(), info["waitingOn"].clone());
        }
        if !info["backgroundWork"].is_null() {
            status_patch.insert("backgroundWork".into(), info["backgroundWork"].clone());
        }
        if !status_patch.is_empty() {
            store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: Value::Object(status_patch),
                },
            );
        }
        project_usage(store, key, &info["lastUsage"]);
        return;
    }
    if msg["type"] == "stored_agent_updated"
        && (payload["agent"]["id"] == key.conversation_id
            || payload["agentId"] == key.conversation_id)
    {
        let patch = payload
            .get("agent")
            .filter(|v| v.is_object())
            .cloned()
            .unwrap_or_else(|| payload.clone());
        store.apply_delta(key, SessionDelta::NativeExtPatched { patch });
        return;
    }
    if payload["agentId"] != key.conversation_id {
        return;
    }
    if msg["type"] == "agent_permission_resolved" {
        resolve_pending_approval(store, key, payload);
        return;
    }
    if matches!(
        msg["type"].as_str(),
        Some("agent.timeline.replacement" | "agent.timeline.rewind")
    ) {
        store.apply_delta(
            key,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "timelineNeedsRefresh": true,
                    "lastTimelineSyncEvent": {
                        "type": msg["type"],
                        "epoch": payload["epoch"],
                    }
                }),
            },
        );
        return;
    }
    if msg["type"] != "agent_stream" {
        return;
    }
    let event = &payload["event"];
    match event["type"].as_str() {
        Some("timeline") => project_timeline_row(
            store,
            key,
            &event["item"],
            payload["seq"].as_u64().or_else(|| event["seq"].as_u64()),
        ),
        Some("permission_requested") => {
            let mut request = event["request"].clone();
            if let Some(fields) = request.as_object_mut() {
                fields.insert("type".into(), json!("permission_request"));
                project_paseo_event(store, key, &request);
            }
        }
        Some("permission_resolved") => resolve_pending_approval(store, key, event),
        Some("turn_started" | "turn_completed" | "turn_failed" | "turn_canceled") => {
            let phase = match event["type"].as_str() {
                Some("turn_started") => RunPhase::Running,
                Some("turn_failed") => RunPhase::Error,
                _ => RunPhase::Idle,
            };
            store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase,
                        active_turn_id: event["turnId"].as_str().map(str::to_owned),
                        status_text: None,
                        error: event["error"].as_str().map(str::to_owned),
                    },
                },
            );
            if let Some(settled) = event["lastSettledTurnId"]
                .as_str()
                .or_else(|| (event["type"] == "turn_completed").then(|| event["turnId"].as_str()).flatten())
                .filter(|s| !s.is_empty())
            {
                store.apply_delta(
                    key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "lastSettledTurnId": settled }),
                    },
                );
            }
            if event["type"] == "turn_completed" {
                project_usage(store, key, &event["usage"]);
            }
        }
        _ => {}
    }
}

fn resolve_pending_approval(store: &SessionStore, key: &SessionKey, event: &Value) {
    let Some(id) = event["requestId"].as_str() else { return; };
    if store.snapshot(key).is_some_and(|snapshot| {
        snapshot.pending_approvals.iter().any(|item| item.request_id == id)
    }) {
        store.apply_delta(key, SessionDelta::ApprovalResolved { request_id: id.to_owned() });
    }
}

fn paseo_approval(request: &Value) -> Option<ApprovalItem> {
    let request_id = request["id"].as_str().or_else(|| request["requestId"].as_str())?;
    if request_id.is_empty() { return None; }
    let mut payload = request.as_object()?.clone();
    payload.insert("type".into(), json!("permission_request"));
    Some(ApprovalItem {
        request_id: request_id.to_owned(),
        kind: "paseo_permission".into(),
        title: request["title"].as_str().unwrap_or("Paseo Permission").to_owned(),
        preview: request["description"].as_str().or_else(|| request["command"].as_str()).map(str::to_owned),
        options: Vec::new(),
        payload: Value::Object(payload),
    })
}

fn reconcile_paseo_approvals(
    store: &SessionStore,
    key: &SessionKey,
    agent: &Value,
    touched: &HashSet<String>,
) {
    if agent["id"] != key.conversation_id { return; }
    let Some(requests) = agent["pendingPermissions"].as_array() else { return; };
    let Some(native) = requests.iter().map(paseo_approval).collect::<Option<Vec<_>>>() else { return; };
    let previous = store.snapshot_or_empty(key).pending_approvals;
    for old in &previous {
        if old.kind == "paseo_permission" && !touched.contains(&old.request_id)
            && !native.iter().any(|new| new.request_id == old.request_id)
        {
            store.apply_delta(key, SessionDelta::ApprovalResolved { request_id: old.request_id.clone() });
        }
    }
    for approval in native {
        if !touched.contains(&approval.request_id) && !previous.contains(&approval) {
            store.apply_delta(key, SessionDelta::ApprovalAdded { approval });
        }
    }
}

fn project_usage(store: &SessionStore, key: &SessionKey, usage: &Value) {
    let tokens = |field: &str| usage[field].as_u64();
    if !usage.is_object() {
        return;
    }
    let snapshot = store.snapshot_or_empty(key);
    if ["inputTokens", "outputTokens", "cachedInputTokens"]
        .iter()
        .any(|field| tokens(field).is_some())
    {
        let mut next = snapshot.usage;
        next.input_tokens = tokens("inputTokens").unwrap_or(next.input_tokens);
        next.output_tokens = tokens("outputTokens").unwrap_or(next.output_tokens);
        next.cached_input_tokens = tokens("cachedInputTokens").unwrap_or(next.cached_input_tokens);
        next.total_tokens = next.input_tokens.saturating_add(next.output_tokens);
        store.apply_delta(key, SessionDelta::UsageUpdated { usage: next });
    }
    if let Some(used) = tokens("contextWindowUsedTokens") {
        let mut next = snapshot.context_state;
        next.used_tokens = used;
        if let Some(max) = tokens("contextWindowMaxTokens").filter(|max| *max > 0) {
            next.max_tokens = max;
        }
        next.percent = (next.max_tokens > 0).then(|| used as f32 / next.max_tokens as f32 * 100.0);
        store.apply_delta(
            key,
            SessionDelta::ContextUpdated {
                context_state: next,
            },
        );
    }
}

fn project_timeline_row(store: &SessionStore, key: &SessionKey, item: &Value, seq: Option<u64>) {
    let mut item = item.clone();
    let Some(fields) = item.as_object_mut() else {
        return;
    };
    let preferred_id = fields
        .get("clientMessageId")
        .filter(|_| {
            fields
                .get("type")
                .is_some_and(|kind| kind == "user_message")
        })
        .or_else(|| fields.get("messageId"))
        .and_then(Value::as_str)
        .filter(|id| !id.is_empty())
        .map(str::to_owned);
    if let Some(id) = preferred_id {
        fields.insert("id".into(), json!(id));
    } else if let Some(seq) = seq {
        fields
            .entry("id")
            .or_insert_with(|| json!(format!("paseo-{seq}")));
    }
    if let Some(id) = fields.get("id").cloned() {
        fields.entry("messageId").or_insert(id);
    }
    project_paseo_event(store, key, &item);
}
/// Projects native Paseo timeline events into `SessionStore`
/// (user/assistant messages, reasoning, tool_call, compaction, permission_request, status).
pub(crate) fn project_paseo_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    match ev["type"].as_str() {
        Some("message") | Some("assistant_message") | Some("user_message") => {
            let default_role = if ev["type"].as_str() == Some("user_message") {
                "user"
            } else {
                "assistant"
            };
            let mut meta = ev["meta"].as_object().cloned().unwrap_or_default();
            for field in ["attachments", "clientMessageId", "timestamp"] {
                if let Some(value) = ev.get(field) {
                    meta.insert(field.into(), value.clone());
                }
            }
            store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id: ev["id"].as_str().unwrap_or("paseo-msg").to_owned(),
                        role: ev["role"].as_str().unwrap_or(default_role).to_owned(),
                        text: ev["text"].as_str().unwrap_or("").to_owned(),
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: None,
                        streaming: false,
                        meta: Value::Object(meta),
                        updated_at_ms: now_ms(),
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
        }
        Some("reasoning") => {
            if let Some(delta) = ev["text"].as_str().or_else(|| ev["delta"].as_str()) {
                store.apply_delta(
                    key,
                    SessionDelta::ThoughtAppend {
                        message_id: ev["messageId"].as_str().unwrap_or("paseo-live").to_owned(),
                        turn_id: None,
                        delta: delta.to_owned(),
                    },
                );
            }
        }
        Some("tool_call") => {
            if let Some(tool_id) = ev["callId"].as_str().or_else(|| ev["id"].as_str()) {
                store.apply_delta(
                    key,
                    SessionDelta::ToolRecordUpsert {
                        message_id: ev["messageId"].as_str().unwrap_or("paseo-live").to_owned(),
                        turn_id: None,
                        tool: crate::session_runtime::types::ToolRecord {
                            id: tool_id.to_owned(),
                            kind: ev["kind"].as_str().unwrap_or("mcp").to_owned(),
                            name: ev["name"].as_str().unwrap_or("tool").to_owned(),
                            status: ev["status"].as_str().unwrap_or("RUNNING").to_owned(),
                            command: ev["command"].as_str().map(str::to_owned),
                            output: ev["output"].as_str().unwrap_or("").to_owned(),
                            exit_code: ev["exitCode"].as_i64().map(|v| v as i32),
                            meta: ev["meta"].clone(),
                        },
                    },
                );
            }
        }
        Some("compaction") => {
            store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id: ev["id"].as_str().unwrap_or("paseo-compact").to_owned(),
                        role: "summary".to_owned(),
                        text: ev["summary"]
                            .as_str()
                            .unwrap_or("Context compacted")
                            .to_owned(),
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: None,
                        streaming: false,
                        meta: ev.clone(),
                        updated_at_ms: now_ms(),
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
        }
        Some("permission_request") => {
            if let Some(approval) = paseo_approval(ev) {
                store.apply_delta(key, SessionDelta::ApprovalAdded { approval });
            }
        }
        Some("status") | Some("agent_status") => {
            let phase = native_phase(ev["status"].as_str());
            store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase,
                        active_turn_id: None,
                        status_text: ev["detail"].as_str().map(str::to_owned),
                        error: ev["error"].as_str().map(str::to_owned),
                    },
                },
            );
        }
        _ => {}
    }
}
