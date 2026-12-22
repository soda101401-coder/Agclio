//! Minimal native AGY Hub ProviderDriver (ConnectRPC direct call + SessionStore projection).

use super::stream_pump::spawn_line_stream_pump;
use crate::session_runtime::{
    driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
    store::SessionStore,
    types::{
        now_ms, ApprovalItem, ContextWindowState, ProviderId, RunPhase, RunState, SessionDelta,
        SessionKey, SessionMessage, SessionSnapshot, SessionSummary, UsageSummary,
    },
};
use reqwest::Client;
use serde_json::{json, Value};
use std::{
    collections::HashSet,
    sync::{Arc, Mutex},
    time::Duration,
};

pub struct AgyDriver {
    store: SessionStore,
    client: Client,
    attached_streams: Arc<Mutex<HashSet<(String, SessionKey)>>>,
}

impl AgyDriver {
    pub fn new(store: SessionStore) -> Self {
        let client = Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(60))
            .build()
            .unwrap_or_default();
        Self {
            store,
            client,
            attached_streams: Arc::new(Mutex::new(HashSet::new())),
        }
    }

    fn ensure_stream_pump(&self, key: &SessionKey, params: &Value) {
        let Some(base_url) = params["hubBaseUrl"].as_str().filter(|s| !s.is_empty()) else {
            return;
        };
        let stream_path = params["streamPath"]
            .as_str()
            .filter(|s| !s.is_empty())
            .unwrap_or("/api/agy/events");
        let url = format!("{}{}", base_url.trim_end_matches('/'), stream_path);
        let mut req = self.client.get(&url).header("accept", "text/event-stream");
        if let Some(csrf) = params["csrfToken"].as_str().filter(|s| !s.is_empty()) {
            req = req.header("x-codeium-csrf-token", csrf);
        }
        let store = self.store.clone();
        let target_key = key.clone();
        spawn_line_stream_pump(
            self.attached_streams.clone(),
            (url, key.clone()),
            req,
            move |ev| project_agy_event(&store, &target_key, ev),
        );
    }

    async fn call_hub(
        &self,
        params: &Value,
        method: &str,
        body: Value,
    ) -> Result<Option<Value>, DriverError> {
        let Some(base_url) = params["hubBaseUrl"].as_str().filter(|s| !s.is_empty()) else {
            return Ok(None);
        };
        let url = format!(
            "{}/exa.language_server_pb.LanguageServerService/{method}",
            base_url.trim_end_matches('/')
        );
        let mut req = self.client.post(url).json(&body);
        if let Some(csrf) = params["csrfToken"].as_str().filter(|s| !s.is_empty()) {
            req = req.header("x-codeium-csrf-token", csrf);
        }
        let resp = req
            .send()
            .await
            .map_err(|e| DriverError::unavailable(e.to_string()))?;
        if !resp.status().is_success() {
            return Err(DriverError::internal(format!(
                "AGY Hub {method} HTTP {}",
                resp.status()
            )));
        }
        Ok(Some(resp.json().await.unwrap_or_else(|_| json!({}))))
    }
}

impl ProviderDriver for AgyDriver {
    fn id(&self) -> ProviderId {
        ProviderId::Agy
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let keys = self.store.list_keys_for(&ctx.profile, Some(ProviderId::Agy));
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
            let id = if let Some(resp) = self.call_hub(&params, "StartCascade", params.clone()).await? {
                resp["cascadeId"]
                    .as_str()
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| DriverError::internal("AGY StartCascade returned no cascadeId"))?
                    .to_owned()
            } else {
                params["cascadeId"]
                    .as_str()
                    .or_else(|| params["conversationId"].as_str())
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| DriverError::bad_request("AGY create requires cascadeId or hubBaseUrl"))?
                    .to_owned()
            };
            let key = SessionKey::validated(&ctx.profile, ProviderId::Agy, id)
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
        mut params: Value,
        _timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            if !params.is_object() {
                params = json!({});
            }
            params["cascadeId"] = json!(key.conversation_id);
            if !input.is_null() && params.get("items").is_none() {
                if let Some(text) = input.as_str() {
                    params["items"] = json!([{ "text": text }]);
                } else {
                    params["items"] = input;
                }
            }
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
            if let Some(resp) = self
                .call_hub(&params, "SendUserCascadeMessage", params.clone())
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
            Ok(json!({ "cancelled": true }))
        })
    }

    fn respond_approval<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        request_id: &'a str,
        result: Option<Value>,
        _error: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            if let Some(params) = result.as_ref().filter(|v| v.is_object()) {
                let _ = self
                    .call_hub(params, "HandleCascadeUserInteraction", params.clone())
                    .await?;
            }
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
                    patch: json!({ "config": patch }),
                },
            );
            Ok(json!({ "updated": true }))
        })
    }
}

