//! Direct native HTTP OpenCode ProviderDriver (zero intermediate layers).

use crate::{
    opencode_proxy::OpenCodeProxy,
    session_runtime::{
        driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
        store::SessionStore,
        types::{
            now_ms, ProviderId, RunPhase, RunState, SessionDelta, SessionKey, SessionMessage,
            SessionSnapshot, SessionSummary,
        },
    },
};
use futures_util::StreamExt;
use reqwest::Client;
use serde_json::{json, Value};
use std::{
    collections::HashSet,
    sync::{Arc, Mutex},
    time::Duration,
};

pub struct OpenCodeDriver {
    proxy: OpenCodeProxy,
    store: SessionStore,
    attached_sse: Arc<Mutex<HashSet<(u16, String)>>>,
}

impl OpenCodeDriver {
    pub fn new(proxy: OpenCodeProxy, store: SessionStore) -> Self {
        Self {
            proxy,
            store,
            attached_sse: Arc::new(Mutex::new(HashSet::new())),
        }
    }

    fn upstream(&self, ctx: &DriverContext) -> Result<(String, String, Client), DriverError> {
        let (port, password, client) = self
            .proxy
            .resolve_upstream(ctx.opencode_generation.as_deref())
            .ok_or_else(|| DriverError::unavailable("OpenCode upstream is not active"))?;
        self.ensure_sse_bridge(port, &password, &client, &ctx.profile);
        Ok((format!("http://127.0.0.1:{port}"), password, client))
    }

    /// Spawns at most one background SSE reader per (OpenCode port, profile) and projects
    /// live native OpenCode events directly into `SessionStore`.
    fn ensure_sse_bridge(&self, port: u16, password: &str, client: &Client, profile: &str) {
        let key = (port, profile.to_owned());
        {
            let mut guard = self.attached_sse.lock().unwrap();
            if !guard.insert(key.clone()) {
                return;
            }
        }
        let store = self.store.clone();
        let attached = self.attached_sse.clone();
        let client = client.clone();
        let password = password.to_owned();
        let profile = profile.to_owned();
        tokio::spawn(async move {
            let url = format!("http://127.0.0.1:{port}/event");
            if let Ok(resp) = client
                .get(&url)
                .basic_auth("opencode", Some(&password))
                .header("accept", "text/event-stream")
                .send()
                .await
            {
                let mut stream = resp.bytes_stream();
                let mut buf = String::new();
                while let Some(Ok(chunk)) = stream.next().await {
                    if let Ok(text) = std::str::from_utf8(&chunk) {
                        buf.push_str(text);
                        while let Some(pos) = buf.find('\n') {
                            let line = buf[..pos].trim_end_matches('\r').to_owned();
                            buf.drain(..=pos);
                            if let Some(data) = line.strip_prefix("data:") {
                                if let Ok(ev) = serde_json::from_str::<Value>(data.trim()) {
                                    project_opencode_sse_event(&store, &profile, &ev);
                                }
                            }
                        }
                    }
                }
            }
            attached.lock().unwrap().remove(&key);
        });
    }
}

