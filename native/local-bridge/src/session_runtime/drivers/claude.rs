//! Unified Claude ProviderDriver supporting both local and remote `--claude-stdio` modes.
//! Wires `claude_stdio::Host`, `claude_remote::RemoteHandle`, `claude_history`, and
//! `claude_control` directly into `SessionRuntime`.

use super::claude_projection::{
    project_claude_stream_event, upsert_config_option,
};
use crate::{
    claude_stdio,
    session_runtime::{
        driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
        store::SessionStore,
        types::{
            now_ms, ApprovalItem, ConfigOption, ContextWindowState, ProviderId, RunPhase, RunState,
            SessionAttachment, SessionDelta, SessionKey, SessionSnapshot, SessionSummary,
        },
    },
};
use base64::Engine;
use serde_json::{json, Map, Value};
use std::{
    collections::{BTreeMap, HashSet},
    path::PathBuf,
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};

const INLINE_IMAGE_BYTES: usize = 3_500_000;
const INLINE_TEXT_BYTES: usize = 256 * 1024;
const VALID_PERMISSION_MODES: &[&str] = crate::permissions::claude::ALL_MODES;
static UUID_SEQ: AtomicU64 = AtomicU64::new(1);

#[derive(Clone)]
pub enum ClaudeSource {
    Local {
        host: claude_stdio::Host,
        config_dir: Option<PathBuf>,
    },
    Remote(claude_stdio::RemoteHandle),
}

pub struct ClaudeDriver {
    source: ClaudeSource,
    store: SessionStore,
    attached: Arc<Mutex<HashSet<(u64, SessionKey)>>>,
}

impl ClaudeDriver {
    pub fn new(host: claude_stdio::Host, store: SessionStore) -> Self {
        let config_dir = default_local_config_dir(&store);
        Self::from_source(ClaudeSource::Local { host, config_dir }, store)
    }

    pub fn from_source(source: ClaudeSource, store: SessionStore) -> Self {
        Self {
            source,
            store,
            attached: Arc::new(Mutex::new(HashSet::new())),
        }
    }

    #[allow(dead_code)]
    pub fn with_config_dir(
        host: claude_stdio::Host,
        config_dir: PathBuf,
        store: SessionStore,
    ) -> Self {
        Self::from_source(
            ClaudeSource::Local {
                host,
                config_dir: Some(config_dir),
            },
            store,
        )
    }

    fn host(&self) -> &claude_stdio::Host {
        match &self.source {
            ClaudeSource::Local { host, .. } => host,
            ClaudeSource::Remote(remote) => &remote.host,
        }
    }

    fn managed_profile_config(&self, profile: &str) -> Result<Option<PathBuf>, DriverError> {
        if !matches!(&self.source, ClaudeSource::Local { .. }) ||
            crate::bootstrap::persistence_lease_root().is_none() {
            return Ok(None);
        }
        if !crate::session_runtime::types::valid_profile(profile) {
            return Err(DriverError::bad_request("Invalid Claude storage profile"));
        }
        let mut dir = self.store.sync()
            .ok_or_else(|| DriverError::unavailable("Claude profile storage unavailable"))?
            .home_dir().canonicalize().map_err(map_io_err)?;
        for component in ["agent-data", "profiles", profile, "claude"] {
            dir.push(component);
            match std::fs::symlink_metadata(&dir) {
                Ok(metadata) if metadata.is_dir() => {},
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => {},
                Ok(_) => return Err(DriverError::bad_request("Invalid Claude profile directory")),
                Err(error) => return Err(map_io_err(error)),
            }
        }
        Ok(Some(dir))
    }

    async fn assert_managed_live_owner(&self, profile: &str, session_id: &str) -> Result<(), DriverError> {
        if let Some(expected) = self.managed_profile_config(profile)? {
            if self.host().session_config_dir(session_id).await.is_some_and(|actual| actual != expected) {
                return Err(DriverError::bad_request("Claude session belongs to another storage profile"));
            }
        }
        Ok(())
    }

