//! Direct native HTTP OpenCode ProviderDriver (zero intermediate layers).
//! Speaks OpenCode's native `/api/...` HTTP and `/api/event` SSE contract.

use super::opencode_projection::{opencode_event_key, parse_opencode_messages, project_opencode_sse_event};
use crate::{
    opencode_proxy::OpenCodeProxy,
    permissions::opencode as opencode_perms,
    session_runtime::{
        driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
        store::SessionStore,
        types::{
            now_ms, ConfigOption, ProviderId, RunPhase, RunState, SessionAttachment, SessionDelta,
            SessionKey, SessionSnapshot, SessionSummary,
        },
    },
};
#[path = "opencode_recovery.rs"]
mod recovery;
#[path = "opencode_live_controls.rs"]
mod live_controls;
#[path = "opencode_usage_capture.rs"]
mod usage_capture;
#[path = "opencode_usage_sample.rs"]
mod usage_sample;

use base64::Engine as _;
use futures_util::StreamExt;
use reqwest::{Client, Method, StatusCode};
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    io::Write as _,
    sync::{Arc, Mutex, OnceLock},
    time::Duration,
};
use url::Url;

#[derive(Clone)]
struct OpenCodeAuth {
    username: String,
    password: String,
}

fn catalog_etag_cache() -> &'static Mutex<HashMap<String, (String, Value)>> {
    static CACHE: OnceLock<Mutex<HashMap<String, (String, Value)>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn is_etag_catalog_route(url: &str) -> bool {
    let Ok(parsed) = Url::parse(url) else { return false; };
    matches!(
        parsed.path(),
        "/api/config"
            | "/api/model"
            | "/api/provider"
            | "/api/agent"
            | "/api/skill"
            | "/api/command"
            | "/api/project"
            | "/api/location"
            | "/api/config/shell"
    )
}

#[derive(Debug, Clone, Default)]
struct OpenCodeSessionConfig {
    model: Option<String>,
    variant: Option<String>,
    agent: Option<String>,
    permission_mode: Option<String>,
}

#[derive(Clone)]
struct OpenCodeOwner {
    generation: String,
    runtime_id: Option<String>,
}

#[path="opencode_plugin_install.rs"]
mod plugin_install;

pub struct OpenCodeDriver {
    native_team:Option<crate::services::mcp_team::TeamMcpState>,
    plugin_install_gate:tokio::sync::Mutex<()>,
    proxy: OpenCodeProxy,
    shared_config: Option<crate::opencode_config::ConfigState>,
    store: SessionStore,
    attached_sse: Arc<Mutex<HashMap<(u16, String, Option<String>), tokio::sync::watch::Receiver<bool>>>>,
    configs: Arc<Mutex<HashMap<SessionKey, OpenCodeSessionConfig>>>,
    owners: Arc<Mutex<HashMap<SessionKey, OpenCodeOwner>>>,
}

