//! Minimal Claude ProviderDriver backed directly by `claude_stdio::Host`.

use crate::{
    claude_stdio,
    session_runtime::{
        driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
        store::SessionStore,
        types::{
            now_ms, ApprovalItem, ProviderId, RunPhase, RunState, SessionDelta, SessionKey,
            SessionMessage, SessionSnapshot, SessionSummary, UsageSummary,
        },
    },
};
use serde_json::{json, Value};
use std::{
    collections::HashSet,
    sync::{Arc, Mutex},
};

pub struct ClaudeDriver {
    host: claude_stdio::Host,
    store: SessionStore,
    attached: Arc<Mutex<HashSet<(u64, SessionKey)>>>,
}

impl ClaudeDriver {
    pub fn new(host: claude_stdio::Host, store: SessionStore) -> Self {
        Self {
            host,
            store,
            attached: Arc::new(Mutex::new(HashSet::new())),
        }
    }

    async fn ensure_event_bridge(&self, key: &SessionKey) {
        let Ok((generation, mut rx)) = self.host.watch_events(&key.conversation_id).await else {
            return;
        };
        let guard_key = (generation, key.clone());
        {
            let mut guard = self.attached.lock().unwrap();
            if !guard.insert(guard_key.clone()) {
                return;
            }
        }
        let store = self.store.clone();
        let attached = self.attached.clone();
        let session_key = key.clone();
        tokio::spawn(async move {
            while let Some(ev) = rx.recv().await {
                project_claude_stream_event(&store, &session_key, &ev);
            }
            attached.lock().unwrap().remove(&guard_key);
        });
    }
}

impl ProviderDriver for ClaudeDriver {
    fn id(&self) -> ProviderId {
        ProviderId::Claude
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let ids = self.host.session_ids().await;
            let mut out = Vec::with_capacity(ids.len());
            for id in ids {
                let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Claude, &id) else {
                    continue;
                };
                let phase = self
                    .store
                    .snapshot(&key)
                    .map_or(RunPhase::Idle, |s| s.run_state.phase);
                out.push(SessionSummary {
                    title: id.clone(),
                    key,
                    cwd: None,
                    updated_at_ms: now_ms(),
                    phase,
                    native_ext: Value::Null,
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
            let id = params["conversationId"]
                .as_str()
                .or_else(|| params["id"].as_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::bad_request("Claude create requires conversationId"))?;
            let key = SessionKey::validated(&ctx.profile, ProviderId::Claude, id)
                .map_err(DriverError::bad_request)?;
            Ok(self.store.replace_snapshot(SessionSnapshot::empty(key)))
        })
    }

    fn resume_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        _params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            if let Ok(events) = self.host.snapshot_events(&key.conversation_id).await {
                for ev in &events {
                    project_claude_stream_event(&self.store, key, ev);
                }
            }
            self.ensure_event_bridge(key).await;
            Ok(self.store.snapshot_or_empty(key))
        })
    }

    fn send_turn<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        params: Value,
        _timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let frame = if input.is_object() && input["type"].as_str() == Some("user") {
                input
            } else if let Some(text) = input.as_str().filter(|s| !s.is_empty()) {
                json!({
                    "type": "user",
                    "message": { "role": "user", "content": text }
                })
            } else if params.is_object() && params["type"].as_str() == Some("user") {
                params
            } else {
                return Err(DriverError::bad_request(
                    "Claude send requires text input or native user frame",
                ));
            };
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
            self.ensure_event_bridge(key).await;
            self.host
                .send_frame(&key.conversation_id, frame)
                .await
                .map_err(map_io_err)?;
            Ok(json!({ "dispatched": true }))
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let interrupt = json!({
                "type": "control_request",
                "request_id": format!("interrupt-{}", now_ms()),
                "request": { "subtype": "interrupt" }
            });
            self.host
                .send_frame(&key.conversation_id, interrupt)
                .await
                .map_err(map_io_err)?;
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Cancelling,
                        active_turn_id: None,
                        status_text: Some("Interrupting".to_owned()),
                        error: None,
                    },
                },
            );
            Ok(json!({ "interrupted": true }))
        })
    }

    fn respond_approval<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        request_id: &'a str,
        result: Option<Value>,
        error: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let response = match (result, error) {
                (Some(res), None) => json!({
                    "subtype": "success",
                    "request_id": request_id,
                    "response": res
                }),
                (_, Some(err)) => json!({
                    "subtype": "error",
                    "request_id": request_id,
                    "error": err.as_str().unwrap_or("denied")
                }),
                (None, None) => {
                    return Err(DriverError::bad_request(
                        "Claude approval requires result or error",
                    ))
                }
            };
            let frame = json!({
                "type": "control_response",
                "response": response
            });
            self.ensure_event_bridge(key).await;
            self.host
                .send_frame(&key.conversation_id, frame)
                .await
                .map_err(map_io_err)?;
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
            if !patch.is_object() {
                return Err(DriverError::bad_request("Claude config patch must be a JSON object"));
            }
            let frame = json!({
                "type": "control_request",
                "request_id": format!("cfg-{}", now_ms()),
                "request": patch
            });
            self.ensure_event_bridge(key).await;
            self.host
                .send_frame(&key.conversation_id, frame)
                .await
                .map_err(map_io_err)?;
            Ok(json!({ "dispatched": true }))
        })
    }
}