    // Local Android sessions get owner identity only from the live native host.
    // Standalone remote and test host sessions already have a fixed storage owner.
    async fn confirm_runtime_owner(&self, ctx: &DriverContext, key: &SessionKey, recover: bool) -> Result<Option<u64>, DriverError> {
        self.assert_managed_live_owner(&key.profile, &key.conversation_id).await?;
        if key.profile != ctx.profile { return Err(DriverError::conflict("Claude storage profile changed")); }
        let previous = self.store.inspect_snapshot(key, |s| Some((s.native_ext["claudeOwner"]["runtimeId"].as_str()?.to_owned(), s.native_ext["claudeOwner"]["generation"].as_u64()?))).flatten();
        if previous.as_ref().is_some_and(|(runtime, _)| ctx.runtime_id.as_deref().is_some_and(|id| id != runtime)) {
            return Err(DriverError::conflict("Claude session belongs to another runtime"));
        }
        let Some((runtime, generation)) = self.host().live_session_identity(&key.conversation_id).await else {
            if ctx.owner_pinned() { return Err(DriverError::conflict("Pinned Claude session is not live")); }
            return Ok(None);
        };
        if ctx.owner_pinned() && ctx.team_generation != Some(generation) { return Err(DriverError::conflict("Team Claude generation changed")); }
        let recover = recover && !ctx.owner_pinned();
        let Some(runtime) = runtime else {
            if previous.is_some() { return Err(DriverError::conflict("Claude native runtime ownership unavailable")); }
            return Ok(Some(generation)); // Standalone remote/test owner is the actual fixed native host.
        };
        if ctx.runtime_id.as_deref().is_some_and(|id| id != runtime) || previous.as_ref().is_some_and(|(old, _)| *old != runtime) {
            return Err(DriverError::conflict("Claude session belongs to another runtime"));
        }
        if !recover && previous.as_ref().is_some_and(|(_, old)| *old != generation) {
            return Err(DriverError::conflict("Reopen the Claude session before dispatching"));
        }
        let current = (runtime.clone(), generation);
        if previous.as_ref() != Some(&current) {
            self.store.apply_delta_if(key, SessionDelta::NativeExtPatched { patch: json!({"claudeOwner":{"runtimeId":runtime,"generation":generation}}) }, |s| {
                let known = s.and_then(|s| Some((s.native_ext["claudeOwner"]["runtimeId"].as_str()?.to_owned(), s.native_ext["claudeOwner"]["generation"].as_u64()?)));
                known == previous || known.as_ref() == Some(&current)
            }).ok_or_else(|| DriverError::conflict("Claude native owner changed"))?;
        }
        Ok(Some(generation))
    }

    async fn resolve_config_dir(
        &self,
        profile: &str,
        session_id: Option<&str>,
        params: Option<&Value>,
    ) -> Result<PathBuf, DriverError> {
        if let Some(dir) = self.managed_profile_config(profile)? {
            if let Some(id) = session_id {
                self.assert_managed_live_owner(profile, id).await?;
            }
            return Ok(dir);
        }
        match &self.source {
            ClaudeSource::Remote(remote) => Ok(remote.config_dir().clone()),
            ClaudeSource::Local { host, config_dir } => {
                if let Some(p) = params
                    .and_then(|v| v["configDir"].as_str().or_else(|| v["config_dir"].as_str()))
                    .filter(|s| !s.is_empty())
                {
                    return Ok(PathBuf::from(p));
                }
                if let Some(dir) = config_dir {
                    return Ok(dir.clone());
                }
                if let Some(id) = session_id {
                    if let Some(dir) = host.session_config_dir(id).await {
                        return Ok(dir);
                    }
                }
                default_local_config_dir(&self.store).ok_or_else(|| {
                    DriverError::unavailable("Claude configuration directory unavailable")
                })
            }
        }
    }