impl OpenCodeDriver {
    pub fn new(proxy: OpenCodeProxy, store: SessionStore) -> Self {
        Self {
            proxy,
            shared_config:None,
            store,
            native_team:None,
            plugin_install_gate:tokio::sync::Mutex::new(()),
            attached_sse: Arc::new(Mutex::new(HashMap::new())),
            configs: Arc::new(Mutex::new(HashMap::new())),
            owners: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    pub(crate) fn with_shared_config(mut self,config:Option<crate::opencode_config::ConfigState>)->Self{self.shared_config=config;self}
    pub(crate) fn with_native_team(mut self,team:Option<crate::services::mcp_team::TeamMcpState>)->Self{self.native_team=team;self}
    fn native_team_scope(&self,ctx:&DriverContext,key:&SessionKey,action:&str,params:&Value)->Result<Value,DriverError>{
        if ctx.profile!=key.profile||key.provider!=ProviderId::Opencode{return Err(DriverError::conflict("OpenCode native Team owner mismatch"))}
        let state=self.native_team.as_ref().ok_or_else(||DriverError::unavailable("Native Team is unavailable"))?;
        let owner=self.owners.lock().unwrap().get(key).cloned().ok_or_else(||DriverError::conflict("OpenCode has no admitted native owner"))?;
        let runtime=owner.runtime_id.as_deref().ok_or_else(||DriverError::conflict("OpenCode has no managed runtime"))?;
        let generation=owner.generation.as_str();
        if ctx.runtime_selection().is_some_and(|r|r!=runtime)||ctx.opencode_generation.as_deref().is_some_and(|g|g!=generation){return Err(DriverError::conflict("OpenCode Team owner changed"))}
        if action=="team_scope_release"{state.retire_native_member(key,runtime,generation);return Ok(json!({"retired":true}))}
        let resolved=self.resolved_context(ctx,Some(key))?;
        let directory=self.store.inspect_snapshot(key,|s|super::opencode_approvals::session_directory(s).filter(|d|!d.is_empty()).map(str::to_owned)).flatten().ok_or_else(||DriverError::conflict("OpenCode native Team has no confirmed location"))?;
        if resolved.opencode_generation.as_deref()!=Some(generation)||!state.provider_host_ready(&key.profile,ProviderId::Opencode,runtime,generation,&directory){return Err(DriverError::unavailable("Native OpenCode Team plugin has not registered for this runtime location"))}
        if action=="team_scope_probe"{return Ok(json!({"ready":true,"runtimeId":runtime,"generation":generation,"directory":directory}))}
        let actor=params["actor"].as_str().filter(|v|!v.is_empty()).ok_or_else(||DriverError::bad_request("Team actor required"))?;
        let token=params["actorToken"].as_str().filter(|v|!v.is_empty()).ok_or_else(||DriverError::bad_request("Team actor token required"))?;
        let proxy=self.proxy.clone();let store=self.store.clone();let owners=self.owners.clone();let configs=self.configs.clone();let runtime_id=runtime.to_owned();let generation_id=generation.to_owned();let owned_directory=directory.clone();
        let guard=Arc::new(move|key:&SessionKey,write:bool|{
            if proxy.generation_for_runtime(&runtime_id).as_deref()!=Some(generation_id.as_str())||!owners.lock().unwrap().get(key).is_some_and(|o|o.runtime_id.as_deref()==Some(runtime_id.as_str())&&o.generation==generation_id){return false}
            if write&&configs.lock().unwrap().get(key).is_some_and(|cfg|cfg.agent.as_deref()==Some("plan")){return false}
            store.inspect_snapshot(key,|s|s.native_ext["openCodeRuntimeId"]==runtime_id&&super::opencode_approvals::session_directory(s)==Some(owned_directory.as_str())&&(!write||s.run_state.phase==RunPhase::Running)).unwrap_or(false)
        });
        if !state.bind_native_member(actor,token,key.clone(),runtime,generation,guard){return Err(DriverError::conflict("OpenCode Team actor binding rejected"))}
        Ok(json!({"attached":true,"runtimeId":runtime,"generation":generation,"sessionId":key.conversation_id}))
    }
    fn resolved_context(&self, ctx: &DriverContext, key: Option<&SessionKey>) -> Result<DriverContext, DriverError> {
        if !self.proxy.requires_generation() { return Ok(ctx.clone()); }
        let saved = key.and_then(|key| self.store.inspect_snapshot(key, |snap| {
            snap.native_ext["openCodeRuntimeId"].as_str().map(str::to_owned)
        }).flatten());
        let cached = key.and_then(|key| self.owners.lock().unwrap().get(key).and_then(|o| o.runtime_id.clone()));
        let retained = saved.or(cached);
        if retained.as_deref().zip(ctx.runtime_selection()).is_some_and(|(owner, requested)| owner != requested) {
            return Err(DriverError::conflict("OpenCode session belongs to another runtime"));
        }
        let runtime = retained.or_else(|| ctx.runtime_selection().map(str::to_owned)).or_else(|| {
            ctx.opencode_generation.as_deref().and_then(|generation| self.proxy.runtime_for_generation(generation))
        }).ok_or_else(|| DriverError::unavailable("OpenCode session owner has not been established"))?;
        let generation = self.proxy.generation_for_runtime(&runtime)
            .ok_or_else(|| DriverError::unavailable("OpenCode upstream is not active"))?;
        if ctx.opencode_generation.as_deref().is_some_and(|expected| expected != generation) {
            return Err(DriverError::conflict("OpenCode native generation changed"));
        }
        let mut resolved = ctx.clone();
        resolved.instance_id = Some(runtime);
        resolved.opencode_generation = Some(generation);
        Ok(resolved)
    }

    async fn resolved_context_with_host(&self,ctx:&DriverContext,key:Option<&SessionKey>)->Result<DriverContext,DriverError>{
        match self.resolved_context(ctx,key){
            Ok(resolved)=>Ok(resolved),
            Err(err) if err.status==StatusCode::SERVICE_UNAVAILABLE && ctx.has_host_requests() && self.proxy.requires_generation() && ctx.opencode_generation.is_none()=>{
                let owner=key.and_then(|k|self.store.inspect_snapshot(k,|s|s.native_ext["openCodeRuntimeId"].as_str().map(str::to_owned)).flatten());
                let runtime=owner.or_else(||ctx.runtime_selection().map(str::to_owned)).ok_or(err)?;
                ctx.request_host(crate::session_runtime::host_requests::HostRequest{provider:ProviderId::Opencode,profile:ctx.profile.clone(),runtime_id:Some(runtime.clone()),conversation_id:key.map(|k|k.conversation_id.clone()),kind:"prepare".into(),intent:json!({})}).await?;
                let mut bound=ctx.clone();bound.runtime_id=Some(runtime);self.resolved_context(&bound,key)
            }
            Err(err)=>Err(err)
        }
    }

    fn owner_is_live(&self, owner: &OpenCodeOwner) -> bool {
        self.proxy.resolve_upstream_auth(Some(&owner.generation)).is_some()
    }

    fn owner_matches(owner: &OpenCodeOwner, ctx: &DriverContext) -> bool {
        match (owner.runtime_id.as_deref(), ctx.runtime_selection()) {
            (Some(owner_id), Some(request_id)) => owner_id == request_id,
            _ => ctx.opencode_generation.as_deref().is_none_or(|generation| generation == owner.generation),
        }
    }

    fn claim_owner(&self, ctx: &DriverContext, key: &SessionKey) -> bool {
        let Some(generation) = ctx.opencode_generation.as_ref() else { return true; };
        let mut owners = self.owners.lock().unwrap();
        if owners.get(key).is_some_and(|owner| self.owner_is_live(owner) && !Self::owner_matches(owner, ctx)) { return false; }
        let runtime_id = ctx.runtime_selection().map(str::to_owned)
            .or_else(|| owners.get(key).and_then(|owner| owner.runtime_id.clone()));
        owners.insert(key.clone(), OpenCodeOwner { generation: generation.clone(), runtime_id });
        true
    }

    fn require_owner_claim(&self, ctx: &DriverContext, key: &SessionKey) -> Result<(), DriverError> {
        if !self.claim_owner(ctx, key) {
            return Err(DriverError::conflict("OpenCode session belongs to another runtime"));
        }
        Ok(())
    }

    fn runtime_for(&self, ctx: &DriverContext, key: &SessionKey) -> Option<String> {
        self.owners.lock().unwrap().get(key).and_then(|owner| owner.runtime_id.clone())
            .or_else(|| ctx.runtime_selection().map(str::to_owned))
    }

    fn upstream_with_sse(&self, ctx: &DriverContext, key: Option<&SessionKey>) -> Result<(String, OpenCodeAuth, Client, tokio::sync::watch::Receiver<bool>), DriverError> {
        let resolved = self.resolved_context(ctx, key)?;
        let ctx = &resolved;
        let bound = key
            .and_then(|key| self.owners.lock().unwrap().get(key).cloned())
            .filter(|owner| self.owner_is_live(owner));
        if bound.as_ref().is_some_and(|owner| !Self::owner_matches(owner, ctx)) {
            return Err(DriverError::conflict("OpenCode session belongs to another runtime"));
        }
        let generation = ctx.opencode_generation.as_deref()
            .or_else(|| bound.as_ref().map(|owner| owner.generation.as_str()));
        if self.proxy.requires_generation() && generation.is_none() {
            return Err(DriverError::unavailable("OpenCode session owner has not been established"));
        }
        let (port, username, password, client) = self.proxy.resolve_upstream_auth(generation)
            .ok_or_else(|| DriverError::unavailable("OpenCode upstream is not active"))?;
        if let Some(generation) = generation.filter(|_| self.proxy.requires_generation()) {
            if !self.proxy.pin_managed(generation) { return Err(DriverError::unavailable("OpenCode native generation changed")); }
        }
        let auth = OpenCodeAuth { username, password };
        let sse_ready = self.ensure_sse_bridge(port, &auth, &client, &ctx.profile, generation);
        Ok((format!("http://127.0.0.1:{port}/api"), auth, client, sse_ready))
    }

    fn upstream(&self, ctx: &DriverContext, key: Option<&SessionKey>) -> Result<(String, OpenCodeAuth, Client), DriverError> {
        let (base, auth, client, _) = self.upstream_with_sse(ctx, key)?;
        Ok((base, auth, client))
    }

    /// Waits briefly for a cold SSE subscription to establish before firing the first prompt.
    async fn upstream_ready(&self, ctx: &DriverContext, key: Option<&SessionKey>) -> Result<(String, OpenCodeAuth, Client), DriverError> {
        let (base, auth, client, mut sse_ready) = self.upstream_with_sse(ctx, key)?;
        if !*sse_ready.borrow() {
            let _ = tokio::time::timeout(
                Duration::from_millis(1500),
                sse_ready.wait_for(|ready| *ready),
            )
            .await;
        }
        Ok((base, auth, client))
    }

    /// The native stream belongs to an exact runtime generation and profile.
    fn ensure_sse_bridge(&self, port: u16, auth: &OpenCodeAuth, client: &Client, profile: &str, generation: Option<&str>) -> tokio::sync::watch::Receiver<bool> {
        let key = (port, profile.to_owned(), generation.map(str::to_owned));
        let (ready_tx, ready_rx) = {
            let mut guard = self.attached_sse.lock().unwrap();
            if let Some(existing) = guard.get(&key) {
                return existing.clone();
            }
            let (tx, rx) = tokio::sync::watch::channel(false);
            guard.insert(key.clone(), rx.clone());
            (tx, rx)
        };
        let store = self.store.clone();
        let attached = self.attached_sse.clone();
        let client = client.clone();
        let auth = auth.clone();
        let profile = profile.to_owned();
        let generation = generation.map(str::to_owned);
        let owners = self.owners.clone();
        let configs = self.configs.clone();
        let proxy = self.proxy.clone();
        tokio::spawn(async move {
            let project = |event: &Value| {
                if live_controls::project_inventory(&store,&owners,&profile,generation.as_deref(),event){return;}
                let mut owned=None;
                if let Some(generation)=generation.as_ref(){
                    let Some(key)=opencode_event_key(&profile,event) else{return};
                    let Some(owner)=owners.lock().unwrap().get(&key).filter(|owner|&owner.generation==generation).cloned() else{return};
                    owned=Some((key,owner));
                }
                if let Some(key)=opencode_event_key(&profile,event){
                    live_controls::project_selection(&store,&configs,&owners,&key,generation.as_deref(),event);
                }
                project_opencode_sse_event(&store,&profile,event);
                if let Some((key,owner))=owned.as_ref(){
                    let Some(runtime)=owner.runtime_id.as_deref() else{return};
                    let Some(event_id)=event["id"].as_str().filter(|id|!id.is_empty()) else{return};
                    let Some(seq)=event["durable"]["seq"].as_u64() else{return};
                    if event["durable"]["aggregateID"].as_str()!=Some(key.conversation_id.as_str()){return}
                    let owns=|s:&SessionSnapshot|s.native_ext["openCodeRuntimeId"].as_str()==Some(runtime)&&owners.lock().unwrap().get(key).is_some_and(|o|o.generation==owner.generation&&o.runtime_id==owner.runtime_id);
                    let props=event.get("data").or_else(||event.get("properties")).unwrap_or(event);
                    let kind=event["type"].as_str().unwrap_or("");
                    if matches!(kind,"session.execution.started"|"session.inbox.delivered"|"session.step.started"){
                        if let Some(snapshot)=store.snapshot(key).filter(&owns){
                            let prior=&snapshot.native_ext["openCodeVoiceScope"];
                            let mut cycle=if kind=="session.execution.started"{json!({"generation":owner.generation,"seq":seq,"executionId":event_id,"prompts":[],"assistants":[]})}else if prior["generation"]==owner.generation.as_str()&&prior["seq"].as_u64().is_some_and(|old|seq>old)&&prior["executionId"].is_string(){prior.clone()}else{Value::Null};
                            if cycle.is_object()&&(kind!="session.execution.started"||prior["generation"]!=owner.generation.as_str()||prior["seq"].as_u64().is_none_or(|old|seq>old)){
                                let (field,id)=if kind=="session.inbox.delivered"{("prompts",props["inboxID"].as_str())}else{("assistants",props["assistantMessageID"].as_str())};
                                if let Some(id)=id.filter(|s|!s.is_empty()){if let Some(rows)=cycle[field].as_array_mut(){if !rows.iter().any(|v|v.as_str()==Some(id)){rows.push(json!(id));}}}
                                cycle["seq"]=json!(seq);
                                let _=store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"openCodeVoiceScope":cycle})},|s|s.is_some_and(|s|owns(s)&&s.native_ext["openCodeVoiceScope"]==*prior));
                            }
                        }
                        return;
                    }
                    let (kind,status)=match kind{"session.execution.succeeded"=>("completed","COMPLETED"),"session.execution.failed"=>("failed","FAILED"),"session.execution.interrupted"=>("cancelled","CANCELLED"),_=>return};
                    let Some(snapshot)=store.snapshot(key).filter(&owns)else{return};
                    let last=&snapshot.native_ext["openCodeTerminal"];if last["generation"]==owner.generation.as_str()&&last["seq"].as_u64().is_some_and(|old|seq<=old){return;}
                    let counter=last["counter"].as_u64().unwrap_or(0).saturating_add(1);
                    let cycle=&snapshot.native_ext["openCodeVoiceScope"];
                    let (prompt_id,summary)=if cycle["generation"]==owner.generation.as_str()&&cycle["seq"].as_u64().is_some_and(|old|old<seq)&&cycle["prompts"].as_array().is_some_and(|a|a.len()==1){
                        let ids=cycle["assistants"].as_array();
                        let text=snapshot.messages.iter().filter(|m|m.role=="assistant"&&ids.is_some_and(|a|a.iter().any(|v|v.as_str()==Some(m.id.as_str())))).map(|m|m.text.as_str()).collect::<Vec<_>>().join("\n\n");
                        (cycle["prompts"][0].as_str(),Some(text))
                    }else{(None,None)};
                    let receipt=json!({"turnId":event_id,"status":status,"summary":summary,"runtimeId":runtime,"generation":owner.generation,"voicePromptId":prompt_id,"voiceExecutionId":cycle["executionId"]});
                    let _=store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"openCodeTerminal":{"kind":kind,"counter":counter,"executionId":event_id,"generation":owner.generation,"seq":seq},"openCodeVoiceScope":Value::Null,"teamTurnReceipt":receipt})},|current|current.is_some_and(|s|owns(s)&&s.native_ext["openCodeVoiceScope"]==*cycle&&!(s.native_ext["openCodeTerminal"]["generation"]==owner.generation.as_str()&&s.native_ext["openCodeTerminal"]["seq"].as_u64().is_some_and(|old|seq<=old))));
                }
            };
            let url = format!("http://127.0.0.1:{port}/api/event");
            const MAX_SSE_BUFFER_BYTES: usize = 16 * 1024 * 1024;
            const MAX_UNOWNED_RECONNECT_ATTEMPTS: u32 = 8;
            let mut attempt: u32 = 0;
            let mut subscribed = false;
            loop {
                let mut saw_shutdown = false;
                let mut connected_ok = false;
                let usage_opened_at = now_ms();
                let req = client
                    .get(&url)
                    .basic_auth(&auth.username, Some(&auth.password))
                    .header("accept", "text/event-stream")
                    .header("accept-encoding", "gzip");
                match req.send().await {
                    Ok(resp) if !resp.status().is_success() => {
                        let status = resp.status();
                        eprintln!("[agclio:opencode] SSE bridge rejected with HTTP {status}");
                        if status == reqwest::StatusCode::UNAUTHORIZED || status == reqwest::StatusCode::FORBIDDEN {
                            break;
                        }
                    }
                    Ok(resp) => {
                        let _ = ready_tx.send_replace(true);
                        connected_ok = true;
                        attempt = 0;
                        let is_gzip = resp
                            .headers()
                            .get(reqwest::header::CONTENT_ENCODING)
                            .and_then(|v| v.to_str().ok())
                            .is_some_and(|v| v.to_ascii_lowercase().contains("gzip"));
                        let mut gz_decoder = is_gzip.then(|| flate2::write::GzDecoder::new(Vec::<u8>::new()));
                        let mut stream = resp.bytes_stream();
                        let (mut buf, mut data_buf, mut last_sse_warn) = (Vec::new(), Vec::new(), None::<std::time::Instant>);
                        let recover = subscribed;
                        subscribed = true;
                        let recovery = async {
                            if recover {
                                recovery::reconcile(&store, &proxy, &owners, &key, &client, &auth).await;
                            }
                        };
                        tokio::pin!(recovery);
                        let mut recovering = recover;
                        let mut usage = usage_capture::Capture::open(&proxy,&profile,generation.as_deref(),usage_opened_at);
                        loop {
                            let chunk = tokio::select! {
                                chunk = stream.next() => chunk,
                                _ = &mut recovery, if recovering => {
                                    recovering = false;
                                    continue;
                                }
                            };
                            let Some(Ok(chunk)) = chunk else { break; };

                            let decoded_chunk: Vec<u8>;
                            let bytes: &[u8] = if let Some(decoder) = gz_decoder.as_mut() {
                                if decoder.write_all(&chunk).is_err() || decoder.flush().is_err() {
                                    eprintln!("[agclio:opencode] SSE gzip decode failed; closing stream");
                                    break;
                                }
                                decoded_chunk = std::mem::take(decoder.get_mut());
                                &decoded_chunk
                            } else {
                                &chunk
                            };
                            if buf.len().saturating_add(bytes.len()) > MAX_SSE_BUFFER_BYTES {
                                if last_sse_warn.is_none_or(|t| t.elapsed() >= Duration::from_secs(30)) { eprintln!("[agclio:opencode] SSE line buffer exceeded limit; dropping frame"); last_sse_warn = Some(std::time::Instant::now()); }
                                buf.clear();
                                data_buf.clear();
                                usage_capture::gap(&mut usage);
                                continue;
                            }
                            // HTTP chunks can split UTF-8; parse only complete SSE lines.
                            let scan_from = buf.len();
                            buf.extend_from_slice(bytes);
                            let mut consumed = 0;
                            for pos in memchr::memchr_iter(b'\n', &buf[scan_from..]) {
                                let end = scan_from + pos;
                                let line = &buf[consumed..end];
                                consumed = end + 1;
                                if line.iter().all(|&b| b == b'\r') {
                                    if !data_buf.is_empty() {
                                        if let Ok(ev) = serde_json::from_slice::<Value>(&data_buf) {
                                            if ev["type"].as_str() == Some("location.shutdown") {
                                                saw_shutdown = true;
                                            }
                                            let observed_at = now_ms();
                                            project(&ev);
                                            usage_capture::collect_owned(&mut usage,&proxy,&owners,&store,&ev,observed_at).await;
                                        } else { usage_capture::gap(&mut usage); }
                                        data_buf.clear();
                                    }
                                } else if let Some(data) = line.strip_prefix(b"data:") {
                                    let data = std::str::from_utf8(data)
                                        .map_or(data, |text| text.trim().as_bytes());
                                    if data_buf.len().saturating_add(data.len()) > MAX_SSE_BUFFER_BYTES {
                                        if last_sse_warn.is_none_or(|t| t.elapsed() >= Duration::from_secs(30)) { eprintln!("[agclio:opencode] SSE data frame exceeded limit; dropping frame"); last_sse_warn = Some(std::time::Instant::now()); }
                                        data_buf.clear();
                                        usage_capture::gap(&mut usage);
                                        continue;
                                    }
                                    if !data_buf.is_empty() {
                                        data_buf.push(b'\n');
                                    }
                                    data_buf.extend_from_slice(data);
                                }
                            }
                            buf.drain(..consumed);
                        }
                    }
                    Err(_) => {}
                }
                // A disconnected HTTP feed has no native cursor replay. Do not
                // let the old connection's readiness release a new prompt.
                let _ = ready_tx.send_replace(false);
                if saw_shutdown {
                    break;
                }
                if let Some(gen_id) = generation.as_ref() {
                    let still_live = proxy.resolve_upstream_auth(Some(gen_id)).is_some();
                    if !still_live {
                        owners.lock().unwrap().retain(|_, o| &o.generation != gen_id);
                        break;
                    }
                    let still_owned = owners.lock().unwrap().values().any(|o| &o.generation == gen_id);
                    if !still_owned {
                        break;
                    }
                }
                attempt = attempt.saturating_add(1);
                if generation.is_none() && attempt > MAX_UNOWNED_RECONNECT_ATTEMPTS {
                    break;
                }
                let backoff_secs = if connected_ok { 1 } else { 1u64 << (attempt - 1).min(4) };
                tokio::time::sleep(Duration::from_secs(backoff_secs)).await;
            }
            attached.lock().unwrap().remove(&key);
        });
        ready_rx
    }

    fn native_create_config(params: &mut Value) -> Result<OpenCodeSessionConfig, DriverError> {
        let mut cfg = OpenCodeSessionConfig {
            agent: params["agent"].as_str().map(str::to_owned),
            permission_mode: params["permissionMode"].as_str().map(str::to_owned),
            ..OpenCodeSessionConfig::default()
        };
        if let Some(model) = params.get("model").filter(|value| !value.is_null()) {
            let (model, id) = build_model_ref(model, params["variant"].as_str())?;
            cfg.model = Some(id);
            cfg.variant = model["variant"].as_str().map(str::to_owned);
            params["model"] = model;
        }
        if let Some(mode) = cfg.permission_mode.as_deref() {
            if !opencode_perms::is_valid_mode(mode) {
                return Err(DriverError::bad_request(format!("Unknown OpenCode permission mode: {mode}")));
            }
            if let Some(rules) = opencode_perms::session_rules(mode, cfg.agent.as_deref().unwrap_or("")) {
                params["permissions"] = json!(rules);
            }
        }
        if let Some(fields) = params.as_object_mut() {
            for key in ["cwd", "directory", "variant", "permissionMode"] { fields.remove(key); }
        }
        Ok(cfg)
    }

    // The catalog is the source of truth: only an advertised slash command may use the command route.
    async fn native_input(
        base: &str, password: &OpenCodeAuth, client: &Client, dir: Option<&str>, mut body: Value,
    ) -> Result<(&'static str, Value), DriverError> {
        let text = body["text"].as_str().unwrap_or_default();
        let Some(command) = text.trim_start().strip_prefix('/') else { return Ok(("prompt", body)); };
        let split = command.find(char::is_whitespace).unwrap_or(command.len());
        let (name, args) = command.split_at(split);
        if name.is_empty() || name.contains('/') || name.contains('\\') {
            return Ok(("prompt", body));
        }
        let read = |tail: &'static str| async move {
            Self::request_json(client, Method::GET, append_directory_query(&format!("{base}/{tail}"), dir),
                password, None, Duration::from_secs(12)).await
        };
        let (status, response) = read("command").await?;
        ensure_ok(status, &response, "command catalog")?;
        let entries = native_catalog_entries(&response, "command")?;
        if entries.iter().any(|row| matches!(row["name"].as_str(), Some(actual) if actual.trim_start_matches('/') == name)) {
            let mut command_body = json!({ "name": name, "text": args.trim() });
            if let Some(files) = body.get("files") { command_body["files"] = files.clone(); }
            if let Some(delivery) = body.get("delivery") { command_body["delivery"] = delivery.clone(); }
            return Ok(("command", command_body));
        }
        let (status, response) = read("skill").await?;
        ensure_ok(status, &response, "skill catalog")?;
        let Some(id) = native_catalog_entries(&response, "skill")?.iter()
            .find_map(|row| row["id"].as_str().filter(|id| *id == name)) else {
            return Err(DriverError::bad_request(format!("OpenCode has no /{name} command or skill in this workspace")));
        };
        body["skills"] = json!([{ "id": id }]);
        Ok(("prompt", body))
    }

    async fn request_json(
        client: &Client,
        method: Method,
        url: String,
        auth: &OpenCodeAuth,
        body: Option<&Value>,
        timeout: Duration,
    ) -> Result<(StatusCode, Value), DriverError> {
        Self::request_json_with_delivery(client, method, url, auth, body, timeout, false).await
    }

    async fn request_json_with_delivery(
        client: &Client,
        method: Method,
        url: String,
        auth: &OpenCodeAuth,
        body: Option<&Value>,
        timeout: Duration,
        turn_submission: bool,
    ) -> Result<(StatusCode, Value), DriverError> {
        let cacheable = method == Method::GET && is_etag_catalog_route(&url);
        let cached = if cacheable {
            catalog_etag_cache()
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .get(&url)
                .cloned()
        } else {
            None
        };
        let mut req = client
            .request(method, &url)
            .basic_auth(&auth.username, Some(&auth.password))
            .timeout(timeout);
        if let Some((ref etag, _)) = cached {
            req = req.header(reqwest::header::IF_NONE_MATCH, etag.as_str());
        }
        if let Some(payload) = body {
            req = req.json(payload);
        }
        let resp = req
            .send()
            .await
            .map_err(|e| {
                let definitely_unsent = e.is_builder() || e.is_connect();
                let mut error = DriverError::unavailable(e.to_string());
                if turn_submission && !definitely_unsent {
                    // The peer may have admitted the user input before losing the response.
                    // Keep the bridge transaction reserved; do not allow a second native write.
                    error.outcome = None;
                }
                error
            })?;
        let status = resp.status();
        if status == StatusCode::NOT_MODIFIED {
            if let Some((_, cached_value)) = cached {
                return Ok((StatusCode::OK, cached_value));
            }
        }
        let etag = if cacheable && status.is_success() {
            resp.headers()
                .get(reqwest::header::ETAG)
                .and_then(|v| v.to_str().ok())
                .map(str::trim)
                .filter(|v| !v.is_empty())
                .map(str::to_owned)
        } else {
            None
        };
        let text = resp
            .text()
            .await
            .map_err(|e| DriverError::internal(e.to_string()))?;
        let value = if text.trim().is_empty() {
            Value::Null
        } else {
            serde_json::from_str(&text).unwrap_or_else(|_| json!({ "raw": text }))
        };
        if let Some(etag) = etag {
            let mut guard = catalog_etag_cache().lock().unwrap_or_else(|e| e.into_inner());
            if guard.len() >= 64 && !guard.contains_key(&url) {
                guard.clear();
            }
            guard.insert(url, (etag, value.clone()));
        }
        Ok((status, value))
    }

    fn stored_config(&self, key: &SessionKey) -> Option<OpenCodeSessionConfig> {
        self.configs.lock().unwrap().get(key).cloned()
    }

    fn config_options(cfg: &OpenCodeSessionConfig) -> Vec<ConfigOption> {
        let mut opts = Vec::new();
        if let Some(model) = &cfg.model {
            opts.push(ConfigOption {
                id: "model".to_owned(),
                category: "model".to_owned(),
                label: "Model".to_owned(),
                description: None,
                control_type: None,
                value: json!(model),
                choices: Vec::new(),
            });
        }
        if cfg.model.is_some() {
            opts.push(ConfigOption {
                id: "variant".to_owned(),
                category: "thought_level".to_owned(),
                label: "Variant".to_owned(),
                description: None,
                control_type: None,
                value: json!(cfg.variant),
                choices: Vec::new(),
            });
        }
        if let Some(agent) = &cfg.agent {
            opts.push(ConfigOption {
                id: "agent".to_owned(),
                category: "mode".to_owned(),
                label: "Agent".to_owned(),
                description: None,
                control_type: None,
                value: json!(agent),
                choices: Vec::new(),
            });
        }
        if let Some(perm) = &cfg.permission_mode {
            opts.push(ConfigOption {
                id: "permission".to_owned(),
                category: "permission".to_owned(),
                label: "Permission".to_owned(),
                description: None,
                control_type: None,
                value: json!(perm),
                choices: Vec::new(),
            });
        }
        opts
    }

    fn emit_config_options(&self, key: &SessionKey, cfg: &OpenCodeSessionConfig) {
        self.store.apply_delta(key, SessionDelta::ConfigUpdated { config_options: Self::config_options(cfg) });
    }
}

