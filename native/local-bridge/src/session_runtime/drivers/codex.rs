//! Codex ProviderDriver backed directly by the native Rust Codex stdio host.

use super::codex_projection::{
    build_codex_snapshot_with_store, extract_config_options, merge_config_options, project_owned_codex_frame,
    publish_codex_resume, project_codex_owner_exit,
};
use crate::{
    codex_attachment, codex_host,
    codex_stdio::{self, Codex},
    codex_turn_meta::RolloutPaths,
    permissions::codex as codex_perms,
    session_runtime::{
        driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
        store::SessionStore,
        types::{
            now_ms, ProviderId, RunPhase, RunState, SessionAttachment, SessionDelta, SessionKey,
            SessionSnapshot, SessionSummary,
        },
    },
};
use base64::Engine as _;
use serde_json::{json, Value};
use std::{
    collections::HashSet,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::time::Instant;

const INLINE_IMAGE_BUDGET_BYTES: usize = 4 * 1024 * 1024;
const MAX_INLINE_TEXT_BYTES: usize = 512 * 1024;

// Native app-server v2 Thread and Turn timestamps are Unix seconds, never ms.
use crate::session_runtime::native_history::{seconds as codex_timestamp_ms, NativeCursor};

#[cfg(test)]
type MockRpcFn = Arc<dyn Fn(&str, Value) -> Value + Send + Sync>;

#[derive(Clone)]
pub enum CodexSource {
    Direct(Codex),
    Hosted(codex_host::Host),
    #[cfg(test)]
    Mock(MockRpcFn, Option<RolloutPaths>),
}

pub struct CodexDriver {
    source: CodexSource,
    store: SessionStore,
    provider_defaults: Option<crate::session_runtime::provider_defaults::ProviderDefaultsStore>,
    auth_catalog: Option<crate::session_runtime::auth_catalog::AuthCatalog>,
    attached_generations: Arc<Mutex<HashSet<u64>>>,
    queue_refreshing: Arc<Mutex<HashSet<(SessionKey,u64)>>>,
    native_team: Option<(crate::services::mcp_team::TeamMcpState, std::net::SocketAddr)>,
}

impl CodexDriver {
    pub fn new(source: CodexSource, store: SessionStore) -> Self {
        let provider_defaults = store
            .sync()
            .map(|s| crate::session_runtime::provider_defaults::ProviderDefaultsStore::with_home_dir(s.home_dir().clone()));
        Self {
            source,
            store,
            provider_defaults,
            auth_catalog: None,
            attached_generations: Arc::new(Mutex::new(HashSet::new())),
            queue_refreshing: Arc::new(Mutex::new(HashSet::new())),
            native_team: None,
        }
    }

    pub(crate) fn with_provider_defaults(
        mut self,
        defaults: crate::session_runtime::provider_defaults::ProviderDefaultsStore,
    ) -> Self {
        self.provider_defaults = Some(defaults);
        self
    }

    pub(crate) fn with_auth_catalog(mut self, catalog: crate::session_runtime::auth_catalog::AuthCatalog) -> Self {
        self.auth_catalog = Some(catalog); self
    }

    pub(crate) fn with_native_team(mut self, team: Option<(crate::services::mcp_team::TeamMcpState, std::net::SocketAddr)>) -> Self {
        self.native_team = team;
        self
    }

    fn resolve_codex(&self, ctx: &DriverContext) -> Result<Codex, DriverError> {
        let codex = match &self.source {
            CodexSource::Direct(codex) => codex.clone(),
            CodexSource::Hosted(host) => host
                .resolve(ctx.codex_generation, ctx.runtime_selection(), &ctx.profile)
                .map_err(|err| {
                    if err.kind() == std::io::ErrorKind::InvalidInput {
                        DriverError::conflict(err.to_string())
                    } else {
                        DriverError::unavailable(err.to_string())
                    }
                })?,
            #[cfg(test)]
            CodexSource::Mock(_, _) => {
                return Err(DriverError::unavailable("Mock Codex does not expose stdio handle"));
            }
        };
        if codex.profile() != ctx.profile {
            return Err(DriverError::conflict("Codex runtime is bound to a different storage profile"));
        }
        self.ensure_event_bridge(&codex);
        Ok(codex)
    }

    fn stamp_owner(&self, codex: &Codex, snapshot: &mut SessionSnapshot) -> Result<Option<u64>, DriverError> {
        let CodexSource::Hosted(host) = &self.source else { return Ok(None); };
        let runtime = host.runtime_for_generation(codex.generation()).ok_or_else(|| DriverError::conflict("Codex binding changed before publication"))?;
        let previous = self.store.snapshot_or_empty(&snapshot.key);
        let known = &previous.native_ext["codexOwner"];
        if known["runtimeId"].as_str().is_some_and(|id| id != runtime) {
            return Err(DriverError::conflict("Codex session belongs to another runtime"));
        }
        if !snapshot.native_ext.is_object() { snapshot.native_ext = json!({}); }
        snapshot.native_ext["codexOwner"] = json!({"runtimeId":runtime,"generation":codex.generation()});
        if known["generation"].as_u64()==Some(codex.generation()) {
            if let Some(epoch)=known["accountEpoch"].as_u64() { snapshot.native_ext["codexOwner"]["accountEpoch"]=json!(epoch); }
        }
        // Preserve source/operation history only on the proven original
        // thread/runtime. The original epoch and generation remain unchanged;
        // this never renews a prepared worker or its phone authorization.
        if previous.native_ext["voiceWorker"].is_object() && known["runtimeId"].as_str()==Some(runtime.as_str()){
            snapshot.native_ext["voiceWorker"]=previous.native_ext["voiceWorker"].clone();
            if previous.native_ext["voiceOperation"].is_object(){
                snapshot.native_ext["voiceOperation"]=previous.native_ext["voiceOperation"].clone();
            }
        }
        Ok(Some(previous.revision))
    }
    fn session_context(&self, ctx: &DriverContext, key: &SessionKey, recover: bool) -> Result<DriverContext, DriverError> {
        let CodexSource::Hosted(host) = &self.source else { return Ok(ctx.clone()); };
        if key.profile != ctx.profile { return Err(DriverError::conflict("Codex storage profile changed")); }
        let owner = self.store.inspect_snapshot(key, |s| Some((s.native_ext["codexOwner"]["runtimeId"].as_str()?.to_owned(), s.native_ext["codexOwner"]["generation"].as_u64()?))).flatten();
        let mut scoped = ctx.clone();
        if let Some((runtime, previous)) = owner {
            if ctx.runtime_selection().is_some_and(|id| id != runtime) { return Err(DriverError::conflict("Codex session belongs to another runtime")); }
            scoped.instance_id = Some(runtime);
            if !recover { if ctx.codex_generation.is_some_and(|g| g != previous) { return Err(DriverError::conflict("Reopen the Codex session before dispatching")); } scoped.codex_generation = Some(previous); return Ok(scoped); }
        } else if !recover || (ctx.runtime_selection().is_none() && ctx.codex_generation.is_none()) { return Err(DriverError::conflict("Open the Codex session on its original runtime before dispatching")); }
        let native = self.resolve_codex(&scoped)?;
        scoped.codex_generation = Some(native.generation());
        scoped.instance_id = Some(host.runtime_for_generation(native.generation()).ok_or_else(|| DriverError::conflict("Codex runtime changed"))?);
        Ok(scoped)
    }

    fn rollout_paths(&self, ctx: &DriverContext) -> Option<RolloutPaths> {
        match &self.source {
            #[cfg(test)]
            CodexSource::Mock(_, rollout) => rollout.clone(),
            _ => self.resolve_codex(ctx).ok().and_then(|c| c.rollout_paths()),
        }
    }

    async fn rpc(
        &self,
        ctx: &DriverContext,
        method: &str,
        params: Value,
        limit: Duration,
    ) -> Result<Value, DriverError> {
        #[cfg(test)]
        if let CodexSource::Mock(handler, _) = &self.source {
            return Ok(handler(method, params));
        }
        let codex = self.resolve_codex(ctx)?;
        Ok(codex.dispatch(method.to_owned(), params, limit).await)
    }

    /// One event projector per native process, using its launch profile.
    fn ensure_event_bridge(&self, codex: &Codex) {
        let key = codex.generation();
        {
            let mut guard = self.attached_generations.lock().unwrap();
            if !guard.insert(key) {
                return;
            }
        }
        let Some(mut rx) = codex.subscribe_projector() else {
            self.attached_generations.lock().unwrap().remove(&key);
            return;
        };
        let requests = codex.native_requests();
        let store = self.store.clone();
        let profile = codex.profile().to_owned();
        let runtime = match &self.source { CodexSource::Hosted(host) => host.runtime_for_generation(key), _ => None };
        let hosted = matches!(&self.source, CodexSource::Hosted(_));
        let native_host = match &self.source { CodexSource::Hosted(host) => Some(host.clone()), _ => None };
        let metered_rollout_paths = codex.rollout_paths();
        let mut metered_usage = runtime.as_deref().zip(metered_rollout_paths.as_ref()).and_then(|(runtime, rollout)| {
            if !crate::services::storage::shared_profile(&profile) { return None; }
            let android = crate::bootstrap::android()?;
            let expected = android.files_dir.join("agent-data").join("profiles").join(&profile).join("codex");
            if rollout.host != expected { return None; }
            usage_capture::Capture::new(crate::bootstrap::usage_statistics_no_backup()?, &expected,
                profile.clone(), runtime.to_owned(), key, store.bridge_epoch())
        });
        let attached = self.attached_generations.clone();
        let auth_catalog = self.auth_catalog.clone();
        let queue_refreshing=self.queue_refreshing.clone();let native=codex.clone();
        tokio::spawn(async move {
            while let Some(event) = rx.recv().await {
                let frame = match event {
                    crate::session_runtime::native_projection::NativeProjectionEvent::Frame(frame) => frame,
                    crate::session_runtime::native_projection::NativeProjectionEvent::Exited(reason) => {
                        if !hosted || runtime.is_some() {
                            project_codex_owner_exit(&store, &profile, runtime.as_deref().map(|id| (id, key)), &reason);
                        }
                        break;
                    }
                };
                {
                            let frame = frame.as_ref();
                            let data = frame.get("data").unwrap_or(&frame["payload"]);
                            if data["method"] == "account/updated" {
                                if let Some(capture) = metered_usage.as_mut() { capture.invalidate(); }
                                if let Some(runtime)=runtime.as_deref(){store.invalidate_voice_worker_account(&profile,runtime);}
                            }
                            if matches!(data["method"].as_str(),Some("account/updated"|"account/login/completed")) {
                                let owned = !hosted || native_host.as_ref().and_then(|host| host.runtime_for_generation(key)).as_deref() == runtime.as_deref() && runtime.is_some();
                                if owned {
                                    if let Some(catalog) = auth_catalog.as_ref() {
                                        commands::quota::project_account_change(catalog,&native,runtime.as_deref(),&frame).await;
                                    }
                                }
                            }
                            if data["method"] == "account/rateLimits/updated" {
                                let owned = !hosted || native_host.as_ref().and_then(|host| host.runtime_for_generation(key)).as_deref() == runtime.as_deref() && runtime.is_some();
                                if owned {
                                    if let Some(catalog) = auth_catalog.as_ref() {
                                        commands::quota::project_notification(catalog, &native, runtime.as_deref(), &frame).await;
                                    }
                                }
                                continue;
                            }
                            if hosted {
                                let Some(thread) = data["params"]["threadId"].as_str().or_else(|| data["params"]["thread"]["id"].as_str()) else { continue; };
                                let Ok(session) = SessionKey::validated(&profile, ProviderId::Codex, thread) else { continue; };
                                if !store.inspect_snapshot(&session, |snapshot| {
                                    let owner = &snapshot.native_ext["codexOwner"];
                                    runtime.as_deref().is_some() && owner["runtimeId"].as_str() == runtime.as_deref() && owner["generation"].as_u64() == Some(key)
                                }).unwrap_or(false) { continue; }
                            }
                            project_owned_codex_frame(&store, &profile, &requests, &frame, runtime.as_deref().map(|id| (id, key))).await;
                            if usage_capture::Capture::relevant(data) {
                                if let Some(mut capture) = metered_usage.take() {
                                    let frame = data.clone();
                                    let observed_at = now_ms();
                                    let certifier = native_host.clone().zip(runtime.clone());
                                    let rollout = data["params"]["threadId"].as_str().and_then(|thread| {
                                        let key = SessionKey::validated(&profile, ProviderId::Codex, thread).ok()?;
                                        let path = store.inspect_snapshot(&key, |snap| {
                                            let native = &snap.native_ext["thread"];
                                            (native["id"].as_str() == Some(thread))
                                                .then(|| native["path"].as_str().map(std::path::PathBuf::from)).flatten()
                                        }).flatten()?;
                                        Some((metered_rollout_paths.clone()?, path))
                                    });
                                    metered_usage = tokio::task::spawn_blocking(move || {
                                        let still_owned = certifier.as_ref().is_some_and(|(host, runtime)|
                                            host.runtime_for_generation(key).as_deref() == Some(runtime.as_str()));
                                        if !still_owned { capture.invalidate(); } else {
                                            capture.recover_turn_model(&frame, rollout.as_ref().map(|(paths, path)| (paths, path.as_path())));
                                            let _ = capture.accept(&frame, observed_at);
                                        }
                                        capture
                                    }).await.ok();
                                }
                            }
                            if data["method"]=="thread/queue/changed" {
                                if let Some(id)=data["params"]["threadId"].as_str(){if let Ok(session)=SessionKey::validated(&profile,ProviderId::Codex,id){
                                    queue::schedule(native.clone(),store.clone(),session,runtime.clone(),queue_refreshing.clone());
                                }}
                            }
                }
            }
            // A process may retire between resolving its generation and
            // registering the projector. This is not a normal socket disconnect.
            if !native.is_running_fast() && (!hosted || runtime.is_some()) {
                project_codex_owner_exit(&store, &profile, runtime.as_deref().map(|id|(id,key)),
                    "Codex app-server disconnected");
            }
            attached.lock().unwrap().remove(&key);
        });
    }
}

#[path = "codex_token_receipt.rs"]
mod token_receipt;
#[path = "codex_usage_capture.rs"]
mod usage_capture;

#[path = "codex_commands.rs"]
mod commands;
#[path = "codex_side_question.rs"]
mod side_question;
#[path="codex_queue.rs"]
mod queue;
#[path = "codex_team.rs"]
mod team;
#[path = "codex_history.rs"]
mod history;
#[path = "codex_cold_history.rs"]
mod cold_history;
#[path = "codex_inventory.rs"]
mod inventory;

fn resolve_codex_native_action(
    action: &str,
    thread_id: &str,
    params: Value,
) -> Result<(&'static str, Value, Duration), DriverError> {
    let mut obj = params.as_object().cloned().unwrap_or_default();
    let short = Duration::from_secs(30);
    let long = Duration::from_secs(60);

    match action {
        "account/read" | "account.read" | "account_read" => {
            obj.entry("refreshToken".to_owned())
                .or_insert_with(|| json!(false));
            Ok(("account/read", Value::Object(obj), short))
        }
        "account/login/start" | "account.login.start" | "login_start" => {
            if !obj.contains_key("type") {
                let device = obj
                    .remove("deviceCode")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false);
                obj.insert(
                    "type".to_owned(),
                    json!(if device {
                        "chatgptDeviceCode"
                    } else {
                        "chatgpt"
                    }),
                );
            }
            Ok(("account/login/start", Value::Object(obj), long))
        }
        "account/login/cancel" | "account.login.cancel" | "login_cancel" => {
            Ok(("account/login/cancel", Value::Object(obj), short))
        }
        "account/logout" | "account.logout" | "logout" => {
            Ok(("account/logout", Value::Object(obj), short))
        }
        "account/rateLimits/read" | "account.rateLimits.read" | "rate_limits" => {
            Ok(("account/rateLimits/read", Value::Object(obj), short))
        }
        "model/list" | "model.list" | "models" => {
            obj.entry("limit".to_owned()).or_insert_with(|| json!(100));
            Ok(("model/list", Value::Object(obj), short))
        }
        "collaborationMode/list" | "collaboration_modes" => {
            Ok(("collaborationMode/list", Value::Object(obj), short))
        }
        "thread/queue/add" | "queue_add" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/queue/add", Value::Object(obj), short))
        }
        "thread/queue/list" | "queue_list" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/queue/list", Value::Object(obj), short))
        }
        "thread/queue/start" | "queue_start" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/queue/start", Value::Object(obj), short))
        }
        "thread/queue/delete" | "queue_delete" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/queue/delete", Value::Object(obj), short))
        }
        "review/start" | "review_start" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            if !obj.contains_key("target") {
                let target = match obj
                    .remove("instructions")
                    .and_then(|v| v.as_str().map(str::to_owned))
                    .filter(|s| !s.trim().is_empty())
                {
                    Some(inst) => json!({ "type": "custom", "instructions": inst }),
                    None => json!({ "type": "uncommittedChanges" }),
                };
                obj.insert("target".to_owned(), target);
            }
            Ok(("review/start", Value::Object(obj), long))
        }
        "config/read" => Ok(("config/read", Value::Object(obj), Duration::from_secs(30))),
        "configRequirements/read" => Ok(("configRequirements/read", Value::Object(obj), Duration::from_secs(30))),
        "config/batchWrite" => Ok(("config/batchWrite", Value::Object(obj), Duration::from_secs(60))),
        "config/mcpServer/reload" => Ok(("config/mcpServer/reload", Value::Object(obj), Duration::from_secs(60))),
        "experimentalFeature/list" => Ok(("experimentalFeature/list", Value::Object(obj), Duration::from_secs(30))),
        "memory/status" => Ok(("memory/status", Value::Object(obj), Duration::from_secs(30))),
        "skills/config/write" => Ok(("skills/config/write", Value::Object(obj), Duration::from_secs(60))),
        "plugin/installed" => Ok(("plugin/installed", Value::Object(obj), Duration::from_secs(90))),
        "plugin/list" => Ok(("plugin/list", Value::Object(obj), Duration::from_secs(90))),
        "plugin/read" => Ok(("plugin/read", Value::Object(obj), Duration::from_secs(90))),
        "plugin/install" => Ok(("plugin/install", Value::Object(obj), Duration::from_secs(300))),
        "plugin/uninstall" => Ok(("plugin/uninstall", Value::Object(obj), Duration::from_secs(300))),
        "marketplace/add" => Ok(("marketplace/add", Value::Object(obj), Duration::from_secs(300))),
        "marketplace/upgrade" => Ok(("marketplace/upgrade", Value::Object(obj), Duration::from_secs(300))),
        "marketplace/remove" => Ok(("marketplace/remove", Value::Object(obj), Duration::from_secs(300))),
        "hooks/list" | "hooks_list" => {
            normalize_cwds(&mut obj);
            Ok(("hooks/list", Value::Object(obj), short))
        }
        "thread/goal/dispatch" => {
            let arg = obj.get("argument").and_then(Value::as_str).unwrap_or("").trim();
            let force_objective = obj.get("forceObjective").and_then(Value::as_bool).unwrap_or(false);
            let mut budget = match obj.get("tokenBudget").filter(|value| !value.is_null()) {
                Some(value) => Some(value.as_i64().filter(|num| *num > 0)
                    .ok_or_else(|| DriverError::bad_request("Goal budget must be a positive integer"))?),
                None => None,
            };
            let lower = arg.to_ascii_lowercase();
            let mut native = serde_json::Map::new();
            native.insert("threadId".to_owned(), json!(thread_id));
            if !force_objective && (lower.is_empty() || lower == "status") {
                return Ok(("thread/goal/get", Value::Object(native), short));
            }
            native.insert("origin".to_owned(), json!("user"));
            if !force_objective && lower == "clear" {
                return Ok(("thread/goal/clear", Value::Object(native), short));
            }
            if !force_objective && lower == "pause" {
                native.insert("status".to_owned(), json!("paused"));
            } else if !force_objective && lower == "resume" {
                native.insert("status".to_owned(), json!("active"));
            } else if !force_objective && lower.split_whitespace().next() == Some("budget") {
                budget = Some(arg.get("budget".len()..).and_then(|value| value.trim().parse::<i64>().ok())
                    .filter(|num| *num > 0)
                    .ok_or_else(|| DriverError::bad_request("Goal budget must be a positive integer"))?);
            } else {
                if arg.is_empty() { return Err(DriverError::bad_request("Goal objective is empty")); }
                native.insert("objective".to_owned(), json!(arg));
                native.insert("status".to_owned(), json!("active"));
            }
            if let Some(value) = budget {
                native.insert("tokenBudget".to_owned(), json!(value));
            }
            Ok(("thread/goal/set", Value::Object(native), short))
        }
        "thread/goal/get" | "goal_get" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/goal/get", Value::Object(obj), short))
        }
        "thread/goal/set" | "goal_set" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            obj.entry("origin".to_owned())
                .or_insert_with(|| json!("user"));
            Ok(("thread/goal/set", Value::Object(obj), short))
        }
        "thread/goal/clear" | "goal_clear" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            obj.entry("origin".to_owned())
                .or_insert_with(|| json!("user"));
            Ok(("thread/goal/clear", Value::Object(obj), short))
        }
        "thread/memory/read" | "memory_read" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/memory/read", Value::Object(obj), short))
        }
        "mcpServer/oauth/login" | "mcp_oauth_login" => {
            if !obj.contains_key("name") {
                return Err(DriverError::bad_request(
                    "mcpServer/oauth/login requires 'name'",
                ));
            }
            Ok(("mcpServer/oauth/login", Value::Object(obj), long))
        }
        "mcpServerStatus/list" | "mcp_status" => {
            obj.entry("detail".to_owned())
                .or_insert_with(|| json!("toolsAndAuthOnly"));
            Ok(("mcpServerStatus/list", Value::Object(obj), long))
        }
        "skills/list" | "skills_list" => {
            normalize_cwds(&mut obj);
            Ok(("skills/list", Value::Object(obj), short))
        }
        "turn/steer" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("turn/steer", Value::Object(obj), short))
        }
        "thread/read" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/read", Value::Object(obj), short))
        }
        _ => Err(DriverError::not_implemented(format!(
            "Codex native action '{action}' is not supported"
        ))),
    }
}

