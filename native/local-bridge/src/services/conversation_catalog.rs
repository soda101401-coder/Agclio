//! Platform-independent, Rust-owned conversation catalog & snapshot broadcaster.
//!
//! Layout under profile-scoped app storage (zero `libc`, zero `/proc`, async `RwLock`):
//! `<home>/agent-data/profiles/<profile>/conversation_catalog.json`
//!
//! Parity with Kotlin `NativeConversationCatalog.kt`, `ChatSessionStore.kt`, and
//! `ChatHistoryDrawerProjection.kt`:
//! - Merges optimistic local rows and native provider rows deterministically
//! - Promotes optimistic rows to native on native upsert or explicit `acknowledgeIds`
//! - Supports `rename`, `archive`, `setRunning`, and `delete` mutations
//! - Emits v1 `ConversationCatalogSnapshot` envelopes on `WsHub`

use super::{
    storage::{JsonCache, ProfileLocks, reply_err, resolve_profile, write_json_atomic},
    ws_hub::WsHub,
};
use axum::{
    extract::{DefaultBodyLimit, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use chrono::Utc;
use crate::session_runtime::types::ProviderId;
static CATALOG_WRITE_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());
// Transient ordering only: a native list started before a catalog mutation must not
// resurrect the deleted entry or overwrite a newer explicit rename/archive.
static CATALOG_MUTATION_EPOCHS: std::sync::LazyLock<std::sync::Mutex<HashMap<PathBuf, u64>>> =
    std::sync::LazyLock::new(|| std::sync::Mutex::new(HashMap::new()));

fn mutation_epoch(path: &Path) -> u64 {
    *CATALOG_MUTATION_EPOCHS.lock().unwrap_or_else(|e| e.into_inner())
        .get(path).unwrap_or(&0)
}

pub(crate) fn begin_session_list(home: &Path, profile: &str) -> io::Result<u64> {
    Ok(mutation_epoch(&resolve_catalog_path(home, profile)?))
}

pub(crate) fn seed_session_rows(
    home: &Path, profile: &str, rows: Vec<ConversationCatalogRow>, expected_epoch: u64,
) -> io::Result<()> {
    if rows.is_empty() { return Ok(()); }
    let path = resolve_catalog_path(home, profile)?;
    let _disk_guard = CATALOG_WRITE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    if mutation_epoch(&path) != expected_epoch { return Ok(()); }
    let mut snapshot = read_snapshot(&path, profile)?;
    let mut by_id: BTreeMap<_, _> = snapshot.rows.into_iter().map(|r| (catalog_key(&r), r)).collect();
    let mut changed = false;
    for raw in rows {
        // One malformed provider row cannot lose valid summaries from another.
        let Ok(mut row) = normalize_row(raw, false, true) else { continue; };
        let key = catalog_key(&row);
        if let Some(existing) = by_id.get_mut(&key) {
            // A list supplies metadata only. Keep richer snapshot fields and do not
            // infer deletion from an absent entry (native pagination may be partial).
            let before = existing.clone();
            if existing.local_optimistic || row.updated_at_ms > existing.updated_at_ms {
                if !is_default_title(&row.title) { existing.title = row.title; }
                if !row.workspace_uri.is_empty() { existing.workspace_uri = row.workspace_uri; }
                if !row.preview.is_empty() { existing.preview = row.preview; }
                existing.updated_at_ms = existing.updated_at_ms.max(row.updated_at_ms);
                existing.archived = row.archived;
                existing.local_optimistic = false;
                existing.parent_conversation_id = row.parent_conversation_id.or(existing.parent_conversation_id.take());
                existing.subagent_role = row.subagent_role.or(existing.subagent_role.take());
                existing.hide_from_conversation_list |= row.hide_from_conversation_list;
            }
            if *existing != before {
                existing.revision = existing.revision.saturating_add(1);
                changed = true;
            }
        } else {
            if row.title.is_empty() { row.title = DEFAULT_TITLE.to_owned(); }
            row.revision = row.revision.max(1);
            by_id.insert(key, row);
            changed = true;
        }
    }
    if changed {
        snapshot.rows = by_id.into_values().collect();
        sort_and_cap_rows(&mut snapshot.rows);
        snapshot.updated_at_ms = Utc::now().timestamp_millis();
        snapshot.revision = snapshot.revision.saturating_add(1);
        write_json_atomic(&path, &snapshot)?;
    }
    Ok(())
}
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::{
    collections::{BTreeMap, HashMap, HashSet},
    fs, io,
    path::{Path, PathBuf},
    sync::Arc,
};

const DEFAULT_TITLE: &str = "New Chat";
const MAX_CATALOG_ROWS: usize = 2_000;
const MAX_ID_LEN: usize = 256;
const MAX_PREVIEW_CHARS: usize = 160;
const MAX_QUERY_LIMIT: usize = 500;
const DEFAULT_QUERY_LIMIT: usize = 200;
const MAX_BODY_BYTES: usize = 8 * 1024 * 1024;

#[derive(Clone)]
struct ConversationCatalogState {
    home_dir: PathBuf,
    ws_hub: WsHub,
    locks: ProfileLocks,
    cache: Arc<JsonCache<ConversationCatalogSnapshot>>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ConversationCatalogRow {
    pub id: String,
    #[serde(default,skip_serializing_if="Option::is_none")]
    pub provider: Option<ProviderId>,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub primary_agent: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub acp_provider: Option<String>,
    #[serde(default)]
    pub workspace_uri: String,
    #[serde(default)]
    pub created_at_ms: i64,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub is_running: bool,
    #[serde(default)]
    pub archived: bool,
    #[serde(default)]
    pub preview: String,
    #[serde(default)]
    pub engines: Vec<String>,
    #[serde(default)]
    pub local_optimistic: bool,
    #[serde(default)]
    pub revision: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parent_conversation_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subagent_role: Option<String>,
    #[serde(default)]
    pub hide_from_conversation_list: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ConversationCatalogSnapshot {
    pub profile: String,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub revision: u64,
    #[serde(default)]
    pub rows: Vec<ConversationCatalogRow>,
}

impl ConversationCatalogSnapshot {
    fn empty(profile: String) -> Self {
        Self {
            profile,
            updated_at_ms: 0,
            revision: 0,
            rows: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpsertCatalogRowsRequest {
    #[serde(default)]
    pub source: Option<String>,
    #[serde(default)]
    pub rows: Vec<ConversationCatalogRow>,
    #[serde(default)]
    pub acknowledge_ids: Vec<String>,
    #[serde(default)]
    pub updated_at_ms: Option<i64>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase", tag = "op")]
pub enum ConversationMutation {
    Rename { title: String },
    Archive { archived: bool },
    #[serde(rename = "setRunning")]
    SetRunning {
        #[serde(rename = "isRunning")]
        is_running: bool,
    },
    Delete,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MutateConversationRowRequest {
    pub id: String,
    #[serde(default)]
    pub provider: Option<ProviderId>,
    #[serde(flatten)]
    pub mutation: ConversationMutation,
    #[serde(default)]
    pub updated_at_ms: Option<i64>,
}

pub(crate) fn sync_session_row(
    home_dir: &Path,
    profile: &str,
    row: ConversationCatalogRow,
) -> io::Result<ConversationCatalogSnapshot> {
    let path = resolve_catalog_path(home_dir, profile)?;
    upsert_in_path(
        &path,
        profile,
        UpsertCatalogRowsRequest {
            source: Some("native".to_owned()),
            rows: vec![row],
            acknowledge_ids: Vec::new(),
            updated_at_ms: None,
        },
    )
}

pub(crate) fn sync_mutate_row(
    home_dir: &Path,
    profile: &str,
    provider: ProviderId,
    id: String,
    mutation: ConversationMutation,
) -> io::Result<()> {
    let path = resolve_catalog_path(home_dir, profile)?;
    let _ = mutate_in_path(
        &path,
        profile,
        MutateConversationRowRequest {
            id,
            provider:Some(provider),
            mutation,
            updated_at_ms: None,
        },
    )?;
    Ok(())
}

pub(super) fn routes<S: Clone + Send + Sync + 'static>(
    home_dir: PathBuf,
    ws_hub: WsHub,
) -> Router<S> {
    let state = ConversationCatalogState {
        home_dir,
        ws_hub,
        locks: ProfileLocks::new(),
        cache: Arc::new(JsonCache::new(8)),
    };
    Router::new()
        .route("/api/catalog/conversations", get(list_conversations))
        .route(
            "/api/catalog/conversations/upsert",
            post(upsert_conversations).layer(DefaultBodyLimit::max(MAX_BODY_BYTES)),
        )
        .route(
            "/api/catalog/conversations/mutate",
            post(mutate_conversation).layer(DefaultBodyLimit::max(MAX_BODY_BYTES)),
        )
        .with_state(state)
}

fn resolve_catalog_path(base: &Path, profile: &str) -> io::Result<PathBuf> {
    if !super::mcp_memory::persistence_scope::shared_profile(profile){return Err(io::Error::new(io::ErrorKind::InvalidInput,"invalid catalog profile"));}
    let dir = base
        .canonicalize()
        .unwrap_or_else(|_| base.to_path_buf())
        .join("agent-data")
        .join("profiles")
        .join(profile);
    fs::create_dir_all(&dir)?;
    Ok(dir.join("conversation_catalog.json"))
}

fn sanitize_id(raw: &str) -> io::Result<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_ID_LEN || trimmed.chars().any(|c| c.is_control()) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid conversation id",
        ));
    }
    Ok(trimmed.to_owned())
}

fn truncate_chars(s: &str, max_chars: usize) -> String {
    s.chars().take(max_chars).collect()
}

fn normalize_single_line(raw: &str, max_chars: usize) -> String {
    let collapsed = raw.split_whitespace().collect::<Vec<_>>().join(" ");
    truncate_chars(&collapsed, max_chars)
}

fn normalize_opt_str(raw: Option<String>) -> Option<String> {
    raw.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty())
}

fn dedup_engines(
    primary_agent: &str,
    acp_provider: Option<&str>,
    incoming: Vec<String>,
) -> Vec<String> {
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for raw in incoming {
        let lower = raw.trim().to_ascii_lowercase();
        if !lower.is_empty() && seen.insert(lower.clone()) {
            out.push(lower);
        }
    }
    let canonical_engine = acp_provider
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|p| format!("acp:{}", p.to_ascii_lowercase()))
        .or_else(|| {
            let p = primary_agent.trim().to_ascii_lowercase();
            if p.is_empty() { None } else { Some(p) }
        });
    if let Some(eng) = canonical_engine {
        if seen.insert(eng.clone()) {
            out.push(eng);
        }
    }
    out
}

fn inferred_provider(row:&ConversationCatalogRow)->Option<ProviderId>{
    row.provider.or_else(|| if row.acp_provider.as_deref().is_some_and(|p|!p.trim().is_empty()) || row.primary_agent.starts_with("acp:"){Some(ProviderId::Acp)}else{ProviderId::parse(&row.primary_agent)})
}
fn catalog_key(row:&ConversationCatalogRow)->(String,String){
    (inferred_provider(row).map(|p|p.as_str().to_owned()).unwrap_or_else(||format!("legacy:{}",row.primary_agent.to_ascii_lowercase())),row.id.clone())
}
fn normalize_row(
    mut row: ConversationCatalogRow,
    source_is_local: bool,
    acknowledged: bool,
) -> io::Result<ConversationCatalogRow> {
    row.id = sanitize_id(&row.id)?;
    row.primary_agent = row.primary_agent.trim().to_ascii_lowercase();
    row.acp_provider = normalize_opt_str(row.acp_provider);
    row.provider=inferred_provider(&row);
    row.workspace_uri = row.workspace_uri.trim().to_owned();
    row.title = row.title.trim().to_owned();
    row.preview = normalize_single_line(&row.preview, MAX_PREVIEW_CHARS);
    row.parent_conversation_id = normalize_opt_str(row.parent_conversation_id);
    row.subagent_role = normalize_opt_str(row.subagent_role);
    row.engines = dedup_engines(
        &row.primary_agent,
        row.acp_provider.as_deref(),
        row.engines,
    );
    row.local_optimistic = if acknowledged {
        false
    } else {
        row.local_optimistic || source_is_local
    };
    Ok(row)
}

fn is_default_title(title: &str) -> bool {
    let t = title.trim();
    t.is_empty() || t.eq_ignore_ascii_case(DEFAULT_TITLE)
}

fn merge_row(existing: ConversationCatalogRow, incoming: ConversationCatalogRow) -> ConversationCatalogRow {
    let mut engines = existing.engines.clone();
    engines.extend(incoming.engines.clone());
    let primary_agent = if !incoming.primary_agent.is_empty() {
        incoming.primary_agent.clone()
    } else {
        existing.primary_agent.clone()
    };
    let acp_provider = incoming.acp_provider.clone().or_else(|| existing.acp_provider.clone());
    let merged_engines = dedup_engines(&primary_agent, acp_provider.as_deref(), engines);

    // Local arriving while native already exists: only let local overlay if timestamp is >= native.
    if !existing.local_optimistic && incoming.local_optimistic && incoming.updated_at_ms < existing.updated_at_ms {
        return existing;
    }

    let promoted_to_native = existing.local_optimistic && !incoming.local_optimistic;
    let incoming_newer_or_equal = incoming.updated_at_ms >= existing.updated_at_ms;

    let created_at_ms = if existing.created_at_ms > 0 {
        existing.created_at_ms
    } else {
        incoming.created_at_ms
    };
    let updated_at_ms = existing.updated_at_ms.max(incoming.updated_at_ms);

    let title = if !is_default_title(&incoming.title) && (incoming_newer_or_equal || is_default_title(&existing.title)) {
        incoming.title
    } else if !existing.title.is_empty() {
        existing.title
    } else {
        DEFAULT_TITLE.to_owned()
    };

    let workspace_uri = if !incoming.workspace_uri.is_empty() {
        incoming.workspace_uri
    } else {
        existing.workspace_uri
    };
    let preview = if !incoming.preview.is_empty() {
        incoming.preview
    } else {
        existing.preview
    };
    let is_running = if incoming_newer_or_equal || promoted_to_native {
        incoming.is_running
    } else {
        existing.is_running
    };
    let archived = if incoming_newer_or_equal {
        incoming.archived
    } else if promoted_to_native {
        existing.archived || incoming.archived
    } else {
        existing.archived
    };
    let local_optimistic = if promoted_to_native {
        false
    } else {
        incoming.local_optimistic && existing.local_optimistic
    };

    ConversationCatalogRow {
        id: existing.id,
        provider: existing.provider.or(incoming.provider),
        title,
        primary_agent,
        acp_provider,
        workspace_uri,
        created_at_ms,
        updated_at_ms,
        is_running,
        archived,
        preview,
        engines: merged_engines,
        local_optimistic,
        revision: existing.revision.saturating_add(1),
        parent_conversation_id: incoming
            .parent_conversation_id
            .or(existing.parent_conversation_id),
        subagent_role: incoming.subagent_role.or(existing.subagent_role),
        hide_from_conversation_list: incoming.hide_from_conversation_list
            || existing.hide_from_conversation_list,
    }
}

fn sort_and_cap_rows(rows: &mut Vec<ConversationCatalogRow>) {
    rows.sort_by(|a, b| {
        b.updated_at_ms
            .cmp(&a.updated_at_ms)
            .then_with(|| b.is_running.cmp(&a.is_running))
            .then_with(|| a.id.cmp(&b.id))
    });
    if rows.len() > MAX_CATALOG_ROWS {
        rows.truncate(MAX_CATALOG_ROWS);
    }
}

fn read_snapshot(path: &Path, profile: &str) -> io::Result<ConversationCatalogSnapshot> {
    match fs::read(path) {
        Ok(bytes) => {
            let mut snap: ConversationCatalogSnapshot = serde_json::from_slice(&bytes)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
            if snap.profile.is_empty() {
                snap.profile = profile.to_owned();
            }
            if snap.profile != profile {return Err(io::Error::new(io::ErrorKind::InvalidData,"catalog profile mismatch"));}
            for row in &mut snap.rows {row.provider=inferred_provider(row);}
            Ok(snap)
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            Ok(ConversationCatalogSnapshot::empty(profile.to_owned()))
        }
        Err(e) => Err(e),
    }
}

fn upsert_in_path(
    path: &Path,
    profile: &str,
    req: UpsertCatalogRowsRequest,
) -> io::Result<ConversationCatalogSnapshot> {
    let _disk_guard=CATALOG_WRITE_LOCK.lock().unwrap_or_else(|e|e.into_inner());
    let mut snapshot = read_snapshot(path, profile)?;
    let source_is_local = req
        .source
        .as_deref()
        .map(|s| s.eq_ignore_ascii_case("local"))
        .unwrap_or(false);
    let ack_set: HashSet<String> = req
        .acknowledge_ids
        .into_iter()
        .filter_map(|id| sanitize_id(&id).ok())
        .collect();

    let mut by_id:BTreeMap<(String,String),ConversationCatalogRow>=snapshot.rows.into_iter().map(|r|(catalog_key(&r),r)).collect();
    let incoming_keys:HashSet<(String,String)>=req.rows.iter().filter_map(|raw|sanitize_id(&raw.id).ok().map(|id|{let mut key=catalog_key(raw);key.1=id;key})).collect();
    let ack_is_unique=|id:&str,rows:&BTreeMap<(String,String),ConversationCatalogRow>|rows.keys().chain(incoming_keys.iter()).filter(|k|k.1==id).collect::<HashSet<_>>().len()==1;
    for ack_id in &ack_set {
        if incoming_keys.iter().any(|k|k.1==*ack_id) || !ack_is_unique(ack_id,&by_id){continue;}
        if let Some(row)=by_id.values_mut().find(|row|row.id==*ack_id && row.local_optimistic){row.local_optimistic=false;row.revision=row.revision.saturating_add(1);}
    }
    for raw in req.rows {
        let id=sanitize_id(&raw.id)?;
        let acked=ack_set.contains(&id)&&ack_is_unique(&id,&by_id);
        let mut normalized=normalize_row(raw,source_is_local,acked)?;
        let key=catalog_key(&normalized);
        if let Some(existing)=by_id.remove(&key){by_id.insert(key,merge_row(existing,normalized));}
        else{if normalized.title.is_empty(){normalized.title=DEFAULT_TITLE.to_owned();}normalized.revision=normalized.revision.max(1);by_id.insert(key,normalized);}
    }

    let mut rows: Vec<ConversationCatalogRow> = by_id.into_values().collect();
    sort_and_cap_rows(&mut rows);
    snapshot.rows = rows;
    snapshot.updated_at_ms = req
        .updated_at_ms
        .filter(|&ts| ts > 0)
        .unwrap_or_else(|| Utc::now().timestamp_millis());
    snapshot.revision = snapshot.revision.saturating_add(1);

    write_json_atomic(path, &snapshot)?;
    Ok(snapshot)
}

fn mutate_in_path(
    path: &Path,
    profile: &str,
    req: MutateConversationRowRequest,
) -> io::Result<(ConversationCatalogSnapshot, bool, bool)> {
    let id = sanitize_id(&req.id)?;
    let _disk_guard=CATALOG_WRITE_LOCK.lock().unwrap_or_else(|e|e.into_inner());
    {
        let mut epochs = CATALOG_MUTATION_EPOCHS.lock().unwrap_or_else(|e| e.into_inner());
        let epoch = epochs.entry(path.to_path_buf()).or_default();
        *epoch = epoch.saturating_add(1);
    }
    let mut snapshot = read_snapshot(path, profile)?;
    let now = req
        .updated_at_ms
        .filter(|&ts| ts > 0)
        .unwrap_or_else(|| Utc::now().timestamp_millis());

    let matches = |r:&ConversationCatalogRow|r.id==id && req.provider.is_none_or(|p|inferred_provider(r)==Some(p));
    if snapshot.rows.iter().filter(|r|matches(r)).count()>1 {return Err(io::Error::new(io::ErrorKind::InvalidInput,"ambiguous conversation; select provider"));}
    let mut deleted = false;
    let mut changed = false;

    match req.mutation {
        ConversationMutation::Delete => {
            let before = snapshot.rows.len();
            snapshot.rows.retain(|r| !matches(r));
            deleted = snapshot.rows.len() < before;
            changed = deleted;
        }
        ConversationMutation::Rename { title } => {
            let clean = title.trim().to_owned();
            if clean.is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "title cannot be blank",
                ));
            }
            let row = snapshot
                .rows
                .iter_mut()
                .find(|r| matches(r))
                .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "conversation not found"))?;
            row.title = clean;
            row.updated_at_ms = row.updated_at_ms.max(now);
            row.revision = row.revision.saturating_add(1);
            changed = true;
        }
        ConversationMutation::Archive { archived } => {
            let row = snapshot
                .rows
                .iter_mut()
                .find(|r| matches(r))
                .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "conversation not found"))?;
            row.archived = archived;
            row.updated_at_ms = row.updated_at_ms.max(now);
            row.revision = row.revision.saturating_add(1);
            changed = true;
        }
        ConversationMutation::SetRunning { is_running } => {
            let row = snapshot
                .rows
                .iter_mut()
                .find(|r| matches(r))
                .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "conversation not found"))?;
            row.is_running = is_running;
            row.updated_at_ms = row.updated_at_ms.max(now);
            row.revision = row.revision.saturating_add(1);
            changed = true;
        }
    }

    if changed {
        sort_and_cap_rows(&mut snapshot.rows);
        snapshot.updated_at_ms = now;
        snapshot.revision = snapshot.revision.saturating_add(1);
        write_json_atomic(path, &snapshot)?;
    }

    Ok((snapshot, deleted, changed))
}

