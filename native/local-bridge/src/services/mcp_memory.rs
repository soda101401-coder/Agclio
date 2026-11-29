use axum::{
    extract::{Path as AxumPath, Query, State},
    http::{Method, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    fs,
    path::{Path, PathBuf},
    time::UNIX_EPOCH,
};

#[derive(Clone)]
pub struct SharedStoreState {
    pub home_dir: PathBuf,
}

impl SharedStoreState {
    fn mcp_config_path(&self) -> PathBuf {
        self.home_dir.join(".gemini").join("antigravity").join("mcp_config.json")
    }

    fn memory_root(&self) -> PathBuf {
        self.home_dir.join(".antigem").join("memory")
    }

    fn checkpoints_root(&self) -> PathBuf {
        self.home_dir.join(".antigem").join("checkpoints")
    }

    fn skills_root(&self) -> PathBuf {
        self.home_dir.join(".antigem").join("skills")
    }
}

// ============================================================================
// MCP Config (/api/mcp/config)
// ============================================================================

pub async fn mcp_config(
    State(state): State<SharedStoreState>,
    method: Method,
    body: Option<Json<Value>>,
) -> Response {
    let path = state.mcp_config_path();
    if method == Method::GET {
        let cfg = fs::read_to_string(&path)
            .ok()
            .and_then(|s| serde_json::from_str::<Value>(&s).ok())
            .unwrap_or_else(|| json!({"mcpServers": {}}));
        return Json(json!({"success": true, "config": cfg})).into_response();
    }
    let Some(Json(val)) = body else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "missing JSON body"})),
        )
            .into_response();
    };
    let to_save = val.get("config").cloned().unwrap_or(val);
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    match serde_json::to_string_pretty(&to_save)
        .map_err(|e| e.to_string())
        .and_then(|s| fs::write(&path, s).map_err(|e| e.to_string()))
    {
        Ok(()) => Json(json!({"success": true, "config": to_save})).into_response(),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e})),
        )
            .into_response(),
    }
}

// ============================================================================
// Memory (/api/memory/*) — reuses ~/.antigem/memory/{global,projects,history}
// ============================================================================

#[derive(Serialize, Deserialize, Clone)]
struct MemoryItem {
    id: String,
    file: String,
    scope: String,
    mode: String,
    description: String,
    text: String,
    updated_at: i64,
}

fn collect_memories(root: &Path) -> Vec<MemoryItem> {
    let mut items = Vec::new();
    let global_dir = root.join("global");
    if let Ok(entries) = fs::read_dir(&global_dir) {
        for e in entries.flatten() {
            let p = e.path();
            if p.extension().and_then(|s| s.to_str()) == Some("md") {
                if let Ok(text) = fs::read_to_string(&p) {
                    let name = e.file_name().to_string_lossy().into_owned();
                    let updated = fs::metadata(&p)
                        .and_then(|m| m.modified())
                        .ok()
                        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                        .map(|d| d.as_secs() as i64)
                        .unwrap_or(0);
                    items.push(MemoryItem {
                        id: format!("global/{name}"),
                        file: name,
                        scope: "global".to_owned(),
                        mode: "passive".to_owned(),
                        description: String::new(),
                        text,
                        updated_at: updated,
                    });
                }
            }
        }
    }
    items
}

pub async fn memory_dispatch(
    State(state): State<SharedStoreState>,
    method: Method,
    AxumPath(route): AxumPath<String>,
    Query(params): Query<std::collections::HashMap<String, String>>,
    body: Option<Json<Value>>,
) -> Response {
    let root = state.memory_root();
    let route = route.trim_matches('/');
    match (method.as_str(), route) {
        ("GET", "list") => {
            let memories = collect_memories(&root);
            Json(json!({
                "success": true,
                "memories": memories,
                "root": root.to_string_lossy(),
            }))
            .into_response()
        }
        ("POST", "save") => {
            let Some(Json(v)) = body else {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(json!({"success": false, "error": "missing body"})),
                )
                    .into_response();
            };
            let file = v
                .get("file")
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim()
                .to_owned();
            let text = v.get("text").and_then(Value::as_str).unwrap_or("");
            if file.is_empty() || file.contains('/') || file.contains("..") {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(json!({"success": false, "error": "invalid memory filename"})),
                )
                    .into_response();
            }
            let dir = root.join("global");
            let _ = fs::create_dir_all(&dir);
            let target = dir.join(&file);
            match fs::write(&target, text) {
                Ok(()) => Json(json!({
                    "success": true,
                    "memory": {
                        "id": format!("global/{file}"),
                        "file": file,
                        "scope": "global",
                        "text": text,
                    }
                }))
                .into_response(),
                Err(e) => (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    Json(json!({"success": false, "error": e.to_string()})),
                )
                    .into_response(),
            }
        }
        ("POST", "delete") => {
            let id = body
                .as_ref()
                .and_then(|Json(v)| v.get("id").and_then(Value::as_str))
                .unwrap_or("");
            if id.is_empty() || id.contains("..") || id.starts_with('/') {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(json!({"success": false, "error": "invalid memory id"})),
                )
                    .into_response();
            }
            let _ = fs::remove_file(root.join(id));
            Json(json!({"success": true})).into_response()
        }
        ("GET", "search") => {
            let q = params.get("q").map(String::as_str).unwrap_or("").to_ascii_lowercase();
            let matches: Vec<MemoryItem> = collect_memories(&root)
                .into_iter()
                .filter(|m| {
                    q.is_empty()
                        || m.file.to_ascii_lowercase().contains(&q)
                        || m.text.to_ascii_lowercase().contains(&q)
                })
                .collect();
            Json(json!({"success": true, "memories": matches, "history": []})).into_response()
        }
        ("POST", "context") => Json(json!({
            "success": true,
            "text": "",
            "always": [],
            "listed": [],
            "more": 0,
            "root": root.to_string_lossy(),
        }))
        .into_response(),
        ("POST", "sync") => Json(json!({
            "success": true,
            "applied": [],
            "history_file": "",
        }))
        .into_response(),
        ("GET", "applied") => Json(json!({"success": true, "applied": Value::Null})).into_response(),
        ("POST", "undo") => Json(json!({"success": true, "applied": Value::Null})).into_response(),
        ("GET", "history/list") => Json(json!({"success": true, "chats": []})).into_response(),
        ("GET", "history/get") => {
            Json(json!({"success": true, "chat": Value::Null, "text": ""})).into_response()
        }
        ("POST", "history/save") => Json(json!({"success": true, "chat": Value::Null})).into_response(),
        ("POST", "history/delete") => Json(json!({"success": true})).into_response(),
        ("POST", "history/clear") => Json(json!({"success": true, "removed": 0})).into_response(),
        _ => (
            StatusCode::NOT_FOUND,
            Json(json!({"success": false, "error": format!("unknown memory call: {route}")})),
        )
            .into_response(),
    }
}