impl ProviderDriver for OpenCodeDriver {
    fn id(&self) -> ProviderId {
        ProviderId::Opencode
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let (base, password, client) = self.upstream(ctx)?;
            let resp = client
                .get(format!("{base}/session"))
                .basic_auth("opencode", Some(&password))
                .timeout(Duration::from_secs(20))
                .send()
                .await
                .map_err(|e| DriverError::unavailable(e.to_string()))?;
            let rows: Vec<Value> = resp
                .json()
                .await
                .map_err(|e| DriverError::internal(e.to_string()))?;
            let mut out = Vec::with_capacity(rows.len());
            for row in rows {
                let Some(id) = row["id"].as_str().filter(|s| !s.is_empty()) else {
                    continue;
                };
                let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Opencode, id) else {
                    continue;
                };
                let title = row["title"].as_str().unwrap_or("OpenCode").to_owned();
                let cwd = row["directory"].as_str().map(str::to_owned);
                let updated_at_ms = row["time"]["updated"]
                    .as_i64()
                    .or_else(|| row["time"]["created"].as_i64())
                    .unwrap_or_else(now_ms);
                out.push(SessionSummary {
                    key,
                    title,
                    cwd,
                    updated_at_ms,
                    phase: RunPhase::Idle,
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
            let (base, password, client) = self.upstream(ctx)?;
            let body = if params.is_object() { params } else { json!({}) };
            let resp = client
                .post(format!("{base}/session"))
                .basic_auth("opencode", Some(&password))
                .json(&body)
                .timeout(Duration::from_secs(30))
                .send()
                .await
                .map_err(|e| DriverError::unavailable(e.to_string()))?;
            let created: Value = resp
                .json()
                .await
                .map_err(|e| DriverError::internal(e.to_string()))?;
            let id = created["id"]
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("OpenCode returned no session id"))?;
            let key = SessionKey::validated(&ctx.profile, ProviderId::Opencode, id)
                .map_err(DriverError::internal)?;
            let mut snap = SessionSnapshot::empty(key);
            snap.native_ext = created;
            Ok(self.store.replace_snapshot(snap))
        })
    }

    fn resume_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        _params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let (base, password, client) = self.upstream(ctx)?;
            let resp = client
                .get(format!("{base}/session/{}/message", key.conversation_id))
                .basic_auth("opencode", Some(&password))
                .timeout(Duration::from_secs(30))
                .send()
                .await
                .map_err(|e| DriverError::unavailable(e.to_string()))?;
            let items: Vec<Value> = resp
                .json()
                .await
                .map_err(|e| DriverError::internal(e.to_string()))?;
            let snap = parse_opencode_messages(key, &items);
            Ok(self.store.replace_snapshot(snap))
        })
    }

    fn send_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        mut params: Value,
        timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let (base, password, client) = self.upstream(ctx)?;
            if !params.is_object() {
                params = json!({});
            }
            if !input.is_null() {
                if let Some(text) = input.as_str() {
                    params["parts"] = json!([{ "type": "text", "text": text }]);
                } else if input.is_array() {
                    params["parts"] = input;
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
            let limit = Duration::from_millis(timeout_ms.unwrap_or(60_000).clamp(1, 600_000));
            let resp = client
                .post(format!("{base}/session/{}/prompt_async", key.conversation_id))
                .basic_auth("opencode", Some(&password))
                .json(&params)
                .timeout(limit)
                .send()
                .await
                .map_err(|e| DriverError::unavailable(e.to_string()))?;
            if !resp.status().is_success() {
                return Err(DriverError::internal(format!(
                    "OpenCode prompt_async HTTP {}",
                    resp.status()
                )));
            }
            Ok(json!({ "accepted": true }))
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let (base, password, client) = self.upstream(ctx)?;
            let resp = client
                .post(format!("{base}/session/{}/abort", key.conversation_id))
                .basic_auth("opencode", Some(&password))
                .json(&json!({}))
                .timeout(Duration::from_secs(20))
                .send()
                .await
                .map_err(|e| DriverError::unavailable(e.to_string()))?;
            if !resp.status().is_success() {
                return Err(DriverError::internal(format!(
                    "OpenCode abort HTTP {}",
                    resp.status()
                )));
            }
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState::default(),
                },
            );
            Ok(json!({ "aborted": true }))
        })
    }

    fn respond_approval<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        request_id: &'a str,
        result: Option<Value>,
        _error: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let (base, password, client) = self.upstream(ctx)?;
            let body = result.unwrap_or_else(|| json!({ "response": "reject" }));
            let resp = client
                .post(format!(
                    "{base}/session/{}/permissions/{request_id}",
                    key.conversation_id
                ))
                .basic_auth("opencode", Some(&password))
                .json(&body)
                .timeout(Duration::from_secs(20))
                .send()
                .await
                .map_err(|e| DriverError::unavailable(e.to_string()))?;
            if !resp.status().is_success() {
                return Err(DriverError::internal(format!(
                    "OpenCode permission reply HTTP {}",
                    resp.status()
                )));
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
        ctx: &'a DriverContext,
        _key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let (base, password, client) = self.upstream(ctx)?;
            let resp = client
                .patch(format!("{base}/config"))
                .basic_auth("opencode", Some(&password))
                .json(&patch)
                .timeout(Duration::from_secs(20))
                .send()
                .await
                .map_err(|e| DriverError::unavailable(e.to_string()))?;
            if !resp.status().is_success() {
                return Err(DriverError::internal(format!(
                    "OpenCode config patch HTTP {}",
                    resp.status()
                )));
            }
            Ok(resp.json().await.unwrap_or_else(|_| json!({ "ok": true })))
        })
    }
}