fn filter_snapshot(
    mut snapshot: ConversationCatalogSnapshot,
    agent: Option<&str>,
    workspace_uri: Option<&str>,
    include_archived: bool,
    q: Option<&str>,
    limit: usize,
) -> ConversationCatalogSnapshot {
    let agent_filter = agent
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty());
    let ws_filter = workspace_uri
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty());
    let query_filter = q
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty());

    snapshot.rows.retain(|row| {
        if !include_archived && row.archived {
            return false;
        }
        if let Some(ref target) = agent_filter {
            let acp_lower = row
                .acp_provider
                .as_deref()
                .map(|s| s.trim().to_ascii_lowercase())
                .filter(|s| !s.is_empty());
            let matched = match acp_lower.as_deref() {
                Some(acp) => acp == target || format!("acp:{acp}") == *target,
                None => {
                    row.primary_agent.eq_ignore_ascii_case(target)
                        || row.engines.iter().any(|e| e.eq_ignore_ascii_case(target))
                }
            };
            if !matched {
                return false;
            }
        }
        if let Some(ref ws) = ws_filter {
            if !row.workspace_uri.eq_ignore_ascii_case(ws) {
                return false;
            }
        }
        if let Some(ref needle) = query_filter {
            let hay = format!(
                "{}\n{}\n{}\n{}\n{}",
                row.title,
                row.preview,
                row.subagent_role.as_deref().unwrap_or(""),
                row.primary_agent,
                row.workspace_uri,
            )
            .to_ascii_lowercase();
            if !hay.contains(needle) {
                return false;
            }
        }
        true
    });

    snapshot.rows.truncate(limit.clamp(1, MAX_QUERY_LIMIT));
    snapshot
}

