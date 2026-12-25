//! AGY P1 peripheral routes:
//! - `POST /api/v2/agy/btw`            — ephemeral side-question cascade via AGY Hub
//! - `GET/POST /api/v2/agy/config`     — AGY Hub global security/planning settings read & write
//! - `GET/POST /api/v2/agy/plugins`    — AGY native CLI plugin list & mutations
//! - `GET /api/v2/agy/cloud/projects`  — AGY cloud (Remote Agents) project listing

use super::{
    fs::atomic_save,
    storage::{reply_err, resolve_profile, ProfileLocks},
};
use crate::{
    agy_hub_host::{live_endpoint, LiveHubEndpoint},
    agy_hub_rpc::{first_stream_frame, unary_rpc},
};
use axum::{
    extract::{Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::BTreeMap,
    io,
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering},
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use crate::session_runtime::{host_requests::{HostRequest,HostRequests},types::ProviderId};

#[path = "agy_extras/account.rs"]
mod account;
pub(crate) use account::project_models as project_native_models;

#[path = "agy_extras/workspace_security.rs"]
mod workspace_security;

#[path = "agy_extras/native_cache.rs"]
mod native_cache;
#[path = "agy_extras/native_config_fs.rs"]
mod native_config_fs;
#[path = "agy_extras/native_config_scope.rs"]
mod native_config_scope;

const REMOTE_BACKEND: &str = "BACKEND_TYPE_REMOTE_AICODE";
const SANDBOX_AUTO_EXEC: &str = "CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX";
const REVIEW_AUTO_EXEC: &str = "CASCADE_COMMANDS_AUTO_EXECUTION_OFF";
const PLANNING_MODE_ON: &str = "PLANNING_MODE_ON";
const PLANNING_MODE_OFF: &str = "PLANNING_MODE_OFF";
const PLANNING_MODE_UNSPECIFIED: &str = "PLANNING_MODE_UNSPECIFIED";
const SIDE_QUESTION_TRAJECTORY: &str = "CORTEX_TRAJECTORY_TYPE_SIDE_QUESTION";
const CASCADE_SOURCE_CLIENT: &str = "CORTEX_TRAJECTORY_SOURCE_CASCADE_CLIENT";
const DELIVERY_NEXT_INVOCATION: &str = "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION";
const PRESET_NONE: &str = "AGENT_PERMISSION_PRESET_NONE";
const PRESET_UNSPECIFIED: &str = "AGENT_PERMISSION_PRESET_UNSPECIFIED";
const POLICY_ALLOW: &str = "AGENT_SETTING_POLICY_ALLOW";
const POLICY_ASK: &str = "AGENT_SETTING_POLICY_ASK";
const POLICY_UNSPECIFIED: &str = "AGENT_SETTING_POLICY_UNSPECIFIED";

const RPC_TIMEOUT: Duration = Duration::from_secs(15);
const STREAM_TIMEOUT: Duration = Duration::from_secs(8);

const OFFICIAL_MARKETPLACES: &[&str] = &[
    "antigravity-plugins-official",
    "antigravity-plugins-partners",
];

static ID_SEQ: AtomicU64 = AtomicU64::new(1);

#[derive(Clone)]
struct AgyExtrasState {
    home_dir: PathBuf,
    locks: ProfileLocks,
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(home_dir: PathBuf) -> Router<S> {
    let state = AgyExtrasState {
        home_dir,
        locks: ProfileLocks::new(),
    };
    Router::new()
        .route("/api/v2/agy/account", get(account::get_account))
        .route("/api/v2/agy/btw", post(post_btw))
        .route("/api/v2/agy/config", get(get_config).post(post_config))
        .route("/api/v2/agy/cloud/projects", get(get_cloud_projects))
        .route("/api/v2/agy/workspaces/security", get(workspace_security::get_workspace).post(workspace_security::post_workspace))
        .with_state(state)
}

fn reply_ok<T: Serialize>(body: &T) -> Response {
    (StatusCode::OK, Json(body)).into_response()
}

fn reply_msg(status: StatusCode, message: impl Into<String>) -> Response {
    (
        status,
        Json(json!({ "success": false, "error": message.into() })),
    )
        .into_response()
}

fn generate_ephemeral_id() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let seq = ID_SEQ.fetch_add(1, Ordering::Relaxed);
    let hi = (nanos >> 64) as u64;
    let lo = nanos as u64;
    format!(
        "{:08x}-{:04x}-4{:03x}-a{:03x}-{:012x}",
        lo as u32,
        ((lo >> 32) as u16),
        ((lo >> 48) as u16) & 0x0fff,
        (hi as u16) & 0x0fff,
        seq & 0x0000_ffff_ffff_ffff
    )
}

async fn require_hub(
    runtime_id: Option<&str>,
    generation: Option<u64>,
) -> Result<LiveHubEndpoint, Response> {
    require_hub_for_profile(runtime_id, generation, None).await
}

async fn require_hub_for_profile(
    runtime_id: Option<&str>,
    generation: Option<u64>,
    profile: Option<&str>,
) -> Result<LiveHubEndpoint, Response> {
    live_endpoint(runtime_id, generation, profile).await.ok_or_else(|| {
        reply_msg(
            StatusCode::SERVICE_UNAVAILABLE,
            "AGY Hub is not currently running or ready",
        )
    })
}

// ============================================================================
// 1. POST /api/v2/agy/btw
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgyBtwRequest {
    pub parent_conversation_id: String,
    pub question: String,
    #[serde(default)]
    pub cascade_id: Option<String>,
    #[serde(default)]
    pub model_enum: Option<String>,
    #[serde(default)]
    pub workspace_uri: Option<String>,
    #[serde(default)]
    pub cloud_project_id: Option<String>,
    #[serde(default)]
    pub environment_id: Option<String>,
    #[serde(default)]
    pub runtime_id: Option<String>,
    #[serde(default)]
    pub generation: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AgyBtwResponse {
    pub success: bool,
    pub parent_conversation_id: String,
    pub side_cascade_id: String,
    pub runtime_id: String,
    pub accepted: bool,
}

fn normalize_workspace_uri(raw: Option<&str>, cloud_project_id: Option<&str>) -> Option<String> {
    if cloud_project_id.is_some() {
        return None;
    }
    let trimmed = raw?.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with("file://") {
        Some(trimmed.to_owned())
    } else {
        Some(format!("file://{trimmed}"))
    }
}

async fn post_btw(headers: HeaderMap, Json(req): Json<AgyBtwRequest>) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let parent_id = req.parent_conversation_id.trim();
    if parent_id.is_empty() {
        return reply_msg(
            StatusCode::BAD_REQUEST,
            "parentConversationId must not be blank",
        );
    }
    let question = req.question.trim();
    if question.is_empty() {
        return reply_msg(StatusCode::BAD_REQUEST, "question must not be blank");
    }

    let endpoint = match require_hub_for_profile(req.runtime_id.as_deref(), req.generation, Some(&profile)).await {
        Ok(ep) => ep,
        Err(resp) => return resp,
    };

    let side_id = req
        .cascade_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .unwrap_or_else(generate_ephemeral_id);

    let cloud_pid = req
        .cloud_project_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let env_id = req.environment_id.as_deref().unwrap_or("").trim();
    let workspace_uri = normalize_workspace_uri(req.workspace_uri.as_deref(), cloud_pid);

    let mut start_body = json!({
        "cascadeId": side_id,
        "source": CASCADE_SOURCE_CLIENT,
        "trajectoryType": SIDE_QUESTION_TRAJECTORY,
        "parentConversationId": parent_id,
        "customAgentSpec": {
            "builtinAgent": {
                "defaultAgent": {
                    "isGoogle": false,
                    "isInteractive": false
                }
            }
        },
        "requestedModel": req.model_enum.as_deref().unwrap_or("MODEL_UNSPECIFIED"),
    });
    if let Some(uri) = &workspace_uri {
        start_body["workspaceUris"] = json!([uri]);
        start_body["overrideWorkspaceUris"] = json!([uri]);
    }
    if let Some(pid) = cloud_pid {
        start_body["backend"] = json!(REMOTE_BACKEND);
        start_body["projectEnvConfig"] = if env_id.is_empty() {
            json!({
                "projectId": pid,
                "defaultProjectEnvironment": {}
            })
        } else {
            json!({
                "projectId": pid,
                "environmentId": env_id
            })
        };
    } else if !env_id.is_empty() {
        start_body["projectEnvConfig"] = json!({ "environmentId": env_id });
    }

    if let Err(err) = unary_rpc(
        &endpoint.base_url,
        endpoint.framed_header.clone(),
        &endpoint.csrf,
        "StartCascade",
        &start_body,
        RPC_TIMEOUT,
    )
    .await
    {
        return reply_msg(StatusCode::BAD_GATEWAY, err);
    }

    let mut send_body = json!({
        "cascadeId": side_id,
        "items": [{ "text": question }],
        "cascadeConfig": {
            "autoExecutionPolicy": REVIEW_AUTO_EXEC,
        },
        "customAgentSpec": {
            "builtinAgent": {
                "defaultAgent": {
                    "isGoogle": false,
                    "isInteractive": false
                }
            }
        },
        "deliveryStrategy": DELIVERY_NEXT_INVOCATION,
    });
    if let Some(model) = req
        .model_enum
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        if cloud_pid.is_some() {
            send_body["cascadeConfig"]["planModel"] = json!(model);
        } else {
            send_body["cascadeConfig"]["requestedModel"] = json!(model);
        }
    }

    if let Err(err) = unary_rpc(
        &endpoint.base_url,
        endpoint.framed_header,
        &endpoint.csrf,
        "SendUserCascadeMessage",
        &send_body,
        RPC_TIMEOUT,
    )
    .await
    {
        return reply_msg(StatusCode::BAD_GATEWAY, err);
    }

    reply_ok(&AgyBtwResponse {
        success: true,
        parent_conversation_id: parent_id.to_owned(),
        side_cascade_id: side_id,
        runtime_id: endpoint.runtime_id,
        accepted: true,
    })
}