#[path = "opencode_commands.rs"]
mod commands;

async fn dispatch_simple(
    client: &Client,
    method: Method,
    url: String,
    password: &OpenCodeAuth,
    body: Option<&Value>,
    op: &str,
) -> Result<Value, DriverError> {
    let (status, resp) =
        OpenCodeDriver::request_json(client, method, url, password, body, Duration::from_secs(30))
            .await?;
    ensure_ok(status, &resp, op)?;
    Ok(if resp.is_null() {
        json!({ "ok": true })
    } else {
        resp
    })
}

fn build_opencode_prompt_body(
    input: &Value,
    attachments: &[SessionAttachment],
    params: &Value,
    stored: Option<&OpenCodeSessionConfig>,
) -> Result<Value, DriverError> {
    let mut text_parts = Vec::new();
    let mut files = Vec::new();
    let mut notes = Vec::new();

    if let Some(s) = input.as_str() {
        if !s.trim().is_empty() {
            text_parts.push(s.to_owned());
        }
    } else if let Some(obj) = input.as_object() {
        if let Some(t) = obj.get("text").and_then(Value::as_str).filter(|s| !s.trim().is_empty()) {
            text_parts.push(t.to_owned());
        }
    } else if let Some(arr) = input.as_array() {
        for part in arr {
            match part["type"].as_str() {
                Some("text") => {
                    if let Some(t) = part["text"].as_str().filter(|s| !s.trim().is_empty()) {
                        text_parts.push(t.to_owned());
                    }
                }
                Some("file" | "image") => {
                    if let Some(uri) = part["url"].as_str().or_else(|| part["uri"].as_str()) {
                        files.push(json!({
                            "uri": uri,
                            "name": part["filename"].as_str().or_else(|| part["name"].as_str()).unwrap_or("attachment"),
                            "source": { "type": "inline" }
                        }));
                    }
                }
                _ => {}
            }
        }
    }

    for att in attachments {
        append_attachment_part(att, &mut files, &mut notes);
    }

    if let Some(existing_files) = params.get("files").and_then(Value::as_array) {
        files.extend(existing_files.iter().cloned());
    }

    text_parts.extend(notes);
    let combined_text = text_parts.join("\n\n");
    if combined_text.trim().is_empty() && files.is_empty() {
        return Err(DriverError::bad_request(
            "OpenCode prompt requires non-empty text or attachments",
        ));
    }

    let mut body = if let Some(obj) = params.as_object() {
        obj.clone()
    } else {
        serde_json::Map::new()
    };
    body.remove("directory");
    body.remove("cwd");
    body.insert(
        "text".to_owned(),
        json!(if combined_text.trim().is_empty() {
            "See the attached file."
        } else {
            combined_text.as_str()
        }),
    );
    if !files.is_empty() {
        body.insert("files".to_owned(), Value::Array(files));
    }

    if !body.contains_key("model") {
        if let Some(cfg) = stored {
            if let Some(model) = &cfg.model {
                if let Ok((model_ref, _)) = build_model_ref(&json!(model), cfg.variant.as_deref()) {
                    body.insert("model".to_owned(), model_ref);
                }
            }
        }
    } else if let Some(raw_model) = body.get("model").cloned() {
        let variant = body
            .get("variant")
            .and_then(Value::as_str)
            .or_else(|| stored.and_then(|c| c.variant.as_deref()));
        if let Ok((model_ref, _)) = build_model_ref(&raw_model, variant) {
            body.insert("model".to_owned(), model_ref);
        }
    }
    if !body.contains_key("agent") {
        if let Some(agent) = stored.and_then(|c| c.agent.as_deref()) {
            body.insert("agent".to_owned(), json!(agent));
        }
    }
    Ok(Value::Object(body))
}

