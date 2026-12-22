//! Codex ProviderDriver backed directly by the native Rust Codex stdio host.

use crate::{
    codex_host,
    codex_stdio::{self, Codex},
    session_runtime::{
        driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
        store::SessionStore,
        types::{
            now_ms, ApprovalItem, ContextWindowState, ProviderId, RunPhase, RunState, SessionDelta,
            SessionKey, SessionMessage, SessionSnapshot, SessionSummary, UsageSummary,
        },
    },
};
use serde_json::{json, Value};
use std::{
    collections::HashSet,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::time::Instant;

#[derive(Clone)]
pub enum CodexSource {
    Direct(Codex),
    Hosted(codex_host::Host),
}

pub struct CodexDriver {
    source: CodexSource,
    store: SessionStore,
    attached_generations: Arc<Mutex<HashSet<(u64, String)>>>,
}

impl CodexDriver {
    pub fn new(source: CodexSource, store: SessionStore) -> Self {
        Self {
            source,
            store,
            attached_generations: Arc::new(Mutex::new(HashSet::new())),
        }
    }

    fn resolve_codex(&self, ctx: &DriverContext) -> Result<Codex, DriverError> {
        let codex = match &self.source {
            CodexSource::Direct(codex) => codex.clone(),
            CodexSource::Hosted(host) => host
                .resolve(ctx.codex_generation, ctx.instance_id.as_deref())
                .map_err(|err| {
                    if err.kind() == std::io::ErrorKind::InvalidInput {
                        DriverError::conflict(err.to_string())
                    } else {
                        DriverError::unavailable(err.to_string())
                    }
                })?,
        };
        self.ensure_event_bridge(&codex, &ctx.profile);
        Ok(codex)
    }

    /// Spawns at most one background event projector per (Codex generation, profile).
    fn ensure_event_bridge(&self, codex: &Codex, profile: &str) {
        let key = (codex.generation(), profile.to_owned());
        {
            let mut guard = self.attached_generations.lock().unwrap();
            if !guard.insert(key.clone()) {
                return;
            }
        }
        let mut rx = codex.subscribe_events();
        let store = self.store.clone();
        let profile = profile.to_owned();
        let attached = self.attached_generations.clone();
        tokio::spawn(async move {
            loop {
                match rx.recv().await {
                    Ok(raw) => {
                        if let Ok(frame) = serde_json::from_str::<Value>(raw.as_str()) {
                            project_codex_bridge_frame(&store, &profile, &frame);
                        }
                    }
                    Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => continue,
                    Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
                }
            }
            attached.lock().unwrap().remove(&key);
        });
    }
}

impl ProviderDriver for CodexDriver {
    fn id(&self) -> ProviderId {
        ProviderId::Codex
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let codex = self.resolve_codex(ctx)?;
            let reply = codex
                .dispatch("thread/list".to_owned(), json!({}), Duration::from_secs(30))
                .await;
            let result = extract_rpc_result(&reply)?;
            let rows = result["data"]
                .as_array()
                .or_else(|| result["threads"].as_array())
                .cloned()
                .unwrap_or_default();
            let mut summaries = Vec::with_capacity(rows.len());
            for row in rows {
                let Some(id) = row["id"].as_str().filter(|s| !s.is_empty()) else {
                    continue;
                };
                let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Codex, id) else {
                    continue;
                };
                let title = row["preview"]
                    .as_str()
                    .or_else(|| row["title"].as_str())
                    .unwrap_or("Codex")
                    .to_owned();
                let cwd = row["cwd"].as_str().map(str::to_owned);
                let updated_at_ms = row["updatedAt"]
                    .as_i64()
                    .or_else(|| row["createdAt"].as_i64())
                    .unwrap_or_else(now_ms);
                let phase = self
                    .store
                    .snapshot(&key)
                    .map_or(RunPhase::Idle, |s| s.run_state.phase);
                summaries.push(SessionSummary {
                    key,
                    title,
                    cwd,
                    updated_at_ms,
                    phase,
                    native_ext: Value::Null,
                });
            }
            Ok(summaries)
        })
    }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let codex = self.resolve_codex(ctx)?;
            let params = if params.is_object() { params } else { json!({}) };
            let reply = codex
                .dispatch("thread/start".to_owned(), params, Duration::from_secs(60))
                .await;
            let result = extract_rpc_result(&reply)?;
            let thread_id = result["thread"]["id"]
                .as_str()
                .or_else(|| result["threadId"].as_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("Codex thread/start returned no thread id"))?;
            let key = SessionKey::validated(&ctx.profile, ProviderId::Codex, thread_id)
                .map_err(DriverError::internal)?;
            let mut snapshot = SessionSnapshot::empty(key);
            snapshot.native_ext = json!({ "thread": result["thread"] });
            Ok(self.store.replace_snapshot(snapshot))
        })
    }

    fn resume_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        mut params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let codex = self.resolve_codex(ctx)?;
            if !params.is_object() {
                params = json!({});
            }
            params["threadId"] = json!(key.conversation_id);
            let reply = codex
                .dispatch("thread/resume".to_owned(), params, Duration::from_secs(60))
                .await;
            let result = extract_rpc_result(&reply)?;
            let pending = codex.pending_requests().await;
            let snapshot = build_codex_snapshot(key, &result, &pending);
            Ok(self.store.replace_snapshot(snapshot))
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
            let codex = self.resolve_codex(ctx)?;
            if !params.is_object() {
                params = json!({});
            }
            params["threadId"] = json!(key.conversation_id);
            if !input.is_null() {
                params["input"] = input;
            }
            let has_input = params["input"]
                .as_array()
                .is_some_and(|items| !items.is_empty());
            if !has_input {
                return Err(DriverError::bad_request(
                    "Codex send requires non-empty input array",
                ));
            }
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Starting,
                        active_turn_id: None,
                        status_text: Some("Starting turn".to_owned()),
                        error: None,
                    },
                },
            );
            let limit = Duration::from_millis(timeout_ms.unwrap_or(120_000).clamp(1, 600_000));
            let reply = codex
                .dispatch("turn/start".to_owned(), params, limit)
                .await;
            if reply["success"] != true {
                let err_msg = reply["error"]
                    .as_str()
                    .unwrap_or("Codex turn/start failed")
                    .to_owned();
                self.store.apply_delta(
                    key,
                    SessionDelta::RunStateChanged {
                        run_state: RunState {
                            phase: RunPhase::Error,
                            active_turn_id: None,
                            status_text: None,
                            error: Some(err_msg.clone()),
                        },
                    },
                );
                return Err(DriverError::internal(err_msg));
            }
            Ok(reply)
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let codex = self.resolve_codex(ctx)?;
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Cancelling,
                        active_turn_id: self
                            .store
                            .snapshot(key)
                            .and_then(|s| s.run_state.active_turn_id),
                        status_text: Some("Cancelling".to_owned()),
                        error: None,
                    },
                },
            );
            let deadline = Instant::now() + Duration::from_secs(30);
            let reply = codex_stdio::session_routes::cancel_turn(
                &codex,
                &key.conversation_id,
                deadline,
            )
            .await;
            if reply["success"] != true {
                return Err(DriverError::internal(
                    reply["error"]
                        .as_str()
                        .unwrap_or("Codex cancel failed"),
                ));
            }
            if reply["result"]["status"].as_str() == Some("alreadyIdle") {
                self.store.apply_delta(
                    key,
                    SessionDelta::RunStateChanged {
                        run_state: RunState::default(),
                    },
                );
            }
            Ok(reply)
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
            let codex = self.resolve_codex(ctx)?;
            let reply = codex
                .reply_request(request_id.to_owned(), result, error)
                .await;
            if reply["success"] != true {
                return Err(DriverError::bad_request(
                    reply["error"]
                        .as_str()
                        .unwrap_or("Codex approval reply rejected"),
                ));
            }
            self.store.apply_delta(
                key,
                SessionDelta::ApprovalResolved {
                    request_id: request_id.to_owned(),
                },
            );
            Ok(reply)
        })
    }

    fn set_config<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        mut patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let codex = self.resolve_codex(ctx)?;
            if !patch.is_object() {
                return Err(DriverError::bad_request("Config patch must be a JSON object"));
            }
            patch["threadId"] = json!(key.conversation_id);
            let reply = codex
                .dispatch(
                    "thread/settings/update".to_owned(),
                    patch,
                    Duration::from_secs(30),
                )
                .await;
            if reply["success"] != true {
                return Err(DriverError::internal(
                    reply["error"]
                        .as_str()
                        .unwrap_or("Codex config update failed"),
                ));
            }
            Ok(reply)
        })
    }
}

