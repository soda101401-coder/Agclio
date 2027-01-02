//! Per-(profile, provider, conversationId) state store with bounded replay,
//! monotonic bridge_epoch, disk persistence, and live fanout.

mod reference_history;
mod cold_history;
mod provider_presentation;
mod run_projection;
mod control_projection;
mod chat_chrome_projection;
mod sqlite_rows;
mod snapshot_backend;
mod persist_actor;
mod connection_challenge;
mod usage_projection;
pub(crate) mod feed_projection;

use super::{
    sync::{ProjectionDirty, SessionSync},
    types::{
        now_ms, MessageBlock, ProviderId, RunPhase, RunState, SessionCanonicalMeta, SessionDelta,
        SessionEventEnvelope, SessionKey, SessionMessage, SessionPlan, ToolRecord, SessionSnapshot, FoldedChildReceipt,
    },
};
use serde_json::Value;
use std::{
    collections::{hash_map::DefaultHasher, HashMap, VecDeque},
    fs,
    hash::{Hash, Hasher},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc, Mutex, MutexGuard, RwLock,
    },
};
use tokio::sync::{broadcast, watch};

const MAX_SESSIONS: usize = 256;
const ANDROID_MAX_SESSIONS: usize = 32;
const ANDROID_MAX_COLD_SESSIONS: usize = 256;
const MAX_EVENTS_PER_SESSION: usize = 256;
const ANDROID_MAX_EVENTS_PER_SESSION: usize = 64;
const BROADCAST_CAPACITY: usize = 512;
const ANDROID_BROADCAST_CAPACITY: usize = 128;
const PERSISTENCE_SHARDS: usize = 64;
const STREAM_CHECKPOINT_BYTES: usize = 4 * 1024;
const STREAM_CHECKPOINT_INTERVAL_MS: i64 = 2_000;
pub(crate) const MAX_TOOL_OUTPUT_BYTES: usize = 256 * 1024;
const ANDROID_MAX_TOOL_OUTPUT_BYTES: usize = 64 * 1024;

#[inline]
fn max_sessions() -> usize {
    if crate::bootstrap::android().is_some() { ANDROID_MAX_SESSIONS } else { MAX_SESSIONS }
}

#[inline]
fn max_events_per_session() -> usize {
    if crate::bootstrap::android().is_some() { ANDROID_MAX_EVENTS_PER_SESSION } else { MAX_EVENTS_PER_SESSION }
}

#[inline]
fn broadcast_capacity() -> usize {
    if crate::bootstrap::android().is_some() { ANDROID_BROADCAST_CAPACITY } else { BROADCAST_CAPACITY }
}

#[inline]
fn max_tool_output_bytes() -> usize {
    if crate::bootstrap::android().is_some() { ANDROID_MAX_TOOL_OUTPUT_BYTES } else { MAX_TOOL_OUTPUT_BYTES }
}
const TOOL_OUTPUT_TRUNCATION_MARKER: &str = "\n...[output truncated]...\n";

static EPOCH_COUNTER: AtomicU64 = AtomicU64::new(1);

fn next_bridge_epoch() -> u64 {
    let ts = (now_ms().max(1) as u64) << 12;
    let seq = EPOCH_COUNTER.fetch_add(1, Ordering::Relaxed) & 0xfff;
    ts ^ ((std::process::id() as u64) << 4) ^ seq
}

#[derive(Default)]
struct LiveTurnTiming {
    turn_id: Option<String>,
    started_at: Option<std::time::Instant>,
    first_visible_ms: Option<u64>,
    tool_ids: std::collections::HashSet<String>,
}

#[derive(Clone)]
struct SettledTurnTiming {
    turn_id: Option<String>,
    settled_at: std::time::Instant,
    duration_ms: u64,
    first_visible_ms: Option<u64>,
    tool_steps: usize,
}

fn stamp_turn_timing(
    message: &mut SessionMessage,
    first_visible_ms: Option<u64>,
    duration_ms: Option<u64>,
    tool_steps: usize,
) -> bool {
    let mut changed = false;
    {
        let Some(tu) = message.meta.get_mut("turnUsage").and_then(Value::as_object_mut) else {
            return false;
        };
        if let Some(ttft) = first_visible_ms {
            if !tu.contains_key("firstTokenLatencyMs") && !tu.contains_key("firstTokenLatencySource") {
                tu.insert("firstTokenLatencyMs".to_owned(), serde_json::json!(ttft));
                tu.insert(
                    "firstTokenLatencySource".to_owned(),
                    serde_json::json!(super::first_visible_timing::SOURCE),
                );
                changed = true;
            }
        }
        if let Some(dur) = duration_ms.filter(|&ms| ms > 0) {
            if tu.get("durationMs").and_then(Value::as_u64).unwrap_or(0) == 0 {
                tu.insert("durationMs".to_owned(), serde_json::json!(dur));
                changed = true;
            }
        }
        if tu.get("stepCount").and_then(Value::as_u64).unwrap_or(0) == 0 {
            let reqs = tu.get("requestCount").and_then(Value::as_u64).unwrap_or(0) as usize;
            let steps = tool_steps.saturating_add(reqs.max(1));
            if tool_steps > 0 || reqs > 0 {
                tu.insert("stepCount".to_owned(), serde_json::json!(steps));
                changed = true;
            }
        }
    }
    if let Some(dur) = duration_ms.filter(|&ms| ms > 0) {
        if message.meta.get("responseDurationMs").and_then(Value::as_u64).unwrap_or(0) == 0 {
            message.meta["responseDurationMs"] = serde_json::json!(dur);
            changed = true;
        }
    }
    changed
}

struct SessionSlot {
    snapshot: SessionSnapshot,
    events: VecDeque<Arc<SessionEventEnvelope>>,
    tx: broadcast::Sender<Arc<SessionEventEnvelope>>,
    last_touch_ms: i64,
    durable_revision: u64,
    has_durable_snapshot: bool,
    sqlite_ready: bool,
    storage_dirty: sqlite_rows::Dirty,
    unpersisted_stream_bytes: usize,
    last_persist_ms: i64,
    projection_dirty: ProjectionDirty,
    sync_pending: bool,
    sync_scan_receipts: bool,
    markdown_streams: HashMap<(String, usize), super::markdown_blocks::IncrementalMarkdownState>,
    live_turn_timing: LiveTurnTiming,
    settled_turn_timing: Option<SettledTurnTiming>,
}

impl SessionSlot {
    fn new(key: SessionKey, bridge_epoch: u64) -> Self {
        let (tx, _) = broadcast::channel(broadcast_capacity());
        let mut snapshot = SessionSnapshot::empty(key);
        snapshot.bridge_epoch = bridge_epoch;
        snapshot.canonical_meta.subagent_projection_complete = true;
        let now = now_ms();
        Self {
            snapshot,
            events: VecDeque::new(),
            tx,
            last_touch_ms: now,
            durable_revision: 0,
            has_durable_snapshot: false,
            sqlite_ready: false,
            storage_dirty: sqlite_rows::Dirty::default(),
            unpersisted_stream_bytes: 0,
            last_persist_ms: now,
            projection_dirty: ProjectionDirty::ALL,
            sync_pending: false,
            sync_scan_receipts: false,
            markdown_streams: HashMap::new(),
            live_turn_timing: LiveTurnTiming::default(),
            settled_turn_timing: None,
        }
    }

    fn from_snapshot(mut snapshot: SessionSnapshot, bridge_epoch: u64) -> Self {
        let (tx, _) = broadcast::channel(broadcast_capacity());
        snapshot.bridge_epoch = bridge_epoch;
        sync_canonical_meta(&mut snapshot);
        for msg in &mut snapshot.messages {
            project_message_markdown(msg);
        }
        let last_touch_ms = snapshot.updated_at_ms.max(now_ms());
        let durable_revision = snapshot.revision;
        Self {
            snapshot,
            events: VecDeque::new(),
            tx,
            last_touch_ms,
            durable_revision,
            has_durable_snapshot: true,
            sqlite_ready: false,
            // Recovery normalizes aborted streaming rows and native metadata.
            // Persist all normalized messages on the first real mutation.
            storage_dirty: sqlite_rows::Dirty::all(),
            unpersisted_stream_bytes: 0,
            last_persist_ms: last_touch_ms,
            projection_dirty: ProjectionDirty::ALL,
            sync_pending: false,
            sync_scan_receipts: false,
            markdown_streams: HashMap::new(),
            live_turn_timing: LiveTurnTiming::default(),
            settled_turn_timing: None,
        }
    }

    fn earliest_buffered_revision(&self) -> Option<u64> {
        self.events.front().map(|e| e.revision)
    }

    fn replay_since(&self, since_revision: u64) -> ReplayResult {
        let current = self.snapshot.revision;
        if since_revision == current {
            return ReplayResult::Events(Vec::new());
        }
        if since_revision > current {
            return ReplayResult::FullSnapshot(self.snapshot.clone());
        }
        if let Some(earliest) = self.earliest_buffered_revision() {
            if since_revision + 1 >= earliest {
                let events = self
                    .events
                    .iter()
                    .filter(|ev| ev.revision > since_revision)
                    .cloned()
                    .collect();
                return ReplayResult::Events(events);
            }
        }
        ReplayResult::FullSnapshot(self.snapshot.clone())
    }

    fn push_event(&mut self, event: Arc<SessionEventEnvelope>) {
        self.events.push_back(event.clone());
        while self.events.len() > max_events_per_session() {
            self.events.pop_front();
        }
        let _ = self.tx.send(event);
    }
}

pub enum ReplayResult {
    Events(Vec<Arc<SessionEventEnvelope>>),
    FullSnapshot(SessionSnapshot),
}

fn new_persistence_shards() -> Arc<Vec<Mutex<()>>> {
    Arc::new((0..PERSISTENCE_SHARDS).map(|_| Mutex::new(())).collect())
}

#[derive(Default)]
struct SessionIndex {
    // Only opened, active or mutated sessions own transcript bodies and a live
    // replay buffer. Recovery observations use the same lock and exact key.
    loaded: HashMap<SessionKey, SessionSlot>,
    cold: HashMap<SessionKey, SessionSnapshot>,
}

#[derive(Clone)]
pub struct SessionStore {
    inner: Arc<RwLock<SessionIndex>>,
    bridge_epoch: u64,
    persist_dir: Option<PathBuf>,
    persistence_shards: Arc<Vec<Mutex<()>>>,
    persist_actor: Option<Arc<persist_actor::PersistActor>>,
    sync: Option<SessionSync>,
    run_changes: watch::Sender<u64>,
    pub(super) voice_worker_accounts: super::voice_worker::AccountEpoch,
    pricing: Option<crate::services::pricing_catalog::PricingService>,
    auth_catalog: Option<super::auth_catalog::AuthCatalog>,
    quota_tracker: Arc<super::turn_telemetry::TurnQuotaTracker>,
}

impl Default for SessionStore {
    fn default() -> Self {
        Self::new()
    }
}

impl SessionStore {
    pub(super) fn provider_selection_path(&self)->Option<PathBuf>{self.persist_dir.as_ref()?.parent().map(|p|p.join("provider-selection.json"))}
    pub fn new() -> Self {
        Self {
            inner: Arc::new(RwLock::new(SessionIndex::default())),
            bridge_epoch: next_bridge_epoch(),
            persist_dir: None,
            persistence_shards: new_persistence_shards(),
            persist_actor: None,
            sync: None,
            run_changes: watch::channel(0).0,
            voice_worker_accounts: Default::default(),
            pricing: None,
            auth_catalog: None,
            quota_tracker: Arc::new(super::turn_telemetry::TurnQuotaTracker::default()),
        }
    }

    pub(crate) fn with_telemetry_services(
        mut self,
        pricing: Option<crate::services::pricing_catalog::PricingService>,
        auth_catalog: Option<super::auth_catalog::AuthCatalog>,
    ) -> Self {
        self.pricing = pricing;
        self.auth_catalog = auth_catalog.clone();
        if let Some(auth) = auth_catalog {
            let store = self.clone();
            let tracker = self.quota_tracker.clone();
            auth.on_quota_update(Arc::new(move |status| {
                tracker.on_auth_status_updated(&store, status);
            }));
        }
        self
    }

    pub(crate) fn pricing_service(&self) -> Option<&crate::services::pricing_catalog::PricingService> {
        self.pricing.as_ref()
    }

    pub fn with_home_dir(home_dir: PathBuf) -> Self {
        let persist_dir = home_dir.join(".agclio").join("session_runtime");
        let bridge_epoch = next_bridge_epoch();
        let mut map = SessionIndex::default();
        for entry in snapshot_backend::entries(&persist_dir) {
            let (key,header)=match entry {Ok(entry)=>entry.parts(),Err(e)=>{eprintln!("runtime persisted directory row unavailable: {e}");continue}};
            if let Some(header)=header.filter(|h|!h.requires_full_recovery) {
                map.cold.insert(key,header.observation(bridge_epoch));continue;
            }
            if let Ok(Some(mut snap))=snapshot_backend::read(&persist_dir,&key) {
                normalize_recovered_snapshot(&mut snap);
                map.loaded.insert(key,SessionSlot::from_snapshot(snap,bridge_epoch));
            }
        }
        Self {
            inner: Arc::new(RwLock::new(map)),
            bridge_epoch,
            persist_dir: Some(persist_dir),
            persistence_shards: new_persistence_shards(),
            persist_actor: None,
            sync: Some(SessionSync::new(home_dir)),
            run_changes: watch::channel(0).0,
            voice_worker_accounts: Default::default(),
            pricing: None,
            auth_catalog: None,
            quota_tracker: Arc::new(super::turn_telemetry::TurnQuotaTracker::default()),
        }
    }

    /// Enables the dedicated single-writer background persistence actor so live
    /// `apply_delta` calls never block Tokio workers on SQLite or secondary sync.
    pub fn with_async_persistence(mut self) -> Self {
        if let (Some(persist_dir), None) = (self.persist_dir.clone(), &self.persist_actor) {
            let actor = persist_actor::PersistActor::spawn(persist_actor::PersistContext {
                inner: self.inner.clone(),
                persist_dir,
                persistence_shards: self.persistence_shards.clone(),
                sync: self.sync.clone(),
                run_changes: self.run_changes.clone(),
            });
            self.persist_actor = Some(Arc::new(actor));
        }
        self
    }

    pub(crate) fn subscribe_run_changes(&self) -> watch::Receiver<u64> {
        self.run_changes.subscribe()
    }

    pub(super) fn run_directory(&self, profile: &str, runtime: Option<&str>) -> Vec<SessionSnapshot> {
        let guard = self.inner.read().unwrap_or_else(|e| e.into_inner());
        let mut rows: Vec<_> = guard.loaded.values().map(|slot| &slot.snapshot)
            .filter(|s| s.key.profile == profile && !s.canonical_meta.archived &&
                runtime.is_none_or(|id| s.canonical_meta.runtime_id.as_deref() == Some(id)))
            .map(|s|{
                let mut row=super::run_directory::observation(s);
                if row.native_ext["voiceOperation"].is_object(){
                    let worker=&s.native_ext["voiceWorker"];
                    let worker_account=worker["runtimeId"].as_str().map(|r|self.voice_worker_accounts.get(profile,r)).unwrap_or(u64::MAX);
                    let source_account=worker["source"]["runtimeId"].as_str().map(|r|self.voice_worker_accounts.get(profile,r)).unwrap_or(u64::MAX);
                    if !super::voice_worker_link::current_scope(s,worker_account,source_account){
                        if let Some(ext)=row.native_ext.as_object_mut(){ext.remove("voiceWorker");ext.remove("voiceOperation");}
                    }
                }
                row
            }).collect();
        rows.extend(guard.cold.values().filter(|s| s.key.profile == profile
            && !s.canonical_meta.archived
            && runtime.is_none_or(|id| s.canonical_meta.runtime_id.as_deref() == Some(id))).cloned());
        rows.sort_by(|a,b| a.key.provider.as_str().cmp(b.key.provider.as_str())
            .then_with(|| a.key.conversation_id.cmp(&b.key.conversation_id)));
        rows
    }

