//! Cross-environment, engine-agnostic unified conversation mirror & cross-engine handoff store.
//!
//! Layout under Android app-owned persistent storage (decoupled from Linux rootfs & individual CLIs):
//! `<filesDir>/agent-data/profiles/<profile>/conversations/`
//!   - `index.json`             — compact summary index for fast list/search without launching any CLI
//!   - `threads/<key>.json`     — normalized full transcript + `engine_bindings` (engine -> native session ID)
//!
//! Each CLI retains its own native session for Prompt Caching and native tool state, while this store
//! provides a single App-owned source for offline viewing, cross-engine handoff ("continue in another
//! model/CLI"), and cross-thread context references (`@thread`).

use super::mcp_memory::{SharedStoreState, persistence_scope::shared_profile};
use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use crate::session_runtime::types::{ProviderId,SessionKey};
use sha2::{Digest,Sha256};
use std::{
    collections::{BTreeMap, HashMap},
    fs, io,
    path::{Path, PathBuf},
    sync::Mutex,
};

#[cfg(test)]
const ENV_HEADER: &str = "x-agclio-persistence-environment";
const MAX_STORED_MESSAGES: usize = 400;
const MAX_MESSAGE_CHARS: usize = 24_000;
const DEFAULT_HANDOFF_MESSAGES: usize = 12;
const DEFAULT_HANDOFF_CHARS: usize = 12_000;

static STORE_LOCK: Mutex<()> = Mutex::new(());

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct UnifiedMessage {
    pub id: String,
    pub role: String,
    pub content: String,
    #[serde(default)]
    pub agent: String,
    #[serde(default)]
    pub model: String,
    #[serde(default)]
    pub created_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct UnifiedThread {
    pub id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub native_key: Option<SessionKey>,
    pub title: String,
    pub primary_agent: String,
    #[serde(default)]
    pub workspace_uri: String,
    #[serde(default)]
    pub created_at: i64,
    #[serde(default)]
    pub updated_at: i64,
    #[serde(default)]
    pub engine_bindings: BTreeMap<String, String>,
    #[serde(default)]
    pub messages: Vec<UnifiedMessage>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct UnifiedThreadSummary {
    pub id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub native_key: Option<SessionKey>,
    pub title: String,
    pub primary_agent: String,
    #[serde(default)]
    pub workspace_uri: String,
    #[serde(default)]
    pub created_at: i64,
    #[serde(default)]
    pub updated_at: i64,
    #[serde(default)]
    pub message_count: usize,
    #[serde(default)]
    pub preview: String,
    #[serde(default)]
    pub engines: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
struct ThreadIndex {
    threads: Vec<UnifiedThreadSummary>,
}

#[derive(Debug, Deserialize)]
struct UpsertRequest {
    id: String,
    #[serde(default)]
    provider: Option<ProviderId>,
    /// One-time cold import must never overwrite a native mirror created concurrently.
    #[serde(default)]
    only_if_missing: bool,
    #[serde(default)]
    title: String,
    #[serde(default)]
    primary_agent: String,
    #[serde(default)]
    workspace_uri: String,
    #[serde(default)]
    created_at: i64,
    #[serde(default)]
    updated_at: i64,
    #[serde(default)]
    engine_bindings: BTreeMap<String, String>,
    #[serde(default)]
    messages: Vec<UnifiedMessage>,
}

#[derive(Debug, Deserialize)]
struct HandoffRequest {
    id: String,
    #[serde(default)]
    provider: Option<ProviderId>,
    #[serde(default)]
    target_agent: String,
    #[serde(default)]
    mode: String,
    #[serde(default)]
    max_messages: Option<usize>,
    #[serde(default)]
    max_chars: Option<usize>,
}

#[derive(Debug, Deserialize)]
struct DeleteRequest {
    id: String,
    #[serde(default)]
    provider: Option<ProviderId>,
}

pub(crate) fn sync_thread_snapshot(
    home_dir: &Path,
    profile: &str,
    provider: ProviderId,
    id: String,
    title: String,
    primary_agent: String,
    workspace_uri: String,
    updated_at: i64,
    messages: Vec<UnifiedMessage>,
    replace_empty_messages: bool,
) -> io::Result<UnifiedThreadSummary> {
    let candidate = profile.strip_prefix("shared:").unwrap_or(profile);
    if !shared_profile(candidate) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid shared conversations profile",
        ));
    }
    let root = home_dir
        .canonicalize()
        .unwrap_or_else(|_| home_dir.to_path_buf())
        .join("agent-data")
        .join("profiles")
        .join(candidate)
        .join("conversations");
    fs::create_dir_all(root.join("threads"))?;
    let mut engine_bindings = BTreeMap::new();
    engine_bindings.insert(primary_agent.clone(), id.clone());
    upsert_thread_in_root(
        &root,
        UpsertRequest {
            id,
            provider: Some(provider),
            only_if_missing: false,
            title,
            primary_agent,
            workspace_uri,
            created_at: 0,
            updated_at,
            engine_bindings,
            messages,
        },
        replace_empty_messages,
    )
}