fn extract_rpc_result(reply: &Value) -> Result<&Value, DriverError> {
    if reply["success"] == true {
        Ok(&reply["result"])
    } else {
        Err(DriverError::internal(
            reply["error"].as_str().unwrap_or("Codex RPC failed"),
        ))
    }
}

fn build_codex_snapshot(key: &SessionKey, result: &Value, pending: &[Value]) -> SessionSnapshot {
    let mut snapshot = SessionSnapshot::empty(key.clone());
    let turns = result["thread"]["turns"]
        .as_array()
        .or_else(|| result["turns"].as_array());
    if let Some(turns) = turns {
        for turn in turns {
            let turn_id = turn["id"].as_str().map(str::to_owned);
            if turn["status"].as_str() == Some("inProgress") {
                snapshot.run_state = RunState {
                    phase: RunPhase::Running,
                    active_turn_id: turn_id.clone(),
                    status_text: None,
                    error: None,
                };
            }
            if let Some(items) = turn["items"].as_array() {
                for item in items {
                    if let Some(msg) = parse_codex_item(item, turn_id.as_deref()) {
                        snapshot.messages.push(msg);
                    }
                }
            }
        }
    }
    for req in pending {
        let req_thread = req["payload"]["params"]["threadId"].as_str();
        if req_thread == Some(key.conversation_id.as_str()) {
            if let Some(item) = parse_pending_approval(req) {
                snapshot.pending_approvals.push(item);
            }
        }
    }
    if !snapshot.pending_approvals.is_empty() {
        snapshot.run_state.phase = RunPhase::WaitingApproval;
    }
    snapshot
}

