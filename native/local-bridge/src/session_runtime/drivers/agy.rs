//! Native AGY Hub ProviderDriver using real framed gRPC-Web JSON RPCs
//! (`application/grpc-web+json`) and dynamic rotating `x-ag<12>_9qx` headers.

#[path = "agy_actions.rs"]
mod actions;
#[path = "agy_config.rs"]
mod config;
#[path = "agy_interactions.rs"]
mod interactions;
#[path = "agy_execution.rs"]
mod execution;
#[path = "agy_legacy.rs"]
mod legacy;
#[path = "agy_projection.rs"]
mod projection;
#[path = "agy_tool_projection.rs"]
mod tool_projection;
#[path = "agy_deliverables.rs"]
mod deliverables;
#[path = "agy_session.rs"]
mod session;
#[path = "agy_cloud_session.rs"]
mod cloud_session;
#[path = "agy_summary.rs"]
mod summary;
#[path = "agy_recovery.rs"]
mod recovery;
#[path = "agy_queue.rs"]
mod queue;
#[path = "agy_quota_refresh.rs"]
mod quota_refresh;

#[cfg(test)]
#[path = "agy_tests.rs"]
mod tests;
#[cfg(test)]
#[path = "agy_file_edits_tests.rs"]
mod file_edits_tests;
#[cfg(test)]
#[path = "agy_deliverables_tests.rs"]
mod deliverables_tests;

use super::stream_pump::{ReconnectPolicy, spawn_grpc_web_stream_pump, stop_keyed_stream};
use crate::{
    agy_hub_host, agy_hub_rpc,
    session_runtime::{
        driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
        store::SessionStore,
        types::{
            ConfigOption, ProviderId, RunPhase, RunState, SessionAttachment, SessionDelta,
            SessionKey, SessionSnapshot, SessionSummary,
        },
    },
};
use config::SessionCascadeConfig;
use interactions::{
    ApprovalDispatch, build_approval_dispatch, build_send_message_request,
    build_start_cascade_request, extract_annotations_patch, generate_uuid,
    resolve_native_compact_item, rfc3339_now,
};
use projection::{project_agy_event_inner, project_summaries, snapshot_from_steps_with_store};
use reqwest::header::HeaderName;
use serde_json::{Map, Value, json};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::watch;

const DEFAULT_RPC_TIMEOUT: Duration = Duration::from_secs(30);
const STREAM_FIRST_FRAME_TIMEOUT: Duration = Duration::from_secs(10);

/// Resolved live AGY Hub connection target with dynamic rotating framed header.
#[derive(Clone, Debug)]
pub struct AgyHubTarget {
    pub base_url: String,
    pub csrf: String,
    pub framed_header: HeaderName,
    pub profile: String,
    pub runtime_binding: Option<(String, u64)>,
}

/// Pluggable live Hub endpoint resolver (injected by `main.rs` or tests).
pub trait AgyHubResolver: Send + Sync {
    fn resolve<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: &'a Value,
    ) -> BoxFuture<'a, Result<AgyHubTarget, DriverError>>;
}

fn target_from_live(ep: agy_hub_host::LiveHubEndpoint) -> AgyHubTarget {
    AgyHubTarget {
        base_url: ep.base_url,
        csrf: ep.csrf,
        framed_header: ep.framed_header,
        profile: ep.profile,
        runtime_binding: Some((ep.runtime_id, ep.generation)),
    }
}

/// Resolves connection credentials from the Hub instances owned by this process.
pub struct DefaultAgyHubResolver;

impl AgyHubResolver for DefaultAgyHubResolver {
    fn resolve<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: &'a Value,
    ) -> BoxFuture<'a, Result<AgyHubTarget, DriverError>> {
        Box::pin(async move {
            let param_runtime = params["runtimeId"].as_str().filter(|s| !s.is_empty());
            if param_runtime.zip(ctx.runtime_id.as_deref()).is_some_and(|(a,b)| a != b) {
                return Err(DriverError::conflict("Conflicting AGY runtime intent"));
            }
            let runtime_id = param_runtime.or(ctx.runtime_selection());
            let generation = params["generation"].as_u64();
            agy_hub_host::live_endpoint(runtime_id, generation, Some(&ctx.profile))
                .await
                .map(target_from_live)
                .ok_or_else(|| {
                    DriverError::unavailable(
                        "AGY Hub is not ready or its CSRF/framed header is unavailable",
                    )
                })
        })
    }
}

