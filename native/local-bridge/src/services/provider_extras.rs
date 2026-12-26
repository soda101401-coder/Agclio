//! Codex peripheral endpoints:
//! - `GET/POST /api/v2/codex/cloud/workspaces`

use super::storage::{reply_err, resolve_profile, write_json_atomic, ProfileLocks};
use axum::{
    extract::State,
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Json, Router,
};
use chrono::Utc;
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::{
    fs, io,
    path::{Path, PathBuf},
};

const MAX_WORKSPACES: usize = 256;

#[derive(Clone)]
struct ExtrasState {
    home_dir: PathBuf,
    locks: ProfileLocks,
}

impl ExtrasState {
    fn store_path(&self, profile: &str) -> PathBuf {
        self.home_dir
            .join(".agclio")
            .join("provider_extras")
            .join(format!("{profile}.json"))
    }
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(home_dir: PathBuf) -> Router<S> {
    let state = ExtrasState {
        home_dir,
        locks: ProfileLocks::new(),
    };
    Router::new()
        .route(
            "/api/v2/codex/cloud/workspaces",
            get(list_codex_cloud_workspaces).post(mutate_codex_cloud_workspaces),
        )
        .with_state(state)
}

fn now_ms() -> i64 {
    Utc::now().timestamp_millis()
}

fn invalid_input(msg: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, msg.into())
}

fn read_store(path: &Path) -> io::Result<ExtrasStore> {
    match fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes).map_err(|err| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                format!("corrupt extras store: {err}"),
            )
        }),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(ExtrasStore::default()),
        Err(err) => Err(err),
    }
}

// -----------------------------------------------------------------------------
// Persistent Store
// -----------------------------------------------------------------------------

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct ExtrasStore {
    #[serde(default)]
    workspaces: Vec<CodexCloudWorkspaceDto>,
}

// -----------------------------------------------------------------------------
// 1. Codex Cloud Workspaces (/api/v2/codex/cloud/workspaces)
// -----------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CodexCloudWorkspaceDto {
    pub id: String,
    pub label: String,
    #[serde(default)]
    pub thread_id: Option<String>,
    #[serde(default)]
    pub model_id: Option<String>,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CodexCloudWorkspaceMutationRequest {
    #[serde(default = "default_upsert_action")]
    pub action: String,
    #[serde(default)]
    pub id: Option<String>,
    #[serde(default)]
    pub label: Option<String>,
    #[serde(default)]
    pub thread_id: Option<String>,
    #[serde(default)]
    pub model_id: Option<String>,
    #[serde(default)]
    pub workspaces: Option<Vec<CodexCloudWorkspaceDto>>,
    #[serde(default)]
    pub prompt: Option<String>,
}

fn default_upsert_action() -> String {
    "upsert".to_owned()
}

fn validate_env_id(raw: &str) -> io::Result<String> {
    let clean = raw.trim();
    if clean.is_empty() || clean.starts_with('-') || clean.chars().any(char::is_whitespace) {
        return Err(invalid_input("invalid Codex cloud workspace id"));
    }
    Ok(clean.to_owned())
}

pub fn build_cloud_exec_argv(
    prompt: &str,
    env_id: Option<&str>,
    model_id: Option<&str>,
    resume_thread_id: Option<&str>,
) -> Vec<String> {
    let mut argv = vec!["codex".to_owned(), "exec".to_owned()];
    if let Some(tid) = resume_thread_id.map(str::trim).filter(|s| !s.is_empty()) {
        argv.push("resume".to_owned());
        argv.push(tid.to_owned());
    }
    argv.push("--cloud".to_owned());
    if let Some(env) = env_id
        .map(str::trim)
        .filter(|s| !s.is_empty() && !s.starts_with('-'))
    {
        argv.push("--env".to_owned());
        argv.push(env.to_owned());
    }
    if let Some(model) = model_id
        .map(str::trim)
        .filter(|s| !s.is_empty() && !s.starts_with('-'))
    {
        argv.push("--model".to_owned());
        argv.push(model.to_owned());
    }
    argv.push("--json".to_owned());
    argv.push("--".to_owned());
    argv.push(prompt.to_owned());
    argv
}