    fn signal_run_change(&self) { self.run_changes.send_modify(|r| *r = r.wrapping_add(1)); }
    pub(crate) fn invalidate_voice_worker_account(&self,profile:&str,runtime:&str){
        self.voice_worker_accounts.invalidate(profile,runtime);
        self.signal_run_change();
    }

    pub fn bridge_epoch(&self) -> u64 {
        self.bridge_epoch
    }

    pub fn sync(&self) -> Option<&SessionSync> {
        self.sync.as_ref()
    }

    pub fn snapshot(&self, key: &SessionKey) -> Option<SessionSnapshot> {
        let cached = {
            let guard = self.inner.read().unwrap_or_else(|e| e.into_inner());
            guard.loaded.get(key).map(|slot| slot.snapshot.clone())
        };
        cached.or_else(|| self.restore_snapshot(key))
    }

    pub(crate) fn inspect_snapshot<T>(
        &self, key: &SessionKey, inspect: impl FnOnce(&SessionSnapshot) -> T,
    ) -> Option<T> {
        {
            let guard = self.inner.read().unwrap_or_else(|e| e.into_inner());
            if let Some(slot) = guard.loaded.get(key) {
                return Some(inspect(&slot.snapshot));
            }
        }
        self.restore_snapshot(key).as_ref().map(inspect)
    }

    /// A recovered display snapshot normalizes an interrupted run to Idle.
    /// Extraction cannot use that synthetic Idle as native completion evidence.
    pub(crate) fn memory_completion_snapshot(&self,key:&SessionKey,epoch:u64)->Option<SessionSnapshot>{
        if self.bridge_epoch==epoch{return self.snapshot(key)}
        let raw=snapshot_backend::read(self.persist_dir.as_ref()?,key).ok()??;
        (raw.key==*key&&raw.bridge_epoch==epoch&&raw.run_state.phase==RunPhase::Idle&&
            raw.messages.iter().all(|m|!m.streaming)).then_some(raw)
    }

    fn restore_snapshot(&self, key: &SessionKey) -> Option<SessionSnapshot> {
        let dir = self.persist_dir.as_ref()?;
        let mut snapshot = snapshot_backend::read(dir,key).ok()??;
        if snapshot.key != *key {
            return None;
        }
        snapshot.bridge_epoch = self.bridge_epoch;
        snapshot.canonical_meta.usage_projection = None;
        normalize_recovered_snapshot(&mut snapshot);
        sync_canonical_meta(&mut snapshot);
        normalize_snapshot_messages(&mut snapshot);
        if snapshot.key.provider==ProviderId::Dsh {
            super::turn_telemetry::normalize_legacy_dsh_prices(&mut snapshot);
        }
        if !snapshot.messages.is_empty() || snapshot.usage.total_tokens > 0 || snapshot.native_ext.get("cost").is_some() {
            let mut usage=snapshot.usage.clone();
            let prices_complete = usage.total_tokens > 0;
            super::turn_telemetry::enrich_usage_summary(&mut usage,&snapshot,self.pricing.as_ref());
            snapshot.usage=usage;
            usage_projection::mark(&mut snapshot, prices_complete);
        }
        Some(snapshot)
    }

    fn restore_slot(&self, key: &SessionKey) -> SessionSlot {
        match self.restore_snapshot(key) {
            Some(snapshot) => SessionSlot::from_snapshot(snapshot, self.bridge_epoch),
            None => SessionSlot::new(key.clone(), self.bridge_epoch),
        }
    }

    // Directory/UI observation only: a cold header is no proof of a live
    // native process and is never used to authorize commands or settle turns.
    pub(super) fn history_phase(&self, key: &SessionKey) -> Option<RunPhase> {
        {
            let guard = self.inner.read().unwrap_or_else(|e| e.into_inner());
            if let Some(slot) = guard.loaded.get(key) { return Some(slot.snapshot.run_state.phase); }
            if let Some(row) = guard.cold.get(key) { return Some(row.run_state.phase); }
        }
        self.inspect_snapshot(key, |snapshot| snapshot.run_state.phase)
    }

    /// A directory-only negative hint for a Codex native owner lookup. A known
    /// history row without a matching generation can never promote a cold
    /// native directory receipt to a live owner. Any positive or unknown hint
    /// must still consult the complete snapshot for the existing receipt.
    pub(super) fn codex_history_owner_hint(&self, key: &SessionKey) -> Option<Option<(String, u64)>> {
        debug_assert_eq!(key.provider, super::types::ProviderId::Codex);
        let index = self.inner.read().unwrap_or_else(|e| e.into_inner());
        let observation = index.loaded.get(key).map(|slot| &slot.snapshot)
            .or_else(|| index.cold.get(key))?;
        let owner = &observation.native_ext["codexOwner"];
        Some(owner["runtimeId"].as_str().zip(owner["generation"].as_u64())
            .map(|(runtime, generation)| (runtime.to_owned(), generation)))
    }

    pub fn snapshot_or_empty(&self, key: &SessionKey) -> SessionSnapshot {
        self.snapshot(key).unwrap_or_else(|| {
            let mut snap = SessionSnapshot::empty(key.clone());
            snap.bridge_epoch = self.bridge_epoch;
            snap
        })
    }

    /// Atomically subscribes to a session key and returns either incremental events
    /// since `since_revision` or a full snapshot when replay is not possible or `since_epoch` mismatches.
    pub fn subscribe(
        &self,
        key: &SessionKey,
        since_revision: Option<u64>,
    ) -> (
        broadcast::Receiver<Arc<SessionEventEnvelope>>,
        ReplayResult,
    ) {
        self.subscribe_with_epoch(key, since_revision, None)
    }

    pub fn subscribe_with_epoch(
        &self,
        key: &SessionKey,
        since_revision: Option<u64>,
        since_epoch: Option<u64>,
    ) -> (
        broadcast::Receiver<Arc<SessionEventEnvelope>>,
        ReplayResult,
    ) {
        let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
        evict_if_needed(&mut guard, key, self.persist_dir.is_some());
        let epoch = self.bridge_epoch;
        let previous_cold = guard.cold.remove(key);
        let slot = guard.loaded
            .entry(key.clone())
            .or_insert_with(|| self.restore_slot(key));
        if previous_cold.as_ref().is_some_and(|row| !super::run_directory::same_observation(row, &super::run_directory::observation(&slot.snapshot))) {
            self.signal_run_change();
        }
        slot.last_touch_ms = now_ms();
        let rx = slot.tx.subscribe();
        let epoch_mismatch = since_epoch.is_some_and(|e| e != 0 && e != epoch);
        let initial = if epoch_mismatch {
            ReplayResult::FullSnapshot(slot.snapshot.clone())
        } else {
            match since_revision {
                Some(rev) if rev > 0 => slot.replay_since(rev),
                _ => ReplayResult::FullSnapshot(slot.snapshot.clone()),
            }
        };
        (rx, initial)
    }

    /// Replaces the full snapshot for `key` while monotonically advancing revision.
    pub fn replace_snapshot(&self, snapshot: SessionSnapshot) -> SessionSnapshot {
        self.replace_snapshot_at_revision(snapshot, None).expect("unconditional replacement")
    }

    pub(crate) fn replace_snapshot_at_revision(
        &self, mut snapshot: SessionSnapshot, expected: Option<u64>,
    ) -> Option<SessionSnapshot> {
        let key = snapshot.key.clone();
        let persistence = if self.persist_actor.is_none() {
            self.lock_persistence(&key)
        } else {
            None
        };
        let epoch = self.bridge_epoch;
        let stored = {
            let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
            evict_if_needed(&mut guard, &key, self.persist_dir.is_some());
            let previous_cold = guard.cold.remove(&key);
            let slot = guard.loaded
                .entry(key.clone())
                .or_insert_with(|| self.restore_slot(&key));
            if previous_cold.as_ref().is_some_and(|row| !super::run_directory::same_observation(row, &super::run_directory::observation(&slot.snapshot))) {
                self.signal_run_change();
            }
            if expected.is_some_and(|revision| revision != slot.snapshot.revision) {
                return None;
            }
            // A native refresh replaces protocol data, not the local once-only
            // metadata request receipt or a user-rename cancellation.
            if let Some(title_attempt)=slot.snapshot.native_ext.get("automaticTitle") {
                if !snapshot.native_ext.is_object() {snapshot.native_ext=serde_json::json!({});}
                snapshot.native_ext["automaticTitle"]=title_attempt.clone();
                if matches!(title_attempt["state"].as_str(),Some("generated"|"manual"))
                    && super::title_generation::actual_title(&snapshot).is_none()
                {
                    // Keep the previously acknowledged name only while the
                    // replacement has no native name; a real native change wins.
                    if let Some(title)=super::title_generation::actual_title(&slot.snapshot) {
                        snapshot.native_ext["title"]=serde_json::json!(title);
                    }
                }
            }
            super::memory_context_boundary::retain_on_replace(&slot.snapshot,&mut snapshot);
            let next_rev = slot.snapshot.revision.max(snapshot.revision).saturating_add(1);
            let ts = now_ms();
            snapshot.bridge_epoch = epoch;
            snapshot.revision = next_rev;
            snapshot.updated_at_ms = ts;
            sync_canonical_meta(&mut snapshot);
            super::telemetry_recovery::retain_history_receipts(&slot.snapshot, &mut snapshot);
            normalize_snapshot_messages(&mut snapshot);
            let mut ctx_enriched = snapshot.context_state.clone();
            super::turn_telemetry::enrich_context_state(&mut ctx_enriched, &snapshot, self.pricing.as_ref());
            snapshot.context_state = ctx_enriched;
            let mut usage_enriched = snapshot.usage.clone();
            let prices_complete = usage_enriched.total_tokens > 0;
            super::turn_telemetry::enrich_usage_summary(&mut usage_enriched, &snapshot, self.pricing.as_ref());
            snapshot.usage = usage_enriched;
            usage_projection::mark(&mut snapshot, prices_complete);
            let before = (self.run_changes.receiver_count()>0).then(|| super::run_directory::observation(&slot.snapshot));
            slot.storage_dirty.merge(sqlite_rows::Dirty::replacement(&slot.snapshot,&snapshot));
            slot.snapshot = snapshot.clone();
            slot.projection_dirty = ProjectionDirty::default();
            if self.persist_actor.is_some() {
                slot.sync_pending = true;
            }
            slot.markdown_streams.clear();
            if before.as_ref().is_some_and(|old| !super::run_directory::same_observation(old, &super::run_directory::observation(&slot.snapshot))) {
                self.signal_run_change();
            }
            slot.last_touch_ms = ts;
            let event = Arc::new(SessionEventEnvelope {
                key,
                bridge_epoch: epoch,
                revision: next_rev,
                ts_ms: ts,
                delta: SessionDelta::SnapshotReplaced {
                    snapshot: Box::new(snapshot.clone()),
                },
                canonical_meta: None,
                markdown_block_patch: None,
                resolved_plans: None,
                subagent_resolved: false,
                resolved_subagents: None,
                folded_children: Vec::new(),
            });
            slot.push_event(event);
            snapshot
        };
        if let Some(actor) = &self.persist_actor {
            actor.flush_key(stored.key.clone(), Some(expected.is_some()));
        } else {
            self.persist_current_checkpoint(&stored.key);
            if let Some(sync) = &self.sync {
                let failed = sync.sync_snapshot(&stored, expected.is_some());
                self.retry_projection(&stored.key, failed);
            }
        }
        drop(persistence);
        Some(stored)
    }

    /// Applies an incremental delta to `key`, updates the authoritative snapshot,
    /// and fans out the versioned envelope to active subscribers.
    pub fn apply_delta(&self, key: &SessionKey, delta: SessionDelta) -> Arc<SessionEventEnvelope> {
        self.apply_delta_if(key, delta, |_| true).expect("unconditional delta")
    }

    /// A provider with native turn IDs may finish the matching turn, not a newer
    /// turn on the same conversation. The owner fence stays at the adapter boundary.
    pub(crate) fn settle_native_turn(
        &self, key: &SessionKey, turn: &str, run_state: RunState,
        owns: impl Fn(Option<&SessionSnapshot>) -> bool,
    ) -> bool {
        self.apply_delta_if(key, SessionDelta::RunStateChanged { run_state }, |current| {
            owns(current) && current.is_none_or(|s|
                s.run_state.active_turn_id.as_deref().is_none_or(|active| active == turn))
        }).is_some()
    }

    /// A genuinely retired provider execution is not an ordinary UI socket EOF.
    /// Preserve the partial transcript and record unconfirmed outcome, not completion.
    pub(crate) fn native_owner_disconnected(
        &self, key: &SessionKey, reason: &str,
        owns: impl Fn(&SessionSnapshot) -> bool,
    ) -> bool {
        let previous = self.inspect_snapshot(key, |s| {
            (owns(s) && matches!(s.run_state.phase, RunPhase::Starting | RunPhase::Running |
                RunPhase::WaitingApproval | RunPhase::Cancelling)).then(|| s.run_state.clone())
        }).flatten();
        let Some(previous) = previous else { return false; };
        self.apply_delta_if(key, SessionDelta::RunStateChanged { run_state: RunState {
            phase: RunPhase::Error,
            active_turn_id: None,
            status_text: None,
            error: Some(format!("{reason}. Native turn outcome is unconfirmed; check the conversation before retrying.")),
        }}, |current| current.is_some_and(|s| owns(s) && s.run_state == previous)).is_some()
    }

    pub(crate) fn mark_turn_cancelling(&self, key: &SessionKey, previous: Option<(u64, Option<String>)>) {
        let Some((revision, turn_id)) = previous else { return };
        let delta = SessionDelta::RunStateChanged {
            run_state: super::types::RunState {
                phase: RunPhase::Cancelling,
                active_turn_id: turn_id.clone(),
                status_text: Some("Interrupting".to_owned()),
                error: None,
            },
        };
        self.apply_delta_if(key, delta, |snap| {
            let Some(snap) = snap else { return false };
            matches!(snap.run_state.phase, RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval)
                && snap.run_state.active_turn_id == turn_id
                && (turn_id.is_some() || snap.revision == revision)
        });
    }

