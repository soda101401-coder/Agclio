//! Native DeepSeek Harness (`dsh web`) ProviderDriver backed by `dsh_host::Host`,
//! HTTP RPC (`/api/<endpoint>`), Cookie authentication, and `/api/remote.mux` WebSocket mux.

use crate::{
    dsh_host::{self, ws_client::{self, WsMessage}},
    protocols::dsh::{
        DshHostEvent, DshMuxFrame, DshRpcOutcome, HOST_EVENTS_ENDPOINT,
        HOST_EVENTS_RESULT_ENDPOINT, REMOTE_MUX_PATH, decode_host_event, decode_mux_frame,
        decode_rpc_response, encode_mux_cancel, encode_mux_open, encode_rpc_request,
        expected_cookie_name, loopback_callback_origin, parse_launch_url,
    },
    session_runtime::{
        driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
        store::SessionStore,
        types::{
            ApprovalItem, ContextWindowState, ProviderId, RunPhase, RunState, SessionAttachment,
            SessionDelta, SessionKey, SessionMessage, SessionSnapshot, SessionSummary, ToolRecord,
            now_ms,
        },
    },
};
use base64::{Engine as _, engine::general_purpose::STANDARD as BASE64};
use chrono::{Datelike, FixedOffset, Timelike, TimeZone, Weekday};
use reqwest::{Client, redirect::Policy};
use serde_json::{Value, json};
use std::{
    collections::{HashMap, HashSet},
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::sync::{Notify, mpsc, watch};

static RPC_SEQ: AtomicU64 = AtomicU64::new(1);

fn next_id(prefix: &str) -> String {
    format!("{prefix}-{}-{}", now_ms(), RPC_SEQ.fetch_add(1, Ordering::Relaxed))
}

#[derive(Clone)]
struct DshEndpoint {
    base_url: String,
    authority: String,
    launch_token: Option<String>,
}

struct MuxHandle {
    tx: mpsc::UnboundedSender<String>,
    client_id: watch::Receiver<Option<String>>,
    followed: Mutex<HashSet<String>>,
    stream_keys: Arc<Mutex<HashMap<String, SessionKey>>>,
    snapshot_notify: Arc<Notify>,
}

pub struct DshDriver {
    host: Option<dsh_host::Host>,
    store: SessionStore,
    client: Client,
    no_redirect_client: Client,
    cookies: Arc<Mutex<HashMap<String, String>>>,
    last_endpoints: Arc<Mutex<HashMap<String, DshEndpoint>>>,
    mux_pool: Arc<tokio::sync::Mutex<HashMap<String, Arc<MuxHandle>>>>,
}

impl DshDriver {
    pub fn new(store: SessionStore) -> Self {
        Self::build(None, store)
    }

    pub(crate) fn with_host(host: dsh_host::Host, store: SessionStore) -> Self {
        Self::build(Some(host), store)
    }

    fn build(host: Option<dsh_host::Host>, store: SessionStore) -> Self {
        let client = Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(60))
            .build()
            .unwrap_or_default();
        let no_redirect_client = Client::builder()
            .no_proxy()
            .redirect(Policy::none())
            .timeout(Duration::from_secs(15))
            .build()
            .unwrap_or_default();
        Self {
            host,
            store,
            client,
            no_redirect_client,
            cookies: Arc::new(Mutex::new(HashMap::new())),
            last_endpoints: Arc::new(Mutex::new(HashMap::new())),
            mux_pool: Arc::new(tokio::sync::Mutex::new(HashMap::new())),
        }
    }

    async fn resolve_endpoint(
        &self,
        ctx: &DriverContext,
        params: Option<&Value>,
    ) -> Result<DshEndpoint, DriverError> {
        if let Some(p) = params {
            if let Some(launch) = p["launchUrl"].as_str().and_then(parse_launch_url) {
                let ep = DshEndpoint {
                    base_url: launch.base_url,
                    authority: launch.authority,
                    launch_token: Some(launch.token),
                };
                self.remember_endpoint(&ctx.profile, &ep);
                return Ok(ep);
            }
            if let Some(raw_base) = p["dshBaseUrl"]
                .as_str()
                .or_else(|| p["baseUrl"].as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                let parsed = url::Url::parse(raw_base)
                    .map_err(|e| DriverError::bad_request(format!("Invalid DSH baseUrl: {e}")))?;
                let host = parsed.host_str().ok_or_else(|| DriverError::bad_request("Missing DSH host"))?;
                let authority = match parsed.port() {
                    Some(port) => format!("{host}:{port}"),
                    None => host.to_owned(),
                };
                let ep = DshEndpoint {
                    base_url: raw_base.trim_end_matches('/').to_owned(),
                    authority,
                    launch_token: p["token"].as_str().filter(|s| !s.is_empty()).map(str::to_owned),
                };
                if let Some(cookie) = p["cookie"].as_str().filter(|s| !s.is_empty()) {
                    self.cookies.lock().unwrap_or_else(|e| e.into_inner()).insert(ep.base_url.clone(), cookie.to_owned());
                }
                self.remember_endpoint(&ctx.profile, &ep);
                return Ok(ep);
            }
        }
        if let Some(host) = &self.host {
            let runtime_hint = params
                .and_then(|p| p["runtimeId"].as_str())
                .or(ctx.instance_id.as_deref());
            if let Some(active) = host.active_endpoint(runtime_hint).await {
                let parsed = parse_launch_url(&active.launch_url);
                let base_url = active.base_url.trim_end_matches('/').to_owned();
                let authority = parsed
                    .as_ref()
                    .map(|l| l.authority.clone())
                    .unwrap_or_else(|| format!("127.0.0.1:{}", active.port));
                let ep = DshEndpoint {
                    base_url,
                    authority,
                    launch_token: parsed.map(|l| l.token),
                };
                self.remember_endpoint(&ctx.profile, &ep);
                return Ok(ep);
            }
        }
        if let Some(ep) = self.last_endpoints.lock().unwrap_or_else(|e| e.into_inner()).get(&ctx.profile).cloned() {
            return Ok(ep);
        }
        Err(DriverError::unavailable("DSH daemon is not running or bound"))
    }

    fn remember_endpoint(&self, profile: &str, ep: &DshEndpoint) {
        self.last_endpoints
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(profile.to_owned(), ep.clone());
    }

    async fn exchange_launch_token(&self, ep: &DshEndpoint, token: &str) -> Result<String, DriverError> {
        let expected = expected_cookie_name(&ep.authority);
        let encoded = url::form_urlencoded::byte_serialize(token.as_bytes()).collect::<String>();
        let candidates = [
            format!("{}/?token={encoded}", ep.base_url),
            format!("{}/connect?token={encoded}&interactions=none", ep.base_url),
        ];
        for url in candidates {
            let resp = self
                .no_redirect_client
                .get(&url)
                .header("Host", &ep.authority)
                .send()
                .await
                .map_err(|e| DriverError::unavailable(format!("DSH cookie exchange failed: {e}")))?;
            let mut fallback = None;
            for header in resp.headers().get_all(reqwest::header::SET_COOKIE) {
                let Ok(raw) = header.to_str() else { continue };
                let Some(pair) = raw.split(';').next().map(str::trim) else { continue };
                let Some((name, val)) = pair.split_once('=') else { continue };
                if !name.starts_with("dsh-auth-") || val.is_empty() {
                    continue;
                }
                let cookie_hdr = format!("{name}={val}");
                if name == expected {
                    self.cookies.lock().unwrap_or_else(|e| e.into_inner()).insert(ep.base_url.clone(), cookie_hdr.clone());
                    return Ok(cookie_hdr);
                }
                if fallback.is_none() {
                    fallback = Some(cookie_hdr);
                }
            }
            if let Some(cookie_hdr) = fallback {
                self.cookies.lock().unwrap_or_else(|e| e.into_inner()).insert(ep.base_url.clone(), cookie_hdr.clone());
                return Ok(cookie_hdr);
            }
        }
        Err(DriverError::unavailable("DSH did not return a dsh-auth session cookie"))
    }

    async fn ensure_cookie(&self, ep: &DshEndpoint) -> Option<String> {
        if let Some(c) = self.cookies.lock().unwrap_or_else(|e| e.into_inner()).get(&ep.base_url).cloned() {
            return Some(c);
        }
        if let Some(tok) = ep.launch_token.as_deref() {
            if let Ok(c) = self.exchange_launch_token(ep, tok).await {
                return Some(c);
            }
        }
        None
    }

    async fn call_rpc(&self, ep: &DshEndpoint, endpoint: &str, args: Value) -> Result<Value, DriverError> {
        let cookie = self.ensure_cookie(ep).await;
        let body = encode_rpc_request(endpoint, args, &next_id("rpc"))
            .map_err(|e| DriverError::bad_request(e.to_string()))?;
        let url = format!("{}/api/{endpoint}", ep.base_url);
        let mut req = self
            .client
            .post(&url)
            .header("Host", &ep.authority)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json; charset=utf-8")
            .body(body);
        if let Some(c) = cookie {
            req = req.header("Cookie", c);
        }
        let resp = req.send().await.map_err(|e| DriverError::unavailable(e.to_string()))?;
        let status = resp.status();
        let text = resp.text().await.unwrap_or_default();
        if status == reqwest::StatusCode::UNAUTHORIZED || status == reqwest::StatusCode::FORBIDDEN {
            return Err(DriverError::unavailable(format!("DSH {endpoint} unauthorized ({status})")));
        }
        if !status.is_success() {
            return Err(DriverError::internal(format!("DSH {endpoint} HTTP {status}: {}", text.chars().take(240).collect::<String>())));
        }
        match decode_rpc_response(&text).map_err(|e| DriverError::internal(e.to_string()))? {
            DshRpcOutcome::Ok(value) => Ok(value),
            DshRpcOutcome::Error { code, message, .. } => {
                Err(DriverError::internal(format!("[{code}] {message}")))
            }
        }
    }

    async fn upload_file(&self, ep: &DshEndpoint, session_id: &str, bytes: &[u8], name: Option<&str>) -> Result<String, DriverError> {
        let cookie = self.ensure_cookie(ep).await;
        let mut qs = format!("sessionId={}", url::form_urlencoded::byte_serialize(session_id.as_bytes()).collect::<String>());
        if let Some(n) = name.filter(|s| !s.is_empty()) {
            qs.push_str("&name=");
            qs.push_str(&url::form_urlencoded::byte_serialize(n.as_bytes()).collect::<String>());
        }
        let url = format!("{}/api/session/uploadFileBinary?{qs}", ep.base_url);
        let mut req = self
            .client
            .post(&url)
            .header("Host", &ep.authority)
            .header("Content-Type", "application/octet-stream")
            .header("Accept", "application/json")
            .body(bytes.to_vec());
        if let Some(c) = cookie {
            req = req.header("Cookie", c);
        }
        if let Ok(resp) = req.send().await {
            if resp.status().is_success() {
                if let Ok(val) = resp.json::<Value>().await {
                    if val["ok"].as_bool() == Some(true) {
                        if let Some(id) = val["value"]["receiptId"].as_str().filter(|s| !s.is_empty()) {
                            return Ok(id.to_owned());
                        }
                    }
                }
            } else if resp.status() != reqwest::StatusCode::NOT_FOUND {
                return Err(DriverError::internal(format!("DSH uploadFileBinary HTTP {}", resp.status())));
            }
        }
        let mut req_obj = json!({ "data": BASE64.encode(bytes) });
        if let Some(n) = name.filter(|s| !s.is_empty()) {
            req_obj["name"] = Value::String(n.to_owned());
        }
        let res = self
            .call_rpc(ep, "fileUploads/upload", json!({ "agentId": session_id, "request": req_obj }))
            .await?;
        res["receiptId"]
            .as_str()
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .ok_or_else(|| DriverError::internal("DSH fileUploads/upload returned no receiptId"))
    }

    async fn ensure_mux(&self, ep: &DshEndpoint, profile: &str) -> Result<Arc<MuxHandle>, DriverError> {
        let mut pool = self.mux_pool.lock().await;
        if let Some(existing) = pool.get(&ep.base_url) {
            if !existing.tx.is_closed() {
                return Ok(existing.clone());
            }
        }
        let cookie = self.ensure_cookie(ep).await;
        let ws_url = if let Some(rest) = ep.base_url.strip_prefix("http://") {
            format!("ws://{rest}{REMOTE_MUX_PATH}")
        } else {
            return Err(DriverError::unavailable("DSH mux requires loopback ws:// endpoint"));
        };
        let headers: Vec<(&str, &str)> = cookie.as_deref().map(|c| vec![("Cookie", c)]).unwrap_or_default();
        let (mut writer, mut reader) = ws_client::connect(&ws_url, &headers)
            .await
            .map_err(|e| DriverError::unavailable(format!("DSH /api/remote.mux connect failed: {e}")))?;

        let events_stream_id = next_id("events");
        let open_events = encode_mux_open(&events_stream_id, HOST_EVENTS_ENDPOINT, json!({}))
            .map_err(|e| DriverError::internal(e.to_string()))?;
        writer
            .send_text(&open_events)
            .await
            .map_err(|e| DriverError::unavailable(format!("DSH $events subscribe failed: {e}")))?;

        let (tx, mut rx) = mpsc::unbounded_channel::<String>();
        let (client_id_tx, client_id_rx) = watch::channel(None::<String>);
        let stream_keys: Arc<Mutex<HashMap<String, SessionKey>>> = Arc::new(Mutex::new(HashMap::new()));
        let snapshot_notify = Arc::new(Notify::new());
        let handle = Arc::new(MuxHandle {
            tx,
            client_id: client_id_rx,
            followed: Mutex::new(HashSet::new()),
            stream_keys: stream_keys.clone(),
            snapshot_notify: snapshot_notify.clone(),
        });
        pool.insert(ep.base_url.clone(), handle.clone());

        let store = self.store.clone();
        let prof = profile.to_owned();
        let pool_ref = self.mux_pool.clone();
        let base_key = ep.base_url.clone();
        tokio::spawn(async move {
            loop {
                tokio::select! {
                    outbound = rx.recv() => match outbound {
                        Some(text) => {
                            if writer.send_text(&text).await.is_err() { break; }
                        }
                        None => break,
                    },
                    inbound = reader.next_message() => match inbound {
                        Ok(Some(WsMessage::Ping(data))) => {
                            let _ = writer.send_pong(&data).await;
                        }
                        Ok(Some(WsMessage::Text(text))) => {
                            if let Ok(frame) = decode_mux_frame(&text) {
                                handle_mux_frame(
                                    frame,
                                    &events_stream_id,
                                    &prof,
                                    &store,
                                    &client_id_tx,
                                    &stream_keys,
                                    &snapshot_notify,
                                );
                            }
                        }
                        Ok(Some(WsMessage::Binary(_))) => {}
                        Ok(None) | Err(_) => break,
                    }
                }
            }
            pool_ref.lock().await.remove(&base_key);
        });

        let mut cid_wait = handle.client_id.clone();
        let _ = tokio::time::timeout(Duration::from_secs(5), cid_wait.wait_for(|v| v.is_some())).await;
        Ok(handle)
    }

    async fn ensure_session_follow(&self, ep: &DshEndpoint, key: &SessionKey) -> Result<Arc<MuxHandle>, DriverError> {
        let mux = self.ensure_mux(ep, &key.profile).await?;
        let already = !mux.followed.lock().unwrap_or_else(|e| e.into_inner()).insert(key.conversation_id.clone());
        if !already {
            let stream_id = next_id("follow");
            mux.stream_keys
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .insert(stream_id.clone(), key.clone());
            let args = json!({
                "request": {
                    "address": { "kind": "session", "sessionId": key.conversation_id },
                    "activate": true,
                    "assistantStream": true,
                    "turnWindow": { "minMessages": 50, "minTurns": 2 },
                    "maxMessages": 500
                }
            });
            let frame = encode_mux_open(&stream_id, "session/follow", args)
                .map_err(|e| DriverError::internal(e.to_string()))?;
            if mux.tx.send(frame).is_err() {
                let _ = encode_mux_cancel(&stream_id);
                return Err(DriverError::unavailable("DSH mux stream channel closed"));
            }
        }
        Ok(mux)
    }
}

