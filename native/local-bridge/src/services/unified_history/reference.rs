//! Read-only conversation references built from unified history or a Rust session snapshot.

use super::{
    HandoffRequest, SharedStoreState, UnifiedThread, UnifiedThreadSummary, STORE_LOCK, search,
    agent_provider, native_history_key, native_product_id, read_index, reply_err,
    resolve_conversations_root, truncate_chars,
};
use crate::session_runtime::{
    store::SessionStore,
    sync::{extract_title, history_display_text, history_messages},
    types::{ProviderId, SessionKey, SessionSnapshot},
};
use crate::services::{conversation_catalog::{self, ConversationCatalogSnapshot}, team_control};
use axum::{Extension, Json, extract::{Query, State}, http::HeaderMap, response::{IntoResponse, Response}};
use serde::Deserialize;
use serde_json::json;
use std::{collections::HashSet, io, path::Path};

#[derive(Deserialize)]
pub(super) struct ReferenceQuery {
    #[serde(default)]
    query: String,
    limit: Option<usize>,
    exclude_id: Option<String>,
    exclude_provider: Option<ProviderId>,
}

pub(super) async fn list_candidates(
    State(state): State<SharedStoreState>,
    Extension(store): Extension<SessionStore>,
    headers: HeaderMap,
    Query(query): Query<ReferenceQuery>,
) -> Response {
    let result = tokio::task::spawn_blocking(move || {
        let root = resolve_conversations_root(&state.home_dir, &headers)?;
        let profile = super::super::storage::resolve_profile(&headers)?;
        let rows = candidates(&root, &profile, &store, query, &state.home_dir)?;
        Ok(json!({ "success": true, "threads": rows }))
    }).await.unwrap_or_else(|error| Err(io::Error::other(error)));
    match result {
        Ok(value) => Json(value).into_response(),
        Err(error) => reply_err(error),
    }
}

fn candidates(
    root: &Path, profile: &str, store: &SessionStore, query: ReferenceQuery, home: &Path,
) -> io::Result<Vec<UnifiedThreadSummary>> {
    let mut rows = {
        let _guard = STORE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        read_index(root)?.threads
    };
    let seen: HashSet<_> = rows.iter().filter(|row| row.message_count > 0).map(|row| row.id.as_str()).collect();
    let missing = store.project_history_candidates(profile,
        |key| !seen.contains(native_product_id(key).as_str()), |snapshot| {
        let id = native_product_id(&snapshot.key);
        if seen.contains(id.as_str()) || !can_reference(snapshot) || !search::snapshot_public(snapshot) {
            return None;
        }
        let eligible = || snapshot.messages.iter().filter(|message| {
            !message.streaming && !message.text.trim().is_empty()
                && (message.role.eq_ignore_ascii_case("assistant") || message.role.eq_ignore_ascii_case("user"))
        });
        let preview = eligible().rev().find_map(|message| {
            history_display_text(&message.role, &message.text, false)
        })?;
        let primary_agent = snapshot_agent(snapshot);
        Some(UnifiedThreadSummary {
            id,
            native_key: Some(snapshot.key.clone()),
            title: extract_title(snapshot),
            primary_agent: primary_agent.clone(),
            workspace_uri: workspace(snapshot),
            created_at: snapshot.updated_at_ms,
            updated_at: snapshot.updated_at_ms,
            message_count: eligible().count(),
            preview: truncate_chars(&preview, 160),
            engines: vec![primary_agent],
        })
    });
    rows.extend(missing);
    let needle = query.query.trim().to_lowercase();
    rows.retain(|row| {
        let native = row.native_key.as_ref();
        if native.is_some_and(|key| key.profile != profile) {
            return false;
        }
        let id = native.map_or(row.id.as_str(), |key| key.conversation_id.as_str());
        let provider = native.map(|key| key.provider).or_else(|| agent_provider(&row.primary_agent));
        !query.exclude_id.as_deref().is_some_and(|excluded| id == excluded && provider == query.exclude_provider)
            && row.message_count > 0
            && (needle.is_empty() || [&row.title, &row.preview, &row.workspace_uri, &row.primary_agent]
                .into_iter().any(|text| text.to_lowercase().contains(&needle)))
    });
    rows.sort_unstable_by(|a, b| b.updated_at.cmp(&a.updated_at).then_with(|| a.id.cmp(&b.id)));
    let limit = query.limit.unwrap_or(40).clamp(1, 500);
    let visibility = PublicReferenceVisibility::read(home, profile)?;
    let mut visible = Vec::new();
    for row in rows {
        if !visibility.allows(row.native_key.as_ref(), &row.id, &row.workspace_uri, &row.title, &row.preview, store) {
            continue;
        }
        visible.push(row);
        if visible.len() >= limit { break; }
    }
    let visibility = PublicReferenceVisibility::read(home, profile)?;
    visible.retain(|row| visibility.allows(row.native_key.as_ref(), &row.id, &row.workspace_uri, &row.title, &row.preview, store));
    Ok(visible)
}

