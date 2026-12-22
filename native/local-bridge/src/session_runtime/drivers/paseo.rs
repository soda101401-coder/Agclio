//! Minimal native Paseo ProviderDriver backed by Paseo daemon HTTP API & SessionStore.

use super::stream_pump::spawn_line_stream_pump;
use crate::session_runtime::{
    driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
    store::SessionStore,
    types::{
        now_ms, ProviderId, RunPhase, RunState, SessionDelta, SessionKey, SessionMessage,
        SessionSnapshot, SessionSummary,
    },
};
use reqwest::Client;
use serde_json::{json, Value};
use std::{
    collections::HashSet,
    sync::{Arc, Mutex},
    time::Duration,
};

pub struct PaseoDriver {
    store: SessionStore,
    client: Client,
    attached_streams: Arc<Mutex<HashSet<(String, SessionKey)>>>,
}

impl PaseoDriver {
    pub fn new(store: SessionStore) -> Self {
        let client = Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(30))
            .build()
            .unwrap_or_default();
        Self {
            store,
            client,
            attached_streams: Arc::new(Mutex::new(HashSet::new())),
        }
    }

    fn ensure_stream_pump(&self, key: &SessionKey, params: &Value) {
        let Some(base_url) = params["paseoBaseUrl"].as_str().filter(|s| !s.is_empty()) else {
            return;
        };
        let default_path = format!("/api/agents/{}/events", key.conversation_id);
        let stream_path = params["streamPath"]
            .as_str()
            .filter(|s| !s.is_empty())
            .unwrap_or(&default_path);
        let url = format!("{}{}", base_url.trim_end_matches('/'), stream_path);
        let mut req = self.client.get(&url).header("accept", "text/event-stream");
        if let Some(token) = params["token"].as_str().filter(|s| !s.is_empty()) {
            req = req.bearer_auth(token);
        }
        let store = self.store.clone();
        let target_key = key.clone();
        spawn_line_stream_pump(
            self.attached_streams.clone(),
            (url, key.clone()),
            req,
            move |ev| project_paseo_event(&store, &target_key, ev),
        );
    }

    async fn post_paseo(
        &self,
        params: &Value,
        path: &str,
        body: Value,
    ) -> Result<Option<Value>, DriverError> {
        let Some(base_url) = params["paseoBaseUrl"].as_str().filter(|s| !s.is_empty()) else {
            return Ok(None);
        };
        let url = format!("{}{}", base_url.trim_end_matches('/'), path);
        let mut req = self.client.post(url).json(&body);
        if let Some(token) = params["token"].as_str().filter(|s| !s.is_empty()) {
            req = req.bearer_auth(token);
        }
        let resp = req
            .send()
            .await
            .map_err(|e| DriverError::unavailable(e.to_string()))?;
        if !resp.status().is_success() {
            return Err(DriverError::internal(format!(
                "Paseo {path} HTTP {}",
                resp.status()
            )));
        }
        Ok(Some(resp.json().await.unwrap_or_else(|_| json!({ "ok": true }))))
    }
}

impl ProviderDriver for PaseoDriver {
    fn id(&self) -> ProviderId {
        ProviderId::Paseo
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let keys = self.store.list_keys_for(&ctx.profile, Some(ProviderId::Paseo));
            Ok(keys
                .into_iter()
                .map(|key| {
                    let phase = self
                        .store
                        .snapshot(&key)
                        .map_or(RunPhase::Idle, |s| s.run_state.phase);
                    SessionSummary {
                        title: key.conversation_id.clone(),
                        key,
                        cwd: None,
                        updated_at_ms: now_ms(),
                        phase,
                        native_ext: Value::Null,
                    }
                })
                .collect())
        })
    }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let id = if let Some(resp) = self.post_paseo(&params, "/api/agents", params.clone()).await? {
                resp["id"]
                    .as_str()
                    .or_else(|| resp["agentId"].as_str())
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| DriverError::internal("Paseo returned no agent id"))?
                    .to_owned()
            } else {
                params["agentId"]
                    .as_str()
                    .or_else(|| params["conversationId"].as_str())
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| DriverError::bad_request("Paseo create requires agentId or paseoBaseUrl"))?
                    .to_owned()
            };
            let key = SessionKey::validated(&ctx.profile, ProviderId::Paseo, id)
                .map_err(DriverError::bad_request)?;
            Ok(self.store.replace_snapshot(SessionSnapshot::empty(key)))
        })
    }

    fn resume_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            self.ensure_stream_pump(key, &params);
            Ok(self.store.snapshot_or_empty(key))
        })
    }

    fn send_turn<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        _attachments: Vec<crate::session_runtime::types::SessionAttachment>,
        params: Value,
        _timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Running,
                        active_turn_id: None,
                        status_text: None,
                        error: None,
                    },
                },
            );
            self.ensure_stream_pump(key, &params);
            let path = format!("/api/agents/{}/messages", key.conversation_id);
            if let Some(resp) = self
                .post_paseo(&params, &path, json!({ "input": input }))
                .await?
            {
                return Ok(resp);
            }
            Ok(json!({ "dispatched": true }))
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState::default(),
                },
            );
            Ok(json!({ "stopped": true }))
        })
    }

    fn respond_approval<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        request_id: &'a str,
        _result: Option<Value>,
        _error: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.store.apply_delta(
                key,
                SessionDelta::ApprovalResolved {
                    request_id: request_id.to_owned(),
                },
            );
            Ok(json!({ "resolved": request_id }))
        })
    }

    fn set_config<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "paseoConfig": patch }),
                },
            );
            Ok(json!({ "updated": true }))
        })
    }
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
                        meta: ev["meta"].clone(),
                        updated_at_ms: now_ms(),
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
                        text: ev["summary"].as_str().unwrap_or("Context compacted").to_owned(),
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: None,
                        streaming: false,
                        meta: ev.clone(),
                        updated_at_ms: now_ms(),
                    },
                },
            );
        }
        Some("permission_request") => {
            if let Some(request_id) = ev["requestId"].as_str().or_else(|| ev["id"].as_str()) {
                store.apply_delta(
                    key,
                    SessionDelta::ApprovalAdded {
                        approval: crate::session_runtime::types::ApprovalItem {
                            request_id: request_id.to_owned(),
                            kind: "paseo_permission".to_owned(),
                            title: ev["title"].as_str().unwrap_or("Paseo Permission").to_owned(),
                            payload: ev.clone(),
                        },
                    },
                );
            }
        }
        Some("status") | Some("agent_status") => {
            let phase = match ev["status"].as_str() {
                Some("running") => RunPhase::Running,
                Some("error") => RunPhase::Error,
                _ => RunPhase::Idle,
            };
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