/// Projects an AGY trajectory/step event directly into `SessionStore`.
pub(crate) fn project_agy_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    match ev["type"].as_str() {
        Some("message_delta") => {
            if let Some(delta) = ev["delta"].as_str() {
                store.apply_delta(
                    key,
                    SessionDelta::MessageAppend {
                        message_id: ev["id"].as_str().unwrap_or("agy-live").to_owned(),
                        role: ev["role"].as_str().unwrap_or("assistant").to_owned(),
                        turn_id: ev["turnId"].as_str().map(str::to_owned),
                        delta: delta.to_owned(),
                    },
                );
            }
        }
        Some("thinking_delta") => {
            if let Some(delta) = ev["delta"].as_str() {
                store.apply_delta(
                    key,
                    SessionDelta::ThoughtAppend {
                        message_id: ev["id"].as_str().unwrap_or("agy-live").to_owned(),
                        turn_id: ev["turnId"].as_str().map(str::to_owned),
                        delta: delta.to_owned(),
                    },
                );
            }
        }
        Some("tool_call") => {
            if let Some(tool_id) = ev["toolId"].as_str().or_else(|| ev["id"].as_str()) {
                store.apply_delta(
                    key,
                    SessionDelta::ToolRecordUpsert {
                        message_id: ev["messageId"].as_str().unwrap_or("agy-live").to_owned(),
                        turn_id: ev["turnId"].as_str().map(str::to_owned),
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
        Some("message") => {
            let id = ev["id"].as_str().unwrap_or("agy-msg").to_owned();
            let role = ev["role"].as_str().unwrap_or("assistant").to_owned();
            let text = ev["text"].as_str().unwrap_or("").to_owned();
            store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id,
                        role,
                        text,
                        thought: ev["thought"].as_str().map(str::to_owned),
                        tool_calls: Vec::new(),
                        turn_id: ev["turnId"].as_str().map(str::to_owned),
                        streaming: ev["streaming"].as_bool().unwrap_or(false),
                        meta: ev["meta"].clone(),
                        updated_at_ms: now_ms(),
                    },
                },
            );
        }
        Some("approval") => {
            if let Some(request_id) = ev["requestId"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    key,
                    SessionDelta::ApprovalAdded {
                        approval: ApprovalItem {
                            request_id: request_id.to_owned(),
                            kind: ev["kind"].as_str().unwrap_or("agy_interaction").to_owned(),
                            title: ev["title"].as_str().unwrap_or("Approval").to_owned(),
                            payload: ev["payload"].clone(),
                        },
                    },
                );
            }
        }
        Some("approval_resolved") => {
            if let Some(request_id) = ev["requestId"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    key,
                    SessionDelta::ApprovalResolved {
                        request_id: request_id.to_owned(),
                    },
                );
            }
        }
        Some("usage") => {
            let input = ev["inputTokens"].as_u64().unwrap_or(0);
            let output = ev["outputTokens"].as_u64().unwrap_or(0);
            let cached = ev["cachedInputTokens"].as_u64().unwrap_or(0);
            let total = ev["totalTokens"].as_u64().unwrap_or(input + output);
            store.apply_delta(
                key,
                SessionDelta::UsageUpdated {
                    usage: UsageSummary {
                        input_tokens: input,
                        output_tokens: output,
                        cached_input_tokens: cached,
                        total_tokens: total,
                    },
                },
            );
            if let Some(max_tokens) = ev["maxTokens"].as_u64().filter(|&m| m > 0) {
                store.apply_delta(
                    key,
                    SessionDelta::ContextUpdated {
                        context_state: ContextWindowState {
                            used_tokens: total,
                            max_tokens,
                            percent: Some(((total as f64 / max_tokens as f64) * 100.0) as f32),
                        },
                    },
                );
            }
        }
        _ => {}
    }
}
