//! Platform-independent, Rust-owned conversation catalog & snapshot broadcaster.
//!
//! Layout under profile-scoped app storage (zero `libc`, zero `/proc`, async `RwLock`):
//! `<home>/agent-data/profiles/<profile>/app.sqlite3 (catalog tables)`
//!
//! Parity with Kotlin `NativeConversationCatalog.kt`, `ChatSessionStore.kt`, and
//! `ChatHistoryDrawerProjection.kt`:
//! - Merges optimistic local rows and native provider rows deterministically
//! - Promotes optimistic rows to native on native upsert or explicit `acknowledgeIds`
//! - Supports `rename`, `archive`, `setRunning`, and `delete` mutations
//! - Emits v1 `ConversationCatalogSnapshot` envelopes on `WsHub`

use super::{
    storage::{ProfileLocks, reply_err, resolve_profile},
    ws_hub::WsHub,
};
use axum::{
    extract::{DefaultBodyLimit, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use crate::session_runtime::types::ProviderId;
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::{
    collections::HashMap,
    io,
    path::PathBuf,
};

#[path = "conversation_catalog_store.rs"]
mod snapshot_store;

pub(crate) use snapshot_store::{
    begin_session_list, read_existing_snapshot, read_reconciled_snapshot, seed_session_rows, sync_mutate_row, sync_session_row, sync_native_receipt,
};
use snapshot_store::{mutate_in_path, resolve_catalog_path, upsert_in_path};
#[cfg(test)]
use snapshot_store::read_snapshot;

const MAX_QUERY_LIMIT: usize = 2_000;
const DEFAULT_QUERY_LIMIT: usize = 200;
const MAX_BODY_BYTES: usize = 8 * 1024 * 1024;

#[derive(Clone)]
struct ConversationCatalogState {
    home_dir: PathBuf,
    ws_hub: WsHub,
    locks: ProfileLocks,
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
    /// Actual task organization, independent of the provider's working directory.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub organization_project_refs: Vec<String>,
    #[serde(default)]
    pub created_at_ms: i64,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub is_running: bool,
    #[serde(default)]
    pub archived: bool,
    #[serde(default)]
    pub pinned: bool,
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

/// A native deletion acknowledged for this exact provider/id in the existing
/// profile projection. An archive, absent row or failed read is not deletion.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub(crate) struct CatalogTombstone {
    pub provider: ProviderId,
    pub id: String,
}

#[derive(Clone,Debug,Default)]
pub(crate) struct NativeDirectoryEvidence {
    pub created_at_ms:Option<i64>,
    pub updated_at_ms:Option<i64>,
    pub archived:Option<bool>,
    pub cold_at_rest:bool,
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
    #[serde(default,skip_serializing_if="Vec::is_empty")]
    pub(crate) tombstones:Vec<CatalogTombstone>,
}

impl ConversationCatalogSnapshot {
    fn empty(profile: String) -> Self {
        Self {
            profile,
            updated_at_ms: 0,
            revision: 0,
            rows: Vec::new(),
            tombstones:Vec::new(),
        }
    }

    pub(crate) fn is_deleted(&self,provider:ProviderId,id:&str)->bool{
        self.tombstones.iter().any(|entry|entry.provider==provider && entry.id==id)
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
    Pin { pinned: bool },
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

pub(super) fn routes<S: Clone + Send + Sync + 'static>(
    home_dir: PathBuf,
    ws_hub: WsHub,
) -> Router<S> {
    let state = ConversationCatalogState {
        home_dir,
        ws_hub,
        locks: ProfileLocks::new(),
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
                "{}\n{}\n{}\n{}\n{}\n{}",
                row.title,
                row.preview,
                row.subagent_role.as_deref().unwrap_or(""),
                row.primary_agent,
                row.workspace_uri,
                row.organization_project_refs.join("\n"),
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
    let organization_project = query.get("organizationProject").map(|path|
        crate::services::projects::canonical_workspace_uri(path).trim_start_matches("file://").to_owned());
    let include_archived = query
        .get("includeArchived")
        .map(|s| s.eq_ignore_ascii_case("true") || s == "1")
        .unwrap_or(false);
    let q = query.get("q").cloned();
    let limit = query
        .get("limit")
        .and_then(|s| s.parse::<usize>().ok())
        .unwrap_or(DEFAULT_QUERY_LIMIT)
        .clamp(1, MAX_QUERY_LIMIT);

    let _guard = state.locks.for_profile(&profile).read_owned().await;
    let home_dir = state.home_dir.clone();
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<ConversationCatalogSnapshot> {
        let _guard = _guard;
        let mut snapshot=read_reconciled_snapshot(&home_dir,&profile)?;
        if let Some(project) = organization_project.as_deref() {
            snapshot.rows.retain(|row| row.organization_project_refs.iter().any(|path| path == project));
        }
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
#[path = "conversation_catalog_tests.rs"]
mod tests;