    pub(crate) fn apply_delta_if(
        &self,
        key: &SessionKey,
        delta: SessionDelta,
        accepts: impl FnOnce(Option<&SessionSnapshot>) -> bool,
    ) -> Option<Arc<SessionEventEnvelope>> {
        let delta_is_durable = should_persist_delta(&delta);
        let stream_bytes = stream_delta_bytes(&delta);
        let async_persist = self.persist_actor.is_some();
        let mut persistence = if delta_is_durable && !async_persist { self.lock_persistence(key) } else { None };
        let epoch = self.bridge_epoch;
        let (event, persisted_snap, checkpoint_needed, dirty, quota_hook, context_refresh, timing_upsert) = {
            let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
            // A missing RAM slot is not proof that no durable owner exists.
            let recovered = if guard.loaded.contains_key(key) { None } else { self.restore_snapshot(key) };
            if !accepts(guard.loaded.get(key).map(|slot| &slot.snapshot).or(recovered.as_ref())) { return None; }
            evict_if_needed(&mut guard, key, self.persist_dir.is_some());
            let previous_cold = guard.cold.remove(key);
            let slot = guard.loaded.entry(key.clone()).or_insert_with(|| match recovered {
                Some(snapshot) => SessionSlot::from_snapshot(snapshot, self.bridge_epoch),
                None => SessionSlot::new(key.clone(), self.bridge_epoch),
            });
            if previous_cold.as_ref().is_some_and(|row| !super::run_directory::same_observation(row, &super::run_directory::observation(&slot.snapshot))) {
                self.signal_run_change();
            }
            let prev_phase = slot.snapshot.run_state.phase;
            let prev_turn_id = slot.snapshot.run_state.active_turn_id.clone();
            let mut usage_inputs_changed = false;
            let mut delta = prepare_wire_delta(&slot.snapshot, delta, &mut usage_inputs_changed);
            let mut usage_prices_complete = None;
            match &mut delta {
                SessionDelta::ContextUpdated { context_state } => {
                    super::turn_telemetry::enrich_context_state(context_state, &slot.snapshot, self.pricing.as_ref());
                }
                SessionDelta::UsageUpdated { usage } => {
                    usage_prices_complete = Some(usage.total_tokens > 0);
                    super::turn_telemetry::enrich_usage_summary(usage, &slot.snapshot, self.pricing.as_ref());
                }
                SessionDelta::SnapshotReplaced { snapshot } => {
                    recover_legacy_plan_owners(snapshot);
                    recover_legacy_subagent_owners(snapshot);
                    snapshot.canonical_meta.plan_projection_complete = true;
                    snapshot.canonical_meta.subagent_projection_complete = true;
                    for message in &mut snapshot.messages {
                        project_message_markdown(message);
                    }
                    super::memory_context_boundary::retain_on_replace(&slot.snapshot,snapshot);
                    super::telemetry_recovery::retain_history_receipts(&slot.snapshot, snapshot);
                    let mut ctx = snapshot.context_state.clone();
                    super::turn_telemetry::enrich_context_state(&mut ctx, snapshot, self.pricing.as_ref());
                    snapshot.context_state = ctx;
                    let mut u = snapshot.usage.clone();
                    usage_prices_complete = Some(u.total_tokens > 0);
                    super::turn_telemetry::enrich_usage_summary(&mut u, snapshot, self.pricing.as_ref());
                    snapshot.usage = u;
                }
                _ => {}
            }
            let track_run = self.run_changes.receiver_count()>0 && (matches!(&delta, SessionDelta::RunStateChanged { .. } | SessionDelta::ApprovalAdded { .. } |
                SessionDelta::ApprovalResolved { .. } | SessionDelta::CanonicalMetaUpdated { .. } |
                SessionDelta::ConfigUpdated { .. } | SessionDelta::NativeExtPatched { .. } | SessionDelta::SnapshotReplaced { .. })
                || super::voice_worker_link::affects_observation(&slot.snapshot,&delta));
            let old_run = track_run.then(|| super::run_directory::observation(&slot.snapshot));
            let ts = now_ms();
            let next_rev = slot.snapshot.revision.saturating_add(1);
            slot.snapshot.bridge_epoch = epoch;
            // Subsequent chunks appended to an already non-empty tail reasoning block
            // do not alter `derive_turn_summaries` (which only checks non-emptiness).
            let skip_thought_turn_summary = match &delta {
                SessionDelta::ThoughtAppend { message_id, .. } => {
                    slot.snapshot.canonical_meta.turn_summaries.is_some()
                        && slot.snapshot.messages.iter().rev().find(|m| m.id == *message_id).is_some_and(|m| {
                            m.streaming
                                && matches!(
                                    m.blocks.last(),
                                    Some(MessageBlock::Reasoning { text }) if !text.trim().is_empty()
                                )
                        })
                }
                _ => false,
            };
            let meta_before = (usage_inputs_changed || usage_prices_complete.is_some() || matches!(&delta,
                SessionDelta::NativeExtPatched { .. } | SessionDelta::ConfigUpdated { .. } |
                SessionDelta::RunStateChanged { .. } | SessionDelta::ToolRecordUpsert { .. } |
                SessionDelta::MessageUpsert { .. } | SessionDelta::MessageFinish { .. })
                || (matches!(&delta, SessionDelta::ThoughtAppend { .. }) && !skip_thought_turn_summary))
                .then(|| slot.snapshot.canonical_meta.clone());
            let previous_plans = matches!(&delta, SessionDelta::NativeExtPatched { patch }
                if key.provider == ProviderId::Dsh && (patch.get("todos").is_some() ||
                    patch.get("dshOwner").is_some_and(|owner| Some(owner) != slot.snapshot.native_ext.get("dshOwner"))))
                .then(|| slot.snapshot.plans.clone());
            let changed = ProjectionDirty::for_delta(&slot.snapshot, &delta);
            slot.projection_dirty.merge(changed);
            let mut markdown_block_patch: Option<super::types::MarkdownBlockPatch> = None;
            let mut subagent_rows_changed = false;
            let mut folded_children = Vec::new();
            if matches!(&delta,SessionDelta::SnapshotReplaced{..}){
                // Replacement reducer owns the whole new snapshot. Move (do not
                // clone) the former vector and compare the normalized rows once.
                slot.markdown_streams.clear();
                let previous=std::mem::take(&mut slot.snapshot.messages);
                apply_delta_to_snapshot(&mut slot.snapshot,&delta,next_rev,ts);
                slot.storage_dirty.merge(sqlite_rows::Dirty::replacement_messages(&previous,&slot.snapshot.messages));
            }else{
                slot.storage_dirty.mark_delta(&slot.snapshot,&delta);
                let (folded_rows, child_changed, receipts)=apply_delta_to_snapshot_with_fold_rows(&mut slot.snapshot,&delta,next_rev,ts);
                slot.storage_dirty.mark_rows(folded_rows);
                subagent_rows_changed = child_changed;
                folded_children = receipts;
                match &delta {
                    SessionDelta::MessageAppend { message_id, role, .. } if role == "assistant" => {
                        if let Some(msg) = slot.snapshot.messages.iter_mut().find(|m| m.id == *message_id) {
                            if let Some((block_idx, MessageBlock::Text { text, markdown_blocks })) =
                                msg.blocks.iter_mut().enumerate().rev().find(|(_, b)| matches!(b, MessageBlock::Text { .. }))
                            {
                                let state = slot.markdown_streams.entry((message_id.clone(), block_idx)).or_default();
                                let (parsed, patch) = state.update(message_id, block_idx, text);
                                *markdown_blocks = parsed;
                                markdown_block_patch = Some(patch);
                            }
                        }
                    }
                    SessionDelta::MessageFinish { message_id, .. } => {
                        if let Some(msg) = slot.snapshot.messages.iter_mut().find(|m| m.id == *message_id && m.role == "assistant") {
                            for (block_idx, b) in msg.blocks.iter_mut().enumerate() {
                                if let MessageBlock::Text { text, markdown_blocks } = b {
                                    let state = slot.markdown_streams.entry((message_id.clone(), block_idx)).or_default();
                                    let (parsed, patch) = state.update(message_id, block_idx, text);
                                    *markdown_blocks = parsed;
                                    markdown_block_patch = Some(patch.with_previous(markdown_block_patch.take()));
                                }
                            }
                        }
                        slot.markdown_streams.retain(|(mid, _), _| mid != message_id);
                    }
                    SessionDelta::MessageUpsert { message } => {
                        slot.markdown_streams.retain(|(mid, _), _| mid != &message.id);
                    }
                    _ => {}
                }
                if matches!(
                    &delta,
                    SessionDelta::ToolRecordUpsert { .. }
                        | SessionDelta::MessageUpsert { .. }
                        | SessionDelta::MessageFinish { .. }
                ) || (matches!(&delta, SessionDelta::ThoughtAppend { .. }) && !skip_thought_turn_summary) {
                    let derived_turns = feed_projection::derive_turn_summaries(&slot.snapshot);
                    slot.snapshot.canonical_meta.turn_summaries = Some(derived_turns);
                }
            }
            if let Some(prices_complete) = usage_prices_complete {
                slot.snapshot.bridge_epoch = epoch;
                usage_projection::mark(&mut slot.snapshot, prices_complete);
            } else if usage_inputs_changed {
                slot.snapshot.canonical_meta.usage_projection = None;
            }
            let context_refresh = if matches!(&delta, SessionDelta::ConfigUpdated { .. }) {
                let mut next_ctx = slot.snapshot.context_state.clone();
                if let Some(model) = super::turn_telemetry::active_model_from_snapshot(&slot.snapshot) {
                    if next_ctx.model_id.as_deref().is_some_and(|old| !old.eq_ignore_ascii_case(&model)) {
                        // This is a confirmed configuration update, not a new
                        // native context measurement for the selected model.
                        next_ctx.model_id = Some(model);
                        next_ctx.max_tokens=0;
                        next_ctx.max_tokens_estimated=false;
                        next_ctx.percent=None;
                    }
                }
                super::turn_telemetry::enrich_context_state(&mut next_ctx, &slot.snapshot, self.pricing.as_ref());
                (next_ctx != slot.snapshot.context_state).then_some(next_ctx)
            } else {
                None
            };
            let quota_hook = if matches!(&delta, SessionDelta::RunStateChanged { .. }) {
                let next_phase = slot.snapshot.run_state.phase;
                let next_turn_id = slot.snapshot.run_state.active_turn_id.clone();
                let runtime_id = slot.snapshot.canonical_meta.runtime_id.clone();
                let was_active = matches!(prev_phase, RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling);
                let is_active = matches!(next_phase, RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling);
                if (!was_active && is_active) || (is_active && next_turn_id.is_some() && next_turn_id != prev_turn_id) {
                    Some((true, next_turn_id, runtime_id))
                } else if was_active && !is_active {
                    Some((false, prev_turn_id, runtime_id))
                } else {
                    None
                }
            } else {
                None
            };
            let mut timing_upsert: Option<SessionMessage> = None;
            if key.provider != ProviderId::Acp {
                match &delta {
                    SessionDelta::MessageAppend { role, delta: text, .. }
                        if role == "assistant" && !text.trim().is_empty() =>
                    {
                        if let Some(started) = slot.live_turn_timing.started_at {
                            if slot.live_turn_timing.first_visible_ms.is_none() {
                                slot.live_turn_timing.first_visible_ms =
                                    Some(started.elapsed().as_millis().min(u64::MAX as u128) as u64);
                            }
                        }
                    }
                    SessionDelta::MessageUpsert { message } if message.role == "assistant" => {
                        if !message.text.trim().is_empty() {
                            if let Some(started) = slot.live_turn_timing.started_at {
                                if slot.live_turn_timing.first_visible_ms.is_none() {
                                    slot.live_turn_timing.first_visible_ms =
                                        Some(started.elapsed().as_millis().min(u64::MAX as u128) as u64);
                                }
                            }
                        }
                        if !message.streaming && message.meta.get("turnUsage").is_some_and(Value::is_object) {
                            let matched_settled = slot.settled_turn_timing.as_ref().filter(|s| {
                                s.settled_at.elapsed().as_secs() <= 15
                                    && (s.turn_id.is_none()
                                        || message.turn_id.is_none()
                                        || s.turn_id == message.turn_id)
                            });
                            if let Some(settled) = matched_settled {
                                if let Some(mut candidate) = slot
                                    .snapshot
                                    .messages
                                    .iter()
                                    .rev()
                                    .find(|m| m.id == message.id)
                                    .cloned()
                                {
                                    if stamp_turn_timing(
                                        &mut candidate,
                                        settled.first_visible_ms,
                                        Some(settled.duration_ms),
                                        settled.tool_steps,
                                    ) {
                                        timing_upsert = Some(candidate);
                                    }
                                }
                            } else if let Some(started) = slot.live_turn_timing.started_at {
                                if let Some(mut candidate) = slot
                                    .snapshot
                                    .messages
                                    .iter()
                                    .rev()
                                    .find(|m| m.id == message.id)
                                    .cloned()
                                {
                                    let elapsed = started.elapsed().as_millis().min(u64::MAX as u128) as u64;
                                    if stamp_turn_timing(
                                        &mut candidate,
                                        slot.live_turn_timing.first_visible_ms,
                                        (elapsed > 0).then_some(elapsed),
                                        slot.live_turn_timing.tool_ids.len(),
                                    ) {
                                        timing_upsert = Some(candidate);
                                    }
                                }
                            }
                        }
                    }
                    SessionDelta::ToolRecordUpsert { tool, .. } => {
                        if slot.live_turn_timing.started_at.is_some() && !tool.id.is_empty() {
                            slot.live_turn_timing.tool_ids.insert(tool.id.clone());
                        }
                    }
                    _ => {}
                }
                if let Some((started_turn, ref turn_id, _)) = quota_hook {
                    if started_turn {
                        slot.live_turn_timing = LiveTurnTiming {
                            turn_id: turn_id.clone(),
                            started_at: Some(std::time::Instant::now()),
                            first_visible_ms: None,
                            tool_ids: std::collections::HashSet::new(),
                        };
                        slot.settled_turn_timing = None;
                    } else if let Some(started) = slot.live_turn_timing.started_at.take() {
                        let duration_ms = started.elapsed().as_millis().min(u64::MAX as u128) as u64;
                        let settled = SettledTurnTiming {
                            turn_id: turn_id.clone().or_else(|| slot.live_turn_timing.turn_id.take()),
                            settled_at: std::time::Instant::now(),
                            duration_ms,
                            first_visible_ms: slot.live_turn_timing.first_visible_ms.take(),
                            tool_steps: slot.live_turn_timing.tool_ids.len(),
                        };
                        slot.live_turn_timing.tool_ids.clear();
                        let target = slot
                            .snapshot
                            .messages
                            .iter()
                            .rev()
                            .find(|m| {
                                m.role == "assistant"
                                    && m.meta.get("turnUsage").is_some_and(Value::is_object)
                                    && (settled.turn_id.is_none()
                                        || m.turn_id.is_none()
                                        || m.turn_id == settled.turn_id)
                            })
                            .cloned();
                        if let Some(mut candidate) = target {
                            if stamp_turn_timing(
                                &mut candidate,
                                settled.first_visible_ms,
                                Some(settled.duration_ms),
                                settled.tool_steps,
                            ) {
                                timing_upsert = Some(candidate);
                            }
                        }
                        slot.settled_turn_timing = Some(settled);
                    }
                }
            }
            if old_run.as_ref().is_some_and(|old| !super::run_directory::same_observation(old, &super::run_directory::observation(&slot.snapshot))) {
                self.signal_run_change();
            }
            let resolved_plans = previous_plans.filter(|before| *before != slot.snapshot.plans)
                .map(|_| slot.snapshot.plans.clone());
            if key.provider == ProviderId::Dsh {
                // The provider's raw todo list is consumed by Rust. The peer sees
                // only the resolved typed plans, in this same native revision.
                if let SessionDelta::NativeExtPatched { patch: Value::Object(patch) } = &mut delta {
                    patch.remove("todos");
                }
            }
            if let SessionDelta::CanonicalMetaUpdated { canonical_meta } = &mut delta {
                canonical_meta.plan_projection_complete = true;
                canonical_meta.subagent_projection_complete = true;
            }
            let subagent_resolved = if let SessionDelta::SubagentUpdated { subagent } = &mut delta {
                if let Some(index) = super::subagent_types::resolved_subagent_index(&slot.snapshot.subagents, subagent) {
                    let row = &slot.snapshot.subagents[index];
                    *subagent = row.clone();
                    true
                } else { false }
            } else { false };
            let resolved_subagents = subagent_rows_changed.then(|| slot.snapshot.subagents.clone());
            if let SessionDelta::SnapshotReplaced { snapshot } = &mut delta {
                snapshot.subagents = slot.snapshot.subagents.clone();
            }
            let canonical_meta = meta_before.filter(|before| *before != slot.snapshot.canonical_meta)
                .map(|_| slot.snapshot.canonical_meta.clone());
            slot.last_touch_ms = ts;
            let mut checkpoint_needed = false;
            if delta_is_durable {
                slot.last_persist_ms = ts;
                if async_persist {
                    slot.sync_pending = true;
                    if super::sync::delta_needs_receipt_scan(&delta) {
                        slot.sync_scan_receipts = true;
                    }
                }
            } else if stream_bytes > 0 {
                slot.unpersisted_stream_bytes = slot.unpersisted_stream_bytes.saturating_add(stream_bytes);
                if self.persist_dir.is_some()
                    && (slot.unpersisted_stream_bytes >= STREAM_CHECKPOINT_BYTES
                        || ts.saturating_sub(slot.last_persist_ms) >= STREAM_CHECKPOINT_INTERVAL_MS)
                {
                    slot.last_persist_ms = ts;
                    checkpoint_needed = true;
                }
            }
            let event = Arc::new(SessionEventEnvelope {
                key: key.clone(),
                bridge_epoch: epoch,
                revision: next_rev,
                ts_ms: ts,
                delta,
                canonical_meta,
                markdown_block_patch,
                resolved_plans,
                subagent_resolved,
                resolved_subagents,
                folded_children,
            });
            slot.push_event(event.clone());
            let snap = (!async_persist && delta_is_durable && self.sync.is_some()).then(|| slot.snapshot.clone());
            let dirty = if !async_persist && delta_is_durable { std::mem::take(&mut slot.projection_dirty) }
                else { ProjectionDirty::default() };
            (event, snap, checkpoint_needed, dirty, quota_hook, context_refresh, timing_upsert)
        };
        if let Some(actor) = &self.persist_actor {
            if delta_is_durable || checkpoint_needed {
                actor.enqueue(key.clone());
            }
        } else if delta_is_durable {
            self.persist_current_checkpoint(key);
            if let (Some(sync), Some(snap)) = (&self.sync, persisted_snap) {
                let failed = sync.sync_delta(&snap, &event.delta, dirty);
                self.retry_projection(key, failed);
            }
        } else if checkpoint_needed {
            // Capture the checkpoint only after acquiring the same shard used by
            // delete/replace. A queued stream write must not recreate a removed session.
            persistence = self.lock_persistence(key);
            self.persist_current_checkpoint(key);
        }
        drop(persistence);
        if let Some(next_ctx) = context_refresh {
            let _ = self.apply_delta(key, SessionDelta::ContextUpdated { context_state: next_ctx });
        }
        if let Some(message) = timing_upsert {
            let _ = self.apply_delta(key, SessionDelta::MessageUpsert { message });
        }
        if let (Some((started, turn_id, runtime_id)), Some(auth)) = (quota_hook, self.auth_catalog.as_ref()) {
            if started {
                self.quota_tracker.on_turn_started(key, turn_id, runtime_id, auth);
            } else {
                self.quota_tracker.on_turn_settled(self, key, runtime_id, auth);
            }
        }
        Some(event)
    }

