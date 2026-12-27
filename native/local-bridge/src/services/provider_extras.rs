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

const CODEX_CLOUD_ORIGIN: &str = "https://codex-cloud-backend.chatgpt.com";
const DEFAULT_CLOUD_ENV_ID: &str = "asenvcfg_base";

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RemoteCloudEnvEntry {
    id: String,
    #[serde(default)]
    name: String,
    #[serde(default)]
    status: String,
    #[serde(default)]
    latest_ready_version_id: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RemoteCloudEnvPage {
    #[serde(default)]
    data: Vec<RemoteCloudEnvEntry>,
    #[serde(default)]
    next_cursor: Option<String>,
}

fn read_codex_chatgpt_credentials(home_dir: &Path, profile: &str) -> Option<(String, Option<String>)> {
    let mut candidates = Vec::new();
    if let Ok(files_dir) = std::env::var("AGCLIO_FILES_DIR") {
        let trimmed = files_dir.trim();
        if !trimmed.is_empty() {
            candidates.push(
                PathBuf::from(trimmed)
                    .join("agent-data")
                    .join("profiles")
                    .join(profile)
                    .join("codex")
                    .join("auth.json"),
            );
        }
    }
    candidates.push(
        home_dir
            .join("agent-data")
            .join("profiles")
            .join(profile)
            .join("codex")
            .join("auth.json"),
    );
    candidates.push(home_dir.join(".codex").join("auth.json"));
    for path in candidates {
        let Ok(raw) = fs::read_to_string(&path) else {
            continue;
        };
        let Ok(val) = serde_json::from_str::<serde_json::Value>(&raw) else {
            continue;
        };
        let access_token = val["tokens"]["access_token"]
            .as_str()
            .or_else(|| val["access_token"].as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        if let Some(token) = access_token {
            let account_id = val["tokens"]["account_id"]
                .as_str()
                .or_else(|| val["account_id"].as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            return Some((token, account_id));
        }
    }
    None
}

fn parse_remote_cloud_env_page(body: &str, ts: i64) -> Option<(Vec<CodexCloudWorkspaceDto>, Option<String>)> {
    let page: RemoteCloudEnvPage = serde_json::from_str(body).ok()?;
    let mut out = Vec::new();
    for entry in page.data {
        let id = entry.id.trim();
        if id.is_empty() || id == DEFAULT_CLOUD_ENV_ID {
            continue;
        }
        if matches!(entry.status.as_str(), "draft" | "archived") {
            continue;
        }
        let has_ready_version = entry
            .latest_ready_version_id
            .as_deref()
            .is_some_and(|v| !v.trim().is_empty());
        if !has_ready_version {
            continue;
        }
        let label = entry.name.trim();
        out.push(CodexCloudWorkspaceDto {
            id: id.to_owned(),
            label: if label.is_empty() { id.to_owned() } else { label.to_owned() },
            thread_id: None,
            model_id: None,
            updated_at_ms: ts,
        });
    }
    Some((out, page.next_cursor.filter(|c| !c.trim().is_empty())))
}

fn merge_codex_cloud_workspaces(
    saved: Vec<CodexCloudWorkspaceDto>,
    discovered: Vec<CodexCloudWorkspaceDto>,
) -> Vec<CodexCloudWorkspaceDto> {
    let mut merged = Vec::with_capacity(saved.len() + discovered.len());
    let mut seen = std::collections::HashSet::with_capacity(saved.len() + discovered.len());
    for row in saved {
        if seen.insert(row.id.clone()) {
            merged.push(row);
        }
    }
    for row in discovered {
        if seen.insert(row.id.clone()) {
            merged.push(row);
        }
    }
    merged
}

async fn fetch_remote_codex_cloud_environments(
    home_dir: &Path,
    profile: &str,
) -> Vec<CodexCloudWorkspaceDto> {
    let Some((token, account_id)) = read_codex_chatgpt_credentials(home_dir, profile) else {
        return Vec::new();
    };
    let Ok(client) = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(6))
        .redirect(reqwest::redirect::Policy::none())
        .build()
    else {
        return Vec::new();
    };
    let ts = now_ms();
    let mut discovered = Vec::new();
    for scope in ["user", "workspace"] {
        let mut cursor: Option<String> = None;
        let mut seen_cursors = std::collections::HashSet::new();
        for _ in 0..4 {
            let mut req = client
                .get(format!("{CODEX_CLOUD_ORIGIN}/v2/environment-configs"))
                .query(&[("scope", scope), ("limit", "100"), ("omitDraft", "true")])
                .bearer_auth(&token)
                .header("x-openai-product-sku", "codex");
            if let Some(acct) = account_id.as_deref() {
                req = req.header("chatgpt-account-id", acct);
            }
            if let Some(c) = cursor.as_deref() {
                req = req.query(&[("cursor", c)]);
            }
            let Ok(resp) = req.send().await else {
                break;
            };
            if !resp.status().is_success() {
                break;
            }
            let Ok(body) = resp.text().await else {
                break;
            };
            let Some((rows, next)) = parse_remote_cloud_env_page(&body, ts) else {
                break;
            };
            discovered.extend(rows);
            match next {
                Some(next_c) if seen_cursors.insert(next_c.clone()) => cursor = Some(next_c),
                _ => break,
            }
        }
    }
    discovered
}

async fn list_codex_cloud_workspaces(
    State(state): State<ExtrasState>,
    headers: HeaderMap,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let saved = {
        let lock = state.locks.for_profile(&profile);
        let _guard = lock.read().await;
        match read_store(&state.store_path(&profile)) {
            Ok(store) => store.workspaces,
            Err(err) => return reply_err(err),
        }
    };
    let discovered = fetch_remote_codex_cloud_environments(&state.home_dir, &profile).await;
    let workspaces = merge_codex_cloud_workspaces(saved, discovered);
    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "profile": profile,
            "workspaces": workspaces,
        })),
    )
        .into_response()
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

    #[test]
    fn parses_and_merges_remote_codex_cloud_environments() {
        let raw = r#"{
            "data": [
                {"id":"asenvcfg_base","name":"Default","status":"ready","latestReadyVersionId":"v1"},
                {"id":"asenvcfg_personal","name":"Personal Rust","status":"ready","latestReadyVersionId":"v2"},
                {"id":"asenvcfg_draft","name":"Draft","status":"draft","latestReadyVersionId":"v1"},
                {"id":"asenvcfg_archived","name":"Archived","status":"archived","latestReadyVersionId":"v1"},
                {"id":"asenvcfg_unready","name":"Unready","status":"ready"}
            ],
            "nextCursor": "next-1"
        }"#;
        let (rows, next) = parse_remote_cloud_env_page(raw, 100).unwrap();
        assert_eq!(next.as_deref(), Some("next-1"));
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].id, "asenvcfg_personal");
        assert_eq!(rows[0].label, "Personal Rust");

        let saved = vec![CodexCloudWorkspaceDto {
            id: "asenvcfg_personal".into(),
            label: "My Custom Label".into(),
            thread_id: None,
            model_id: None,
            updated_at_ms: 200,
        }];
        let merged = merge_codex_cloud_workspaces(saved, rows);
        assert_eq!(merged.len(), 1);
        assert_eq!(merged[0].label, "My Custom Label");
    }
}