fn append_attachment_part(
    att: &SessionAttachment,
    files: &mut Vec<Value>,
    notes: &mut Vec<String>,
) {
    let b64 = att.base64.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let media_ref = att.mime_type.as_deref().is_some_and(|m|
        m.starts_with("audio/") || m.starts_with("video/") || m == "application/pdf");
    if att.reference && b64.is_none() {
        if media_ref {
            if let Ok(uri) = Url::from_file_path(&att.path) {
                files.push(json!({"uri":uri.as_str(),"name":att.name}));
            }
        }
        return;
    }
    let name = if att.name.is_empty() {
        att.path
            .rsplit(['/', '\\'])
            .next()
            .filter(|s| !s.is_empty())
            .unwrap_or("attachment")
    } else {
        att.name.as_str()
    };
    let mime = att
        .mime_type
        .as_deref()
        .filter(|s| !s.is_empty())
        .unwrap_or(if att.is_image {
            "image/png"
        } else {
            "application/octet-stream"
        });

    if let Some(b64) = b64 {
        let is_media = att.is_image || mime.starts_with("image/") || media_ref;
        let uri_mime = if is_media {
            mime
        } else if is_inline_text(mime, b64) {
            "text/plain"
        } else {
            mime
        };
        let uri = if b64.starts_with("data:") {
            b64.to_owned()
        } else {
            format!("data:{uri_mime};base64,{b64}")
        };
        files.push(json!({
            "uri": uri,
            "name": name,
            "source": { "type": "inline" }
        }));
    } else if let Some(url) = att.url.as_deref().filter(|s| !s.is_empty()) {
        files.push(json!({
            "uri": url,
            "name": name,
            "source": { "type": "inline" }
        }));
    } else if att.path.starts_with('/') {
        notes.push(format!("Attached file: {}", att.path));
    }
}