pub struct AgyDriver {
    store: SessionStore,
    resolver: Arc<dyn AgyHubResolver>,
    active_streams: Arc<Mutex<HashMap<SessionKey, watch::Sender<bool>>>>,
    session_configs: Arc<Mutex<HashMap<SessionKey, SessionCascadeConfig>>>,
    cached_annotations: Arc<Mutex<HashMap<SessionKey, Value>>>,
    auth_catalog: Option<crate::session_runtime::auth_catalog::AuthCatalog>,
}

impl AgyDriver {
    pub fn new(store: SessionStore) -> Self {
        Self::with_resolver(store, Arc::new(DefaultAgyHubResolver))
    }

    pub fn with_resolver(store: SessionStore, resolver: Arc<dyn AgyHubResolver>) -> Self {
        Self {
            store,
            resolver,
            active_streams: Arc::new(Mutex::new(HashMap::new())),
            session_configs: Arc::new(Mutex::new(HashMap::new())),
            cached_annotations: Arc::new(Mutex::new(HashMap::new())),
            auth_catalog: None,
        }
    }

    pub(crate) fn with_auth_catalog(mut self, catalog:crate::session_runtime::auth_catalog::AuthCatalog)->Self{
        self.auth_catalog=Some(catalog);self
    }

    async fn resolve_target(
        &self,
        ctx: &DriverContext,
        params: &Value,
    ) -> Result<AgyHubTarget, DriverError> {
        let target = self.resolver.resolve(ctx, params).await?;
        if target.profile != ctx.profile {
            return Err(DriverError::conflict("AGY Hub belongs to another storage profile"));
        }
        Ok(target)
    }

    fn snapshot_binding(snapshot: &SessionSnapshot) -> Option<(String, u64)> {
        let owner = &snapshot.native_ext["agyHub"];
        Some((owner["runtimeId"].as_str()?.to_owned(), owner["generation"].as_u64()?))
    }

    fn persisted_binding(&self, key: &SessionKey) -> Option<(String, u64)> {
        self.store.inspect_snapshot(key, Self::snapshot_binding).flatten()
    }

    async fn record_hub(
        &self, ctx: &DriverContext, snapshot: &mut SessionSnapshot, target: &AgyHubTarget,
    ) -> Result<(), DriverError> {
        let (runtime, generation) = target.runtime_binding.as_ref()
            .ok_or_else(|| DriverError::unavailable("AGY Hub runtime ownership is not established"))?;
        let check = json!({"runtimeId":runtime,"generation":generation});
        let live = self.resolve_target(ctx, &check).await?;
        if live.runtime_binding != target.runtime_binding || live.base_url != target.base_url ||
            live.csrf != target.csrf || live.framed_header != target.framed_header {
            return Err(DriverError::conflict("AGY Hub changed before the native session was published"));
        }
        // The existing per-session configuration entry arbitrates concurrent
        // discoveries until the successful resume is published durably.
        let key = &snapshot.key;
        let saved = self.saved_session_config(key);
        let persisted = self.persisted_binding(key);
        let mut configs = self.session_configs.lock().unwrap_or_else(|e| e.into_inner());
        let config = configs.entry(key.clone()).or_insert(saved);
        if persisted.as_ref().or(config.discovered_hub.as_ref()).is_some_and(|known| known.0 != *runtime) {
            return Err(DriverError::conflict("AGY session belongs to another Hub runtime"));
        }
        config.discovered_hub = Some((runtime.clone(), *generation));
        if !snapshot.native_ext.is_object() { snapshot.native_ext = json!({}); }
        if let Some(ext) = snapshot.native_ext.as_object_mut() {
            if ext.get("agyHub") != Some(&check) {
                ext.remove("agyQueuedSlots");
                ext.remove("agyQueueObservedEpoch");
                ext.remove("agyQueueKnownSlots");
                ext.remove("agyQueueComplete");
            }
        }
        snapshot.native_ext["agyHub"] = check;
        Ok(())
    }