fn handle_mux_frame(
    frame: DshMuxFrame,
    events_stream_id: &str,
    profile: &str,
    store: &SessionStore,
    client_id_tx: &watch::Sender<Option<String>>,
    stream_keys: &Arc<Mutex<HashMap<String, SessionKey>>>,
    snapshot_notify: &Arc<Notify>,
) {
    match frame {
        DshMuxFrame::Item { stream_id, value } if stream_id == events_stream_id => {
            let Ok(event) = decode_host_event(&value) else { return };
            match event {
                DshHostEvent::Ready { client_id, .. } => {
                    if let Some(cid) = client_id.filter(|s| !s.is_empty()) {
                        client_id_tx.send_replace(Some(cid));
                    }
                }
                DshHostEvent::Waterfall { event_id, name, agent_id, payload } => {
                    let sid = agent_id
                        .filter(|s| !s.is_empty())
                        .or_else(|| payload["sessionId"].as_str().map(str::to_owned))
                        .or_else(|| payload["agentId"].as_str().map(str::to_owned))
                        .unwrap_or_default();
                    if let Ok(key) = SessionKey::validated(profile, ProviderId::Dsh, &sid) {
                        let is_question = name == "user-questions/request";
                        let is_plan = is_question
                            && payload["questions"].as_array().is_some_and(|qs| {
                                qs.iter().any(|q| q["intent"]["kind"].as_str() == Some("plan-review"))
                            });
                        let kind = if is_plan {
                            "dsh_plan_review"
                        } else if is_question {
                            "dsh_question"
                        } else {
                            "dsh_permission"
                        };
                        let title = payload["toolName"]
                            .as_str()
                            .or_else(|| payload["question"].as_str())
                            .or_else(|| payload["reason"].as_str())
                            .unwrap_or("DSH Approval")
                            .to_owned();
                        store.apply_delta(
                            &key,
                            SessionDelta::ApprovalAdded {
                                approval: ApprovalItem {
                                    request_id: event_id,
                                    kind: kind.to_owned(),
                                    title,
                                    preview: payload["command"].as_str().or_else(|| payload["reason"].as_str()).map(str::to_owned),
                                    options: Vec::new(),
                                    payload: json!({ "event": name, "payload": payload }),
                                },
                            },
                        );
                    }
                }
                DshHostEvent::Cancel { event_id } => {
                    for key in store.list_keys_for(profile, Some(ProviderId::Dsh)) {
                        if store.snapshot(&key).is_some_and(|s| s.pending_approvals.iter().any(|a| a.request_id == event_id)) {
                            store.apply_delta(&key, SessionDelta::ApprovalResolved { request_id: event_id.clone() });
                        }
                    }
                }
                DshHostEvent::Emit { name, payload } => {
                    if let Some(sid) = payload["sessionId"].as_str().or_else(|| payload["agentId"].as_str()) {
                        if let Ok(key) = SessionKey::validated(profile, ProviderId::Dsh, sid) {
                            store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({ "lastHostEvent": { "name": name, "payload": payload } }) });
                        }
                    }
                }
                DshHostEvent::Unknown { .. } => {}
            }
        }
        DshMuxFrame::Item { stream_id, value } => {
            let key = stream_keys.lock().unwrap_or_else(|e| e.into_inner()).get(&stream_id).cloned();
            if let Some(key) = key {
                project_follow_frame(store, &key, &value);
                if value["type"].as_str() == Some("snapshot") {
                    snapshot_notify.notify_waiters();
                }
            }
        }
        DshMuxFrame::End { stream_id } | DshMuxFrame::Error { stream_id, .. } => {
            stream_keys.lock().unwrap_or_else(|e| e.into_inner()).remove(&stream_id);
        }
    }
}