// Use the same public-history exclusions as ordinary search. Keep the
// visibility observations request-local, never a new catalog or owner state.
struct PublicReferenceVisibility {
    profile: String,
    catalog: Option<ConversationCatalogSnapshot>,
    hidden: HashSet<String>,
}

impl PublicReferenceVisibility {
    fn read(home: &Path, profile: &str) -> io::Result<Self> {
        Ok(Self {
            profile: profile.to_owned(),
            catalog: conversation_catalog::read_existing_snapshot(home, profile)?,
            hidden: team_control::history_hidden_native_ids(home)?,
        })
    }

    fn allows(&self, key: Option<&SessionKey>, id: &str, workspace: &str, title: &str, preview: &str, store: &SessionStore) -> bool {
        if self.hidden.contains(id) || search::dot_metadata(workspace, title, preview) { return false; }
        key.is_none_or(|key| key.profile == self.profile
            && !self.hidden.contains(&key.conversation_id)
            && !search::catalog_excluded(self.catalog.as_ref(), key)
            && store.inspect_snapshot(key, search::snapshot_public).unwrap_or(true))
    }
}

pub(super) fn verify_public_reference(home: &Path, profile: &str, thread: &UnifiedThread, store: &SessionStore) -> io::Result<()> {
    let visibility = PublicReferenceVisibility::read(home, profile)?;
    if !visibility.allows(thread.native_key.as_ref(), &thread.id, &thread.workspace_uri, &thread.title, "", store) {
        return Err(io::Error::new(io::ErrorKind::NotFound, "No readable text for this conversation"));
    }
    Ok(())
}

pub(super) fn resolve_source(
    root: &Path, store: &SessionStore, request: &HandoffRequest,
    stored: io::Result<UnifiedThread>,
) -> io::Result<UnifiedThread> {
    let previous = match stored {
        Ok(thread) if thread.messages.iter().any(|message| !message.content.trim().is_empty()) => return Ok(thread),
        Ok(thread) => Some(thread),
        Err(error) if error.kind() == io::ErrorKind::NotFound => None,
        Err(error) => return Err(error),
    };
    let key = match request.provider {
        Some(provider) => Some(native_history_key(root, provider, &request.id)?),
        None => previous.and_then(|thread| thread.native_key),
    };
    let thread = key.as_ref()
        .and_then(|key| store.inspect_snapshot(key, snapshot_thread))
        .flatten();
    thread.ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "No readable text for this conversation"))
}

fn can_reference(snapshot: &SessionSnapshot) -> bool {
    snapshot.native_ext["cloudProjectId"].is_null()
        && snapshot.native_ext["cloud_project_id"].is_null()
        && snapshot.native_ext["hideFromConversationList"] != true
}