    fn resolve_control_plan(&self, params: &Value) -> Result<claude_stdio::ControlPlan, DriverError> {
        match &self.source {
            ClaudeSource::Remote(remote) => {
                let cwd = params["cwd"]
                    .as_str()
                    .filter(|s| !s.is_empty())
                    .map(PathBuf::from);
                remote.control_plan(cwd).map_err(map_io_err)
            }
            ClaudeSource::Local { .. } => {
                if crate::bootstrap::persistence_lease_root().is_some() {
                    return Err(DriverError::unavailable("Claude managed control requires trusted host preparation"));
                }
                if params["plan"].is_object() {
                    return claude_stdio::ControlPlan::from_value(&params["plan"])
                        .map_err(DriverError::bad_request_io);
                }
                let binary = params["binary"]
                    .as_str()
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned)
                    .or_else(find_claude_binary)
                    .ok_or_else(|| {
                        DriverError::bad_request("Claude control action requires plan or binary")
                    })?;
                let cwd = params["cwd"]
                    .as_str()
                    .filter(|s| !s.is_empty())
                    .map(PathBuf::from)
                    .or_else(|| std::env::current_dir().ok())
                    .unwrap_or_else(|| PathBuf::from("/"));
                let env: BTreeMap<String, String> = std::env::vars_os()
                    .filter_map(|(k, v)| Some((k.into_string().ok()?, v.into_string().ok()?)))
                    .collect();
                Ok(claude_stdio::ControlPlan::new(vec![binary], cwd, env))
            }
        }
    }

    async fn ensure_remote_prepared(&self, id: &str, params: &Value) -> Result<(), DriverError> {
        if let ClaudeSource::Remote(remote) = &self.source {
            if !remote.host.has_live_session(id).await {
                let opts = if params.is_object() {
                    json!({
                        "cwd": params.get("cwd"),
                        "model": params.get("model"),
                        "permission_mode": params.get("permissionMode").or_else(|| params.get("permission_mode")),
                        "effort": params.get("effort"),
                        "thinking": params.get("thinking"),
                        "fork_from": params.get("forkFrom").or_else(|| params.get("fork_from")),
                        "resume_session_at": params.get("resumeSessionAt").or_else(|| params.get("resume_session_at")),
                        "system_prompt": params.get("systemPrompt").or_else(|| params.get("system_prompt")),
                        "disallowed_tools": params.get("disallowedTools").cloned().unwrap_or_else(|| json!([])),
                        "disable_slash_commands": params.get("disableSlashCommands").and_then(Value::as_bool).unwrap_or(false),
                        "setting_sources": params.get("settingSources").or_else(|| params.get("setting_sources")),
                    })
                } else {
                    json!({})
                };
                remote
                    .prepare_session(id, opts)
                    .await
                    .map_err(map_io_err)?;
            }
        }
        Ok(())
    }

    async fn ensure_event_bridge(&self, key: &SessionKey) {
        if self.assert_managed_live_owner(&key.profile, &key.conversation_id).await.is_err() {
            return;
        }
        let Ok((generation, runtime_id, initial, gap, mut rx)) = self.host().watch_events(&key.conversation_id).await else {
            return;
        };
        let guard_key = (generation, key.clone());
        {
            let mut guard = self.attached.lock().unwrap();
            if !guard.insert(guard_key.clone()) {
                return;
            }
        }
        // One native settings observation per real process generation. It does not
        // delay the turn, and unsupported/older CLI responses do not block use.
        if runtime_id.is_some() || matches!(&self.source, ClaudeSource::Remote(_)) {
            let host = self.host().clone();
            let id = key.conversation_id.clone();
            tokio::spawn(async move {
                let _ = host.session_control_at(&id,Some(generation),json!({"subtype":"get_settings"}),Duration::from_secs(15)).await;
            });
        }
        // Only initial attachment can have an expired retained cursor; after
        // registration the authoritative queue is lossless. Re-use the exact
        // captured replay boundary and existing full native-history hydration.
        if gap {
            self.hydrate_from_history_and_live_events(key,None,true,
                Some(initial.iter().map(|frame|(**frame).clone()).collect()),true).await;
        }
        let store = self.store.clone();
        let attached = self.attached.clone();
        let session_key = key.clone();
        tokio::spawn(async move {
            let owner=runtime_id.as_deref().map(|runtime|(runtime,generation));
            if !gap {
                for ev in initial {
                    super::claude_projection::project_claude_stream_event_replay(&store,&session_key,&ev,owner);
                }
            }
            while let Some(event) = rx.recv().await {
                match event {
                    crate::session_runtime::native_projection::NativeProjectionEvent::Frame(ev)=>
                        super::claude_projection::project_claude_stream_event_owned(&store,&session_key,&ev,owner),
                    crate::session_runtime::native_projection::NativeProjectionEvent::Exited(reason)=>{
                        store.native_owner_disconnected(&session_key,&reason,|s|owner.is_none_or(|(runtime,generation)|
                            s.native_ext["claudeOwner"]["runtimeId"].as_str()==Some(runtime) &&
                            s.native_ext["claudeOwner"]["generation"].as_u64()==Some(generation)));
                        break;
                    }
                }
            }
            attached.lock().unwrap().remove(&guard_key);
        });
    }

    async fn hydrate_from_history_and_live(
        &self,
        key: &SessionKey,
        params: Option<&Value>,
        full: bool,
    ) -> SessionSnapshot {
        self.hydrate_from_history_and_live_events(key,params,full,None,false).await
    }

    async fn hydrate_from_history_and_live_events(
        &self,key:&SessionKey,params:Option<&Value>,full:bool,
        captured:Option<Vec<Value>>,require_history:bool,
    )->SessionSnapshot{
        let revision = self.store.inspect_snapshot(key, |snapshot| snapshot.revision).unwrap_or(0);
        let mut history_entries = Vec::new();
        let mut model_ref = String::new();
        if let Ok(dir) = self
            .resolve_config_dir(&key.profile, Some(&key.conversation_id), params)
            .await
        {
            if let Ok((entries, mref)) = claude_stdio::history::read_session_entries(
                self.host(),
                dir,
                key.conversation_id.clone(),
                full,
            )
            .await
            {
                history_entries = entries;
                model_ref = mref;
            }
        }
        if require_history && history_entries.is_empty() {
            // A suffix cannot prove the older transcript. Keep the current
            // projection and explicitly flag the incomplete history for reopen.
            self.store.apply_delta_if(key,SessionDelta::NativeExtPatched{
                patch:json!({"historyProjectionUnconfirmed":true})
            },|current|current.is_some_and(|s|s.revision==revision));
            return self.store.snapshot_or_empty(key);
        }
        let live_events = match captured {
            Some(events)=>events,
            None=>self.host().snapshot_events(&key.conversation_id).await.unwrap_or_default(),
        };

        if history_entries.is_empty() && live_events.is_empty() {
            return self.store.snapshot_or_empty(key);
        }

        let staging = SessionStore::new();
        for entry in &history_entries {
            project_claude_stream_event(&staging, key, entry);
        }
        for ev in &live_events {
            project_claude_stream_event(&staging, key, ev);
        }
        let mut snap = staging.snapshot_or_empty(key);
        if !model_ref.is_empty() {
            if !snap.native_ext.is_object() {
                snap.native_ext = json!({});
            }
            snap.native_ext["modelRef"] = json!(model_ref);
        }
        if let Some(old) = self.store.inspect_snapshot(key, |s| s.native_ext.clone()) {
            if !snap.native_ext.is_object(){snap.native_ext=json!({});}
            for field in ["claudeOwner","cwd","runtimeIntent","hostPreparePending","pendingConfig","pendingConfigRejected","acceptedConfig","previousPermissionMode"]{if let Some(actual)=old.get(field){snap.native_ext[field]=actual.clone();}}
        }
        self.store.replace_snapshot_at_revision(snap, Some(revision)).unwrap_or_else(|| self.store.snapshot_or_empty(key))
    }
}

