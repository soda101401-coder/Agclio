//! Unified v2 gateway for local WebPreview session tracking, DeepSeek (DSH)
//! peak/off-peak pricing windows, and plugin/extension marketplace cache &
//! installed state under `<home_dir>/.agclio/`.

use crate::session_runtime::{design_preview::Target, err_response, store::SessionStore};
use sha2::{Digest, Sha256};
use super::storage::{reply_err, resolve_profile, write_json_atomic, ProfileLocks};

#[path = "extensions_marketplace.rs"]
mod marketplace;
use axum::{
    extract::{DefaultBodyLimit, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Json, Router,
};
use chrono::{DateTime, Datelike, FixedOffset, Timelike, Utc, Weekday};
use reqwest::Client;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    fs, io,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use url::Url;

const MAX_BODY_BYTES: usize = 1024 * 1024;
const MAX_WEBPREVIEW_SESSIONS: usize = 32;
// "Active" means an attached renderer renewed its lease, not that the CLI/dev server is ready.
const WEBPREVIEW_LEASE: Duration = Duration::from_secs(24);
const BEIJING_OFFSET_SECS: i32 = 8 * 3600;
const PRICING_EFFECTIVE_START_MS: i64 = 1_786_896_000_000; // 2026-08-17 00:00:00 UTC+8
const PRICING_EFFECTIVE_END_MS: i64 = 1_830_268_800_000; // 2028-01-01 00:00:00 UTC+8

/// Statutory Chinese public holidays (YYYY-MM-DD in Asia/Shanghai) billed at
/// off-peak rates all day (single Rust source of truth for HTTP & DSH driver).
const CHINA_PUBLIC_HOLIDAYS: &[&str] = &[
    // 2026
    "2026-01-01", "2026-01-02", "2026-01-03",
    "2026-02-15", "2026-02-16", "2026-02-17", "2026-02-18",
    "2026-02-19", "2026-02-20", "2026-02-21", "2026-02-22", "2026-02-23",
    "2026-04-04", "2026-04-05", "2026-04-06",
    "2026-05-01", "2026-05-02", "2026-05-03", "2026-05-04", "2026-05-05",
    "2026-06-19", "2026-06-20", "2026-06-21",
    "2026-09-25", "2026-09-26", "2026-09-27",
    "2026-10-01", "2026-10-02", "2026-10-03", "2026-10-04",
    "2026-10-05", "2026-10-06", "2026-10-07",
    // 2027: State Council notice 国办发明电〔2026〕10号, 2026-11-05
    "2027-01-01", "2027-01-02", "2027-01-03",
    "2027-02-05", "2027-02-06", "2027-02-07", "2027-02-08",
    "2027-02-09", "2027-02-10", "2027-02-11", "2027-02-12", "2027-02-13",
    "2027-04-03", "2027-04-04", "2027-04-05",
    "2027-05-01", "2027-05-02", "2027-05-03", "2027-05-04", "2027-05-05",
    "2027-06-09",
    "2027-09-15",
    "2027-10-01", "2027-10-02", "2027-10-03", "2027-10-04",
    "2027-10-05", "2027-10-06", "2027-10-07",
];

fn default_viewport() -> String {
    "mobile".to_owned()
}

fn default_color_scheme() -> String {
    "system".to_owned()
}

fn default_network_sim() -> String {
    "normal".to_owned()
}

fn now_ms() -> i64 {
    Utc::now().timestamp_millis()
}

fn invalid_input(msg: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, msg.into())
}

#[derive(Clone)]
struct ExtensionsGatewayState {
    home_dir: PathBuf,
    locks: ProfileLocks,
    http: Arc<Client>,
    session_store: SessionStore,
    preview_leases: Arc<Mutex<HashMap<String, PreviewLease>>>,
}

impl ExtensionsGatewayState {
    #[cfg(test)]
    fn new(home_dir: PathBuf) -> Self {
        Self::with_session_store(home_dir, SessionStore::new())
    }