fn normalize_cwds(obj: &mut serde_json::Map<String, Value>) {
    if !obj.contains_key("cwds") {
        if let Some(cwd) = obj
            .remove("cwd")
            .and_then(|v| v.as_str().map(str::to_owned))
            .filter(|s| !s.is_empty())
        {
            obj.insert("cwds".to_owned(), json!([cwd]));
        }
    }
}

/// The app-server Model.id identifies a preset; Model.model is its wire slug.
fn codex_model_slug(model: &Value) -> Option<&str> {
    model["model"].as_str().filter(|s| !s.is_empty())
        .or_else(|| model["id"].as_str().filter(|s| !s.is_empty()))
}

fn normalize_codex_config_patch(patch: &Value) -> Result<Value, DriverError> {
    let Some(src) = patch.as_object() else {
        return Err(DriverError::bad_request(
            "Config patch must be a JSON object",
        ));
    };
    let mut out = src.clone();

    if let Some(mode) = out
        .remove("permissionMode")
        .or_else(|| out.remove("mode"))
        .and_then(|v| v.as_str().map(str::to_owned))
        .filter(|s| !s.is_empty())
    {
        let model = out.get("model").and_then(Value::as_str).map(str::to_owned);
        let effort = out
            .get("effort")
            .or_else(|| out.get("reasoningEffort"))
            .and_then(Value::as_str)
            .map(str::to_owned);
        let plan_mode = out
            .remove("planMode")
            .and_then(|v| v.as_bool())
            .unwrap_or(false);
        let built = codex_perms::build_params(
            &mode,
            true,
            model.as_deref(),
            effort.as_deref(),
            plan_mode,
        )
        .map_err(DriverError::bad_request)?;
        if let Some(p) = built["params"].as_object() {
            for (k, v) in p {
                out.insert(k.clone(), v.clone());
            }
        }
        if !built["collaborationMode"].is_null() && !out.contains_key("collaborationMode") {
            out.insert("collaborationMode".to_owned(), built["collaborationMode"].clone());
        }
    } else if let Some(plan_mode) = out.remove("planMode").and_then(|v| v.as_bool()) {
        let model = out.get("model").and_then(Value::as_str);
        let effort = out
            .get("effort")
            .or_else(|| out.get("reasoningEffort"))
            .and_then(Value::as_str);
        let collab = codex_perms::build_collaboration_mode(model, effort, plan_mode);
        if !collab.is_null() && !out.contains_key("collaborationMode") {
            out.insert("collaborationMode".to_owned(), collab);
        }
    }

    if let Some(sandbox_mode) = out
        .remove("sandboxMode")
        .and_then(|v| v.as_str().map(str::to_owned))
        .filter(|s| !s.is_empty())
    {
        let normalized_mode = match sandbox_mode.as_str() {
            "read-only" | "readOnly" => "read-only",
            "danger-full-access" | "dangerFullAccess" | "full" => "full",
            "workspace-write" | "workspaceWrite" | "auto" => "auto",
            other => {
                return Err(DriverError::bad_request(format!(
                    "Unknown Codex sandboxMode: {other}"
                )));
            }
        };
        if !out.contains_key("sandboxPolicy") {
            out.insert(
                "sandboxPolicy".to_owned(),
                codex_perms::sandbox_policy(normalized_mode),
            );
        }
    }

    if let Some(approval) = out.get("approvalPolicy").and_then(Value::as_str) {
        if !matches!(
            approval,
            "untrusted" | "on-request" | "never" | "on-failure"
        ) {
            return Err(DriverError::bad_request(format!(
                "Unknown Codex approvalPolicy: {approval}"
            )));
        }
    }

    Ok(Value::Object(out))
}