#[path = "claude_commands.rs"]
mod commands;

pub(crate) fn build_user_content_blocks(
    text: &str,
    attachments: &[SessionAttachment],
    recalled_memory: Option<&str>,
) -> Vec<Value> {
    let mut blocks = Vec::new();
    let mut path_refs = Vec::new();
    let mut notes = Vec::new();

    for att in attachments {
        let label = if !att.name.is_empty() {
            att.name.as_str()
        } else if !att.path.is_empty() {
            att.path.as_str()
        } else {
            "attachment"
        };
        let b64 = att.base64.as_deref().map(str::trim).filter(|s| !s.is_empty());
        let mime = resolve_mime(att);

        if att.reference && b64.is_none() {
            if !att.path.is_empty() {
                path_refs.push(format!("- {label} ({})", att.path));
            } else if let Some(url) = att.url.as_deref().filter(|s| !s.is_empty()) {
                path_refs.push(format!("- {label} ({url})"));
            }
            continue;
        }

        if let Some(data) = b64 {
            let approx_bytes = data.len() * 3 / 4;
            if is_supported_image_mime(&mime) && approx_bytes <= INLINE_IMAGE_BYTES {
                blocks.push(json!({
                    "type": "image",
                    "source": {
                        "type": "base64",
                        "media_type": mime,
                        "data": data,
                    }
                }));
                continue;
            }
            if mime == "application/pdf" && approx_bytes <= INLINE_IMAGE_BYTES {
                blocks.push(json!({
                    "type": "document",
                    "title": label,
                    "source": {
                        "type": "base64",
                        "media_type": mime,
                        "data": data,
                    }
                }));
                continue;
            }
            if !mime.starts_with("audio/") && !mime.starts_with("video/") && approx_bytes <= INLINE_TEXT_BYTES {
                if let Ok(decoded) = base64::engine::general_purpose::STANDARD.decode(data) {
                    if let Ok(utf8) = String::from_utf8(decoded) {
                        let body = format!("Attached file: {label}\n{utf8}").replace("</antigem-expansion>", "</antigem-expansion\u{2060}>");
                        blocks.push(json!({
                            "type": "text",
                            "text": format!("<antigem-expansion command=\"\">\n{body}\n</antigem-expansion>"),
                        }));
                        continue;
                    }
                }
            }
            if !att.path.is_empty() {
                path_refs.push(format!("- {label} ({})", att.path));
            } else if let Some(url) = att.url.as_deref().filter(|s| !s.is_empty()) {
                path_refs.push(format!("- {label} ({url})"));
            } else {
                notes.push(format!("[Attachment {label} could not be sent]"));
            }
            continue;
        }

        if !att.path.is_empty() {
            path_refs.push(format!("- {label} ({})", att.path));
        } else if let Some(url) = att.url.as_deref().filter(|s| !s.is_empty()) {
            path_refs.push(format!("- {label} ({url})"));
        } else {
            notes.push(format!("[Attachment {label} could not be read]"));
        }
    }

    let mut sections = Vec::new();
    if let Some(mem) = recalled_memory.map(str::trim).filter(|s| !s.is_empty()) {
        sections.push(mem.to_owned());
    }
    if !path_refs.is_empty() {
        let body = format!("<attached-files>\n{}\n</attached-files>", path_refs.join("\n"))
            .replace("</antigem-expansion>", "</antigem-expansion\u{2060}>");
        sections.push(format!("<antigem-expansion command=\"\">\n{body}\n</antigem-expansion>"));
    }
    if !notes.is_empty() {
        let body = notes.join("\n\n").replace("</antigem-expansion>", "</antigem-expansion\u{2060}>");
        sections.push(format!("<antigem-expansion command=\"\">\n{body}\n</antigem-expansion>"));
    }
    if !text.trim().is_empty() {
        sections.push(text.trim().to_owned());
    }
    let full_text = sections.join("\n\n");
    if !full_text.is_empty() || blocks.is_empty() {
        blocks.push(json!({
            "type": "text",
            "text": if full_text.is_empty() { " " } else { &full_text }
        }));
    }
    blocks
}