    fn with_session_store(home_dir: PathBuf, session_store: SessionStore) -> Self {
        let http = Client::builder()
            .timeout(Duration::from_secs(12))
            .user_agent("Agclio-LocalBridge/2.0")
            .build()
            .unwrap_or_else(|_| Client::new());
        Self {
            home_dir,
            locks: ProfileLocks::new(),
            http: Arc::new(http),
            session_store,
            preview_leases: Arc::default(),
        }
    }

    fn webpreview_path(&self, profile: &str) -> PathBuf {
        self.home_dir
            .join(".agclio")
            .join("webpreview")
            .join(format!("{profile}.json"))
    }

    fn marketplace_cache_path(&self, source: &str) -> PathBuf {
        self.home_dir
            .join(".agclio")
            .join("marketplace")
            .join(format!("cache_{source}.json"))
    }
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(
    home_dir: PathBuf,
    session_store: SessionStore,
) -> Router<S> {
    let state = ExtensionsGatewayState::with_session_store(home_dir, session_store);
    routes_with_state(state)
}

fn routes_with_state<S: Clone + Send + Sync + 'static>(state: ExtensionsGatewayState) -> Router<S> {
    Router::new()
        .route(
            "/api/v2/webpreview/sessions",
            get(list_webpreview_sessions)
                .post(webpreview_command)
                .delete(delete_webpreview_session)
                .layer(DefaultBodyLimit::max(MAX_BODY_BYTES)),
        )
        .route("/api/v2/dsh/pricing", get(get_dsh_pricing))
        .route(
            "/api/v2/extensions/marketplace",
            get(marketplace::get_marketplace),
        )
        .with_state(state)
}

// ============================================================================
// 1. WebPreview Sessions (/api/v2/webpreview/sessions)
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct WebPreviewSession {
    pub id: String,
    pub url: String,
    pub port: Option<u16>,
    #[serde(default)]
    pub title: String,
    #[serde(default = "default_viewport")]
    pub viewport: String,
    #[serde(default)]
    pub active: bool,
    #[serde(default)]
    pub attached: bool,
    #[serde(default)]
    pub console_errors: u32,
    #[serde(default)]
    pub network_errors: u32,
    #[serde(default)]
    pub hmr_status: String,
    #[serde(default = "default_color_scheme")]
    pub color_scheme: String,
    #[serde(default = "default_network_sim")]
    pub network_sim: String,
    #[serde(default)]
    pub label: Option<String>,
    #[serde(default)]
    pub runtime_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    owner: Option<Target>,
    #[serde(default)]
    revision: u64,
    #[serde(default)]
    pub created_at_ms: i64,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct WebPreviewQuery {
    #[serde(default)]
    active_only: bool,
    #[serde(default)]
    id: Option<String>,
    #[serde(default)]
    all: bool,
}

// Reuse the scoped design verifier; a URL or port is never an owner.
#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "camelCase", rename_all_fields = "camelCase", deny_unknown_fields)]
enum WebPreviewCommand {
    Inspect { target: Target },
    Attach { target: Target, expected_revision: u64, url: String, title: String, viewport: String },
    Renew { target: Target, revision: u64 },
    Detach { target: Target, revision: u64 },
}

#[derive(Clone, Copy)]
struct PreviewLease {
    revision: u64,
    expires: Instant,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct WebPreviewStore {
    #[serde(default)]
    sessions: Vec<WebPreviewSession>,
    #[serde(default)]
    revision: u64,
    #[serde(default)]
    updated_at_ms: i64,
}

fn read_webpreview_store(path: &Path) -> io::Result<WebPreviewStore> {
    match fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes).map_err(io::Error::other),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(WebPreviewStore::default()),
        Err(err) => Err(err),
    }
}