fn apply_permission_overrides(params: &mut Value, for_turn: bool) -> Result<(), DriverError> {
    let Some(out) = params.as_object_mut() else { return Ok(()); };
    let mode = out.remove("permissionMode").or_else(|| if for_turn { out.remove("mode") } else { None });
    let plan = out.remove("planMode");
    if let Some(plan) = plan.as_ref() {
        if !for_turn || !plan.is_boolean() { return Err(DriverError::bad_request("Codex planMode is a boolean turn option")); }
    }
    if mode.is_some() || plan.is_some() {
        let mode = match mode.as_ref() {
            Some(value) => value.as_str().filter(|m| !m.is_empty()).ok_or_else(|| DriverError::bad_request("Codex permissionMode must be a nonempty string"))?,
            None => "inherit",
        };
        let model = out.get("model").and_then(Value::as_str);
        let effort = out.get("effort").or_else(|| out.get("reasoningEffort")).and_then(Value::as_str);
        let built = codex_perms::build_params(mode, for_turn, model, effort, plan.as_ref().and_then(Value::as_bool).unwrap_or(false)).map_err(DriverError::bad_request)?;
        if let Some(native) = built["params"].as_object() {
            // Native named profile and legacy sandbox are mutually exclusive.
            if native.contains_key("permissions") { out.remove("sandbox"); out.remove("sandboxPolicy"); out.remove("sandboxMode"); }
            else if native.contains_key("sandbox") || native.contains_key("sandboxPolicy") { out.remove("permissions"); out.remove("sandboxMode"); }
            for (field,value) in native { out.insert(field.clone(),value.clone()); }
        }
        // Prior Android behavior only replaced collaboration mode for an explicit
        // plan/default choice, never merely because permissions were changed.
        if plan.is_some() {
            if built["collaborationMode"].is_null() { return Err(DriverError::bad_request("Codex plan/default choice requires a confirmed model")); }
            out.insert("collaborationMode".to_owned(),built["collaborationMode"].clone());
        }
    }
    if for_turn && params.get("sandboxMode").is_some() { *params = normalize_codex_config_patch(params)?; }
    Ok(())
}