fn build_user_turn_frame(
    uuid: &str,
    input: Value,
    attachments: &[SessionAttachment],
    params: &Value,
    recalled_memory: Option<&str>,
) -> Result<Value, DriverError> {
    if input.is_object() && input["type"].as_str() == Some("user") {
        let mut frame = input;
        if frame.get("uuid").and_then(Value::as_str).is_none_or(str::is_empty) {
            frame["uuid"] = json!(uuid);
        }
        if !attachments.is_empty() {
            let existing_text = frame["message"]["content"]
                .as_str()
                .unwrap_or("")
                .to_owned();
            let mut blocks = build_user_content_blocks(&existing_text, attachments, recalled_memory);
            if let Some(existing_arr) = frame["message"]["content"].as_array() {
                let mut combined = existing_arr.clone();
                combined.append(&mut blocks);
                frame["message"]["content"] = Value::Array(combined);
            } else {
                frame["message"]["content"] = Value::Array(blocks);
            }
        }
        return Ok(frame);
    }
    if params.is_object() && params["type"].as_str() == Some("user") && attachments.is_empty() {
        let mut frame = params.clone();
        if frame.get("uuid").and_then(Value::as_str).is_none_or(str::is_empty) {
            frame["uuid"] = json!(uuid);
        }
        return Ok(frame);
    }

    let text = input
        .as_str()
        .or_else(|| input.get("text").and_then(Value::as_str))
        .unwrap_or("");
    if text.trim().is_empty() && attachments.is_empty() {
        return Err(DriverError::bad_request(
            "Claude send requires text input, attachments, or native user frame",
        ));
    }
    let blocks = build_user_content_blocks(text, attachments, recalled_memory);
    Ok(json!({
        "type": "user",
        "uuid": uuid,
        "message": { "role": "user", "content": blocks }
    }))
}

#[path = "claude_approvals.rs"]
mod approvals;
use approvals::build_approval_frames;

