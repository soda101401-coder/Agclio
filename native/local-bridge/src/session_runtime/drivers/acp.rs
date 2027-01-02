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
            ApprovalItem, ProviderId, RunPhase, RunState, SessionAttachment,
            SessionDelta, SessionKey, SessionMessage, SessionSnapshot, SessionSummary, now_ms,
        },
    },
};
use base64::{Engine as _, engine::general_purpose::STANDARD as BASE64};
use serde_json::{Value, json};
use std::{collections::BTreeMap, path::PathBuf, time::Duration};

const DEFAULT_RPC_TIMEOUT: Duration = Duration::from_secs(30);
#[path = "acp_prompt.rs"]
mod prompt;
#[path = "acp_native_draft.rs"]
mod native_draft;
#[path = "acp_phone_setup.rs"]
mod phone_setup;
#[path = "acp_events.rs"]
mod events;
#[path = "acp_mcp_setup.rs"]
mod mcp_setup;

#[derive(Clone)]
pub struct AcpDriver {
    host: Option<acp_host::Host>,
    store: SessionStore,
    draft_gate: std::sync::Arc<tokio::sync::Mutex<()>>,
    home_dir: Option<PathBuf>,
    native_team:Option<crate::services::mcp_team::TeamMcpState>,
}

impl AcpDriver {
    pub fn new(store: SessionStore) -> Self {
        let home_dir = store.sync().map(|s| s.home_dir().clone());
        Self { host: None, store, draft_gate: Default::default(), home_dir, native_team:None }
    }

    pub(crate) fn with_host(host: acp_host::Host, store: SessionStore) -> Self {
        let home_dir = store.sync().map(|s| s.home_dir().clone());
        Self { host: Some(host), store, draft_gate: Default::default(), home_dir, native_team:None }
    }

    pub(crate) fn with_native_team(mut self,team:Option<crate::services::mcp_team::TeamMcpState>)->Self{self.native_team=team;self}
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

    async fn prepare_native_execution(&self,ctx:&DriverContext,runtime:&str,provider:&str,cwd:&str,key:Option<&SessionKey>)->Result<(String,String),DriverError>{
        let host=self.require_host()?;
        match host.native_ready_execution(&ctx.profile,runtime,provider,cwd){
            Ok(execution)=>Ok((execution,cwd.to_owned())),
            Err(err) if err.kind()==std::io::ErrorKind::NotConnected&&ctx.has_host_requests()=>{
                let receipt=ctx.request_host(crate::session_runtime::host_requests::HostRequest{provider:ProviderId::Acp,profile:ctx.profile.clone(),runtime_id:Some(runtime.to_owned()),conversation_id:key.map(|k|k.conversation_id.clone()),kind:"prepare".into(),intent:json!({"providerId":provider,"cwd":cwd,"existing":key.is_some()})}).await?;
                let execution=receipt["executionId"].as_str().filter(|id|!id.is_empty()).ok_or_else(||DriverError::unavailable("ACP host did not publish an execution"))?;
                if receipt["runtimeId"].as_str()!=Some(runtime){return Err(DriverError::conflict("ACP host runtime changed"));}
                let mapped=receipt["cwd"].as_str().filter(|s|s.starts_with('/')).ok_or_else(||DriverError::conflict("ACP host did not confirm the canonical workspace"))?;
                if key.is_some() && mapped!=cwd{return Err(DriverError::conflict("ACP session workspace changed"));}
                host.verify_native_owner(&ctx.profile,runtime,provider,mapped,execution).map_err(Self::map_io_err)?;
                Ok((execution.to_owned(),mapped.to_owned()))
            }
            Err(err)=>Err(Self::map_io_err(err))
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
                        updated_at_ms: crate::session_runtime::native_history::millis(&record["updatedAtMs"])
                            .or_else(||crate::session_runtime::native_history::iso8601(&record["timestamp"])).unwrap_or(0),
                        meta: record,
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
            loaded = true;
        }
        loaded
    }

    fn stage_offline_config(
        &self,
        key: &SessionKey,
        mode_id: Option<&str>,
        model_id: Option<&str>,
        config_entries: &[(String, Value)],
    ) -> Value {
        let mut pending=self.store.snapshot_or_empty(key).native_ext.get("pendingConfig").and_then(Value::as_object).cloned().unwrap_or_default();
        if let Some(mode)=mode_id{pending.insert("modeId".into(),json!(mode));}
        if let Some(model)=model_id{pending.insert("modelId".into(),json!(model));}
        if !config_entries.is_empty(){let mut staged=pending.get("configOptions").and_then(Value::as_object).cloned().unwrap_or_default();for (id,value) in config_entries{staged.insert(id.clone(),value.clone());}pending.insert("configOptions".into(),Value::Object(staged));}
        let pending_val=Value::Object(pending);
        self.store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"pendingConfig":pending_val})});
        pending_val
    }

    pub(super) async fn flush_pending_config(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        exec_hint: Option<&str>,
    ) {
        let Some(host) = self.host.as_ref().filter(|h| h.has_live_channel(&ctx.profile)) else {
            return;
        };
        let Some(pending) = self
            .store
            .inspect_snapshot(key, |snap| snap.native_ext.get("pendingConfig").and_then(Value::as_object).cloned())
            .flatten()
            .filter(|m| !m.is_empty())
        else {
            return;
        };
        let confirmed=|id:&str,value:&Value| self.store.inspect_snapshot(key,|snapshot|
            acp_catalog(snapshot).config_options.iter().any(|o|o.id==id&&o.value==*value)).unwrap_or(false);
        let mut all_ok = true;
        if let Some(mode_id) = pending.get("modeId").and_then(Value::as_str).filter(|s| !s.is_empty() && !confirmed("session/set_mode",&json!(s))) {
            match host
                .rpc_request(
                    &ctx.profile,
                    Some(&key.conversation_id),
                    exec_hint,
                    "session/set_mode",
                    json!({ "sessionId": key.conversation_id, "modeId": mode_id }),
                    DEFAULT_RPC_TIMEOUT,
                )
                .await
            {
                Ok(_) => {
                    self.store.apply_delta(
                        key,
                        SessionDelta::NativeExtPatched { patch: json!({ "currentMode": mode_id }) },
                    );
                }
                Err(_) => all_ok = false,
            }
        }
        if let Some(model_id) = pending.get("modelId").and_then(Value::as_str).filter(|s| !s.is_empty() && !self.store.inspect_snapshot(key,|snapshot|acp_catalog(snapshot).config_options.iter().any(|option|option.category=="model"&&option.value==json!(s))).unwrap_or(false)) {
            let model_config_id = self.store.inspect_snapshot(key, |snap| {
                snap.config_options
                    .iter()
                    .find(|opt| opt.category == "model" || opt.id == "model")
                    .map(|opt| opt.id.clone())
            }).flatten();
            let resp = if let Some(config_id) = model_config_id {
                let val = AcpConfigValue::String(model_id.to_owned());
                let frame = encode_set_config_option(1, &key.conversation_id, &config_id, &val);
                host.rpc_request(
                    &ctx.profile,
                    Some(&key.conversation_id),
                    exec_hint,
                    "session/set_config_option",
                    frame["params"].clone(),
                    DEFAULT_RPC_TIMEOUT,
                )
                .await
            } else {
                host.rpc_request(
                    &ctx.profile,
                    Some(&key.conversation_id),
                    exec_hint,
                    "session/set_model",
                    json!({ "sessionId": key.conversation_id, "modelId": model_id }),
                    DEFAULT_RPC_TIMEOUT,
                )
                .await
            };
            match resp {
                Ok((_, res)) => {
                    self.apply_session_setup_response(key, &res);
                    if !self.store.inspect_snapshot(key,|snapshot|snapshot.config_options.iter().any(|option|option.category=="model")).unwrap_or(false){
                        let native_model=res["models"]["currentModelId"].as_str().unwrap_or(model_id);
                        self.store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"models":{"currentModelId":native_model}})});
                    }
                    if !self.store.inspect_snapshot(key,|snapshot|acp_catalog(snapshot).config_options.iter().any(|option|option.category=="model"&&option.value==json!(model_id))).unwrap_or(false) {all_ok=false;}
                }
                Err(_) => all_ok = false,
            }
        }
        if let Some(opts_map) = pending.get("configOptions").and_then(Value::as_object) {
            for (cid, v) in opts_map {
                if confirmed(cid,v){continue;}
                let val = if let Some(b) = v.as_bool() {
                    AcpConfigValue::Boolean(b)
                } else if let Some(s) = v.as_str() {
                    AcpConfigValue::String(s.to_owned())
                } else {
                    continue;
                };
                let frame = encode_set_config_option(1, &key.conversation_id, cid, &val);
                match host
                    .rpc_request(
                        &ctx.profile,
                        Some(&key.conversation_id),
                        exec_hint,
                        "session/set_config_option",
                        frame["params"].clone(),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                {
                    Ok((_, res)) => { self.apply_session_setup_response(key,&res); if !confirmed(cid,v){all_ok=false;} },
                    Err(_) => all_ok = false,
                }
            }
        }
        if all_ok {
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched { patch: json!({ "pendingConfig": Value::Null }) },
            );
        }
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
        let unspecified = mime == "application/octet-stream";
        let is_img = mime.starts_with("image/") || (unspecified && att.is_image);
        let is_audio = mime.starts_with("audio/") || (unspecified && att.is_audio);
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
        } else if let Some(uri) = att.url.as_deref().filter(|uri| !uri.is_empty()) {
            blocks.push(json!({"type":"resource_link","uri":uri,
                "name":if att.name.is_empty() { uri } else { &att.name },"mimeType":mime}));
        }
    }
    if blocks.is_empty() {
        return Err(DriverError::bad_request("ACP prompt requires non-empty text or attachments"));
    }
    Ok(blocks)
}