fn normalize_preview_url(raw: &str, explicit_port: Option<u16>) -> io::Result<(String, Option<u16>)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(invalid_input("url is required"));
    }
    let with_scheme = if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        trimmed.to_owned()
    } else if trimmed.starts_with(':') {
        format!("http://127.0.0.1{trimmed}")
    } else {
        format!("http://{trimmed}")
    };
    let mut parsed =
        Url::parse(&with_scheme).map_err(|err| invalid_input(format!("invalid url: {err}")))?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return Err(invalid_input("only http and https preview urls are supported"));
    }
    if let Some(port) = explicit_port {
        if port == 0 {
            return Err(invalid_input("port must be between 1 and 65535"));
        }
        parsed
            .set_port(Some(port))
            .map_err(|_| invalid_input("cannot set port on preview url"))?;
    }
    let host = parsed
        .host_str()
        .ok_or_else(|| invalid_input("preview url must include a host"))?;
    if !matches!(host, "localhost" | "127.0.0.1" | "0.0.0.0" | "::1" | "[::1]") {
        return Err(invalid_input(
            "webpreview sessions only allow loopback hosts (localhost, 127.0.0.1, 0.0.0.0, ::1)",
        ));
    }
    if !parsed.username().is_empty() || parsed.password().is_some() || parsed.port() == Some(0) {
        return Err(invalid_input("invalid loopback preview authority"));
    }
    parsed.set_query(None);
    parsed.set_fragment(None);
    let resolved_port = parsed.port().or(explicit_port);
    Ok((parsed.to_string(), resolved_port))
}

fn scoped_id(target: &Target) -> String {
    // Digest input is the complete, canonically serialized target, not a truncated port/hash.
    let scope = serde_json::to_vec(target).expect("target serialization is infallible");
    format!("preview-{}", hex::encode(Sha256::digest(scope)))
}

fn stale_preview() -> Response {
    (StatusCode::CONFLICT, Json(json!({"success":false,"error":"Preview ownership changed or expired"}))).into_response()
}

fn preview_receipt(id: &str, revision: u64, active: bool, profile: &str) -> Response {
    Json(json!({"success":true,"id":id,"revision":revision,"active":active,"profile":profile})).into_response()
}

fn project_preview_sessions(state: &ExtensionsGatewayState, sessions: Vec<WebPreviewSession>) -> Vec<WebPreviewSession> {
    let leases = state.preview_leases.lock().unwrap_or_else(|e| e.into_inner());
    let now = Instant::now();
    sessions.into_iter().map(|mut item| {
        // Legacy or restarted records are history only, even if old JSON says "active".
        item.active = leases.get(&item.id).is_some_and(|lease| {
            lease.expires > now && lease.revision == item.revision &&
                item.owner.as_ref().is_some_and(|owner| owner.is_current(&state.session_store))
        });
        item.attached = item.active;
        item
    }).collect()
}

async fn list_webpreview_sessions(
    State(state): State<ExtensionsGatewayState>,
    headers: HeaderMap,
    Query(query): Query<WebPreviewQuery>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.read().await;
    let path = state.webpreview_path(&profile);
    let loaded = match tokio::task::spawn_blocking(move || read_webpreview_store(&path)).await {
        Ok(res) => res,
        Err(err) => return reply_err(io::Error::other(err)),
    };
    match loaded {
        Ok(store) => {
            let sessions: Vec<_> = project_preview_sessions(&state, store.sessions)
                .into_iter().filter(|item| !query.active_only || item.active).collect();
            Json(json!({
                "success": true,
                "profile": profile,
                "sessions": sessions,
                "updatedAtMs": store.updated_at_ms,
            }))
            .into_response()
        }
        Err(err) => reply_err(err),
    }
}