pub(crate) fn build_config_control_requests(patch: &Value) -> Result<Vec<Value>, DriverError> {
    let Some(obj) = patch.as_object() else {
        return Err(DriverError::bad_request(
            "Claude config patch must be a JSON object",
        ));
    };
    if obj.get("subtype").and_then(Value::as_str).is_some() {
        let mut clean = obj.clone();
        clean.remove("awaitResponse");
        return Ok(vec![Value::Object(clean)]);
    }
    let mut requests = Vec::new();
    if let Some(model) = obj.get("model").and_then(Value::as_str).filter(|s| !s.is_empty()) {
        requests.push(json!({ "subtype": "set_model", "model": model }));
    }
    if let Some(mode) = obj
        .get("permissionMode")
        .or_else(|| obj.get("permission_mode"))
        .or_else(|| obj.get("mode"))
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
    {
        let mode = crate::permissions::claude::native_mode(mode).ok_or_else(||
            DriverError::bad_request(format!("Unsupported Claude permission mode '{mode}'")))?;
        requests.push(json!({ "subtype": "set_permission_mode", "mode": mode }));
    }
    let thinking_budget = obj
        .get("max_thinking_tokens")
        .or_else(|| obj.get("thinkingBudget"))
        .or_else(|| obj.get("thinking_budget"))
        .and_then(Value::as_u64)
        .or_else(|| match obj.get("thinking") {
            Some(Value::Bool(false)) => Some(0),
            Some(Value::Bool(true)) => Some(10_000),
            Some(Value::String(s)) if s.eq_ignore_ascii_case("off") => Some(0),
            Some(Value::String(s)) if s.eq_ignore_ascii_case("on") => Some(10_000),
            _ => None,
        });
    if let Some(budget) = thinking_budget {
        let display = obj
            .get("thinking_display")
            .or_else(|| obj.get("thinkingDisplay"))
            .and_then(Value::as_str)
            .unwrap_or("summarized");
        requests.push(json!({
            "subtype": "set_max_thinking_tokens",
            "max_thinking_tokens": budget,
            "thinking_display": display,
        }));
    }
    let mut flags = Map::new();
    if let Some(effort) = obj.get("effort").or_else(|| obj.get("effortLevel")) {
        if effort.is_null() || effort.as_str() == Some("default") {
            flags.insert("effortLevel".to_owned(), Value::Null);
        } else if let Some(level) = effort.as_str() {
            flags.insert("effortLevel".to_owned(), json!(level));
        }
    }
    if let Some(fast) = obj
        .get("fastMode")
        .or_else(|| obj.get("speed"))
        .and_then(Value::as_bool)
    {
        flags.insert("fastMode".to_owned(), json!(fast));
    }
    if let Some(ultra) = obj.get("ultracode").and_then(Value::as_bool) {
        flags.insert("ultracode".to_owned(), json!(ultra));
    }
    if !flags.is_empty() {
        requests.push(json!({
            "subtype": "apply_flag_settings",
            "settings": Value::Object(flags),
        }));
    }
    if requests.is_empty() {
        return Err(DriverError::bad_request(
            "Claude config patch contains no supported settings",
        ));
    }
    Ok(requests)
}

fn native_session_config_patch(snapshot: &SessionSnapshot, patch: &Value) -> Result<Value, DriverError> {
    if let Some(enabled) = patch["planEnabled"].as_bool() {
        let current = snapshot.config_options.iter().find(|option| option.id == "permission_mode")
            .and_then(|option| option.value.as_str())
            .ok_or_else(|| DriverError::unavailable("Claude permission mode is not yet confirmed"))?;
        let mode = if enabled { "plan" } else if current != "plan" { current } else {
            snapshot.native_ext["previousPermissionMode"].as_str().filter(|mode| *mode != "plan")
                .ok_or_else(|| DriverError::bad_request("Choose a permission mode to leave Plan"))?
        };
        return Ok(json!({ "permissionMode": mode }));
    }
    let id = patch["configId"].as_str()
        .ok_or_else(|| DriverError::bad_request("Claude configId is required"))?;
    if id=="thinking_budget" { if !snapshot.config_options.iter().any(|o|o.id==id){return Err(DriverError::bad_request("Claude option is unavailable in this session"));} let budget=patch["value"].as_u64().ok_or_else(||DriverError::bad_request("Claude thinking budget must be unsigned"))?;return Ok(json!({"thinkingBudget":budget})); }
    if id=="fast_mode" {if let Some(enabled)=patch["value"].as_bool(){
        let choice=if enabled{"on"}else{"off"};
        let option=snapshot.config_options.iter().find(|o|o.id==id).ok_or_else(||DriverError::bad_request("Claude fast mode is unavailable"))?;
        if !option.choices.iter().any(|v|v.as_str()==Some(choice)){return Err(DriverError::bad_request("Claude did not advertise fast mode"));}
        return Ok(json!({"fastMode":enabled}));
    }}
    if id=="ultracode" {
        let requested=patch["value"].as_bool().ok_or_else(||DriverError::bad_request("Claude Ultracode expects a boolean"))?;
        return Ok(json!({"ultracode":requested}));
    }
    if id=="effort"&&patch.get("value").is_some_and(Value::is_null){
        if snapshot.config_options.iter().find(|o|o.id==id).is_some_and(|o|o.choices.iter().any(|c|c.get("value").is_some_and(Value::is_null))){return Ok(json!({"effort":Value::Null}));}
        return Err(DriverError::bad_request("Claude did not advertise default effort"));
    }
    let value = patch["value"].as_str()
        .ok_or_else(|| DriverError::bad_request("Claude option value is required"))?;
    let option = snapshot.config_options.iter().find(|option| option.id == id)
        .ok_or_else(|| DriverError::bad_request("Claude option is unavailable in this session"))?;
    if !option.choices.iter().any(|choice| {
        choice.as_str().or_else(|| choice["value"].as_str()).or_else(|| choice["id"].as_str()) == Some(value)
    }) {
        return Err(DriverError::bad_request("Claude did not advertise this option value"));
    }
    Ok(match id {
        "model" => json!({ "model": value }),
        "permission_mode" => json!({ "permissionMode": value }),
        "effort" => json!({ "effort": value }),
        "fast_mode" => json!({ "fastMode": value == "on" }),
        _ => return Err(DriverError::bad_request("Claude has no live command for this option")),
    })
}

