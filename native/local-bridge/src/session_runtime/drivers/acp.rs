//! Native ACP JSON-RPC 2.0 ProviderDriver backed by `acp_host::Host`, `protocols::acp`,
//! and `services::acp_history`.

use crate::{
    acp_host,
    protocols::acp::{
        AcpConfigValue, AcpInitialConfigValue, RpcId, agy_fork_metadata, encode_session_setup,
        encode_set_config_option, validate_session_options_response,
    },
    services::acp_history,
    session_runtime::{
        driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
        store::SessionStore,
        types::{
            ApprovalItem, ConfigOption, ProviderId, RunPhase, RunState, SessionAttachment,
            SessionDelta, SessionKey, SessionMessage, SessionSnapshot, SessionSummary, now_ms,
        },
    },
};
use base64::{Engine as _, engine::general_purpose::STANDARD as BASE64};
use serde_json::{Map, Value, json};
use std::{collections::BTreeMap, path::PathBuf, time::Duration};

const DEFAULT_RPC_TIMEOUT: Duration = Duration::from_secs(30);
const DEFAULT_PROMPT_TIMEOUT: Duration = Duration::from_secs(600);

pub struct AcpDriver {
    host: Option<acp_host::Host>,
    store: SessionStore,
    home_dir: Option<PathBuf>,
}

impl AcpDriver {
    pub fn new(store: SessionStore) -> Self {
        let home_dir = store.sync().map(|s| s.home_dir().clone());
        Self { host: None, store, home_dir }
    }

    pub(crate) fn with_host(host: acp_host::Host, store: SessionStore) -> Self {
        let home_dir = store.sync().map(|s| s.home_dir().clone());
        Self { host: Some(host), store, home_dir }
    }

    fn require_host(&self) -> Result<&acp_host::Host, DriverError> {
        self.host
            .as_ref()
            .ok_or_else(|| DriverError::unavailable("ACP stdio host is not attached"))
    }

    fn map_io_err(err: std::io::Error) -> DriverError {
        match err.kind() {
            std::io::ErrorKind::NotConnected | std::io::ErrorKind::BrokenPipe => {
                DriverError::unavailable(err.to_string())
            }
            _ => DriverError::internal(err.to_string()),
        }
    }

    fn parse_initial_config(params: &Value) -> Result<Vec<AcpInitialConfigValue>, DriverError> {
        let Some(items) = params["configOptions"].as_array() else {
            return Ok(Vec::new());
        };
        let mut out = Vec::with_capacity(items.len());
        for item in items {
            let config_id = item["configId"]
                .as_str()
                .or_else(|| item["id"].as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::bad_request("ACP configOptions entry missing configId"))?;
            let value = if let Some(b) = item["value"].as_bool() {
                AcpConfigValue::Boolean(b)
            } else if let Some(s) = item["value"].as_str() {
                AcpConfigValue::String(s.to_owned())
            } else {
                return Err(DriverError::bad_request(format!(
                    "ACP config option '{config_id}' value must be string or boolean"
                )));
            };
            out.push(AcpInitialConfigValue { config_id: config_id.to_owned(), value });
        }
        Ok(out)
    }

    fn apply_session_setup_response(&self, key: &SessionKey, result: &Value) {
        if let Some(options) = result.get("configOptions").filter(|v| v.is_array()) {
            project_acp_update(
                &self.store,
                key,
                &json!({ "sessionUpdate": "config_option_update", "configOptions": options }),
            );
        }
        if let Some(modes) = result.get("modes") {
            let mut patch = Map::new();
            patch.insert("modes".into(), modes.clone());
            if let Some(cur) = modes["currentModeId"].as_str() {
                patch.insert("currentMode".into(), Value::String(cur.to_owned()));
            }
            self.store.apply_delta(key, SessionDelta::NativeExtPatched { patch: Value::Object(patch) });
        }
        if let Some(models) = result.get("models") {
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched { patch: json!({ "models": models }) },
            );
        }
    }

    fn hydrate_from_history(&self, key: &SessionKey) -> bool {
        let Some(home) = self.home_dir.as_deref() else { return false };
        let Some(records) = acp_history::read_session_transcript(home, &key.profile, &key.conversation_id) else {
            return false;
        };
        let mut loaded = false;
        for (idx, record) in records.into_iter().enumerate() {
            let role = record["role"]
                .as_str()
                .or_else(|| record["sender"].as_str())
                .unwrap_or("assistant");
            let text = record["text"]
                .as_str()
                .or_else(|| record["content"].as_str())
                .unwrap_or("");
            if text.is_empty() {
                continue;
            }
            let id = record["id"]
                .as_str()
                .map(str::to_owned)
                .unwrap_or_else(|| format!("hist-{idx}"));
            self.store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id,
                        role: role.to_owned(),
                        text: text.to_owned(),
                        thought: record["thought"].as_str().map(str::to_owned),
                        tool_calls: Vec::new(),
                        turn_id: None,
                        streaming: false,
                        meta: record,
                        updated_at_ms: now_ms(),
                    },
                },
            );
            loaded = true;
        }
        loaded
    }
}