impl AcpDriver {
    async fn create_session_inner(&self, ctx: &DriverContext, params: Value) -> Result<SessionSnapshot, DriverError> {
            let host = self.require_host()?;
            let cwd = params["cwd"].as_str().filter(|s| !s.is_empty()).unwrap_or("/");
            let requested_cwd = cwd;
            let draft = native_draft::AcpDraftRequest::parse(ctx, &params, requested_cwd)?;
            let _draft_guard = if draft.is_some() { Some(self.draft_gate.lock().await) } else { None };
            if let Some(draft) = draft.as_ref() {
                if let Some(mut existing) = self.reuse_native_draft(ctx, draft, &params).await? {
                    if draft.preview { existing.config_options=acp_catalog(&existing).config_options; }
                    return Ok(existing);
                }
            }
            let metadata = params.get("_meta").or_else(|| params.get("metadata")).cloned();
            let mut initial_config = Self::parse_initial_config(&params)?;
            let explicit = params["executionId"].as_str().or(ctx.instance_id.as_deref());
            let provider_id = params["providerId"].as_str().filter(|id| !id.is_empty());
            let param_runtime = params["runtimeId"].as_str().filter(|id| !id.is_empty());
            if param_runtime.zip(ctx.runtime_id.as_deref()).is_some_and(|(a,b)| a != b) {
                return Err(DriverError::conflict("ACP runtime changed"));
            }
            let runtime_id = param_runtime.or(ctx.runtime_id.as_deref());
            let resolved = match (provider_id, runtime_id, explicit) {
                (Some(provider), Some(runtime), None) => Some(self.prepare_native_execution(ctx,runtime,provider,cwd,None).await?),
                _ => None,
            };
            let cwd=resolved.as_ref().map(|(_,mapped)|mapped.as_str()).unwrap_or(cwd);
            let process = explicit.or(resolved.as_ref().map(|(execution,_)|execution.as_str()));
            if let Some(provider_id) = provider_id {
                let runtime_id = runtime_id.ok_or_else(|| DriverError::bad_request("ACP create requires its runtimeId"))?;
                let process = process.ok_or_else(|| DriverError::unavailable("ACP provider has not been initialized"))?;
                host.verify_native_owner(&ctx.profile, runtime_id, provider_id, cwd, process)
                    .map_err(Self::map_io_err)?;
            } else if process.is_none() {
                return Err(DriverError::bad_request("ACP create requires providerId or an explicit execution"));
            }
            let options_supported=host.channel_capabilities(&ctx.profile,None,process)
                .is_some_and(|caps|caps.native_actions.iter().any(|action|action=="session_options"));
            if let Some(draft)=draft.as_ref() {
                if draft.preview && options_supported {
                    let process=process.ok_or_else(||DriverError::unavailable("ACP provider has not been initialized"))?;
                    return self.preview_native_options(ctx,draft,cwd,process).await;
                }
                if options_supported && !draft.preview {
                    if let Some(preview)=self.store.snapshot(&draft.alias).filter(|s|s.native_ext["acpOptionsPreview"].is_object()) {
                        let ordered=acp_catalog(&preview).config_options;
                        initial_config.sort_by_key(|v|ordered.iter().position(|o|o.id==v.config_id).unwrap_or(usize::MAX));
                    }
                }
            }
            if !options_supported && params.get("agclioAcpInitialControls").is_some() { initial_config.clear(); }
            let (mut mcp_servers, host_mcp) = self.shared_mcp_servers(ctx,&params,provider_id,runtime_id,None,process).await?;
            let phone = self.prepare_phone_setup(ctx, runtime_id, None, process, &mut mcp_servers);
            let frame = encode_session_setup(1, "session/new", cwd, mcp_servers, None, metadata, &initial_config)
                .map_err(|e| DriverError::bad_request(e.to_string()))?;
            let (exec_id, result) = host
                .rpc_request(
                    &ctx.profile,
                    None,
                    process,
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
            if !host.register_session_route(&ctx.profile, session_id, &exec_id) {
                return Err(DriverError::conflict("ACP session id belongs to another execution"));
            }
            let key = SessionKey::validated(&ctx.profile, ProviderId::Acp, session_id)
                .map_err(DriverError::bad_request)?;
            if let Some(draft) = draft.as_ref() {
                if key == draft.alias || self.store.snapshot(&key).is_some_and(|s|
                    s.native_ext["acpDraftLifecycle"].is_object() || s.native_ext["acpNativeDraftAlias"].is_object()
                        || !s.messages.is_empty() || s.native_ext["acpProvider"].is_string()
                ) {
                    return Err(DriverError::conflict("ACP native ID is already owned"));
                }
            }
            let mut snapshot = SessionSnapshot::empty(key.clone());
            snapshot.native_ext = json!({ "cwd": cwd, "executionId": exec_id, "acpProvider": provider_id,
                "runtimeId": runtime_id, "supportsSteeringExtension": host.native_steering(&ctx.profile, &exec_id) });
            if let Some(draft) = draft.as_ref() {
                snapshot.native_ext["acpDraftLifecycle"] = json!({
                    "draftId":draft.alias.conversation_id, "state":"prepared", "updatedAtMs":now_ms()
                });
            }
            self.store.replace_snapshot(snapshot);
            host.finish_phone_setup(&key, &exec_id, phone);
            self.apply_session_setup_response(&key, &result);
            host.confirm_session_setup(&ctx.profile, &key.conversation_id, &exec_id);
            host.finish_host_mcp_setup(&key, &exec_id, host_mcp);
            if let Some(draft) = draft.as_ref() {
                self.record_native_draft(draft, &key, &exec_id);
                if draft.preview { let mut snapshot=self.store.snapshot_or_empty(&key); snapshot.config_options=acp_catalog(&snapshot).config_options; return Ok(snapshot); }
            }
            self.apply_initial_draft_options(ctx, &key, &exec_id, &params).await?;
            if draft.is_some() { self.set_draft_state(&key, "adopted"); }
            Ok(self.store.snapshot_or_empty(&key))
    }
}

const ACP_AUTH_IDENTITY_KEYS: &[&str] = &[
    "userNickname",
    "nickname",
    "userName",
    "username",
    "displayName",
    "email",
    "account",
    "login",
    "uid",
    "userId",
];

fn extract_acp_auth_identity(value: &Value, depth: usize) -> Option<String> {
    if depth > 4 {
        return None;
    }
    let obj = value.as_object()?;
    for key in ACP_AUTH_IDENTITY_KEYS {
        if let Some(s) = obj.get(*key).and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) {
            return Some(s.to_owned());
        }
    }
    for nested_key in ["user", "userInfo", "account", "data", "profile"] {
        if let Some(nested) = obj.get(nested_key) {
            if let Some(found) = extract_acp_auth_identity(nested, depth + 1) {
                return Some(found);
            }
        }
    }
    None
}

fn parse_codebuddy_user_info_auth(value: &Value) -> Option<(&'static str, Option<String>)> {
    let obj = value.as_object()?;
    let logged_in_flag = obj
        .get("isLoggedIn")
        .or_else(|| obj.get("loggedIn"))
        .or_else(|| obj.get("authenticated"))
        .and_then(Value::as_bool);
    let has_token = ["token", "accessToken", "access_token"].iter().any(|key| {
        let top = obj.get(*key).and_then(Value::as_str).is_some_and(|s| !s.trim().is_empty());
        let nested = obj
            .get("data")
            .and_then(Value::as_object)
            .and_then(|d| d.get(*key))
            .and_then(Value::as_str)
            .is_some_and(|s| !s.trim().is_empty());
        top || nested
    });
    let identity = extract_acp_auth_identity(value, 0);
    let authenticated = match logged_in_flag {
        Some(false) => false,
        Some(true) => true,
        None => has_token || identity.is_some(),
    };
    if authenticated {
        Some(("authenticated", identity))
    } else {
        Some(("unauthenticated", None))
    }
}

