//! Platform-independent, Rust-owned session usage ledger & snapshot broadcaster.
//!
//! Layout under profile-scoped app storage (zero `libc`, zero `/proc`, async `RwLock`):
//! `<home>/agent-data/profiles/<profile>/usage_ledger/<safe_conversation_key>.json`
//!
//! Parity with Kotlin `SessionUsageAccumulator.kt`:
//! - Incremental `add` accumulation across turns and per-model records
//! - `prefer_larger_totals` attribution of unattributed remainder tokens to a fallback model
//! - Idempotent `replace` snapshot upsert for migration dual-write
//! - Emits v1 `UsageSummary` envelopes on `WsHub`

pub(crate) mod period_meter;
pub(crate) mod period_store;
pub(crate) mod period_projection;
pub(crate) mod period_http;

use super::{
    storage::{JsonCache, ProfileLocks, reply_err, resolve_profile, write_json_atomic},
    ws_hub::WsHub,
};
use axum::{
    extract::{DefaultBodyLimit, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{delete, get, post},
    Json, Router,
};
use chrono::Utc;
use crate::session_runtime::types::ProviderId;
use sha2::{Digest,Sha256};
static USAGE_WRITE_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, HashMap},
    fs, io,
    path::{Path, PathBuf},
    sync::Arc,
};

const MAX_BODY_BYTES: usize = 4 * 1024 * 1024;