fn build_prompt_blocks(input: &Value, attachments: &[SessionAttachment]) -> Result<Vec<Value>, DriverError> {
    let mut blocks = Vec::new();
    if let Some(arr) = input.as_array() {
        blocks.extend(arr.iter().cloned());
    } else if let Some(text) = input.as_str().or_else(|| input["text"].as_str()) {
        if !text.is_empty() {
            blocks.push(json!({ "type": "text", "text": text }));
        }
    }
    for att in attachments {
        let mime = att.mime_type.as_deref().unwrap_or("application/octet-stream");
        let is_img = att.is_image || mime.starts_with("image/");
        let is_audio = att.is_audio || mime.starts_with("audio/");
        if (is_img || is_audio) && att.base64.as_deref().is_some_and(|s| !s.is_empty()) {
            blocks.push(json!({
                "type": if is_img { "image" } else { "audio" },
                "mimeType": mime,
                "data": att.base64.as_deref().unwrap_or(""),
            }));
        } else if let Some(b64) = att.base64.as_deref().filter(|s| !s.is_empty()) {
            let uri = if att.path.starts_with('/') {
                format!("file://{}", att.path)
            } else {
                format!("attachment://{}", att.name)
            };
            if mime.starts_with("text/") || mime == "application/json" {
                let text = BASE64
                    .decode(b64)
                    .ok()
                    .and_then(|bytes| String::from_utf8(bytes).ok())
                    .unwrap_or_default();
                blocks.push(json!({
                    "type": "resource",
                    "resource": { "uri": uri, "mimeType": mime, "text": text }
                }));
            } else {
                blocks.push(json!({
                    "type": "resource",
                    "resource": { "uri": uri, "mimeType": mime, "blob": b64 }
                }));
            }
        } else if !att.path.is_empty() {
            if att.path.starts_with('/') {
                blocks.push(json!({
                    "type": "resource_link",
                    "uri": format!("file://{}", att.path),
                    "name": if att.name.is_empty() { &att.path } else { &att.name },
                    "mimeType": mime,
                }));
            } else {
                blocks.push(json!({
                    "type": "text",
                    "text": format!("Attachment: {} ({})", att.name, att.path),
                }));
            }
        }
    }
    if blocks.is_empty() {
        return Err(DriverError::bad_request("ACP prompt requires non-empty text or attachments"));
    }
    Ok(blocks)
}

