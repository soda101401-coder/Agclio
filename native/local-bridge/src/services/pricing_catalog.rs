//! Rust SSOT for online community LLM model pricing (`models.dev` primary + LiteLLM fallback)
//! and daily USD->CNY FX (`frankfurter` primary + `open.er-api` fallback) with 24h local cache.
use crate::session_runtime::types::now_ms;
use axum::{
    Json, Router,
    extract::{Query, State},
    http::{StatusCode, header},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    collections::{BTreeMap, HashMap},
    fs, io,
    path::{Path, PathBuf},
    sync::{
        Arc, RwLock,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};

const SOURCE_MODELS_DEV: &str = "models.dev";
const SOURCE_LITELLM: &str = "litellm";
const SOURCE_FRANKFURTER: &str = "frankfurter";
const SOURCE_OPEN_ER_API: &str = "open.er-api";

const URL_MODELS_DEV: &str = "https://models.dev/api.json";
const URL_LITELLM: &str =
    "https://raw.githubusercontent.com/BerriAI/litellm/main/model_prices_and_context_window.json";
const URL_FX_FRANKFURTER: &str = "https://api.frankfurter.app/latest?from=USD&to=CNY";
const URL_FX_OPEN_ER_API: &str = "https://open.er-api.com/v6/latest/USD";

const REFRESH_INTERVAL_MS: i64 = 24 * 60 * 60 * 1000;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(15);
const MAX_RESPONSE_BYTES: usize = 16 * 1024 * 1024;
const CACHE_FILE_NAME: &str = "public_model_pricing_v1.json";

const CANONICAL_PROVIDERS: &[&str] = &[
    "openai",
    "anthropic",
    "google",
    "deepseek",
    "xai",
    "mistral",
    "alibaba",
    "moonshotai",
    "zhipuai",
    "minimax",
    "cohere",
    "perplexity",
    "meta",
];

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelTokenRates {
    pub input_per_million: f64,
    pub output_per_million: f64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cache_read_per_million: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cache_write_per_million: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reasoning_per_million: Option<f64>,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelPricingSnapshot {
    #[serde(default)]
    pub scoped_rates: BTreeMap<String, ModelTokenRates>,
    #[serde(default)]
    pub bare_rates: BTreeMap<String, ModelTokenRates>,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub source: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub etag: Option<String>,
}

impl ModelPricingSnapshot {
    pub fn is_empty(&self) -> bool {
        self.scoped_rates.is_empty() && self.bare_rates.is_empty()
    }

    pub fn resolve(&self, model: &str, provider_hint: Option<&str>) -> Option<ModelTokenRates> {
        let (prefix_provider, body) = split_provider_prefix(model);
        let norm = normalize_model_token(body);
        if norm.is_empty() {
            return None;
        }
        let provider = prefix_provider
            .or_else(|| provider_hint.and_then(canonical_provider))
            .or_else(|| {
                provider_hint
                    .map(|p| p.trim().to_ascii_lowercase())
                    .filter(|p| !p.is_empty())
            });
        if let Some(ref p) = provider {
            let scoped_key = format!("{p}/{norm}");
            if let Some(rates) = self.scoped_rates.get(&scoped_key) {
                return Some(rates.clone());
            }
        }
        self.bare_rates.get(&norm).cloned()
    }

    /// Computes 5-dimension disjoint equivalent API USD cost; returns `None` if model is unknown.
    pub(crate) fn estimate_cost_usd(
        &self,
        provider: &str,
        model: Option<&str>,
        uncached_input: u64,
        visible_output: u64,
        reasoning_output: u64,
        cache_read_input: u64,
        cache_write_input: u64,
    ) -> Option<f64> {
        let model = model.map(str::trim).filter(|m| !m.is_empty())?;
        let rates = self.resolve(model, Some(provider))?;
        let r_cache_read = rates.cache_read_per_million.unwrap_or(rates.input_per_million);
        let r_cache_write = rates.cache_write_per_million.unwrap_or(rates.input_per_million);
        let r_reasoning = rates.reasoning_per_million.unwrap_or(rates.output_per_million);
        let total = (uncached_input as f64 * rates.input_per_million
            + cache_read_input as f64 * r_cache_read
            + cache_write_input as f64 * r_cache_write
            + visible_output as f64 * rates.output_per_million
            + reasoning_output as f64 * r_reasoning)
            / 1_000_000.0;
        (total.is_finite() && total > 0.0).then_some(total)
    }
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FxRateSnapshot {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub usd_to_cny: Option<f64>,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub rate_date: String,
    #[serde(default)]
    pub source: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PersistedCatalog {
    #[serde(default)]
    version: u32,
    #[serde(default)]
    pricing: ModelPricingSnapshot,
    #[serde(default)]
    fx: FxRateSnapshot,
}

#[derive(Clone)]
pub(crate) struct PricingService {
    cache_path: PathBuf,
    state: Arc<RwLock<PersistedCatalog>>,
    refreshing: Arc<AtomicBool>,
    client: reqwest::Client,
}

impl PricingService {
    pub(crate) fn new(home_dir: PathBuf) -> Self {
        let root = home_dir.canonicalize().unwrap_or(home_dir);
        let cache_path = root.join("agent-data").join("pricing").join(CACHE_FILE_NAME);
        let initial = read_persisted(&cache_path).unwrap_or(PersistedCatalog {
            version: 1,
            pricing: ModelPricingSnapshot::default(),
            fx: FxRateSnapshot::default(),
        });
        let client = reqwest::Client::builder()
            .connect_timeout(CONNECT_TIMEOUT)
            .timeout(REQUEST_TIMEOUT)
            .user_agent("Agclio-LocalBridge/1.0")
            .build()
            .unwrap_or_else(|_| reqwest::Client::new());
        Self {
            cache_path,
            state: Arc::new(RwLock::new(initial)),
            refreshing: Arc::new(AtomicBool::new(false)),
            client,
        }
    }

    fn snapshot(&self) -> PersistedCatalog {
        self.state.read().unwrap_or_else(|e| e.into_inner()).clone()
    }

    pub(crate) fn pricing_snapshot(&self) -> ModelPricingSnapshot {
        self.state
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .pricing
            .clone()
    }

    pub(crate) fn is_stale(&self) -> bool {
        let now = now_ms();
        let current = self.snapshot();
        current.pricing.is_empty()
            || (now.saturating_sub(current.pricing.updated_at_ms) >= REFRESH_INTERVAL_MS)
            || current.fx.usd_to_cny.is_none()
            || (now.saturating_sub(current.fx.updated_at_ms) >= REFRESH_INTERVAL_MS)
    }

    pub(crate) fn spawn_background_refresh(&self) {
        if !self.is_stale() {
            return;
        }
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            let svc = self.clone();
            handle.spawn(async move {
                let _ = svc.refresh_if_needed(false).await;
            });
        }
    }

    async fn refresh_if_needed(&self, force: bool) -> PersistedCatalog {
        let now = now_ms();
        let current = self.snapshot();
        let pricing_stale = force
            || current.pricing.is_empty()
            || (now.saturating_sub(current.pricing.updated_at_ms) >= REFRESH_INTERVAL_MS);
        let fx_stale = force
            || current.fx.usd_to_cny.is_none()
            || (now.saturating_sub(current.fx.updated_at_ms) >= REFRESH_INTERVAL_MS);
        if !pricing_stale && !fx_stale {
            return current;
        }
        if self
            .refreshing
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return current;
        }
        let result = self.do_refresh(current, pricing_stale, fx_stale, now).await;
        self.refreshing.store(false, Ordering::SeqCst);
        result
    }

    async fn do_refresh(
        &self,
        mut next: PersistedCatalog,
        pricing_stale: bool,
        fx_stale: bool,
        now: i64,
    ) -> PersistedCatalog {
        let mut changed = false;
        if pricing_stale {
            let saved_etag = if next.pricing.source == SOURCE_MODELS_DEV {
                next.pricing.etag.as_deref()
            } else {
                None
            };
            if let Some(fetched) = self.fetch_url(URL_MODELS_DEV, saved_etag).await {
                if fetched.not_modified && !next.pricing.is_empty() {
                    next.pricing.updated_at_ms = now;
                    changed = true;
                } else if let Some(body) = fetched.body {
                    let mut parsed = parse_models_dev_json(&body, now);
                    if !parsed.is_empty() {
                        parsed.etag = fetched.etag;
                        next.pricing = parsed;
                        changed = true;
                    }
                }
            }
            if !changed {
                if let Some(fetched) = self.fetch_url(URL_LITELLM, None).await {
                    if let Some(body) = fetched.body {
                        let mut parsed = parse_litellm_json(&body, now);
                        if !parsed.is_empty() {
                            parsed.etag = fetched.etag;
                            next.pricing = parsed;
                            changed = true;
                        }
                    }
                }
            }
        }
        if fx_stale {
            if let Some((rate, date, src)) = self.fetch_fx().await {
                next.fx = FxRateSnapshot {
                    usd_to_cny: Some(rate),
                    updated_at_ms: now,
                    rate_date: date,
                    source: src.to_owned(),
                };
                changed = true;
            }
        }
        if changed {
            next.version = 1;
            *self.state.write().unwrap_or_else(|e| e.into_inner()) = next.clone();
            let path = self.cache_path.clone();
            let to_write = next.clone();
            let _ = tokio::task::spawn_blocking(move || write_persisted(&path, &to_write)).await;
        }
        next
    }

    async fn fetch_fx(&self) -> Option<(f64, String, &'static str)> {
        if let Some(primary) = self.fetch_url(URL_FX_FRANKFURTER, None).await {
            if let Some(body) = primary.body {
                if let Some((rate, date)) = parse_frankfurter_usd_to_cny(&body) {
                    return Some((rate, date, SOURCE_FRANKFURTER));
                }
            }
        }
        if let Some(fallback) = self.fetch_url(URL_FX_OPEN_ER_API, None).await {
            if let Some(body) = fallback.body {
                if let Some((rate, date)) = parse_open_er_api_usd_to_cny(&body) {
                    return Some((rate, date, SOURCE_OPEN_ER_API));
                }
            }
        }
        None
    }

    async fn fetch_url(&self, url: &str, if_none_match: Option<&str>) -> Option<FetchResult> {
        let mut req = self
            .client
            .get(url)
            .header(header::ACCEPT, "application/json");
        if let Some(etag) = if_none_match.filter(|s| !s.trim().is_empty()) {
            req = req.header(header::IF_NONE_MATCH, etag);
        }
        let resp = req.send().await.ok()?;
        if resp.status() == StatusCode::NOT_MODIFIED {
            return Some(FetchResult {
                body: None,
                etag: if_none_match.map(str::to_owned),
                not_modified: true,
            });
        }
        if !resp.status().is_success() {
            return None;
        }
        if resp
            .content_length()
            .is_some_and(|len| len as usize > MAX_RESPONSE_BYTES)
        {
            return None;
        }
        let etag = resp
            .headers()
            .get(header::ETAG)
            .and_then(|v| v.to_str().ok())
            .map(str::to_owned);
        let bytes = resp.bytes().await.ok()?;
        if bytes.len() > MAX_RESPONSE_BYTES {
            return None;
        }
        let body = String::from_utf8(bytes.to_vec()).ok()?;
        Some(FetchResult {
            body: Some(body),
            etag,
            not_modified: false,
        })
    }
}

struct FetchResult {
    body: Option<String>,
    etag: Option<String>,
    not_modified: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PricingQuery {
    model: Option<String>,
    provider: Option<String>,
    refresh: Option<bool>,
    force: Option<bool>,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct RefreshRequest {
    force: Option<bool>,
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(home_dir: PathBuf) -> Router<S> {
    routes_with_service(PricingService::new(home_dir))
}

pub(crate) fn routes_with_service<S: Clone + Send + Sync + 'static>(svc: PricingService) -> Router<S> {
    Router::new()
        .route("/api/v2/pricing", get(get_pricing))
        .route("/api/v2/pricing/refresh", post(post_pricing_refresh))
        .with_state(svc)
}

async fn get_pricing(
    State(svc): State<PricingService>,
    Query(query): Query<PricingQuery>,
) -> Response {
    let catalog = if query.refresh == Some(true) || query.force == Some(true) {
        svc.refresh_if_needed(query.force == Some(true)).await
    } else {
        svc.snapshot()
    };
    if let Some(model) = query.model.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        let resolved = catalog.pricing.resolve(model, query.provider.as_deref());
        return Json(json!({
            "success": true,
            "model": model,
            "provider": query.provider,
            "resolved": resolved,
            "pricingMeta": {
                "updatedAtMs": catalog.pricing.updated_at_ms,
                "source": catalog.pricing.source,
                "scopedCount": catalog.pricing.scoped_rates.len(),
                "bareCount": catalog.pricing.bare_rates.len(),
            },
            "fx": catalog.fx,
        }))
        .into_response();
    }
    Json(json!({
        "success": true,
        "pricing": catalog.pricing,
        "fx": catalog.fx,
    }))
    .into_response()
}

async fn post_pricing_refresh(
    State(svc): State<PricingService>,
    body: Option<Json<RefreshRequest>>,
) -> Response {
    let force = body.and_then(|Json(b)| b.force).unwrap_or(false);
    let catalog = svc.refresh_if_needed(force).await;
    Json(json!({
        "success": true,
        "pricingMeta": {
            "updatedAtMs": catalog.pricing.updated_at_ms,
            "source": catalog.pricing.source,
            "etag": catalog.pricing.etag,
            "scopedCount": catalog.pricing.scoped_rates.len(),
            "bareCount": catalog.pricing.bare_rates.len(),
        },
        "fx": catalog.fx,
    }))
    .into_response()
}

pub fn parse_models_dev_json(raw_json: &str, updated_at_ms: i64) -> ModelPricingSnapshot {
    let Ok(Value::Object(root)) = serde_json::from_str::<Value>(raw_json) else {
        return ModelPricingSnapshot::default();
    };
    let mut scoped = BTreeMap::new();
    let mut bare = BTreeMap::new();
    let mut bare_priority: HashMap<String, u8> = HashMap::new();

    for (raw_provider_id, provider_elem) in root {
        let Some(models_obj) = provider_elem.get("models").and_then(Value::as_object) else {
            continue;
        };
        let provider = canonical_provider(&raw_provider_id)
            .unwrap_or_else(|| raw_provider_id.trim().to_ascii_lowercase());
        let priority: u8 = if CANONICAL_PROVIDERS.contains(&provider.as_str()) {
            2
        } else {
            1
        };

        for (raw_model_key, model_elem) in models_obj {
            let Some(cost_obj) = model_elem.get("cost").and_then(Value::as_object) else {
                continue;
            };
            let Some(rates) = extract_models_dev_rates(cost_obj) else {
                continue;
            };
            let (_, body_from_key) = split_provider_prefix(raw_model_key);
            let norm_key = normalize_model_token(body_from_key);
            if norm_key.is_empty() {
                continue;
            }
            scoped
                .entry(format!("{provider}/{norm_key}"))
                .or_insert_with(|| rates.clone());
            if priority >= bare_priority.get(&norm_key).copied().unwrap_or(0) {
                bare.insert(norm_key.clone(), rates.clone());
                bare_priority.insert(norm_key.clone(), priority);
            }

            if let Some(id_field) = model_elem
                .get("id")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                let (_, body_from_id) = split_provider_prefix(id_field);
                let norm_id = normalize_model_token(body_from_id);
                if !norm_id.is_empty() && norm_id != norm_key {
                    scoped
                        .entry(format!("{provider}/{norm_id}"))
                        .or_insert_with(|| rates.clone());
                    if priority >= bare_priority.get(&norm_id).copied().unwrap_or(0) {
                        bare.insert(norm_id.clone(), rates.clone());
                        bare_priority.insert(norm_id, priority);
                    }
                }
            }
        }
    }

    ModelPricingSnapshot {
        scoped_rates: scoped,
        bare_rates: bare,
        updated_at_ms,
        source: SOURCE_MODELS_DEV.to_owned(),
        etag: None,
    }
}

pub fn parse_litellm_json(raw_json: &str, updated_at_ms: i64) -> ModelPricingSnapshot {
    let Ok(Value::Object(root)) = serde_json::from_str::<Value>(raw_json) else {
        return ModelPricingSnapshot::default();
    };
    let mut scoped = BTreeMap::new();
    let mut bare = BTreeMap::new();
    let mut bare_priority: HashMap<String, u8> = HashMap::new();

    for (raw_key, entry_elem) in root {
        if raw_key == "sample_spec" {
            continue;
        }
        let Some(entry_obj) = entry_elem.as_object() else {
            continue;
        };
        if let Some(mode) = entry_obj.get("mode").and_then(Value::as_str) {
            let m = mode.to_ascii_lowercase();
            if m != "chat" && m != "responses" && m != "completion" {
                continue;
            }
        }
        let Some(rates) = extract_litellm_rates(entry_obj) else {
            continue;
        };
        let (prefix_provider, body) = split_provider_prefix(&raw_key);
        let litellm_provider = entry_obj
            .get("litellm_provider")
            .and_then(Value::as_str)
            .and_then(canonical_provider);
        let provider = prefix_provider.clone().or(litellm_provider);
        let norm = normalize_model_token(body);
        if norm.is_empty() {
            continue;
        }
        let priority: u8 = if prefix_provider.is_none() {
            3
        } else if provider
            .as_deref()
            .is_some_and(|p| CANONICAL_PROVIDERS.contains(&p))
        {
            2
        } else {
            1
        };
        if let Some(ref p) = provider {
            scoped
                .entry(format!("{p}/{norm}"))
                .or_insert_with(|| rates.clone());
        }
        if priority >= bare_priority.get(&norm).copied().unwrap_or(0) {
            bare.insert(norm.clone(), rates);
            bare_priority.insert(norm, priority);
        }
    }

    ModelPricingSnapshot {
        scoped_rates: scoped,
        bare_rates: bare,
        updated_at_ms,
        source: SOURCE_LITELLM.to_owned(),
        etag: None,
    }
}

pub fn parse_frankfurter_usd_to_cny(raw_json: &str) -> Option<(f64, String)> {
    let root: Value = serde_json::from_str(raw_json).ok()?;
    let cny = opt_non_negative_f64(root.get("rates")?.as_object()?, "CNY")
        .filter(|v| (1.0..=20.0).contains(v))?;
    let date = root
        .get("date")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_owned();
    Some((cny, date))
}

pub fn parse_open_er_api_usd_to_cny(raw_json: &str) -> Option<(f64, String)> {
    let root: Value = serde_json::from_str(raw_json).ok()?;
    if let Some(result) = root.get("result").and_then(Value::as_str) {
        if !result.eq_ignore_ascii_case("success") {
            return None;
        }
    }
    let cny = opt_non_negative_f64(root.get("rates")?.as_object()?, "CNY")
        .filter(|v| (1.0..=20.0).contains(v))?;
    let date = root
        .get("time_last_update_utc")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_owned();
    Some((cny, date))
}

fn extract_models_dev_rates(cost_obj: &serde_json::Map<String, Value>) -> Option<ModelTokenRates> {
    let input = opt_non_negative_f64(cost_obj, "input");
    let output = opt_non_negative_f64(cost_obj, "output");
    if input.is_none() && output.is_none() {
        return None;
    }
    let safe_in = input.unwrap_or(0.0);
    let safe_out = output.unwrap_or(0.0);
    if safe_in <= 0.0 && safe_out <= 0.0 {
        return None;
    }
    Some(ModelTokenRates {
        input_per_million: safe_in,
        output_per_million: safe_out,
        cache_read_per_million: opt_non_negative_f64(cost_obj, "cache_read"),
        cache_write_per_million: opt_non_negative_f64(cost_obj, "cache_write"),
        reasoning_per_million: opt_non_negative_f64(cost_obj, "reasoning"),
    })
}

fn extract_litellm_rates(entry_obj: &serde_json::Map<String, Value>) -> Option<ModelTokenRates> {
    let input_tok = opt_non_negative_f64(entry_obj, "input_cost_per_token");
    let output_tok = opt_non_negative_f64(entry_obj, "output_cost_per_token");
    if input_tok.is_none() && output_tok.is_none() {
        return None;
    }
    let safe_in = input_tok.unwrap_or(0.0) * 1_000_000.0;
    let safe_out = output_tok.unwrap_or(0.0) * 1_000_000.0;
    if safe_in <= 0.0 && safe_out <= 0.0 {
        return None;
    }
    Some(ModelTokenRates {
        input_per_million: safe_in,
        output_per_million: safe_out,
        cache_read_per_million: opt_non_negative_f64(entry_obj, "cache_read_input_token_cost")
            .map(|v| v * 1_000_000.0),
        cache_write_per_million: opt_non_negative_f64(
            entry_obj,
            "cache_creation_input_token_cost",
        )
        .map(|v| v * 1_000_000.0),
        reasoning_per_million: opt_non_negative_f64(entry_obj, "output_cost_per_reasoning_token")
            .map(|v| v * 1_000_000.0),
    })
}

fn opt_non_negative_f64(obj: &serde_json::Map<String, Value>, key: &str) -> Option<f64> {
    let v = obj.get(key)?.as_f64()?;
    (v.is_finite() && v >= 0.0).then_some(v)
}

fn canonical_provider(raw: &str) -> Option<String> {
    let lower = raw.trim().to_ascii_lowercase();
    if lower.is_empty() {
        return None;
    }
    let mapped = match lower.as_str() {
        "openai" | "codex" => "openai",
        "anthropic" | "claude" => "anthropic",
        "google" | "gemini" | "google-ai-studio" | "vertex_ai" | "vertex-ai" => "google",
        "deepseek" | "dsh" => "deepseek",
        "xai" | "x-ai" => "xai",
        "mistral" | "mistralai" => "mistral",
        "alibaba" | "dashscope" | "qwen" => "alibaba",
        "moonshot" | "moonshotai" | "kimi" => "moonshotai",
        "zhipu" | "zhipuai" | "glm" => "zhipuai",
        "minimax" => "minimax",
        "cohere" => "cohere",
        "perplexity" => "perplexity",
        "meta" | "meta-llama" => "meta",
        other => other,
    };
    Some(mapped.to_owned())
}

fn split_provider_prefix(raw: &str) -> (Option<String>, &str) {
    let trimmed = raw.trim();
    if let Some((head, tail)) = trimmed.split_once('/') {
        if !head.is_empty() && !tail.is_empty() {
            return (canonical_provider(head), tail);
        }
    }
    if let Some((head, tail)) = trimmed.split_once(':') {
        if !head.is_empty() && !tail.is_empty() {
            return (canonical_provider(head), tail);
        }
    }
    (None, trimmed)
}

fn normalize_model_token(raw: &str) -> String {
    raw.trim().to_ascii_lowercase()
}

fn read_persisted(path: &Path) -> Option<PersistedCatalog> {
    let text = fs::read_to_string(path).ok()?;
    serde_json::from_str(&text).ok()
}

fn write_persisted(path: &Path, catalog: &PersistedCatalog) -> io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = path.with_extension("json.tmp");
    let bytes = serde_json::to_vec(catalog)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
    fs::write(&tmp, bytes)?;
    fs::rename(&tmp, path)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    #[test]
    fn parses_models_dev_with_cache_and_reasoning_and_skips_zero_placeholders() {
        let raw = r#"{
            "anthropic": {
                "models": {
                    "claude-sonnet-4-6": {
                        "id": "claude-sonnet-4-6",
                        "cost": {
                            "input": 3.0,
                            "output": 15.0,
                            "cache_read": 0.3,
                            "cache_write": 3.75
                        }
                    },
                    "free-placeholder": {
                        "cost": { "input": 0, "output": 0 }
                    }
                }
            },
            "thirdparty": {
                "models": {
                    "claude-sonnet-4-6": {
                        "cost": { "input": 9.0, "output": 99.0 }
                    }
                }
            }
        }"#;
        let snap = parse_models_dev_json(raw, 12345);
        assert_eq!(snap.source, SOURCE_MODELS_DEV);
        assert_eq!(snap.updated_at_ms, 12345);
        assert!(snap.resolve("free-placeholder", None).is_none());
        let r = snap
            .resolve("claude-sonnet-4-6", Some("anthropic"))
            .expect("should resolve anthropic model");
        assert_eq!(r.input_per_million, 3.0);
        assert_eq!(r.output_per_million, 15.0);
        assert_eq!(r.cache_read_per_million, Some(0.3));
        assert_eq!(r.cache_write_per_million, Some(3.75));
        assert_eq!(r.reasoning_per_million, None);
        // Canonical provider outranks thirdparty in bare lookup.
        let bare = snap.resolve("claude-sonnet-4-6", None).unwrap();
        assert_eq!(bare.input_per_million, 3.0);
    }

    #[test]
    fn parses_litellm_per_token_rates_and_ignores_non_chat_modes() {
        let raw = r#"{
            "sample_spec": { "input_cost_per_token": 0.001, "output_cost_per_token": 0.002 },
            "text-embedding-3-large": {
                "mode": "embedding",
                "input_cost_per_token": 0.00000013,
                "output_cost_per_token": 0.0
            },
            "openai/gpt-5.4": {
                "mode": "responses",
                "litellm_provider": "openai",
                "input_cost_per_token": 0.0000025,
                "output_cost_per_token": 0.00001,
                "cache_read_input_token_cost": 0.00000025,
                "output_cost_per_reasoning_token": 0.00001
            }
        }"#;
        let snap = parse_litellm_json(raw, 999);
        assert!(snap.resolve("sample_spec", None).is_none());
        assert!(snap.resolve("text-embedding-3-large", None).is_none());
        let r = snap.resolve("gpt-5.4", Some("codex")).unwrap();
        assert!((r.input_per_million - 2.5).abs() < 1e-9);
        assert!((r.output_per_million - 10.0).abs() < 1e-9);
        assert!((r.cache_read_per_million.unwrap() - 0.25).abs() < 1e-9);
        assert_eq!(r.cache_write_per_million, None);
        assert!((r.reasoning_per_million.unwrap() - 10.0).abs() < 1e-9);
    }

    #[test]
    fn parses_fx_rates_and_rejects_out_of_bounds_or_errors() {
        assert_eq!(
            parse_frankfurter_usd_to_cny(r#"{"base":"USD","date":"2026-12-28","rates":{"CNY":7.24}}"#),
            Some((7.24, "2026-12-28".to_owned()))
        );
        assert_eq!(
            parse_frankfurter_usd_to_cny(r#"{"base":"USD","rates":{"CNY":0.2}}"#),
            None
        );
        assert_eq!(
            parse_open_er_api_usd_to_cny(
                r#"{"result":"success","time_last_update_utc":"Mon, 28 Dec 2026","rates":{"CNY":7.25}}"#
            ),
            Some((7.25, "Mon, 28 Dec 2026".to_owned()))
        );
        assert_eq!(
            parse_open_er_api_usd_to_cny(r#"{"result":"error","rates":{"CNY":7.25}}"#),
            None
        );
    }

    #[tokio::test]
    async fn pricing_http_route_serves_persisted_catalog_and_model_lookup() {
        let tmp = tempfile::tempdir().unwrap();
        let cache_path = tmp
            .path()
            .join("agent-data")
            .join("pricing")
            .join(CACHE_FILE_NAME);
        let pricing = parse_models_dev_json(
            r#"{"deepseek":{"models":{"deepseek-chat":{"cost":{"input":0.28,"output":0.42,"cache_read":0.028}}}}}"#,
            1000,
        );
        let persisted = PersistedCatalog {
            version: 1,
            pricing,
            fx: FxRateSnapshot {
                usd_to_cny: Some(7.24),
                updated_at_ms: 1000,
                rate_date: "2026-12-28".into(),
                source: SOURCE_FRANKFURTER.into(),
            },
        };
        write_persisted(&cache_path, &persisted).unwrap();

        let app = routes::<()>(tmp.path().to_owned());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let serve = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

        let mut client = tokio::net::TcpStream::connect(addr).await.unwrap();
        let req = "GET /api/v2/pricing?model=dsh:deepseek-chat HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
        client.write_all(req.as_bytes()).await.unwrap();
        let mut bytes = Vec::new();
        client.read_to_end(&mut bytes).await.unwrap();
        serve.abort();
        let text = String::from_utf8(bytes).unwrap();
        let (head, body) = text.split_once("\r\n\r\n").unwrap();
        assert!(head.contains("200 OK"));
        let parsed: Value = serde_json::from_str(body).unwrap();
        assert_eq!(parsed["success"], true);
        assert_eq!(parsed["resolved"]["inputPerMillion"], 0.28);
        assert_eq!(parsed["resolved"]["cacheReadPerMillion"], 0.028);
        assert_eq!(parsed["fx"]["usdToCny"], 7.24);
    }

    #[test]
    fn pricing_service_detects_empty_and_expired_catalog_as_stale() {
        let dir = tempfile::tempdir().unwrap();
        let svc = PricingService::new(dir.path().to_path_buf());
        assert!(svc.is_stale(), "empty catalog should be stale");

        let now = now_ms();
        let mut pricing = ModelPricingSnapshot::default();
        pricing.bare_rates.insert(
            "claude-sonnet-4-5".into(),
            ModelTokenRates {
                input_per_million: 3.0,
                output_per_million: 15.0,
                cache_read_per_million: None,
                cache_write_per_million: None,
                reasoning_per_million: None,
            },
        );
        pricing.updated_at_ms = now;
        let fx = FxRateSnapshot {
            usd_to_cny: Some(7.24),
            updated_at_ms: now,
            rate_date: "2026-12-28".into(),
            source: "frankfurter".into(),
        };
        *svc.state.write().unwrap() = PersistedCatalog {
            version: 1,
            pricing: pricing.clone(),
            fx: fx.clone(),
        };
        assert!(!svc.is_stale(), "fresh pricing and fx should not be stale");

        // Expire FX past 24h TTL
        svc.state.write().unwrap().fx.updated_at_ms = now - REFRESH_INTERVAL_MS - 1;
        assert!(svc.is_stale(), "expired fx should trigger stale");

        // Restore FX and expire pricing past 24h TTL
        svc.state.write().unwrap().fx.updated_at_ms = now;
        svc.state.write().unwrap().pricing.updated_at_ms = now - REFRESH_INTERVAL_MS - 1;
        assert!(svc.is_stale(), "expired pricing should trigger stale");
    }
}