fn is_inline_text(mime: &str, b64: &str) -> bool {
    if mime.starts_with("text/") || matches!(mime, "application/json" | "application/xml") {
        return true;
    }
    base64::engine::general_purpose::STANDARD
        .decode(b64.as_bytes())
        .ok()
        .is_some_and(|bytes| !bytes.contains(&0) && std::str::from_utf8(&bytes).is_ok())
}

fn normalize_permission_reply(result: Option<Value>, error: Option<Value>) -> Value {
    if error.is_some() && result.is_none() {
        return json!({ "decision": "reject" });
    }
    let Some(res) = result else {
        return json!({ "decision": "reject" });
    };
    let raw = res["decision"]
        .as_str()
        .or_else(|| res["reply"].as_str())
        .or_else(|| res["response"].as_str())
        .or_else(|| res.as_str())
        .unwrap_or("reject");
    let decision = match raw {
        "once" | "allow" | "approve" | "accept" => "once",
        "always" | "acceptForSession" => "always",
        _ => "reject",
    };
    let mut out = json!({ "decision": decision });
    if let Some(msg) = res["message"].as_str().filter(|s| !s.is_empty()) {
        out["message"] = json!(msg);
    }
    out
}

fn build_model_ref(model: &Value, variant: Option<&str>) -> Result<(Value, String), DriverError> {
    if let Some(obj) = model.as_object() {
        let provider = obj
            .get("providerID")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| DriverError::bad_request("OpenCode model object missing providerID"))?;
        let id = obj
            .get("id")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| DriverError::bad_request("OpenCode model object missing id"))?;
        let mut out = json!({ "providerID": provider, "id": id });
        if let Some(v) = obj
            .get("variant")
            .and_then(Value::as_str)
            .or(variant)
            .filter(|s| !s.is_empty())
        {
            out["variant"] = json!(v);
        }
        return Ok((out, format!("{provider}/{id}")));
    }
    let raw = model
        .as_str()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| DriverError::bad_request("OpenCode model must be 'provider/model' or object"))?;
    let Some((provider, id)) = raw.split_once('/') else {
        return Err(DriverError::bad_request(
            "OpenCode model must be in 'provider/model' format",
        ));
    };
    if provider.is_empty() || id.is_empty() {
        return Err(DriverError::bad_request(
            "OpenCode model must be in 'provider/model' format",
        ));
    }
    let mut out = json!({ "providerID": provider, "id": id });
    if let Some(v) = variant.filter(|s| !s.is_empty()) {
        out["variant"] = json!(v);
    }
    Ok((out, raw.to_owned()))
}

