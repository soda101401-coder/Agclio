//! Unified v2 gateway for local WebPreview session tracking, DeepSeek (DSH)
//! peak/off-peak pricing windows, and plugin/extension marketplace cache &
//! installed state under `<home_dir>/.agclio/`.

use super::storage::{reply_err, resolve_profile, write_json_atomic, ProfileLocks};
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
    fs, io,
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};
use url::Url;

const MAX_BODY_BYTES: usize = 1024 * 1024;
const MAX_WEBPREVIEW_SESSIONS: usize = 32;
const MARKETPLACE_TTL_MS: i64 = 15 * 60 * 1000;
const BEIJING_OFFSET_SECS: i32 = 8 * 3600;
const PRICING_EFFECTIVE_START_MS: i64 = 1_786_896_000_000; // 2026-08-17 00:00:00 UTC+8
const PRICING_EFFECTIVE_END_MS: i64 = 1_830_268_800_000; // 2028-01-01 00:00:00 UTC+8

const MARKETPLACE_SOURCES: &[(&str, &str)] = &[
    (
        "antigravity-plugins-official",
        "https://www.gstatic.com/antigravity/plugins/marketplace.json",
    ),
    (
        "antigravity-plugins-partners",
        "https://www.gstatic.com/antigravity/plugins-partners/marketplace.json",
    ),
];

/// Statutory Chinese public holidays (YYYY-MM-DD in Asia/Shanghai) billed at
/// off-peak rates all day, matching `DeepSeekTokenPricing.kt`.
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

fn default_true() -> bool {
    true
}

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
}

