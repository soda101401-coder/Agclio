//! Guest-private/pinned native config uses the actual OS executor. Rust owns
//! kind planning, validation, fingerprints and the authoritative result.
use super::{
    native_config_fs::{self, GuestPlan},
    reply_err, reply_msg, reply_ok, resolve_profile, NativeConfigRequest, NativeExtensionsState,
};
use crate::session_runtime::{host_requests::HostRequest, types::ProviderId};
use axum::{
    http::{HeaderMap, StatusCode},
    response::Response,
};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde_json::{json, Value};
use std::path::{Component, Path, PathBuf};

fn invalid(message: impl ToString) -> Response {
    reply_msg(StatusCode::BAD_REQUEST, message.to_string())
}
fn conflict(message: &str) -> Response {
    reply_msg(StatusCode::CONFLICT, message)
}
fn guest_path(value: &str) -> bool {
    value.starts_with('/')
        && value != "/"
        && value.len() <= 4096
        && !value.chars().any(char::is_control)
        && !value.split('/').any(|part| part == ".." || part == ".")
}
/// Caller holds the profile lock, including across cache rereads.
pub(super) async fn in_scope(
    state: &NativeExtensionsState,
    profile: &str,
    runtime: &str,
    selected: bool,
    operation: &str,
    kind: Option<&str>,
    name: Option<&str>,
    workspace: Option<&str>,
    fingerprint: Option<&str>,
    text: Option<&str>,
    expected_path: Option<&str>,
    expected_binding: Option<&str>,
    strict_mounts: bool,
) -> Result<Value, Response> {
    if workspace.is_some_and(|p| !guest_path(p)) {
        return Err(invalid("Invalid native workspace path"));
    }
    let plan = if operation == "listAgentDefinitions" {
        None
    } else {
        let plan = GuestPlan::new(
            kind.ok_or_else(|| invalid("Native config kind required"))?,
            name,
            workspace.is_some(),
            operation == "listNames",
        )
        .map_err(invalid)?;
        if operation == "save" {
            plan.validate(text.ok_or_else(|| invalid("Native content required"))?)
                .map_err(invalid)?;
        }
        Some(plan)
    };
    let broker = state.broker.as_ref().ok_or_else(|| {
        reply_msg(
            StatusCode::SERVICE_UNAVAILABLE,
            "Native guest host unavailable",
        )
    })?;
    let stamp = if selected && runtime.starts_with("app:linux:") && broker.has_android_binding() {
        Some(
            broker
                .selected_runtime_stamp(profile, runtime)
                .await
                .map_err(crate::session_runtime::err_response)?,
        )
    } else {
        None
    };
    let intent = json!({"operation":operation,"base":plan.as_ref().map(|p|p.base.wire()),
        "relative":plan.as_ref().map(|p|&p.relative),"mode":plan.as_ref().map(|p|p.mode),
        "workspace":workspace,"fingerprint":fingerprint,"text":text,
        "expectedPath":expected_path,"expectedBinding":expected_binding,
        "strictMounts":strict_mounts,"selected":selected,"expectedRuntimeStamp":stamp,
        "expectedRuntimeId":runtime});
    let receipt = broker
        .request(HostRequest {
            provider: ProviderId::Agy,
            profile: profile.into(),
            runtime_id: stamp.is_none().then(|| runtime.to_owned()),
            conversation_id: None,
            kind: "nativeGuestConfig".into(),
            intent,
        })
        .await
        .map_err(crate::session_runtime::err_response)?;
    if receipt["runtimeId"].as_str() != Some(runtime)
        || receipt["profile"].as_str() != Some(profile)
    {
        return Err(conflict("Native guest config owner changed"));
    }
    let binding = receipt["binding"]
        .as_str()
        .filter(|s| !s.is_empty() && s.len() <= 2048)
        .ok_or_else(|| conflict("Native guest config binding absent"))?;
    if expected_binding.is_some_and(|expected| expected != binding) {
        return Err(conflict("Native guest config binding changed"));
    }
    let raw = receipt["output"]
        .as_str()
        .filter(|s| s.len() <= 512 * 1024)
        .ok_or_else(|| invalid("Native guest result unavailable or oversized"))?;
    if operation == "listAgentDefinitions" {
        if raw.len() > 128 * 1024 {
            return Err(invalid("Native agent definitions exceed capture limit"));
        }
        return Ok(json!({"profile":profile,"output":raw,"binding":binding}));
    }
    let plan = plan.unwrap();
    if operation == "listNames" {
        let names = native_config_fs::guest_names(raw).map_err(invalid)?;
        return Ok(json!({"profile":profile,"names":names,"binding":binding}));
    }
    let path = receipt["path"]
        .as_str()
        .filter(|p| guest_path(p))
        .ok_or_else(|| invalid("Native guest path absent"))?;
    if !Path::new(path).ends_with(&plan.relative)
        || Path::new(path)
            .components()
            .any(|c| matches!(c, Component::ParentDir))
        || expected_path.is_some_and(|expected| expected != path)
    {
        return Err(conflict("Native guest config path changed"));
    }
    let bytes = if raw == "MISSING" {
        None
    } else {
        let encoded = raw
            .strip_prefix("FILE:")
            .ok_or_else(|| invalid("Malformed native guest file"))?;
        Some(
            STANDARD
                .decode(encoded)
                .map_err(|_| invalid("Malformed native guest file"))?,
        )
    };
    let snapshot = plan.snapshot(PathBuf::from(path), bytes).map_err(invalid)?;
    if operation == "save" && (!snapshot.exists || text != Some(snapshot.text.as_str())) {
        return Err(conflict("Native guest save not confirmed"));
    }
    let mut observation = serde_json::to_value(snapshot).map_err(invalid)?;
    observation["profile"] = json!(profile);
    observation["binding"] = json!(binding);
    observation["sharedAgentMounts"] = json!(strict_mounts);
    Ok(observation)
}

pub(super) async fn observation(
    state: &NativeExtensionsState,
    headers: &HeaderMap,
    req: NativeConfigRequest,
) -> Response {
    let profile = match resolve_profile(headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;
    match in_scope(
        state,
        &profile,
        &req.runtime_id,
        req.selected_scope,
        &req.operation,
        req.kind.as_deref(),
        req.name.as_deref(),
        req.workspace.as_deref(),
        req.fingerprint.as_deref(),
        req.text.as_deref(),
        req.expected_path.as_deref(),
        req.expected_binding.as_deref(),
        false,
    )
    .await
    {
        Ok(observation) => {
            reply_ok(&json!({"success":true,"runtimeId":req.runtime_id,"observation":observation}))
        }
        Err(e) => e,
    }
}