fn cli_probe_input_from_params(params: &Value, default_host_only: bool) -> crate::acp_cli_auth_probe::CliAuthProbeInput {
    let command = params["command"]
        .as_array()
        .map(|arr| arr.iter().filter_map(|v| v.as_str().map(str::to_owned)).collect())
        .unwrap_or_default();
    let env = params["env"]
        .as_object()
        .map(|obj| {
            obj.iter()
                .filter_map(|(k, v)| v.as_str().map(|s| (k.clone(), s.to_owned())))
                .collect()
        })
        .unwrap_or_default();
    let extra_dirs = params["extraDirs"]
        .as_array()
        .map(|arr| arr.iter().filter_map(|v| v.as_str().filter(|s| !s.is_empty()).map(std::path::PathBuf::from)).collect())
        .unwrap_or_default();
    let home_dir = params["homePath"]
        .as_str()
        .filter(|s| !s.trim().is_empty())
        .map(std::path::PathBuf::from);
    crate::acp_cli_auth_probe::CliAuthProbeInput {
        registry_id: params["registryId"].as_str().map(str::to_owned),
        name: params["name"].as_str().map(str::to_owned),
        command,
        env,
        home_dir,
        extra_dirs,
        host_only: params["hostOnly"].as_bool().unwrap_or(default_host_only),
    }
}

impl ProviderDriver for AcpDriver {
    fn pin_voice_owner<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey,params:&'a Value)->BoxFuture<'a,Result<DriverContext,DriverError>>{Box::pin(async move{
        let mut pinned=ctx.clone();let execution=self.store.inspect_snapshot(key,|s|s.native_ext["executionId"].as_str().map(str::to_owned)).flatten().ok_or_else(||DriverError::conflict("ACP voice execution unavailable"))?;
        if pinned.instance_id.as_deref().is_some_and(|id|id!=execution)||params["executionId"].as_str().is_some_and(|id|id!=execution){return Err(DriverError::conflict("ACP voice execution changed"));}
        let runtime=self.store.inspect_snapshot(key,|s|s.native_ext["runtimeId"].as_str().map(str::to_owned)).flatten();if pinned.runtime_id.as_ref().zip(runtime.as_ref()).is_some_and(|(a,b)|a!=b){return Err(DriverError::conflict("ACP voice runtime changed"));}pinned.instance_id=Some(execution);pinned.runtime_id=runtime.or(pinned.runtime_id);self.verify_dispatch_owner(&pinned,key)?;pinned.host_requests=None;pinned.team_dispatch=false;pinned.voice_pinned=true;Ok(pinned)
    })}

    fn id(&self) -> ProviderId {
        ProviderId::Acp
    }

    fn verify_dispatch_owner(&self, ctx: &DriverContext, key: &SessionKey) -> Result<(), DriverError> {
        let execution_id = ctx.instance_id.as_deref().filter(|id| !id.is_empty())
            .ok_or_else(|| DriverError::bad_request("Team ACP dispatch requires a native execution ID"))?;
        if ctx.profile != key.profile || key.provider != ProviderId::Acp
            || !self.require_host()?.owns_live_session(&key.profile, &key.conversation_id, execution_id)
        {
            return Err(DriverError::conflict("Team ACP session owner changed; open the current session"));
        }
        Ok(())
    }

    fn capabilities(&self) -> crate::session_runtime::types::ProviderCapabilities { crate::session_runtime::provider_capabilities::acp() }
    fn session_capabilities(&self, key: &SessionKey) -> Option<crate::session_runtime::types::ProviderCapabilities> {
        self.host.as_ref()?.session_capabilities(&key.profile, &key.conversation_id)
    }