pub(crate) fn delete_thread_by_id(home_dir: &Path, profile: &str, provider:ProviderId, id: &str) -> io::Result<()> {
    let candidate = profile.strip_prefix("shared:").unwrap_or(profile);
    if !shared_profile(candidate) {return Err(io::Error::new(io::ErrorKind::InvalidInput,"invalid shared conversations profile"));}
    let root=home_dir.join("agent-data").join("profiles").join(candidate).join("conversations");
    let _guard=STORE_LOCK.lock().unwrap_or_else(|e|e.into_inner());
    delete_selected_thread(&root,id,Some(provider))
}

pub(super) fn routes<S: Clone + Send + Sync + 'static>(state: SharedStoreState) -> Router<S> {
    Router::new()
        .route("/api/conversations/list", get(list_threads))
        .route("/api/conversations/get", get(get_thread))
        .route(
            "/api/conversations/upsert",
            post(upsert_thread).layer(DefaultBodyLimit::max(64 * 1024 * 1024)),
        )
        .route("/api/conversations/handoff", post(handoff_thread))
        .route("/api/conversations/delete", post(delete_thread))
        .with_state(state)
}

fn resolve_conversations_root(base: &Path, headers: &HeaderMap) -> io::Result<PathBuf> {
    let profile = super::storage::resolve_profile(headers)?;
    let root = base
        .canonicalize()
        .unwrap_or_else(|_| base.to_path_buf())
        .join("agent-data")
        .join("profiles")
        .join(profile)
        .join("conversations");
    fs::create_dir_all(root.join("threads"))?;
    Ok(root)
}

/// Deterministic, filesystem-safe key for arbitrary thread IDs (UUIDs, colons, paths, etc.).
fn thread_file_key(id: &str) -> io::Result<String> {
    let trimmed = id.trim();
    if trimmed.is_empty() || trimmed.len() > 256 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid conversation id",
        ));
    }
    // FNV-1a 64-bit hash + readable sanitized prefix so filenames are collision-resistant & safe.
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
    let safe_prefix = if prefix.is_empty() { "thread" } else { prefix.as_str() };
    Ok(format!("{safe_prefix}-{hash:016x}.json"))
}

fn write_json_atomic<T: Serialize>(path: &Path, value: &T) -> io::Result<()> {
    let bytes = serde_json::to_vec_pretty(value).map_err(io::Error::other)?;
    super::fs::atomic_save(path, &bytes)
}

fn read_index(root: &Path) -> io::Result<ThreadIndex> {
    let path = root.join("index.json");
    match fs::read(&path) {
        Ok(bytes) => serde_json::from_slice(&bytes)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(ThreadIndex::default()),
        Err(e) => Err(e),
    }
}