#[derive(Clone)]
struct UsageLedgerState {
    home_dir: PathBuf,
    ws_hub: WsHub,
    locks: ProfileLocks,
    cache: Arc<JsonCache<UsageSummary>>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ModelUsageRecord {
    pub model_id: String,
    #[serde(default)]
    pub request_count: u32,
    #[serde(default)]
    pub input_tokens: u64,
    #[serde(default)]
    pub output_tokens: u64,
    #[serde(default)]
    pub reasoning_tokens: u64,
    #[serde(default)]
    pub cache_read_tokens: u64,
    #[serde(default)]
    pub cache_write_tokens: u64,
    #[serde(default)]
    pub cost_usd: Option<f64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ContextCompactionRecord {
    #[serde(default)]
    pub timestamp_ms: i64,
    #[serde(default)]
    pub tokens_before: Option<u64>,
    #[serde(default)]
    pub tokens_after: Option<u64>,
    #[serde(default)]
    pub trigger: Option<String>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct UsageSummary {
    pub conversation_id: String,
    #[serde(default,skip_serializing_if="Option::is_none")]
    pub provider: Option<ProviderId>,
    #[serde(default)]
    pub total_input_tokens: u64,
    #[serde(default)]
    pub total_output_tokens: u64,
    #[serde(default)]
    pub total_reasoning_tokens: u64,
    #[serde(default)]
    pub total_cache_read_tokens: u64,
    #[serde(default)]
    pub total_cache_write_tokens: u64,
    #[serde(default)]
    pub total_requests: u32,
    #[serde(default)]
    pub total_duration_ms: u64,
    #[serde(default)]
    pub total_cost_usd: Option<f64>,
    pub source: String,
    #[serde(default)]
    pub model_records: Vec<ModelUsageRecord>,
    #[serde(default)]
    pub compaction_records: Vec<ContextCompactionRecord>,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub revision: u64,
}

impl UsageSummary {
    fn empty(conversation_id: String) -> Self {
        Self {
            conversation_id,
            provider:None,
            total_input_tokens: 0,
            total_output_tokens: 0,
            total_reasoning_tokens: 0,
            total_cache_read_tokens: 0,
            total_cache_write_tokens: 0,
            total_requests: 0,
            total_duration_ms: 0,
            total_cost_usd: None,
            source: "unknown".to_owned(),
            model_records: Vec::new(),
            compaction_records: Vec::new(),
            updated_at_ms: 0,
            revision: 0,
        }
    }

    fn total_tokens(&self) -> u64 {
        self.total_input_tokens
            .saturating_add(self.total_output_tokens)
            .saturating_add(self.total_reasoning_tokens)
            .saturating_add(self.total_cache_read_tokens)
            .saturating_add(self.total_cache_write_tokens)
    }

    fn recompute_source(&mut self, cost_only_is_data: bool) {
        let has_data = self.total_tokens() > 0
            || self.total_requests > 0
            || (cost_only_is_data && self.total_cost_usd.is_some());
        self.source = if has_data { "exact" } else { "unknown" }.to_owned();
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RecordUsageRequest {
    conversation_id: String,
    #[serde(default)]
    provider:Option<ProviderId>,
    /// `"add"` (default), `"prefer_larger_totals"`, or `"replace"`
    #[serde(default)]
    mode: Option<String>,
    #[serde(default)]
    model_id: Option<String>,
    #[serde(default)]
    fallback_model_id: Option<String>,
    #[serde(default)]
    input_tokens: u64,
    #[serde(default)]
    output_tokens: u64,
    #[serde(default)]
    reasoning_tokens: u64,
    #[serde(default)]
    cache_read_tokens: u64,
    #[serde(default)]
    cache_write_tokens: u64,
    #[serde(default)]
    requests: u32,
    #[serde(default)]
    duration_ms: u64,
    #[serde(default)]
    cost_usd: Option<f64>,
    #[serde(default)]
    model_cost_usd: Option<f64>,
    #[serde(default)]
    updated_at_ms: Option<i64>,
    #[serde(default)]
    cost_only_is_data: bool,
    #[serde(default)]
    compaction_records: Option<Vec<ContextCompactionRecord>>,
    #[serde(default)]
    model_records: Option<Vec<ModelUsageRecord>>,
}

pub(crate) fn sync_session_usage(
    home_dir: &Path,
    profile: &str,
    provider:ProviderId,
    conversation_id: String,
    input_tokens: u64,
    output_tokens: u64,
    cache_read_tokens: u64,
    updated_at_ms: i64,
) -> io::Result<UsageSummary> {
    let dir = resolve_ledger_dir(home_dir, profile)?;
    record_usage_in_dir(
        &dir,
        RecordUsageRequest {
            conversation_id,
            provider:Some(provider),
            mode: Some("prefer_larger_totals".to_owned()),
            model_id: None,
            fallback_model_id: None,
            input_tokens,
            output_tokens,
            reasoning_tokens: 0,
            cache_read_tokens,
            cache_write_tokens: 0,
            requests: 0,
            duration_ms: 0,
            cost_usd: None,
            model_cost_usd: None,
            updated_at_ms: Some(updated_at_ms),
            cost_only_is_data: false,
            compaction_records: None,
            model_records: None,
        },
    )
}

pub(super) fn routes<S: Clone + Send + Sync + 'static>(
    home_dir: PathBuf,
    ws_hub: WsHub,
) -> Router<S> {
    let state = UsageLedgerState {
        home_dir,
        ws_hub,
        locks: ProfileLocks::new(),
        cache: Arc::new(JsonCache::new(128)),
    };
    Router::new()
        .route("/api/usage/list", get(list_usage))
        .route("/api/usage/get", get(get_usage))
        .route(
            "/api/usage/record",
            post(record_usage).layer(DefaultBodyLimit::max(MAX_BODY_BYTES)),
        )
        .route("/api/usage/delete", delete(delete_usage))
        .with_state(state)
}

fn resolve_ledger_dir(base: &Path, profile: &str) -> io::Result<PathBuf> {
    if !super::mcp_memory::persistence_scope::shared_profile(profile){return Err(io::Error::new(io::ErrorKind::InvalidInput,"invalid ledger profile"));}
    let root = base
        .canonicalize()
        .unwrap_or_else(|_| base.to_path_buf())
        .join("agent-data")
        .join("profiles")
        .join(profile)
        .join("usage_ledger");
    fs::create_dir_all(&root)?;
    Ok(root)
}

fn conversation_file_key(id: &str) -> io::Result<String> {
    let trimmed = id.trim();
    if trimmed.is_empty() || trimmed.len() > 256 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid conversationId",
        ));
    }
    let mut hash: u64 = 0xcbf29ce484222325;
    for b in trimmed.as_bytes() {
        hash ^= *b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    let prefix: String = trimmed
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_')
        .take(24)
        .collect();
    let safe_prefix = if prefix.is_empty() {
        "usage"
    } else {
        prefix.as_str()
    };
    Ok(format!("{safe_prefix}-{hash:016x}.json"))
}

fn scoped_usage_key(id:&str,provider:Option<ProviderId>)->io::Result<String>{
    let legacy=conversation_file_key(id)?; let Some(provider)=provider else{return Ok(legacy)};
    let digest=Sha256::digest(format!("{}\0{}",provider.as_str(),id.trim()).as_bytes());
    Ok(format!("session-v2-{}.json",hex::encode(digest)))
}
fn usage_native_provider(query:&HashMap<String,String>)->io::Result<Option<ProviderId>>{
    query.get("provider").map(|p|ProviderId::parse(p).ok_or_else(||io::Error::new(io::ErrorKind::InvalidInput,"invalid usage provider"))).transpose()
}
fn read_summary_file(path: &Path) -> io::Result<Option<UsageSummary>> {
    match fs::read(path) {
        Ok(bytes) => {
            let summary: UsageSummary = serde_json::from_slice(&bytes)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
            Ok(Some(summary))
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

fn apply_add(summary: &mut UsageSummary, req: &RecordUsageRequest) {
    summary.total_input_tokens = summary
        .total_input_tokens
        .saturating_add(req.input_tokens);
    summary.total_output_tokens = summary
        .total_output_tokens
        .saturating_add(req.output_tokens);
    summary.total_reasoning_tokens = summary
        .total_reasoning_tokens
        .saturating_add(req.reasoning_tokens);
    summary.total_cache_read_tokens = summary
        .total_cache_read_tokens
        .saturating_add(req.cache_read_tokens);
    summary.total_cache_write_tokens = summary
        .total_cache_write_tokens
        .saturating_add(req.cache_write_tokens);
    summary.total_requests = summary.total_requests.saturating_add(req.requests);
    summary.total_duration_ms = summary.total_duration_ms.saturating_add(req.duration_ms);
    if let Some(cost) = req.cost_usd {
        summary.total_cost_usd = Some(summary.total_cost_usd.unwrap_or(0.0) + cost);
    }
    if let Some(ts) = req.updated_at_ms {
        summary.updated_at_ms = summary.updated_at_ms.max(ts);
    }

    let model_id = req
        .model_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("unknown");
    let model_cost = req.model_cost_usd.or(req.cost_usd);

    if let Some(existing) = summary
        .model_records
        .iter_mut()
        .find(|r| r.model_id == model_id)
    {
        existing.request_count = existing.request_count.saturating_add(req.requests);
        existing.input_tokens = existing.input_tokens.saturating_add(req.input_tokens);
        existing.output_tokens = existing.output_tokens.saturating_add(req.output_tokens);
        existing.reasoning_tokens = existing
            .reasoning_tokens
            .saturating_add(req.reasoning_tokens);
        existing.cache_read_tokens = existing
            .cache_read_tokens
            .saturating_add(req.cache_read_tokens);
        existing.cache_write_tokens = existing
            .cache_write_tokens
            .saturating_add(req.cache_write_tokens);
        if existing.cost_usd.is_some() || req.cost_usd.is_some() {
            existing.cost_usd = Some(existing.cost_usd.unwrap_or(0.0) + model_cost.unwrap_or(0.0));
        }
    } else {
        summary.model_records.push(ModelUsageRecord {
            model_id: model_id.to_owned(),
            request_count: req.requests,
            input_tokens: req.input_tokens,
            output_tokens: req.output_tokens,
            reasoning_tokens: req.reasoning_tokens,
            cache_read_tokens: req.cache_read_tokens,
            cache_write_tokens: req.cache_write_tokens,
            cost_usd: if req.cost_usd.is_some() {
                Some(model_cost.unwrap_or(0.0))
            } else {
                None
            },
        });
    }
}

fn apply_prefer_larger_totals(summary: &mut UsageSummary, req: &RecordUsageRequest) {
    summary.total_requests = summary.total_requests.max(req.requests);
    summary.total_duration_ms = summary.total_duration_ms.max(req.duration_ms);
    if let Some(ts) = req.updated_at_ms {
        summary.updated_at_ms = summary.updated_at_ms.max(ts);
    }
    if let Some(cost) = req.cost_usd.filter(|cost| cost.is_finite()) {
        summary.total_cost_usd = Some(summary.total_cost_usd.unwrap_or(0.0).max(cost));
    }

    let incoming_total = req
        .input_tokens
        .saturating_add(req.output_tokens)
        .saturating_add(req.reasoning_tokens)
        .saturating_add(req.cache_read_tokens)
        .saturating_add(req.cache_write_tokens);
    if incoming_total <= summary.total_tokens() {
        return;
    }

    summary.total_input_tokens = req.input_tokens;
    summary.total_output_tokens = req.output_tokens;
    summary.total_reasoning_tokens = req.reasoning_tokens;
    summary.total_cache_read_tokens = req.cache_read_tokens;
    summary.total_cache_write_tokens = req.cache_write_tokens;

    let Some(target_model) = req
        .fallback_model_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    else {
        return;
    };

    let sum_input: u64 = summary.model_records.iter().map(|r| r.input_tokens).sum();
    let sum_output: u64 = summary.model_records.iter().map(|r| r.output_tokens).sum();
    let sum_reasoning: u64 = summary
        .model_records
        .iter()
        .map(|r| r.reasoning_tokens)
        .sum();
    let sum_cache_read: u64 = summary
        .model_records
        .iter()
        .map(|r| r.cache_read_tokens)
        .sum();
    let sum_cache_write: u64 = summary
        .model_records
        .iter()
        .map(|r| r.cache_write_tokens)
        .sum();

    let delta_input = req.input_tokens.saturating_sub(sum_input);
    let delta_output = req.output_tokens.saturating_sub(sum_output);
    let delta_reasoning = req.reasoning_tokens.saturating_sub(sum_reasoning);
    let delta_cache_read = req.cache_read_tokens.saturating_sub(sum_cache_read);
    let delta_cache_write = req.cache_write_tokens.saturating_sub(sum_cache_write);

    if delta_input + delta_output + delta_reasoning + delta_cache_read + delta_cache_write == 0 {
        return;
    }

    if let Some(existing) = summary
        .model_records
        .iter_mut()
        .find(|r| r.model_id == target_model)
    {
        existing.input_tokens = existing.input_tokens.saturating_add(delta_input);
        existing.output_tokens = existing.output_tokens.saturating_add(delta_output);
        existing.reasoning_tokens = existing.reasoning_tokens.saturating_add(delta_reasoning);
        existing.cache_read_tokens = existing.cache_read_tokens.saturating_add(delta_cache_read);
        existing.cache_write_tokens = existing
            .cache_write_tokens
            .saturating_add(delta_cache_write);
    } else {
        summary.model_records.push(ModelUsageRecord {
            model_id: target_model.to_owned(),
            request_count: summary.total_requests.max(1),
            input_tokens: delta_input,
            output_tokens: delta_output,
            reasoning_tokens: delta_reasoning,
            cache_read_tokens: delta_cache_read,
            cache_write_tokens: delta_cache_write,
            cost_usd: None,
        });
    }
}

fn record_usage_in_dir(dir: &Path, req: RecordUsageRequest) -> io::Result<UsageSummary> {
    let _guard=USAGE_WRITE_LOCK.lock().unwrap_or_else(|e|e.into_inner());
    let conversation_id=req.conversation_id.trim().to_owned();
    let provider=req.provider;
    let path=dir.join(scoped_usage_key(&conversation_id,provider)?);
    if provider.is_none() && list_summaries_in_dir(dir)?.iter().any(|s|s.conversation_id==conversation_id && s.provider.is_some()){
        return Err(io::Error::new(io::ErrorKind::InvalidInput,"native usage record requires provider"));
    }
    let mut summary=read_summary_file(&path)?.unwrap_or_else(||{let mut s=UsageSummary::empty(conversation_id.clone());s.provider=provider;s});
    if summary.conversation_id!=conversation_id || summary.provider!=provider{return Err(io::Error::new(io::ErrorKind::InvalidData,"usage owner mismatch"));}

    let mode = req.mode.as_deref().unwrap_or("add").trim();
    match mode {
        "add" | "" => apply_add(&mut summary, &req),
        "prefer_larger_totals" => apply_prefer_larger_totals(&mut summary, &req),
        "replace" => {
            if req.updated_at_ms.is_some_and(|ts| ts < summary.updated_at_ms) {
                return Ok(summary);
            }
            summary.total_input_tokens = req.input_tokens;
            summary.total_output_tokens = req.output_tokens;
            summary.total_reasoning_tokens = req.reasoning_tokens;
            summary.total_cache_read_tokens = req.cache_read_tokens;
            summary.total_cache_write_tokens = req.cache_write_tokens;
            summary.total_requests = req.requests;
            summary.total_duration_ms = req.duration_ms;
            summary.total_cost_usd = req.cost_usd.filter(|cost| cost.is_finite());
            if let Some(records) = req.model_records {
                summary.model_records = records;
            }
            if let Some(ts) = req.updated_at_ms {
                summary.updated_at_ms = ts;
            }
        }
        other => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unsupported usage record mode: {other}"),
            ));
        }
    }

    if let Some(compactions) = req.compaction_records {
        summary.compaction_records = compactions;
    }
    if summary.updated_at_ms <= 0 {
        summary.updated_at_ms = Utc::now().timestamp_millis();
    }
    summary.recompute_source(req.cost_only_is_data);
    summary.revision = summary.revision.saturating_add(1);

    write_json_atomic(&path, &summary)?;
    Ok(summary)
}

fn list_summaries_in_dir(dir: &Path) -> io::Result<Vec<UsageSummary>> {
    let mut summaries = Vec::new();
    let entries = match fs::read_dir(dir) {
        Ok(rd) => rd,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(summaries),
        Err(e) => return Err(e),
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) != Some("json") {
            continue;
        }
        if let Ok(Some(summary)) = read_summary_file(&path) {
            summaries.push(summary);
        }
    }
    summaries.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
    Ok(summaries)
}

async fn list_usage(
    State(state): State<UsageLedgerState>,
    headers: HeaderMap,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };

