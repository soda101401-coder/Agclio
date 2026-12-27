//! Native DeepSeek Harness (`dsh web`) ProviderDriver backed by `dsh_host::Host`,
//! HTTP RPC (`/api/<endpoint>`), Cookie authentication, and `/api/remote.mux` WebSocket mux.

use crate::{
    dsh_host,
    protocols::dsh::{
        DshHostEvent, DshMuxFrame, DshRpcOutcome, HOST_EVENTS_ENDPOINT,
        HOST_EVENTS_RESULT_ENDPOINT, REMOTE_MUX_PATH, decode_host_event,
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
    collections::HashMap,
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::sync::{mpsc, watch};

use owner::{EndpointOwner, session_owner};

static RPC_SEQ: AtomicU64 = AtomicU64::new(1);

fn next_id(prefix: &str) -> String {
    format!("{prefix}-{}-{}", now_ms(), RPC_SEQ.fetch_add(1, Ordering::Relaxed))
}

#[derive(Clone)]
struct DshEndpoint {
    base_url: String,
    authority: String,
    launch_token: Option<String>,
    owner: EndpointOwner,
    profile: String,
}

type TransportKey = (String, EndpointOwner);

impl DshEndpoint {
    fn transport_key(&self) -> TransportKey {
        (self.profile.clone(), self.owner.clone())
    }
}

struct FollowStream {
    key: SessionKey,
    ready: watch::Sender<bool>,
    usage: usage_follow::FollowUsage,
}

struct MuxHandle {
    tx: mpsc::UnboundedSender<String>,
    client_id: watch::Receiver<Option<String>>,
    stop: watch::Sender<bool>,
    streams: Arc<Mutex<HashMap<String, FollowStream>>>,
    native_watchers: Arc<Mutex<HashMap<String,mpsc::Sender<DshMuxFrame>>>>,
}

pub struct DshDriver {
    host: Option<dsh_host::Host>,
    store: SessionStore,
    client: Client,
    no_redirect_client: Client,
    cookies: Arc<Mutex<HashMap<TransportKey, String>>>,
    direct_endpoints: Arc<Mutex<HashMap<TransportKey, DshEndpoint>>>,
    owner_commit: Arc<Mutex<()>>,
    native_team:Option<(crate::services::mcp_team::TeamMcpState,std::net::SocketAddr)>,
    mux_pool: Arc<tokio::sync::Mutex<HashMap<TransportKey, Arc<MuxHandle>>>>,
}

impl DshDriver {
    pub fn new(store: SessionStore) -> Self {
        Self::build(None, store)
    }

    pub(crate) fn with_host(host: dsh_host::Host, store: SessionStore) -> Self {
        Self::build(Some(host), store)
    }

    pub(crate) fn with_native_team(mut self,team:Option<(crate::services::mcp_team::TeamMcpState,std::net::SocketAddr)>)->Self{self.native_team=team;self}
    pub(super) async fn call_team_scope(&self,ep:&DshEndpoint,body:Value)->Result<Value,DriverError>{
        let EndpointOwner::Hosted{runtime_id,generation}=&ep.owner else{return Err(DriverError::not_implemented("DSH scoped Team requires the hosted native plugin"));};
        let host=self.host.as_ref().ok_or_else(||DriverError::unavailable("DSH hosted runtime unavailable"))?;
        let token=host.team_scope_token(&ep.profile,runtime_id,generation).await.ok_or_else(||DriverError::unavailable("DSH scoped Team host channel unavailable"))?;
        let cookie=self.ensure_cookie(ep).await?.ok_or_else(||DriverError::unavailable("DSH native cookie unavailable"))?;
        self.check_endpoint_live(ep).await?;
        let reply=self.no_redirect_client.post(format!("{}/agclio/team-scope",ep.base_url)).header("Host",&ep.authority).header("Cookie",cookie).header("x-agclio-dsh-host-token",token).json(&body).send().await.map_err(|_|DriverError::unavailable("DSH scoped Team receipt unavailable; outcome unknown"))?;
        if !reply.status().is_success(){return Err(DriverError::unavailable("DSH scoped Team plugin did not admit the operation"));}
        let value:Value=reply.json().await.map_err(|_|DriverError::internal("Invalid scoped Team native receipt"))?;
        self.check_endpoint_live(ep).await?;
        if value["ok"]!=true || !matches!(body["action"].as_str(),Some("probe"|"usage-scope")) && (value["sessionId"]!=body["sessionId"]||value["actor"]!=body["actor"]){return Err(DriverError::conflict("DSH scoped Team receipt owner changed"));}
        Ok(value)
    }

    fn build(host: Option<dsh_host::Host>, store: SessionStore) -> Self {
        let client = Client::builder()
            .no_proxy()
            .redirect(Policy::none())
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
            direct_endpoints: Arc::new(Mutex::new(HashMap::new())),
            owner_commit: Arc::new(Mutex::new(())),
            native_team:None,
            mux_pool: Arc::new(tokio::sync::Mutex::new(HashMap::new())),
        }
    }

    async fn exchange_launch_token(&self, ep: &DshEndpoint, token: &str) -> Result<String, DriverError> {
        let expected = expected_cookie_name(&ep.authority);
        let encoded = url::form_urlencoded::byte_serialize(token.as_bytes()).collect::<String>();
        let candidates = [
            format!("{}/?token={encoded}", ep.base_url),
            format!("{}/connect?token={encoded}&interactions=none", ep.base_url),
        ];
        for url in candidates {
            self.check_endpoint_live(ep).await?;
            let resp = self
                .no_redirect_client
                .get(&url)
                .header("Host", &ep.authority)
                .send()
                .await
                .map_err(|e| DriverError::unavailable(format!("DSH cookie exchange failed: {}", e.without_url())))?;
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
                    self.cookies.lock().unwrap_or_else(|e| e.into_inner()).insert(ep.transport_key(), cookie_hdr.clone());
                    return Ok(cookie_hdr);
                }
                if fallback.is_none() && matches!(ep.owner, EndpointOwner::Hosted { .. }) {
                    fallback = Some(cookie_hdr);
                }
            }
            if let Some(cookie_hdr) = fallback {
                self.cookies.lock().unwrap_or_else(|e| e.into_inner()).insert(ep.transport_key(), cookie_hdr.clone());
                return Ok(cookie_hdr);
            }
        }
        Err(DriverError::unavailable("DSH did not return a dsh-auth session cookie"))
    }

    async fn ensure_cookie(&self, ep: &DshEndpoint) -> Result<Option<String>, DriverError> {
        if let Some(c) = self.cookies.lock().unwrap_or_else(|e| e.into_inner()).get(&ep.transport_key()).cloned() {
            return Ok(Some(c));
        }
        match ep.launch_token.as_deref() {
            Some(token) => self.exchange_launch_token(ep, token).await.map(Some),
            None => Ok(None),
        }
    }

    async fn call_rpc(&self, ep: &DshEndpoint, endpoint: &str, args: Value) -> Result<Value, DriverError> {
        let cookie = self.ensure_cookie(ep).await?;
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
        if let Some(c) = cookie.as_deref() {
            req = req.header("Cookie", c);
        }
        self.check_endpoint_live(ep).await?;
        let resp = req.send().await.map_err(|e| DriverError::internal(format!("DSH {endpoint} outcome unknown: {e}")))?;
        let status = resp.status();
        let retry_after = resp
            .headers()
            .get(reqwest::header::RETRY_AFTER)
            .and_then(|v| v.to_str().ok())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        let text = resp.text().await.unwrap_or_default();
        self.check_endpoint_live(ep).await?;
        if status == reqwest::StatusCode::UNAUTHORIZED || status == reqwest::StatusCode::FORBIDDEN {
            if let Some(sent) = cookie.as_deref() {
                let mut cookies = self.cookies.lock().unwrap_or_else(|e| e.into_inner());
                let key = ep.transport_key();
                if cookies.get(&key).map(String::as_str) == Some(sent) {
                    cookies.remove(&key);
                }
            }
            return Err(DriverError::unavailable(format!("DSH {endpoint} unauthorized ({status})")));
        }
        if status == reqwest::StatusCode::TOO_MANY_REQUESTS {
            let suffix = retry_after
                .map(|v| format!(" (Retry-After: {v})"))
                .unwrap_or_default();
            return Err(DriverError::unavailable(format!(
                "DSH {endpoint} rate limited (429){suffix}"
            )));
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
        let cookie = self.ensure_cookie(ep).await?;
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
        self.check_endpoint_live(ep).await?;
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

    async fn ensure_session_follow(&self, ep: &DshEndpoint, key: &SessionKey) -> Result<Arc<MuxHandle>, DriverError> {
        let mux = self.ensure_mux(ep).await?;
        let needs_home = mux.streams.lock().unwrap_or_else(|e| e.into_inner())
            .values().find(|follow| follow.key == *key).is_none_or(|follow| follow.usage.home.is_none());
        // An unavailable or too slow optional meter must not delay native work.
        let mut home = if needs_home {
            tokio::time::timeout(Duration::from_millis(200), self.prove_usage_home(ep)).await.ok().flatten()
        } else { None };
        let (mut ready, created_stream_id) = {
            let mut streams = mux.streams.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(follow) = streams.values_mut().find(|follow| follow.key == *key) {
                if let Some(proof) = home.take() { follow.usage.bind(proof); }
                (follow.ready.subscribe(), None)
            } else {
                let stream_id = next_id("follow");
                let args = json!({ "request": {
                    "address": { "kind": "session", "sessionId": key.conversation_id },
                    "activate": true,
                    "assistantStream": true,
                    "turnWindow": { "minMessages": 50, "minTurns": 2 },
                    "maxMessages": 500,
                } });
                let frame = encode_mux_open(&stream_id, "session/follow", args)
                    .map_err(|e| DriverError::internal(e.to_string()))?;
                let state_frame = encode_mux_open(&format!("{stream_id}-state"), "session/observeState", json!({
                    "request": { "sessionId": key.conversation_id }
                })).map_err(|error| DriverError::internal(error.to_string()))?;
                let (ready, receiver) = watch::channel(false);
                let mut usage = usage_follow::FollowUsage::default();
                if let Some(proof) = home.take() { usage.bind(proof); }
                streams.insert(stream_id.clone(), FollowStream { key: key.clone(), ready, usage });
                if mux.tx.send(frame).is_err() || mux.tx.send(state_frame).is_err() {
                    streams.remove(&stream_id);
                    return Err(DriverError::unavailable("DSH mux stream channel closed"));
                }
                (receiver, Some(stream_id))
            }
        };
        if !matches!(tokio::time::timeout(Duration::from_secs(5), ready.wait_for(|ready| *ready)).await, Ok(Ok(_))) {
            if let Some(stream_id) = created_stream_id {
                mux.streams.lock().unwrap_or_else(|e| e.into_inner()).remove(&stream_id);
                let _ = mux.tx.send(encode_mux_cancel(&stream_id));
                let _ = mux.tx.send(encode_mux_cancel(&format!("{stream_id}-state")));
            }
            return Err(DriverError::unavailable("DSH did not activate this session"));
        }
        self.check_endpoint_live(ep).await?;
        Ok(mux)
    }
}

fn handle_mux_frame(
    frame: DshMuxFrame,
    events_stream_id: &str,
    control_stream_id: &str,
    transport: &TransportKey,
    store: &SessionStore,
    client_id_tx: &watch::Sender<Option<String>>,
    streams: &Mutex<HashMap<String, FollowStream>>,
    host: Option<&dsh_host::Host>,
) {
    let (profile, owner) = transport;
    let owns = |key: &SessionKey| session_owner(store, key).as_ref() == Some(owner);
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
                    if name != "approval/request" && name != "user-questions/request" {
                        return;
                    }
                    let Some(client_id) = client_id_tx.borrow().clone() else { return };
                    let sid = agent_id
                        .filter(|s| !s.is_empty())
                        .or_else(|| payload["sessionId"].as_str().map(str::to_owned))
                        .or_else(|| payload["agentId"].as_str().map(str::to_owned))
                        .unwrap_or_default();
                    if let Ok(key) = SessionKey::validated(profile, ProviderId::Dsh, &sid) {
                        if !owns(&key) { return; }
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
                            .or_else(|| payload["questions"][0]["question"].as_str())
                            .or_else(|| payload["question"].as_str())
                            .or_else(|| payload["reason"].as_str())
                            .unwrap_or("DSH Approval")
                            .to_owned();
                        store.apply_delta(
                            &key,
                            SessionDelta::ApprovalAdded {
                                approval: ApprovalItem {
                                    request_id: commands::native_waterfall_key(&client_id, &event_id),
                                    kind: kind.to_owned(),
                                    title,
                                    preview: payload["command"].as_str().or_else(|| payload["reason"].as_str()).map(str::to_owned),
                                    options: if is_question {vec![]} else {commands::dsh_permission_options(store,&key)},
                                    payload: json!({ "event": name, "payload": payload, "ownerClientId": client_id, "nativeEventId": event_id,
                                        "presentation": if is_question {commands::dsh_question_presentation(&payload,&commands::native_waterfall_key(&client_id,&event_id),true).unwrap_or_else(||json!({"kind":"unsupported","mode":"question"}))}else{Value::Null} }),
                                },
                            },
                        );
                    }
                }
                DshHostEvent::Cancel { event_id } => {
                    let Some(client_id) = client_id_tx.borrow().clone() else { return };
                    let request_id = commands::native_waterfall_key(&client_id, &event_id);
                    for key in store.list_keys_for(profile, Some(ProviderId::Dsh)) {
                        if owns(&key) && store.inspect_snapshot(&key, |s| s.pending_approvals.iter().any(|a| a.request_id == request_id)).unwrap_or(false) {
                            store.apply_delta(&key, SessionDelta::ApprovalResolved { request_id: request_id.clone() });
                        }
                    }
                }
                DshHostEvent::Emit { name, payload } => {
                    if let Some(sid) = payload["sessionId"].as_str().or_else(|| payload["agentId"].as_str()).or_else(||(name=="api-session/error").then(||payload[0].as_str()).flatten()) {
                        if let Ok(key) = SessionKey::validated(profile, ProviderId::Dsh, sid) {
                            if !owns(&key) { return; }
                            store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({ "lastHostEvent": { "name": name, "payload": payload } }) });
                        }
                    }
                }
                DshHostEvent::Unknown { .. } => {}
            }
        }
        DshMuxFrame::Item { stream_id, value } if stream_id == control_stream_id => {
            let keys = streams.lock().unwrap_or_else(|e| e.into_inner()).values()
                .map(|follow| &follow.key).filter(|key| owns(key)).cloned().collect();
            commands::project_control_frame(store, keys, &value);
        }
        DshMuxFrame::Item { stream_id, value } if stream_id.ends_with("-state") => {
            let key = streams.lock().unwrap_or_else(|e| e.into_inner()).get(stream_id.strip_suffix("-state").unwrap_or(&stream_id))
                .map(|follow| follow.key.clone());
            if let Some(key) = key.filter(|key| owns(key)) {
                if let Some(running) = value["running"].as_bool() {
                    let phase = if running { RunPhase::Running } else { RunPhase::Idle };
                    let changed = store.inspect_snapshot(&key, |snapshot|
                        snapshot.run_state.phase != phase && (running || snapshot.run_state.phase == RunPhase::Running)
                    ).unwrap_or(false);
                    if changed {
                        store.apply_delta(&key, SessionDelta::RunStateChanged { run_state: RunState { phase, ..RunState::default() } });
                    }
                }
                if let Some(queue) = value.get("queue").filter(|queue| queue.is_null() || queue.is_array()) {
                    let view = native_queue_view(queue);
                    if !store.inspect_snapshot(&key, |snapshot| snapshot.native_ext["dshQueue"] == view).unwrap_or(false) {
                        store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({ "dshQueue": view }) });
                    }
                }
            }
        }
        DshMuxFrame::Item { stream_id, value } => {
            let follow = streams.lock().unwrap_or_else(|e| e.into_inner()).get(&stream_id)
                .map(|follow| (follow.key.clone(), follow.ready.clone()));
            if let Some((key, ready)) = follow.filter(|(key, _)| owns(key)) {
                project_follow_frame(store, &key, &value,owner);
                if let Some(follow) = streams.lock().unwrap_or_else(|e| e.into_inner()).get_mut(&stream_id) {
                    follow.usage.observe(&value, &key, owner, host);
                }
                if value["type"].as_str() == Some("snapshot") {
                    ready.send_replace(true);
                }
            }
        }
        DshMuxFrame::End { stream_id } | DshMuxFrame::Error { stream_id, .. } => {
            streams.lock().unwrap_or_else(|e| e.into_inner()).remove(&stream_id);
        }
    }
}