fn parse_codex_item(item: &Value, turn_id: Option<&str>) -> Option<SessionMessage> {
    let item_type = item["type"].as_str()?;
    let id = item["id"].as_str().filter(|s| !s.is_empty())?.to_owned();
    let (role, text) = match item_type {
        "userMessage" => {
            let text = item["content"]
                .as_array()
                .map(|parts| {
                    parts
                        .iter()
                        .filter_map(|p| p["text"].as_str())
                        .collect::<Vec<_>>()
                        .join("\n")
                })
                .unwrap_or_default();
            ("user", text)
        }
        "agentMessage" => {
            let text = item["text"]
                .as_str()
                .map(str::to_owned)
                .unwrap_or_default();
            ("assistant", text)
        }
        _ => return None,
    };
    Some(SessionMessage {
        id,
        role: role.to_owned(),
        text,
        turn_id: turn_id.map(str::to_owned),
        streaming: false,
        meta: Value::Null,
        updated_at_ms: now_ms(),
    })
}

fn parse_pending_approval(frame: &Value) -> Option<ApprovalItem> {
    let request_id = frame["requestKey"].as_str()?.to_owned();
    let method = frame["payload"]["method"].as_str().unwrap_or("approval");
    Some(ApprovalItem {
        request_id,
        kind: method.to_owned(),
        title: method.to_owned(),
        payload: frame["payload"]["params"].clone(),
    })
}