    fn retry_projection(&self, key: &SessionKey, failed: ProjectionDirty) {
        if failed.history || failed.usage {
            if let Some(slot) = self.inner.write().unwrap_or_else(|e| e.into_inner()).loaded.get_mut(key) {
                slot.projection_dirty.merge(failed);
            }
        }
    }

    // The caller holds the persistence shard. Never write a captured snapshot
    // of a removed slot or a revision from before that lock was acquired.
    fn persist_current_checkpoint(&self,key:&SessionKey)->bool {
        let Some(dir)=&self.persist_dir else{return false};
        let (checkpoint,dirty,ready)={
            let mut guard=self.inner.write().unwrap_or_else(|e|e.into_inner());
            let Some(slot)=guard.loaded.get_mut(key) else{return false};
            if slot.snapshot.revision<=slot.durable_revision{return false;}
            let dirty=std::mem::take(&mut slot.storage_dirty);
            let expected=slot.has_durable_snapshot.then_some(slot.durable_revision);
            match sqlite_rows::Checkpoint::capture(&slot.snapshot,expected,&dirty){
                Ok(batch)=>(batch,dirty,slot.sqlite_ready),
                Err(e)=>{slot.storage_dirty.merge(dirty);eprintln!("runtime checkpoint capture failed: {e}");return false}
            }
        };
        let result=snapshot_backend::persist(dir,&checkpoint,ready);
        let mut guard=self.inner.write().unwrap_or_else(|e|e.into_inner());
        let Some(slot)=guard.loaded.get_mut(key) else{return false};
        match result{
            Ok(())=>{slot.durable_revision=checkpoint.revision;slot.has_durable_snapshot=true;slot.sqlite_ready=true;
                if slot.snapshot.revision==checkpoint.revision{slot.unpersisted_stream_bytes=0;slot.last_persist_ms=now_ms();}true},
            Err(error)=>{slot.storage_dirty.merge(dirty);eprintln!("[session_runtime] failed to persist snapshot for {}:{}: {}",key.provider,key.conversation_id,error);false}
        }
    }

    pub fn remove_session(&self, key: &SessionKey) -> std::io::Result<()> {
        if let Some(actor) = &self.persist_actor {
            return actor.remove_session(key.clone());
        }
        let persistence = self.lock_persistence(key);
        {
            let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
            if let Some(dir) = &self.persist_dir {
                snapshot_backend::remove(dir,key)?;
            }
            let had_loaded = guard.loaded.remove(key).is_some();
            let had_cold = guard.cold.remove(key).is_some();
            if had_loaded || had_cold { self.signal_run_change(); }
        }
        if let Some(sync) = &self.sync {
            sync.sync_delete(key)?;
        }
        drop(persistence);
        Ok(())
    }

    fn snapshot_has_active_work(s: &SessionSnapshot) -> bool {
        !s.pending_approvals.is_empty() || s.canonical_meta.queued_count>0 || s.canonical_meta.compacting ||
            matches!(s.run_state.phase, RunPhase::Starting|RunPhase::Running|RunPhase::WaitingApproval|RunPhase::Cancelling)
            || (s.key.provider == super::types::ProviderId::Acp &&
                s.native_ext["executionId"].as_str().is_some_and(|execution| s.subagents.iter().any(|child|
                    child.child_session_id.as_deref().is_some_and(|id| id != s.key.conversation_id) &&
                    child.acp_activity.as_ref().is_some_and(|activity| activity.confirmed_active(execution)))))
    }

    /// A native ACP parent connection closed. Retain historical terminal
    /// outcomes, but no live child activity can remain confirmed.
    pub(crate) fn clear_acp_child_activity(&self, key: &SessionKey, execution: &str) {
        use super::subagent_types::{AcpSubagentState, subagent_status_active};
        if key.provider != super::types::ProviderId::Acp { return; }
        let rows = self.inspect_snapshot(key, |s| {
            if s.native_ext["executionId"].as_str() != Some(execution) { return Vec::new(); }
            s.subagents.iter().filter(|row| row.acp_activity.as_ref()
                .is_some_and(|activity| activity.execution_id.as_deref() == Some(execution)))
                .cloned().collect::<Vec<_>>()
        }).unwrap_or_default();
        for mut row in rows {
            if let Some(activity) = &mut row.acp_activity {
                activity.state = Some(AcpSubagentState::Unconfirmed);
                activity.can_cancel = Some(false);
            }
            if subagent_status_active(&row.status) { row.status = "unknown".into(); }
            row.can_cancel = false;
            self.apply_delta_if(key, SessionDelta::SubagentUpdated { subagent: row }, |s|
                s.is_some_and(|s| s.native_ext["executionId"].as_str() == Some(execution)));
        }
    }
    pub(crate) fn any_active_work(&self)->bool{
        self.inner.read().unwrap_or_else(|e|e.into_inner()).loaded.values().any(|slot|Self::snapshot_has_active_work(&slot.snapshot))
    }
    pub(crate) fn runtime_has_active_work(&self,provider:super::types::ProviderId,runtime_id:&str)->bool{
        self.inner.read().unwrap_or_else(|e|e.into_inner()).loaded.values().any(|slot|{let s=&slot.snapshot;s.key.provider==provider&&s.canonical_meta.runtime_id.as_deref().is_none_or(|id|id==runtime_id)&&Self::snapshot_has_active_work(s)})
    }
    pub(crate) fn provider_has_active_work(&self,provider:super::types::ProviderId)->bool{
        self.inner.read().unwrap_or_else(|e|e.into_inner()).loaded.values().any(|slot|{let s=&slot.snapshot;s.key.provider==provider&&Self::snapshot_has_active_work(s)})
    }
    pub(crate) fn workspace_claims(&self,runtime_id:Option<&str>)->std::io::Result<Vec<Option<String>>>{
        use std::collections::HashMap;
        let mut snapshots:HashMap<SessionKey,SessionSnapshot>=self.inner.read().unwrap_or_else(|e|e.into_inner()).loaded.iter().map(|(key,slot)|(key.clone(),slot.snapshot.clone())).collect();
        if let Some(dir)=self.persist_dir.as_ref(){for entry in snapshot_backend::entries(dir){let (key,_)=entry?.parts();
            let snapshot=snapshot_backend::read(dir,&key)?.ok_or_else(||std::io::Error::other("Unknown persisted workspace lease"))?;snapshots.entry(key).or_insert(snapshot);}}
        Ok(snapshots.into_values().filter(|s|!s.canonical_meta.archived&&!s.canonical_meta.runtime_id.as_deref().zip(runtime_id).is_some_and(|(a,b)|a!=b)).filter_map(|s|match s.canonical_meta.cwd{Some(cwd)=>Some(Some(cwd)),None if matches!(s.run_state.phase,super::types::RunPhase::Starting|super::types::RunPhase::Running|super::types::RunPhase::WaitingApproval|super::types::RunPhase::Cancelling)=>Some(None),_=>None}).collect())
    }
    // At-rest MCP reads projection snapshots only; never list/wake native CLI.
    pub(super) fn external_snapshots(&self,profile:&str,runtime:&str)->Vec<SessionSnapshot>{
        let mut rows:HashMap<SessionKey,SessionSnapshot>=self.inner.read().unwrap_or_else(|e|e.into_inner()).loaded.iter()
            .filter(|(key,_)|key.profile==profile).map(|(key,slot)|(key.clone(),slot.snapshot.clone())).collect();
        if let Some(dir)=self.persist_dir.as_ref(){for entry in snapshot_backend::entries(dir).into_iter().flatten(){let (key,_)=entry.parts();
            if key.profile!=profile||rows.contains_key(&key){continue;}
            if let Ok(Some(mut snapshot))=snapshot_backend::read(dir,&key){normalize_recovered_snapshot(&mut snapshot);rows.insert(key,snapshot);}
        }}
        rows.into_values().filter(|s|!s.canonical_meta.archived&&s.canonical_meta.runtime_id.as_deref()==Some(runtime)).collect()
    }

    pub fn list_keys_for(&self, profile: &str, provider: Option<super::types::ProviderId>) -> Vec<SessionKey> {
        let guard = self.inner.read().unwrap_or_else(|e| e.into_inner());
        guard.loaded.keys().chain(guard.cold.keys())
            .filter(|k| k.profile == profile && provider.is_none_or(|p| k.provider == p))
            .cloned()
            .collect()
    }

    pub(crate) fn has_subscribers(&self, key: &SessionKey) -> bool {
        self.inner.read().unwrap_or_else(|e| e.into_inner())
            .loaded.get(key).is_some_and(|slot| slot.tx.receiver_count() > 0)
    }

    /// Flushes all sessions that have unpersisted streaming deltas or revisions ahead
    /// of `durable_revision`. Intended for graceful bridge shutdown drain.
    pub fn flush_dirty(&self) -> usize {
        if self.persist_dir.is_none() {
            return 0;
        }
        if let Some(actor) = &self.persist_actor {
            return actor.flush_all();
        }
        let dirty_keys: Vec<SessionKey> = {
            let guard = self.inner.read().unwrap_or_else(|e| e.into_inner());
            guard.loaded
                .iter()
                .filter(|(_, slot)| {
                    slot.snapshot.revision > slot.durable_revision
                        || slot.unpersisted_stream_bytes > 0
                })
                .map(|(k, _)| k.clone())
                .collect()
        };
        let mut flushed = 0usize;
        for key in dirty_keys {
            let _persistence = self.lock_persistence(&key);
            if self.persist_current_checkpoint(&key){flushed+=1;}
        }
        flushed
    }

    fn persistence_shard(&self, key: &SessionKey) -> usize {
        let mut hasher = DefaultHasher::new();
        key.hash(&mut hasher);
        (hasher.finish() as usize) % self.persistence_shards.len()
    }

    // Order durable updates and deletes before taking the map lock, sharded by
    // SessionKey so disk I/O for one session never stalls unrelated sessions.
    fn lock_persistence(&self, key: &SessionKey) -> Option<MutexGuard<'_, ()>> {
        self.persist_dir.as_ref().map(|_| {
            let idx = self.persistence_shard(key);
            self.persistence_shards[idx]
                .lock()
                .unwrap_or_else(|e| e.into_inner())
        })
    }

    #[cfg(test)]
    fn persist_snapshot(&self,snapshot:&SessionSnapshot){
        // Existing regression exercises the stale captured checkpoint guard.
        // Production no longer accepts a captured full snapshot from outside
        // the persistence shard.
        let current=self.inner.read().unwrap_or_else(|e|e.into_inner()).loaded.get(&snapshot.key).is_some_and(|slot|slot.snapshot.revision==snapshot.revision);
        if current{self.persist_current_checkpoint(&snapshot.key);}
    }
}

fn is_in_flight_tool_status(status: &str) -> bool {
    matches!(
        status.trim().to_ascii_lowercase().as_str(),
        "running" | "in_progress" | "pending" | "queued" | "executing" | "starting"
    )
}

fn should_persist_delta(delta: &SessionDelta) -> bool {
    match delta {
        SessionDelta::MessageAppend { .. }
        | SessionDelta::ThoughtAppend { .. }
        | SessionDelta::ToolOutputAppend { .. } => false,
        SessionDelta::ToolRecordUpsert { tool, .. }
            if tool.exit_code.is_none() && is_in_flight_tool_status(&tool.status) => false,
        _ => true,
    }
}

fn stream_delta_bytes(delta: &SessionDelta) -> usize {
    match delta {
        SessionDelta::MessageAppend { delta, .. }
        | SessionDelta::ThoughtAppend { delta, .. }
        | SessionDelta::ToolOutputAppend { delta, .. } => delta.len(),
        SessionDelta::ToolRecordUpsert { tool, .. }
            if tool.exit_code.is_none() && is_in_flight_tool_status(&tool.status) =>
        {
            tool.output.len()
                .saturating_add(tool.command.as_deref().map_or(0, str::len))
                .saturating_add(64)
        }
        _ => 0,
    }
}

fn mark_message_aborted(msg: &mut SessionMessage) {
    msg.streaming = false;
    msg.content_rev = msg.content_rev.saturating_add(1);
    match &mut msg.meta {
        Value::Object(map) => {
            map.insert("aborted".to_owned(), Value::Bool(true));
        }
        _ => {
            let mut map = serde_json::Map::new();
            map.insert("aborted".to_owned(), Value::Bool(true));
            msg.meta = Value::Object(map);
        }
    }
}

fn seal_streaming_messages(snapshot: &mut SessionSnapshot, aborted: bool) {
    for msg in &mut snapshot.messages {
        if msg.streaming {
            if aborted {
                mark_message_aborted(msg);
            } else {
                msg.streaming = false;
                msg.content_rev = msg.content_rev.saturating_add(1);
            }
        }
    }
}

fn synthesize_default_blocks(msg: &SessionMessage) -> Vec<MessageBlock> {
    let mut blocks = Vec::new();
    if let Some(thought) = msg.thought.as_deref().filter(|t| !t.is_empty()) {
        blocks.push(MessageBlock::Reasoning {
            text: thought.to_owned(),
        });
    }
    for tool in &msg.tool_calls {
        blocks.push(MessageBlock::ToolCall {
            tool_id: tool.id.clone(),
        });
    }
    if !msg.text.is_empty() {
        let markdown_blocks = if msg.role == "assistant" {
            super::markdown_blocks::parse_markdown_blocks(&msg.text)
        } else {
            Vec::new()
        };
        blocks.push(MessageBlock::Text {
            text: msg.text.clone(),
            markdown_blocks,
        });
    }
    blocks
}

fn append_text_block(blocks: &mut Vec<MessageBlock>, chunk: &str) {
    if chunk.is_empty() {
        return;
    }
    if let Some(MessageBlock::Text { text, .. }) = blocks.last_mut() {
        text.push_str(chunk);
    } else {
        blocks.push(MessageBlock::Text {
            text: chunk.to_owned(),
            markdown_blocks: Vec::new(),
        });
    }
}

fn append_reasoning_block(blocks: &mut Vec<MessageBlock>, chunk: &str) {
    if chunk.is_empty() {
        return;
    }
    if let Some(MessageBlock::Reasoning { text }) = blocks.last_mut() {
        text.push_str(chunk);
    } else {
        blocks.push(MessageBlock::Reasoning {
            text: chunk.to_owned(),
        });
    }
}