    fn observe_inventory_hub(&self, key: &SessionKey, target: &AgyHubTarget) -> bool {
        let Some(binding) = target.runtime_binding.as_ref() else { return false; };
        if let Some(persisted) = self.persisted_binding(key) {
            return persisted.0 == binding.0;
        }
        let saved = self.saved_session_config(key);
        let mut configs = self.session_configs.lock().unwrap_or_else(|e| e.into_inner());
        let config = configs.entry(key.clone()).or_insert(saved);
        if config.discovered_hub.as_ref().is_some_and(|known| known.0 != binding.0) {
            return false;
        }
        config.discovered_hub = Some(binding.clone());
        true
    }

    async fn ready_catalog_context(&self,ctx:&DriverContext)->Result<DriverContext,DriverError>{
        let mut scoped=ctx.clone();
        let explicit=ctx.runtime_selection().map(str::to_owned);
        if let Some(wanted)=explicit.as_ref(){
            match self.resolve_target(ctx,&json!({"runtimeId":wanted})).await{
                Ok(target) if target.runtime_binding.as_ref().is_some_and(|(id,_)|id==wanted)=>{scoped.runtime_id=Some(wanted.clone());return Ok(scoped);},
                Ok(_)=>return Err(DriverError::conflict("AGY host runtime changed")),
                Err(e) if e.status==axum::http::StatusCode::SERVICE_UNAVAILABLE=>{},
                Err(e)=>return Err(e),
            }
        }
        if explicit.is_none() && !ctx.has_host_requests(){
            let target=self.resolve_target(ctx,&json!({})).await?;
            let (runtime,_)=target.runtime_binding.ok_or_else(||DriverError::unavailable("AGY runtime ownership is not established"))?;
            scoped.runtime_id=Some(runtime);return Ok(scoped);
        }
        if !ctx.has_host_requests(){return Err(DriverError::unavailable("AGY selected runtime is not ready"));}
        let receipt=ctx.request_host(crate::session_runtime::host_requests::HostRequest{provider:ProviderId::Agy,profile:ctx.profile.clone(),runtime_id:explicit.clone(),conversation_id:None,kind:"prepare".into(),intent:json!({"operation":"providerRead"})}).await?;
        let runtime=receipt["runtimeId"].as_str().filter(|id|!id.is_empty()).ok_or_else(||DriverError::unavailable("AGY host did not confirm runtime"))?;
        if explicit.as_deref().is_some_and(|id|id!=runtime){return Err(DriverError::conflict("AGY host runtime changed"));}
        scoped.runtime_id=Some(runtime.to_owned());
        Ok(scoped)
    }

    async fn ready_creation_context(&self,ctx:&DriverContext,params:&Value)->Result<DriverContext,DriverError>{
        let mut scoped=ctx.clone();
        if let Some(runtime)=params["runtimeId"].as_str().filter(|id|!id.is_empty()){
            if ctx.runtime_selection().is_some_and(|wanted|wanted!=runtime){return Err(DriverError::conflict("AGY runtime selections disagree"));}
            scoped.runtime_id=Some(runtime.to_owned());
        }
        if params["generation"].as_u64().is_some() || !ctx.has_host_requests() { return Ok(scoped); }
        self.ready_catalog_context(&scoped).await
    }

    async fn ready_session_context(&self,ctx:&DriverContext,key:&SessionKey,params:&Value)->Result<DriverContext,DriverError>{
        if ctx.owner_pinned() || params["generation"].as_u64().is_some() || !ctx.has_host_requests(){return Ok(ctx.clone());}
        match self.resolve_session_target(ctx,key,params,true).await {
            Ok(_)=>Ok(ctx.clone()),
            Err(e) if e.status==axum::http::StatusCode::SERVICE_UNAVAILABLE=>{
                let owner=self.persisted_binding(key).map(|(id,_)|id).or_else(||self.session_configs.lock().unwrap_or_else(|e|e.into_inner()).get(key).and_then(|c|c.discovered_hub.as_ref().map(|(id,_)|id.clone())));
                let explicit=params["runtimeId"].as_str().or(ctx.runtime_selection());
                if owner.as_deref().zip(explicit).is_some_and(|(a,b)|a!=b){return Err(DriverError::conflict("AGY session belongs to another runtime"));}
                let runtime=owner.or_else(||explicit.map(str::to_owned)).ok_or_else(||DriverError::conflict("AGY session runtime has not been established"))?;
                let mut scoped=ctx.clone();scoped.runtime_id=Some(runtime);
                self.ready_catalog_context(&scoped).await
            },Err(e)=>Err(e)
        }
    }