fn acknowledged_claude_control(request: &Value, receipt: &Value) -> Result<Value, DriverError> {
    if receipt["subtype"] != "success" {
        return Err(DriverError::bad_request(receipt["error"].as_str().unwrap_or("Claude rejected the control request")));
    }
    let body = &receipt["response"];
    let observed = if body["applied"].is_object() { &body["applied"] } else { body };
    let mut confirmed = request.clone();
    match request["subtype"].as_str() {
        Some("set_model") => {
            if let Some(value) = observed["model"].as_str() {
                confirmed["model"] = json!(value);
            }
        }
        Some("set_permission_mode") => {
            if let Some(value) = observed["permissionMode"].as_str().or_else(|| observed["mode"].as_str()) {
                confirmed["mode"] = json!(value);
            }
        }
        Some("apply_flag_settings") => {
            if request["settings"].get("effortLevel").is_some() {
                if let Some(value) = observed.get("effortLevel").or_else(|| observed.get("effort")) {
                    confirmed["settings"]["effortLevel"] = value.clone();
                } else if let Some(settings)=confirmed["settings"].as_object_mut() {
                    settings.remove("effortLevel");
                }
            }
            if request["settings"].get("ultracode").is_some() {
                if let Some(requested) = observed["ultracodeRequested"].as_bool() {
                    confirmed["settings"]["ultracode"] = json!(requested);
                } else if let Some(settings)=confirmed["settings"].as_object_mut() {
                    settings.remove("ultracode");
                }
            }
            if request["settings"].get("fastMode").is_some() {
                if let Some(value) = observed["fastMode"].as_bool()
                    .or_else(|| match observed["fast_mode_state"].as_str() {
                        Some("on") => Some(true),
                        Some("off") => Some(false),
                        _ => None,
                    }) {
                    confirmed["settings"]["fastMode"] = json!(value);
                }
            }
        }
        _ => {}
    }
    Ok(confirmed)
}

fn apply_config_patch_to_store(store: &SessionStore, key: &SessionKey, requests: &[Value]) {
    let mut opts = store
        .snapshot(key)
        .map(|s| s.config_options)
        .unwrap_or_default();
    let mut changed = false;
    for req in requests {
        match req["subtype"].as_str() {
            Some("set_model") => {
                if let Some(m) = req["model"].as_str() {
                    upsert_config_option(
                        &mut opts,
                        ConfigOption {
                            id: "model".to_owned(),
                            category: "model".to_owned(),
                            label: "Model".to_owned(),
                            description: None,
                            control_type: None,
                            value: json!(m),
                            choices: Vec::new(),
                        },
                    );
                    changed = true;
                }
            }
            Some("set_permission_mode") => {
                if let Some(mode) = req["mode"].as_str() {
                    upsert_config_option(
                        &mut opts,
                        ConfigOption {
                            id: "permission_mode".to_owned(),
                            category: "permission".to_owned(),
                            label: "Permission Mode".to_owned(),
                            description: None,
                            control_type: None,
                            value: json!(mode),
                            choices: VALID_PERMISSION_MODES.iter().map(|m| json!(m)).collect(),
                        },
                    );
                    changed = true;
                }
            }
            Some("set_max_thinking_tokens") => {
                if let Some(budget) = req["max_thinking_tokens"].as_u64() {
                    upsert_config_option(
                        &mut opts,
                        ConfigOption {
                            id: "thinking_budget".to_owned(),
                            category: "thought_level".to_owned(),
                            label: "Thinking Budget".to_owned(),
                            description: None,
                            control_type: None,
                            value: json!(budget),
                            choices: Vec::new(),
                        },
                    );
                    changed = true;
                }
            }
            Some("apply_flag_settings") => {
                for (field, id) in [("effortLevel", "effort"), ("fastMode", "fast_mode"), ("ultracode", "ultracode")] {
                    let Some(value) = req["settings"].get(field) else { continue };
                    let Some(option) = opts.iter_mut().find(|option| option.id == id) else { continue };
                    match field {
                        "effortLevel" | "ultracode" => option.value = value.clone(),
                        "fastMode" => {
                            if let Some(fast) = value.as_bool() { option.value = json!(if fast { "on" } else { "off" }); }
                        }
                        _ => unreachable!(),
                    }
                    changed = true;
                }
            }
            _ => {}
        }
    }
    if changed {
        store.apply_delta(key, SessionDelta::ConfigUpdated { config_options: opts });
    }
}