// ============================================================================
// Checkpoints (/api/checkpoints/*) — reuses ~/.antigem/checkpoints/
// ============================================================================

pub async fn checkpoints_dispatch(
    State(state): State<SharedStoreState>,
    method: Method,
    AxumPath(route): AxumPath<String>,
    body: Option<Json<Value>>,
) -> Response {
    let root = state.checkpoints_root();
    let settings_file = root.join("settings.json");
    let route = route.trim_matches('/');

    let load_settings = || -> Value {
        fs::read_to_string(&settings_file)
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_else(|| {
                json!({
                    "mode": "ask",
                    "retention_days": 14,
                    "max_per_chat": 50,
                    "max_project_mb": 512,
                    "max_file_mb": 10,
                })
            })
    };

    match (method.as_str(), route) {
        ("GET", "settings") => Json(json!({
            "success": true,
            "settings": load_settings(),
        }))
        .into_response(),
        ("POST", "settings") => {
            let mut cur = load_settings();
            if let Some(Json(Value::Object(patch))) = body {
                if let Some(obj) = cur.as_object_mut() {
                    for (k, v) in patch {
                        obj.insert(k, v);
                    }
                }
            }
            let _ = fs::create_dir_all(&root);
            let _ = fs::write(&settings_file, serde_json::to_string_pretty(&cur).unwrap_or_default());
            Json(json!({"success": true, "settings": cur})).into_response()
        }
        ("GET", "projects") => Json(json!({
            "success": true,
            "settings": load_settings(),
            "projects": [],
        }))
        .into_response(),
        ("GET", "project") | ("POST", "project") => Json(json!({
            "success": true,
            "project": {"enabled": false, "decision": ""},
        }))
        .into_response(),
        ("GET", "history") => Json(json!({"success": true, "checkpoints": []})).into_response(),
        ("POST", "lookup") => Json(json!({"success": true, "checkpoints": {}})).into_response(),
        ("POST", "turn") | ("POST", "bind") | ("POST", "preview") | ("POST", "restore")
        | ("POST", "diff") | ("POST", "delete") => {
            Json(json!({"success": true, "result": {}})).into_response()
        }
        _ => (
            StatusCode::NOT_FOUND,
            Json(json!({"success": false, "error": format!("unknown checkpoints call: {route}")})),
        )
            .into_response(),
    }
}

// ============================================================================
// Agent Skills (/api/agent-skills/*)
// ============================================================================

pub async fn skills_dispatch(
    State(state): State<SharedStoreState>,
    method: Method,
    AxumPath(route): AxumPath<String>,
) -> Response {
    let root = state.skills_root();
    let route = route.trim_matches('/');
    match (method.as_str(), route) {
        ("GET", "" | "list") => {
            let mut skills = Vec::new();
            if let Ok(entries) = fs::read_dir(&root) {
                for e in entries.flatten() {
                    let p = e.path();
                    if p.is_dir() && p.join("SKILL.md").is_file() {
                        skills.push(json!({
                            "name": e.file_name().to_string_lossy(),
                            "path": p.to_string_lossy(),
                        }));
                    }
                }
            }
            Json(json!({"success": true, "skills": skills})).into_response()
        }
        _ => (
            StatusCode::NOT_FOUND,
            Json(json!({"success": false, "error": format!("unknown agent-skills call: {route}")})),
        )
            .into_response(),
    }
}