async fn list_conversations(
    State(state): State<ConversationCatalogState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };
    let agent = query.get("agent").cloned();
    let workspace_uri = query.get("workspaceUri").cloned();
    let include_archived = query
        .get("includeArchived")
        .map(|s| s.eq_ignore_ascii_case("true") || s == "1")
        .unwrap_or(false);
    let q = query.get("q").cloned();
    let cache = state.cache.clone();
    let limit = query
        .get("limit")
        .and_then(|s| s.parse::<usize>().ok())
        .unwrap_or(DEFAULT_QUERY_LIMIT)
        .clamp(1, MAX_QUERY_LIMIT);

    let _guard = state.locks.for_profile(&profile).read_owned().await;
    let home_dir = state.home_dir.clone();
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<ConversationCatalogSnapshot> {
        let _guard = _guard;
        let path = resolve_catalog_path(&home_dir, &profile)?;
        let snapshot = match cache.read(&path)? {
            Some(snapshot) => (*snapshot).clone(),
            None => read_snapshot(&path, &profile)?,
        };
        Ok(filter_snapshot(
            snapshot,
            agent.as_deref(),
            workspace_uri.as_deref(),
            include_archived,
            q.as_deref(),
            limit,
        ))
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(snapshot) => (
            StatusCode::OK,
            Json(json!({ "success": true, "snapshot": snapshot })),
        )
            .into_response(),
        Err(e) => reply_err(e),
    }
}