// OpenCode V2 command/skill list returns { location, data: [...] }.
fn native_catalog_entries<'a>(body: &'a Value, name: &str) -> Result<&'a [Value], DriverError> {
    body.get("data")
        .unwrap_or(body)
        .as_array()
        .map(Vec::as_slice)
        .ok_or_else(|| DriverError::internal(format!("Invalid OpenCode {name} catalog")))
}

fn unwrap_data(body: &Value) -> &Value {
    if body["data"].is_object() {
        &body["data"]
    } else {
        body
    }
}

fn require_str<'a>(params: &'a Value, keys: &[&str]) -> Result<&'a str, DriverError> {
    for k in keys {
        if let Some(val) = params.get(*k).and_then(Value::as_str).filter(|s| !s.is_empty()) {
            return Ok(val);
        }
    }
    Err(DriverError::bad_request(format!(
        "Missing required parameter: {}",
        keys[0]
    )))
}

fn encode_seg(raw: &str) -> String {
    url::form_urlencoded::byte_serialize(raw.as_bytes())
        .collect::<String>()
        .replace('+', "%20")
}

fn append_directory_query(base_url: &str, directory: Option<&str>) -> String {
    let Some(dir) = directory.filter(|s| !s.is_empty()) else {
        return base_url.to_owned();
    };
    let Ok(mut url) = Url::parse(base_url) else {
        return base_url.to_owned();
    };
    url.query_pairs_mut().append_pair("location[directory]", dir);
    url.into()
}

fn ensure_ok(status: StatusCode, body: &Value, op: &str) -> Result<(), DriverError> {
    if status.is_success() {
        Ok(())
    } else {
        Err(error_from_status(status, body, op))
    }
}

fn error_from_status(status: StatusCode, body: &Value, op: &str) -> DriverError {
    let detail = body["error"]
        .as_str()
        .or_else(|| body["message"].as_str())
        .unwrap_or("");
    let msg = if detail.is_empty() {
        format!("OpenCode {op} HTTP {status}")
    } else {
        format!("OpenCode {op} HTTP {status}: {detail}")
    };
    if status.is_client_error() {
        DriverError::bad_request(msg)
    } else {
        DriverError::internal(msg)
    }
}

#[cfg(test)]
#[path = "opencode_tests.rs"]
mod tests;