fn snapshot_thread(snapshot: &SessionSnapshot) -> Option<UnifiedThread> {
    if !can_reference(snapshot) {
        return None;
    }
    let messages = history_messages(snapshot, 46);
    if messages.is_empty() {
        return None;
    }
    let agent = snapshot_agent(snapshot);
    Some(UnifiedThread {
        id: native_product_id(&snapshot.key),
        native_key: Some(snapshot.key.clone()),
        title: extract_title(snapshot),
        primary_agent: agent.clone(),
        workspace_uri: workspace(snapshot),
        created_at: messages.first().map_or(snapshot.updated_at_ms, |message| message.created_at),
        updated_at: snapshot.updated_at_ms,
        engine_bindings: [(agent, snapshot.key.conversation_id.clone())].into_iter().collect(),
        messages,
    })
}

fn snapshot_agent(snapshot: &SessionSnapshot) -> String {
    if snapshot.key.provider == ProviderId::Acp {
        if let Some(provider) = snapshot.native_ext["acpProvider"].as_str() {
            return format!("acp:{provider}");
        }
    }
    snapshot.key.provider.as_str().to_owned()
}

fn workspace(snapshot: &SessionSnapshot) -> String {
    snapshot.native_ext["cwd"].as_str()
        .or_else(|| snapshot.native_ext["workspaceUri"].as_str())
        .unwrap_or_default().to_owned()
}


#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::SessionKey;

    fn seed(store: &SessionStore, profile: &str, provider: ProviderId, text: &str, cloud: bool) {
        let key = SessionKey::validated(profile, provider, "shared-id").unwrap();
        let mut snapshot = SessionSnapshot::empty(key);
        snapshot.messages = serde_json::from_value(json!([
            {"id": "1", "role": "user", "text": text, "updatedAtMs": 1},
            {"id": "2", "role": "assistant", "text": "unfinished", "streaming": true, "updatedAtMs": 2},
        ])).unwrap();
        if cloud {
            snapshot.native_ext = json!({"cloudProjectId": "server-project"});
        }
        store.replace_snapshot(snapshot);
    }

    #[test]
    fn snapshots_supply_local_candidates_and_both_handoff_modes_without_writing_history() {
        let home = tempfile::tempdir().unwrap();
        let root = super::super::conversations_root(home.path(), "default");
        let store = SessionStore::new();
        for (provider, text) in [(ProviderId::Codex, "Codex text"), (ProviderId::Claude, "Claude text"),
            (ProviderId::Opencode, "OpenCode text"), (ProviderId::Dsh, "DSH text")] {
            seed(&store, "default", provider, text, false);
        }
        seed(&store, "other", ProviderId::Codex, "other profile", false);
        seed(&store, "default", ProviderId::Agy, "cloud only", true);
        let rows = candidates(&root, "default", &store, ReferenceQuery {
            query: "text".to_owned(), limit: None,
            exclude_id: Some("shared-id".to_owned()), exclude_provider: Some(ProviderId::Codex),
        }, home.path()).unwrap();
        assert_eq!(rows.len(), 3);
        for row in rows {
            let key = row.native_key.unwrap();
            assert_ne!(key.provider, ProviderId::Codex);
            assert_eq!(key.profile, "default");
            assert_eq!(row.message_count, 1);
            for mode in ["reference", "continue"] {
                let request = HandoffRequest {
                    id: key.conversation_id.clone(),
                    provider: Some(key.provider), target_agent: "codex".to_owned(),
                    mode: mode.to_owned(), max_messages: None, max_chars: None,
                };
                let thread = resolve_source(&root, &store, &request, Err(io::ErrorKind::NotFound.into())).unwrap();
                let context = super::super::build_handoff_context(&thread, &request);
                assert_eq!(thread.id, row.id);
                assert!(context.contains(&row.preview));
                assert!(!context.contains("unfinished") && !context.contains("other profile"));
            }
        }
        assert!(!root.exists());
    }
}