async fn upsert_conversations(
    State(state): State<ConversationCatalogState>,
    headers: HeaderMap,
    Json(req): Json<UpsertCatalogRowsRequest>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };

    let _guard = state.locks.for_profile(&profile).write_owned().await;
    let home_dir = state.home_dir.clone();
    let profile_for_io = profile.clone();
    let hub = state.ws_hub.clone();
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<ConversationCatalogSnapshot> {
        let _guard = _guard;
        let path = resolve_catalog_path(&home_dir, &profile_for_io)?;
        let snapshot = upsert_in_path(&path, &profile_for_io, req)?;
        hub.broadcast_v1(&profile_for_io, "ConversationCatalogSnapshot", &snapshot);
        Ok(snapshot)
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(snapshot) => {
            (
                StatusCode::OK,
                Json(json!({ "success": true, "snapshot": snapshot })),
            )
                .into_response()
        }
        Err(e) => reply_err(e),
    }
}

async fn mutate_conversation(
    State(state): State<ConversationCatalogState>,
    headers: HeaderMap,
    Json(req): Json<MutateConversationRowRequest>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };

    let _guard = state.locks.for_profile(&profile).write_owned().await;
    let home_dir = state.home_dir.clone();
    let profile_for_io = profile.clone();
    let hub = state.ws_hub.clone();
    let outcome =
        tokio::task::spawn_blocking(move || -> io::Result<(ConversationCatalogSnapshot, bool, bool)> {
            let _guard = _guard;
            let path = resolve_catalog_path(&home_dir, &profile_for_io)?;
            let (snapshot, deleted, changed) = mutate_in_path(&path, &profile_for_io, req)?;
            if changed {
                hub.broadcast_v1(&profile_for_io, "ConversationCatalogSnapshot", &snapshot);
            }
            Ok((snapshot, deleted, changed))
        })
        .await
        .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok((snapshot, deleted, _)) => {
            (
                StatusCode::OK,
                Json(json!({ "success": true, "snapshot": snapshot, "deleted": deleted })),
            )
                .into_response()
        }
        Err(e) => reply_err(e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(id: &str, agent: &str, updated_at_ms: i64) -> ConversationCatalogRow {
        ConversationCatalogRow {
            id: id.to_owned(),
            provider:None,
            title: format!("Title {id}"),
            primary_agent: agent.to_owned(),
            acp_provider: None,
            workspace_uri: "file:///ws".to_owned(),
            created_at_ms: updated_at_ms.saturating_sub(10),
            updated_at_ms,
            is_running: false,
            archived: false,
            preview: String::new(),
            engines: Vec::new(),
            local_optimistic: false,
            revision: 0,
            parent_conversation_id: None,
            subagent_role: None,
            hide_from_conversation_list: false,
        }
    }

    #[test]
    fn native_list_seeds_metadata_without_pruning_other_rows_or_resurrecting_deleted() {
        let tmp = tempfile::tempdir().unwrap();
        let path = resolve_catalog_path(tmp.path(), "default").unwrap();
        let start = begin_session_list(tmp.path(), "default").unwrap();
        seed_session_rows(tmp.path(), "default", vec![row("a", "codex", 100), row("b", "claude", 200)], start).unwrap();
        assert_eq!(read_snapshot(&path, "default").unwrap().rows.len(), 2);
        let start = begin_session_list(tmp.path(), "default").unwrap();
        let mut renamed = row("a", "codex", 300);
        renamed.title = "Native rename".into();
        seed_session_rows(tmp.path(), "default", vec![renamed], start).unwrap();
        let snapshot = read_snapshot(&path, "default").unwrap();
        assert_eq!(snapshot.rows.len(), 2);
        assert_eq!(snapshot.rows[0].title, "Native rename");
        sync_mutate_row(tmp.path(), "default", ProviderId::Codex, "a".into(), ConversationMutation::Delete).unwrap();
        seed_session_rows(tmp.path(), "default", vec![row("a", "codex", 400)], start).unwrap();
        let snapshot = read_snapshot(&path, "default").unwrap();
        assert_eq!(snapshot.rows.len(), 1);
        assert_eq!(snapshot.rows[0].id, "b");
        let separate = begin_session_list(tmp.path(), "other").unwrap();
        seed_session_rows(tmp.path(), "other", vec![row("a", "codex", 400)], separate).unwrap();
        let other = resolve_catalog_path(tmp.path(), "other").unwrap();
        assert_eq!(read_snapshot(&other, "other").unwrap().rows[0].id, "a");
    }

    #[test]
    fn manual_titles_are_not_cut_to_automatic_seed_limits() {
        let tmp = tempfile::tempdir().unwrap();
        let path = resolve_catalog_path(tmp.path(), "default").unwrap();
        let native = row("session", "codex", 100);
        sync_session_row(tmp.path(), "default", native).unwrap();
        let title = "Long manual title ".repeat(14);
        sync_mutate_row(tmp.path(), "default", ProviderId::Codex, "session".into(),
            ConversationMutation::Rename { title: title.clone() }).unwrap();
        assert_eq!(read_snapshot(&path, "default").unwrap().rows[0].title, title.trim());
    }

    #[test]
    fn merges_and_deduplicates_rows_sorted_by_updated_at_and_running() {
        let tmp = tempfile::tempdir().unwrap();
        let path = resolve_catalog_path(tmp.path(), "default").unwrap();
        let mut r1 = row("c1", "codex", 100);
        r1.engines = vec!["codex".into()];
        let mut r1_dup = row("c1", "codex", 200);
        r1_dup.engines = vec!["claude".into()];
        let mut r2 = row("c2", "claude", 200);
        r2.is_running = true;

        let snap = upsert_in_path(
            &path,
            "default",
            UpsertCatalogRowsRequest {
                source: Some("native".into()),
                rows: vec![r1, r1_dup, r2],
                acknowledge_ids: vec![],
                updated_at_ms: Some(300),
            },
        )
        .unwrap();

        assert_eq!(snap.revision, 1);
        assert_eq!(snap.rows.len(), 2);
        assert_eq!(snap.rows[0].id, "c2");
        assert_eq!(snap.rows[1].id, "c1");
        assert!(snap.rows[1].engines.contains(&"codex".to_owned()));
        assert!(snap.rows[1].engines.contains(&"claude".to_owned()));
    }

    #[test]
    fn promotes_local_optimistic_row_to_native_and_preserves_created_at() {
        let tmp = tempfile::tempdir().unwrap();
        let path = resolve_catalog_path(tmp.path(), "default").unwrap();

        let mut local = row("c1", "codex", 150);
        local.title = "Draft chat".into();
        local.created_at_ms = 100;
        local.local_optimistic = true;
        upsert_in_path(
            &path,
            "default",
            UpsertCatalogRowsRequest {
                source: Some("local".into()),
                rows: vec![local],
                acknowledge_ids: vec![],
                updated_at_ms: Some(150),
            },
        )
        .unwrap();

        let mut native = row("c1", "codex", 250);
        native.title = "New Chat".into();
        native.created_at_ms = 0;
        native.local_optimistic = false;
        let snap = upsert_in_path(
            &path,
            "default",
            UpsertCatalogRowsRequest {
                source: Some("native".into()),
                rows: vec![native],
                acknowledge_ids: vec!["c1".into()],
                updated_at_ms: Some(250),
            },
        )
        .unwrap();

        assert_eq!(snap.revision, 2);
        assert!(!snap.rows[0].local_optimistic);
        assert_eq!(snap.rows[0].created_at_ms, 100);
        assert_eq!(snap.rows[0].updated_at_ms, 250);
        assert_eq!(snap.rows[0].title, "Draft chat");
        assert_eq!(snap.rows[0].revision, 2);
    }

    #[test]
    fn applies_rename_archive_set_running_and_delete_mutations() {
        let tmp = tempfile::tempdir().unwrap();
        let path = resolve_catalog_path(tmp.path(), "default").unwrap();
        upsert_in_path(
            &path,
            "default",
            UpsertCatalogRowsRequest {
                rows: vec![row("c1", "claude", 100)],
                ..Default::default()
            },
        )
        .unwrap();

        assert!(mutate_in_path(
            &path,
            "default",
            MutateConversationRowRequest {
                id: "c1".into(),
                provider:None,
                mutation: ConversationMutation::Rename { title: "   ".into() },
                updated_at_ms: Some(110),
            },
        )
        .is_err());

        let (s1, _, _) = mutate_in_path(
            &path,
            "default",
            MutateConversationRowRequest {
                id: "c1".into(),
                provider:None,
                mutation: ConversationMutation::Rename { title: "Renamed".into() },
                updated_at_ms: Some(120),
            },
        )
        .unwrap();
        assert_eq!(s1.rows[0].title, "Renamed");

        let (s2, _, _) = mutate_in_path(
            &path,
            "default",
            MutateConversationRowRequest {
                id: "c1".into(),
                provider:None,
                mutation: ConversationMutation::Archive { archived: true },
                updated_at_ms: Some(130),
            },
        )
        .unwrap();
        assert!(s2.rows[0].archived);
        assert_eq!(filter_snapshot(s2.clone(), None, None, false, None, 10).rows.len(), 0);
        assert_eq!(filter_snapshot(s2, None, None, true, None, 10).rows.len(), 1);

        let (s3, _, _) = mutate_in_path(
            &path,
            "default",
            MutateConversationRowRequest {
                id: "c1".into(),
                provider:None,
                mutation: ConversationMutation::SetRunning { is_running: true },
                updated_at_ms: Some(140),
            },
        )
        .unwrap();
        assert!(s3.rows[0].is_running);

        let (_, deleted1, _) = mutate_in_path(
            &path,
            "default",
            MutateConversationRowRequest {
                id: "c1".into(),
                provider:None,
                mutation: ConversationMutation::Delete,
                updated_at_ms: Some(150),
            },
        )
        .unwrap();
        let (_, deleted2, _) = mutate_in_path(
            &path,
            "default",
            MutateConversationRowRequest {
                id: "c1".into(),
                provider:None,
                mutation: ConversationMutation::Delete,
                updated_at_ms: Some(160),
            },
        )
        .unwrap();
        assert!(deleted1);
        assert!(!deleted2);
    }

    #[test]
    fn native_catalog_same_id_stays_distinct_and_mutates_only_owner(){
        let tmp=tempfile::tempdir().unwrap();let path=resolve_catalog_path(tmp.path(),"default").unwrap();
        let mut a=row("same","codex",100);a.provider=Some(ProviderId::Codex);
        let mut b=row("same","claude",200);b.provider=Some(ProviderId::Claude);
        let snap=upsert_in_path(&path,"default",UpsertCatalogRowsRequest{rows:vec![a,b],..Default::default()}).unwrap();assert_eq!(snap.rows.len(),2);
        assert!(mutate_in_path(&path,"default",MutateConversationRowRequest{id:"same".into(),provider:None,mutation:ConversationMutation::Delete,updated_at_ms:None}).is_err());
        sync_mutate_row(tmp.path(),"default",ProviderId::Codex,"same".into(),ConversationMutation::Rename{title:"only Codex".into()}).unwrap();
        let snap=read_snapshot(&path,"default").unwrap();assert_eq!(snap.rows.iter().find(|r|r.provider==Some(ProviderId::Codex)).unwrap().title,"only Codex");assert_eq!(snap.rows.iter().find(|r|r.provider==Some(ProviderId::Claude)).unwrap().title,"Title same");
        sync_mutate_row(tmp.path(),"default",ProviderId::Codex,"same".into(),ConversationMutation::Delete).unwrap();assert_eq!(read_snapshot(&path,"default").unwrap().rows[0].provider,Some(ProviderId::Claude));
    }

    #[test]
    fn filters_by_agent_workspace_archived_query_and_limit() {
        let mut r_claude = row("c1", "claude", 300);
        r_claude.title = "Rust migration".into();
        let mut r_acp = row("c2", "claude", 200);
        r_acp.acp_provider = Some("gemini".into());
        r_acp.subagent_role = Some("Code Auditor".into());
        let snap = ConversationCatalogSnapshot {
            profile: "default".into(),
            updated_at_ms: 300,
            revision: 1,
            rows: vec![r_claude, r_acp],
        };

        let only_claude = filter_snapshot(snap.clone(), Some("claude"), None, false, None, 10);
        assert_eq!(only_claude.rows.len(), 1);
        assert_eq!(only_claude.rows[0].id, "c1");

        let only_gemini = filter_snapshot(snap.clone(), Some("gemini"), None, false, None, 10);
        assert_eq!(only_gemini.rows.len(), 1);
        assert_eq!(only_gemini.rows[0].id, "c2");

        let by_role = filter_snapshot(snap, None, None, false, Some("auditor"), 10);
        assert_eq!(by_role.rows.len(), 1);
        assert_eq!(by_role.rows[0].id, "c2");
    }

    #[test]
    fn rejects_path_traversal_profiles_and_invalid_ids() {
        let mut headers = HeaderMap::new();
        headers.insert(super::super::storage::ENV_HEADER, "shared:../escape".parse().unwrap());
        assert!(resolve_profile(&headers).is_err());

        headers.insert(super::super::storage::ENV_HEADER, "../escape".parse().unwrap());
        assert!(resolve_profile(&headers).is_err());

        assert!(sanitize_id("   ").is_err());
        assert!(sanitize_id(&"a".repeat(257)).is_err());
    }
}