fn project_follow_frame(store: &SessionStore, key: &SessionKey, frame: &Value) {
    match frame["type"].as_str() {
        Some("snapshot") => {
            if let Some(values) = frame["projections"]["values"].as_object().or_else(|| frame["projections"].as_object()) {
                let mut patch = serde_json::Map::new();
                for k in ["title", "actionCards", "goal", "agentTeam", "inbox", "todos", "planMode", "suggestedActions"] {
                    if let Some(v) = values.get(k) {
                        patch.insert(k.to_owned(), v.clone());
                    }
                }
                if !patch.is_empty() {
                    store.apply_delta(key, SessionDelta::NativeExtPatched { patch: Value::Object(patch) });
                }
                if let Some(cp) = values.get("contextPressure").and_then(Value::as_object) {
                    let max_t = cp.get("contextWindow").and_then(Value::as_u64).unwrap_or(0);
                    let used_t = cp.get("projectedTokens").or_else(|| cp.get("pressureTokens")).and_then(Value::as_u64).unwrap_or(0);
                    if max_t > 0 {
                        store.apply_delta(key, SessionDelta::ContextUpdated {
                            context_state: ContextWindowState {
                                used_tokens: used_t,
                                max_tokens: max_t,
                                percent: Some((used_t as f32 / max_t as f32) * 100.0),
                            },
                        });
                    }
                }
                if let Some(running) = values.get("running").and_then(Value::as_bool) {
                    store.apply_delta(key, SessionDelta::RunStateChanged {
                        run_state: RunState {
                            phase: if running { RunPhase::Running } else { RunPhase::Idle },
                            active_turn_id: None,
                            status_text: None,
                            error: None,
                        },
                    });
                }
            }
            if let Some(records) = frame["records"].as_array().or_else(|| frame["events"].as_array()) {
                for rec in records {
                    let ev = rec.get("event").unwrap_or(rec);
                    project_dsh_durable_event(store, key, ev);
                }
            }
        }
        Some("event") => {
            let ev = frame.get("event").unwrap_or(frame);
            project_dsh_durable_event(store, key, ev);
        }
        Some("assistant-stream") => {
            let msg_id = frame["attemptId"].as_str().unwrap_or("dsh-live").to_owned();
            let kind = frame["kind"].as_str().or_else(|| frame["delta"]["type"].as_str()).unwrap_or("");
            let text = frame["delta"].as_str().or_else(|| frame["text"].as_str()).or_else(|| frame["delta"]["text"].as_str());
            match kind {
                "reasoning" | "thinking" | "reasoning-delta" => {
                    if let Some(d) = text {
                        store.apply_delta(key, SessionDelta::ThoughtAppend { message_id: msg_id, turn_id: None, delta: d.to_owned() });
                    }
                }
                _ => {
                    if let Some(d) = text {
                        store.apply_delta(key, SessionDelta::MessageAppend {
                            message_id: msg_id, role: "assistant".to_owned(), turn_id: None, delta: d.to_owned(),
                        });
                    }
                }
            }
        }
        _ => project_dsh_event(store, key, frame),
    }
}