fn ensure_tool_block(blocks: &mut Vec<MessageBlock>, tool_id: &str) {
    if !blocks
        .iter()
        .any(|b| matches!(b, MessageBlock::ToolCall { tool_id: id } if id == tool_id))
    {
        blocks.push(MessageBlock::ToolCall {
            tool_id: tool_id.to_owned(),
        });
    }
}

fn project_message_markdown(msg: &mut SessionMessage) {
    if msg.blocks.is_empty() {
        msg.blocks = synthesize_default_blocks(msg);
    } else if msg.role == "assistant" {
        for block in &mut msg.blocks {
            if let MessageBlock::Text { text, markdown_blocks } = block {
                if markdown_blocks.is_empty() && !text.is_empty() {
                    *markdown_blocks = super::markdown_blocks::parse_markdown_blocks(text);
                }
            }
        }
    }
}

fn normalize_message_blocks(msg: &mut SessionMessage, prev_rev: u64) {
    project_message_markdown(msg);
    if msg.content_rev <= prev_rev {
        msg.content_rev = prev_rev.saturating_add(1);
    }
}

fn normalize_snapshot_messages(snapshot: &mut SessionSnapshot) {
    for msg in &mut snapshot.messages {
        project_message_markdown(msg);
        if msg.content_rev == 0 {
            msg.content_rev = 1;
        }
    }
    normalize_legacy_codex_reply_finals(snapshot);
    let _ = fold_claude_subagent_digests(snapshot);
}

/// Normalizes older persisted Codex snapshots that carry `turn_id`s without explicit
/// `meta["replyFinal"]` markers so clients never need to reverse-scan the transcript.
fn normalize_legacy_codex_reply_finals(snapshot: &mut SessionSnapshot) {
    if snapshot.key.provider != ProviderId::Codex || snapshot.messages.is_empty() {
        return;
    }
    let active_turn = snapshot
        .run_state
        .active_turn_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    let mut seen_turns = std::collections::HashSet::<String>::new();
    for msg in snapshot.messages.iter_mut().rev() {
        let Some(turn_id) = msg
            .turn_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
        else {
            continue;
        };
        if msg.role != "assistant" {
            continue;
        }
        if msg.meta.get("replyFinal").and_then(Value::as_bool) == Some(false) {
            continue;
        }
        let tool_only = msg.text.trim().is_empty() && !msg.tool_calls.is_empty();
        if !tool_only && msg.text.trim().is_empty() {
            continue;
        }
        let is_fragment = tool_only
            || active_turn.as_deref() == Some(turn_id.as_str())
            || !seen_turns.insert(turn_id);
        if is_fragment {
            if !msg.meta.is_object() {
                msg.meta = serde_json::json!({});
            }
            if let Value::Object(map) = &mut msg.meta {
                map.insert("replyFinal".to_owned(), Value::Bool(false));
                map.remove("responseDurationMs");
            }
        } else if msg.meta.get("replyFinal").is_none() {
            if !msg.meta.is_object() {
                msg.meta = serde_json::json!({});
            }
            if let Value::Object(map) = &mut msg.meta {
                map.insert("replyFinal".to_owned(), Value::Bool(true));
            }
        }
    }
}