async fn build_codex_turn_inputs(
    input: &Value,
    attachments: &[SessionAttachment],
    params: &Value,
    rollout: Option<RolloutPaths>,
) -> Result<Vec<Value>, DriverError> {
    let mut items = Vec::new();
    let mut notes = Vec::new();

    if let Some(arr) = input.as_array() {
        items.extend(arr.iter().cloned());
    } else if let Some(text) = input.as_str() {
        if !text.trim().is_empty() {
            items.push(json!({ "type": "text", "text": text }));
        }
    } else if let Some(obj) = input.as_object() {
        if let Some(text) = obj.get("text").and_then(Value::as_str).filter(|s| !s.trim().is_empty()) {
            items.push(json!({ "type": "text", "text": text }));
        }
    } else if input.is_null() {
        if let Some(arr) = params.get("input").and_then(Value::as_array) {
            items.extend(arr.iter().cloned());
        }
    }

    let mut inline_used = 0usize;
    for att in attachments {
        append_codex_attachment(att, &rollout, &mut inline_used, &mut items, &mut notes).await?;
    }

    if !notes.is_empty() {
        let raw_notes = notes.join("\n\n").replace("</antigem-expansion>", "</antigem-expansion\u{2060}>");
        let joined = format!("<antigem-expansion command=\"\">\n{raw_notes}\n</antigem-expansion>");
        if let Some(first_text) = items
            .iter_mut()
            .find(|item| item["type"].as_str() == Some("text") && item["text"].is_string())
        {
            let existing = first_text["text"].as_str().unwrap_or("");
            first_text["text"] = json!(format!("{existing}\n\n{joined}"));
        } else {
            items.insert(0, json!({ "type": "text", "text": joined }));
        }
    }

    Ok(items)
}

