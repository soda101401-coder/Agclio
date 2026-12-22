//! Native AGY Hub ProviderDriver using real framed gRPC-Web JSON RPCs
//! (`application/grpc-web+json`) and dynamic rotating `x-ag<12>_9qx` headers.

#[path = "agy_actions.rs"]
mod actions;
#[path = "agy_config.rs"]
mod config;
#[path = "agy_interactions.rs"]
mod interactions;
#[path = "agy_projection.rs"]
mod projection;
#[path = "agy_session.rs"]
mod session;

#[cfg(test)]
#[path = "agy_tests.rs"]
mod tests;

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
use projection::{project_agy_event_inner, project_summaries, snapshot_from_steps};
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
            let runtime_id = params["runtimeId"]
                .as_str()
                .filter(|s| !s.is_empty())
                .or(ctx.instance_id.as_deref());
            let generation = params["generation"].as_u64();
            agy_hub_host::live_endpoint(runtime_id, generation)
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
        }
    }

    async fn resolve_target(
        &self,
        ctx: &DriverContext,
        params: &Value,
    ) -> Result<AgyHubTarget, DriverError> {
        self.resolver.resolve(ctx, params).await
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
        let reconnect_params = binding.map_or_else(
            || json!({}),
            |(runtime, generation)| json!({ "runtimeId": runtime, "generation": generation }),
        );
        let store = self.store.clone();
        let target_key = key.clone();
        let cascade_id = key.conversation_id.clone();

        spawn_grpc_web_stream_pump(
            self.active_streams.clone(),
            key.clone(),
            ReconnectPolicy::default(),
            move |_cursor| {
                let resolver = resolver.clone();
                let ctx = ctx_cloned.clone();
                let params = reconnect_params.clone();
                let cascade_id = cascade_id.clone();
                Box::pin(async move {
                    let target = resolver
                        .resolve(&ctx, &params)
                        .await
                        .map_err(|e| e.message)?;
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
            move |frame| project_agy_event_inner(&store, &target_key, frame),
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
        if let Some(snapshot) = self.store.snapshot(key) {
            config.merge_patch(&snapshot.native_ext["config"]);
        }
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
                        &json!({}),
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
            value: json!(model),
            choices: Vec::new(),
        });
    }
    if let Some(plan) = cfg.planning_mode {
        opts.push(ConfigOption {
            id: "planningMode".to_owned(),
            category: "mode".to_owned(),
            label: "Planning Mode".to_owned(),
            value: json!(plan),
            choices: Vec::new(),
        });
    }
    if let Some(thinking) = cfg.thinking_enabled {
        opts.push(ConfigOption {
            id: "thinking".to_owned(),
            category: "reasoning".to_owned(),
            label: "Thinking".to_owned(),
            value: json!(thinking),
            choices: Vec::new(),
        });
    }
    if let Some(policy) = &cfg.auto_execution_policy {
        opts.push(ConfigOption {
            id: "autoExecutionPolicy".to_owned(),
            category: "permission".to_owned(),
            label: "Auto Execution Policy".to_owned(),
            value: json!(policy),
            choices: Vec::new(),
        });
    }
    opts
}

/// Projects an AGY trajectory/step event (either native `StreamAgentStateUpdatesResponse`
/// or legacy synthetic event) directly into `SessionStore`.
pub fn project_agy_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    let _ = project_agy_event_inner(store, key, ev);
}