impl ExtensionsGatewayState {
    fn new(home_dir: PathBuf) -> Self {
        let http = Client::builder()
            .timeout(Duration::from_secs(12))
            .user_agent("Agclio-LocalBridge/2.0")
            .build()
            .unwrap_or_else(|_| Client::new());
        Self {
            home_dir,
            locks: ProfileLocks::new(),
            http: Arc::new(http),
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

    fn marketplace_installed_path(&self, profile: &str) -> PathBuf {
        self.home_dir
            .join(".agclio")
            .join("marketplace")
            .join(format!("installed_{profile}.json"))
    }
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(home_dir: PathBuf) -> Router<S> {
    let state = ExtensionsGatewayState::new(home_dir);
    Router::new()
        .route(
            "/api/v2/webpreview/sessions",
            get(list_webpreview_sessions)
                .post(upsert_webpreview_session)
                .delete(delete_webpreview_session)
                .layer(DefaultBodyLimit::max(MAX_BODY_BYTES)),
        )
        .route("/api/v2/dsh/pricing", get(get_dsh_pricing))
        .route(
            "/api/v2/extensions/marketplace",
            get(get_marketplace)
                .post(mutate_marketplace)
                .layer(DefaultBodyLimit::max(MAX_BODY_BYTES)),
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
    #[serde(default = "default_true")]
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

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct UpsertWebPreviewRequest {
    #[serde(default)]
    id: Option<String>,
    url: String,
    #[serde(default)]
    port: Option<u16>,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    viewport: Option<String>,
    #[serde(default)]
    active: Option<bool>,
    #[serde(default)]
    attached: Option<bool>,
    #[serde(default)]
    console_errors: Option<u32>,
    #[serde(default)]
    network_errors: Option<u32>,
    #[serde(default)]
    hmr_status: Option<String>,
    #[serde(default)]
    color_scheme: Option<String>,
    #[serde(default)]
    network_sim: Option<String>,
    #[serde(default)]
    label: Option<String>,
    #[serde(default)]
    runtime_id: Option<String>,
}

#[derive(Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct WebPreviewStore {
    #[serde(default)]
    sessions: Vec<WebPreviewSession>,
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
    let resolved_port = parsed.port().or(explicit_port);
    Ok((parsed.to_string(), resolved_port))
}

fn derive_session_id(id: Option<&str>, port: Option<u16>, url: &str) -> String {
    if let Some(explicit) = id.map(str::trim).filter(|s| !s.is_empty()) {
        return explicit.to_owned();
    }
    if let Some(p) = port {
        return format!("port-{p}");
    }
    format!("url-{}", fnv1a_short(url))
}

fn fnv1a_short(input: &str) -> String {
    let mut hash: u64 = 0xcbf29ce484222325;
    for b in input.as_bytes() {
        hash ^= *b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    format!("{:08x}", (hash & 0xffff_ffff) as u32)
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
    match read_webpreview_store(&state.webpreview_path(&profile)) {
        Ok(store) => {
            let sessions: Vec<WebPreviewSession> = if query.active_only {
                store.sessions.into_iter().filter(|s| s.active).collect()
            } else {
                store.sessions
            };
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

async fn upsert_webpreview_session(
    State(state): State<ExtensionsGatewayState>,
    headers: HeaderMap,
    Json(req): Json<UpsertWebPreviewRequest>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let (normalized_url, resolved_port) = match normalize_preview_url(&req.url, req.port) {
        Ok(v) => v,
        Err(err) => return reply_err(err),
    };
    let session_id = derive_session_id(req.id.as_deref(), resolved_port, &normalized_url);
    let now = now_ms();

    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;
    let path = state.webpreview_path(&profile);
    let mut store = match read_webpreview_store(&path) {
        Ok(s) => s,
        Err(err) => return reply_err(err),
    };

    let session = if let Some(existing) = store.sessions.iter_mut().find(|s| s.id == session_id) {
        existing.url = normalized_url;
        existing.port = resolved_port;
        if let Some(title) = req.title {
            existing.title = title;
        }
        if let Some(viewport) = req.viewport {
            existing.viewport = viewport;
        }
        if let Some(active) = req.active {
            existing.active = active;
        }
        if let Some(attached) = req.attached {
            existing.attached = attached;
        }
        if let Some(ce) = req.console_errors {
            existing.console_errors = ce;
        }
        if let Some(ne) = req.network_errors {
            existing.network_errors = ne;
        }
        if let Some(hmr) = req.hmr_status {
            existing.hmr_status = hmr;
        }
        if let Some(cs) = req.color_scheme {
            existing.color_scheme = cs;
        }
        if let Some(ns) = req.network_sim {
            existing.network_sim = ns;
        }
        if req.label.is_some() {
            existing.label = req.label;
        }
        if req.runtime_id.is_some() {
            existing.runtime_id = req.runtime_id;
        }
        existing.updated_at_ms = now;
        existing.clone()
    } else {
        let created = WebPreviewSession {
            id: session_id,
            url: normalized_url,
            port: resolved_port,
            title: req.title.unwrap_or_default(),
            viewport: req.viewport.unwrap_or_else(default_viewport),
            active: req.active.unwrap_or(true),
            attached: req.attached.unwrap_or(false),
            console_errors: req.console_errors.unwrap_or(0),
            network_errors: req.network_errors.unwrap_or(0),
            hmr_status: req.hmr_status.unwrap_or_default(),
            color_scheme: req.color_scheme.unwrap_or_else(default_color_scheme),
            network_sim: req.network_sim.unwrap_or_else(default_network_sim),
            label: req.label,
            runtime_id: req.runtime_id,
            created_at_ms: now,
            updated_at_ms: now,
        };
        store.sessions.insert(0, created.clone());
        store.sessions.truncate(MAX_WEBPREVIEW_SESSIONS);
        created
    };

    store.updated_at_ms = now;
    if let Err(err) = write_json_atomic(&path, &store) {
        return reply_err(err);
    }
    Json(json!({
        "success": true,
        "profile": profile,
        "session": session,
        "sessions": store.sessions,
        "updatedAtMs": store.updated_at_ms,
    }))
    .into_response()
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
    let mut store = match read_webpreview_store(&path) {
        Ok(s) => s,
        Err(err) => return reply_err(err),
    };

    let before = store.sessions.len();
    if query.all {
        store.sessions.clear();
    } else if let Some(id) = target_id {
        store.sessions.retain(|s| s.id != id);
    }
    let removed = before.saturating_sub(store.sessions.len());
    store.updated_at_ms = now_ms();
    if let Err(err) = write_json_atomic(&path, &store) {
        return reply_err(err);
    }
    Json(json!({
        "success": true,
        "profile": profile,
        "removed": removed,
        "sessions": store.sessions,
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
struct ModelPricingTable {
    canonical_id: &'static str,
    cny_off_peak: PerMillionRates,
    cny_peak: PerMillionRates,
    usd_off_peak: PerMillionRates,
    usd_peak: PerMillionRates,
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

fn resolve_model_pricing(raw_model_id: &str) -> Option<ModelPricingTable> {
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

pub(crate) fn evaluate_pricing_window(timestamp_ms: i64) -> DshPricingWindow {
    let utc = DateTime::from_timestamp_millis(timestamp_ms).unwrap_or_else(Utc::now);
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

    DshPricingWindow {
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
    }
}

fn estimate_model_cost(
    model_id: &str,
    currency: &str,
    window: &DshPricingWindow,
    query: &DshPricingQuery,
) -> Option<DshPricingEstimate> {
    let table = resolve_model_pricing(model_id)?;
    let normalized_currency = match currency.trim().to_ascii_uppercase().as_str() {
        "USD" => "USD",
        "CNY" | "RMB" => "CNY",
        _ => return None,
    };
    let rates = match (normalized_currency, window.is_peak) {
        ("USD", true) => table.usd_peak,
        ("USD", false) => table.usd_off_peak,
        (_, true) => table.cny_peak,
        (_, false) => table.cny_off_peak,
    };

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

// ============================================================================
// 3. Extensions / Plugins Marketplace (/api/v2/extensions/marketplace)
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct MarketplaceExtensionDto {
    pub id: String,
    pub name: String,
    pub source: String,
    #[serde(default)]
    pub description: Option<String>,
    #[serde(default)]
    pub version: Option<String>,
    #[serde(default)]
    pub author: Option<String>,
    #[serde(default)]
    pub category: Option<String>,
    #[serde(default)]
    pub homepage: Option<String>,
    #[serde(default)]
    pub installed: bool,
    #[serde(default)]
    pub enabled: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct InstalledExtensionRecord {
    pub id: String,
    pub source: String,
    #[serde(default)]
    pub version: Option<String>,
    #[serde(default = "default_true")]
    pub enabled: bool,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct MarketplaceCacheFile {
    #[serde(default)]
    fetched_at_ms: i64,
    #[serde(default)]
    entries: Vec<MarketplaceExtensionDto>,
}

#[derive(Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct InstalledExtensionsStore {
    #[serde(default)]
    installed: Vec<InstalledExtensionRecord>,
    #[serde(default)]
    updated_at_ms: i64,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct MarketplaceQuery {
    #[serde(default)]
    source: Option<String>,
    #[serde(default)]
    query: Option<String>,
    #[serde(default)]
    refresh: bool,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct MarketplaceMutationRequest {
    /// One of `"install"`, `"uninstall"`, `"enable"`, `"disable"`, `"sync"`.
    pub action: String,
    #[serde(default)]
    pub id: Option<String>,
    #[serde(default)]
    pub source: Option<String>,
    #[serde(default)]
    pub version: Option<String>,
    #[serde(default)]
    pub installed: Option<Vec<InstalledExtensionRecord>>,
}

fn read_installed_store(path: &Path) -> io::Result<InstalledExtensionsStore> {
    match fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes).map_err(io::Error::other),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(InstalledExtensionsStore::default()),
        Err(err) => Err(err),
    }
}

fn read_marketplace_cache(path: &Path) -> Option<MarketplaceCacheFile> {
    let bytes = fs::read(path).ok()?;
    serde_json::from_slice(&bytes).ok()
}

fn parse_marketplace_payload(source: &str, raw: &Value) -> Vec<MarketplaceExtensionDto> {
    let items = raw
        .as_array()
        .or_else(|| raw.get("plugins").and_then(Value::as_array))
        .or_else(|| raw.get("extensions").and_then(Value::as_array))
        .or_else(|| raw.get("items").and_then(Value::as_array));
    let Some(arr) = items else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|item| {
            let id = item
                .get("id")
                .or_else(|| item.get("name"))
                .and_then(Value::as_str)?
                .trim()
                .to_owned();
            if id.is_empty() {
                return None;
            }
            let name = item
                .get("displayName")
                .or_else(|| item.get("title"))
                .or_else(|| item.get("name"))
                .and_then(Value::as_str)
                .filter(|s| !s.trim().is_empty())
                .unwrap_or(&id)
                .to_owned();
            Some(MarketplaceExtensionDto {
                id,
                name,
                source: source.to_owned(),
                description: item
                    .get("description")
                    .and_then(Value::as_str)
                    .map(str::to_owned),
                version: item
                    .get("version")
                    .and_then(Value::as_str)
                    .map(str::to_owned),
                author: item
                    .get("author")
                    .and_then(Value::as_str)
                    .map(str::to_owned),
                category: item
                    .get("category")
                    .and_then(Value::as_str)
                    .map(str::to_owned),
                homepage: item
                    .get("homepage")
                    .or_else(|| item.get("url"))
                    .and_then(Value::as_str)
                    .map(str::to_owned),
                installed: false,
                enabled: false,
            })
        })
        .collect()
}

async fn load_marketplace_source(
    state: &ExtensionsGatewayState,
    source: &str,
    url: &str,
    force_refresh: bool,
) -> (Vec<MarketplaceExtensionDto>, bool) {
    let cache_path = state.marketplace_cache_path(source);
    let now = now_ms();
    if !force_refresh {
        if let Some(cached) = read_marketplace_cache(&cache_path) {
            if now.saturating_sub(cached.fetched_at_ms) < MARKETPLACE_TTL_MS {
                return (cached.entries, true);
            }
        }
    }

    if let Ok(resp) = state.http.get(url).send().await {
        if resp.status().is_success() {
            if let Ok(val) = resp.json::<Value>().await {
                let entries = parse_marketplace_payload(source, &val);
                let _ = write_json_atomic(
                    &cache_path,
                    &MarketplaceCacheFile {
                        fetched_at_ms: now,
                        entries: entries.clone(),
                    },
                );
                return (entries, false);
            }
        }
    }

    if let Some(stale) = read_marketplace_cache(&cache_path) {
        return (stale.entries, true);
    }
    (Vec::new(), false)
}

async fn get_marketplace(
    State(state): State<ExtensionsGatewayState>,
    headers: HeaderMap,
    Query(query): Query<MarketplaceQuery>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let installed_store = match read_installed_store(&state.marketplace_installed_path(&profile)) {
        Ok(s) => s,
        Err(err) => return reply_err(err),
    };

    let selected_source = query
        .source
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let mut all_entries = Vec::new();
    let mut from_cache = true;

    for &(src, url) in MARKETPLACE_SOURCES {
        if selected_source.is_some_and(|want| want != src) {
            continue;
        }
        let (entries, cached) = load_marketplace_source(&state, src, url, query.refresh).await;
        if !cached {
            from_cache = false;
        }
        all_entries.extend(entries);
    }

    for entry in &mut all_entries {
        if let Some(rec) = installed_store
            .installed
            .iter()
            .find(|r| r.id == entry.id && (r.source.is_empty() || r.source == entry.source))
        {
            entry.installed = true;
            entry.enabled = rec.enabled;
        }
    }

    if let Some(needle) = query
        .query
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_ascii_lowercase)
    {
        all_entries.retain(|e| {
            e.id.to_ascii_lowercase().contains(&needle)
                || e.name.to_ascii_lowercase().contains(&needle)
                || e.description
                    .as_deref()
                    .is_some_and(|d| d.to_ascii_lowercase().contains(&needle))
        });
    }

    Json(json!({
        "success": true,
        "profile": profile,
        "fromCache": from_cache,
        "entries": all_entries,
        "installed": installed_store.installed,
    }))
    .into_response()
}

async fn mutate_marketplace(
    State(state): State<ExtensionsGatewayState>,
    headers: HeaderMap,
    Json(req): Json<MarketplaceMutationRequest>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let action = req.action.trim().to_ascii_lowercase();
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;
    let path = state.marketplace_installed_path(&profile);
    let mut store = match read_installed_store(&path) {
        Ok(s) => s,
        Err(err) => return reply_err(err),
    };
    let ts = now_ms();

    match action.as_str() {
        "install" => {
            let id = match req.id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                Some(id) => id.to_owned(),
                None => return reply_err(invalid_input("missing extension id")),
            };
            let source = req
                .source
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or(MARKETPLACE_SOURCES[0].0)
                .to_owned();
            store.installed.retain(|r| r.id != id);
            store.installed.push(InstalledExtensionRecord {
                id,
                source,
                version: req.version,
                enabled: true,
                updated_at_ms: ts,
            });
        }
        "uninstall" | "remove" => {
            let id = match req.id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                Some(id) => id,
                None => return reply_err(invalid_input("missing extension id")),
            };
            store.installed.retain(|r| r.id != id);
        }
        "enable" | "disable" => {
            let id = match req.id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                Some(id) => id,
                None => return reply_err(invalid_input("missing extension id")),
            };
            let want_enabled = action == "enable";
            if let Some(rec) = store.installed.iter_mut().find(|r| r.id == id) {
                rec.enabled = want_enabled;
                rec.updated_at_ms = ts;
            } else {
                return (
                    StatusCode::NOT_FOUND,
                    Json(json!({ "success": false, "error": format!("extension not installed: {id}") })),
                )
                    .into_response();
            }
        }
        "sync" => {
            store.installed = req.installed.unwrap_or_default();
        }
        _ => {
            return reply_err(invalid_input(format!(
                "unsupported marketplace action: {action}"
            )))
        }
    }

    store.updated_at_ms = ts;
    if let Err(err) = write_json_atomic(&path, &store) {
        return reply_err(err);
    }
    Json(json!({
        "success": true,
        "profile": profile,
        "installed": store.installed,
        "updatedAtMs": store.updated_at_ms,
    }))
    .into_response()
}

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
                created_at_ms: 1,
                updated_at_ms: 1,
            }],
            updated_at_ms: 1,
        };
        write_json_atomic(&path, &store).unwrap();
        let loaded = read_webpreview_store(&path).unwrap();
        assert_eq!(loaded.sessions.len(), 1);
        assert_eq!(loaded.sessions[0].id, "port-5173");
    }
}