    async fn resolve_catalog_target(&self, ctx: &DriverContext, key: &SessionKey, params: &Value) -> Result<AgyHubTarget, DriverError> {
        if ctx.profile != key.profile { return Err(DriverError::conflict("AGY storage profile changed")); }
        let bound = self.persisted_binding(key).is_some() || self.session_configs.lock().unwrap_or_else(|e|e.into_inner()).get(key).is_some_and(|config|config.discovered_hub.is_some());
        if bound { return self.resolve_session_target(ctx,key,params,false).await; }
        let explicit = params["runtimeId"].as_str().filter(|s|!s.is_empty());
        let route = ctx.runtime_selection();
        if explicit.zip(route).is_some_and(|(a,b)|a!=b) { return Err(DriverError::conflict("AGY catalog runtime selections disagree")); }
        let wanted = explicit.or(route).ok_or_else(||DriverError::bad_request("AGY catalog requires the selected runtime"))?;
        let target = self.resolve_target(ctx,params).await?;
        if target.runtime_binding.as_ref().is_none_or(|(id,generation)|id!=wanted || params["generation"].as_u64().is_some_and(|expected|expected!=*generation)) {
            return Err(DriverError::conflict("AGY catalog runtime changed"));
        }
        Ok(target)
    }

    async fn resolve_session_target(
        &self, ctx: &DriverContext, key: &SessionKey, params: &Value, resuming: bool,
    ) -> Result<AgyHubTarget, DriverError> {
        let persisted = self.persisted_binding(key);
        if ctx.owner_pinned() && persisted.as_ref().map(|(_,generation)|*generation)!=ctx.team_generation { return Err(DriverError::conflict("Team AGY generation changed")); }
        let resuming = resuming && !ctx.owner_pinned();
        let discovered = self.session_configs.lock().unwrap_or_else(|e| e.into_inner())
            .get(key).and_then(|config| config.discovered_hub.clone());
        let Some((runtime, old_generation)) = persisted.or(discovered) else {
            // Only a native history read may claim a key not seen in the inventory.
            // No commands or approval may use the selected runtime implicitly.
            if resuming { return self.resolve_target(ctx, params).await; }
            return Err(DriverError::conflict("Open the AGY session before sending a command"));
        };
        if params["runtimeId"].as_str().is_some_and(|explicit| explicit != runtime)
            || ctx.runtime_id.as_deref().is_some_and(|requested| requested != runtime) {
            return Err(DriverError::conflict("AGY session belongs to another Hub runtime"));
        }
        let mut pinned = params.as_object().cloned().unwrap_or_default();
        pinned.insert("runtimeId".into(), json!(runtime));
        if !resuming {
            if params["generation"].as_u64().is_some_and(|generation| generation != old_generation) {
                return Err(DriverError::conflict("AGY Hub changed; reopen the session"));
            }
            pinned.insert("generation".into(), json!(old_generation));
        }
        let target = self.resolve_target(ctx, &Value::Object(pinned)).await?;
        if target.runtime_binding.as_ref().is_none_or(|(actual_runtime, actual_generation)|
            *actual_runtime != runtime || (!resuming && *actual_generation != old_generation)) {
            return Err(DriverError::conflict("AGY Hub does not own this session"));
        }
        let cloud = self.session_config(key);
        if let Some(expected) = cloud.cloud_account {
            if Self::cloud_account_at_target(&target).await? != expected { return Err(DriverError::conflict("AGY cloud session belongs to another account")); }
        } else if cloud.cloud {
            self.confirm_cloud_identity(ctx, key, &target).await?;
        }
        Ok(target)
    }

    async fn rpc(
        &self,
        target: &AgyHubTarget,
        method: &str,
        body: &Value,
        timeout: Duration,
    ) -> Result<Value, DriverError> {
        agy_hub_rpc::unary_rpc(
            &target.base_url,
            target.framed_header.clone(),
            &target.csrf,
            method,
            body,
            timeout,
        )
        .await
        .map_err(map_rpc_error)
    }