async fn webpreview_command(
    State(state): State<ExtensionsGatewayState>,
    headers: HeaderMap,
    Json(command): Json<WebPreviewCommand>,
) -> Response {
    let target = match &command {
        WebPreviewCommand::Inspect { target }
        | WebPreviewCommand::Attach { target, .. }
        | WebPreviewCommand::Renew { target, .. }
        | WebPreviewCommand::Detach { target, .. } => target,
    };
    if let Err(err) = target.verify(&state.session_store, &headers) {
        return err_response(err);
    }
    let profile = match resolve_profile(&headers) {
        Ok(profile) if profile == target.profile => profile,
        // A command must carry exactly the canonical profile once; do not use untrusted paths.
        _ => return reply_err(invalid_input("missing or noncanonical preview profile")),
    };
    let profile = profile.as_str();
    let id = scoped_id(target);
    let lock = state.locks.for_profile(profile);
    let _guard = lock.write().await;
    if !target.is_current(&state.session_store) {
        return stale_preview();
    }

    // Renewal never creates an attachment or touches disk, nor does it extend an expired lease.
    if let WebPreviewCommand::Renew { revision, .. } = &command {
        let mut leases = state.preview_leases.lock().unwrap_or_else(|e| e.into_inner());
        let Some(lease) = leases.get_mut(&id) else { return stale_preview(); };
        let now = Instant::now();
        if lease.revision != *revision || lease.expires <= now {
            return stale_preview();
        }
        lease.expires = now + WEBPREVIEW_LEASE;
        return preview_receipt(&id, *revision, true, profile);
    }

    let path = state.webpreview_path(profile);
    let read_path = path.clone();
    let mut store = match tokio::task::spawn_blocking(move || read_webpreview_store(&read_path)).await {
        Ok(Ok(s)) => s,
        Ok(Err(err)) => return reply_err(err),
        Err(err) => return reply_err(io::Error::other(err)),
    };
    let existing = store.sessions.iter().position(|item| item.id == id && item.owner.as_ref() == Some(target));
    // An absent row is versioned by the inventory watermark. An old attach cannot recreate a
    // deleted/evicted record after a delayed response, even when the owner is still current.
    let expected = existing.map_or(store.revision, |idx| store.sessions[idx].revision);
    if matches!(&command, WebPreviewCommand::Inspect { .. }) {
        return preview_receipt(&id, expected, false, profile);
    }
    let revision = match store.revision.checked_add(1) {
        Some(next) => next,
        None => return stale_preview(),
    };
    let now = now_ms();
    let mut evicted = Vec::new();
    let attach = match &command {
        WebPreviewCommand::Attach { expected_revision, url, title, viewport, .. } => {
            if *expected_revision != expected {
                return stale_preview();
            }
            let (url, port) = match normalize_preview_url(url, None) {
                Ok(value) => value,
                Err(err) => return reply_err(err),
            };
            if !matches!(viewport.as_str(), "mobile" | "tablet" | "desktop") {
                return reply_err(invalid_input("invalid preview viewport"));
            }
            let created_at_ms = existing.map_or(now, |idx| store.sessions.remove(idx).created_at_ms);
            store.sessions.insert(0, WebPreviewSession {
                id: id.clone(), url, port, title: title.chars().take(256).collect(), viewport: viewport.clone(),
                active: false, attached: false, console_errors: 0, network_errors: 0, hmr_status: String::new(),
                color_scheme: default_color_scheme(), network_sim: default_network_sim(), label: None,
                runtime_id: Some(target.runtime_id.clone()), owner: Some(target.clone()),
                revision, created_at_ms, updated_at_ms: now,
            });
            if store.sessions.len() > MAX_WEBPREVIEW_SESSIONS {
                evicted.extend(store.sessions.drain(MAX_WEBPREVIEW_SESSIONS..).map(|item| item.id));
            }
            true
        }
        WebPreviewCommand::Detach { revision: detached, .. } => {
            let Some(idx) = existing else { return stale_preview(); };
            if *detached != expected {
                return stale_preview();
            }
            store.sessions[idx].revision = revision;
            store.sessions[idx].updated_at_ms = now;
            false
        }
        _ => unreachable!(),
    };
    store.revision = revision;
    store.updated_at_ms = now;
    match tokio::task::spawn_blocking(move || write_json_atomic(&path, &store)).await {
        Ok(Ok(())) => {}
        Ok(Err(err)) => return reply_err(err),
        Err(err) => return reply_err(io::Error::other(err)),
    }
    let mut leases = state.preview_leases.lock().unwrap_or_else(|e| e.into_inner());
    let now = Instant::now();
    leases.retain(|_, lease| lease.expires > now);
    for id in evicted {
        leases.remove(&id);
    }
    if attach {
        if !target.is_current(&state.session_store) {
            leases.remove(&id);
            return stale_preview();
        }
        leases.insert(id.clone(), PreviewLease { revision, expires: now + WEBPREVIEW_LEASE });
    } else {
        leases.remove(&id);
    }
    preview_receipt(&id, revision, attach, profile)
}