fn map_io_err(err: std::io::Error) -> DriverError {
    if err.kind() == std::io::ErrorKind::NotFound {
        DriverError::unavailable(err.to_string())
    } else {
        DriverError::internal(err.to_string())
    }
}

/// Projects a native Claude stream-json event directly into `SessionStore`.
pub(crate) fn project_claude_stream_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    match ev["type"].as_str() {
        Some("stream_event") => {
            let inner = &ev["event"];
            if inner["type"].as_str() == Some("content_block_delta")
                && inner["delta"]["type"].as_str() == Some("text_delta")
            {
                if let Some(delta) = inner["delta"]["text"].as_str() {
                    let msg_id = ev["uuid"]
                        .as_str()
                        .unwrap_or("claude-live")
                        .to_owned();
                    store.apply_delta(
                        key,
                        SessionDelta::MessageAppend {
                            message_id: msg_id,
                            role: "assistant".to_owned(),
                            turn_id: None,
                            delta: delta.to_owned(),
                        },
                    );
                }
            }
        }
        Some("assistant") => {
            let msg = &ev["message"];
            let id = msg["id"]
                .as_str()
                .or_else(|| ev["uuid"].as_str())
                .unwrap_or("claude-assistant")
                .to_owned();
            let text = msg["content"]
                .as_array()
                .map(|blocks| {
                    blocks
                        .iter()
                        .filter(|b| b["type"].as_str() == Some("text"))
                        .filter_map(|b| b["text"].as_str())
                        .collect::<Vec<_>>()
                        .join("\n")
                })
                .unwrap_or_default();
            store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id,
                        role: "assistant".to_owned(),
                        text,
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: None,
                        streaming: false,
                        meta: Value::Null,
                        updated_at_ms: now_ms(),
                    },
                },
            );
        }
        Some("control_request") => {
            if let Some(request_id) = ev["request_id"].as_str().filter(|s| !s.is_empty()) {
                let kind = ev["request"]["subtype"]
                    .as_str()
                    .unwrap_or("control_request")
                    .to_owned();
                store.apply_delta(
                    key,
                    SessionDelta::ApprovalAdded {
                        approval: ApprovalItem {
                            request_id: request_id.to_owned(),
                            title: kind.clone(),
                            kind,
                            payload: ev["request"].clone(),
                        },
                    },
                );
            }
        }
        Some("result") => {
            let is_error = ev["is_error"].as_bool().unwrap_or(false);
            if let Some(usage) = ev["usage"].as_object() {
                let input = usage.get("input_tokens").and_then(Value::as_u64).unwrap_or(0);
                let output = usage.get("output_tokens").and_then(Value::as_u64).unwrap_or(0);
                let cached = usage
                    .get("cache_read_input_tokens")
                    .and_then(Value::as_u64)
                    .unwrap_or(0);
                store.apply_delta(
                    key,
                    SessionDelta::UsageUpdated {
                        usage: UsageSummary {
                            input_tokens: input,
                            output_tokens: output,
                            cached_input_tokens: cached,
                            total_tokens: input + output,
                        },
                    },
                );
            }
            let run_state = if is_error {
                RunState {
                    phase: RunPhase::Error,
                    active_turn_id: None,
                    status_text: None,
                    error: ev["result"].as_str().map(str::to_owned),
                }
            } else {
                RunState::default()
            };
            store.apply_delta(key, SessionDelta::RunStateChanged { run_state });
        }
        _ => {}
    }
}