    fn auth_action<'a>(&'a self, ctx: &'a DriverContext, action: &'a str, params: Value) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let host = self.require_host()?;
            let runtime = ctx.runtime_id.as_deref().or_else(|| params["runtimeId"].as_str()).filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::bad_request("ACP authentication requires runtimeId"))?;
            if params["runtimeId"].as_str().is_some_and(|r| r != runtime) {
                return Err(DriverError::conflict("ACP authentication runtime changed"));
            }
            let provider = params["providerId"].as_str().filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::bad_request("ACP authentication requires providerId"))?;
            if action == "recycle" {
                let recycled = host.release_provider_executions(&ctx.profile, runtime, provider);
                host.clear_acp_provider_auth_error(&ctx.profile, provider);
                return Ok(json!({
                    "profile": ctx.profile,
                    "runtimeId": runtime,
                    "providerId": provider,
                    "recycled": recycled,
                }));
            }
            if action == "probe_cli_auth" {
                let probe_input = cli_probe_input_from_params(&params, true);
                let probed = crate::acp_cli_auth_probe::probe_cli_auth(&probe_input).await;
                if let Some(ref res) = probed {
                    host.record_acp_cli_probe_status(
                        &ctx.profile,
                        Some(runtime),
                        provider,
                        res.state,
                        res.account_label.clone(),
                    );
                }
                return Ok(json!({
                    "profile": ctx.profile,
                    "runtimeId": runtime,
                    "providerId": provider,
                    "state": probed.as_ref().map(|r| r.state),
                    "accountLabel": probed.as_ref().and_then(|r| r.account_label.as_deref()),
                }));
            }
            let cwd = params["cwd"].as_str().filter(|s| s.starts_with('/') && !s.chars().any(char::is_control))
                .ok_or_else(|| DriverError::bad_request("ACP authentication requires cwd"))?;
            let explicit = params["executionId"].as_str().or(ctx.instance_id.as_deref());
            if params["executionId"].as_str().zip(ctx.instance_id.as_deref()).is_some_and(|(a, b)| a != b) {
                return Err(DriverError::conflict("ACP authentication execution changed"));
            }
            if !matches!(action, "methods" | "authenticate" | "logout") {
                return Err(DriverError::not_implemented("Unsupported ACP authentication operation"));
            }
            if action == "authenticate" && explicit.is_none() {
                return Err(DriverError::conflict("ACP sign-in requires its original advertised method receipt"));
            }
            let (execution, cwd) = if let Some(id) = explicit { (id.to_owned(), cwd.to_owned()) }
                else { self.prepare_native_execution(ctx, runtime, provider, cwd, None).await? };
            let verify = || host.verify_native_owner(&ctx.profile, runtime, provider, &cwd, &execution).map_err(Self::map_io_err);
            verify()?;
            let negotiated = host.native_auth_negotiation(&ctx.profile, &execution).map_err(Self::map_io_err)?;
            let mut accepted = false;
            let mut auth_rpc_result: Option<Value> = None;
            if action != "methods" {
                let (method, body, timeout) = match action {
                    "authenticate" => {
                        let method_id = params["methodId"].as_str().filter(|id| negotiated.methods.iter().any(|m| m["id"].as_str() == Some(*id)))
                            .ok_or_else(|| DriverError::bad_request("ACP agent did not advertise this protocol sign-in method"))?;
                        ("authenticate", json!({"methodId":method_id}), Duration::from_secs(120))
                    }
                    "logout" if negotiated.supports_logout => ("logout", json!({}), DEFAULT_RPC_TIMEOUT),
                    _ => return Err(DriverError::not_implemented("ACP agent did not advertise logout")),
                };
                let (actual, rpc_payload) = host.rpc_request(&ctx.profile, None, Some(&execution), method, body, timeout)
                    .await.map_err(Self::map_io_err)?;
                if actual != execution { return Err(DriverError::conflict("ACP authentication owner changed")); }
                if action == "authenticate" && rpc_payload.get("success").and_then(Value::as_bool) == Some(false) {
                    let detail = rpc_payload["message"]
                        .as_str()
                        .or_else(|| rpc_payload["error"].as_str())
                        .or_else(|| rpc_payload["reason"].as_str())
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .unwrap_or("Authentication did not complete");
                    return Err(DriverError::bad_request(detail));
                }
                accepted = true;
                if action == "authenticate" {
                    host.clear_acp_provider_auth_error(&ctx.profile, provider);
                    auth_rpc_result = Some(rpc_payload);
                }
            }
            let auth_gen = host.acp_auth_generation(&ctx.profile, &execution);
            let status = if negotiated.supports_status {
                host.rpc_request(&ctx.profile, None, Some(&execution), "auth/status", json!({}), Duration::from_secs(5)).await
                    .ok().filter(|(actual, _)| actual == &execution).map(|(_, payload)| payload)
            } else { None };
            verify()?;
            if let Some(status) = status.as_ref() {
                host.record_acp_auth_status_if_generation(&ctx.profile, &execution, auth_gen, status, None);
            }
            let mut state = status.as_ref().and_then(|p| p["state"].as_str()).filter(|state|
                matches!(*state, "authenticated" | "unauthenticated" | "not_required" | "unknown")).map(str::to_owned);
            let mut account_label = status.as_ref().and_then(|p| p["accounts"].as_array())
                .and_then(|rows| rows.iter().find(|row| row["active"] == true).or_else(|| rows.first()))
                .and_then(|row| row["label"].as_str().or_else(|| row["name"].as_str())).map(str::to_owned);
            let has_probe_hints = params["registryId"].as_str().is_some()
                || params["command"].as_array().is_some_and(|a| !a.is_empty())
                || params["env"].as_object().is_some_and(|o| !o.is_empty())
                || params["extraDirs"].as_array().is_some_and(|a| !a.is_empty());
            if state.is_none() || state.as_deref() == Some("unknown") {
                let probe_input = cli_probe_input_from_params(&params, false);
                if crate::acp_cli_auth_probe::identify_cli(
                    probe_input.registry_id.as_deref(),
                    &probe_input.command,
                    probe_input.name.as_deref(),
                ) == Some(crate::acp_cli_auth_probe::CliFamily::CodeBuddy)
                {
                    if let Ok((actual, user_info)) = host
                        .rpc_request(&ctx.profile, None, Some(&execution), "_codebuddy.ai/getUserInfo", json!({}), Duration::from_secs(5))
                        .await
                    {
                        if actual == execution {
                            if let Some((cb_state, cb_label)) = parse_codebuddy_user_info_auth(&user_info) {
                                host.record_acp_cli_probe_status(
                                    &ctx.profile,
                                    Some(runtime),
                                    provider,
                                    cb_state,
                                    cb_label.clone(),
                                );
                                state = Some(cb_state.to_owned());
                                if account_label.is_none() {
                                    account_label = cb_label;
                                }
                            }
                        }
                    }
                }
                if has_probe_hints && (state.is_none() || state.as_deref() == Some("unknown")) {
                    if let Some(probed) = crate::acp_cli_auth_probe::probe_cli_auth(&probe_input).await {
                        host.record_acp_cli_probe_status(
                            &ctx.profile,
                            Some(runtime),
                            provider,
                            probed.state,
                            probed.account_label.clone(),
                        );
                        state = Some(probed.state.to_owned());
                        if account_label.is_none() {
                            account_label = probed.account_label;
                        }
                    }
                }
            }
            if action == "authenticate" && (state.is_none() || state.as_deref() == Some("unknown")) {
                if let Some(rpc_payload) = auth_rpc_result.as_ref() {
                    let identity = extract_acp_auth_identity(rpc_payload, 0);
                    let explicit_success = rpc_payload.get("success").and_then(Value::as_bool) == Some(true)
                        || rpc_payload.get("authenticated").and_then(Value::as_bool) == Some(true);
                    if identity.is_some() || explicit_success || rpc_payload.is_object() {
                        state = Some("authenticated".to_owned());
                        if account_label.is_none() {
                            account_label = identity;
                        }
                        host.record_acp_cli_probe_status(
                            &ctx.profile,
                            Some(runtime),
                            provider,
                            "authenticated",
                            account_label.clone(),
                        );
                    }
                }
            } else if action == "logout" && accepted && state.is_none() {
                state = Some("unauthenticated".to_owned());
                host.record_acp_cli_probe_status(
                    &ctx.profile,
                    Some(runtime),
                    provider,
                    "unauthenticated",
                    None,
                );
            }
            Ok(json!({"profile":ctx.profile,"runtimeId":runtime,"providerId":provider,"executionId":execution,
                "cwd":cwd,"methods":negotiated.methods,"terminalMethods":negotiated.terminal_methods,
                "state":state,"accountLabel":account_label,"accepted":accepted}))
        })
    }
    fn probe_auth<'a>(&'a self,ctx:&'a DriverContext)->BoxFuture<'a,Result<crate::session_runtime::auth_catalog::ProviderAuthStatus,DriverError>>{Box::pin(async move{self.require_host()?.probe_provider_auth(&ctx.profile,ctx.runtime_id.as_deref(),ctx.instance_id.as_deref()).await.map_err(Self::map_io_err)})}
    fn control_catalog<'a>(&'a self,ctx:&'a DriverContext,key:Option<&'a SessionKey>, cwd: Option<&'a str>)->BoxFuture<'a,Result<crate::session_runtime::types::ProviderControlCatalog,DriverError>> {
        Box::pin(async move {
            let key=key.ok_or_else(||DriverError::bad_request("ACP controls require a negotiated session"))?;
            if key.profile!=ctx.profile || key.provider!=ProviderId::Acp {return Err(DriverError::conflict("ACP session owner changed"));}
            let snapshot=session_setup_projection::acp_catalog_snapshot(&self.store,key,ctx.runtime_id.as_deref(),None,cwd)
                .ok_or_else(||DriverError::unavailable("ACP session controls are not available for this owner"))?;
            Ok(session_setup_projection::acp_catalog(&snapshot))
        })
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let mut by_id: BTreeMap<String, SessionSummary> = BTreeMap::new();
            if let Some(host) = self.host.as_ref().filter(|h| h.has_live_channel(&ctx.profile)) {
                if let Ok((execution, mut res)) = host
                    .rpc_request(&ctx.profile, None, ctx.instance_id.as_deref(), "session/list", json!({}), DEFAULT_RPC_TIMEOUT)
                    .await
                {
                    let mut pages=crate::session_runtime::native_history::NativeCursor::default();
                    loop {
                        let rows=res["sessions"].as_array().ok_or_else(||DriverError::internal("ACP returned an invalid session list page"))?;
                        for row in rows {
                            let Some(sid) = row["sessionId"].as_str().filter(|s| !s.is_empty()) else { continue };
                            let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Acp, sid) else { continue };
                            let phase = self.store.history_phase(&key).unwrap_or(RunPhase::Idle);
                            let updated=crate::session_runtime::native_history::iso8601(&row["updatedAt"])
                                .or_else(||crate::session_runtime::native_history::millis(&row["updatedAt"]));
                            let mut native_ext=row.clone();
                            native_ext["updatedAtMs"]=json!(updated);
                            by_id.insert(sid.to_owned(), SessionSummary {
                                title: row["title"].as_str().filter(|s| !s.is_empty()).unwrap_or(sid).to_owned(),
                                key,
                                cwd: row["cwd"].as_str().map(str::to_owned),
                                // ACP v1 uses ISO 8601; keep the existing numeric-ms extension compatible.
                                updated_at_ms: updated.unwrap_or(0),
                                phase,
                                native_ext,
                                pending_approval_count: 0,
                                canonical_meta: Default::default(),
                            });
                        }
                        let Some(cursor)=pages.next(&res["nextCursor"])? else {break};
                        let (actual,next)=host.rpc_request(&ctx.profile,None,Some(&execution),"session/list",json!({"cursor":cursor}),DEFAULT_RPC_TIMEOUT)
                            .await.map_err(Self::map_io_err)?;
                        if actual!=execution {return Err(DriverError::conflict("ACP session list owner changed"));}
                        res=next;
                    }
                }
            }
            if let Some(home) = self.home_dir.as_deref() {
                for local in acp_history::list_local_sessions(home, &ctx.profile) {
                    let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Acp, &local.session_id) else { continue };
                    let phase = self.store.history_phase(&key).unwrap_or(RunPhase::Idle);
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
                            pending_approval_count: 0,
                            canonical_meta: Default::default(),
                        });
                }
            }
            for key in self.store.list_keys_for(&ctx.profile, Some(ProviderId::Acp)) {
                let _ = self.store.inspect_snapshot(&key, |snapshot| {
                    let Some(provider_id) = snapshot.native_ext["acpProvider"].as_str() else { return };
                    by_id.entry(key.conversation_id.clone())
                        .and_modify(|row| {
                            if let Some(ext) = snapshot.native_ext.as_object() {
                                if let Some(row_ext) = row.native_ext.as_object_mut() {
                                    row_ext.extend(ext.clone());
                                }
                            }
                        })
                        .or_insert_with(|| {
                            let cwd = snapshot.native_ext["cwd"].as_str().map(str::to_owned);
                            let title = snapshot.native_ext["title"].as_str().filter(|title| !title.is_empty())
                                .or_else(|| snapshot.messages.iter().find(|msg| msg.role == "user" && !msg.text.is_empty()).map(|msg| msg.text.as_str()))
                                .unwrap_or(provider_id).chars().take(80).collect::<String>();
                            SessionSummary {
                                key: key.clone(), title, cwd, updated_at_ms: snapshot.updated_at_ms,
                                phase: snapshot.run_state.phase, native_ext: snapshot.native_ext.clone(),
                                pending_approval_count: 0,
                                canonical_meta: Default::default(),
                            }
                        });
                });
            }
            // Filter after merging native inventory, transcript metadata and
            // canonical snapshots: empty native drafts must not escape by a secondary list path.
            let _draft_guard = self.draft_gate.lock().await;
            let mut list: Vec<_> = by_id.into_values().filter(|row| !self.hide_acp_draft(&row.key)).collect();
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
            if params.get("agclioAcpDraft").is_none() {
                return self.create_session_inner(ctx, params).await;
            }
            let driver = self.clone();
            let ctx = ctx.clone();
            // UI dismissal or HTTP timeout must not interrupt an already-issued
            // native session/new before its owner receipt is recorded.
            tokio::spawn(async move { driver.create_session_inner(&ctx, params).await })
                .await.map_err(|err| DriverError::internal(err.to_string()))?
        })
    }

    fn resume_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let ensure = params["ensureConnected"] == true;
            let (runtime,provider,workspace,saved_execution) = self.store.inspect_snapshot(key, |snap| {
                let read = |field: &str| snap.native_ext[field].as_str().map(str::to_owned);
                (read("runtimeId"), read("acpProvider"), read("cwd"), read("executionId"))
            }).unwrap_or_default();
            let expected_exec = params["executionId"].as_str().or(ctx.instance_id.as_deref());
            let saved_runtime = runtime.as_deref();
            let saved_provider = provider.as_deref();
            let saved_cwd = workspace.as_deref();
            if saved_runtime.zip(params["runtimeId"].as_str().or(ctx.runtime_id.as_deref())).is_some_and(|(owner, requested)| owner != requested)
                || saved_cwd.zip(params["cwd"].as_str()).is_some_and(|(owner, requested)| owner != requested) {
                return Err(DriverError::conflict("ACP session owner changed"));
            }
            let routed_execution = self.host.as_ref().and_then(|host| host.session_execution(&ctx.profile, &key.conversation_id));
            let live = routed_execution.is_some();
            let resolved_exec=if !live && expected_exec.is_none(){
                if let (Some(runtime),Some(provider),Some(cwd))=(saved_runtime,saved_provider,saved_cwd){
                    if ensure && ctx.has_host_requests(){Some(self.prepare_native_execution(ctx,runtime,provider,cwd,Some(key)).await?.0)}
                    else { self.host.as_ref().and_then(|host|host.native_ready_execution(&ctx.profile,runtime,provider,cwd).ok()) }
                }else{None}
            }else{None};
            let requested_exec = expected_exec.or(resolved_exec.as_deref())
                .or_else(|| saved_runtime.and(routed_execution.as_deref()));
            // A session/update can establish a route while session/load is still
            // pending or has failed. Reuse only acknowledged setup on this exact owner.
            let confirmed_exec = self.host.as_ref().and_then(|host| host.confirmed_session_execution(&ctx.profile, &key.conversation_id))
                .filter(|execution| saved_execution.as_deref() == Some(execution.as_str()))
                .filter(|execution| requested_exec.is_none_or(|requested| requested == execution));
            let setup_mutation = ["mcpServers", "scopedTeamMcpServer", "_meta", "metadata", "configOptions"]
                .iter().any(|field| params.get(*field).is_some()) || params["full"] == true;
            if let Some(execution) = confirmed_exec.as_deref() {
                if let (Some(runtime), Some(provider), Some(cwd)) = (saved_runtime, saved_provider, saved_cwd) {
                    self.require_host()?.verify_native_owner(&ctx.profile, runtime, provider, cwd, execution)
                        .map_err(Self::map_io_err)?;
                }
                if !setup_mutation {
                    self.flush_pending_config(ctx, key, Some(execution)).await;
                    return Ok(self.store.snapshot_or_empty(key));
                }
            }
            if ensure && !live && requested_exec.is_none() {
                return Err(DriverError {
                    outcome: Some("notConnected"),
                    ..DriverError::unavailable("ACP session process is not connected")
                });
            }
            let cwd = params["cwd"].as_str().filter(|s| !s.is_empty())
                .or_else(|| saved_cwd.filter(|s| !s.is_empty()))
                .unwrap_or("/");
            if ensure || saved_runtime.is_some() {
                if let Some(execution) = requested_exec {
                    let provider_id = saved_provider
                        .ok_or_else(|| DriverError::unavailable("ACP session has no saved provider"))?;
                    let runtime_id = saved_runtime
                        .ok_or_else(|| DriverError::unavailable("ACP session has no saved runtime"))?;
                    if saved_cwd != Some(cwd) {
                        return Err(DriverError::conflict("ACP session workspace changed"));
                    }
                    self.require_host()?.verify_native_owner(&ctx.profile, runtime_id, provider_id, cwd, execution)
                        .map_err(Self::map_io_err)?;
                }
            }
            let metadata = params.get("_meta").or_else(|| params.get("metadata")).cloned();
            let initial_config = Self::parse_initial_config(&params)?;
            let mut resumed_live = false;
            if let Some(host) = self.host.as_ref().filter(|h| h.has_live_channel(&ctx.profile)) {
                let exec_hint = requested_exec;
                let (mut mcp_servers, host_mcp)=self.shared_mcp_servers(ctx,&params,saved_provider,saved_runtime,Some(&key.conversation_id),exec_hint).await?;
                let phone = self.prepare_phone_setup(ctx, saved_runtime, Some(&key.conversation_id), exec_hint, &mut mcp_servers);
                let (can_load, can_resume) = host.channel_restore_modes(&ctx.profile, Some(&key.conversation_id), exec_hint);
                // ACP v1 resume is explicitly advertised and never replays history.
                // When both exist, a cold restore/full read still needs the native
                // transcript: a nonempty local cache is not a completeness receipt.
                let method = if can_resume && (!can_load || (confirmed_exec.is_some() && params["full"] != true)) {
                    "session/resume"
                } else {
                    "session/load"
                };
                let frame = encode_session_setup(
                    1, method, cwd, mcp_servers, Some(&key.conversation_id), metadata, &initial_config,
                ).map_err(|e| DriverError::bad_request(e.to_string()))?;
                let resp = host.rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, method, frame["params"].clone(), DEFAULT_RPC_TIMEOUT).await;
                match resp {
                    Ok((exec_id, result)) => {
                        if !host.register_session_route(&ctx.profile, &key.conversation_id, &exec_id) {
                            return Err(DriverError::conflict("ACP session is bound to another execution"));
                        }
                        self.store.apply_delta(key, SessionDelta::NativeExtPatched {
                            patch: json!({ "executionId": exec_id, "supportsSteeringExtension": host.native_steering(&ctx.profile, &exec_id) }),
                        });
                        host.finish_phone_setup(key, &exec_id, phone);
                        self.apply_session_setup_response(key, &result);
                        host.confirm_session_setup(&ctx.profile, &key.conversation_id, &exec_id);
                        host.finish_host_mcp_setup(key, &exec_id, host_mcp);
                        self.flush_pending_config(ctx, key, Some(&exec_id)).await;
                        resumed_live = true;
                    }
                    Err(err) if ensure || self.home_dir.is_none() => return Err(Self::map_io_err(err)),
                    Err(_) => {}
                }
            }
            if ensure && !resumed_live {
                return Err(DriverError::unavailable("ACP session was not resumed"));
            }
            let current_empty = self.store.inspect_snapshot(key, |s| s.messages.is_empty()).unwrap_or(true);
            let loaded_hist = if current_empty { self.hydrate_from_history(key) } else { false };
            if !resumed_live && !loaded_hist && self.store.inspect_snapshot(key, |_| ()).is_none() {
                return Err(DriverError::unavailable("No live ACP channel or local history for session"));
            }
            let snap = self.store.snapshot_or_empty(key);
            if !resumed_live {
                // Never fill this session from another ACP agent's panel.
            }
            Ok(snap)
        })
    }

    fn send_turn<'a>(
        &'a self, ctx: &'a DriverContext, key: &'a SessionKey, input: Value,
        attachments: Vec<SessionAttachment>, params: Value, timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(self.run_prompt(ctx, key, input, attachments, params, timeout_ms, None, None))
    }

    fn submit_turn<'a>(
        &'a self, ctx: &'a DriverContext, key: &'a SessionKey, input: Value,
        attachments: Vec<SessionAttachment>, params: Value, timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(self.submit_prompt(ctx, key, input, attachments, params, timeout_ms))
    }

    fn cancel_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let host = self.require_host()?;
            if key.profile != ctx.profile { return Err(DriverError::conflict("ACP cancellation scope changed")); }
            host.cancel_session_turn(key, ctx.instance_id.as_deref(), &self.store)
                .map_err(Self::map_io_err)?;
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
            let observed=pending.as_ref().ok_or_else(||DriverError::conflict("ACP request is no longer pending for this session"))?;
            if !matches!(observed.kind.as_str(),"acp_permission"|"acp_elicitation"){return Err(DriverError::conflict("Unknown ACP native request type"));}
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
            let is_elicitation = pending.as_ref().is_some_and(|a| a.kind == "acp_elicitation");
            let is_cancelled_err = error
                .as_ref()
                .and_then(|e| e.get("cancelled"))
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let (normalized_result, normalized_error) = if is_cancelled_err && is_elicitation {
                (Some(json!({"action":"cancel"})),None)
            } else if is_cancelled_err && !is_elicitation {
                (Some(json!({ "outcome": { "outcome": "cancelled" } })), None)
            } else if error.is_some() {
                (None, error)
            } else if is_elicitation {
                (Some(result.unwrap_or_else(|| json!({ "action": "cancel" }))), None)
            } else {
                let res = match result {
                    Some(v) if v.get("outcome").is_some() => v,
                    Some(v) => {
                        let option_id = v
                            .get("optionId")
                            .or_else(|| v.get("choiceId"))
                            .or_else(|| v.get("decision"))
                            .and_then(Value::as_str)
                            .filter(|s| !s.is_empty());
                        if let Some(opt) = option_id {
                            json!({ "outcome": { "outcome": "selected", "optionId": opt } })
                        } else {
                            v
                        }
                    }
                    None => json!({ "outcome": { "outcome": "cancelled" } }),
                };
                (Some(res), None)
            };
            if let Some(res)=normalized_result.as_ref(){
                if is_elicitation{
                    let action=res["action"].as_str().ok_or_else(||DriverError::bad_request("ACP elicitation requires a native action"))?;
                    if !matches!(action,"accept"|"decline"|"cancel"){return Err(DriverError::bad_request("Invalid ACP elicitation action"));}
                }else{
                    match res["outcome"]["outcome"].as_str(){
                        Some("cancelled")=>{},
                        Some("selected")=>{let id=res["outcome"]["optionId"].as_str().ok_or_else(||DriverError::bad_request("ACP permission requires a native option ID"))?;
                            if !observed.options.iter().any(|o|o.id==id){return Err(DriverError::bad_request("ACP option not advertised by this native request"));}
                        },
                        _=>return Err(DriverError::bad_request("ACP permission requires a native outcome")),
                    }
                }
            }
            let execution = pending.as_ref().and_then(|a| a.payload["executionId"].as_str());
            host.rpc_respond(
                &ctx.profile,
                Some(&key.conversation_id),
                execution.or(ctx.instance_id.as_deref()),
                &rpc_id,
                normalized_result,
                normalized_error,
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
            let mut config_entries: Vec<(String, Value)> = Vec::new();
            if let Some(config_id) = patch["configId"].as_str().filter(|s| !s.is_empty()) {
                let val = if let Some(b) = patch["value"].as_bool() {
                    Value::Bool(b)
                } else if let Some(s) = patch["value"].as_str() {
                    Value::String(s.to_owned())
                } else {
                    return Err(DriverError::bad_request("ACP config value must be string or boolean"));
                };
                config_entries.push((config_id.to_owned(), val));
            }
            let mut mode_id = patch["modeId"]
                .as_str()
                .or_else(|| patch["mode"].as_str())
                .filter(|s| !s.is_empty());
            let mut model_id = patch["modelId"]
                .as_str()
                .or_else(|| patch["model"].as_str())
                .filter(|s| !s.is_empty());
            if config_entries.is_empty() && mode_id.is_none() && model_id.is_none() {
                if let Some(obj) = patch.as_object() {
                    for (k, v) in obj {
                        if matches!(k.as_str(), "executionId" | "configId" | "value" | "modeId" | "mode" | "modelId" | "model") {
                            continue;
                        }
                        if v.is_boolean() || v.is_string() {
                            config_entries.push((k.clone(), v.clone()));
                        }
                    }
                }
            }
            if config_entries.is_empty() && mode_id.is_none() && model_id.is_none() {
                return Err(DriverError::bad_request("ACP set_config requires configId, modeId, modelId, or option map"));
            }

            // A legacy caller may name mode/model directly. If the native
            // session advertises a modern config option, use that same ID.
            let snapshot=self.store.snapshot(key);
            if let Some(mode)=mode_id {
                if let Some(option)=snapshot.as_ref().and_then(|s|s.config_options.iter().find(|o|o.category=="mode")) {
                    if !config_entries.iter().any(|(id,_)|id==&option.id) {config_entries.push((option.id.clone(),json!(mode)));}
                    mode_id=None;
                }
            }
            if let Some(model)=model_id {
                if let Some(option)=snapshot.as_ref().and_then(|s|s.config_options.iter().find(|o|o.category=="model"||o.id=="model")) {
                    if !config_entries.iter().any(|(id,_)|id==&option.id) {config_entries.push((option.id.clone(),json!(model)));}
                    model_id=None;
                }
            }
            let live_host = self.host.as_ref().filter(|h| h.has_live_channel(&ctx.profile));
            let Some(host) = live_host else {
                let pending = self.stage_offline_config(key, mode_id, model_id, &config_entries);
                return Ok(json!({
                    "ok": true,
                    "deferred": true,
                    "appliedWhen": "next_wake",
                    "pendingConfig": pending,
                }));
            };

            let exec_hint = patch["executionId"].as_str().or(ctx.instance_id.as_deref());
            let mut results = Vec::new();
            for (config_id, raw_val) in &config_entries {
                let val = if let Some(b) = raw_val.as_bool() {
                    AcpConfigValue::Boolean(b)
                } else {
                    AcpConfigValue::String(raw_val.as_str().unwrap_or_default().to_owned())
                };
                let frame = encode_set_config_option(1, &key.conversation_id, config_id, &val);
                let resp = host
                    .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "session/set_config_option", frame["params"].clone(), DEFAULT_RPC_TIMEOUT)
                    .await
                    .map_err(Self::map_io_err);
                match resp {
                    Ok((_, res)) => {
                        self.apply_session_setup_response(key, &res);
                        if !self.store.snapshot(key).is_some_and(|snapshot|snapshot.config_options.iter().any(|option|option.id==*config_id&&option.value==*raw_val)) {
                            return Err(DriverError::conflict(format!("ACP did not confirm {config_id}")));
                        }
                        results.push(res);
                    }
                    Err(err) if err.status == axum::http::StatusCode::SERVICE_UNAVAILABLE && results.is_empty() => {
                        let pending = self.stage_offline_config(key, mode_id, model_id, &config_entries);
                        return Ok(json!({
                            "ok": true,
                            "deferred": true,
                            "appliedWhen": "next_wake",
                            "pendingConfig": pending,
                        }));
                    }
                    Err(err) => return Err(err),
                }
            }
            if let Some(mid) = mode_id {
                let resp = host
                    .rpc_request(
                        &ctx.profile,
                        Some(&key.conversation_id),
                        exec_hint,
                        "session/set_mode",
                        json!({ "sessionId": key.conversation_id, "modeId": mid }),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                    .map_err(Self::map_io_err);
                match resp {
                    Ok((_, res)) => {
                        self.store.apply_delta(
                            key,
                            SessionDelta::NativeExtPatched { patch: json!({ "currentMode": mid }) },
                        );
                        results.push(res);
                    }
                    Err(err) if err.status == axum::http::StatusCode::SERVICE_UNAVAILABLE && results.is_empty() => {
                        let pending = self.stage_offline_config(key, mode_id, model_id, &config_entries);
                        return Ok(json!({
                            "ok": true,
                            "deferred": true,
                            "appliedWhen": "next_wake",
                            "pendingConfig": pending,
                        }));
                    }
                    Err(err) => return Err(err),
                }
            }
            if let Some(mid) = model_id {
                let model_config_id = self.store.snapshot(key).and_then(|snap| {
                    snap.config_options
                        .iter()
                        .find(|opt| opt.category == "model" || opt.id == "model")
                        .map(|opt| opt.id.clone())
                });
                let resp = if let Some(config_id) = model_config_id {
                    let val = AcpConfigValue::String(mid.to_owned());
                    let frame = encode_set_config_option(1, &key.conversation_id, &config_id, &val);
                    host.rpc_request(
                        &ctx.profile,
                        Some(&key.conversation_id),
                        exec_hint,
                        "session/set_config_option",
                        frame["params"].clone(),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                    .map_err(Self::map_io_err)
                } else {
                    host.rpc_request(
                        &ctx.profile,
                        Some(&key.conversation_id),
                        exec_hint,
                        "session/set_model",
                        json!({ "sessionId": key.conversation_id, "modelId": mid }),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                    .map_err(Self::map_io_err)
                };
                match resp {
                    Ok((_, res)) => {
                        let confirmed = res["models"]["currentModelId"].as_str().unwrap_or(mid);
                        self.apply_session_setup_response(key, &res);
                        self.store.apply_delta(key, SessionDelta::NativeExtPatched {
                            patch: json!({ "models": { "currentModelId": confirmed } }),
                        });
                        results.push(res);
                    }
                    Err(err) if err.status == axum::http::StatusCode::SERVICE_UNAVAILABLE && results.is_empty() => {
                        let pending = self.stage_offline_config(key, mode_id, model_id, &config_entries);
                        return Ok(json!({
                            "ok": true,
                            "deferred": true,
                            "appliedWhen": "next_wake",
                            "pendingConfig": pending,
                        }));
                    }
                    Err(err) => return Err(err),
                }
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
            let ext = self.store.snapshot(key).map(|s| s.native_ext);
            let cwd = params["cwd"].as_str().filter(|s| !s.is_empty()).or_else(|| ext.as_ref().and_then(|e|e["cwd"].as_str()).filter(|s| !s.is_empty())).unwrap_or("/");
            let provider_id=ext.as_ref().and_then(|e|e["acpProvider"].as_str());
            let runtime_id=ext.as_ref().and_then(|e|e["runtimeId"].as_str());
            let (mut mcp_servers, host_mcp)=self.shared_mcp_servers(ctx,&params,provider_id,runtime_id,Some(&key.conversation_id),ctx.instance_id.as_deref()).await?;
            let phone = self.prepare_phone_setup(ctx, runtime_id, Some(&key.conversation_id), ctx.instance_id.as_deref(), &mut mcp_servers);
            let metadata = match params["agyForkStep"].as_str().filter(|s| !s.is_empty()) {
                Some(step) => Some(agy_fork_metadata(step).map_err(|e| DriverError::bad_request(e.to_string()))?),
                None => params.get("_meta").cloned(),
            };
            let initial_config = Self::parse_initial_config(&params)?;
            let mut frame = encode_session_setup(1, "session/fork", cwd, mcp_servers, Some(&key.conversation_id), metadata, &initial_config)
                .map_err(|e| DriverError::bad_request(e.to_string()))?;
            if let Some(cursor_id) = params["cursorId"].as_str().filter(|s| !s.is_empty()) {
                if let Some(obj) = frame["params"].as_object_mut() {
                    obj.insert("cursorId".into(), json!(cursor_id));
                }
            }
            let (exec_id, res) = host
                .rpc_request(&ctx.profile, Some(&key.conversation_id), ctx.instance_id.as_deref(), "session/fork", frame["params"].clone(), DEFAULT_RPC_TIMEOUT)
                .await
                .map_err(Self::map_io_err)?;
            let new_id = res["sessionId"]
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("ACP session/fork returned no sessionId"))?;
            let new_key = SessionKey::validated(&ctx.profile, ProviderId::Acp, new_id)
                .map_err(DriverError::bad_request)?;
            if new_key == *key { return Err(DriverError::conflict("ACP fork reused the parent session")); }
            if !host.register_session_route(&ctx.profile, new_id, &exec_id) {
                return Err(DriverError::conflict("ACP fork session belongs to another execution"));
            }
            self.store.replace_snapshot(SessionSnapshot::empty(new_key.clone()));
            self.store.apply_delta(&new_key, SessionDelta::NativeExtPatched { patch: json!({ "cwd":cwd, "executionId":exec_id, "acpProvider":provider_id, "runtimeId":runtime_id, "supportsSteeringExtension": host.native_steering(&ctx.profile, &exec_id) }) });
            host.finish_phone_setup(&new_key, &exec_id, phone);
            self.apply_session_setup_response(&new_key, &res);
            host.confirm_session_setup(&ctx.profile, &new_key.conversation_id, &exec_id);
            host.finish_host_mcp_setup(&new_key, &exec_id, host_mcp);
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
            if deleted_remote {
                if let Some(host) = self.host.as_ref() {
                    host.release_session_route(&ctx.profile, &key.conversation_id);
                }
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
        Box::pin(self.rename_bound_session(ctx, key, title))
    }

    fn archive_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        archived: bool,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            if let Some(host) = self.host.as_ref().filter(|h| h.has_live_channel(&ctx.profile)) {
                let method = if archived { "session/archive" } else { "session/unarchive" };
                let rpc_res = host
                    .rpc_request(&ctx.profile, Some(&key.conversation_id), ctx.instance_id.as_deref(), method, json!({ "sessionId": key.conversation_id }), DEFAULT_RPC_TIMEOUT)
                    .await;
                if archived {
                    if rpc_res.is_ok()
                        || host
                            .rpc_request(&ctx.profile, Some(&key.conversation_id), ctx.instance_id.as_deref(), "session/close", json!({ "sessionId": key.conversation_id }), DEFAULT_RPC_TIMEOUT)
                            .await
                            .is_ok()
                    {
                        host.release_session_route(&ctx.profile, &key.conversation_id);
                    }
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
            if matches!(action,"team_scope_attach"|"team_scope_release"){
                let state=self.native_team.as_ref().ok_or_else(||DriverError::unavailable("Native Team is unavailable"))?;
                let execution=ctx.instance_id.as_deref().filter(|id|!id.is_empty()).ok_or_else(||DriverError::bad_request("ACP Team requires executionId"))?;
                if exec_hint!=Some(execution){return Err(DriverError::conflict("ACP execution changed"))}
                let runtime=self.store.inspect_snapshot(key,|s|if s.native_ext["executionId"].as_str()==Some(execution){s.native_ext["runtimeId"].as_str().map(str::to_owned)}else{None}).flatten().ok_or_else(||DriverError::conflict("ACP session has no native execution receipt"))?;
                if ctx.profile!=key.profile||key.provider!=ProviderId::Acp||ctx.runtime_id.as_deref().is_some_and(|id|id!=runtime){return Err(DriverError::conflict("ACP native runtime changed"))}
                if action=="team_scope_release"{state.retire_native_member(key,&runtime,execution);return Ok(json!({"retired":true}))}
                self.verify_dispatch_owner(ctx,key)?;
                let actor=params["actor"].as_str().filter(|v|!v.is_empty()).ok_or_else(||DriverError::bad_request("Team actor required"))?;
                let token=params["actorToken"].as_str().filter(|v|!v.is_empty()).ok_or_else(||DriverError::bad_request("Team actor token required"))?;
                let host=self.require_host()?.clone();let store=self.store.clone();let owned_runtime=runtime.clone();let owned_execution=execution.to_owned();
                let guard=std::sync::Arc::new(move|key:&SessionKey,write:bool|host.owns_live_session(&key.profile,&key.conversation_id,&owned_execution)&&store.inspect_snapshot(key,|s|s.native_ext["runtimeId"]==owned_runtime&&s.native_ext["executionId"]==owned_execution&&(!write||s.run_state.phase==RunPhase::Running)).unwrap_or(false));
                if !state.bind_native_member(actor,token,key.clone(),&runtime,execution,guard){return Err(DriverError::conflict("ACP Team actor binding rejected"))}
                return Ok(json!({"attached":true,"sessionId":key.conversation_id,"executionId":execution}));
            }
            match action {
                "tool_call/cancel" => {
                    let tool_call_id = params["toolCallId"].as_str().filter(|s| !s.is_empty())
                        .ok_or_else(|| DriverError::bad_request("tool_call/cancel requires toolCallId"))?;
                    let (_, res) = self.require_host()?
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "tool_call/cancel", json!({ "sessionId": key.conversation_id, "toolCallId": tool_call_id }), DEFAULT_RPC_TIMEOUT)
                        .await
                        .map_err(Self::map_io_err)?;
                    Ok(res)
                }
                "terminal/cancel" => {
                    let terminal_id = params["terminalId"].as_str().filter(|s| !s.is_empty())
                        .ok_or_else(|| DriverError::bad_request("terminal/cancel requires terminalId"))?;
                    let (_, res) = self.require_host()?
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "terminal/cancel", json!({ "sessionId": key.conversation_id, "terminalId": terminal_id }), DEFAULT_RPC_TIMEOUT)
                        .await
                        .map_err(Self::map_io_err)?;
                    Ok(res)
                }
                "session/status" => {
                    let (_, res) = self.require_host()?
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "session/status", json!({ "sessionId": key.conversation_id }), DEFAULT_RPC_TIMEOUT)
                        .await
                        .map_err(Self::map_io_err)?;
                    Ok(res)
                }
                "authenticate" => {
                    let method_id = params["methodId"].as_str().filter(|s| !s.is_empty())
                        .ok_or_else(|| DriverError::bad_request("authenticate requires methodId"))?;
                    let (_, res) = self.require_host()?
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "authenticate", json!({ "methodId": method_id }), Duration::from_secs(120))
                        .await.map_err(Self::map_io_err)?;
                    Ok(res)
                }
                "logout" => {
                    let host = self.require_host()?;
                    let (auth_execution, res) = host
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "logout", json!({}), DEFAULT_RPC_TIMEOUT)
                        .await.map_err(Self::map_io_err)?;
                    host.record_acp_auth_status(&ctx.profile, &auth_execution, &json!({ "state": "unauthenticated" }), None);
                    Ok(res)
                }
                "auth_status" => {
                    let host = self.require_host()?;
                    let (auth_execution, res) = host
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "auth/status", json!({}), Duration::from_secs(5))
                        .await.map_err(Self::map_io_err)?;
                    host.record_acp_auth_status(&ctx.profile, &auth_execution, &res, None);
                    Ok(res)
                }
                "quota_status" => {
                    let host = self.require_host()?;
                    let (auth_execution, res) = host
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "quota/status", json!({}), Duration::from_secs(5))
                        .await.map_err(Self::map_io_err)?;
                    host.record_acp_quota_status(&ctx.profile, &auth_execution, &res);
                    Ok(res)
                }
                "session_options" => {
                    let cwd = params["cwd"].as_str().filter(|s| s.starts_with('/'))
                        .ok_or_else(|| DriverError::bad_request("session_options requires absolute cwd"))?;
                    let host=self.require_host()?;
                    if !host.channel_capabilities(&ctx.profile,Some(&key.conversation_id),exec_hint)
                        .is_some_and(|caps|caps.native_actions.iter().any(|name|name=="session_options")) {
                        return Err(DriverError::not_implemented("ACP agent did not negotiate session/options"));
                    }
                    let mut body = json!({ "cwd": cwd });
                    if let Some(sid) = params["sessionId"].as_str().filter(|s| !s.is_empty()) {
                        if sid!=key.conversation_id {return Err(DriverError::conflict("ACP options session changed"));}
                        body["sessionId"] = Value::String(sid.to_owned());
                    }
                    let (_, res) = host
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "session/options", body, Duration::from_secs(12))
                        .await.map_err(Self::map_io_err)?;
                    validate_session_options_response(&res).map_err(|e| DriverError::internal(e.to_string()))?;
                    Ok(res)
                }
                "close_session" => {
                    let host = self.require_host()?;
                    let (_, res) = host
                        .rpc_request(&ctx.profile, Some(&key.conversation_id), exec_hint, "session/close", json!({ "sessionId": key.conversation_id }), DEFAULT_RPC_TIMEOUT)
                        .await.map_err(Self::map_io_err)?;
                    host.release_session_route(&ctx.profile, &key.conversation_id);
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
    project_acp_update_turn(store,key,update,None)
}
fn project_acp_attachment(store:&SessionStore,key:&SessionKey,msg_id:&str,role:&str,turn:Option<&str>,content:&Value){
    let Some(kind)=content["type"].as_str().filter(|k|matches!(*k,"image"|"audio")) else{return;};
    let mut descriptor=json!({"type":kind,"mimeType":content["mimeType"],"name":content["name"]});
    if let Some((id,size))=content["data"].as_str().and_then(|d|crate::services::attachment_resources::capture_preview(store,key,d)){
        descriptor["resourceId"]=json!(id);descriptor["size"]=json!(size);
    }
    for _ in 0..3{
        let prior=store.inspect_snapshot(key,|snap|snap.messages.iter().find(|m|m.id==msg_id).cloned()).flatten();
        if prior.as_ref().is_some_and(|m|m.role!=role){return;}
        let mut next=prior.clone().unwrap_or_else(||crate::session_runtime::types::SessionMessage{
            id:msg_id.to_owned(),role:role.to_owned(),text:String::new(),thought:None,tool_calls:vec![],blocks:vec![],content_rev:0,
            turn_id:turn.map(str::to_owned),streaming:true,meta:Value::Null,updated_at_ms:crate::session_runtime::types::now_ms(),
        });
        if !next.meta.is_object(){next.meta=json!({});}
        let items=next.meta.as_object_mut().unwrap().entry("attachments").or_insert_with(||json!([]));
        let Some(items)=items.as_array_mut() else{return;};
        if items.len()>=32||descriptor["resourceId"].as_str().is_some()&&items.contains(&descriptor){return;}
        items.push(descriptor.clone());
        if store.apply_delta_if(key,SessionDelta::MessageUpsert{message:next},|snap|{
            snap.and_then(|s|s.messages.iter().find(|m|m.id==msg_id))==prior.as_ref()
        }).is_some(){return;}
    }
}
pub(crate) fn project_acp_update_turn(store:&SessionStore,key:&SessionKey,update:&Value,turn:Option<&str>){
    project_acp_update_turn_owned(store,key,update,turn,None)
}
pub(crate) fn project_acp_update_turn_owned(store:&SessionStore,key:&SessionKey,update:&Value,turn:Option<&str>,execution:Option<&str>){
    let msg_id=update["messageId"].as_str().filter(|s|!s.is_empty()).map(str::to_owned).unwrap_or_else(||turn.map(|id|format!("acp-live-{id}")).unwrap_or_else(||"acp-live".into()));
    match update["sessionUpdate"].as_str() {
        Some("agent_message_chunk") => {
            if matches!(update["content"]["type"].as_str(),Some("image"|"audio")) {
                project_acp_attachment(store,key,&msg_id,"assistant",turn,&update["content"]);
            } else if let Some(delta) = update["content"]["text"].as_str() {
                store.apply_delta(key, SessionDelta::MessageAppend {
                    message_id: msg_id, role: "assistant".to_owned(), turn_id: turn.map(str::to_owned), delta: delta.to_owned(),
                });
            }
        }
        Some("user_message_chunk") => {
            let id=update["messageId"].as_str().filter(|s|!s.is_empty()).map(str::to_owned).unwrap_or_else(||turn.map(|id|format!("acp-user-{id}")).unwrap_or_else(||"acp-user".into()));
            if matches!(update["content"]["type"].as_str(),Some("image"|"audio")) {
                project_acp_attachment(store,key,&id,"user",turn,&update["content"]);
            } else if let Some(delta) = update["content"]["text"].as_str() {
                store.apply_delta(key, SessionDelta::MessageAppend {
                    message_id: id,
                    role: "user".to_owned(), turn_id: turn.map(str::to_owned), delta: delta.to_owned(),
                });
            }
        }
        Some("agent_thought_chunk") => {
            if let Some(delta) = update["content"]["text"].as_str() {
                store.apply_delta(key, SessionDelta::ThoughtAppend {
                    message_id: msg_id, turn_id: turn.map(str::to_owned), delta: delta.to_owned(),
                });
            }
        }
        Some("tool_call") | Some("tool_call_update") => {
            let Some(tool_id) = update["toolCallId"].as_str().or_else(|| update["id"].as_str()).filter(|s| !s.is_empty()) else { return };
            let status = match update["status"].as_str() {
                Some("completed" | "success") => "SUCCESS",
                Some("failed" | "error") => "FAILED",
                Some("cancelled") => "TERMINATED",
                Some("paused") => "PAUSED",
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
                turn_id: turn.map(str::to_owned),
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
                let parsed = config_projection::parse_config_options(options);
                store.apply_delta(key, SessionDelta::ConfigUpdated { config_options: parsed });
            }
        }
        Some(kind @ ("plan" | "plan_update" | "plan_removed")) => plan_projection::project_plan(store, key, update, kind),
        Some("available_commands_update") => {
            use crate::session_runtime::types::SlashCommand;
            let parsed = update["availableCommands"].as_array().into_iter().flatten()
                .filter_map(|item| {
                    let obj = item.as_object()?;
                    let name = obj.get("name").and_then(Value::as_str)?.trim().trim_start_matches('/');
                    if name.is_empty() {
                        return None;
                    }
                    let description = obj.get("description").and_then(Value::as_str).unwrap_or("").to_owned();
                    let argument_hint = obj.get("input").and_then(|inp| inp.get("hint")).and_then(Value::as_str)
                        .or_else(|| obj.get("argumentHint").and_then(Value::as_str))
                        .filter(|s| !s.is_empty()).map(str::to_owned);
                    Some(SlashCommand { name: name.to_owned(), description, argument_hint, source: Some("acp".to_owned()) })
                })
                .collect();
            store.apply_delta(key, SessionDelta::SlashCommandsUpdated { slash_commands: parsed });
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "availableCommands": update["availableCommands"] }) });
        }
        Some("current_mode_update") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "currentMode": update["currentModeId"] }) });
        }
        Some("session_info_update") => {
            let mut patch = json!({ "sessionInfo": update });
            if let Some(title) = update["title"].as_str().filter(|s| !s.is_empty()) {
                patch["title"] = json!(title);
            }
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch });
        }
        Some("usage_update") => {
            usage_projection::project_usage(store, key, update);
            if let (Some(turn),Some(raw)) = (turn,update.pointer("/_meta/antigravity/turnUsage")) {
                agy_usage::project(store,key,turn,None,raw,None);
            }
        },
        Some("token_usage") => usage_projection::project_token_usage(store, key, update, turn),
        Some("state_update") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "stateUpdate": update }) });
            if update["stopReason"].as_str() == Some("error") {
                let err_msg = update["error"]["message"].as_str().map(str::to_owned);
                store.apply_delta(key, SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Error,
                        active_turn_id: None,
                        status_text: None,
                        error: err_msg,
                    },
                });
            }
        }
        Some("subagent_update") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "lastSubagentUpdate": update }) });
            super::subagent_projection::project_acp_subagent(store, key, update); }
        Some("compaction_update" | "compaction_summary_chunk") => events::project_compaction_owned(store,key,update,turn,execution),
        Some("notice") => events::project_notice(store,key,update),
        Some("session_notice") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "lastNotice": update }) });
        }
        Some("replay_complete") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "replayComplete": true }) });
        }
        Some("prompt_suggestions") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "promptSuggestions": update["suggestions"] }) });
        }
        Some("session_rewound") => {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "lastRewind": update }) });
        }
        Some("permission_request") => {
            if let Some(request_id) = update["requestId"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(key, SessionDelta::ApprovalAdded {
                    approval: ApprovalItem {
                        request_id: request_id.to_owned(),
                        kind: "acp_permission".to_owned(),
                        title: update["title"].as_str().unwrap_or("Permission").to_owned(),
                        preview: extract_acp_approval_preview(update),
                        options: parse_acp_approval_options(update.get("options")),
                        payload: update.clone(),
                    },
                });
            }
        }
        _ => {}
    }
}

#[path = "acp_config_projection.rs"]
mod config_projection;

#[path = "acp_plan_projection.rs"]
mod plan_projection;
#[path = "acp_session_setup_projection.rs"]
mod session_setup_projection;
pub(crate) use session_setup_projection::{acp_catalog,acp_catalog_snapshot,acp_defaults_scope};

#[path = "acp_approval_projection.rs"]
mod approval_projection;
pub(crate) use approval_projection::{extract_acp_approval_preview, parse_acp_approval_options};

#[cfg(test)]
#[path = "acp_tests.rs"]
mod tests;

#[path = "acp_usage_projection.rs"]
mod usage_projection;
#[path = "acp_agy_usage.rs"]
pub(crate) mod agy_usage;

#[path = "acp_title.rs"]
mod title;
#[cfg(test)]
#[path="acp_media_tests.rs"]
mod media_tests;
