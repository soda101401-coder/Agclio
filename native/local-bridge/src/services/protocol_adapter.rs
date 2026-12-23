//! Stateless HTTP adapter exposing `crate::protocols::{acp, paseo, dsh}` over
//! `/api/protocols/*` for progressive Kotlin offload (`protocols-v1`).

use crate::protocols::{acp, dsh, paseo};
use axum::extract::DefaultBodyLimit;
use axum::http::StatusCode;
use axum::routing::post;
use axum::{Json, Router};
use base64::Engine as _;
use serde::Deserialize;
use serde_json::{Map, Value, json};

const MAX_BODY_BYTES: usize = 4 * 1024 * 1024;

pub fn routes<S: Clone + Send + Sync + 'static>() -> Router<S> {
    Router::new()
        // ACP
        .route("/api/protocols/acp/decode-line", post(acp_decode_line))
        .route("/api/protocols/acp/capabilities", post(acp_capabilities))
        .route("/api/protocols/acp/agy-fork-metadata", post(acp_agy_fork_metadata))
        .route(
            "/api/protocols/acp/validate-session-options",
            post(acp_validate_session_options),
        )
        // Paseo
        .route("/api/protocols/paseo/request", post(paseo_request))
        .route("/api/protocols/paseo/selection/encode", post(paseo_selection_encode))
        .route("/api/protocols/paseo/selection/decode", post(paseo_selection_decode))
        .route("/api/protocols/paseo/file-frame", post(paseo_file_frame))
        // DSH
        .route("/api/protocols/dsh/validate-endpoint", post(dsh_validate_endpoint))
        .route("/api/protocols/dsh/parse-launch-url", post(dsh_parse_launch_url))
        .route(
            "/api/protocols/dsh/loopback-callback-origin",
            post(dsh_loopback_callback_origin),
        )
        .route("/api/protocols/dsh/cookie-name", post(dsh_cookie_name))
        .route("/api/protocols/dsh/rpc/encode", post(dsh_rpc_encode))
        .route("/api/protocols/dsh/rpc/decode", post(dsh_rpc_decode))
        .route("/api/protocols/dsh/mux/decode", post(dsh_mux_decode))
        .route("/api/protocols/dsh/host-event/decode", post(dsh_host_event_decode))
        .route("/api/protocols/dsh/localized-text", post(dsh_localized_text))
        .route("/api/protocols/dsh/model-meta", post(dsh_model_meta))
        .layer(DefaultBodyLimit::max(MAX_BODY_BYTES))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct LineReq {
    line: String,
}

async fn acp_decode_line(Json(req): Json<LineReq>) -> (StatusCode, Json<Value>) {
    match acp::decode_line(&req.line) {
        Ok(frame) => (StatusCode::OK, Json(json!({ "success": true, "frame": frame }))),
        Err(err) => (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": err.to_string() })),
        ),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AcpCapabilitiesReq {
    initialization: Map<String, Value>,
    #[serde(default)]
    auth_method_id: Option<String>,
}

async fn acp_capabilities(Json(req): Json<AcpCapabilitiesReq>) -> (StatusCode, Json<Value>) {
    let caps = acp::AcpCapabilities {
        initialization: req.initialization,
    };
    let version = caps.agent_version();
    let can_auth = req
        .auth_method_id
        .as_deref()
        .map(|id| caps.can_authenticate_method(id));
    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "capabilities": {
                "protocolVersion": caps.protocol_version(),
                "supportsStdioMcp": caps.supports_stdio_mcp(),
                "supportsHttpMcp": caps.supports_http_mcp(),
                "supportsSseMcp": caps.supports_sse_mcp(),
                "canCloseSession": caps.can_close_session(),
                "canForkSession": caps.can_fork_session(),
                "canDeleteSession": caps.can_delete_session(),
                "canSetSessionTitle": caps.can_set_session_title(),
                "canArchiveSession": caps.can_archive_session(),
                "canGetSessionOptions": caps.can_get_session_options(),
                "canListSessions": caps.can_list_sessions(),
                "canLoadSession": caps.can_load_session(),
                "canRestoreSession": caps.can_restore_session(),
                "canLogout": caps.can_logout(),
                "canAuthStatus": caps.can_auth_status(),
                "supportsSteeringExtension": caps.supports_steering_extension(),
                "agentVersion": version,
                "supportsAgyPromptSteering": acp::supports_native_agy_prompt_steering(version),
                "supportsAgyEmbeddedBlobs": acp::supports_native_agy_embedded_blobs(version),
                "supportsAgyPerTurnFork": acp::supports_native_agy_per_turn_fork(version),
                "canAuthenticateMethod": can_auth,
                "providerCapabilities": caps.to_provider_capabilities(),
            }
        })),
    )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AgyForkReq {
    message_id: String,
}