// ============================================================================
// 2. GET/POST /api/v2/agy/config
// ============================================================================

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct HubQuery {
    #[serde(default)]
    runtime_id: Option<String>,
    #[serde(default)]
    generation: Option<u64>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AgyPermissionGrants {
    #[serde(default)]
    pub allow: Vec<String>,
    #[serde(default)]
    pub deny: Vec<String>,
    #[serde(default)]
    pub ask: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AgyGlobalConfigDto {
    pub auto_execution_policy: String,
    pub non_workspace_file_access_policy: String,
    pub artifact_review_mode: String,
    pub enable_terminal_sandbox: bool,
    pub secure_mode_enabled: bool,
    pub permission_preset: String,
    pub planning_mode: String,
    pub global_permission_grants: AgyPermissionGrants,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgyConfigUpdateRequest {
    #[serde(default)]
    pub auto_execution_policy: Option<String>,
    #[serde(default)]
    pub non_workspace_file_access_policy: Option<String>,
    #[serde(default)]
    pub artifact_review_mode: Option<String>,
    #[serde(default)]
    pub enable_terminal_sandbox: Option<bool>,
    #[serde(default)]
    pub planning_mode: Option<String>,
    #[serde(default)]
    pub global_permission_grants: Option<AgyPermissionGrants>,
    #[serde(default)]
    pub runtime_id: Option<String>,
    #[serde(default)]
    pub generation: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AgyConfigResponse {
    pub success: bool,
    pub runtime_id: String,
    pub source: String,
    pub config: AgyGlobalConfigDto,
}

pub(crate) fn normalize_planning_mode(raw: &str) -> &'static str {
    match raw.trim().to_ascii_uppercase().as_str() {
        PLANNING_MODE_ON | "ON" | "PLAN" | "TRUE" => PLANNING_MODE_ON,
        PLANNING_MODE_OFF | "OFF" | "BUILD" | "FALSE" => PLANNING_MODE_OFF,
        _ => PLANNING_MODE_UNSPECIFIED,
    }
}

fn valid_auto_exec_policy(raw: &str) -> bool {
    matches!(
        raw,
        "CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED"
            | "CASCADE_COMMANDS_AUTO_EXECUTION_OFF"
            | "CASCADE_COMMANDS_AUTO_EXECUTION_AUTO"
            | "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER"
            | "CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX"
    )
}

fn valid_file_access_policy(raw: &str) -> bool {
    matches!(
        raw,
        "AGENT_SETTING_POLICY_UNSPECIFIED"
            | "AGENT_SETTING_POLICY_ALLOW"
            | "AGENT_SETTING_POLICY_DENY"
            | "AGENT_SETTING_POLICY_ASK"
    )
}

fn valid_artifact_review_mode(raw: &str) -> bool {
    matches!(
        raw,
        "ARTIFACT_REVIEW_MODE_UNSPECIFIED"
            | "ARTIFACT_REVIEW_MODE_ALWAYS"
            | "ARTIFACT_REVIEW_MODE_TURBO"
            | "ARTIFACT_REVIEW_MODE_AUTO"
    )
}

fn extract_user_settings<'a>(frame: &'a Value) -> Option<&'a Value> {
    frame
        .pointer("/userConfig/userSettings")
        .or_else(|| frame.pointer("/state/userSettings"))
        .or_else(|| frame.pointer("/user_config/user_settings"))
        .or_else(|| frame.pointer("/state/user_settings"))
}

fn parse_string_array(value: Option<&Value>) -> Vec<String> {
    value
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .map(str::to_owned)
        .collect()
}

pub(crate) fn parse_global_config(raw: &Value) -> AgyGlobalConfigDto {
    let str_field = |camel: &str, snake: &str, default: &str| {
        raw.get(camel)
            .or_else(|| raw.get(snake))
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .unwrap_or(default)
            .to_owned()
    };
    let bool_field = |camel: &str, snake: &str| {
        raw.get(camel)
            .or_else(|| raw.get(snake))
            .and_then(Value::as_bool)
            .unwrap_or(false)
    };

    let allow_non_ws = bool_field(
        "allowAgentAccessNonWorkspaceFiles",
        "allow_agent_access_non_workspace_files",
    );
    let raw_file_access = str_field(
        "nonWorkspaceFileAccessPolicy",
        "non_workspace_file_access_policy",
        POLICY_UNSPECIFIED,
    );
    let file_access = if raw_file_access == POLICY_UNSPECIFIED {
        if allow_non_ws {
            POLICY_ALLOW.to_owned()
        } else {
            POLICY_ASK.to_owned()
        }
    } else {
        raw_file_access
    };

    let grants_val = raw
        .get("globalPermissionGrants")
        .or_else(|| raw.get("global_permission_grants"));
    let grants = AgyPermissionGrants {
        allow: parse_string_array(grants_val.and_then(|g| g.get("allow"))),
        deny: parse_string_array(grants_val.and_then(|g| g.get("deny"))),
        ask: parse_string_array(grants_val.and_then(|g| g.get("ask"))),
    };

    AgyGlobalConfigDto {
        auto_execution_policy: str_field(
            "autoExecutionPolicy",
            "auto_execution_policy",
            "CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED",
        ),
        non_workspace_file_access_policy: file_access,
        artifact_review_mode: str_field(
            "artifactReviewMode",
            "artifact_review_mode",
            "ARTIFACT_REVIEW_MODE_UNSPECIFIED",
        ),
        enable_terminal_sandbox: bool_field("enableTerminalSandbox", "enable_terminal_sandbox"),
        secure_mode_enabled: bool_field("secureModeEnabled", "secure_mode_enabled"),
        permission_preset: str_field(
            "permissionPreset",
            "permission_preset",
            PRESET_UNSPECIFIED,
        ),
        planning_mode: str_field("planningMode", "planning_mode", PLANNING_MODE_UNSPECIFIED),
        global_permission_grants: grants,
    }
}

pub(crate) fn validate_config_update(req: &AgyConfigUpdateRequest) -> Result<(), String> {
    if let Some(p) = req.auto_execution_policy.as_deref() {
        if !valid_auto_exec_policy(p) {
            return Err(format!("Unsupported autoExecutionPolicy: {p}"));
        }
    }
    if let Some(p) = req.non_workspace_file_access_policy.as_deref() {
        if !valid_file_access_policy(p) {
            return Err(format!("Unsupported nonWorkspaceFileAccessPolicy: {p}"));
        }
    }
    if let Some(m) = req.artifact_review_mode.as_deref() {
        if !valid_artifact_review_mode(m) {
            return Err(format!("Unsupported artifactReviewMode: {m}"));
        }
    }
    Ok(())
}

pub(crate) fn apply_config_patch(
    current: &AgyGlobalConfigDto,
    req: &AgyConfigUpdateRequest,
) -> AgyGlobalConfigDto {
    let resolved_auto_exec = if let Some(explicit) = req.auto_execution_policy.as_deref() {
        explicit.to_owned()
    } else if req.enable_terminal_sandbox == Some(false)
        && current.auto_execution_policy == SANDBOX_AUTO_EXEC
    {
        REVIEW_AUTO_EXEC.to_owned()
    } else {
        current.auto_execution_policy.clone()
    };

    let resolved_preset = if req.enable_terminal_sandbox.is_some()
        || req.auto_execution_policy.is_some()
        || req.non_workspace_file_access_policy.is_some()
    {
        PRESET_NONE.to_owned()
    } else {
        current.permission_preset.clone()
    };

    let resolved_secure_mode = if req.enable_terminal_sandbox == Some(false) {
        false
    } else {
        current.secure_mode_enabled
    };

    AgyGlobalConfigDto {
        auto_execution_policy: resolved_auto_exec,
        non_workspace_file_access_policy: req
            .non_workspace_file_access_policy
            .clone()
            .unwrap_or_else(|| current.non_workspace_file_access_policy.clone()),
        artifact_review_mode: req
            .artifact_review_mode
            .clone()
            .unwrap_or_else(|| current.artifact_review_mode.clone()),
        enable_terminal_sandbox: req
            .enable_terminal_sandbox
            .unwrap_or(current.enable_terminal_sandbox),
        secure_mode_enabled: resolved_secure_mode,
        permission_preset: resolved_preset,
        planning_mode: req
            .planning_mode
            .as_deref()
            .map(normalize_planning_mode)
            .map(str::to_owned)
            .unwrap_or_else(|| current.planning_mode.clone()),
        global_permission_grants: req
            .global_permission_grants
            .clone()
            .unwrap_or_else(|| current.global_permission_grants.clone()),
    }
}

fn config_cache_path(home_dir: &Path, profile: &str) -> PathBuf {
    home_dir
        .join(".agclio")
        .join("agy")
        .join(format!("config-{profile}.json"))
}

fn save_config_cache(home_dir: &Path, profile: &str, cfg: &AgyGlobalConfigDto) -> io::Result<()> {
    let bytes = serde_json::to_vec_pretty(cfg).map_err(io::Error::other)?;
    atomic_save(&config_cache_path(home_dir, profile), &bytes)
}

async fn get_config(
    State(state): State<AgyExtrasState>,
    headers: HeaderMap,
    Query(query): Query<HubQuery>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let endpoint = match require_hub_for_profile(query.runtime_id.as_deref(), query.generation, Some(&profile)).await {
        Ok(ep) => ep,
        Err(resp) => return resp,
    };

    let frame = match first_stream_frame(
        &endpoint.base_url,
        endpoint.framed_header,
        &endpoint.csrf,
        "JetboxSubscribeToState",
        &json!({}),
        STREAM_TIMEOUT,
    )
    .await
    {
        Ok(f) => f,
        Err(err) => return reply_msg(StatusCode::BAD_GATEWAY, err),
    };

    let Some(raw_settings) = extract_user_settings(&frame) else {
        return reply_msg(
            StatusCode::BAD_GATEWAY,
            "AGY Hub did not return userSettings in JetboxSubscribeToState",
        );
    };
    let config = parse_global_config(raw_settings);
    let _ = save_config_cache(&state.home_dir, &profile, &config);

    reply_ok(&AgyConfigResponse {
        success: true,
        runtime_id: endpoint.runtime_id,
        source: "hub".to_owned(),
        config,
    })
}

async fn post_config(
    State(state): State<AgyExtrasState>,
    headers: HeaderMap,
    Json(req): Json<AgyConfigUpdateRequest>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    if let Err(msg) = validate_config_update(&req) {
        return reply_msg(StatusCode::BAD_REQUEST, msg);
    }

    let endpoint = match require_hub_for_profile(req.runtime_id.as_deref(), req.generation, Some(&profile)).await {
        Ok(ep) => ep,
        Err(resp) => return resp,
    };

    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;

    let frame = match first_stream_frame(
        &endpoint.base_url,
        endpoint.framed_header.clone(),
        &endpoint.csrf,
        "JetboxSubscribeToState",
        &json!({}),
        STREAM_TIMEOUT,
    )
    .await
    {
        Ok(f) => f,
        Err(err) => return reply_msg(StatusCode::BAD_GATEWAY, err),
    };

    let Some(raw_settings) = extract_user_settings(&frame) else {
        return reply_msg(
            StatusCode::BAD_GATEWAY,
            "AGY Hub did not return userSettings in JetboxSubscribeToState",
        );
    };
    let current = parse_global_config(raw_settings);
    let updated = apply_config_patch(&current, &req);

    let mut merged_settings = raw_settings.clone();
    if let Some(obj) = merged_settings.as_object_mut() {
        obj.insert(
            "autoExecutionPolicy".into(),
            json!(updated.auto_execution_policy),
        );
        obj.insert(
            "nonWorkspaceFileAccessPolicy".into(),
            json!(updated.non_workspace_file_access_policy),
        );
        obj.insert(
            "allowAgentAccessNonWorkspaceFiles".into(),
            json!(updated.non_workspace_file_access_policy == POLICY_ALLOW),
        );
        obj.insert(
            "artifactReviewMode".into(),
            json!(updated.artifact_review_mode),
        );
        obj.insert(
            "enableTerminalSandbox".into(),
            json!(updated.enable_terminal_sandbox),
        );
        obj.insert(
            "secureModeEnabled".into(),
            json!(updated.secure_mode_enabled),
        );
        obj.insert("permissionPreset".into(), json!(updated.permission_preset));
        obj.insert("planningMode".into(), json!(updated.planning_mode));
        obj.insert(
            "globalPermissionGrants".into(),
            json!({
                "allow": updated.global_permission_grants.allow,
                "deny": updated.global_permission_grants.deny,
                "ask": updated.global_permission_grants.ask,
            }),
        );
    }

    let mut user_config = frame
        .get("userConfig")
        .or_else(|| frame.get("user_config"))
        .cloned()
        .unwrap_or_else(|| json!({}));
    if let Some(obj) = user_config.as_object_mut() {
        obj.insert("userSettings".into(), merged_settings.clone());
    }

    let mut write_req = json!({ "userConfig": user_config });
    if let Some(mut st) = frame.get("state").cloned() {
        if let Some(obj) = st.as_object_mut() {
            obj.insert("userSettings".into(), merged_settings);
        }
        write_req["state"] = st;
    }

    if let Err(err) = unary_rpc(
        &endpoint.base_url,
        endpoint.framed_header,
        &endpoint.csrf,
        "JetboxWriteState",
        &write_req,
        RPC_TIMEOUT,
    )
    .await
    {
        return reply_msg(StatusCode::BAD_GATEWAY, err);
    }

    let _ = save_config_cache(&state.home_dir, &profile, &updated);

    reply_ok(&AgyConfigResponse {
        success: true,
        runtime_id: endpoint.runtime_id,
        source: "hub".to_owned(),
        config: updated,
    })
}

// ============================================================================
// 3. GET/POST /api/v2/agy/plugins
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AgyNativePluginDto {
    pub name: String,
    #[serde(default)]
    pub version: Option<String>,
    #[serde(default)]
    pub enabled: Option<bool>,
    #[serde(default)]
    pub source: Option<String>,
    #[serde(default)]
    pub components: BTreeMap<String, Vec<String>>,
    #[serde(default)]
    pub path: Option<String>,
    #[serde(default)]
    pub disabled_by_admin: bool,
    #[serde(default)]
    pub kill_switched: bool,
    #[serde(default)]
    pub disabled_reason: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AgyPluginsResponse {
    pub success: bool,
    pub runtime_id: String,
    pub plugins: Vec<AgyNativePluginDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgyPluginActionRequest {
    /// One of `"install"`, `"enable"`, `"disable"`, `"uninstall"`.
    pub action: String,
    /// `<plugin>` or `<plugin>@<marketplace>`.
    pub target: String,
    #[serde(default)]
    pub marketplace: Option<String>,
    #[serde(default)]
    pub runtime_id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AgyPluginActionResponse {
    pub success: bool,
    pub action: String,
    pub target: String,
    pub output: String,
    pub plugins: Vec<AgyNativePluginDto>,
}

pub(crate) fn is_valid_plugin_identifier(raw: &str) -> bool {
    let bytes = raw.as_bytes();
    if bytes.is_empty() || bytes.len() > 128 {
        return false;
    }
    if !bytes[0].is_ascii_alphanumeric() {
        return false;
    }
    bytes
        .iter()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-'))
}

pub(crate) fn resolve_plugin_target(
    action: &str,
    target: &str,
    marketplace: Option<&str>,
) -> Result<String, String> {
    let trimmed = target.trim();
    if trimmed.is_empty() {
        return Err("target must not be blank".to_owned());
    }
    let (name_part, market_part) = match trimmed.split_once('@') {
        Some((n, m)) => (n.trim(), Some(m.trim())),
        None => (trimmed, marketplace.map(str::trim).filter(|s| !s.is_empty())),
    };
    if !is_valid_plugin_identifier(name_part) {
        return Err(format!("invalid plugin identifier: {name_part}"));
    }
    if let Some(m) = market_part {
        if !is_valid_plugin_identifier(m) {
            return Err(format!("invalid marketplace identifier: {m}"));
        }
        if action == "install" && !OFFICIAL_MARKETPLACES.contains(&m) {
            return Ok(format!("{name_part}@{m}"));
        }
        return Ok(format!("{name_part}@{m}"));
    }
    Ok(name_part.to_owned())
}

fn parse_plugins_json(raw: &str) -> Vec<AgyNativePluginDto> {
    let trimmed = raw.trim();
    let Ok(val) = serde_json::from_str::<Value>(trimmed) else {
        return Vec::new();
    };
    let arr = val
        .as_array()
        .or_else(|| val.get("plugins").and_then(Value::as_array));
    let Some(items) = arr else {
        return Vec::new();
    };
    items
        .iter()
        .filter_map(|item| {
            let name = item.get("name").and_then(Value::as_str)?.trim().to_owned();
            if name.is_empty() {
                return None;
            }
            let mut components = BTreeMap::new();
            if let Some(comp_obj) = item.get("components").and_then(Value::as_object) {
                for (k, v) in comp_obj {
                    let vals = parse_string_array(Some(v));
                    components.insert(k.clone(), vals);
                }
            }
            Some(AgyNativePluginDto {
                name,
                version: item
                    .get("version")
                    .and_then(Value::as_str)
                    .map(str::to_owned),
                enabled: item.get("enabled").and_then(Value::as_bool),
                source: item
                    .get("source")
                    .and_then(Value::as_str)
                    .map(str::to_owned),
                components,
                path: item.get("path").and_then(Value::as_str).map(str::to_owned),
                disabled_by_admin: item
                    .get("disabledByAdmin")
                    .or_else(|| item.get("disabled_by_admin"))
                    .and_then(Value::as_bool)
                    .unwrap_or(false),
                kill_switched: item
                    .get("killSwitched")
                    .or_else(|| item.get("kill_switched"))
                    .and_then(Value::as_bool)
                    .unwrap_or(false),
                disabled_reason: item
                    .get("disabledReason")
                    .or_else(|| item.get("disabled_reason"))
                    .and_then(Value::as_str)
                    .map(str::to_owned),
            })
        })
        .collect()
}

#[derive(Clone)]
struct NativeExtensionsState {
    broker: Option<HostRequests>,
    home_dir: Option<PathBuf>,
    locks: ProfileLocks,
}
pub(crate) fn native_extension_routes<S: Clone + Send + Sync + 'static>(
    broker: Option<HostRequests>,
    home_dir: Option<PathBuf>,
) -> Router<S> {
    Router::new().route("/api/v2/agy/plugins",get(get_plugins).post(post_plugins))
        .route("/api/v2/agy/native-mcp",get(get_native_mcp).post(post_native_mcp))
        .route("/api/v2/agy/native-config",post(native_config))
        .with_state(NativeExtensionsState { broker, home_dir, locks: ProfileLocks::new() })
}
async fn host_extension(state:&NativeExtensionsState,headers:&HeaderMap,runtime:Option<String>,intent:Value)->Result<Value,Response>{
    let profile=resolve_profile(headers).map_err(reply_err)?;
    let runtime=runtime.filter(|v|!v.trim().is_empty()).ok_or_else(||reply_msg(StatusCode::BAD_REQUEST,"Explicit AGY extension runtime required"))?;
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;
    host_extension_in_scope(state, &profile, &runtime, intent).await
}
async fn host_extension_in_scope(
    state: &NativeExtensionsState, profile: &str, runtime: &str, intent: Value,
) -> Result<Value, Response> {
    let broker = state.broker.as_ref().ok_or_else(|| {
        reply_msg(StatusCode::SERVICE_UNAVAILABLE, "AGY trusted OS host unavailable")
    })?;
    let receipt = broker.request(HostRequest {
        provider: ProviderId::Agy,
        profile: profile.to_owned(),
        runtime_id: Some(runtime.to_owned()),
        conversation_id: None,
        kind: "agyNativeExtensions".to_owned(),
        intent,
    }).await.map_err(crate::session_runtime::err_response)?;
    if receipt["runtimeId"].as_str() != Some(runtime) {
        return Err(reply_msg(StatusCode::CONFLICT, "AGY extension owner changed"));
    }
    Ok(receipt)
}
fn confirmed_plugin_list(receipt:&Value)->Result<Vec<AgyNativePluginDto>,Response>{
    serde_json::from_value(receipt["plugins"].clone()).map_err(|_|reply_msg(StatusCode::BAD_GATEWAY,"Native AGY plugin list not confirmed"))
}
async fn get_plugins(State(state):State<NativeExtensionsState>,headers:HeaderMap,Query(q):Query<HubQuery>)->Response {
    let receipt=match host_extension(&state,&headers,q.runtime_id,json!({"operation":"pluginList"})).await{Ok(v)=>v,Err(e)=>return e};
    let plugins=match confirmed_plugin_list(&receipt){Ok(v)=>v,Err(e)=>return e};
    reply_ok(&AgyPluginsResponse{success:true,runtime_id:receipt["runtimeId"].as_str().unwrap_or_default().to_owned(),plugins})
}
async fn post_plugins(State(state):State<NativeExtensionsState>,headers:HeaderMap,Json(req):Json<AgyPluginActionRequest>)->Response {
    let action=req.action.trim().to_ascii_lowercase();
    if !matches!(action.as_str(),"install"|"enable"|"disable"|"uninstall"){return reply_msg(StatusCode::BAD_REQUEST,"Unsupported native plugin action");}
    let target=match resolve_plugin_target(&action,&req.target,req.marketplace.as_deref()){Ok(v)=>v,Err(e)=>return reply_msg(StatusCode::BAD_REQUEST,e)};
    let receipt=match host_extension(&state,&headers,req.runtime_id,json!({"operation":"pluginChange","action":action,"target":target})).await{Ok(v)=>v,Err(e)=>return e};
    let plugins=match confirmed_plugin_list(&receipt){Ok(v)=>v,Err(e)=>return e};
    let (name,source)=target.split_once('@').map(|(n,m)|(n,Some(m))).unwrap_or((&target,None));
    let matching:Vec<_>=plugins.iter().filter(|p|p.name==name && source.is_none_or(|s|p.source.as_deref()==Some(s))).collect();
    let confirmed=match action.as_str(){"uninstall"=>matching.is_empty(),"install"=>matching.len()==1,"enable"=>matching.len()==1 && matching[0].enabled==Some(true)&&!matching[0].disabled_by_admin&&!matching[0].kill_switched,"disable"=>matching.len()==1&&matching[0].enabled==Some(false),_=>false};
    if !confirmed{return reply_msg(StatusCode::CONFLICT,"AGY plugin result unconfirmed; refresh native list before retrying");}
    reply_ok(&AgyPluginActionResponse{success:true,action,target,output:receipt["output"].as_str().unwrap_or_default().to_owned(),plugins})
}
#[derive(Deserialize)]#[serde(rename_all="camelCase")]
struct NativeConfigRequest { runtime_id:String,operation:String,kind:Option<String>,name:Option<String>,workspace:Option<String>,fingerprint:Option<String>,text:Option<String> }
async fn native_config(State(state):State<NativeExtensionsState>,headers:HeaderMap,Json(req):Json<NativeConfigRequest>)->Response {
    let android_linux = req.runtime_id.starts_with("app:linux:") &&
        state.broker.as_ref().is_some_and(|broker| broker.has_android_binding());
    if req.operation == "readMcpCache" {
        if android_linux && req.workspace.is_none() {
            return native_config_scope::global_observation(&state, &headers, req).await;
        }
        return native_cache::observe(&state, &headers, req).await;
    }
    if !matches!(req.operation.as_str(),"inspect"|"save"|"listNames"|"listAgentDefinitions") || (req.operation!="listAgentDefinitions" && req.kind.as_deref().is_none_or(str::is_empty)) {
        return reply_msg(StatusCode::BAD_REQUEST,"Invalid native configuration operation");
    }
    if req.operation=="save" {
        if req.text.as_ref().is_none_or(|v|v.len()>128*1024) || req.fingerprint.as_deref().is_none_or(|v|v!="MISSING"&&(v.len()!=64||!v.bytes().all(|c|c.is_ascii_hexdigit()))) {
            return reply_msg(StatusCode::BAD_REQUEST,"Native configuration revision/content required");
        }
    } else if req.text.is_some()||req.fingerprint.is_some(){return reply_msg(StatusCode::BAD_REQUEST,"Unexpected config mutation fields");}
    if android_linux && req.workspace.is_none() && req.kind.as_deref().is_some_and(native_config_fs::agy_global) {
        return native_config_scope::global_observation(&state, &headers, req).await;
    }
    let receipt=match host_extension(&state,&headers,Some(req.runtime_id),json!({"operation":"nativeConfig","configOperation":req.operation,"kind":req.kind,"name":req.name,"workspace":req.workspace,"fingerprint":req.fingerprint,"text":req.text})).await{Ok(v)=>v,Err(e)=>return e};
    let Some(observation)=receipt.get("observation").filter(|v|v.is_object())else{return reply_msg(StatusCode::BAD_GATEWAY,"Native configuration receipt absent")};
    reply_ok(&json!({"success":true,"runtimeId":receipt["runtimeId"],"observation":observation}))
}
#[derive(Deserialize)]#[serde(rename_all="camelCase")]
struct NativeMcpChange {runtime_id:String,name:String,enabled:bool}
async fn get_native_mcp(State(state):State<NativeExtensionsState>,headers:HeaderMap,Query(q):Query<HubQuery>)->Response{
    match host_extension(&state,&headers,q.runtime_id,json!({"operation":"mcpList"})).await{Ok(v)=>reply_ok(&json!({"success":true,"runtimeId":v["runtimeId"],"output":v["output"]})),Err(e)=>e}
}
async fn post_native_mcp(State(state):State<NativeExtensionsState>,headers:HeaderMap,Json(req):Json<NativeMcpChange>)->Response{
    if !is_valid_plugin_identifier(&req.name){return reply_msg(StatusCode::BAD_REQUEST,"Invalid native MCP name");}
    match host_extension(&state,&headers,Some(req.runtime_id),json!({"operation":"mcpChange","name":req.name,"enabled":req.enabled})).await{Ok(v)=>reply_ok(&json!({"success":true,"runtimeId":v["runtimeId"],"output":v["output"]})),Err(e)=>e}
}

// ============================================================================
// 4. GET /api/v2/agy/cloud/projects
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AgyCloudProjectDto {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub repository_url: Option<String>,
    #[serde(default)]
    pub default_branch: Option<String>,
    #[serde(default)]
    pub environment_ids: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AgyCloudProjectsResponse {
    pub success: bool,
    pub runtime_id: String,
    pub projects: Vec<AgyCloudProjectDto>,
}

fn parse_cloud_project(id: String, raw: &Value) -> AgyCloudProjectDto {
    let proj = raw.get("project").unwrap_or(raw);
    let name = proj
        .get("displayName")
        .or_else(|| proj.get("display_name"))
        .or_else(|| proj.get("name"))
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .unwrap_or(&id)
        .to_owned();
    let repository_url = proj
        .get("repositoryUrl")
        .or_else(|| proj.get("repository_url"))
        .or_else(|| proj.pointer("/gitRepo/url"))
        .and_then(Value::as_str)
        .map(str::to_owned);
    let default_branch = proj
        .get("defaultBranch")
        .or_else(|| proj.get("default_branch"))
        .or_else(|| proj.pointer("/gitRepo/defaultBranch"))
        .and_then(Value::as_str)
        .map(str::to_owned);
    let environment_ids = proj
        .get("environments")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(|e| {
            e.get("id")
                .or_else(|| e.get("environmentId"))
                .and_then(Value::as_str)
                .map(str::to_owned)
        })
        .collect();
    AgyCloudProjectDto {
        id,
        name,
        repository_url,
        default_branch,
        environment_ids,
    }
}

async fn get_cloud_projects(headers: HeaderMap, Query(query): Query<HubQuery>) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let endpoint = match require_hub_for_profile(query.runtime_id.as_deref(), query.generation, Some(&profile)).await {
        Ok(ep) => ep,
        Err(resp) => return resp,
    };

    let list_body = json!({ "backend": REMOTE_BACKEND });
    let list_resp = match unary_rpc(
        &endpoint.base_url,
        endpoint.framed_header.clone(),
        &endpoint.csrf,
        "ListProjects",
        &list_body,
        RPC_TIMEOUT,
    )
    .await
    {
        Ok(v) => v,
        Err(err) => return reply_msg(StatusCode::BAD_GATEWAY, err),
    };

    let project_ids: Vec<String> = list_resp
        .get("projectIds")
        .or_else(|| list_resp.get("project_ids"))
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .collect();

    let mut projects = Vec::with_capacity(project_ids.len());
    for pid in project_ids {
        let read_body = json!({ "backend": REMOTE_BACKEND, "projectId": pid });
        match unary_rpc(
            &endpoint.base_url,
            endpoint.framed_header.clone(),
            &endpoint.csrf,
            "ReadProject",
            &read_body,
            RPC_TIMEOUT,
        )
        .await
        {
            Ok(detail) => projects.push(parse_cloud_project(pid, &detail)),
            Err(_) => projects.push(AgyCloudProjectDto {
                id: pid.clone(),
                name: pid,
                repository_url: None,
                default_branch: None,
                environment_ids: Vec::new(),
            }),
        }
    }

    reply_ok(&AgyCloudProjectsResponse {
        success: true,
        runtime_id: endpoint.runtime_id,
        projects,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn disables_sandbox_downgrades_auto_exec_and_clears_secure_mode() {
        let current = parse_global_config(&json!({
            "autoExecutionPolicy": SANDBOX_AUTO_EXEC,
            "enableTerminalSandbox": true,
            "secureModeEnabled": true,
            "permissionPreset": "AGENT_PERMISSION_PRESET_BALANCED",
            "planningMode": "PLANNING_MODE_ON",
            "allowAgentAccessNonWorkspaceFiles": true
        }));
        assert_eq!(current.non_workspace_file_access_policy, POLICY_ALLOW);
        assert!(current.secure_mode_enabled);

        let patch = AgyConfigUpdateRequest {
            enable_terminal_sandbox: Some(false),
            planning_mode: Some("off".to_owned()),
            ..Default::default()
        };
        assert!(validate_config_update(&patch).is_ok());

        let updated = apply_config_patch(&current, &patch);
        assert!(!updated.enable_terminal_sandbox);
        assert!(!updated.secure_mode_enabled);
        assert_eq!(updated.auto_execution_policy, REVIEW_AUTO_EXEC);
        assert_eq!(updated.permission_preset, PRESET_NONE);
        assert_eq!(updated.planning_mode, PLANNING_MODE_OFF);
    }

    #[test]
    fn rejects_invalid_config_enum_values() {
        let bad = AgyConfigUpdateRequest {
            auto_execution_policy: Some("CASCADE_INVALID".to_owned()),
            ..Default::default()
        };
        assert!(validate_config_update(&bad).is_err());
    }

    #[test]
    fn validates_plugin_target_identifiers() {
        assert_eq!(
            resolve_plugin_target("install", "github-tools", Some("antigravity-plugins-official"))
                .unwrap(),
            "github-tools@antigravity-plugins-official"
        );
        assert!(resolve_plugin_target("enable", "../escape", None).is_err());
        assert!(resolve_plugin_target("install", "-bad", None).is_err());
    }

    #[test]
    fn parses_plugin_list_and_cloud_project_json() {
        let plugins = parse_plugins_json(
            r#"[{"name":"git-helper","version":"1.2.0","enabled":true,"components":{"skills":["diff"]}}]"#,
        );
        assert_eq!(plugins.len(), 1);
        assert_eq!(plugins[0].name, "git-helper");
        assert_eq!(plugins[0].components.get("skills"), Some(&vec!["diff".to_owned()]));

        let proj = parse_cloud_project(
            "proj-1".to_owned(),
            &json!({
                "project": {
                    "displayName": "Agclio Cloud",
                    "repositoryUrl": "https://github.com/example/agclio",
                    "defaultBranch": "main",
                    "environments": [{"id": "env-a"}]
                }
            }),
        );
        assert_eq!(proj.name, "Agclio Cloud");
        assert_eq!(proj.environment_ids, vec!["env-a".to_owned()]);
    }
}