async fn append_codex_attachment(
    att: &SessionAttachment,
    rollout: &Option<RolloutPaths>,
    inline_used: &mut usize,
    items: &mut Vec<Value>,
    notes: &mut Vec<String>,
) -> Result<(), DriverError> {
    let b64 = att.base64.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let name = if att.name.is_empty() {
        att.path
            .rsplit(['/', '\\'])
            .next()
            .filter(|s| !s.is_empty())
            .unwrap_or("attachment")
            .to_owned()
    } else {
        att.name.clone()
    };
    let mime = att.mime_type.as_deref().unwrap_or("");
    let is_image = att.is_image || mime.starts_with("image/");
    let is_audio = mime.starts_with("audio/") ||
        ((mime.is_empty() || mime == "application/octet-stream") && att.is_audio);
    // Use the actual shared audio file directly; its optional inline copy
    // need not be saved a second time in CODEX_HOME.
    if att.reference && is_audio && att.path.starts_with('/') {
        items.push(json!({ "type": "localAudio", "path": att.path }));
        return Ok(());
    }
    if att.reference && b64.is_none() && !att.path.is_empty() && !is_audio {
        return Ok(());
    }

    let Some(raw_b64) = b64 else {
        if is_audio && att.path.starts_with('/') {
            items.push(json!({ "type": "localAudio", "path": att.path }));
            return Ok(());
        }
        if let Some(url) = att.url.as_deref().filter(|s| !s.is_empty()) {
            if is_image {
                items.push(json!({ "type": "image", "url": url }));
            } else if is_audio && url.starts_with("data:audio/") {
                items.push(json!({ "type": "audio", "url": url }));
            } else {
                notes.push(format!("Attached file: {url}"));
            }
            return Ok(());
        }
        if att.path.starts_with('/') {
            if is_image {
                items.push(json!({ "type": "localImage", "path": att.path }));
            } else {
                notes.push(format!("Attached file: {}", att.path));
            }
        }
        return Ok(());
    };

    let clean_b64 = raw_b64
        .split_once(";base64,")
        .map(|(_, data)| data)
        .unwrap_or(raw_b64);

    if is_image && clean_b64.len() <= INLINE_IMAGE_BUDGET_BYTES.saturating_sub(*inline_used) {
        let img_mime = if mime.is_empty() { "image/png" } else { mime };
        let url = format!("data:{img_mime};base64,{clean_b64}");
        *inline_used = inline_used.saturating_add(url.len());
        items.push(json!({ "type": "image", "url": url }));
        return Ok(());
    }

    let bytes = base64::engine::general_purpose::STANDARD
        .decode(clean_b64.as_bytes())
        .map_err(|_| DriverError::bad_request(format!("Invalid base64 in attachment '{name}'")))?;

    if !is_image && !is_audio && bytes.len() <= MAX_INLINE_TEXT_BYTES && !bytes.contains(&0) {
        if let Ok(text) = std::str::from_utf8(&bytes) {
            let body = format!("Attached file: {name}\n{text}").replace("</antigem-expansion>", "</antigem-expansion\u{2060}>");
            items.push(json!({
                "type": "text",
                "text": format!("<antigem-expansion command=\"\">\n{body}\n</antigem-expansion>")
            }));
            return Ok(());
        }
    }

    if let Some(home) = rollout.clone() {
        let save_name = name.clone();
        let saved = tokio::task::spawn_blocking(move || codex_attachment::save(&home, &save_name, &bytes))
            .await
            .map_err(|e| DriverError::internal(e.to_string()))?
            .map_err(|e| DriverError::internal(format!("Failed to save Codex attachment: {e}")))?;
        let path_str = saved.to_string_lossy().into_owned();
        if is_image {
            items.push(json!({ "type": "localImage", "path": path_str }));
        } else if is_audio {
            items.push(json!({ "type": "localAudio", "path": path_str }));
        } else {
            notes.push(format!("Attached file `{name}` (saved at {path_str})"));
        }
    } else if is_image {
        let img_mime = if mime.is_empty() { "image/png" } else { mime };
        items.push(json!({ "type": "image", "url": format!("data:{img_mime};base64,{clean_b64}") }));
    } else if is_audio && mime.starts_with("audio/") {
        items.push(json!({ "type": "audio", "url": format!("data:{mime};base64,{clean_b64}") }));
    } else if is_audio && raw_b64.starts_with("data:audio/") {
        items.push(json!({ "type": "audio", "url": raw_b64 }));
    } else {
        notes.push(format!("Attached file `{name}`"));
    }
    Ok(())
}