fn project_dsh_durable_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    let data = ev.get("data").unwrap_or(ev);
    match ev["type"].as_str() {
        Some("turn/start") => {
            store.apply_delta(key, SessionDelta::RunStateChanged {
                run_state: RunState { phase: RunPhase::Running, active_turn_id: data["turn"].as_i64().map(|t| t.to_string()), status_text: None, error: None },
            });
        }
        Some("turn/end") => {
            store.apply_delta(key, SessionDelta::RunStateChanged { run_state: RunState::default() });
        }
        Some("message/user" | "user/message") => {
            let text = data["text"].as_str().or_else(|| data["content"][0]["text"].as_str()).unwrap_or("");
            let id = ev["seq"].as_i64().map(|s| format!("seq-{s}")).unwrap_or_else(|| next_id("user"));
            store.apply_delta(key, SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id, role: "user".into(), text: text.into(), thought: None, tool_calls: Vec::new(),
                    turn_id: None, streaming: false, meta: ev.clone(), updated_at_ms: now_ms(),
                },
            });
        }
        Some("message/assistant" | "assistant/message") => {
            let text = data["text"].as_str().or_else(|| data["content"][0]["text"].as_str()).unwrap_or("");
            let id = ev["seq"].as_i64().map(|s| format!("seq-{s}")).unwrap_or_else(|| next_id("asst"));
            store.apply_delta(key, SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id, role: "assistant".into(), text: text.into(), thought: data["reasoning"].as_str().map(str::to_owned),
                    tool_calls: Vec::new(), turn_id: None, streaming: false, meta: ev.clone(), updated_at_ms: now_ms(),
                },
            });
        }
        _ => project_dsh_event(store, key, ev),
    }
}