    fn ensure_state_stream(&self, ctx: &DriverContext, key: &SessionKey, target: &AgyHubTarget) {
        let resolver = self.resolver.clone();
        let ctx_cloned = ctx.clone();
        let binding = target.runtime_binding.clone();
        let stream_binding = binding.clone();
        let reconnect_params = binding.map_or_else(
            || json!({}),
            |(runtime, generation)| json!({ "runtimeId": runtime, "generation": generation }),
        );
        let store = self.store.clone();
        let target_key = key.clone();
        let cascade_id = key.conversation_id.clone();
        let cloud_account = self.session_config(key).cloud_account;
        let quota_catalog=self.auth_catalog.clone();
        let quota_resolver=self.resolver.clone();let quota_ctx=ctx.clone();let quota_target=target.clone();
        let mut quota_observer=quota_refresh::TurnQuotaObservation::default();

        spawn_grpc_web_stream_pump(
            self.active_streams.clone(),
            key.clone(),
            ReconnectPolicy::default(),
            move |_cursor| {
                let resolver = resolver.clone();
                let ctx = ctx_cloned.clone();
                let params = reconnect_params.clone();
                let cascade_id = cascade_id.clone();
                let cloud_account = cloud_account.clone();
                Box::pin(async move {
                    let target = resolver
                        .resolve(&ctx, &params)
                        .await
                        .map_err(|e| e.message)?;
                    if target.profile != ctx.profile {
                        return Err("AGY Hub belongs to another storage profile".to_owned());
                    }
                    if let Some(expected) = cloud_account.as_deref() {
                        if Self::cloud_account_at_target(&target).await.map_err(|e| e.message)? != expected { return Err("AGY cloud account changed".to_owned()); }
                    }
                    let body = json!({
                        "conversationId": cascade_id,
                        "subscriberId": generate_uuid(),
                        "trajectoryVerbosity": "CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_PROD_UI"
                    });
                    agy_hub_rpc::open_stream_rpc(
                        &target.base_url,
                        target.framed_header,
                        &target.csrf,
                        "StreamAgentStateUpdates",
                        &body,
                    )
                    .await
                })
            },
            move |frame| {
                let current = store.inspect_snapshot(&target_key, Self::snapshot_binding).flatten();
                if current != stream_binding { return None; }
                let before=quota_catalog.as_ref().and_then(|_|store.inspect_snapshot(&target_key,quota_refresh::observation));
                let cursor=project_agy_event_inner(&store,&target_key,frame);
                if let Some((runtime,generation))=stream_binding.as_ref(){projection::project_agy_team_receipt(&store,&target_key,frame,runtime,*generation);}
                if let Some(catalog)=quota_catalog.as_ref(){
                    let after=store.inspect_snapshot(&target_key,quota_refresh::observation);
                    if let Some(receipt)=quota_observer.observe(before,after){
                        quota_refresh::refresh(catalog.clone(),store.clone(),target_key.clone(),quota_resolver.clone(),quota_ctx.clone(),quota_target.clone(),receipt);
                    }
                }
                cursor
            },
        );
    }

    fn session_config(&self, key: &SessionKey) -> SessionCascadeConfig {
        let config = self
            .session_configs
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(key)
            .cloned();
        config.unwrap_or_else(|| self.saved_session_config(key))
    }

    fn saved_session_config(&self, key: &SessionKey) -> SessionCascadeConfig {
        let mut config = SessionCascadeConfig::default();
        self.store.inspect_snapshot(key, |snapshot| {
            config.merge_patch(&snapshot.native_ext["config"]);
            config.observe_cloud(&snapshot.native_ext);
        });
        config
    }

    fn update_session_config(&self, key: &SessionKey, patch: &Value) -> SessionCascadeConfig {
        let mut guard = self
            .session_configs
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let cfg = guard
            .entry(key.clone())
            .or_insert_with(|| self.saved_session_config(key));
        cfg.merge_patch(patch);
        cfg.clone()
    }

    fn cache_annotations_patch(&self, key: &SessionKey, patch: &Value, replace: bool) {
        let mut cache = self
            .cached_annotations
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if replace {
            cache.insert(key.clone(), patch.clone());
        } else if let (Some(base), Some(fields)) = (
            cache.get_mut(key).and_then(Value::as_object_mut),
            patch.as_object(),
        ) {
            base.extend(fields.clone());
        }
    }