fn native_queue_view(queue: &Value) -> Value {
    let Some(items) = queue.as_array() else { return Value::Null; };
    Value::Array(items.iter().filter_map(|item| {
        let id = item["id"].as_str().filter(|id| !id.is_empty())?;
        let placement = item["placement"].as_str()?;
        if !matches!(placement, "queued" | "steering") { return None; }
        let mut text = String::new();
        let mut attachment_count = 0;
        for part in item["content"].as_array().into_iter().flatten() {
            match part["type"].as_str() {
                Some("text") => text.push_str(part["text"].as_str().unwrap_or_default()),
                Some("image" | "file") => attachment_count += 1,
                _ => {}
            }
        }
        Some(json!({ "id": id, "placement": placement, "text": text, "attachmentCount": attachment_count }))
    }).collect())
}

#[path = "dsh_deliverables.rs"]
mod deliverables;

fn project_follow_frame(store: &SessionStore, key: &SessionKey, frame: &Value,owner:&EndpointOwner) {
    match frame["type"].as_str() {
        Some("snapshot") => {
            commands::project_control_baseline(store, key, &frame["projections"]);
            if let Some(values) = frame["projections"]["values"].as_object().or_else(|| frame["projections"].as_object()) {
                let mut patch = serde_json::Map::new();
                for k in ["title", "actionCards", "goal", "agentTeam", "inbox", "todos", "planMode", "suggestedActions"] {
                    if let Some(v) = values.get(k) {
                        patch.insert(k.to_owned(), v.clone());
                    }
                }
                if !patch.is_empty() { store.apply_delta(key, SessionDelta::NativeExtPatched { patch: Value::Object(patch) }); }
                if let Some(todos) = values.get("todos") { super::subagent_projection::project_dsh_todos(store, key, todos); }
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
                    if !deliverables::project(store, key, ev, owner, rec["seq"].as_u64()) {
                        project_dsh_durable_event(store, key, ev);
                    }
                    project_dsh_team_terminal(store,key,ev,owner);
                }
            }
        }
        Some("event") => {
            let ev = frame.get("event").unwrap_or(frame);
            if !deliverables::project(store, key, ev, owner, frame["seq"].as_u64()) {
                project_dsh_durable_event(store, key, ev);
            }
            project_dsh_team_terminal(store,key,ev,owner);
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

fn project_dsh_team_terminal(store:&SessionStore,key:&SessionKey,ev:&Value,owner:&EndpointOwner){
 if ev["type"]!="turn/end"{return}
 let (runtime_id,generation)=match owner{EndpointOwner::Hosted{runtime_id,generation}=>(Some(runtime_id.as_str()),generation),EndpointOwner::Direct{generation,..}=>(None,generation)};
 let data=&ev["data"];let Some(turn)=data["turn"].as_u64() else{return};let Some(seq)=ev["seq"].as_u64() else{return};
 let (kind,status)=match data["reason"]["kind"].as_str(){Some("completed")=>("completed","COMPLETED"),Some("aborted")=>("cancelled","CANCELLED"),Some("error"|"blocked"|"max-tokens")=>("failed","FAILED"),_=>return};
 let turn_id=turn.to_string();let expected=serde_json::to_value(owner).expect("DSH native owner serializes");
 let Some((counter,summary))=store.inspect_snapshot(key,|s|{
  if s.native_ext["dshOwner"]!=expected{return None}
  let last=&s.native_ext["dshTeamTerminal"];if last["generation"]==generation.as_str()&&last["seq"].as_u64().is_some_and(|old|seq<=old){return None}
  let summary=s.messages.iter().rev().find(|m|m.role=="assistant"&&!m.streaming&&(m.turn_id.as_deref()==Some(turn_id.as_str())||m.meta["data"]["turn"].as_u64()==Some(turn))).map(|m|m.text.chars().take(4000).collect::<String>());
  Some((last["counter"].as_u64().unwrap_or(0).saturating_add(1),summary))
 }).flatten() else{return};
 let receipt=json!({"turnId":turn_id,"status":status,"summary":summary,"runtimeId":runtime_id,"generation":generation});
 let _=store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"dshTeamTerminal":{"counter":counter,"seq":seq,"kind":kind,"generation":generation},"teamTurnReceipt":receipt})},|current|current.is_some_and(|s|s.native_ext["dshOwner"]==expected&&!(s.native_ext["dshTeamTerminal"]["generation"]==generation.as_str()&&s.native_ext["dshTeamTerminal"]["seq"].as_u64().is_some_and(|old|seq<=old))));
}
#[path = "dsh_usage_receipt.rs"]
mod measured_usage;
#[path = "dsh_usage_follow.rs"]
mod usage_follow;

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
                    turn_id: store.inspect_snapshot(key,|s|s.run_state.active_turn_id.clone()).flatten(), streaming: false, meta: ev.clone(), updated_at_ms: now_ms(),
                    blocks: Vec::new(),
                    content_rev: 0,
                },
            });
        }
        Some("message/assistant" | "assistant/message") => {
            let text = data["text"].as_str().or_else(|| data["content"][0]["text"].as_str()).unwrap_or("");
            let id = ev["seq"].as_i64().map(|s| format!("seq-{s}")).unwrap_or_else(|| next_id("asst"));
            store.apply_delta(key, SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id, role: "assistant".into(), text: text.into(), thought: data["reasoning"].as_str().map(str::to_owned),
                    tool_calls: Vec::new(), turn_id: store.inspect_snapshot(key,|s|s.run_state.active_turn_id.clone()).flatten(), streaming: false, meta: ev.clone(), updated_at_ms: now_ms(),
                    blocks: Vec::new(),
                    content_rev: 0,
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
    let cache_miss = params["promptTokens"].as_u64().unwrap_or(0).saturating_add(params["cacheCreationTokens"].as_u64().unwrap_or(0)) as f64;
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
#[path = "dsh_owner.rs"]
mod owner;
#[path = "dsh_transport.rs"]
mod transport;
#[path = "dsh_vault.rs"]
mod vault;
#[path = "dsh_recovery.rs"]
mod recovery;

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
                    blocks: Vec::new(),
                    content_rev: 0,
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
                    streaming: false,
                    meta: {
                        let mut meta = ev["meta"].clone();
                        if let Some(obj) = meta.as_object_mut() { obj.remove("dshPresentedFiles"); }
                        meta
                    },
                    updated_at_ms: now_ms(),
                    blocks: Vec::new(),
                    content_rev: 0,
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