/// Official DeepSeek API peak/off-peak token pricing estimator (CNY & USD, Beijing UTC+8).
fn estimate_deepseek_token_pricing(params: &Value) -> Result<Value, DriverError> {
    let raw_model = params["modelId"].as_str().unwrap_or("").trim().to_ascii_lowercase();
    let model_part = match raw_model.split_once(':') {
        Some((p, m)) if p == "deepseek-account" || p == "deepseek" => m,
        Some(_) => return Err(DriverError::bad_request("Only official DeepSeek models have token pricing")),
        None => raw_model.as_str(),
    };
    let (canonical, cny_off, cny_peak, usd_off, usd_peak) = match model_part {
        "deepseek-flash" | "deepseek-v4-flash" | "deepseek-v4-flash-vision-exp"
        | "deepseek-v4.1-flash" | "deepseek-v4.1-flash-1214" => (
            "deepseek-flash",
            (0.02, 1.0, 4.0), (0.04, 2.0, 8.0),
            (0.003, 0.15, 0.60), (0.006, 0.30, 1.20),
        ),
        "deepseek-v4-pro" | "deepseek-v4-pro-0813" => (
            "deepseek-v4-pro",
            (0.15, 4.5, 13.5), (0.30, 9.0, 27.0),
            (0.022, 0.66, 1.98), (0.044, 1.32, 3.96),
        ),
        _ => return Err(DriverError::bad_request(format!("Unknown DeepSeek pricing model: {raw_model}"))),
    };
    let ts_ms = params["timestampMs"].as_i64().unwrap_or_else(now_ms);
    let bj = FixedOffset::east_opt(8 * 3600).unwrap();
    let dt = bj.timestamp_millis_opt(ts_ms).single().ok_or_else(|| DriverError::bad_request("Invalid timestampMs"))?;
    let date_key = format!("{:04}-{:02}-{:02}", dt.year(), dt.month(), dt.day());
    const HOLIDAYS: &[&str] = &[
        "2026-01-01","2026-01-02","2026-01-03","2026-02-15","2026-02-16","2026-02-17","2026-02-18",
        "2026-02-19","2026-02-20","2026-02-21","2026-02-22","2026-02-23","2026-04-04","2026-04-05",
        "2026-04-06","2026-05-01","2026-05-02","2026-05-03","2026-05-04","2026-05-05","2026-06-19",
        "2026-06-20","2026-06-21","2026-09-25","2026-09-26","2026-09-27","2026-10-01","2026-10-02",
        "2026-10-03","2026-10-04","2026-10-05","2026-10-06","2026-10-07","2027-01-01","2027-01-02",
        "2027-01-03","2027-02-05","2027-02-06","2027-02-07","2027-02-08","2027-02-09","2027-02-10",
        "2027-02-11","2027-02-12","2027-02-13","2027-04-03","2027-04-04","2027-04-05","2027-05-01",
        "2027-05-02","2027-05-03","2027-05-04","2027-05-05","2027-06-09","2027-09-15","2027-10-01",
        "2027-10-02","2027-10-03","2027-10-04","2027-10-05","2027-10-06","2027-10-07",
    ];
    let is_weekend = matches!(dt.weekday(), Weekday::Sat | Weekday::Sun);
    let h = dt.hour();
    let is_peak = !is_weekend && !HOLIDAYS.contains(&date_key.as_str()) && ((9..=11).contains(&h) || (14..=17).contains(&h));
    let currency = match params["currency"].as_str().unwrap_or("CNY").trim().to_ascii_uppercase().as_str() {
        "USD" => "USD",
        "RMB" | "CNY" => "CNY",
        other => return Err(DriverError::bad_request(format!("Unsupported currency: {other}"))),
    };
    let (hit_r, miss_r, out_r) = match (currency, is_peak) {
        ("USD", true) => usd_peak,
        ("USD", false) => usd_off,
        (_, true) => cny_peak,
        (_, false) => cny_off,
    };
    let cache_hit = params["cachedTokens"].as_u64().unwrap_or(0) as f64;
    let cache_miss = (params["promptTokens"].as_u64().unwrap_or(0) + params["cacheCreationTokens"].as_u64().unwrap_or(0)) as f64;
    let output = params["outputTokens"].as_u64().unwrap_or(0) as f64;
    let cost = (cache_hit * hit_r + cache_miss * miss_r + output * out_r) / 1_000_000.0;
    Ok(json!({
        "modelCanonicalId": canonical,
        "currency": currency,
        "isPeak": is_peak,
        "cost": cost,
        "ratesPerMillion": { "cacheHit": hit_r, "cacheMiss": miss_r, "output": out_r }
    }))
}