/// Projects a raw `bridge_line` frame from `codex_stdio` directly into `SessionStore`.
pub(crate) fn project_codex_bridge_frame(store: &SessionStore, profile: &str, frame: &Value) {
    if frame["type"].as_str() != Some("bridge_line") {
        return;
    }
    let payload = &frame["payload"];
    let Some(method) = payload["method"].as_str() else {
        return;
    };
    let params = &payload["params"];
    let Some(thread_id) = params["threadId"]
        .as_str()
        .or_else(|| params["thread"]["id"].as_str())
        .filter(|s| !s.is_empty())
    else {
        return;
    };
    let Ok(key) = SessionKey::validated(profile, ProviderId::Codex, thread_id) else {
        return;
    };

    // Approval / user-input requests carry a top-level requestKey on the bridge frame.
    if let Some(approval) = parse_pending_approval(frame) {
        store.apply_delta(&key, SessionDelta::ApprovalAdded { approval });
        return;
    }

    match method {
        "turn/started" => {
            let turn_id = params["turn"]["id"]
                .as_str()
                .or_else(|| params["turnId"].as_str())
                .map(str::to_owned);
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Running,
                        active_turn_id: turn_id,
                        status_text: None,
                        error: None,
                    },
                },
            );
        }
        "turn/completed" => {
            let status = params["turn"]["status"]
                .as_str()
                .or_else(|| params["status"].as_str())
                .unwrap_or("completed");
            let run_state = if status == "failed" {
                RunState {
                    phase: RunPhase::Error,
                    active_turn_id: None,
                    status_text: None,
                    error: params["turn"]["error"]["message"]
                        .as_str()
                        .or_else(|| params["error"]["message"].as_str())
                        .map(str::to_owned),
                }
            } else {
                RunState::default()
            };
            store.apply_delta(&key, SessionDelta::RunStateChanged { run_state });
        }
        "item/agentMessage/delta" => {
            let Some(delta) = params["delta"].as_str() else {
                return;
            };
            let message_id = params["itemId"]
                .as_str()
                .filter(|s| !s.is_empty())
                .unwrap_or("assistant-live")
                .to_owned();
            let turn_id = params["turnId"].as_str().map(str::to_owned);
            store.apply_delta(
                &key,
                SessionDelta::MessageAppend {
                    message_id,
                    role: "assistant".to_owned(),
                    turn_id,
                    delta: delta.to_owned(),
                },
            );
        }
        "item/completed" => {
            let item = &params["item"];
            let turn_id = params["turnId"].as_str();
            if let Some(msg) = parse_codex_item(item, turn_id) {
                store.apply_delta(&key, SessionDelta::MessageUpsert { message: msg });
            } else if let Some(id) = item["id"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    &key,
                    SessionDelta::MessageFinish {
                        message_id: id.to_owned(),
                        final_text: item["text"].as_str().map(str::to_owned),
                    },
                );
            }
        }
        "thread/tokenUsage/updated" => {
            let info = &params["tokenUsage"];
            let input_tokens = info["last"]["inputTokens"]
                .as_u64()
                .or_else(|| info["total"]["inputTokens"].as_u64())
                .unwrap_or(0);
            let output_tokens = info["last"]["outputTokens"]
                .as_u64()
                .or_else(|| info["total"]["outputTokens"].as_u64())
                .unwrap_or(0);
            let cached_input_tokens = info["last"]["cachedInputTokens"]
                .as_u64()
                .or_else(|| info["total"]["cachedInputTokens"].as_u64())
                .unwrap_or(0);
            let total_tokens = info["total"]["totalTokens"]
                .as_u64()
                .unwrap_or(input_tokens + output_tokens);
            store.apply_delta(
                &key,
                SessionDelta::UsageUpdated {
                    usage: UsageSummary {
                        input_tokens,
                        output_tokens,
                        cached_input_tokens,
                        total_tokens,
                    },
                },
            );
            if let Some(max_tokens) = info["modelContextWindow"].as_u64().filter(|&v| v > 0) {
                let used = info["last"]["totalTokens"].as_u64().unwrap_or(total_tokens);
                store.apply_delta(
                    &key,
                    SessionDelta::ContextUpdated {
                        context_state: ContextWindowState {
                            used_tokens: used,
                            max_tokens,
                            percent: Some(((used as f64 / max_tokens as f64) * 100.0) as f32),
                        },
                    },
                );
            }
        }
        _ => {}
    }
}