impl ProviderDriver for AcpDriver {
    fn id(&self) -> ProviderId {
        ProviderId::Acp
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let mut by_id: BTreeMap<String, SessionSummary> = BTreeMap::new();
            if let Some(host) = self.host.as_ref().filter(|h| h.has_live_channel(&ctx.profile)) {
                if let Ok((_, res)) = host
                    .rpc_request(&ctx.profile, None, ctx.instance_id.as_deref(), "session/list", json!({}), DEFAULT_RPC_TIMEOUT)
                    .await
                {
                    if let Some(rows) = res["sessions"].as_array() {
                        for row in rows {
                            let Some(sid) = row["sessionId"].as_str().filter(|s| !s.is_empty()) else { continue };
                            let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Acp, sid) else { continue };
                            let phase = self.store.snapshot(&key).map_or(RunPhase::Idle, |s| s.run_state.phase);
                            by_id.insert(sid.to_owned(), SessionSummary {
                                title: row["title"].as_str().filter(|s| !s.is_empty()).unwrap_or(sid).to_owned(),
                                key,
                                cwd: row["cwd"].as_str().map(str::to_owned),
                                updated_at_ms: row["updatedAt"].as_i64().unwrap_or_else(now_ms),
                                phase,
                                native_ext: row.clone(),
                            });
                        }
                    }
                }
            }
            if let Some(home) = self.home_dir.as_deref() {
                for local in acp_history::list_local_sessions(home, &ctx.profile) {
                    let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Acp, &local.session_id) else { continue };
                    let phase = self.store.snapshot(&key).map_or(RunPhase::Idle, |s| s.run_state.phase);
                    by_id.entry(local.session_id.clone())
                        .and_modify(|existing| {
                            if existing.title == existing.key.conversation_id && local.title != local.session_id {
                                existing.title = local.title.clone();
                            }
                            if local.archived {
                                if let Some(obj) = existing.native_ext.as_object_mut() {
                                    obj.insert("archived".into(), Value::Bool(true));
                                } else {
                                    existing.native_ext = json!({ "archived": true });
                                }
                            }
                        })
                        .or_insert(SessionSummary {
                            key,
                            title: local.title,
                            cwd: None,
                            updated_at_ms: local.updated_at_ms,
                            phase,
                            native_ext: json!({ "archived": local.archived, "source": "acp_history" }),
                        });
                }
            }
            let mut list: Vec<_> = by_id.into_values().collect();
            list.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
            Ok(list)
        })
    }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let host = self.require_host()?;
            let cwd = params["cwd"].as_str().filter(|s| !s.is_empty()).unwrap_or("/");
            let mcp_servers = params["mcpServers"].as_array().cloned().unwrap_or_default();
            let metadata = params.get("_meta").or_else(|| params.get("metadata")).cloned();
            let initial_config = Self::parse_initial_config(&params)?;
            let frame = encode_session_setup(1, "session/new", cwd, mcp_servers, None, metadata, &initial_config)
                .map_err(|e| DriverError::bad_request(e.to_string()))?;
            let (exec_id, result) = host
                .rpc_request(
                    &ctx.profile,
                    None,
                    params["executionId"].as_str().or(ctx.instance_id.as_deref()),
                    "session/new",
                    frame["params"].clone(),
                    DEFAULT_RPC_TIMEOUT,
                )
                .await
                .map_err(Self::map_io_err)?;
            let session_id = result["sessionId"]
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("ACP session/new returned no sessionId"))?;
            host.register_session_route(&ctx.profile, session_id, &exec_id);
            let key = SessionKey::validated(&ctx.profile, ProviderId::Acp, session_id)
                .map_err(DriverError::bad_request)?;
            self.store.replace_snapshot(SessionSnapshot::empty(key.clone()));
            self.store.apply_delta(
                &key,
                SessionDelta::NativeExtPatched { patch: json!({ "cwd": cwd, "executionId": exec_id }) },
            );
            self.apply_session_setup_response(&key, &result);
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
            let cwd = params["cwd"].as_str().filter(|s| !s.is_empty()).unwrap_or("/");
            let mcp_servers = params["mcpServers"].as_array().cloned().unwrap_or_default();
            let metadata = params.get("_meta").or_else(|| params.get("metadata")).cloned();
            let initial_config = Self::parse_initial_config(&params)?;
            let mut resumed_live = false;
            if let Some(host) = self.host.as_ref().filter(|h| h.has_live_channel(&ctx.profile)) {
                let exec_hint = params["executionId"].as_str().or(ctx.instance_id.as_deref());
                let load_frame = encode_session_setup(
                    1, "session/load", cwd, mcp_servers.clone(), Some(&key.conversation_id), metadata.clone(), &initial_config,
                ).map_err(|e| DriverError::bad_request(e.to_string()))?;
                let resp = match host
                    .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "session/load", load_frame["params"].clone(), DEFAULT_RPC_TIMEOUT)
                    .await
                {
                    Ok(ok) => Ok(ok),
                    Err(err) if err.to_string().contains("-32601") => {
                        let resume_frame = encode_session_setup(
                            1, "session/resume", cwd, mcp_servers, Some(&key.conversation_id), metadata, &initial_config,
                        ).map_err(|e| DriverError::bad_request(e.to_string()))?;
                        host.rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "session/resume", resume_frame["params"].clone(), DEFAULT_RPC_TIMEOUT).await
                    }
                    Err(err) => Err(err),
                };
                match resp {
                    Ok((exec_id, result)) => {
                        host.register_session_route(&ctx.profile, &key.conversation_id, &exec_id);
                        self.apply_session_setup_response(key, &result);
                        resumed_live = true;
                    }
                    Err(err) if self.home_dir.is_none() => return Err(Self::map_io_err(err)),
                    Err(_) => {}
                }
            }
            let current_empty = self.store.snapshot(key).is_none_or(|s| s.messages.is_empty());
            let loaded_hist = if current_empty { self.hydrate_from_history(key) } else { false };
            if !resumed_live && !loaded_hist && self.store.snapshot(key).is_none() {
                return Err(DriverError::unavailable("No live ACP channel or local history for session"));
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
            let host = self.require_host()?;
            let blocks = build_prompt_blocks(&input, &attachments)?;
            let steer = params["steer"].as_bool().unwrap_or(false);
            let (method, rpc_params) = if steer {
                (
                    "_session/steering",
                    json!({
                        "sessionId": key.conversation_id,
                        "prompt": blocks,
                        "_meta": { "steering": { "idleBehavior": "promptRequired" } }
                    }),
                )
            } else {
                ("session/prompt", json!({ "sessionId": key.conversation_id, "prompt": blocks }))
            };
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState { phase: RunPhase::Running, active_turn_id: None, status_text: None, error: None },
                },
            );
            let dur = timeout_ms.map(Duration::from_millis).unwrap_or(DEFAULT_PROMPT_TIMEOUT);
            let exec_hint = params["executionId"].as_str().or(ctx.instance_id.as_deref());
            match host
                .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, method, rpc_params, dur)
                .await
            {
                Ok((_, result)) => {
                    self.store.apply_delta(key, SessionDelta::RunStateChanged { run_state: RunState::default() });
                    Ok(result)
                }
                Err(err) => {
                    self.store.apply_delta(
                        key,
                        SessionDelta::RunStateChanged {
                            run_state: RunState {
                                phase: RunPhase::Error,
                                active_turn_id: None,
                                status_text: None,
                                error: Some(err.to_string()),
                            },
                        },
                    );
                    Err(Self::map_io_err(err))
                }
            }
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let host = self.require_host()?;
            host.rpc_notify(
                &ctx.profile,
                Some(&key.conversation_id),
                ctx.instance_id.as_deref(),
                "session/cancel",
                json!({ "sessionId": key.conversation_id }),
            )
            .map_err(Self::map_io_err)?;
            if let Some(snapshot) = self.store.snapshot(key) {
                if matches!(snapshot.run_state.phase, RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval) {
                    self.store.apply_delta(key, SessionDelta::RunStateChanged {
                        run_state: RunState { phase: RunPhase::Cancelling, ..snapshot.run_state },
                    });
                }
            }
            Ok(json!({ "cancelRequested": true, "sessionId": key.conversation_id }))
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
            let host = self.require_host()?;
            let pending = self.store.snapshot(key).and_then(|s| {
                s.pending_approvals.into_iter().find(|a| a.request_id == request_id)
            });
            let rpc_id = pending
                .as_ref()
                .and_then(|a| a.payload.get("rpcId"))
                .and_then(RpcId::from_value)
                .unwrap_or_else(|| {
                    request_id
                        .parse::<i64>()
                        .map(RpcId::Number)
                        .unwrap_or_else(|_| RpcId::String(request_id.to_owned()))
                });
            let normalized_result = if error.is_some() {
                None
            } else if pending.as_ref().is_some_and(|a| a.kind == "acp_elicitation") {
                Some(result.unwrap_or_else(|| json!({ "action": "cancel" })))
            } else {
                Some(match result {
                    Some(v) if v.get("outcome").is_some() => v,
                    Some(v) if v.get("optionId").is_some() => json!({
                        "outcome": { "outcome": "selected", "optionId": v["optionId"] }
                    }),
                    Some(v) => v,
                    None => json!({ "outcome": { "outcome": "cancelled" } }),
                })
            };
            host.rpc_respond(
                &ctx.profile,
                Some(&key.conversation_id),
                ctx.instance_id.as_deref(),
                &rpc_id,
                normalized_result,
                error,
            )
            .map_err(Self::map_io_err)?;
            self.store.apply_delta(key, SessionDelta::ApprovalResolved { request_id: request_id.to_owned() });
            Ok(json!({ "resolved": request_id }))
        })
    }

    fn set_config<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let host = self.require_host()?;
            let exec_hint = patch["executionId"].as_str().or(ctx.instance_id.as_deref());
            let mut results = Vec::new();
            if let Some(config_id) = patch["configId"].as_str().filter(|s| !s.is_empty()) {
                let val = if let Some(b) = patch["value"].as_bool() {
                    AcpConfigValue::Boolean(b)
                } else if let Some(s) = patch["value"].as_str() {
                    AcpConfigValue::String(s.to_owned())
                } else {
                    return Err(DriverError::bad_request("ACP config value must be string or boolean"));
                };
                let frame = encode_set_config_option(1, &key.conversation_id, config_id, &val);
                let (_, res) = host
                    .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "session/set_config_option", frame["params"].clone(), DEFAULT_RPC_TIMEOUT)
                    .await
                    .map_err(Self::map_io_err)?;
                self.apply_session_setup_response(key, &res);
                results.push(res);
            }
            if let Some(mode_id) = patch["modeId"].as_str().filter(|s| !s.is_empty()) {
                let (_, res) = host
                    .rpc_request(
                        &ctx.profile,
                        Some(&key.conversation_id),
                        exec_hint,
                        "session/set_mode",
                        json!({ "sessionId": key.conversation_id, "modeId": mode_id }),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                    .map_err(Self::map_io_err)?;
                self.store.apply_delta(
                    key,
                    SessionDelta::NativeExtPatched { patch: json!({ "currentMode": mode_id }) },
                );
                results.push(res);
            }
            if let Some(model_id) = patch["modelId"].as_str().filter(|s| !s.is_empty()) {
                let (_, res) = host
                    .rpc_request(
                        &ctx.profile,
                        Some(&key.conversation_id),
                        exec_hint,
                        "session/set_model",
                        json!({ "sessionId": key.conversation_id, "modelId": model_id }),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                    .map_err(Self::map_io_err)?;
                results.push(res);
            }
            if results.is_empty() {
                return Err(DriverError::bad_request("ACP set_config requires configId, modeId, or modelId"));
            }
            Ok(if results.len() == 1 { results.remove(0) } else { json!({ "results": results }) })
        })
    }

    fn fork_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let host = self.require_host()?;
            let cwd = params["cwd"].as_str().filter(|s| !s.is_empty()).unwrap_or("/");
            let mcp_servers = params["mcpServers"].as_array().cloned().unwrap_or_default();
            let metadata = match params["agyForkStep"].as_str().filter(|s| !s.is_empty()) {
                Some(step) => Some(agy_fork_metadata(step).map_err(|e| DriverError::bad_request(e.to_string()))?),
                None => params.get("_meta").cloned(),
            };
            let frame = encode_session_setup(1, "session/fork", cwd, mcp_servers, Some(&key.conversation_id), metadata, &[])
                .map_err(|e| DriverError::bad_request(e.to_string()))?;
            let (exec_id, res) = host
                .rpc_request(&ctx.profile, Some(&key.conversation_id), ctx.instance_id.as_deref(), "session/fork", frame["params"].clone(), DEFAULT_RPC_TIMEOUT)
                .await
                .map_err(Self::map_io_err)?;
            let new_id = res["sessionId"]
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("ACP session/fork returned no sessionId"))?;
            host.register_session_route(&ctx.profile, new_id, &exec_id);
            let new_key = SessionKey::validated(&ctx.profile, ProviderId::Acp, new_id)
                .map_err(DriverError::bad_request)?;
            self.store.replace_snapshot(SessionSnapshot::empty(new_key.clone()));
            self.apply_session_setup_response(&new_key, &res);
            Ok(self.store.snapshot_or_empty(&new_key))
        })
    }

    fn delete_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let mut deleted_remote = false;
            if let Some(host) = self.host.as_ref().filter(|h| h.has_live_channel(&ctx.profile)) {
                match host
                    .rpc_request(&ctx.profile, Some(&key.conversation_id), ctx.instance_id.as_deref(), "session/delete", json!({ "sessionId": key.conversation_id }), DEFAULT_RPC_TIMEOUT)
                    .await
                {
                    Ok(_) => deleted_remote = true,
                    Err(err) if err.to_string().contains("-32002") => deleted_remote = true,
                    Err(err) => return Err(Self::map_io_err(err)),
                }
            }
            if let Some(home) = self.home_dir.as_deref() {
                let _ = acp_history::delete_session_meta(home, &ctx.profile, &key.conversation_id);
            } else if !deleted_remote {
                return Err(DriverError::unavailable("No live ACP channel available to delete session"));
            }
            Ok(json!({ "deleted": true, "sessionId": key.conversation_id }))
        })
    }

    fn rename_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        title: String,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let trimmed = title.trim();
            if trimmed.is_empty() {
                return Err(DriverError::bad_request("Title must not be empty"));
            }
            let Some(home) = self.home_dir.as_deref() else {
                return Err(DriverError::unavailable("ACP history storage is not configured"));
            };
            acp_history::update_session_meta(home, &ctx.profile, &key.conversation_id, Some(trimmed), None)
                .map_err(|e| DriverError::internal(e.to_string()))?;
            Ok(json!({ "sessionId": key.conversation_id, "title": trimmed }))
        })
    }

    fn archive_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        archived: bool,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            if archived {
                if let Some(host) = self.host.as_ref().filter(|h| h.has_live_channel(&ctx.profile)) {
                    let _ = host
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), ctx.instance_id.as_deref(), "session/close", json!({ "sessionId": key.conversation_id }), DEFAULT_RPC_TIMEOUT)
                        .await;
                }
            }
            let Some(home) = self.home_dir.as_deref() else {
                return Err(DriverError::unavailable("ACP history storage is not configured"));
            };
            acp_history::update_session_meta(home, &ctx.profile, &key.conversation_id, None, Some(archived))
                .map_err(|e| DriverError::internal(e.to_string()))?;
            Ok(json!({ "sessionId": key.conversation_id, "archived": archived }))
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
            let exec_hint = params["executionId"].as_str().or(ctx.instance_id.as_deref());
            match action {
                "authenticate" => {
                    let method_id = params["methodId"].as_str().filter(|s| !s.is_empty())
                        .ok_or_else(|| DriverError::bad_request("authenticate requires methodId"))?;
                    let (_, res) = self.require_host()?
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "authenticate", json!({ "methodId": method_id }), Duration::from_secs(120))
                        .await.map_err(Self::map_io_err)?;
                    Ok(res)
                }
                "logout" => {
                    let (_, res) = self.require_host()?
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "logout", json!({}), DEFAULT_RPC_TIMEOUT)
                        .await.map_err(Self::map_io_err)?;
                    Ok(res)
                }
                "auth_status" => {
                    let (_, res) = self.require_host()?
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "auth/status", json!({}), Duration::from_secs(5))
                        .await.map_err(Self::map_io_err)?;
                    Ok(res)
                }
                "session_options" => {
                    let cwd = params["cwd"].as_str().filter(|s| s.starts_with('/'))
                        .ok_or_else(|| DriverError::bad_request("session_options requires absolute cwd"))?;
                    let mut body = json!({ "cwd": cwd });
                    if let Some(sid) = params["sessionId"].as_str().filter(|s| !s.is_empty()) {
                        body["sessionId"] = Value::String(sid.to_owned());
                    }
                    let (_, res) = self.require_host()?
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "session/options", body, Duration::from_secs(12))
                        .await.map_err(Self::map_io_err)?;
                    validate_session_options_response(&res).map_err(|e| DriverError::internal(e.to_string()))?;
                    Ok(res)
                }
                "close_session" => {
                    let (_, res) = self.require_host()?
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "session/close", json!({ "sessionId": key.conversation_id }), DEFAULT_RPC_TIMEOUT)
                        .await.map_err(Self::map_io_err)?;
                    Ok(res)
                }
                "extension" => {
                    let method = params["method"].as_str().filter(|s| !s.is_empty())
                        .ok_or_else(|| DriverError::bad_request("extension requires method"))?;
                    let ext_params = params.get("params").cloned().unwrap_or_else(|| json!({}));
                    let (_, res) = self.require_host()?
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, method, ext_params, DEFAULT_RPC_TIMEOUT)
                        .await.map_err(Self::map_io_err)?;
                    Ok(res)
                }
                _ => Err(DriverError::not_implemented(format!("Unsupported ACP action '{action}'"))),
            }
        })
    }
}