fn json_parent_tool_use_id(meta: &Value) -> Option<&str> {
    meta.as_object()?
        .get("parent_tool_use_id")
        .or_else(|| meta.as_object()?.get("parentToolUseId"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
}

fn claude_message_parent_tool_use_id(msg: &SessionMessage) -> Option<String> {
    if let Some(pid) = json_parent_tool_use_id(&msg.meta) {
        return Some(pid.to_owned());
    }
    if msg.tool_calls.is_empty() {
        return None;
    }
    let mut single: Option<&str> = None;
    for tool in &msg.tool_calls {
        let pid = json_parent_tool_use_id(&tool.meta)?;
        match single {
            None => single = Some(pid),
            Some(prev) if prev == pid => {}
            Some(_) => return None,
        }
    }
    single.map(str::to_owned)
}

fn tool_is_claude_subagent_parent(tool: &ToolRecord) -> bool {
    let k = tool.kind.trim().to_ascii_lowercase();
    let n = tool.name.trim().to_ascii_lowercase();
    let is_subagent = matches!(
        k.as_str(),
        "subagent" | "collab_agent_tool_call" | "collab_agent" | "agent" | "task"
    ) || matches!(
        n.as_str(),
        "subagent" | "collab_agent_tool_call" | "invoke_subagent" | "task" | "agent"
    );
    let meta = tool.meta.as_object();
    let non_blank = |keys: &[&str]| -> bool {
        meta.is_some_and(|m| {
            keys.iter()
                .any(|k| m.get(*k).and_then(Value::as_str).is_some_and(|s| !s.trim().is_empty()))
        })
    };
    let has_child_id = non_blank(&["childConversationId", "subagentId", "sessionId"]);
    if !is_subagent && !has_child_id {
        return false;
    }
    let has_role = non_blank(&["role", "subagentRole", "agentType", "subagent_type"]);
    let has_prompt = non_blank(&["taskPrompt", "prompt", "description"])
        || tool.command.as_deref().is_some_and(|s| !s.trim().is_empty());
    has_child_id || has_role || has_prompt
}

/// Computes canonical Claude child-subagent activity digests on owning parent `ToolRecord`s
/// (`meta["childActivity"]`) and tags folded child messages with `meta["foldedIntoParentToolId"]`.
/// Orphaned child messages without a matching parent card remain untagged and visible.
fn fold_claude_subagent_digests(snapshot: &mut SessionSnapshot) -> (Vec<usize>, bool, Vec<FoldedChildReceipt>) {
    let mut changed = Vec::new();
    let mut receipts = Vec::new();
    let mut subagent_changed = false;
    if snapshot.key.provider != ProviderId::Claude || snapshot.messages.is_empty() {
        return (changed, subagent_changed, receipts);
    }
    let mut parent_tool_ids = std::collections::HashSet::<String>::new();
    for msg in &snapshot.messages {
        for tool in &msg.tool_calls {
            if tool_is_claude_subagent_parent(tool) && !tool.id.trim().is_empty() {
                parent_tool_ids.insert(tool.id.clone());
            }
        }
    }
    use super::subagent_types::SubagentChildActivity;
    let mut digests = std::collections::HashMap::<String, SubagentChildActivity>::new();
    for (ordinal,msg) in snapshot.messages.iter_mut().enumerate() {
        let Some(parent_id) = claude_message_parent_tool_use_id(msg) else {
            continue;
        };
        if !parent_tool_ids.contains(&parent_id) {
            if let Value::Object(map) = &mut msg.meta {
                if map.remove("foldedIntoParentToolId").is_some() {
                    changed.push(ordinal);
                    receipts.push(FoldedChildReceipt { message_id: msg.id.clone(), parent_tool_id: None });
                }
            }
            continue;
        }
        if !msg.meta.is_object() {
            msg.meta = serde_json::json!({});
        }
        if let Value::Object(map) = &mut msg.meta {
            if map.get("foldedIntoParentToolId").and_then(Value::as_str) != Some(parent_id.as_str()) {
                map.insert("foldedIntoParentToolId".to_owned(), Value::String(parent_id.clone()));
                changed.push(ordinal);
                receipts.push(FoldedChildReceipt { message_id: msg.id.clone(), parent_tool_id: Some(parent_id.clone()) });
            }
        }
        let entry = digests.entry(parent_id).or_default();
        entry.tool_count = entry.tool_count.saturating_add(msg.tool_calls.len() as u64);
        if let Some(last_tool) = msg
            .tool_calls
            .last()
            .map(|t| t.name.trim())
            .filter(|s| !s.is_empty())
        {
            entry.last_tool_name = Some(last_tool.to_owned());
        }
        if let Some(snippet) = msg
            .text
            .trim()
            .lines()
            .map(str::trim)
            .find(|l| !l.is_empty())
            .map(|l| l.chars().take(120).collect::<String>())
        {
            entry.last_text_snippet = Some(snippet);
        }
        entry.latest_timestamp_ms = entry.latest_timestamp_ms.max(msg.updated_at_ms);
    }

    for (ordinal,msg) in snapshot.messages.iter_mut().enumerate() {
        let mut touched = false;
        for tool in &mut msg.tool_calls {
            if !tool_is_claude_subagent_parent(tool) { continue; }
            let activity = digests.get(&tool.id).cloned().or_else(|| {
                tool.meta.get("childActivity").and_then(|raw| serde_json::from_value::<SubagentChildActivity>(raw.clone()).ok())
            });
            let Some(activity) = activity else { continue; };
            let Some(mut incoming) = super::drivers::subagent_projection::build_tool_subagent(tool, msg.turn_id.as_deref()) else { continue; };
            let row = super::subagent_types::resolved_subagent_index(&snapshot.subagents, &incoming)
                .map(|index| &mut snapshot.subagents[index]);
            if let Some(row) = row {
                if row.child_activity.as_ref() != Some(&activity) &&
                    row.child_activity.as_ref().is_none_or(|old| activity.latest_timestamp_ms >= old.latest_timestamp_ms) {
                    row.child_activity = Some(activity);
                    subagent_changed = true;
                }
            } else {
                incoming.updated_at_ms = msg.updated_at_ms;
                incoming.child_activity = Some(activity);
                super::subagent_types::upsert_subagent(&mut snapshot.subagents, incoming);
                subagent_changed = true;
            }
            // Retire the old duplicated digest in ToolRecord.meta. New child
            // stream updates now only change the canonical subagent header row.
            if let Some(meta) = tool.meta.as_object_mut() {
                if meta.remove("childActivity").is_some() { touched = true; }
            }
        }
        if touched {
            msg.content_rev = msg.content_rev.saturating_add(1);
            changed.push(ordinal);
        }
    }
    (changed, subagent_changed, receipts)
}

fn clear_compacting_flag(snapshot: &mut SessionSnapshot) {
    snapshot.canonical_meta.compacting = false;
    if let Value::Object(map) = &mut snapshot.native_ext {
        if map.get("compacting").and_then(Value::as_bool) == Some(true) {
            map.insert("compacting".to_owned(), Value::Bool(false));
        }
    }
}

fn invalidate_acp_child_receipts(snapshot: &mut SessionSnapshot, execution: Option<&str>) -> bool {
    if snapshot.key.provider != super::types::ProviderId::Acp { return false; }
    let mut changed = false;
    for child in &mut snapshot.subagents {
        if execution.is_some() && child.acp_activity.as_ref().and_then(|a|a.execution_id.as_deref()) == execution {
            continue;
        }
        if super::subagent_types::subagent_status_active(&child.status) {
            child.status = "unknown".into();
            changed = true;
        }
        changed |= child.acp_activity.is_some() || child.can_cancel;
        child.acp_activity = None;
        child.can_cancel = false;
    }
    changed
}

fn normalize_recovered_snapshot(snapshot: &mut SessionSnapshot) {
    let previous_phase = snapshot.run_state.phase.clone();
    let was_non_terminal = matches!(
        previous_phase,
        RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling
    );
    if was_non_terminal {
        let interrupted_turn = serde_json::json!({
            "turnId": snapshot.run_state.active_turn_id,
            "previousPhase": previous_phase,
            "resumable": true,
        });
        if !snapshot.native_ext.is_object() {
            snapshot.native_ext = serde_json::json!({});
        }
        if let Value::Object(map) = &mut snapshot.native_ext {
            map.insert("interruptedTurn".to_owned(), interrupted_turn);
        }
        snapshot.run_state.phase = RunPhase::Idle;
        snapshot.run_state.active_turn_id = None;
        snapshot.run_state.status_text = None;
        seal_streaming_messages(snapshot, true);
    }
    invalidate_acp_child_receipts(snapshot, None);
    // In-flight approvals from a dead bridge process can never be answered after restart.
    snapshot.pending_approvals.clear();
    clear_compacting_flag(snapshot);
}

fn snapshot_file_path(dir: &Path, key: &SessionKey) -> PathBuf {
    use std::hash::{Hash, Hasher};
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    key.profile.hash(&mut hasher);
    key.provider.as_str().hash(&mut hasher);
    key.conversation_id.hash(&mut hasher);
    let hash = hasher.finish();
    let safe_profile: String = key
        .profile
        .chars()
        .map(|c| if c.is_ascii_alphanumeric() { c } else { '_' })
        .take(24)
        .collect();
    dir.join(format!("{}_{}_{:016x}.json", safe_profile, key.provider.as_str(), hash))
}

fn evict_if_needed(index: &mut SessionIndex, incoming: &SessionKey, durable: bool) {
    if index.loaded.contains_key(incoming) {
        return;
    }
    while index.loaded.len() >= max_sessions() {
        let victim = index.loaded
            .iter()
            // The cache limit is soft: keep genuine outstanding work (including
            // queued/approval work with an Idle phase) and unsaved revisions.
            .filter(|(key, slot)| {
                *key != incoming
                    && slot.tx.receiver_count() == 0
                    && (!durable || (slot.snapshot.revision == slot.durable_revision && !slot.projection_dirty.replace_empty && !slot.sync_pending))
                    && !cold_history::evidence_requires_recovery(&slot.snapshot)
            })
            .min_by_key(|(_, slot)| slot.last_touch_ms)
            .map(|(k, _)| k.clone());
        let Some(victim) = victim else {
            break;
        };
        if let Some(slot) = index.loaded.remove(&victim) {
            // Cache eviction is not a conversation delete. Actual persisted
            // sessions retain their lightweight directory observation; empty
            // subscription-only slots have revision zero and no durable body.
            if durable && slot.durable_revision > 0 {
                let row = super::run_directory::observation_without_voice(&slot.snapshot);
                index.cold.insert(victim, row);
            }
        }
    }
    if crate::bootstrap::android().is_some() {
        while index.cold.len() > ANDROID_MAX_COLD_SESSIONS {
            let Some(oldest) = index.cold.iter()
                .min_by_key(|(_, snap)| snap.updated_at_ms)
                .map(|(k, _)| k.clone())
            else {
                break;
            };
            index.cold.remove(&oldest);
        }
    }
}

fn ceil_char_boundary(text: &str, mut index: usize) -> usize {
    if index >= text.len() {
        return text.len();
    }
    while index < text.len() && !text.is_char_boundary(index) {
        index += 1;
    }
    index
}

fn truncate_tool_output(buf: &mut String) {
    let limit = max_tool_output_bytes();
    if buf.len() <= limit {
        return;
    }
    let keep_budget = limit.saturating_sub(TOOL_OUTPUT_TRUNCATION_MARKER.len());
    let start = ceil_char_boundary(buf, buf.len().saturating_sub(keep_budget));
    let mut bounded = String::with_capacity(limit);
    bounded.push_str(TOOL_OUTPUT_TRUNCATION_MARKER);
    bounded.push_str(&buf[start..]);
    *buf = bounded;
}

// Keep replayed and live clients on the same revision and output as the stored snapshot.
fn prepare_wire_delta(snapshot: &SessionSnapshot, mut delta: SessionDelta, usage_inputs_changed: &mut bool) -> SessionDelta {
    match &mut delta {
        SessionDelta::NativeExtPatched { patch } => {
            super::voice_worker_link::capture_terminal(snapshot,patch);
            *usage_inputs_changed = snapshot.canonical_meta.usage_projection.is_some()
                && usage_projection::native_ext_inputs_changed(snapshot, patch);
        },
        SessionDelta::CanonicalMetaUpdated { canonical_meta } => {
            // Do not admit caller-supplied presentation or run projection as an
            // independent state source, including when replaying a canonical-only event.
            canonical_meta.provider_presentation = provider_presentation::derive(snapshot);
            canonical_meta.run_projection = Some(run_projection::derive_run_projection(
                snapshot,
                canonical_meta.compacting,
                canonical_meta.runtime_id.as_deref(),
            ));
            canonical_meta.mcp_tool_progress = Some(run_projection::derive_mcp_tool_progress(
                &snapshot.native_ext,
            ));
            canonical_meta.non_blocking_interactions =
                Some(control_projection::derive_non_blocking_interactions(snapshot));
            canonical_meta.control_transitions =
                Some(control_projection::derive_control_transitions(snapshot));
            canonical_meta.chat_chrome =
                Some(chat_chrome_projection::derive(snapshot, &canonical_meta.queued_items));
            canonical_meta.usage_projection =
                usage_projection::retain(snapshot, canonical_meta.runtime_id.as_deref());
            canonical_meta.terminal_receipt =
                run_projection::derive_terminal_receipt(snapshot.key.provider, &snapshot.native_ext);
            canonical_meta.owner_generation =
                canonical_owner_generation(snapshot.key.provider, &snapshot.native_ext);
            canonical_meta.execution_id = canonical_execution_id(&snapshot.native_ext);
            canonical_meta.acp_unconfirmed_outcome = run_projection::derive_acp_unconfirmed_outcome(
                snapshot.key.provider,
                &snapshot.native_ext,
                snapshot.run_state.active_turn_id.as_deref(),
            );
            canonical_meta.linked_voice_operation = run_projection::derive_linked_voice_operation(
                snapshot,
                canonical_meta.runtime_id.as_deref(),
            );
        },
        SessionDelta::MessageUpsert { message } => {
            // Live/replay clients must receive exactly the same content order and
            // revision as a fresh snapshot, including native adapters' legacy empty blocks.
            let previous = snapshot.messages.iter().find(|msg| msg.id == message.id);
            let prev_rev = previous.map(|msg| {
                super::telemetry_recovery::retain_reply_receipt(msg, message);
                msg.content_rev
            }).unwrap_or(0);
            *usage_inputs_changed = snapshot.canonical_meta.usage_projection.is_some()
                && usage_projection::message_inputs_changed(previous, message);
            normalize_message_blocks(message, prev_rev);
        }
        SessionDelta::ToolRecordUpsert { message_id, tool, .. } => {
            truncate_tool_output(&mut tool.output);
            if snapshot.key.provider == ProviderId::Codex {
                let previous_output = tool.output.is_empty().then(|| snapshot.messages.iter()
                    .find(|msg| msg.id == *message_id)
                    .and_then(|msg| msg.tool_calls.iter().find(|old| old.id == tool.id))
                    .map(|old| old.output.as_str())).flatten();
                connection_challenge::project(tool, previous_output);
            }
        },
        SessionDelta::ToolOutputAppend { message_id, tool_id, delta: chunk } => {
            let Some(msg) = snapshot.messages.iter().find(|msg| msg.id == *message_id) else {
                return delta;
            };
            let Some(existing) = msg.tool_calls.iter().find(|tool| tool.id == *tool_id) else {
                return delta;
            };
            if chunk.is_empty() { return delta; }
            let limit = max_tool_output_bytes();
            if existing.output.len().saturating_add(chunk.len()) <= limit {
                if snapshot.key.provider == ProviderId::Codex &&
                    connection_challenge::is_device_login(existing) &&
                    !connection_challenge::has_request(existing) {
                    let mut tool = existing.clone();
                    tool.output.push_str(chunk);
                    connection_challenge::project(&mut tool, None);
                    if connection_challenge::has_request(&tool) {
                        return SessionDelta::ToolRecordUpsert {
                            message_id: message_id.clone(), turn_id: msg.turn_id.clone(), tool,
                        };
                    }
                }
                return delta;
            }
            let keep_budget = limit - TOOL_OUTPUT_TRUNCATION_MARKER.len();
            let mut output = String::with_capacity(limit);
            output.push_str(TOOL_OUTPUT_TRUNCATION_MARKER);
            if chunk.len() >= keep_budget {
                let start = ceil_char_boundary(chunk, chunk.len() - keep_budget);
                output.push_str(&chunk[start..]);
            } else {
                let start = ceil_char_boundary(
                    &existing.output,
                    existing.output.len().saturating_sub(keep_budget - chunk.len()),
                );
                output.push_str(&existing.output[start..]);
                output.push_str(chunk);
            }
            // The bounded output is already built. Copy the remaining fields,
            // not the old (potentially cap-sized) output that it replaces.
            let ToolRecord { id, kind, name, status, command, output: _, exit_code, meta } = existing;
            let mut tool = ToolRecord {
                id: id.clone(), kind: kind.clone(), name: name.clone(), status: status.clone(),
                command: command.clone(), output, exit_code: *exit_code, meta: meta.clone(),
            };
            if snapshot.key.provider == ProviderId::Codex {
                connection_challenge::project(&mut tool, None);
            }
            return SessionDelta::ToolRecordUpsert {
                message_id: message_id.clone(),
                turn_id: msg.turn_id.clone(),
                tool,
            };
        }
        _ => {}
    }
    delta
}

/// An explicit non-blocking native Codex input request remains answerable
/// but must not make the session's running phase appear stopped.
pub(crate) fn approval_blocks_run(provider: ProviderId, approval: &super::types::ApprovalItem) -> bool {
    !(provider == ProviderId::Codex
        && approval.kind == "item/tool/requestUserInput"
        && approval.payload["isBlocking"] == false)
}

pub(super) fn apply_delta_to_snapshot(
    snapshot: &mut SessionSnapshot,
    delta: &SessionDelta,
    revision: u64,
    ts_ms: i64,
) {
    let _ = apply_delta_to_snapshot_with_fold_rows(snapshot,delta,revision,ts_ms);
}

// The existing reducer can touch more Claude rows than the direct message id.
// Return only those additional changed ordinals to the persistence caller.
fn apply_delta_to_snapshot_with_fold_rows(
    snapshot: &mut SessionSnapshot,
    delta: &SessionDelta,
    revision: u64,
    ts_ms: i64,
) -> (Vec<usize>, bool, Vec<FoldedChildReceipt>) {
    let mut subagents_changed = false;
    snapshot.revision = revision;
    snapshot.updated_at_ms = ts_ms;
    match delta {
        SessionDelta::MessageUpsert { message } => {
            if let Some(existing) = snapshot.messages.iter_mut().find(|m| m.id == message.id) {
                let prev_rev = existing.content_rev;
                *existing = message.clone();
                normalize_message_blocks(existing, prev_rev);
            } else {
                let mut inserted = message.clone();
                normalize_message_blocks(&mut inserted, 0);
                snapshot.messages.push(inserted);
            }
        }
        SessionDelta::MessageAppend {
            message_id,
            role,
            turn_id,
            delta: chunk,
        } => {
            if let Some(existing) = snapshot.messages.iter_mut().find(|m| m.id == *message_id) {
                existing.text.push_str(chunk);
                append_text_block(&mut existing.blocks, chunk);
                existing.content_rev = existing.content_rev.saturating_add(1);
                existing.streaming = true;
                existing.updated_at_ms = ts_ms;
            } else {
                let blocks = if chunk.is_empty() {
                    Vec::new()
                } else {
                    vec![MessageBlock::Text { text: chunk.clone(), markdown_blocks: Vec::new() }]
                };
                snapshot.messages.push(SessionMessage {
                    id: message_id.clone(),
                    role: role.clone(),
                    text: chunk.clone(),
                    thought: None,
                    tool_calls: Vec::new(),
                    blocks,
                    content_rev: 1,
                    turn_id: turn_id.clone(),
                    streaming: true,
                    meta: Value::Null,
                    updated_at_ms: ts_ms,
                });
            }
        }
        SessionDelta::MessageFinish {
            message_id,
            final_text,
        } => {
            if let Some(existing) = snapshot.messages.iter_mut().find(|m| m.id == *message_id) {
                if let Some(text) = final_text {
                    existing.text = text.clone();
                    let text_block_count = existing
                        .blocks
                        .iter()
                        .filter(|b| matches!(b, MessageBlock::Text { .. }))
                        .count();
                    if text_block_count == 0 && !text.is_empty() {
                        existing.blocks.push(MessageBlock::Text { text: text.clone(), markdown_blocks: Vec::new() });
                    } else if text_block_count == 1 {
                        if let Some(MessageBlock::Text { text: slot, .. }) = existing
                            .blocks
                            .iter_mut()
                            .find(|b| matches!(b, MessageBlock::Text { .. }))
                        {
                            *slot = text.clone();
                        }
                    }
                }
                existing.streaming = false;
                existing.content_rev = existing.content_rev.saturating_add(1);
                existing.updated_at_ms = ts_ms;
            }
        }
        SessionDelta::ThoughtAppend {
            message_id,
            turn_id,
            delta: chunk,
        } => {
            if let Some(existing) = snapshot.messages.iter_mut().find(|m| m.id == *message_id) {
                existing.thought.get_or_insert_with(String::new).push_str(chunk);
                append_reasoning_block(&mut existing.blocks, chunk);
                existing.content_rev = existing.content_rev.saturating_add(1);
                existing.streaming = true;
                existing.updated_at_ms = ts_ms;
            } else {
                let blocks = if chunk.is_empty() {
                    Vec::new()
                } else {
                    vec![MessageBlock::Reasoning { text: chunk.clone() }]
                };
                snapshot.messages.push(SessionMessage {
                    id: message_id.clone(),
                    role: "assistant".to_owned(),
                    text: String::new(),
                    thought: Some(chunk.clone()),
                    tool_calls: Vec::new(),
                    blocks,
                    content_rev: 1,
                    turn_id: turn_id.clone(),
                    streaming: true,
                    meta: Value::Null,
                    updated_at_ms: ts_ms,
                });
            }
        }
        SessionDelta::ToolRecordUpsert {
            message_id,
            turn_id,
            tool,
        } => {
            let msg = if let Some(existing) = snapshot.messages.iter_mut().find(|m| m.id == *message_id) {
                existing
            } else {
                snapshot.messages.push(SessionMessage {
                    id: message_id.clone(),
                    role: "assistant".to_owned(),
                    text: String::new(),
                    thought: None,
                    tool_calls: Vec::new(),
                    blocks: Vec::new(),
                    content_rev: 0,
                    turn_id: turn_id.clone(),
                    streaming: true,
                    meta: Value::Null,
                    updated_at_ms: ts_ms,
                });
                snapshot.messages.last_mut().unwrap()
            };
            if let Some(existing) = msg.tool_calls.iter_mut().find(|t| t.id == tool.id) {
                let prev_output = std::mem::take(&mut existing.output);
                *existing = tool.clone();
                if existing.output.is_empty() && !prev_output.is_empty() {
                    existing.output = prev_output;
                }
                truncate_tool_output(&mut existing.output);
            } else {
                let mut inserted = tool.clone();
                truncate_tool_output(&mut inserted.output);
                msg.tool_calls.push(inserted);
            }
            ensure_tool_block(&mut msg.blocks, &tool.id);
            msg.content_rev = msg.content_rev.saturating_add(1);
            msg.updated_at_ms = ts_ms;
        }
        SessionDelta::ToolOutputAppend {
            message_id,
            tool_id,
            delta: chunk,
        } => {
            if let Some(msg) = snapshot.messages.iter_mut().find(|m| m.id == *message_id) {
                if let Some(tool) = msg.tool_calls.iter_mut().find(|t| t.id == *tool_id) {
                    tool.output.push_str(chunk);
                    msg.content_rev = msg.content_rev.saturating_add(1);
                    msg.updated_at_ms = ts_ms;
                }
            }
        }
        SessionDelta::RunStateChanged { run_state } => {
            snapshot.run_state = run_state.clone();
            if matches!(snapshot.run_state.phase, RunPhase::Idle | RunPhase::Error)
                && snapshot.run_state.active_turn_id.is_none()
            {
                snapshot.pending_approvals.clear();
                seal_streaming_messages(snapshot, snapshot.run_state.phase == RunPhase::Error);
                clear_compacting_flag(snapshot);
            }
            snapshot.canonical_meta.run_projection = Some(run_projection::derive_run_projection(
                snapshot,
                snapshot.canonical_meta.compacting,
                snapshot.canonical_meta.runtime_id.as_deref(),
            ));
            snapshot.canonical_meta.chat_chrome =
                Some(chat_chrome_projection::derive(snapshot, &snapshot.canonical_meta.queued_items));
        }
        SessionDelta::ApprovalAdded { approval } => {
            if let Some(existing) = snapshot
                .pending_approvals
                .iter_mut()
                .find(|a| a.request_id == approval.request_id)
            {
                *existing = approval.clone();
            } else {
                snapshot.pending_approvals.push(approval.clone());
            }
            if approval_blocks_run(snapshot.key.provider, approval) {
                snapshot.run_state.phase = RunPhase::WaitingApproval;
            } else if snapshot.run_state.phase == RunPhase::WaitingApproval
                && snapshot.run_state.active_turn_id.is_some()
                && snapshot.run_state.status_text.as_deref() == Some("waitingOnUserInput")
                && !snapshot.pending_approvals.iter().any(|a| approval_blocks_run(snapshot.key.provider, a))
            {
                // Codex can publish the thread flag before the request carrying
                // its isBlocking field. Correct that provisional input wait.
                snapshot.run_state.phase = RunPhase::Running;
                snapshot.run_state.status_text = None;
            }
            snapshot.canonical_meta.run_projection = Some(run_projection::derive_run_projection(
                snapshot,
                snapshot.canonical_meta.compacting,
                snapshot.canonical_meta.runtime_id.as_deref(),
            ));
            snapshot.canonical_meta.non_blocking_interactions =
                Some(control_projection::derive_non_blocking_interactions(snapshot));
            snapshot.canonical_meta.chat_chrome =
                Some(chat_chrome_projection::derive(snapshot, &snapshot.canonical_meta.queued_items));
        }
        SessionDelta::ApprovalResolved { request_id } => {
            let resolved_nonblocking = snapshot.pending_approvals.iter().any(|a|
                a.request_id == *request_id && !approval_blocks_run(snapshot.key.provider, a));
            snapshot
                .pending_approvals
                .retain(|a| a.request_id != *request_id);
            let clear_wait = !resolved_nonblocking
                && !snapshot.pending_approvals.iter().any(|a| approval_blocks_run(snapshot.key.provider, a));
            if clear_wait && snapshot.run_state.phase == RunPhase::WaitingApproval {
                snapshot.run_state.phase = if snapshot.run_state.active_turn_id.is_some() {
                    RunPhase::Running
                } else {
                    RunPhase::Idle
                };
                if snapshot.key.provider == ProviderId::Codex && matches!(snapshot.run_state.status_text.as_deref(),
                    Some("waitingOnUserInput" | "waitingOnApproval"))
                {
                    snapshot.run_state.status_text = None;
                }
            }
            snapshot.canonical_meta.run_projection = Some(run_projection::derive_run_projection(
                snapshot,
                snapshot.canonical_meta.compacting,
                snapshot.canonical_meta.runtime_id.as_deref(),
            ));
            snapshot.canonical_meta.non_blocking_interactions =
                Some(control_projection::derive_non_blocking_interactions(snapshot));
            snapshot.canonical_meta.chat_chrome =
                Some(chat_chrome_projection::derive(snapshot, &snapshot.canonical_meta.queued_items));
        }
        SessionDelta::ContextUpdated { context_state } => {
            snapshot.context_state = context_state.clone();
        }
        SessionDelta::UsageUpdated { usage } => {
            snapshot.usage = usage.clone();
        }
        SessionDelta::ConfigUpdated { config_options } => {
            snapshot.config_options = config_options.clone();
            sync_canonical_meta(snapshot);
        }
        SessionDelta::SlashCommandsUpdated { slash_commands } => {
            snapshot.slash_commands = slash_commands.clone();
        }
        SessionDelta::PlanUpdated { plan } => replace_plan(&mut snapshot.plans, &plan.plan_id, Some(plan.clone())),
        SessionDelta::PlanRemoved { plan_id } => replace_plan(&mut snapshot.plans, plan_id, None),
        SessionDelta::SubagentUpdated { subagent } => super::subagent_types::upsert_subagent(&mut snapshot.subagents, subagent.clone()),
        SessionDelta::SubagentRemoved { subagent_id } => snapshot.subagents.retain(|s| s.subagent_id != *subagent_id),
        SessionDelta::CanonicalMetaUpdated { canonical_meta } => {
            let presentation = provider_presentation::derive(snapshot);
            let run_proj = Some(run_projection::derive_run_projection(
                snapshot,
                canonical_meta.compacting,
                canonical_meta.runtime_id.as_deref(),
            ));
            let mcp_progress = Some(run_projection::derive_mcp_tool_progress(&snapshot.native_ext));
            let non_blocking = Some(control_projection::derive_non_blocking_interactions(snapshot));
            let transitions = Some(control_projection::derive_control_transitions(snapshot));
            let chat_chrome =
                Some(chat_chrome_projection::derive(snapshot, &canonical_meta.queued_items));
            let usage_projection = usage_projection::retain(snapshot, canonical_meta.runtime_id.as_deref());
            let terminal_receipt =
                run_projection::derive_terminal_receipt(snapshot.key.provider, &snapshot.native_ext);
            let owner_generation =
                canonical_owner_generation(snapshot.key.provider, &snapshot.native_ext);
            let execution_id = canonical_execution_id(&snapshot.native_ext);
            let acp_unconfirmed_outcome = run_projection::derive_acp_unconfirmed_outcome(
                snapshot.key.provider,
                &snapshot.native_ext,
                snapshot.run_state.active_turn_id.as_deref(),
            );
            let linked_voice_operation = run_projection::derive_linked_voice_operation(
                snapshot,
                canonical_meta.runtime_id.as_deref(),
            );
            let derived_turns = feed_projection::derive_turn_summaries(snapshot);
            let turn_summaries = Some(derived_turns);
            snapshot.canonical_meta = canonical_meta.clone();
            snapshot.canonical_meta.provider_presentation = presentation;
            snapshot.canonical_meta.run_projection = run_proj;
            snapshot.canonical_meta.mcp_tool_progress = mcp_progress;
            snapshot.canonical_meta.non_blocking_interactions = non_blocking;
            snapshot.canonical_meta.control_transitions = transitions;
            snapshot.canonical_meta.chat_chrome = chat_chrome;
            snapshot.canonical_meta.usage_projection = usage_projection;
            snapshot.canonical_meta.terminal_receipt = terminal_receipt;
            snapshot.canonical_meta.owner_generation = owner_generation;
            snapshot.canonical_meta.execution_id = execution_id;
            snapshot.canonical_meta.acp_unconfirmed_outcome = acp_unconfirmed_outcome;
            snapshot.canonical_meta.linked_voice_operation = linked_voice_operation;
            snapshot.canonical_meta.turn_summaries = turn_summaries;
            snapshot.canonical_meta.plan_projection_complete = true;
            snapshot.canonical_meta.subagent_projection_complete = true;
        }
        SessionDelta::NativeExtPatched { patch } => {
            let previous_acp_owner = if snapshot.key.provider == super::types::ProviderId::Acp && patch.get("executionId").is_some() {
                Some(snapshot.native_ext["executionId"].as_str().map(str::to_owned))
            } else { None };
            if snapshot.key.provider == ProviderId::Dsh {
                let owner_changed = patch.get("dshOwner").is_some_and(|owner| Some(owner) != snapshot.native_ext.get("dshOwner"));
                if owner_changed {
                    replace_plan(&mut snapshot.plans, super::drivers::subagent_projection::DSH_TODOS_PLAN_ID, None);
                }
                if let Some(todos) = patch.get("todos") {
                    // Same lock/revision as the accepted control sequence; an old
                    // projection cannot race a later typed Todo list.
                    apply_dsh_todos(&mut snapshot.plans, todos);
                }
            }
            merge_json(&mut snapshot.native_ext, patch);
            if snapshot.key.provider == ProviderId::Dsh {
                if let Some(ext) = snapshot.native_ext.as_object_mut() { ext.remove("todos"); }
            }
            if let Some(previous) = previous_acp_owner {
                let current = snapshot.native_ext["executionId"].as_str().map(str::to_owned);
                if previous != current { subagents_changed = invalidate_acp_child_receipts(snapshot, current.as_deref()); }
            }
            sync_canonical_meta(snapshot);
        }
        SessionDelta::SnapshotReplaced { snapshot: next } => {
            let key = snapshot.key.clone();
            *snapshot = (**next).clone();
            snapshot.key = key;
            snapshot.revision = revision;
            snapshot.updated_at_ms = ts_ms;
            sync_canonical_meta(snapshot);
            normalize_snapshot_messages(snapshot);
        }
    }
    if snapshot.key.provider == ProviderId::Claude && claude_delta_may_affect_subagent_fold(snapshot, delta) {
        let (rows, changed, receipts) = fold_claude_subagent_digests(snapshot);
        return (rows, subagents_changed || changed, receipts);
    }
    (Vec::new(), subagents_changed, Vec::new())
}

/// Fast-path gate on the streaming hot path so top-level assistant text appends
/// do not trigger a full-transcript Claude subagent rescan on every token chunk.
fn claude_delta_may_affect_subagent_fold(snapshot: &SessionSnapshot, delta: &SessionDelta) -> bool {
    let find_msg = |id: &str| {
        snapshot
            .messages
            .last()
            .filter(|m| m.id == id)
            .or_else(|| snapshot.messages.iter().rev().find(|m| m.id == id))
    };
    match delta {
        SessionDelta::MessageAppend { message_id, .. }
        | SessionDelta::MessageFinish { message_id, .. } => {
            find_msg(message_id).is_some_and(|m| claude_message_parent_tool_use_id(m).is_some())
        }
        SessionDelta::MessageUpsert { message } => {
            claude_message_parent_tool_use_id(message).is_some()
                || message.meta.get("foldedIntoParentToolId").is_some()
                || message.tool_calls.iter().any(tool_is_claude_subagent_parent)
        }
        SessionDelta::ToolRecordUpsert { message_id, tool, .. } => {
            tool_is_claude_subagent_parent(tool)
                || json_parent_tool_use_id(&tool.meta).is_some()
                || find_msg(message_id).is_some_and(|m| claude_message_parent_tool_use_id(m).is_some())
        }
        _ => false,
    }
}

fn non_empty_trimmed(value: Option<&Value>) -> Option<String> {
    value
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
}

fn extract_queued_count(ext: &Value) -> u32 {
    if let Some(arr) = ext.get("queuedMessages").and_then(Value::as_array) {
        return arr.len().min(u32::MAX as usize) as u32;
    }
    if let Some(queue) = ext.get("dshQueue") {
        if let Some(arr) = queue.as_array() {
            return arr.len().min(u32::MAX as usize) as u32;
        }
        if let Some(arr) = queue.get("items").and_then(Value::as_array) {
            return arr.len().min(u32::MAX as usize) as u32;
        }
    }
    0
}

fn config_indicates_plan_mode(snapshot: &SessionSnapshot) -> bool {
    snapshot.config_options.iter().any(|opt| {
        let is_mode_control = opt.category.eq_ignore_ascii_case("mode")
            || matches!(
                opt.id.as_str(),
                "mode" | "permissionMode" | "collaborationMode" | "planMode"
            );
        if !is_mode_control {
            return false;
        }
        opt.value.as_bool() == Some(true)
            || opt
                .value
                .as_str()
                .is_some_and(|v| v.trim().eq_ignore_ascii_case("plan"))
    })
}

// Read only the original provider's proven runtime binding. These are
// projections of native owner metadata, never a new owner registry.
pub(super) fn canonical_owner_generation(provider: ProviderId, ext: &Value) -> Option<String> {
    let owner_key = match provider {
        ProviderId::Agy => "agyHub",
        ProviderId::Codex => "codexOwner",
        ProviderId::Claude => "claudeOwner",
        ProviderId::Dsh => "dshOwner",
        ProviderId::Opencode | ProviderId::Acp => return None,
    };
    match ext.get(owner_key).and_then(|o| o.get("generation"))? {
        Value::String(s) if !s.trim().is_empty() => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

fn canonical_execution_id(ext: &Value) -> Option<String> {
    match ext.get("executionId")? {
        Value::String(s) if !s.trim().is_empty() => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

pub(crate) fn canonical_runtime_id(provider: ProviderId, ext: &Value) -> Option<String> {
    let value = match provider {
        ProviderId::Codex => ext.pointer("/codexOwner/runtimeId"),
        ProviderId::Claude => ext.pointer("/claudeOwner/runtimeId"),
        ProviderId::Agy => ext.pointer("/agyHub/runtimeId"),
        ProviderId::Dsh => ext.pointer("/dshOwner/runtimeId"),
        ProviderId::Opencode => ext.get("openCodeRuntimeId"),
        ProviderId::Acp => ext.get("runtimeId"),
    };
    non_empty_trimmed(value)
}

fn replace_plan(plans: &mut Vec<SessionPlan>, id: &str, next: Option<SessionPlan>) {
    match next {
        Some(plan) => {
            if let Some(existing) = plans.iter_mut().find(|p| p.plan_id == id) { *existing = plan; }
            else { plans.push(plan); }
        }
        None => plans.retain(|p| p.plan_id != id),
    }
}

fn apply_dsh_todos(plans: &mut Vec<SessionPlan>, todos: &Value) {
    use super::drivers::subagent_projection::{dsh_todos_plan, DSH_TODOS_PLAN_ID};
    if let Some(next) = dsh_todos_plan(todos) {
        replace_plan(plans, DSH_TODOS_PLAN_ID, next);
    }
}

fn recover_dsh_todo_owner(snapshot: &mut SessionSnapshot) {
    if snapshot.key.provider != ProviderId::Dsh { return; }
    let owner = &snapshot.native_ext["dshOwner"];
    let owned = owner["generation"].as_str().is_some_and(|generation| !generation.is_empty()) &&
        match owner["kind"].as_str() {
            Some("hosted") => owner["runtimeId"].as_str().is_some_and(|value| !value.is_empty()),
            Some("direct") => owner["baseUrl"].as_str().is_some_and(|value| !value.is_empty())
                && owner["authority"].as_str().is_some_and(|value| !value.is_empty()),
            _ => false,
        };
    let legacy = !snapshot.canonical_meta.plan_projection_complete &&
        owned && snapshot.native_ext["dshControlSeq"].as_u64().is_some();
    if let Some(todos) = snapshot.native_ext.as_object_mut().and_then(|ext| ext.remove("todos")) {
        // Old builds dual-wrote the source list and the plan in two revisions.
        // Only an observed same-session owner/sequence can repair that old row.
        if legacy { apply_dsh_todos(&mut snapshot.plans, &todos); }
    }
}

fn recover_legacy_plan_owners(snapshot: &mut SessionSnapshot) {
    let legacy_plan = !snapshot.canonical_meta.plan_projection_complete;
    recover_dsh_todo_owner(snapshot);
    if legacy_plan && snapshot.plans.is_empty() {
        match snapshot.key.provider {
            ProviderId::Claude => super::drivers::claude_projection::recover_legacy_plans(snapshot),
            ProviderId::Opencode => super::drivers::opencode_projection::recover_legacy_plans(snapshot),
            // Codex historical plan items are prose, not checklist receipts;
            // AGY/ACP refresh rebuilds from their native trajectory/session updates.
            _ => {}
        }
    }
}

fn recover_legacy_subagent_owners(snapshot: &mut SessionSnapshot) {
    if snapshot.canonical_meta.subagent_projection_complete || !snapshot.subagents.is_empty() { return; }
    for message in &snapshot.messages {
        if message.role != "assistant" { continue; }
        for tool in &message.tool_calls {
            let Some(mut row) = super::drivers::subagent_projection::build_tool_subagent(tool, message.turn_id.as_deref()) else { continue; };
            // A management tool without the actual child ID is not evidence of
            // a newly launched child in a restored transcript.
            if row.child_session_id.is_none() && !matches!(tool.name.trim().to_ascii_lowercase().as_str(),
                "spawn_agent" | "agent" | "task" | "subagent" | "invoke_subagent") { continue; }
            row.updated_at_ms = message.updated_at_ms;
            if super::subagent_types::subagent_status_active(&row.status) &&
                !matches!(snapshot.run_state.phase, RunPhase::Running | RunPhase::WaitingApproval) {
                row.status = "unknown".to_owned();
                row.can_cancel = false;
            }
            super::subagent_types::upsert_subagent(&mut snapshot.subagents, row);
        }
    }
}

pub(crate) fn sync_canonical_meta(snapshot: &mut SessionSnapshot) {
    recover_legacy_plan_owners(snapshot);
    recover_legacy_subagent_owners(snapshot);
    run_projection::hydrate_slash_commands(snapshot);
    let ext = &snapshot.native_ext;
    let title = non_empty_trimmed(ext.get("title"))
        .or_else(|| non_empty_trimmed(ext.pointer("/sessionInfo/title")));
    let cwd = non_empty_trimmed(ext.get("cwd"))
        .or_else(|| non_empty_trimmed(ext.get("directory")));
    let archived = ext.get("archived").and_then(Value::as_bool).unwrap_or(false);
    let compacting = ext.get("compacting").and_then(Value::as_bool).unwrap_or(false);
    let plan_mode = ext.get("planMode").and_then(Value::as_bool).unwrap_or(false)
        || ext.pointer("/plan/active").and_then(Value::as_bool).unwrap_or(false)
        || ext
            .get("currentMode")
            .and_then(Value::as_str)
            .is_some_and(|m| m.trim().eq_ignore_ascii_case("plan"))
        || config_indicates_plan_mode(snapshot);
    let can_steer = ext.get("canSteer").and_then(Value::as_bool).unwrap_or(false)
        || ext
            .get("supportsSteering")
            .and_then(Value::as_bool)
            .unwrap_or(false)
        || ext
            .get("supportsSteeringExtension")
            .and_then(Value::as_bool)
            .unwrap_or(false)
        || matches!(snapshot.key.provider, ProviderId::Codex | ProviderId::Dsh);
    let (queued_items,queue_details_complete)=super::queue_projection::project(snapshot);
    // Older wire snapshots can have count-only arrays. They stay count-only, never fabricated rows.
    let queued_count=if queue_details_complete||!queued_items.is_empty(){queued_items.len().min(u32::MAX as usize) as u32}else{extract_queued_count(ext)};

    let runtime_id = canonical_runtime_id(snapshot.key.provider, ext);
    let run_proj = Some(run_projection::derive_run_projection(
        snapshot,
        compacting,
        runtime_id.as_deref(),
    ));
    let mcp_progress = Some(run_projection::derive_mcp_tool_progress(ext));
    let non_blocking = Some(control_projection::derive_non_blocking_interactions(snapshot));
    let transitions = Some(control_projection::derive_control_transitions(snapshot));
    let chat_chrome = Some(chat_chrome_projection::derive(snapshot, &queued_items));
    let presentation = provider_presentation::derive(snapshot);
    let usage_projection = usage_projection::retain(snapshot, runtime_id.as_deref());
    let terminal_receipt = run_projection::derive_terminal_receipt(snapshot.key.provider, ext);
    let owner_generation = canonical_owner_generation(snapshot.key.provider, ext);
    let execution_id = canonical_execution_id(ext);
    let acp_unconfirmed_outcome = run_projection::derive_acp_unconfirmed_outcome(
        snapshot.key.provider,
        ext,
        snapshot.run_state.active_turn_id.as_deref(),
    );
    let linked_voice_operation = run_projection::derive_linked_voice_operation(
        snapshot,
        runtime_id.as_deref(),
    );
    let derived_turns = feed_projection::derive_turn_summaries(snapshot);
    let turn_summaries = Some(derived_turns);

    snapshot.canonical_meta = SessionCanonicalMeta {
        runtime_id,
        title,
        cwd,
        archived,
        compacting,
        plan_mode,
        can_steer,
        queued_count,
        queued_items,
        queue_details_complete,
        provider_presentation: presentation,
        run_projection: run_proj,
        mcp_tool_progress: mcp_progress,
        non_blocking_interactions: non_blocking,
        control_transitions: transitions,
        chat_chrome,
        usage_projection,
        terminal_receipt,
        owner_generation,
        execution_id,
        acp_unconfirmed_outcome,
        linked_voice_operation,
        turn_summaries,
        plan_projection_complete: true,
        subagent_projection_complete: true,
        summary_meta: Some(derive_summary_meta(
            snapshot.key.provider,
            &snapshot.key.conversation_id,
            &snapshot.native_ext,
        )),
    };
}

pub(crate) fn derive_provider_presentation(
    provider: ProviderId,
    ext: &Value,
) -> Option<super::types::SessionProviderPresentation> {
    provider_presentation::derive_from_ext(provider, ext)
}

pub(crate) fn derive_summary_meta(
    provider: ProviderId,
    conversation_id: &str,
    ext: &Value,
) -> super::types::CanonicalSummaryMeta {
    let is_agy = provider == ProviderId::Agy;
    let nonblank = |key: &str| {
        ext.get(key)
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
    };
    let flag = |key: &str| ext.get(key).and_then(Value::as_bool).unwrap_or(false);
    let count = |key: &str| {
        ext.get(key)
            .and_then(Value::as_u64)
            .map(|v| v.min(u32::MAX as u64) as u32)
            .unwrap_or(0)
    };
    let parent_conversation_id = nonblank("parentConversationId")
        .or_else(|| nonblank("parentID"))
        .or_else(|| nonblank("parentId"))
        .filter(|p| p != conversation_id);
    super::types::CanonicalSummaryMeta {
        created_at_ms: ext.get("createdAtMs").and_then(Value::as_i64).filter(|&v| v > 0),
        preview: nonblank("preview"),
        workspace_uri: nonblank("workspaceUri"),
        pinned: flag("pinned"),
        has_unread: is_agy && flag("markedAsUnread"),
        not_fully_idle: is_agy && (flag("notFullyIdle") || ext.get("fullyIdle").and_then(Value::as_bool) == Some(false)),
        hide_from_conversation_list: flag("hideFromConversationList"),
        parent_conversation_id,
        subagent_role: nonblank("subagentRole").or_else(|| nonblank("agentType")),
        run_status: if is_agy { nonblank("runStatus") } else { None },
        run_summary: nonblank("runSummary"),
        step_count: if is_agy { count("stepCount") } else { 0 },
        waiting_step_count: if is_agy { count("waitingStepCount") } else { 0 },
    }
}

fn merge_json(target: &mut Value, patch: &Value) {
    match (target, patch) {
        (Value::Object(t), Value::Object(p)) => {
            for (k, v) in p {
                if v.is_null() {
                    t.remove(k);
                } else {
                    merge_json(t.entry(k.clone()).or_insert(Value::Null), v);
                }
            }
        }
        (target, patch) => *target = patch.clone(),
    }
}

#[cfg(test)]
#[path = "store/checkpoint_tests.rs"]
mod checkpoint_tests;

#[cfg(test)]
mod p0_projection_tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn old_subagent_recovery_accepts_only_native_identity_and_current_empty_never_rehydrates() {
        let key=SessionKey::validated("default",ProviderId::Codex,"legacy-subagent").unwrap();
        let mut snapshot=SessionSnapshot::empty(key);
        snapshot.canonical_meta.subagent_projection_complete=false;
        snapshot.messages.push(SessionMessage {id:"m".into(),role:"assistant".into(),text:String::new(),thought:None,
            tool_calls:vec![
                ToolRecord{id:"launch".into(),kind:"subagent".into(),name:"spawn_agent".into(),status:"running".into(),
                    command:Some("Review".into()),output:String::new(),exit_code:None,meta:json!({"childThreadId":"actual-child"})},
                ToolRecord{id:"unknown-wait".into(),kind:"subagent".into(),name:"wait_agent".into(),status:"running".into(),
                    command:None,output:String::new(),exit_code:None,meta:Value::Null}
            ],blocks:vec![],content_rev:1,turn_id:Some("turn".into()),streaming:false,meta:Value::Null,updated_at_ms:100});
        sync_canonical_meta(&mut snapshot);
        assert_eq!(snapshot.subagents.len(),1);
        assert_eq!(snapshot.subagents[0].subagent_id,"actual-child");
        assert_eq!(snapshot.subagents[0].status,"unknown");
        assert!(!snapshot.subagents[0].can_cancel);
        snapshot.subagents.clear();
        sync_canonical_meta(&mut snapshot);
        assert!(snapshot.subagents.is_empty());
    }

    #[test]
    fn native_subagent_events_publish_resolved_id_and_never_replay_partial_stale_status() {
        let store=SessionStore::new();
        let key=SessionKey::validated("default",ProviderId::Codex,"typed-subagent").unwrap();
        let terminal=serde_json::from_value(json!({"subagentId":"original","childSessionId":"child","status":"completed",
            "role":"reviewer","updatedAtMs":200,"canCancel":false})).unwrap();
        store.apply_delta(&key,SessionDelta::SubagentUpdated {subagent:terminal});
        let stale=serde_json::from_value(json!({"subagentId":"alternate","childSessionId":"child","status":"running",
            "updatedAtMs":100,"canCancel":true})).unwrap();
        let event=store.apply_delta(&key,SessionDelta::SubagentUpdated{subagent:stale});
        assert!(event.subagent_resolved);
        let SessionDelta::SubagentUpdated {subagent}=&event.delta else{panic!("final row")};
        assert_eq!(subagent.subagent_id,"original");
        assert_eq!(subagent.status,"completed");
        assert_eq!(subagent.role.as_deref(),Some("reviewer"));
        assert!(!subagent.can_cancel);
        assert_eq!(store.snapshot(&key).unwrap().subagents,vec![subagent.clone()]);
        store.apply_delta(&key,SessionDelta::SubagentRemoved{subagent_id:"original".into()});
        assert!(store.snapshot(&key).unwrap().subagents.is_empty());
    }

    #[test]
    fn dsh_legacy_todo_recovery_uses_owned_seq_once_and_never_replaces_current_projection() {
        let key = SessionKey::validated("default", ProviderId::Dsh, "migrate-todos").unwrap();
        let mut snapshot = SessionSnapshot::empty(key);
        snapshot.canonical_meta.plan_projection_complete = false;
        snapshot.native_ext = json!({"dshOwner":{"kind":"hosted","runtimeId":"linux","generation":"g"},"dshControlSeq":42,
            "todos":[{"content":"newer native todo","status":"completed"}]});
        apply_dsh_todos(&mut snapshot.plans, &json!([{"content":"stale plan","status":"pending"}]));
        sync_canonical_meta(&mut snapshot);
        assert_eq!(snapshot.plans[0].entries[0].content,"newer native todo");
        assert!(snapshot.native_ext.get("todos").is_none());
        snapshot.native_ext["todos"] = json!([{"content":"stale shadow","status":"pending"}]);
        sync_canonical_meta(&mut snapshot);
        assert_eq!(snapshot.plans[0].entries[0].content,"newer native todo");
        assert!(snapshot.native_ext.get("todos").is_none());
    }


    #[test]
    fn old_claude_and_opencode_todos_use_existing_native_parsers_once() {
        for (provider, name, plan_id) in [
            (ProviderId::Claude, "TodoWrite", "claude-todos"),
            (ProviderId::Opencode, "todowrite", "opencode-todos"),
        ] {
            let key=SessionKey::validated("default", provider, "old-todo").unwrap();
            let mut snapshot=SessionSnapshot::empty(key);
            snapshot.canonical_meta.plan_projection_complete=false;
            snapshot.messages.push(SessionMessage {
                id:"m".into(),role:"assistant".into(),text:String::new(),thought:None,streaming:false,
                tool_calls:vec![ToolRecord{id:"t".into(),kind:"tool".into(),name:name.into(),status:"SUCCESS".into(),
                    command:None,output:String::new(),exit_code:None,meta:json!({"todos":[{"content":"native item","status":"in_progress"}]})}],
                blocks:vec![],content_rev:1,turn_id:Some("turn".into()),meta:Value::Null,updated_at_ms:1,
            });
            sync_canonical_meta(&mut snapshot);
            assert_eq!(snapshot.plans[0].plan_id,plan_id);
            assert_eq!(snapshot.plans[0].entries[0].content,"native item");
            snapshot.plans.clear();
            sync_canonical_meta(&mut snapshot);
            assert!(snapshot.plans.is_empty(), "current explicit removal must not resurrect historical todo input");
        }
    }

    #[test]
    fn normalize_legacy_codex_marks_single_final_reply_per_finished_turn() {
        let key = SessionKey::validated("default", ProviderId::Codex, "legacy-codex").unwrap();
        let mut snap = SessionSnapshot::empty(key);
        snap.run_state = RunState {
            phase: RunPhase::Running,
            active_turn_id: Some("t2".to_owned()),
            status_text: None,
            error: None,
        };
        snap.messages = vec![
            SessionMessage {
                id: "m1".to_owned(),
                role: "assistant".to_owned(),
                text: "checking".to_owned(),
                thought: None,
                tool_calls: Vec::new(),
                blocks: Vec::new(),
                content_rev: 1,
                turn_id: Some("t1".to_owned()),
                streaming: false,
                meta: json!({ "responseDurationMs": 999 }),
                updated_at_ms: 100,
            },
            SessionMessage {
                id: "m2".to_owned(),
                role: "assistant".to_owned(),
                text: String::new(),
                thought: None,
                tool_calls: vec![ToolRecord {
                    id: "cmd1".to_owned(),
                    kind: "shell".to_owned(),
                    name: "Bash".to_owned(),
                    status: "completed".to_owned(),
                    command: Some("ls".to_owned()),
                    output: String::new(),
                    exit_code: Some(0),
                    meta: Value::Null,
                }],
                blocks: Vec::new(),
                content_rev: 1,
                turn_id: Some("t1".to_owned()),
                streaming: false,
                meta: Value::Null,
                updated_at_ms: 150,
            },
            SessionMessage {
                id: "m3".to_owned(),
                role: "assistant".to_owned(),
                text: "done".to_owned(),
                thought: None,
                tool_calls: Vec::new(),
                blocks: Vec::new(),
                content_rev: 1,
                turn_id: Some("t1".to_owned()),
                streaming: false,
                meta: Value::Null,
                updated_at_ms: 200,
            },
            SessionMessage {
                id: "m4".to_owned(),
                role: "assistant".to_owned(),
                text: "working".to_owned(),
                thought: None,
                tool_calls: Vec::new(),
                blocks: Vec::new(),
                content_rev: 1,
                turn_id: Some("t2".to_owned()),
                streaming: true,
                meta: Value::Null,
                updated_at_ms: 300,
            },
        ];

        normalize_snapshot_messages(&mut snap);

        assert_eq!(snap.messages[0].meta["replyFinal"], json!(false));
        assert!(snap.messages[0].meta.get("responseDurationMs").is_none());
        assert_eq!(snap.messages[1].meta["replyFinal"], json!(false));
        assert_eq!(snap.messages[2].meta["replyFinal"], json!(true));
        assert_eq!(snap.messages[3].meta["replyFinal"], json!(false));
    }

    #[test]
    fn fold_claude_subagent_digests_tags_children_and_preserves_orphans() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Claude, "claude-fold").unwrap();
        store.apply_delta(
            &key,
            SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id: "m-parent".to_owned(),
                    role: "assistant".to_owned(),
                    text: String::new(),
                    thought: None,
                    tool_calls: vec![ToolRecord {
                        id: "agent-tu-1".to_owned(),
                        kind: "subagent".to_owned(),
                        name: "Agent".to_owned(),
                        status: "running".to_owned(),
                        command: None,
                        output: String::new(),
                        exit_code: None,
                        meta: json!({ "subagent_type": "Explore", "prompt": "Audit" }),
                    }],
                    blocks: vec![MessageBlock::ToolCall { tool_id: "agent-tu-1".to_owned() }],
                    content_rev: 1,
                    turn_id: None,
                    streaming: false,
                    meta: Value::Null,
                    updated_at_ms: 1000,
                },
            },
        );
        store.apply_delta(
            &key,
            SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id: "m-child".to_owned(),
                    role: "assistant".to_owned(),
                    text: "Scanning runtime".to_owned(),
                    thought: None,
                    tool_calls: vec![ToolRecord {
                        id: "grep-1".to_owned(),
                        kind: "search".to_owned(),
                        name: "Grep".to_owned(),
                        status: "completed".to_owned(),
                        command: None,
                        output: String::new(),
                        exit_code: None,
                        meta: json!({ "parent_tool_use_id": "agent-tu-1" }),
                    }],
                    blocks: vec![],
                    content_rev: 1,
                    turn_id: None,
                    streaming: false,
                    meta: json!({ "parent_tool_use_id": "agent-tu-1" }),
                    updated_at_ms: 1500,
                },
            },
        );
        store.apply_delta(
            &key,
            SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id: "m-orphan".to_owned(),
                    role: "assistant".to_owned(),
                    text: "Orphan progress".to_owned(),
                    thought: None,
                    tool_calls: Vec::new(),
                    blocks: vec![],
                    content_rev: 1,
                    turn_id: None,
                    streaming: false,
                    meta: json!({ "parent_tool_use_id": "missing-parent" }),
                    updated_at_ms: 1600,
                },
            },
        );

        let snap = store.snapshot(&key).unwrap();
        let parent_tool = &snap.messages[0].tool_calls[0];
        assert!(parent_tool.meta.get("childActivity").is_none());
        let activity = snap.subagents.iter().find(|row| row.subagent_id == "agent-tu-1").unwrap().child_activity.as_ref().unwrap();
        assert_eq!(activity.tool_count,1);
        assert_eq!(activity.last_tool_name.as_deref(),Some("Grep"));
        assert_eq!(activity.last_text_snippet.as_deref(),Some("Scanning runtime"));
        assert_eq!(activity.latest_timestamp_ms,1500);

        assert_eq!(snap.messages[1].meta["foldedIntoParentToolId"], json!("agent-tu-1"));
        assert!(snap.messages[2].meta.get("foldedIntoParentToolId").is_none());
    }

    #[test]
    fn claude_streaming_append_gate_skips_top_level_and_folds_child_deltas() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Claude, "claude-gate").unwrap();
        store.apply_delta(
            &key,
            SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id: "m-parent".to_owned(),
                    role: "assistant".to_owned(),
                    text: String::new(),
                    thought: None,
                    tool_calls: vec![ToolRecord {
                        id: "agent-tu-1".to_owned(),
                        name: "Agent".to_owned(),
                        kind: "subagent".to_owned(),
                        status: "running".to_owned(),
                        command: None,
                        output: String::new(),
                        exit_code: None,
                        meta: Value::Null,
                    }],
                    blocks: Vec::new(),
                    content_rev: 1,
                    turn_id: None,
                    streaming: false,
                    meta: Value::Null,
                    updated_at_ms: 1000,
                },
            },
        );
        store.apply_delta(
            &key,
            SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id: "m-top".to_owned(),
                    role: "assistant".to_owned(),
                    text: "Hello".to_owned(),
                    thought: None,
                    tool_calls: Vec::new(),
                    blocks: Vec::new(),
                    content_rev: 1,
                    turn_id: None,
                    streaming: true,
                    meta: Value::Null,
                    updated_at_ms: 1100,
                },
            },
        );
        let before_rev = store.snapshot(&key).unwrap().messages[0].content_rev;
        store.apply_delta(
            &key,
            SessionDelta::MessageAppend {
                message_id: "m-top".to_owned(),
                role: "assistant".to_owned(),
                turn_id: None,
                delta: " world".to_owned(),
            },
        );
        assert_eq!(store.snapshot(&key).unwrap().messages[0].content_rev, before_rev);
        store.apply_delta(
            &key,
            SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id: "m-child".to_owned(),
                    role: "assistant".to_owned(),
                    text: "Step 1".to_owned(),
                    thought: None,
                    tool_calls: Vec::new(),
                    blocks: Vec::new(),
                    content_rev: 1,
                    turn_id: None,
                    streaming: true,
                    meta: json!({ "parent_tool_use_id": "agent-tu-1" }),
                    updated_at_ms: 1200,
                },
            },
        );
        store.apply_delta(
            &key,
            SessionDelta::MessageAppend {
                message_id: "m-child".to_owned(),
                role: "assistant".to_owned(),
                turn_id: None,
                delta: " done".to_owned(),
            },
        );
        let snap = store.snapshot(&key).unwrap();
        assert_eq!(snap.messages[0].tool_calls[0].meta["childActivity"]["lastTextSnippet"], json!("Step 1 done"));
        assert!(snap.messages[0].content_rev > before_rev);
    }
}