async fn delete_webpreview_session(
    State(state): State<ExtensionsGatewayState>,
    headers: HeaderMap,
    Query(query): Query<WebPreviewQuery>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let target_id = query.id.as_deref().map(str::trim).filter(|s| !s.is_empty());
    if target_id.is_none() && !query.all {
        return reply_err(invalid_input("provide ?id=<sessionId> or ?all=true"));
    }

    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;
    let path = state.webpreview_path(&profile);
    let read_path = path.clone();
    let mut store = match tokio::task::spawn_blocking(move || read_webpreview_store(&read_path)).await {
        Ok(Ok(s)) => s,
        Ok(Err(err)) => return reply_err(err),
        Err(err) => return reply_err(io::Error::other(err)),
    };

    let deleted_ids: Vec<_> = store.sessions.iter()
        .filter(|s| query.all || target_id == Some(s.id.as_str()))
        .map(|s| s.id.clone()).collect();
    let before = store.sessions.len();
    if query.all {
        store.sessions.clear();
    } else if let Some(id) = target_id {
        store.sessions.retain(|s| s.id != id);
    }
    let removed = before.saturating_sub(store.sessions.len());
    store.revision = store.revision.saturating_add(1);
    store.updated_at_ms = now_ms();
    let write_path = path.clone();
    let store_to_save = store.clone();
    match tokio::task::spawn_blocking(move || write_json_atomic(&write_path, &store_to_save)).await {
        Ok(Ok(())) => {}
        Ok(Err(err)) => return reply_err(err),
        Err(err) => return reply_err(io::Error::other(err)),
    }
    {
        let mut leases = state.preview_leases.lock().unwrap_or_else(|e| e.into_inner());
        for id in deleted_ids {
            leases.remove(&id);
        }
    }
    Json(json!({
        "success": true,
        "profile": profile,
        "removed": removed,
        "sessions": project_preview_sessions(&state, store.sessions),
        "updatedAtMs": store.updated_at_ms,
    }))
    .into_response()
}

// ============================================================================
// 2. DSH Peak / Off-Peak Pricing (/api/v2/dsh/pricing)
// ============================================================================

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct PerMillionRates {
    pub cache_hit: f64,
    pub cache_miss: f64,
    pub output: f64,
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct ModelPricingTable {
    canonical_id: &'static str,
    cny_off_peak: PerMillionRates,
    cny_peak: PerMillionRates,
    usd_off_peak: PerMillionRates,
    usd_peak: PerMillionRates,
}

impl ModelPricingTable {
    pub(crate) fn canonical_id(&self) -> &'static str {
        self.canonical_id
    }

    pub(crate) fn rates_for(&self, normalized_currency: &str, is_peak: bool) -> PerMillionRates {
        match (normalized_currency, is_peak) {
            ("USD", true) => self.usd_peak,
            ("USD", false) => self.usd_off_peak,
            (_, true) => self.cny_peak,
            (_, false) => self.cny_off_peak,
        }
    }
}

const FLASH_PRICING: ModelPricingTable = ModelPricingTable {
    canonical_id: "deepseek-flash",
    cny_off_peak: PerMillionRates {
        cache_hit: 0.02,
        cache_miss: 1.0,
        output: 4.0,
    },
    cny_peak: PerMillionRates {
        cache_hit: 0.04,
        cache_miss: 2.0,
        output: 8.0,
    },
    usd_off_peak: PerMillionRates {
        cache_hit: 0.003,
        cache_miss: 0.15,
        output: 0.60,
    },
    usd_peak: PerMillionRates {
        cache_hit: 0.006,
        cache_miss: 0.30,
        output: 1.20,
    },
};