/// Projects a standard ACP `session/update` notification directly into `SessionStore`.
/// Covers message/thought chunks, tool_call/tool_call_update, plan, available_commands_update,
/// current_mode_update, session_info_update, config_option_update, and permission_request.
pub(crate) fn project_acp_update(store: &SessionStore, key: &SessionKey, update: &Value) {
    let msg_id = update["messageId"].as_str().filter(|s| !s.is_empty()).unwrap_or("acp-live").to_owned();
    match update["sessionUpdate"].as_str() {
        Some("agent_message_chunk") => {
            if let Some(delta) = update["content"]["text"].as_str() {
                store.apply_delta(key, SessionDelta::MessageAppend {
                    message_id: msg_id, role: "assistant".to_owned(), turn_id: None, delta: delta.to_owned(),
                });
            }
        }
        Some("user_message_chunk") => {
            if let Some(delta) = update["content"]["text"].as_str() {
                store.apply_delta(key, SessionDelta::MessageAppend {
                    message_id: update["messageId"].as_str().unwrap_or("acp-user").to_owned(),
                    role: "user".to_owned(), turn_id: None, delta: delta.to_owned(),
                });
            }
        }
        Some("agent_thought_chunk") => {
            if let Some(delta) = update["content"]["text"].as_str() {
                store.apply_delta(key, SessionDelta::ThoughtAppend {
                    message_id: msg_id, turn_id: None, delta: delta.to_owned(),
                });
            }
        }
        Some("tool_call") | Some("tool_call_update") => {
            let Some(tool_id) = update["toolCallId"].as_str().or_else(|| update["id"].as_str()).filter(|s| !s.is_empty()) else { return };
            let status = match update["status"].as_str() {
                Some("completed" | "success") => "SUCCESS",
                Some("failed" | "error") => "FAILED",
                Some("cancelled") => "TERMINATED",
                _ => "RUNNING",
            }.to_owned();
            let raw_kind = update["kind"].as_str().unwrap_or("mcp");
            let kind = match raw_kind {
                "execute" | "bash" => "bash",
                "edit" | "write" => "edit_file",
                "read" => "view_file",
                "search" | "fetch" => "search_web",
                _ => "mcp",
            }.to_owned();
            let output = update["content"].as_array()
                .map(|arr| arr.iter().filter_map(|c| c["content"]["text"].as_str().or_else(|| c["text"].as_str())).collect::<Vec<_>>().join("\n"))
                .or_else(|| update["rawOutput"].as_str().map(str::to_owned))
                .unwrap_or_default();
            store.apply_delta(key, SessionDelta::ToolRecordUpsert {
                message_id: msg_id,
                turn_id: None,
                tool: crate::session_runtime::types::ToolRecord {
                    id: tool_id.to_owned(),
                    kind,
                    name: update["title"].as_str().unwrap_or(raw_kind).to_owned(),
                    status,
                    command: update["rawInput"]["command"].as_str().or_else(|| update["title"].as_str()).map(str::to_owned),
                    output,
                    exit_code: None,
                    meta: update.clone(),
                },
            });
        }
        Some("config_option_update") => {
            if let Some(options) = update["configOptions"].as_array() {
                let parsed = options.iter().filter_map(|opt| Some(ConfigOption {
                    id: opt["id"].as_str()?.to_owned(),
                    category: opt["category"].as_str().unwrap_or("other").to_owned(),
                    label: opt["name"].as_str().unwrap_or("").to_owned(),
                    value: opt["currentValue"].clone(),
                    choices: opt["options"].as_array().cloned().unwrap_or_default(),
                })).collect();
                store.apply_delta(key, SessionDelta::ConfigUpdated { config_options: parsed });
            }
        }
        Some("plan") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "plan": update["entries"] }) });
        }
        Some("available_commands_update") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "availableCommands": update["availableCommands"] }) });
        }
        Some("current_mode_update") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "currentMode": update["currentModeId"] }) });
        }
        Some("session_info_update") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "sessionInfo": update }) });
        }
        Some("permission_request") => {
            if let Some(request_id) = update["requestId"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(key, SessionDelta::ApprovalAdded {
                    approval: ApprovalItem {
                        request_id: request_id.to_owned(),
                        kind: "acp_permission".to_owned(),
                        title: update["title"].as_str().unwrap_or("Permission").to_owned(),
                        payload: update.clone(),
                    },
                });
            }
        }
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::sync::watch;

    #[tokio::test]
    async fn acp_driver_jsonrpc_roundtrips_with_real_profile_and_history() {
        let dir = tempfile::tempdir().unwrap();
        let store = SessionStore::with_home_dir(dir.path().to_path_buf());
        let (_tx, rx) = watch::channel(false);
        let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
        host.attach_session_store(store.clone());
        let mut stdin_rx = host.attach_test_channel("exec-1", "work", None);

        // Mock ACP stdio responder loop
        let responder_host = host.clone();
        let responder = tokio::spawn(async move {
            let mut seen = Vec::new();
            while let Some(line) = stdin_rx.recv().await {
                let frame: Value = serde_json::from_str(&line).unwrap();
                let method = frame["method"].as_str().unwrap_or("").to_owned();
                seen.push(frame.clone());
                if let Some(id) = frame.get("id").filter(|v| !v.is_null()) {
                    let result = match method.as_str() {
                        "session/new" => json!({ "sessionId": "11111111-1111-1111-1111-111111111111", "configOptions": [{ "id": "thinking", "category": "reasoning", "name": "Thinking", "currentValue": true }] }),
                        "session/list" => json!({ "sessions": [{ "sessionId": "11111111-1111-1111-1111-111111111111", "title": "Work Chat", "cwd": "/repo" }] }),
                        "session/prompt" => {
                            // Emit a session/update notification under real profile "work"
                            responder_host.inject_stdout_for_test("exec-1", "work", &json!({
                                "jsonrpc": "2.0", "method": "session/update",
                                "params": { "sessionId": "11111111-1111-1111-1111-111111111111", "update": { "sessionUpdate": "agent_message_chunk", "messageId": "m1", "content": { "type": "text", "text": "ACP Live!" } } }
                            }).to_string());
                            json!({ "stopReason": "end_turn" })
                        }
                        "session/set_config_option" => json!({ "configOptions": [{ "id": "thinking", "category": "reasoning", "name": "Thinking", "currentValue": false }] }),
                        "session/set_mode" => json!({ "ok": true }),
                        "session/fork" => json!({ "sessionId": "22222222-2222-2222-2222-222222222222" }),
                        "session/delete" => json!({}),
                        _ => continue,
                    };
                    let resp = json!({ "jsonrpc": "2.0", "id": id, "result": result }).to_string();
                    assert!(responder_host.inject_stdout_for_test("exec-1", "work", &resp));
                    if method == "session/delete" {
                        break;
                    }
                }
            }
            seen
        });

        let driver = AcpDriver::with_host(host.clone(), store.clone());
        let ctx = DriverContext { profile: "work".into(), ..Default::default() };

        // 1. session/new
        let snap = driver.create_session(&ctx, json!({ "cwd": "/repo" })).await.unwrap();
        assert_eq!(snap.key.profile, "work");
        assert_eq!(snap.key.conversation_id, "11111111-1111-1111-1111-111111111111");
        assert_eq!(snap.config_options[0].value, json!(true));

        // 2. session/list
        let sessions = driver.list_sessions(&ctx).await.unwrap();
        assert_eq!(sessions.len(), 1);
        assert_eq!(sessions[0].title, "Work Chat");

        // 3. session/prompt with attachment + streamed update under "work" (not hardcoded "default")
        let att = SessionAttachment {
            name: "doc.pdf".into(),
            mime_type: Some("application/pdf".into()),
            base64: Some(BASE64.encode(b"%PDF-1.4")),
            ..Default::default()
        };
        let prompt_res = driver.send_turn(&ctx, &snap.key, json!("Inspect PDF"), vec![att], json!({}), Some(5000)).await.unwrap();
        assert_eq!(prompt_res["stopReason"], "end_turn");
        assert_eq!(store.snapshot(&snap.key).unwrap().messages[0].text, "ACP Live!");
        assert!(store.snapshot(&SessionKey::validated("default", ProviderId::Acp, &snap.key.conversation_id).unwrap()).is_none());

        // 4. Inbound permission request -> respond_approval sends JSON-RPC response
        host.inject_stdout_for_test("exec-1", "work", &json!({
            "jsonrpc": "2.0", "id": "perm-7", "method": "session/request_permission",
            "params": { "sessionId": snap.key.conversation_id, "toolCall": { "title": "Run cargo" } }
        }).to_string());
        assert_eq!(store.snapshot(&snap.key).unwrap().pending_approvals.len(), 1);
        driver.respond_approval(&ctx, &snap.key, "perm-7", Some(json!({ "optionId": "allow_once" })), None).await.unwrap();
        assert!(store.snapshot(&snap.key).unwrap().pending_approvals.is_empty());

        // 5. set_config + fork + cancel + rename/archive + delete
        driver.set_config(&ctx, &snap.key, json!({ "configId": "thinking", "value": false, "modeId": "architect" })).await.unwrap();
        assert_eq!(store.snapshot(&snap.key).unwrap().native_ext["currentMode"], "architect");
        let forked = driver.fork_session(&ctx, &snap.key, json!({ "cwd": "/repo", "agyForkStep": "step-42" })).await.unwrap();
        assert_eq!(forked.key.conversation_id, "22222222-2222-2222-2222-222222222222");
        driver.cancel_turn(&ctx, &snap.key).await.unwrap();
        driver.rename_session(&ctx, &snap.key, "Renamed".into()).await.unwrap();
        driver.archive_session(&ctx, &snap.key, true).await.unwrap();
        driver.delete_session(&ctx, &snap.key).await.unwrap();

        drop(driver);
        drop(host);
        let seen = responder.await.unwrap();
        assert!(seen.iter().any(|f| f["method"] == "session/prompt" && f["params"]["prompt"][1]["resource"]["blob"].is_string()));
        assert!(seen.iter().any(|f| f["id"] == "perm-7" && f["result"]["outcome"]["optionId"] == "allow_once"));
        assert!(seen.iter().any(|f| f["method"] == "session/cancel"));
        assert!(seen.iter().any(|f| f["method"] == "session/fork" && f["params"]["_meta"]["jetbrains"]["air"]["fork"]["messageId"] == "step-42"));
    }

    #[tokio::test]
    async fn acp_driver_rejects_dispatch_without_host_no_fake_stub() {
        let store = SessionStore::new();
        let driver = AcpDriver::new(store);
        let ctx = DriverContext { profile: "default".into(), ..Default::default() };
        let key = SessionKey::validated("default", ProviderId::Acp, "s1").unwrap();
        assert!(driver.send_turn(&ctx, &key, json!("hi"), vec![], json!({}), None).await.is_err());
        assert!(driver.cancel_turn(&ctx, &key).await.is_err());
    }
}