    let _guard = state.locks.for_profile(&profile).read_owned().await;
    let home_dir = state.home_dir.clone();
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<Vec<UsageSummary>> {
        let _guard = _guard;
        let dir = resolve_ledger_dir(&home_dir, &profile)?;
        list_summaries_in_dir(&dir)
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(summaries) => {
            let scoped:std::collections::HashSet<_>=summaries.iter().filter(|s|s.provider.is_some()).map(|s|s.conversation_id.clone()).collect();
            let (legacy,active):(Vec<_>,Vec<_>)=summaries.into_iter().partition(|s|s.provider.is_none()&&scoped.contains(&s.conversation_id));
            (StatusCode::OK,Json(json!({"success":true,"summaries":active,"legacySummaries":legacy}))).into_response()
        },
        Err(e) => reply_err(e),
    }
}

async fn get_usage(
    State(state): State<UsageLedgerState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };
    let conversation_id = match query
        .get("conversationId")
        .or_else(|| query.get("id"))
        .map(|s| s.trim().to_owned())
        .filter(|s| !s.is_empty())
    {
        Some(id) => id,
        None => {
            return reply_err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "conversationId is required",
            ));
        }
    };

    let provider=match usage_native_provider(&query){Ok(p)=>p,Err(e)=>return reply_err(e)};
    let legacy=query.get("legacy").is_some_and(|v|v=="true");
    let _guard = state.locks.for_profile(&profile).read_owned().await;
    let home_dir = state.home_dir.clone();
    let cache = state.cache.clone();
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<Option<UsageSummary>> {
        let _guard = _guard;
        let dir = resolve_ledger_dir(&home_dir, &profile)?;
        if provider.is_none() && !legacy{
            let mut matches=list_summaries_in_dir(&dir)?.into_iter().filter(|s|s.conversation_id==conversation_id);
            let first=matches.next(); if matches.next().is_some(){return Err(io::Error::new(io::ErrorKind::InvalidInput,"ambiguous usage; select provider or legacy"));}return Ok(first)
        }
        let key=scoped_usage_key(&conversation_id,provider)?;
        let result=cache.read(&dir.join(key))?.as_deref().cloned();
        if result.as_ref().is_some_and(|s|s.conversation_id!=conversation_id||s.provider!=provider){return Err(io::Error::new(io::ErrorKind::InvalidData,"usage owner mismatch"));}
        Ok(result)
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(summary) => (
            StatusCode::OK,
            Json(json!({ "success": true, "summary": summary })),
        )
            .into_response(),
        Err(e) => reply_err(e),
    }
}