fn read_thread_file(root: &Path, id: &str) -> io::Result<Option<UnifiedThread>> {
    let path = root.join("threads").join(thread_file_key(id)?);
    match fs::read(&path) {
        Ok(bytes) => {
            let thread: UnifiedThread = serde_json::from_slice(&bytes)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
            if thread.id != id.trim() { return Err(io::Error::new(io::ErrorKind::InvalidData,"conversation file key mismatch")); }
            Ok(Some(thread))
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

// The physical host's root and authenticated profile select the storage volume; no UI-supplied host/path.
fn native_history_key(root:&Path, provider:ProviderId,id:&str)->io::Result<SessionKey>{
    let profile=root.parent().and_then(Path::file_name).and_then(|p|p.to_str()).ok_or_else(||io::Error::new(io::ErrorKind::InvalidInput,"missing history profile"))?;
    SessionKey::validated(profile,provider,id).map_err(|e|io::Error::new(io::ErrorKind::InvalidInput,e))
}
fn native_product_id(key:&SessionKey)->String{
    let digest=Sha256::digest(format!("{}\0{}\0{}",key.profile,key.provider.as_str(),key.conversation_id).as_bytes());
    format!("session-v2-{}",hex::encode(digest))
}
fn agent_provider(agent:&str)->Option<ProviderId>{
    if agent.starts_with("acp:"){Some(ProviderId::Acp)}else{ProviderId::parse(agent)}
}
// Only an indexed, singly bound old record proves ownership. Multi-engine product records are never
// claimed by an incoming CLI merely because the ID happens to coincide.
fn legacy_owned_thread(root:&Path,index:&ThreadIndex,key:&SessionKey)->io::Result<Option<UnifiedThread>>{
    if !index.threads.iter().any(|t|t.id==key.conversation_id && t.native_key.is_none()){return Ok(None)}
    let Some(thread)=read_thread_file(root,&key.conversation_id)? else{return Ok(None)};
    if thread.native_key.is_none() && agent_provider(&thread.primary_agent)==Some(key.provider)
        && thread.engine_bindings.len()==1 && thread.engine_bindings.iter().any(|(agent,id)|agent==&thread.primary_agent && id==&key.conversation_id){Ok(Some(thread))}else{Ok(None)}
}
fn select_thread(root:&Path,id:&str,provider:Option<ProviderId>)->io::Result<UnifiedThread>{
    let index=read_index(root)?;
    if let Some(provider)=provider{
        let key=native_history_key(root,provider,id)?;
        if let Some(thread)=read_thread_file(root,&native_product_id(&key))?{
            if thread.native_key.as_ref()==Some(&key){return Ok(thread);}
            return Err(io::Error::new(io::ErrorKind::InvalidData,"native history owner mismatch"));
        }
        return legacy_owned_thread(root,&index,&key)?.ok_or_else(||io::Error::new(io::ErrorKind::NotFound,"conversation not found"));
    }
    if index.threads.iter().any(|t|t.id==id){return read_thread_file(root,id)?.ok_or_else(||io::Error::new(io::ErrorKind::NotFound,"conversation not found"));}
    let mut matches=index.threads.iter().filter(|t|t.native_key.as_ref().is_some_and(|k|k.conversation_id==id));
    let first=matches.next().ok_or_else(||io::Error::new(io::ErrorKind::NotFound,"conversation not found"))?;
    if matches.next().is_some(){return Err(io::Error::new(io::ErrorKind::InvalidInput,"ambiguous native conversation; select its provider"));}
    let result=read_thread_file(root,&first.id)?.ok_or_else(||io::Error::new(io::ErrorKind::NotFound,"conversation not found"))?;
    if result.native_key!=first.native_key {return Err(io::Error::new(io::ErrorKind::InvalidData,"history index owner mismatch"));}
    Ok(result)
}
fn delete_selected_thread(root:&Path,id:&str,provider:Option<ProviderId>)->io::Result<()> {
    let selected=match select_thread(root,id,provider){Ok(t)=>t,Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(()),Err(e)=>return Err(e)};
    if provider.is_none() && selected.id != id.trim() { return Err(io::Error::new(io::ErrorKind::InvalidInput,"delete requires the provider or returned product identity")); }
    let path=root.join("threads").join(thread_file_key(&selected.id)?);
    match fs::remove_file(path){Ok(())=>{},Err(e) if e.kind()==io::ErrorKind::NotFound=>{},Err(e)=>return Err(e)}
    let mut index=read_index(root)?; index.threads.retain(|t|t.id!=selected.id);
    write_json_atomic(&root.join("index.json"),&index)
}

fn truncate_chars(text: &str, max_chars: usize) -> String {
    let mut out = String::new();
    for (idx, ch) in text.chars().enumerate() {
        if idx >= max_chars {
            out.push('…');
            break;
        }
        out.push(ch);
    }
    out
}

fn summarize_thread(thread: &UnifiedThread) -> UnifiedThreadSummary {
    let preview = thread
        .messages
        .iter()
        .rev()
        .find(|m| !m.content.trim().is_empty())
        .map(|m| {
            let single_line = m
                .content
                .split_whitespace()
                .collect::<Vec<_>>()
                .join(" ");
            truncate_chars(&single_line, 160)
        })
        .unwrap_or_default();

    let mut engines: Vec<String> = thread.engine_bindings.keys().cloned().collect();
    if !thread.primary_agent.is_empty() && !engines.iter().any(|e| e == &thread.primary_agent) {
        engines.insert(0, thread.primary_agent.clone());
    }

    UnifiedThreadSummary {
        id: thread.id.clone(),
        native_key: thread.native_key.clone(),
        title: thread.title.clone(),
        primary_agent: thread.primary_agent.clone(),
        workspace_uri: thread.workspace_uri.clone(),
        created_at: thread.created_at,
        updated_at: thread.updated_at,
        message_count: thread.messages.len(),
        preview,
        engines,
    }
}

fn upsert_thread_in_root(
    root: &Path, req: UpsertRequest, replace_empty_messages: bool,
) -> io::Result<UnifiedThreadSummary> {
    let _guard = STORE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let raw_id=req.id.trim().to_owned();
    let native_key=req.provider.map(|p|native_history_key(root,p,&raw_id)).transpose()?;
    let id=native_key.as_ref().map(native_product_id).unwrap_or_else(||raw_id.clone());
    let file_path=root.join("threads").join(thread_file_key(&id)?);
    let mut index=read_index(root)?;
    let legacy=native_key.as_ref().map(|k|legacy_owned_thread(root,&index,k)).transpose()?.flatten();
    let migrated_legacy_id=legacy.as_ref().map(|t|t.id.clone());
    let current=read_thread_file(root,&id)?;
    if current.as_ref().is_some_and(|t|t.native_key!=native_key){return Err(io::Error::new(io::ErrorKind::InvalidInput,"history identity belongs to another owner"));}
    if native_key.is_none()
        && !index.threads.iter().any(|t| t.id == raw_id && t.native_key.is_none())
        && index.threads.iter().any(|t| t.native_key.as_ref().is_some_and(|k|k.conversation_id==raw_id)){
        return Err(io::Error::new(io::ErrorKind::InvalidInput,"native history update requires provider"));
    }
    let existing=current.or(legacy);
    if req.only_if_missing {
        if let Some(thread) = existing.as_ref() {
            return Ok(summarize_thread(thread));
        }
    }

    let mut merged_bindings = existing
        .as_ref()
        .map(|t| t.engine_bindings.clone())
        .unwrap_or_default();
    for (k, v) in req.engine_bindings {
        let key = k.trim().to_lowercase();
        let val = v.trim().to_owned();
        if !key.is_empty() && !val.is_empty() {
            merged_bindings.insert(key, val);
        }
    }

    let created_at = match (existing.as_ref().map(|t| t.created_at), req.created_at) {
        (Some(prev), _) if prev > 0 => prev,
        (_, cur) if cur > 0 => cur,
        _ => req.updated_at,
    };
    let updated_at = req
        .updated_at
        .max(existing.as_ref().map(|t| t.updated_at).unwrap_or(0));

    let primary_agent = if !req.primary_agent.trim().is_empty() {
        req.primary_agent.trim().to_lowercase()
    } else {
        existing
            .as_ref()
            .map(|t| t.primary_agent.clone())
            .unwrap_or_default()
    };

    let title = if !req.title.trim().is_empty() {
        truncate_chars(req.title.trim(), 160)
    } else {
        existing
            .as_ref()
            .map(|t| t.title.clone())
            .unwrap_or_else(|| "New Chat".to_owned())
    };

    let workspace_uri = if !req.workspace_uri.trim().is_empty() {
        req.workspace_uri.trim().to_owned()
    } else {
        existing
            .as_ref()
            .map(|t| t.workspace_uri.clone())
            .unwrap_or_default()
    };

    let messages = if req.messages.is_empty() {
        let mut messages = existing.map(|t| t.messages).unwrap_or_default();
        if replace_empty_messages {
            // Native mirrors have exactly one verified owner; clear the complete
            // mirror on an authoritative empty replacement (including ACP aliases).
            if native_key.is_some() { messages.clear(); }
            else { messages.retain(|message| message.agent != primary_agent); }
        }
        messages
    } else {
        let skip = req.messages.len().saturating_sub(MAX_STORED_MESSAGES);
        req.messages
            .into_iter()
            .skip(skip)
            .map(|mut m| {
                m.content = truncate_chars(&m.content, MAX_MESSAGE_CHARS);
                m.role = m.role.trim().to_lowercase();
                m.agent = m.agent.trim().to_lowercase();
                m
            })
            .collect()
    };

    let thread = UnifiedThread {
        id: id.clone(),
        native_key,
        title,
        primary_agent,
        workspace_uri,
        created_at,
        updated_at,
        engine_bindings: merged_bindings,
        messages,
    };
    write_json_atomic(&file_path, &thread)?;

    let summary = summarize_thread(&thread);
    // The old thread bytes remain intact for rollback; product records with independent bindings stay indexed.
    index.threads.retain(|t| t.id!=id && migrated_legacy_id.as_ref()!=Some(&t.id));
    index.threads.push(summary.clone());
    index
        .threads
        .sort_by(|a, b| b.updated_at.cmp(&a.updated_at).then_with(|| a.id.cmp(&b.id)));
    write_json_atomic(&root.join("index.json"), &index)?;

    Ok(summary)
}

fn build_handoff_context(thread: &UnifiedThread, req: &HandoffRequest) -> String {
    let max_messages = req
        .max_messages
        .unwrap_or(DEFAULT_HANDOFF_MESSAGES)
        .clamp(2, 40);
    let max_chars = req
        .max_chars
        .unwrap_or(DEFAULT_HANDOFF_CHARS)
        .clamp(1_000, 32_000);
    let is_reference = req.mode.trim().eq_ignore_ascii_case("reference");

    let mut out = String::new();
    if is_reference {
        out.push_str(&format!(
            "[Referenced Agclio conversation: \"{}\" (id: {}, source agent: {})]\n",
            thread.title, thread.id, thread.primary_agent
        ));
    } else {
        let target = if req.target_agent.trim().is_empty() {
            "current agent"
        } else {
            req.target_agent.trim()
        };
        out.push_str(&format!(
            "[Agclio cross-engine conversation handoff from {} to {}: \"{}\"]\n",
            thread.primary_agent, target, thread.title
        ));
        out.push_str(
            "Continue this conversation naturally from the prior context below without asking the user to repeat themselves.\n",
        );
    }
    if !thread.workspace_uri.is_empty() {
        out.push_str(&format!("Workspace: {}\n", thread.workspace_uri));
    }

    let total = thread.messages.len();
    let start = total.saturating_sub(max_messages);
    if start > 0 {
        out.push_str(&format!(
            "\nEarlier turns omitted: {} message(s). Key earlier user topics:\n",
            start
        ));
        for m in thread
            .messages
            .iter()
            .take(start)
            .filter(|m| m.role == "user" && !m.content.trim().is_empty())
            .take(6)
        {
            let line = m.content.split_whitespace().collect::<Vec<_>>().join(" ");
            out.push_str(&format!("- {}\n", truncate_chars(&line, 120)));
        }
    }

    out.push_str("\nRecent conversation transcript:\n");
    let per_msg_budget = (max_chars / max_messages.max(1)).clamp(300, 2_000);
    for m in thread.messages.iter().skip(start) {
        if out.len() >= max_chars {
            break;
        }
        let speaker = if m.role == "assistant" && !m.agent.is_empty() {
            format!("assistant({})", m.agent)
        } else {
            m.role.clone()
        };
        let snippet = truncate_chars(m.content.trim(), per_msg_budget);
        if snippet.is_empty() {
            continue;
        }
        out.push_str(&format!("\n### {speaker}\n{snippet}\n"));
    }

    truncate_chars(&out, max_chars)
}

fn reply_err(err: io::Error) -> Response {
    let status = match err.kind() {
        io::ErrorKind::InvalidInput => StatusCode::BAD_REQUEST,
        io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
        _ => StatusCode::INTERNAL_SERVER_ERROR,
    };
    (status, Json(json!({ "success": false, "error": err.to_string() }))).into_response()
}

async fn list_threads(
    State(state): State<SharedStoreState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<Value> {
        let root = resolve_conversations_root(&state.home_dir, &headers)?;
        let _guard = STORE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let index = read_index(&root)?;
        let q = query
            .get("query")
            .map(|s| s.trim().to_lowercase())
            .unwrap_or_default();
        let agent_filter = query
            .get("agent")
            .map(|s| s.trim().to_lowercase())
            .unwrap_or_default();
        let workspace_filter = query
            .get("workspace")
            .map(|s| s.trim().to_lowercase())
            .unwrap_or_default();
        let limit = query
            .get("limit")
            .and_then(|s| s.parse::<usize>().ok())
            .unwrap_or(100)
            .clamp(1, 500);

        let filtered: Vec<UnifiedThreadSummary> = index
            .threads
            .into_iter()
            .filter(|t| {
                if !agent_filter.is_empty()
                    && t.primary_agent.to_lowercase() != agent_filter
                    && !t.engines.iter().any(|e| e.to_lowercase() == agent_filter)
                {
                    return false;
                }
                if !workspace_filter.is_empty()
                    && t.workspace_uri.to_lowercase() != workspace_filter
                {
                    return false;
                }
                if q.is_empty() {
                    return true;
                }
                let hay = format!(
                    "{}\n{}\n{}\n{}",
                    t.title, t.preview, t.primary_agent, t.workspace_uri
                )
                .to_lowercase();
                hay.contains(&q)
            })
            .take(limit)
            .collect();

        Ok(json!({ "success": true, "threads": filtered }))
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(val) => (StatusCode::OK, Json(val)).into_response(),
        Err(err) => reply_err(err),
    }
}

async fn get_thread(
    State(state): State<SharedStoreState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<Value> {
        let id = query
            .get("id")
            .map(|s| s.trim().to_owned())
            .filter(|s| !s.is_empty())
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "id is required"))?;
        let root = resolve_conversations_root(&state.home_dir, &headers)?;
        let _guard = STORE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let provider=query.get("provider").map(|raw|ProviderId::parse(raw).ok_or_else(||io::Error::new(io::ErrorKind::InvalidInput,"invalid provider"))).transpose()?;
        let thread=select_thread(&root,&id,provider)?;
        Ok(json!({ "success": true, "thread": thread }))
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(val) => (StatusCode::OK, Json(val)).into_response(),
        Err(err) => reply_err(err),
    }
}

async fn upsert_thread(
    State(state): State<SharedStoreState>,
    headers: HeaderMap,
    Json(req): Json<UpsertRequest>,
) -> Response {
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<Value> {
        let root = resolve_conversations_root(&state.home_dir, &headers)?;
        let summary = upsert_thread_in_root(&root, req, false)?;
        Ok(json!({ "success": true, "summary": summary }))
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(val) => (StatusCode::OK, Json(val)).into_response(),
        Err(err) => reply_err(err),
    }
}

async fn handoff_thread(
    State(state): State<SharedStoreState>,
    headers: HeaderMap,
    Json(req): Json<HandoffRequest>,
) -> Response {
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<Value> {
        let root = resolve_conversations_root(&state.home_dir, &headers)?;
        let _guard = STORE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let thread=select_thread(&root,&req.id,req.provider)?;
        let context = build_handoff_context(&thread, &req);
        Ok(json!({
            "success": true,
            "thread_id": thread.id,
            "title": thread.title,
            "source_agent": thread.primary_agent,
            "native_id": req.provider.map(|_|req.id.trim()),
            "native_provider": req.provider,
            "context": context,
        }))
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(val) => (StatusCode::OK, Json(val)).into_response(),
        Err(err) => reply_err(err),
    }
}

async fn delete_thread(
    State(state): State<SharedStoreState>,
    headers: HeaderMap,
    Json(req): Json<DeleteRequest>,
) -> Response {
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<Value> {
        let root = resolve_conversations_root(&state.home_dir, &headers)?;
        let _guard = STORE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        delete_selected_thread(&root,&req.id,req.provider)?;
        Ok(json!({ "success": true }))
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(val) => (StatusCode::OK, Json(val)).into_response(),
        Err(err) => reply_err(err),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cold_import_does_not_replace_a_native_mirror() {
        let tmp = tempfile::tempdir().unwrap();
        let mut headers = HeaderMap::new();
        headers.insert(ENV_HEADER, "shared:default".parse().unwrap());
        let root = resolve_conversations_root(tmp.path(), &headers).unwrap();
        let message = UnifiedMessage {
            id: "native".into(), role: "user".into(), content: "native truth".into(),
            agent: "codex".into(), model: "".into(), created_at: 1,
        };
        sync_thread_snapshot(tmp.path(), "default", ProviderId::Codex, "chat".into(), "native".into(), "codex".into(),
            "".into(), 10, vec![message], false).unwrap();
        let import: UpsertRequest = serde_json::from_value(json!({
            "id": "chat", "provider":"codex", "only_if_missing": true, "title": "stale UI",
            "updated_at": 100, "primary_agent": "claude",
            "messages": [{"id":"old", "role":"assistant", "content":"stale UI"}],
        })).unwrap();
        let summary = upsert_thread_in_root(&root, import, false).unwrap();
        assert_eq!(summary.title, "native");
        assert_eq!(summary.updated_at, 10);
        let stored=select_thread(&root,"chat",Some(ProviderId::Codex)).unwrap();
        assert_eq!(stored.messages[0].content, "native truth");
        assert_eq!(stored.primary_agent, "codex");
        let fresh: UpsertRequest = serde_json::from_value(json!({
            "id": "cold", "only_if_missing": true, "title": "old imported row",
            "messages": [{"id":"old", "role":"user", "content":"cold history"}],
        })).unwrap();
        assert_eq!(upsert_thread_in_root(&root, fresh, false).unwrap().message_count, 1);
    }

    #[test]
    fn upserts_merges_engine_bindings_and_builds_cross_engine_handoff() {
        let tmp = tempfile::tempdir().unwrap();
        let mut headers = HeaderMap::new();
        headers.insert(ENV_HEADER, "shared:default".parse().unwrap());
        let root = resolve_conversations_root(tmp.path(), &headers).unwrap();

        let summary = upsert_thread_in_root(
            &root,
            UpsertRequest {
                id: "chat-1".into(),
                provider:None,
                only_if_missing: false,
                title: "Refactor memory layer".into(),
                primary_agent: "claude".into(),
                workspace_uri: "/projects/Agclio".into(),
                created_at: 100,
                updated_at: 200,
                engine_bindings: BTreeMap::from([("claude".into(), "claude-sess-1".into())]),
                messages: vec![
                    UnifiedMessage {
                        id: "m1".into(),
                        role: "user".into(),
                        content: "Let's decouple memory storage from Linux rootfs.".into(),
                        agent: "claude".into(),
                        model: "claude-sonnet".into(),
                        created_at: 100,
                    },
                    UnifiedMessage {
                        id: "m2".into(),
                        role: "assistant".into(),
                        content: "Done: moved to agent-data/profiles/default/memory.".into(),
                        agent: "claude".into(),
                        model: "claude-sonnet".into(),
                        created_at: 200,
                    },
                ],
            },
            false,
        )
        .unwrap();
        assert_eq!(summary.message_count, 2);
        assert_eq!(summary.engines, vec!["claude"]);

        // Second upsert from Codex preserves Claude's binding while adding Codex's binding
        let updated = upsert_thread_in_root(
            &root,
            UpsertRequest {
                id: "chat-1".into(),
                provider:None,
                only_if_missing: false,
                title: "".into(),
                primary_agent: "codex".into(),
                workspace_uri: "".into(),
                created_at: 0,
                updated_at: 300,
                engine_bindings: BTreeMap::from([("codex".into(), "codex-thread-9".into())]),
                messages: vec![],
            },
            false,
        )
        .unwrap();
        assert_eq!(updated.engines, vec!["claude", "codex"]);

        let loaded = read_thread_file(&root, "chat-1").unwrap().unwrap();
        assert_eq!(loaded.engine_bindings.get("claude").map(String::as_str), Some("claude-sess-1"));
        assert_eq!(loaded.engine_bindings.get("codex").map(String::as_str), Some("codex-thread-9"));

        let handoff = build_handoff_context(
            &loaded,
            &HandoffRequest {
                id: "chat-1".into(),
                provider:None,
                target_agent: "opencode".into(),
                mode: "continue".into(),
                max_messages: Some(10),
                max_chars: Some(4000),
            },
        );
        assert!(handoff.contains("cross-engine conversation handoff"));
        assert!(handoff.contains("Refactor memory layer"));
        assert!(handoff.contains("decouple memory storage"));

        let reference = build_handoff_context(
            &loaded,
            &HandoffRequest {
                id: "chat-1".into(),
                provider:None,
                target_agent: "".into(),
                mode: "reference".into(),
                max_messages: Some(10),
                max_chars: Some(4000),
            },
        );
        assert!(reference.contains("Referenced Agclio conversation"));
    }

    #[test]
    fn native_history_identity_does_not_merge_same_ids_and_keeps_legacy_product_group() {
        let home=tempfile::tempdir().unwrap(); let remote=tempfile::tempdir().unwrap();
        let root=home.path().join("agent-data/profiles/default/conversations");fs::create_dir_all(root.join("threads")).unwrap();
        let old:UpsertRequest=serde_json::from_value(json!({"id":"same","title":"product","primary_agent":"claude","engine_bindings":{"claude":"c","codex":"x"},"messages":[{"id":"old","role":"user","content":"independent product context"}]})).unwrap();
        upsert_thread_in_root(&root,old,false).unwrap();
        for (path,profile,provider,text) in [(home.path(),"default",ProviderId::Codex,"codex"),(home.path(),"default",ProviderId::Claude,"claude"),(home.path(),"other",ProviderId::Codex,"other"),(remote.path(),"default",ProviderId::Codex,"remote")]{
            sync_thread_snapshot(path,profile,provider,"same".into(),text.into(),provider.as_str().into(),String::new(),10,vec![UnifiedMessage{id:"m".into(),role:"user".into(),content:text.into(),agent:provider.as_str().into(),model:String::new(),created_at:1}],false).unwrap();
        }
        let codex=select_thread(&root,"same",Some(ProviderId::Codex)).unwrap();
        let claude=select_thread(&root,"same",Some(ProviderId::Claude)).unwrap();
        assert_ne!(codex.id,claude.id);assert_eq!(codex.messages[0].content,"codex");assert_eq!(claude.messages[0].content,"claude");
        assert_eq!(select_thread(&root,"same",None).unwrap().messages[0].content,"independent product context");
        assert_eq!(select_thread(&home.path().join("agent-data/profiles/other/conversations"),"same",Some(ProviderId::Codex)).unwrap().messages[0].content,"other");
        assert_eq!(select_thread(&remote.path().join("agent-data/profiles/default/conversations"),"same",Some(ProviderId::Codex)).unwrap().messages[0].content,"remote");
        delete_thread_by_id(home.path(),"default",ProviderId::Codex,"same").unwrap();
        assert!(select_thread(&root,"same",Some(ProviderId::Codex)).is_err());
        assert_eq!(select_thread(&root,"same",Some(ProviderId::Claude)).unwrap().messages[0].content,"claude");
        let old:UpsertRequest=serde_json::from_value(json!({"id":"migration","primary_agent":"codex","engine_bindings":{"codex":"migration"},"title":"old native"})).unwrap();
        upsert_thread_in_root(&root,old,false).unwrap(); let path=root.join("threads").join(thread_file_key("migration").unwrap());let original=fs::read(&path).unwrap();
        for _ in 0..2{sync_thread_snapshot(home.path(),"default",ProviderId::Codex,"migration".into(),String::new(),"codex".into(),String::new(),20,vec![],false).unwrap();}
        assert_eq!(fs::read(&path).unwrap(),original);assert_eq!(select_thread(&root,"migration",Some(ProviderId::Codex)).unwrap().title,"old native");
        let stale:UpsertRequest=serde_json::from_value(json!({"id":"migration","title":"stale ambiguous writer"})).unwrap();
        assert!(upsert_thread_in_root(&root,stale,false).is_err());
        assert_eq!(fs::read(&path).unwrap(),original);
        assert_eq!(read_index(&root).unwrap().threads.iter().filter(|t|t.id=="migration").count(),0);
    }

    #[test]
    fn rejects_invalid_profile_and_empty_id() {
        let tmp = tempfile::tempdir().unwrap();
        let mut headers = HeaderMap::new();
        headers.insert(ENV_HEADER, "shared:../escape".parse().unwrap());
        assert!(resolve_conversations_root(tmp.path(), &headers).is_err());
        assert!(thread_file_key("   ").is_err());
    }

    #[test]
    fn native_authoritative_empty_clears_only_exact_acp_history() {
        let home=tempfile::tempdir().unwrap();
        let root=home.path().join("agent-data/profiles/default/conversations");
        let message=UnifiedMessage{id:"m".into(),role:"assistant".into(),content:"old turn".into(),agent:"gemini".into(),model:String::new(),created_at:1};
        sync_thread_snapshot(home.path(),"default",ProviderId::Acp,"same".into(),"ACP".into(),"acp:gemini".into(),String::new(),10,vec![message.clone()],false).unwrap();
        sync_thread_snapshot(home.path(),"default",ProviderId::Codex,"same".into(),"Codex".into(),"codex".into(),String::new(),10,vec![message],false).unwrap();
        sync_thread_snapshot(home.path(),"default",ProviderId::Acp,"same".into(),String::new(),"acp:gemini".into(),String::new(),20,vec![],true).unwrap();
        assert!(select_thread(&root,"same",Some(ProviderId::Acp)).unwrap().messages.is_empty());
        assert_eq!(select_thread(&root,"same",Some(ProviderId::Codex)).unwrap().messages.len(),1);
    }

    #[tokio::test]
    async fn runtime_history_http_never_crosses_provider_or_profile() {
        use crate::session_runtime::{sync::SessionSync, types::{ProviderId, SessionKey, SessionSnapshot}};
        let home=tempfile::tempdir().unwrap();
        let sync=SessionSync::new(home.path().to_owned());
        for (profile, provider, text, tokens) in [("default",ProviderId::Codex,"codex only",11), ("default",ProviderId::Claude,"claude only",22), ("other",ProviderId::Codex,"other only",33)] {
            let mut snap=SessionSnapshot::empty(SessionKey::validated(profile,provider,"same-id").unwrap());
            snap.messages=serde_json::from_value(json!([{"id":"msg","role":"user","text":text,"updatedAtMs":1}])).unwrap();
            snap.updated_at_ms=1; snap.usage.input_tokens=tokens; snap.usage.total_tokens=tokens;
            sync.sync_snapshot(&snap,false);
        }
        let ws=super::super::ws_hub::WsHub::new();
        let app:axum::Router=routes::<()>(SharedStoreState {home_dir:home.path().to_owned(),memory_namespace:None})
            .merge(super::super::conversation_catalog::routes(home.path().to_owned(),ws.clone()))
            .merge(super::super::usage_ledger::routes(home.path().to_owned(),ws));
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base=format!("http://{}",listener.local_addr().unwrap());
        let server=tokio::spawn(async move {axum::serve(listener,app).await.unwrap();});
        let client=reqwest::Client::new();
        for (profile,provider,expected,tokens) in [("default","codex","codex only",11u64), ("default","claude","claude only",22u64), ("other","codex","other only",33u64)] {
            let history:Value=client.get(format!("{base}/api/conversations/get?id=same-id&provider={provider}")).header(ENV_HEADER,profile).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
            assert_eq!(history["thread"]["messages"][0]["content"],expected);
            let receipt:Value=client.post(format!("{base}/api/conversations/handoff")).header(ENV_HEADER,profile).json(&json!({"id":"same-id","provider":provider,"mode":"continue"})).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
            assert!(receipt["context"].as_str().unwrap().contains(expected));
            let usage:Value=client.get(format!("{base}/api/usage/get?conversationId=same-id&provider={provider}")).header(ENV_HEADER,profile).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
            assert_eq!(usage["summary"]["totalInputTokens"],tokens);
        }
        let ambiguous=client.get(format!("{base}/api/conversations/get?id=same-id")).send().await.unwrap();
        assert!(!ambiguous.status().is_success());
        let catalog:Value=client.get(format!("{base}/api/catalog/conversations")).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
        assert_eq!(catalog["snapshot"]["rows"].as_array().unwrap().len(),2);
        server.abort();
    }
}