fn is_method_not_found(reply: &Value) -> bool {
    let code = reply["code"]
        .as_i64()
        .or_else(|| reply["errorCode"].as_i64());
    if code == Some(-32601) {
        return true;
    }
    let msg = reply["error"].as_str().unwrap_or("").to_ascii_lowercase();
    msg.contains("method not found") || msg.contains("unknown method") || msg.contains("-32601")
}

pub(super) fn native_start_settings(result:&Value)->Value{
    let mut selected=serde_json::Map::new();for field in ["approvalPolicy","sandbox","activePermissionProfile","collaborationMode","model","effort","reasoningEffort","serviceTier"]{
        if let Some(value)=result.get(field).filter(|v|!v.is_null()||matches!(field,"effort"|"reasoningEffort")){selected.insert(field.to_owned(),value.clone());}
    }
    if !selected.contains_key("sandbox"){if let Some(value)=result.get("sandboxPolicy").filter(|v|!v.is_null()){selected.insert("sandbox".into(),value.clone());}}
    Value::Object(selected)
}
// Native result is the only source of Goal state. A malformed success receipt
// is unconfirmed, never an empty goal or grounds to retry a mutation.
fn goal_unconfirmed(message: impl Into<String>) -> DriverError {
    let mut error = DriverError::internal(message);
    error.outcome = Some("unknown");
    error
}

