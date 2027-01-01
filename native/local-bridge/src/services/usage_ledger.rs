//! Platform-independent, Rust-owned session usage ledger & snapshot broadcaster.
//!
//! Layout under profile-scoped app storage (zero `libc`, zero `/proc`, async `RwLock`):
//! `<home>/agent-data/profiles/<profile>/app.sqlite3 (usage_* tables)`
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
mod store;

use super::{
    storage::{ProfileLocks, reply_err, resolve_profile},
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
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, HashMap},
    fs, io,
    path::{Path, PathBuf},
};

// Legacy device-wide privacy period ledger retains its existing serialization.
static USAGE_WRITE_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());
const MAX_BODY_BYTES: usize = 4 * 1024 * 1024;

#[derive(Clone)]
struct UsageLedgerState {
    home_dir: PathBuf,
    ws_hub: WsHub,
    locks: ProfileLocks,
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
    fs::create_dir_all(root.parent().ok_or_else(|| io::Error::other("missing usage profile root"))?)?;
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

#[path = "usage_ledger_totals.rs"]
mod totals;
use totals::{apply_add, apply_prefer_larger_totals};

fn record_usage_in_dir(dir: &Path, req: RecordUsageRequest) -> io::Result<UsageSummary> {
    let conversation_id=req.conversation_id.trim().to_owned();
    let provider=req.provider;
    scoped_usage_key(&conversation_id,provider)?;
    let mut conn=store::open(dir)?;
    let tx=store::transaction(&mut conn)?;
    if provider.is_none() && store::has_native(&tx,&conversation_id)?{
        return Err(io::Error::new(io::ErrorKind::InvalidInput,"native usage record requires provider"));
    }
    let mut summary=store::read(&tx,&conversation_id,provider)?.unwrap_or_else(||{let mut s=UsageSummary::empty(conversation_id.clone());s.provider=provider;s});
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

    store::save(&tx, &summary)?;
    store::commit(tx)?;
    Ok(summary)
}

fn list_summaries_in_dir(dir: &Path) -> io::Result<Vec<UsageSummary>> {
    store::list(&store::open_read(dir)?)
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
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<Option<UsageSummary>> {
        let _guard = _guard;
        let dir = resolve_ledger_dir(&home_dir, &profile)?;
        scoped_usage_key(&conversation_id,provider)?;
        let conn=store::open_read(&dir)?;
        if provider.is_none() && !legacy {
            return store::unique(&conn,&conversation_id);
        }
        store::read(&conn,&conversation_id,provider)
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
        scoped_usage_key(&conversation_id,provider)?;
        let mut conn=store::open(&dir)?;
        let tx=store::transaction(&mut conn)?;
        let deleted=store::delete(&tx,&conversation_id,provider)?;
        store::commit(tx)?;
        // A migrated JSON file is only a recovery backup; an explicit delete
        // must also remove its exact legacy owner. Never read it as authority.
        let old_path=dir.join(scoped_usage_key(&conversation_id,provider)?);
        let legacy_deleted=if let Some(saved)=read_summary_file(&old_path)? {
            if saved.conversation_id!=conversation_id || saved.provider!=provider {
                return Err(io::Error::new(io::ErrorKind::InvalidData,"usage backup owner mismatch"));
            }
            match fs::remove_file(&old_path) {
                Ok(())=>true,
                Err(err) if err.kind()==io::ErrorKind::NotFound=>false,
                Err(err)=>return Err(err),
            }
        } else {false};
        Ok(deleted || legacy_deleted)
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
    fn sqlite_import_is_atomic_and_not_replayed_after_delete() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = resolve_ledger_dir(tmp.path(), "default").unwrap();
        fs::create_dir_all(&dir).unwrap();
        let legacy = UsageSummary::empty("legacy".into());
        let old = dir.join(scoped_usage_key("legacy", None).unwrap());
        fs::write(&old, serde_json::to_vec(&legacy).unwrap()).unwrap();
        let invalid = dir.join("bad.json");
        fs::write(&invalid, b"{").unwrap();
        assert!(list_summaries_in_dir(&dir).is_err());
        fs::remove_file(invalid).unwrap();
        assert_eq!(list_summaries_in_dir(&dir).unwrap(), vec![legacy]);
        let mut conn = store::open(&dir).unwrap();
        let tx = store::transaction(&mut conn).unwrap();
        assert!(store::delete(&tx, "legacy", None).unwrap());
        store::commit(tx).unwrap();
        assert!(old.exists()); // rollback backup, never reimported
        assert!(list_summaries_in_dir(&dir).unwrap().is_empty());
    }

    #[test]
    fn sqlite_profiles_remain_isolated_and_legacy_queries_are_unambiguous() {
        let tmp = tempfile::tempdir().unwrap();
        let first = resolve_ledger_dir(tmp.path(), "default").unwrap();
        let second = resolve_ledger_dir(tmp.path(), "second").unwrap();
        let legacy = record_usage_in_dir(&first, base_req("same")).unwrap();
        let conn = store::open_read(&first).unwrap();
        assert_eq!(store::unique(&conn, "same").unwrap(), Some(legacy));
        sync_session_usage(tmp.path(), "default", ProviderId::Claude, "same".into(), 2, 0, 0, 1).unwrap();
        assert!(store::unique(&conn, "same").is_err());
        assert!(list_summaries_in_dir(&second).unwrap().is_empty());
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