async fn acp_agy_fork_metadata(Json(req): Json<AgyForkReq>) -> (StatusCode, Json<Value>) {
    match acp::agy_fork_metadata(&req.message_id) {
        Ok(meta) => (StatusCode::OK, Json(json!({ "success": true, "metadata": meta }))),
        Err(err) => (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": err.to_string() })),
        ),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ValueReq {
    value: Value,
}

async fn acp_validate_session_options(Json(req): Json<ValueReq>) -> (StatusCode, Json<Value>) {
    match acp::validate_session_options_response(&req.value) {
        Ok(()) => (StatusCode::OK, Json(json!({ "success": true, "valid": true }))),
        Err(err) => (
            StatusCode::OK,
            Json(json!({ "success": true, "valid": false, "error": err.to_string() })),
        ),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PaseoBuildReq {
    op: String,
    #[serde(default)]
    params: Map<String, Value>,
}

async fn paseo_request(Json(req): Json<PaseoBuildReq>) -> (StatusCode, Json<Value>) {
    let p = &req.params;
    let spec = match req.op.as_str() {
        "host_list" => paseo::host_list(p.get("observe").and_then(Value::as_bool).unwrap_or(false)),
        "workspace_list" => paseo::workspace_list(
            p.get("includeBackground")
                .or_else(|| p.get("include_background"))
                .and_then(Value::as_bool)
                .unwrap_or(false),
        ),
        "workspace_rename" => {
            let wid = p.get("workspaceId").and_then(Value::as_str).unwrap_or("");
            let title = p.get("title").and_then(Value::as_str);
            paseo::workspace_rename(wid, title)
        }
        "promote_queue_item" => {
            let aid = p.get("agentId").and_then(Value::as_str).unwrap_or("");
            let mid = p.get("messageId").and_then(Value::as_str).unwrap_or("");
            paseo::promote_queue_item(aid, mid)
        }
        "withdraw_queue_item" => {
            let aid = p.get("agentId").and_then(Value::as_str).unwrap_or("");
            let mid = p.get("messageId").and_then(Value::as_str).unwrap_or("");
            paseo::withdraw_queue_item(aid, mid)
        }
        other => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({ "success": false, "error": format!("unsupported paseo op: {other}") })),
            );
        }
    };
    (StatusCode::OK, Json(json!({ "success": true, "spec": spec })))
}

async fn paseo_selection_encode(
    Json(state): Json<paseo::PaseoSelectionState>,
) -> (StatusCode, Json<Value>) {
    (
        StatusCode::OK,
        Json(json!({ "success": true, "encoded": state.encode() })),
    )
}

async fn paseo_selection_decode(Json(req): Json<ValueReq>) -> (StatusCode, Json<Value>) {
    let decoded = paseo::PaseoSelectionState::decode(&req.value);
    (
        StatusCode::OK,
        Json(json!({ "success": true, "state": decoded })),
    )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PaseoFileFrameReq {
    opcode: u8,
    id: String,
    #[serde(default)]
    payload_base64: String,
}

async fn paseo_file_frame(Json(req): Json<PaseoFileFrameReq>) -> (StatusCode, Json<Value>) {
    let bytes = if req.payload_base64.is_empty() {
        Vec::new()
    } else {
        match base64::engine::general_purpose::STANDARD.decode(&req.payload_base64) {
            Ok(b) => b,
            Err(err) => {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(json!({ "success": false, "error": format!("invalid base64: {err}") })),
                );
            }
        }
    };
    match paseo::encode_file_frame(req.opcode, &req.id, &bytes) {
        Ok(frame) => {
            let encoded = base64::engine::general_purpose::STANDARD.encode(&frame);
            (
                StatusCode::OK,
                Json(json!({ "success": true, "frameBase64": encoded })),
            )
        }
        Err(err) => (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": err.to_string() })),
        ),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct EndpointReq {
    endpoint: String,
}

async fn dsh_validate_endpoint(Json(req): Json<EndpointReq>) -> (StatusCode, Json<Value>) {
    match dsh::validate_endpoint(&req.endpoint) {
        Ok(()) => (StatusCode::OK, Json(json!({ "success": true, "valid": true }))),
        Err(err) => (
            StatusCode::OK,
            Json(json!({ "success": true, "valid": false, "error": err.to_string() })),
        ),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct TextReq {
    text: String,
}

async fn dsh_parse_launch_url(Json(req): Json<TextReq>) -> (StatusCode, Json<Value>) {
    let parsed = dsh::parse_launch_url(&req.text);
    (
        StatusCode::OK,
        Json(json!({ "success": true, "launchUrl": parsed })),
    )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct BaseUrlReq {
    #[serde(default)]
    base_url: Option<String>,
}

async fn dsh_loopback_callback_origin(Json(req): Json<BaseUrlReq>) -> (StatusCode, Json<Value>) {
    let origin = dsh::loopback_callback_origin(req.base_url.as_deref());
    (
        StatusCode::OK,
        Json(json!({ "success": true, "origin": origin })),
    )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AuthorityReq {
    authority: String,
}

async fn dsh_cookie_name(Json(req): Json<AuthorityReq>) -> (StatusCode, Json<Value>) {
    let name = dsh::expected_cookie_name(&req.authority);
    (
        StatusCode::OK,
        Json(json!({ "success": true, "cookieName": name })),
    )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct DshRpcEncodeReq {
    endpoint: String,
    #[serde(default)]
    args: Value,
    rpc_id: String,
}

async fn dsh_rpc_encode(Json(req): Json<DshRpcEncodeReq>) -> (StatusCode, Json<Value>) {
    let args = if req.args.is_null() { json!({}) } else { req.args };
    match dsh::encode_rpc_request(&req.endpoint, args, &req.rpc_id) {
        Ok(encoded) => (
            StatusCode::OK,
            Json(json!({ "success": true, "payload": encoded })),
        ),
        Err(err) => (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": err.to_string() })),
        ),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RawJsonReq {
    raw_json: String,
}

async fn dsh_rpc_decode(Json(req): Json<RawJsonReq>) -> (StatusCode, Json<Value>) {
    match dsh::decode_rpc_response(&req.raw_json) {
        Ok(outcome) => (
            StatusCode::OK,
            Json(json!({ "success": true, "outcome": outcome })),
        ),
        Err(err) => (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": err.to_string() })),
        ),
    }
}

async fn dsh_mux_decode(Json(req): Json<RawJsonReq>) -> (StatusCode, Json<Value>) {
    match dsh::decode_mux_frame(&req.raw_json) {
        Ok(frame) => (
            StatusCode::OK,
            Json(json!({ "success": true, "frame": frame })),
        ),
        Err(err) => (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": err.to_string() })),
        ),
    }
}

async fn dsh_host_event_decode(Json(req): Json<ValueReq>) -> (StatusCode, Json<Value>) {
    match dsh::decode_host_event(&req.value) {
        Ok(ev) => (
            StatusCode::OK,
            Json(json!({ "success": true, "event": ev })),
        ),
        Err(err) => (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": err.to_string() })),
        ),
    }
}

async fn dsh_localized_text(Json(req): Json<ValueReq>) -> (StatusCode, Json<Value>) {
    let text = dsh::localized_text(&req.value);
    (
        StatusCode::OK,
        Json(json!({ "success": true, "text": text })),
    )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ModelMetaReq {
    model: Map<String, Value>,
}

async fn dsh_model_meta(Json(req): Json<ModelMetaReq>) -> (StatusCode, Json<Value>) {
    let efforts = dsh::extract_model_efforts(&req.model);
    let supports_images = dsh::extract_supports_images(&req.model);
    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "efforts": efforts,
            "supportsImages": supports_images,
        })),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn dsh_cookie_and_endpoint_validation_roundtrip() {
        let (st, Json(body)) = dsh_cookie_name(Json(AuthorityReq {
            authority: "127.0.0.1:8080".to_string(),
        }))
        .await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(body["success"], Value::Bool(true));
        assert!(body["cookieName"].as_str().is_some_and(|s| !s.is_empty()));

        let (st2, Json(body2)) = dsh_validate_endpoint(Json(EndpointReq {
            endpoint: "session/list".to_string(),
        }))
        .await;
        assert_eq!(st2, StatusCode::OK);
        assert_eq!(body2["valid"], Value::Bool(true));
    }
}