pub(crate) fn parse_opencode_messages(key: &SessionKey, items: &[Value]) -> SessionSnapshot {
    let mut snap = SessionSnapshot::empty(key.clone());
    for item in items {
        let info = &item["info"];
        let id = info["id"]
            .as_str()
            .filter(|s| !s.is_empty())
            .unwrap_or("opencode-msg")
            .to_owned();
        let role = info["role"].as_str().unwrap_or("assistant").to_owned();
        let text = item["parts"]
            .as_array()
            .map(|parts| {
                parts
                    .iter()
                    .filter(|p| p["type"].as_str() == Some("text"))
                    .filter_map(|p| p["text"].as_str())
                    .collect::<Vec<_>>()
                    .join("\n")
            })
            .unwrap_or_default();
        snap.messages.push(SessionMessage {
            id,
            role,
            text,
            thought: None,
            tool_calls: Vec::new(),
            turn_id: None,
            streaming: false,
            meta: Value::Null,
            updated_at_ms: info["time"]["created"].as_i64().unwrap_or_else(now_ms),
        });
    }
    snap
}

/// Projects a native OpenCode `/event` SSE JSON payload directly into `SessionStore`.
pub(crate) fn project_opencode_sse_event(store: &SessionStore, profile: &str, ev: &Value) {
    let props = &ev["properties"];
    let session_id = props["sessionID"]
        .as_str()
        .or_else(|| props["part"]["sessionID"].as_str())
        .or_else(|| props["info"]["sessionID"].as_str())
        .filter(|s| !s.is_empty());
    let Some(session_id) = session_id else {
        return;
    };
    let Ok(key) = SessionKey::validated(profile, ProviderId::Opencode, session_id) else {
        return;
    };

    match ev["type"].as_str() {
        Some("message.part.updated") => {
            let part = &props["part"];
            if part["type"].as_str() == Some("text") {
                let msg_id = part["messageID"]
                    .as_str()
                    .or_else(|| part["id"].as_str())
                    .unwrap_or("opencode-live")
                    .to_owned();
                if let Some(delta) = props["delta"].as_str().filter(|s| !s.is_empty()) {
                    store.apply_delta(
                        &key,
                        SessionDelta::MessageAppend {
                            message_id: msg_id,
                            role: "assistant".to_owned(),
                            turn_id: None,
                            delta: delta.to_owned(),
                        },
                    );
                } else if let Some(text) = part["text"].as_str() {
                    store.apply_delta(
                        &key,
                        SessionDelta::MessageUpsert {
                            message: SessionMessage {
                                id: msg_id,
                                role: "assistant".to_owned(),
                                text: text.to_owned(),
                                thought: None,
                                tool_calls: Vec::new(),
                                turn_id: None,
                                streaming: true,
                                meta: Value::Null,
                                updated_at_ms: now_ms(),
                            },
                        },
                    );
                }
            }
        }
        Some("session.status") => {
            let status_type = props["status"]["type"].as_str().unwrap_or("idle");
            let phase = match status_type {
                "busy" | "running" => RunPhase::Running,
                "error" => RunPhase::Error,
                _ => RunPhase::Idle,
            };
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase,
                        active_turn_id: None,
                        status_text: None,
                        error: props["status"]["message"].as_str().map(str::to_owned),
                    },
                },
            );
        }
        Some("session.idle") => {
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState::default(),
                },
            );
        }
        Some("permission.updated") => {
            if let Some(request_id) = props["id"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    &key,
                    SessionDelta::ApprovalAdded {
                        approval: crate::session_runtime::types::ApprovalItem {
                            request_id: request_id.to_owned(),
                            kind: props["type"].as_str().unwrap_or("opencode_permission").to_owned(),
                            title: props["title"].as_str().unwrap_or("Permission").to_owned(),
                            payload: props.clone(),
                        },
                    },
                );
            }
        }
        _ => {}
    }
}