async fn list_codex_cloud_workspaces(
    State(state): State<ExtrasState>,
    headers: HeaderMap,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.read().await;
    match read_store(&state.store_path(&profile)) {
        Ok(store) => (
            StatusCode::OK,
            Json(json!({
                "success": true,
                "profile": profile,
                "workspaces": store.workspaces,
            })),
        )
            .into_response(),
        Err(err) => reply_err(err),
    }
}

async fn mutate_codex_cloud_workspaces(
    State(state): State<ExtrasState>,
    headers: HeaderMap,
    Json(req): Json<CodexCloudWorkspaceMutationRequest>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let action = req.action.trim().to_ascii_lowercase();
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;
    let path = state.store_path(&profile);
    let mut store = match read_store(&path) {
        Ok(s) => s,
        Err(err) => return reply_err(err),
    };
    let ts = now_ms();
    let mut preview_argv: Option<Vec<String>> = None;

    match action.as_str() {
        "upsert" | "create" => {
            let id = match req
                .id
                .as_deref()
                .ok_or_else(|| invalid_input("missing workspace id"))
                .and_then(validate_env_id)
            {
                Ok(id) => id,
                Err(err) => return reply_err(err),
            };
            let label = req
                .label
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or(&id)
                .to_owned();
            let entry = CodexCloudWorkspaceDto {
                id: id.clone(),
                label,
                thread_id: req
                    .thread_id
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned),
                model_id: req
                    .model_id
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned),
                updated_at_ms: ts,
            };
            store.workspaces.retain(|w| w.id != id);
            if store.workspaces.len() >= MAX_WORKSPACES {
                return reply_err(invalid_input("too many cached Codex cloud workspaces"));
            }
            if let Some(prompt) = req.prompt.as_deref().filter(|s| !s.trim().is_empty()) {
                preview_argv = Some(build_cloud_exec_argv(
                    prompt,
                    Some(&entry.id),
                    entry.model_id.as_deref(),
                    entry.thread_id.as_deref(),
                ));
            }
            store.workspaces.push(entry);
        }
        "sync" | "replace" => {
            let incoming = req.workspaces.unwrap_or_default();
            if incoming.len() > MAX_WORKSPACES {
                return reply_err(invalid_input("too many cached Codex cloud workspaces"));
            }
            let mut normalized = Vec::with_capacity(incoming.len());
            for item in incoming {
                let id = match validate_env_id(&item.id) {
                    Ok(id) => id,
                    Err(err) => return reply_err(err),
                };
                let label = if item.label.trim().is_empty() {
                    id.clone()
                } else {
                    item.label.trim().to_owned()
                };
                normalized.retain(|w: &CodexCloudWorkspaceDto| w.id != id);
                normalized.push(CodexCloudWorkspaceDto {
                    id,
                    label,
                    thread_id: item.thread_id.filter(|s| !s.trim().is_empty()),
                    model_id: item.model_id.filter(|s| !s.trim().is_empty()),
                    updated_at_ms: if item.updated_at_ms > 0 {
                        item.updated_at_ms
                    } else {
                        ts
                    },
                });
            }
            store.workspaces = normalized;
        }
        "delete" | "remove" => {
            let id = match req.id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                Some(id) => id,
                None => return reply_err(invalid_input("missing workspace id")),
            };
            store.workspaces.retain(|w| w.id != id);
        }
        "argv" => {
            let prompt = match req.prompt.as_deref().filter(|s| !s.trim().is_empty()) {
                Some(p) => p,
                None => return reply_err(invalid_input("missing prompt for argv preview")),
            };
            preview_argv = Some(build_cloud_exec_argv(
                prompt,
                req.id.as_deref(),
                req.model_id.as_deref(),
                req.thread_id.as_deref(),
            ));
        }
        _ => {
            return reply_err(invalid_input(format!(
                "unsupported workspace action: {action}"
            )))
        }
    }

    if action != "argv" {
        if let Err(err) = write_json_atomic(&path, &store) {
            return reply_err(err);
        }
    }

    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "profile": profile,
            "workspaces": store.workspaces,
            "argv": preview_argv,
        })),
    )
        .into_response()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_cloud_argv() {
        let argv = build_cloud_exec_argv("fix bug", Some("env-1"), Some("gpt-5.4"), Some("th-1"));
        assert_eq!(
            argv,
            vec![
                "codex", "exec", "resume", "th-1", "--cloud", "--env", "env-1", "--model",
                "gpt-5.4", "--json", "--", "fix bug"
            ]
        );
    }
}