const V4_PRO_PRICING: ModelPricingTable = ModelPricingTable {
    canonical_id: "deepseek-v4-pro",
    cny_off_peak: PerMillionRates {
        cache_hit: 0.15,
        cache_miss: 4.5,
        output: 13.5,
    },
    cny_peak: PerMillionRates {
        cache_hit: 0.30,
        cache_miss: 9.0,
        output: 27.0,
    },
    usd_off_peak: PerMillionRates {
        cache_hit: 0.022,
        cache_miss: 0.66,
        output: 1.98,
    },
    usd_peak: PerMillionRates {
        cache_hit: 0.044,
        cache_miss: 1.32,
        output: 3.96,
    },
};

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct DshPricingQuery {
    #[serde(default)]
    timestamp_ms: Option<i64>,
    #[serde(default)]
    model_id: Option<String>,
    #[serde(default)]
    currency: Option<String>,
    #[serde(default)]
    prompt_tokens: Option<i64>,
    #[serde(default)]
    cached_tokens: Option<i64>,
    #[serde(default)]
    cache_creation_tokens: Option<i64>,
    #[serde(default)]
    output_tokens: Option<i64>,
    #[serde(default)]
    reasoning_tokens: Option<i64>,
    #[serde(default)]
    total_tokens: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct DshPricingWindow {
    pub timestamp_ms: i64,
    pub is_peak: bool,
    pub window: String,
    pub multiplier: f64,
    pub is_weekend: bool,
    pub is_holiday: bool,
    pub beijing_date: String,
    pub beijing_hour: u32,
    pub peak_windows_beijing: Vec<String>,
    pub peak_windows_utc: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct DshPricingEstimate {
    pub model_canonical_id: String,
    pub currency: String,
    pub rates_per_million: PerMillionRates,
    pub estimated_cost: Option<f64>,
}

pub(crate) fn normalize_pricing_currency(currency: &str) -> Option<&'static str> {
    match currency.trim().to_ascii_uppercase().as_str() {
        "USD" => Some("USD"),
        "CNY" | "RMB" => Some("CNY"),
        _ => None,
    }
}

pub(crate) fn resolve_model_pricing(raw_model_id: &str) -> Option<ModelPricingTable> {
    let trimmed = raw_model_id.trim();
    if trimmed.is_empty() {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    let model_part = if let Some((provider, rest)) = lower.split_once(':') {
        if provider != "deepseek-account" && provider != "deepseek" {
            return None;
        }
        rest
    } else {
        lower.as_str()
    };
    match model_part {
        "deepseek-flash"
        | "deepseek-v4-flash"
        | "deepseek-v4-flash-vision-exp"
        | "deepseek-v4.1-flash"
        | "deepseek-v4.1-flash-1214" => Some(FLASH_PRICING),
        "deepseek-v4-pro" | "deepseek-v4-pro-0813" => Some(V4_PRO_PRICING),
        _ => None,
    }
}

pub(crate) fn evaluate_pricing_window_checked(timestamp_ms: i64) -> Option<DshPricingWindow> {
    let utc = DateTime::from_timestamp_millis(timestamp_ms)?;
    let beijing_tz = FixedOffset::east_opt(BEIJING_OFFSET_SECS).expect("valid UTC+8 offset");
    let bjt = utc.with_timezone(&beijing_tz);
    let weekday = bjt.weekday();
    let is_weekend = matches!(weekday, Weekday::Sat | Weekday::Sun);
    let beijing_date = format!("{:04}-{:02}-{:02}", bjt.year(), bjt.month(), bjt.day());
    let is_holiday = CHINA_PUBLIC_HOLIDAYS.contains(&beijing_date.as_str());
    let beijing_hour = bjt.hour();
    let is_peak = !is_weekend
        && !is_holiday
        && ((9..=11).contains(&beijing_hour) || (14..=17).contains(&beijing_hour));

    Some(DshPricingWindow {
        timestamp_ms,
        is_peak,
        window: if is_peak { "peak" } else { "off_peak" }.to_owned(),
        multiplier: if is_peak { 1.0 } else { 0.5 },
        is_weekend,
        is_holiday,
        beijing_date,
        beijing_hour,
        peak_windows_beijing: vec!["09:00-12:00".to_owned(), "14:00-18:00".to_owned()],
        peak_windows_utc: vec!["01:00-04:00".to_owned(), "06:00-10:00".to_owned()],
    })
}

pub(crate) fn evaluate_pricing_window(timestamp_ms: i64) -> DshPricingWindow {
    evaluate_pricing_window_checked(timestamp_ms).unwrap_or_else(|| {
        let fallback_ms = now_ms();
        let mut win = evaluate_pricing_window_checked(fallback_ms)
            .expect("current timestamp must be valid");
        win.timestamp_ms = timestamp_ms;
        win
    })
}

fn estimate_model_cost(
    model_id: &str,
    currency: &str,
    window: &DshPricingWindow,
    query: &DshPricingQuery,
) -> Option<DshPricingEstimate> {
    let table = resolve_model_pricing(model_id)?;
    let normalized_currency = normalize_pricing_currency(currency)?;
    let rates = table.rates_for(normalized_currency, window.is_peak);

    let has_tokens = query.prompt_tokens.is_some()
        || query.cached_tokens.is_some()
        || query.cache_creation_tokens.is_some()
        || query.output_tokens.is_some()
        || query.reasoning_tokens.is_some();

    let estimated_cost = if has_tokens
        && (PRICING_EFFECTIVE_START_MS..PRICING_EFFECTIVE_END_MS).contains(&window.timestamp_ms)
    {
        let prompt = query.prompt_tokens.unwrap_or(0);
        let cached = query.cached_tokens.unwrap_or(0);
        let cache_create = query.cache_creation_tokens.unwrap_or(0);
        let output = query.output_tokens.unwrap_or(0);
        let reasoning = query.reasoning_tokens.unwrap_or(0);
        let total = query.total_tokens.unwrap_or(0);
        if prompt < 0 || cached < 0 || cache_create < 0 || output < 0 || reasoning < 0 || total < 0
        {
            None
        } else {
            let cache_hit = cached;
            let cache_miss = prompt + cache_create;
            let combined = cache_hit + cache_miss + output;
            let billable_output = if reasoning > 0 && total == combined + reasoning {
                output + reasoning
            } else {
                output
            };
            if cache_hit == 0 && cache_miss == 0 && billable_output == 0 {
                None
            } else {
                let cost = (cache_hit as f64 * rates.cache_hit
                    + cache_miss as f64 * rates.cache_miss
                    + billable_output as f64 * rates.output)
                    / 1_000_000.0;
                (cost.is_finite() && cost >= 0.0).then_some(cost)
            }
        }
    } else {
        None
    };

    Some(DshPricingEstimate {
        model_canonical_id: table.canonical_id.to_owned(),
        currency: normalized_currency.to_owned(),
        rates_per_million: rates,
        estimated_cost,
    })
}

async fn get_dsh_pricing(Query(query): Query<DshPricingQuery>) -> Response {
    let ts = query.timestamp_ms.unwrap_or_else(now_ms);
    let currency = query.currency.as_deref().unwrap_or("CNY");
    let window = evaluate_pricing_window(ts);
    let estimate = query
        .model_id
        .as_deref()
        .and_then(|id| estimate_model_cost(id, currency, &window, &query));

    Json(json!({
        "success": true,
        "window": window,
        "estimate": estimate,
        "models": [
            {
                "canonicalId": FLASH_PRICING.canonical_id,
                "cnyOffPeak": FLASH_PRICING.cny_off_peak,
                "cnyPeak": FLASH_PRICING.cny_peak,
                "usdOffPeak": FLASH_PRICING.usd_off_peak,
                "usdPeak": FLASH_PRICING.usd_peak,
            },
            {
                "canonicalId": V4_PRO_PRICING.canonical_id,
                "cnyOffPeak": V4_PRO_PRICING.cny_off_peak,
                "cnyPeak": V4_PRO_PRICING.cny_peak,
                "usdOffPeak": V4_PRO_PRICING.usd_off_peak,
                "usdPeak": V4_PRO_PRICING.usd_peak,
            }
        ],
    }))
    .into_response()
}

#[cfg(test)]
#[path = "extensions_webpreview_tests.rs"]
mod preview_tests;

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn evaluates_dsh_peak_and_off_peak_windows_including_holidays() {
        // 2026-08-18 is Tuesday; 10:30 Beijing Time = 02:30 UTC -> peak
        let peak_ts = DateTime::parse_from_rfc3339("2026-08-18T10:30:00+08:00")
            .unwrap()
            .timestamp_millis();
        let peak = evaluate_pricing_window(peak_ts);
        assert!(peak.is_peak);
        assert_eq!(peak.multiplier, 1.0);
        assert_eq!(peak.window, "peak");

        // 2026-08-18 12:30 Beijing Time -> lunch break -> off_peak
        let lunch_ts = DateTime::parse_from_rfc3339("2026-08-18T12:30:00+08:00")
            .unwrap()
            .timestamp_millis();
        let lunch = evaluate_pricing_window(lunch_ts);
        assert!(!lunch.is_peak);
        assert_eq!(lunch.multiplier, 0.5);

        // 2026-10-01 (Thursday, National Day holiday) 10:00 Beijing Time -> off_peak
        let holiday_ts = DateTime::parse_from_rfc3339("2026-10-01T10:00:00+08:00")
            .unwrap()
            .timestamp_millis();
        let holiday = evaluate_pricing_window(holiday_ts);
        assert!(holiday.is_holiday);
        assert!(!holiday.is_peak);
        assert_eq!(holiday.multiplier, 0.5);

        // Weekend (2026-08-22 Saturday) 10:00 Beijing Time -> off_peak
        let sat_ts = DateTime::parse_from_rfc3339("2026-08-22T10:00:00+08:00")
            .unwrap()
            .timestamp_millis();
        let sat = evaluate_pricing_window_checked(sat_ts).unwrap();
        assert!(sat.is_weekend);
        assert!(!sat.is_peak);

        // 2027 holiday (2027-02-05) 15:00 Beijing Time -> off_peak
        let h2027_ts = DateTime::parse_from_rfc3339("2027-02-05T15:00:00+08:00")
            .unwrap()
            .timestamp_millis();
        let h2027 = evaluate_pricing_window_checked(h2027_ts).unwrap();
        assert!(h2027.is_holiday);
        assert!(!h2027.is_peak);

        // Exact boundary hours on weekday 2026-08-18
        for (hms, expected_peak) in [
            ("08:59:59", false),
            ("09:00:00", true),
            ("11:59:59", true),
            ("12:00:00", false),
            ("13:59:59", false),
            ("14:00:00", true),
            ("17:59:59", true),
            ("18:00:00", false),
        ] {
            let ts = DateTime::parse_from_rfc3339(&format!("2026-08-18T{hms}+08:00"))
                .unwrap()
                .timestamp_millis();
            assert_eq!(evaluate_pricing_window_checked(ts).unwrap().is_peak, expected_peak, "boundary {hms}");
        }

        assert!(evaluate_pricing_window_checked(i64::MAX).is_none());
        assert_eq!(normalize_pricing_currency(" rmb "), Some("CNY"));
        assert_eq!(normalize_pricing_currency("usd"), Some("USD"));
        assert_eq!(normalize_pricing_currency("EUR"), None);
        assert_eq!(resolve_model_pricing("deepseek-account:deepseek-v4.1-flash").unwrap().canonical_id(), "deepseek-flash");
        assert_eq!(resolve_model_pricing("deepseek:deepseek-v4-pro-0813").unwrap().canonical_id(), "deepseek-v4-pro");
        assert!(resolve_model_pricing("openai:deepseek-flash").is_none());
    }

    #[test]
    fn enforces_loopback_and_persists_webpreview_session() {
        let (url, port) = normalize_preview_url("localhost:5173/app", None).unwrap();
        assert_eq!(url, "http://localhost:5173/app");
        assert_eq!(port, Some(5173));
        assert!(normalize_preview_url("https://example.com:8080", None).is_err());

        let dir = tempdir().unwrap();
        let path = dir.path().join("default.json");
        let store = WebPreviewStore {
            sessions: vec![WebPreviewSession {
                id: "port-5173".to_owned(),
                url,
                port,
                title: "Vite".to_owned(),
                viewport: "mobile".to_owned(),
                active: true,
                attached: true,
                console_errors: 0,
                network_errors: 0,
                hmr_status: "connected".to_owned(),
                color_scheme: "system".to_owned(),
                network_sim: "normal".to_owned(),
                label: None,
                runtime_id: None,
                owner: None,
                revision: 0,
                created_at_ms: 1,
                updated_at_ms: 1,
            }],
            revision: 0,
            updated_at_ms: 1,
        };
        write_json_atomic(&path, &store).unwrap();
        let loaded = read_webpreview_store(&path).unwrap();
        assert_eq!(loaded.sessions.len(), 1);
        assert_eq!(loaded.sessions[0].id, "port-5173");
    }
}