fn default_local_config_dir(store: &SessionStore) -> Option<PathBuf> {
    if let Some(dir) = std::env::var_os("CLAUDE_CONFIG_DIR").filter(|v| !v.is_empty()) {
        return Some(PathBuf::from(dir));
    }
    if let Some(sync) = store.sync() {
        return Some(sync.home_dir().join(".claude"));
    }
    std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".claude"))
}

fn find_claude_binary() -> Option<String> {
    let path_var = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path_var) {
        let candidate = dir.join("claude");
        if candidate.is_file() {
            return candidate.to_str().map(str::to_owned);
        }
    }
    None
}

fn resolve_mime(att: &SessionAttachment) -> String {
    if let Some(m) = att.mime_type.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        return m.to_ascii_lowercase();
    }
    let probe = if !att.name.is_empty() { &att.name } else { &att.path };
    let ext = probe.rsplit('.').next().unwrap_or("").to_ascii_lowercase();
    match ext.as_str() {
        "jpg" | "jpeg" => "image/jpeg".to_owned(),
        "png" => "image/png".to_owned(),
        "gif" => "image/gif".to_owned(),
        "webp" => "image/webp".to_owned(),
        "pdf" => "application/pdf".to_owned(),
        _ if att.is_image => "image/png".to_owned(),
        _ => String::new(),
    }
}

fn is_supported_image_mime(mime: &str) -> bool {
    matches!(mime, "image/jpeg" | "image/png" | "image/gif" | "image/webp")
}

fn new_uuid_v4() -> String {
    let mut bytes = [0u8; 16];
    let filled = std::fs::File::open("/dev/urandom")
        .and_then(|mut f| std::io::Read::read_exact(&mut f, &mut bytes))
        .is_ok();
    if !filled {
        use sha2::{Digest, Sha256};
        let seq = UUID_SEQ.fetch_add(1, Ordering::Relaxed);
        let digest = Sha256::digest(format!("{}-{}-{}", now_ms(), std::process::id(), seq));
        bytes.copy_from_slice(&digest[..16]);
    }
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    format!(
        "{}-{}-{}-{}-{}",
        hex::encode(&bytes[0..4]),
        hex::encode(&bytes[4..6]),
        hex::encode(&bytes[6..8]),
        hex::encode(&bytes[8..10]),
        hex::encode(&bytes[10..16]),
    )
}

trait BadRequestIo {
    fn bad_request_io(err: std::io::Error) -> Self;
}
impl BadRequestIo for DriverError {
    fn bad_request_io(err: std::io::Error) -> Self {
        DriverError::bad_request(err.to_string())
    }
}

fn map_io_err(err: std::io::Error) -> DriverError {
    if err.kind() == std::io::ErrorKind::NotFound {
        DriverError::unavailable(err.to_string())
    } else if err.kind() == std::io::ErrorKind::InvalidInput {
        DriverError::conflict(err.to_string())
    } else {
        DriverError::internal(err.to_string())
    }
}

fn map_history_err(err: std::io::Error) -> DriverError {
    if err.kind() == std::io::ErrorKind::NotFound {
        DriverError::conflict(err.to_string())
    } else {
        DriverError::conflict(err.to_string())
    }
}

#[cfg(test)]
#[path = "claude_tests.rs"]
mod tests;
