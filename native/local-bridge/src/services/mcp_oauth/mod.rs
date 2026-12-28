mod callback;
mod protocol;
mod security;

use axum::{
    extract::State,
    http::{header, HeaderValue, StatusCode},
    response::{IntoResponse, Response},
    routing::post,
    Json, Router,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use protocol::{
    build_authorization_url, csprng_bytes, discover_metadata, generate_pkce_pair,
    post_token_form, register_dynamic_client, revoke_token,
};
use callback::spawn_loopback_callback_listener;
use security::validate_oauth_url;
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    sync::Arc,
    time::{Duration, Instant},
};
use tokio::{
    net::TcpListener,
    sync::{oneshot, Mutex},
};

pub(super) const SESSION_TTL: Duration = Duration::from_secs(300);
const HTTP_TIMEOUT: Duration = Duration::from_secs(15);
pub(super) const MAX_HTTP_BODY_BYTES: usize = 512 * 1024;
const MAX_PENDING_SESSIONS: usize = 16;

#[derive(Clone)]
struct McpOAuthState {
    http: reqwest::Client,
    sessions: Arc<Mutex<HashMap<String, PendingSession>>>,
    refresh_locks: Arc<Mutex<HashMap<String, Arc<Mutex<()>>>>>,
}

struct PendingSession {
    token_endpoint: String,
    revocation_endpoint: Option<String>,
    client_id: String,
    client_secret: Option<String>,
    redirect_uri: String,
    code_verifier: String,
    issuer: Option<String>,
    resource: String,
    scope: Option<String>,
    created_at: Instant,
    callback_rx: Option<oneshot::Receiver<Result<String, String>>>,
    cancel_tx: Option<oneshot::Sender<()>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct DiscoverRequest {
    server_url: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct StartRequest {
    server_url: String,
    #[serde(default)]
    client_id: Option<String>,
    #[serde(default)]
    client_secret: Option<String>,
    #[serde(default)]
    scope: Option<String>,
    #[serde(default)]
    client_name: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AwaitRequest {
    session_id: String,
    #[serde(default)]
    timeout_seconds: Option<u64>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct CancelRequest {
    session_id: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RefreshRequest {
    server_key: String,
    token_endpoint: String,
    refresh_token: String,
    client_id: String,
    #[serde(default)]
    client_secret: Option<String>,
    #[serde(default)]
    resource: Option<String>,
    #[serde(default)]
    scope: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RevokeRequest {
    revocation_endpoint: String,
    token: String,
    #[serde(default)]
    token_type_hint: Option<String>,
    client_id: String,
    #[serde(default)]
    client_secret: Option<String>,
}

impl McpOAuthState {
    fn new() -> Self {
        let http = reqwest::Client::builder()
            .timeout(HTTP_TIMEOUT)
            .redirect(reqwest::redirect::Policy::none())
            .user_agent("Agclio-MCP-OAuth/2.1")
            .build()
            .unwrap_or_else(|_| reqwest::Client::new());
        Self {
            http,
            sessions: Arc::new(Mutex::new(HashMap::new())),
            refresh_locks: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    async fn prune_expired_sessions(&self) {
        let mut guard = self.sessions.lock().await;
        let expired_keys: Vec<String> = guard
            .iter()
            .filter(|(_, session)| session.created_at.elapsed() > SESSION_TTL)
            .map(|(k, _)| k.clone())
            .collect();
        for key in expired_keys {
            if let Some(mut session) = guard.remove(&key) {
                if let Some(tx) = session.cancel_tx.take() {
                    let _ = tx.send(());
                }
            }
        }
    }

    async fn server_refresh_lock(&self, server_key: &str) -> Arc<Mutex<()>> {
        let mut guard = self.refresh_locks.lock().await;
        if guard.len() > 128 {
            guard.retain(|_, lock| Arc::strong_count(lock) > 1);
        }
        guard
            .entry(server_key.to_owned())
            .or_insert_with(|| Arc::new(Mutex::new(())))
            .clone()
    }
}

pub(crate) fn routes<S>() -> Router<S>
where
    S: Clone + Send + Sync + 'static,
{
    let state = McpOAuthState::new();
    Router::new()
        .route("/api/local/mcp-oauth/discover", post(discover_handler))
        .route("/api/local/mcp-oauth/start", post(start_handler))
        .route("/api/local/mcp-oauth/await", post(await_handler))
        .route("/api/local/mcp-oauth/cancel", post(cancel_handler))
        .route("/api/local/mcp-oauth/refresh", post(refresh_handler))
        .route("/api/local/mcp-oauth/revoke", post(revoke_handler))
        .with_state(state)
}

fn json_no_store(status: StatusCode, body: Value) -> Response {
    let mut response = (status, Json(body)).into_response();
    response
        .headers_mut()
        .insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    response
        .headers_mut()
        .insert(header::PRAGMA, HeaderValue::from_static("no-cache"));
    response
}

fn err_response(status: StatusCode, message: impl Into<String>) -> Response {
    json_no_store(status, json!({ "ok": false, "error": message.into() }))
}

async fn discover_handler(
    State(state): State<McpOAuthState>,
    Json(req): Json<DiscoverRequest>,
) -> Response {
    match discover_metadata(&state.http, &req.server_url).await {
        Ok(meta) => json_no_store(
            StatusCode::OK,
            json!({
                "ok": true,
                "resource": meta.resource,
                "issuer": meta.issuer,
                "authorizationEndpoint": meta.authorization_endpoint,
                "tokenEndpoint": meta.token_endpoint,
                "registrationEndpoint": meta.registration_endpoint,
                "revocationEndpoint": meta.revocation_endpoint,
                "scopesSupported": meta.scopes_supported,
                "supportsS256": meta.supports_s256,
                "requireIssParam": meta.require_iss_param,
            }),
        ),
        Err(err) => err_response(StatusCode::BAD_REQUEST, err),
    }
}

async fn start_handler(
    State(state): State<McpOAuthState>,
    Json(req): Json<StartRequest>,
) -> Response {
    state.prune_expired_sessions().await;
    {
        let sessions = state.sessions.lock().await;
        if sessions.len() >= MAX_PENDING_SESSIONS {
            return err_response(
                StatusCode::TOO_MANY_REQUESTS,
                "Too many pending MCP OAuth sessions; complete or cancel one first",
            );
        }
    }

    let meta = match discover_metadata(&state.http, &req.server_url).await {
        Ok(m) => m,
        Err(err) => return err_response(StatusCode::BAD_REQUEST, err),
    };

    let listener = match TcpListener::bind("127.0.0.1:0").await {
        Ok(l) => l,
        Err(err) => {
            return err_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                format!("Failed binding loopback OAuth callback listener: {err}"),
            )
        }
    };
    let port = match listener.local_addr() {
        Ok(addr) => addr.port(),
        Err(err) => {
            return err_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                format!("Failed reading loopback listener port: {err}"),
            )
        }
    };
    let redirect_uri = format!("http://127.0.0.1:{port}/oauth/callback");

    let (client_id, client_secret) = match req
        .client_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(existing) => (
            existing.to_owned(),
            req.client_secret
                .map(|s| s.trim().to_owned())
                .filter(|s| !s.is_empty()),
        ),
        None => match meta.registration_endpoint.as_deref() {
            Some(reg_url) => {
                let name = req
                    .client_name
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .unwrap_or("Agclio");
                match register_dynamic_client(&state.http, reg_url, &redirect_uri, name).await {
                    Ok(reg) => (reg.client_id, reg.client_secret),
                    Err(err) => return err_response(StatusCode::BAD_REQUEST, err),
                }
            }
            None => {
                return err_response(
                    StatusCode::BAD_REQUEST,
                    "Authorization server requires a pre-registered client_id (dynamic registration unsupported)",
                )
            }
        },
    };

    let (code_verifier, code_challenge) = match generate_pkce_pair() {
        Ok(pair) => pair,
        Err(err) => return err_response(StatusCode::INTERNAL_SERVER_ERROR, err),
    };
    let oauth_state = match csprng_bytes(32) {
        Ok(bytes) => URL_SAFE_NO_PAD.encode(bytes),
        Err(err) => return err_response(StatusCode::INTERNAL_SERVER_ERROR, err),
    };
    let session_id = match csprng_bytes(16) {
        Ok(bytes) => hex::encode(bytes),
        Err(err) => return err_response(StatusCode::INTERNAL_SERVER_ERROR, err),
    };

    let scope = req
        .scope
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .or_else(|| {
            if meta.scopes_supported.is_empty() {
                None
            } else {
                Some(meta.scopes_supported.join(" "))
            }
        });

    let authorization_url = match build_authorization_url(
        &meta.authorization_endpoint,
        &client_id,
        &redirect_uri,
        &code_challenge,
        &oauth_state,
        &meta.resource,
        scope.as_deref(),
    ) {
        Ok(u) => u,
        Err(err) => return err_response(StatusCode::BAD_REQUEST, err),
    };

    let (result_tx, result_rx) = oneshot::channel();
    let (cancel_tx, cancel_rx) = oneshot::channel();
    spawn_loopback_callback_listener(
        listener,
        oauth_state,
        Some(meta.issuer.clone()),
        meta.require_iss_param,
        result_tx,
        cancel_rx,
    );

    let session = PendingSession {
        token_endpoint: meta.token_endpoint.clone(),
        revocation_endpoint: meta.revocation_endpoint.clone(),
        client_id: client_id.clone(),
        client_secret: client_secret.clone(),
        redirect_uri: redirect_uri.clone(),
        code_verifier,
        issuer: Some(meta.issuer.clone()),
        resource: meta.resource.clone(),
        scope: scope.clone(),
        created_at: Instant::now(),
        callback_rx: Some(result_rx),
        cancel_tx: Some(cancel_tx),
    };
    state
        .sessions
        .lock()
        .await
        .insert(session_id.clone(), session);

    json_no_store(
        StatusCode::OK,
        json!({
            "ok": true,
            "sessionId": session_id,
            "authorizationUrl": authorization_url,
            "redirectUri": redirect_uri,
            "clientId": client_id,
            "clientSecret": client_secret,
            "issuer": meta.issuer,
            "tokenEndpoint": meta.token_endpoint,
            "revocationEndpoint": meta.revocation_endpoint,
            "resource": meta.resource,
            "scope": scope,
        }),
    )
}

async fn await_handler(
    State(state): State<McpOAuthState>,
    Json(req): Json<AwaitRequest>,
) -> Response {
    state.prune_expired_sessions().await;
    let Some(mut session) = state.sessions.lock().await.remove(req.session_id.trim()) else {
        return err_response(StatusCode::NOT_FOUND, "OAuth session not found or expired");
    };
    let Some(callback_rx) = session.callback_rx.take() else {
        return err_response(StatusCode::CONFLICT, "OAuth session already awaited");
    };

    let timeout = Duration::from_secs(req.timeout_seconds.unwrap_or(180).clamp(5, 300));
    let code = match tokio::time::timeout(timeout, callback_rx).await {
        Ok(Ok(Ok(code))) => code,
        Ok(Ok(Err(err))) => return err_response(StatusCode::BAD_REQUEST, err),
        Ok(Err(_)) => return err_response(StatusCode::BAD_REQUEST, "OAuth callback channel closed"),
        Err(_) => {
            if let Some(tx) = session.cancel_tx.take() {
                let _ = tx.send(());
            }
            return err_response(
                StatusCode::REQUEST_TIMEOUT,
                "Timed out waiting for browser authorization callback",
            );
        }
    };

    let mut form_params: Vec<(&str, &str)> = vec![
        ("grant_type", "authorization_code"),
        ("code", code.as_str()),
        ("redirect_uri", session.redirect_uri.as_str()),
        ("client_id", session.client_id.as_str()),
        ("code_verifier", session.code_verifier.as_str()),
        ("resource", session.resource.as_str()),
    ];
    if let Some(secret) = session.client_secret.as_deref() {
        form_params.push(("client_secret", secret));
    }

    match post_token_form(&state.http, &session.token_endpoint, &form_params).await {
        Ok(tokens) => json_no_store(
            StatusCode::OK,
            json!({
                "ok": true,
                "accessToken": tokens.access_token,
                "refreshToken": tokens.refresh_token,
                "tokenType": tokens.token_type.unwrap_or_else(|| "Bearer".to_owned()),
                "expiresIn": tokens.expires_in,
                "scope": tokens.scope.or(session.scope),
                "clientId": session.client_id,
                "clientSecret": session.client_secret,
                "tokenEndpoint": session.token_endpoint,
                "revocationEndpoint": session.revocation_endpoint,
                "issuer": session.issuer,
                "resource": session.resource,
            }),
        ),
        Err(err) => err_response(StatusCode::BAD_GATEWAY, err),
    }
}

async fn cancel_handler(
    State(state): State<McpOAuthState>,
    Json(req): Json<CancelRequest>,
) -> Response {
    state.prune_expired_sessions().await;
    if let Some(mut session) = state.sessions.lock().await.remove(req.session_id.trim()) {
        if let Some(tx) = session.cancel_tx.take() {
            let _ = tx.send(());
        }
    }
    json_no_store(StatusCode::OK, json!({ "ok": true }))
}

async fn refresh_handler(
    State(state): State<McpOAuthState>,
    Json(req): Json<RefreshRequest>,
) -> Response {
    if req.server_key.trim().is_empty()
        || req.refresh_token.trim().is_empty()
        || req.client_id.trim().is_empty()
    {
        return err_response(
            StatusCode::BAD_REQUEST,
            "serverKey, refreshToken, and clientId are required",
        );
    }
    let token_url = match validate_oauth_url(&req.token_endpoint, "token_endpoint") {
        Ok(u) => u,
        Err(err) => return err_response(StatusCode::BAD_REQUEST, err),
    };
    let resource_url = match req.resource.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        Some(raw) => match validate_oauth_url(raw, "resource") {
            Ok(u) => Some(u.to_string()),
            Err(err) => return err_response(StatusCode::BAD_REQUEST, err),
        },
        None => None,
    };

    let lock = state.server_refresh_lock(req.server_key.trim()).await;
    let _guard = lock.lock().await;

    let mut form_params: Vec<(&str, &str)> = vec![
        ("grant_type", "refresh_token"),
        ("refresh_token", req.refresh_token.trim()),
        ("client_id", req.client_id.trim()),
    ];
    if let Some(secret) = req.client_secret.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        form_params.push(("client_secret", secret));
    }
    if let Some(res) = resource_url.as_deref() {
        form_params.push(("resource", res));
    }
    if let Some(scope) = req.scope.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        form_params.push(("scope", scope));
    }

    match post_token_form(&state.http, token_url.as_str(), &form_params).await {
        Ok(tokens) => json_no_store(
            StatusCode::OK,
            json!({
                "ok": true,
                "accessToken": tokens.access_token,
                "refreshToken": tokens.refresh_token,
                "tokenType": tokens.token_type.unwrap_or_else(|| "Bearer".to_owned()),
                "expiresIn": tokens.expires_in,
                "scope": tokens.scope.or(req.scope),
            }),
        ),
        Err(err) => err_response(StatusCode::BAD_GATEWAY, err),
    }
}

async fn revoke_handler(
    State(state): State<McpOAuthState>,
    Json(req): Json<RevokeRequest>,
) -> Response {
    if req.token.trim().is_empty() || req.client_id.trim().is_empty() {
        return err_response(StatusCode::BAD_REQUEST, "token and clientId are required");
    }
    match revoke_token(
        &state.http,
        &req.revocation_endpoint,
        req.token.trim(),
        req.token_type_hint.as_deref(),
        req.client_id.trim(),
        req.client_secret.as_deref(),
    )
    .await
    {
        Ok(()) => json_no_store(StatusCode::OK, json!({ "ok": true })),
        Err(err) => err_response(StatusCode::BAD_GATEWAY, err),
    }
}