#[path = "dsh_commands.rs"]
mod commands;

/// Projects native DSH events into `SessionStore`, preserving `suggestedActions`,
/// `planMode`, native compaction records, thinking, and tool calls.
pub(crate) fn project_dsh_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    match ev["type"].as_str() {
        Some("message_delta") => {
            if let Some(delta) = ev["delta"].as_str() {
                store.apply_delta(key, SessionDelta::MessageAppend {
                    message_id: ev["messageId"].as_str().unwrap_or("dsh-live").to_owned(),
                    role: "assistant".to_owned(),
                    turn_id: ev["requestId"].as_str().map(str::to_owned),
                    delta: delta.to_owned(),
                });
            }
        }
        Some("thinking_delta") => {
            if let Some(delta) = ev["delta"].as_str() {
                store.apply_delta(key, SessionDelta::ThoughtAppend {
                    message_id: ev["messageId"].as_str().unwrap_or("dsh-live").to_owned(),
                    turn_id: ev["requestId"].as_str().map(str::to_owned),
                    delta: delta.to_owned(),
                });
            }
        }
        Some("tool_call") => {
            if let Some(tool_id) = ev["toolId"].as_str().or_else(|| ev["id"].as_str()) {
                store.apply_delta(key, SessionDelta::ToolRecordUpsert {
                    message_id: ev["messageId"].as_str().unwrap_or("dsh-live").to_owned(),
                    turn_id: ev["requestId"].as_str().map(str::to_owned),
                    tool: ToolRecord {
                        id: tool_id.to_owned(),
                        kind: ev["kind"].as_str().unwrap_or("mcp").to_owned(),
                        name: ev["name"].as_str().unwrap_or("tool").to_owned(),
                        status: ev["status"].as_str().unwrap_or("RUNNING").to_owned(),
                        command: ev["command"].as_str().map(str::to_owned),
                        output: ev["output"].as_str().unwrap_or("").to_owned(),
                        exit_code: ev["exitCode"].as_i64().map(|v| v as i32),
                        meta: ev["meta"].clone(),
                    },
                });
            }
        }
        Some("compaction") => {
            let id = ev["id"].as_str().unwrap_or("dsh-compaction").to_owned();
            store.apply_delta(key, SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id, role: "summary".to_owned(),
                    text: ev["summary"].as_str().unwrap_or("Context compacted").to_owned(),
                    thought: None, tool_calls: Vec::new(),
                    turn_id: ev["requestId"].as_str().map(str::to_owned), streaming: false,
                    meta: json!({ "itemType": "compaction", "beforeTokens": ev["beforeTokens"], "afterTokens": ev["afterTokens"], "status": ev["status"] }),
                    updated_at_ms: now_ms(),
                },
            });
        }
        Some("message") => {
            store.apply_delta(key, SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id: ev["id"].as_str().unwrap_or("dsh-msg").to_owned(),
                    role: ev["role"].as_str().unwrap_or("assistant").to_owned(),
                    text: ev["text"].as_str().unwrap_or("").to_owned(),
                    thought: ev["thought"].as_str().map(str::to_owned),
                    tool_calls: Vec::new(), turn_id: ev["requestId"].as_str().map(str::to_owned),
                    streaming: false, meta: ev["meta"].clone(), updated_at_ms: now_ms(),
                },
            });
        }
        Some("suggested_actions") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "suggestedActions": ev["actions"] }) });
        }
        Some("plan_mode") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "planMode": ev["state"] }) });
        }
        Some("approval") | Some("question") => {
            if let Some(request_id) = ev["requestId"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(key, SessionDelta::ApprovalAdded {
                    approval: ApprovalItem {
                        request_id: request_id.to_owned(),
                        kind: ev["kind"].as_str().unwrap_or("dsh_permission").to_owned(),
                        title: ev["title"].as_str().unwrap_or("DSH Permission").to_owned(),
                        preview: ev["preview"].as_str().map(str::to_owned),
                        options: Vec::new(),
                        payload: ev["payload"].clone(),
                    },
                });
            }
        }
        Some("error") => {
            store.apply_delta(key, SessionDelta::RunStateChanged {
                run_state: RunState { phase: RunPhase::Error, active_turn_id: None, status_text: None, error: ev["message"].as_str().map(str::to_owned) },
            });
        }
        _ => {}
    }
}

#[cfg(test)]
#[path = "dsh_tests.rs"]
mod tests;