fn validate_codex_goal(result: &Value, thread_id: &str, may_be_absent: bool) -> Result<(), DriverError> {
    let goal = result.get("goal").ok_or_else(|| goal_unconfirmed("Missing native Codex goal receipt"))?;
    if goal.is_null() && may_be_absent { return Ok(()); }
    let valid_budget = goal.get("tokenBudget").is_some_and(|v| v.is_null() || v.as_i64().is_some_and(|n| n > 0));
    if goal["threadId"].as_str() != Some(thread_id)
        || !goal["objective"].as_str().is_some_and(|s| !s.trim().is_empty())
        || !goal["status"].as_str().is_some_and(|s| !s.is_empty())
        || !valid_budget
        || !goal["tokensUsed"].as_i64().is_some_and(|n| n >= 0)
        || !goal["timeUsedSeconds"].as_i64().is_some_and(|n| n >= 0)
    {
        return Err(goal_unconfirmed("Invalid or mismatched native Codex goal receipt"));
    }
    Ok(())
}

async fn dispatch_native_goal<F, Fut>(
    method: &str, params: Value, thread_id: &str, mut rpc: F,
) -> Result<Value, DriverError>
where
    F: FnMut(&'static str, Value) -> Fut,
    Fut: std::future::Future<Output = Result<Value, DriverError>>,
{
    let native_method = match method {
        "thread/goal/get" => "thread/goal/get",
        "thread/goal/set" => "thread/goal/set",
        "thread/goal/clear" => "thread/goal/clear",
        _ => return Err(DriverError::bad_request("Unsupported Codex goal operation")),
    };
    let mut reply = rpc(native_method, params).await?;
    let result = extract_rpc_result(&reply)?;
    if native_method == "thread/goal/clear" {
        let cleared = result.get("cleared").and_then(Value::as_bool)
            .ok_or_else(|| goal_unconfirmed("Invalid native Codex clear receipt"))?;
        // A clear may have taken effect even if observation fails. Preserve the
        // native error and mark unknown; do not submit a second clear.
        let observed = rpc("thread/goal/get", json!({"threadId": thread_id})).await
            .map_err(|err| goal_unconfirmed(err.message))?;
        let current = extract_rpc_result(&observed).map_err(|err| goal_unconfirmed(err.message))?;
        validate_codex_goal(current, thread_id, true)?;
        if current["goal"] != Value::Null {
            return Err(goal_unconfirmed("Native Codex goal still exists after clear"));
        }
        reply["result"]["cleared"] = json!(cleared);
        reply["result"]["goal"] = Value::Null;
    } else {
        validate_codex_goal(result, thread_id, native_method == "thread/goal/get")?;
    }
    Ok(reply)
}

fn extract_rpc_result(reply: &Value) -> Result<&Value, DriverError> {
    if reply["success"] == true {
        Ok(&reply["result"])
    } else {
        let mut error = DriverError::internal(reply["error"].as_str().unwrap_or("Codex RPC failed"));
        error.outcome = match reply["outcome"].as_str() {
            Some("notDispatched") => Some("notDispatched"),
            Some("notSupported") => Some("notSupported"),
            Some("unknown") => Some("unknown"),
            _ => None,
        };
        Err(error)
    }
}

#[path="codex_defaults.rs"]
mod defaults;

#[cfg(test)]
#[path = "codex_tests.rs"]
mod tests;

#[cfg(test)]
#[test]
fn native_goal_dispatch_preserves_status_budget_and_literal_objectives() {
    for (argument, forced, budget, method, expected) in [
        ("status", false, None, "thread/goal/get", json!({"threadId":"thread"})),
        ("pause", false, None, "thread/goal/set", json!({"threadId":"thread","origin":"user","status":"paused"})),
        ("resume", false, Some(9), "thread/goal/set", json!({"threadId":"thread","origin":"user","status":"active","tokenBudget":9})),
        ("budget 31", false, None, "thread/goal/set", json!({"threadId":"thread","origin":"user","tokenBudget":31})),
        ("pause", true, Some(21), "thread/goal/set", json!({"threadId":"thread","origin":"user","objective":"pause","status":"active","tokenBudget":21})),
        ("clear", false, None, "thread/goal/clear", json!({"threadId":"thread","origin":"user"})),
    ] {
        let (actual, params, _) = resolve_codex_native_action("thread/goal/dispatch", "thread",
            json!({"argument":argument,"forceObjective":forced,"tokenBudget":budget})).unwrap();
        assert_eq!(actual, method);
        assert_eq!(params, expected);
    }
    for arg in ["budget 0", "budget -1", "budget 3 extra"] {
        assert!(resolve_codex_native_action("thread/goal/dispatch", "thread", json!({"argument":arg})).is_err());
    }
    assert!(resolve_codex_native_action("thread/goal/dispatch", "thread", json!({"argument":"","forceObjective":true})).is_err());
}