    async fn update_annotations(
        &self,
        target: &AgyHubTarget,
        key: &SessionKey,
        patch: &Value,
        merge: bool,
    ) -> Result<Value, DriverError> {
        let annotations = if merge {
            patch.clone()
        } else {
            let cached = self
                .cached_annotations
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .get(key)
                .and_then(Value::as_object)
                .cloned();
            let mut current = match cached {
                Some(current) => current,
                None => {
                    let frame = agy_hub_rpc::first_stream_frame(
                        &target.base_url,
                        target.framed_header.clone(),
                        &target.csrf,
                        "JetboxSubscribeToSummaries",
                        &if self.session_config(key).cloud { json!({"backend":"BACKEND_TYPE_REMOTE_AICODE"}) } else { json!({}) },
                        STREAM_FIRST_FRAME_TIMEOUT,
                    )
                    .await
                    .map_err(map_rpc_error)?;
                    let summary = frame["updates"].get(&key.conversation_id).ok_or_else(|| {
                        DriverError::conflict(
                            "AGY could not confirm existing conversation annotations",
                        )
                    })?;
                    summary["annotations"]
                        .as_object()
                        .cloned()
                        .unwrap_or_default()
                }
            };
            if let Some(fields) = patch.as_object() {
                current.extend(fields.clone());
            }
            Value::Object(current)
        };
        let response = self
            .rpc(
                target,
                "UpdateConversationAnnotations",
                &json!({
                    "cascadeIds": [key.conversation_id],
                    "annotations": annotations,
                    "mergeAnnotations": merge,
                }),
                DEFAULT_RPC_TIMEOUT,
            )
            .await?;
        self.cache_annotations_patch(key, &annotations, !merge);
        Ok(response)
    }
}

fn map_rpc_error(err: String) -> DriverError {
    if err.contains("transport error")
        || err.contains("stream connect error")
        || err.contains("HTTP 503")
        || err.contains("HTTP 502")
    {
        DriverError::unavailable(err)
    } else if err.contains("gRPC status 3") || err.contains("HTTP 400") {
        DriverError::bad_request(err)
    } else if err.contains("gRPC status 12") {
        DriverError::not_implemented(err)
    } else if err.contains("gRPC status 9") || err.contains("gRPC status 6") {
        DriverError::conflict(err)
    } else {
        DriverError::internal(err)
    }
}

fn build_config_options(cfg: &SessionCascadeConfig) -> Vec<ConfigOption> {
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
    if let Some(plan) = cfg.planning_mode {
        opts.push(ConfigOption {
            id: "planningMode".to_owned(),
            category: "mode".to_owned(),
            label: "Planning Mode".to_owned(),
            description: None,
            control_type: Some("boolean".to_owned()),
            value: json!(plan),
            choices: vec![json!(true), json!(false)],
        });
    }
    if let Some(thinking) = cfg.thinking_enabled {
        opts.push(ConfigOption {
            id: "thinking".to_owned(),
            category: "reasoning".to_owned(),
            label: "Thinking".to_owned(),
            description: None,
            control_type: Some("boolean".to_owned()),
            value: json!(thinking),
            choices: vec![json!(true), json!(false)],
        });
    }
    if let Some(policy) = &cfg.auto_execution_policy {
        opts.push(ConfigOption {
            id: "autoExecutionPolicy".to_owned(),
            category: "permission".to_owned(),
            label: "Auto Execution Policy".to_owned(),
            description: None,
            control_type: Some("select".to_owned()),
            value: json!(policy),
            choices: vec![
                json!("CASCADE_COMMANDS_AUTO_EXECUTION_OFF"),
                json!("CASCADE_COMMANDS_AUTO_EXECUTION_AUTO"),
                json!("CASCADE_COMMANDS_AUTO_EXECUTION_EAGER"),
                json!("CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX"),
            ],
        });
    }
    opts
}

/// Projects an AGY trajectory/step event (either native `StreamAgentStateUpdatesResponse`
/// or legacy synthetic event) directly into `SessionStore`.
pub fn project_agy_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    let _ = project_agy_event_inner(store, key, ev);
}