async fn record_usage(
    State(state): State<UsageLedgerState>,
    headers: HeaderMap,
    Json(req): Json<RecordUsageRequest>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };

    let _guard = state.locks.for_profile(&profile).write_owned().await;
    let home_dir = state.home_dir.clone();
    let profile_for_io = profile.clone();
    let hub = state.ws_hub.clone();
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<UsageSummary> {
        let _guard = _guard;
        let dir = resolve_ledger_dir(&home_dir, &profile_for_io)?;
        let summary = record_usage_in_dir(&dir, req)?;
        hub.broadcast_v1(&profile_for_io, "UsageSummary", &summary);
        Ok(summary)
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(summary) => {
            (
                StatusCode::OK,
                Json(json!({ "success": true, "summary": summary })),
            )
                .into_response()
        }
        Err(e) => reply_err(e),
    }
}

async fn delete_usage(
    State(state): State<UsageLedgerState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };
    let conversation_id = match query
        .get("conversationId")
        .or_else(|| query.get("id"))
        .map(|s| s.trim().to_owned())
        .filter(|s| !s.is_empty())
    {
        Some(id) => id,
        None => {
            return reply_err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "conversationId is required",
            ));
        }
    };

    let provider=match usage_native_provider(&query){Ok(p)=>p,Err(e)=>return reply_err(e)};
    let _guard = state.locks.for_profile(&profile).write_owned().await;
    let home_dir = state.home_dir.clone();
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<bool> {
        let _guard = _guard;
        let dir = resolve_ledger_dir(&home_dir, &profile)?;
        let _disk_guard=USAGE_WRITE_LOCK.lock().unwrap_or_else(|e|e.into_inner());
        let path=dir.join(scoped_usage_key(&conversation_id,provider)?);
        if let Some(s)=read_summary_file(&path)?{if s.conversation_id!=conversation_id||s.provider!=provider{return Err(io::Error::new(io::ErrorKind::InvalidData,"usage owner mismatch"));}}
        match fs::remove_file(&path) {
            Ok(()) => Ok(true),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
            Err(e) => Err(e),
        }
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(deleted) => (
            StatusCode::OK,
            Json(json!({ "success": true, "deleted": deleted })),
        )
            .into_response(),
        Err(e) => reply_err(e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn base_req(conversation_id: &str) -> RecordUsageRequest {
        RecordUsageRequest {
            conversation_id: conversation_id.to_owned(),
            provider:None,
            mode: None,
            model_id: None,
            fallback_model_id: None,
            input_tokens: 0,
            output_tokens: 0,
            reasoning_tokens: 0,
            cache_read_tokens: 0,
            cache_write_tokens: 0,
            requests: 0,
            duration_ms: 0,
            cost_usd: None,
            model_cost_usd: None,
            updated_at_ms: None,
            cost_only_is_data: false,
            compaction_records: None,
            model_records: None,
        }
    }

    #[test]
    fn native_usage_same_id_never_overwrites_other_provider_or_unowned_legacy(){
        let home=tempfile::tempdir().unwrap();let dir=resolve_ledger_dir(home.path(),"default").unwrap();
        let mut old=base_req("same");old.input_tokens=7;record_usage_in_dir(&dir,old).unwrap();
        sync_session_usage(home.path(),"default",ProviderId::Codex,"same".into(),100,4,0,10).unwrap();
        sync_session_usage(home.path(),"default",ProviderId::Claude,"same".into(),200,5,0,10).unwrap();
        let records=list_summaries_in_dir(&dir).unwrap();assert_eq!(records.len(),3);
        for (provider,count) in [(None,7),(Some(ProviderId::Codex),100),(Some(ProviderId::Claude),200)]{assert_eq!(records.iter().find(|r|r.provider==provider).unwrap().total_input_tokens,count);}
        assert!(record_usage_in_dir(&dir,base_req("same")).is_err());
    }

    #[test]
    fn accumulates_turns_and_attributes_larger_totals_remainder() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = resolve_ledger_dir(tmp.path(), "default").unwrap();

        let mut r1 = base_req("conv-1");
        r1.model_id = Some("gpt-5.4".to_owned());
        r1.input_tokens = 1000;
        r1.output_tokens = 200;
        r1.requests = 1;
        r1.duration_ms = 800;
        r1.cost_usd = Some(0.012);
        r1.updated_at_ms = Some(1000);
        let s1 = record_usage_in_dir(&dir, r1).unwrap();
        assert_eq!(s1.total_input_tokens, 1000);
        assert_eq!(s1.source, "exact");
        assert_eq!(s1.revision, 1);

        let mut r2 = base_req("conv-1");
        r2.mode = Some("prefer_larger_totals".to_owned());
        r2.fallback_model_id = Some("gpt-5.4".to_owned());
        r2.input_tokens = 2500;
        r2.output_tokens = 500;
        let s2 = record_usage_in_dir(&dir, r2).unwrap();
        assert_eq!(s2.total_input_tokens, 2500);
        assert_eq!(s2.total_output_tokens, 500);
        assert_eq!(s2.model_records.len(), 1);
        assert_eq!(s2.model_records[0].input_tokens, 2500);
        assert_eq!(s2.model_records[0].output_tokens, 500);
        assert_eq!(s2.revision, 2);
    }

    #[test]
    fn keeps_newer_snapshot_when_an_older_replace_arrives_late() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = resolve_ledger_dir(tmp.path(), "default").unwrap();
        let mut latest = base_req("conv-1");
        latest.mode = Some("replace".to_owned());
        latest.input_tokens = 2000;
        latest.updated_at_ms = Some(2000);
        let saved = record_usage_in_dir(&dir, latest).unwrap();

        let mut stale = base_req("conv-1");
        stale.mode = Some("replace".to_owned());
        stale.input_tokens = 1000;
        stale.updated_at_ms = Some(1000);
        let result = record_usage_in_dir(&dir, stale).unwrap();
        assert_eq!(result.total_input_tokens, 2000);
        assert_eq!(result.updated_at_ms, 2000);
        assert_eq!(result.revision, saved.revision);
    }

    #[test]
    fn rejects_blank_conversation_id_and_unknown_mode() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = resolve_ledger_dir(tmp.path(), "default").unwrap();

        assert!(record_usage_in_dir(&dir, base_req("   ")).is_err());

        let mut bad_mode = base_req("conv-2");
        bad_mode.mode = Some("bogus".to_owned());
        assert!(record_usage_in_dir(&dir, bad_mode).is_err());
    }
}
