use axum::{
    extract::{Path as AxumPath, State},
    http::{Method, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use serde::Serialize;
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
        self.home_dir.join(".antigem_bridge").join("checkpoints")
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

#[derive(Serialize)]
struct MemoryItem {
    id: String,
    file: String,
    scope: String,
    project: String,
    project_dir: String,
    mode: String,
    description: String,
    text: String,
    updated: i64,
    agent: String,
    source: String,
    path: String,
}

fn is_directory(path: &Path) -> bool {
    fs::symlink_metadata(path).is_ok_and(|m| m.is_dir())
}

fn collect_memories(root: &Path) -> Vec<MemoryItem> {
    let mut items = Vec::new();
    if !is_directory(root) { return items; }
    let mut dirs = vec![(root.join("global"), "global".to_owned(), String::new())];
    let projects = root.join("projects");
    if is_directory(&projects) {
        if let Ok(entries) = fs::read_dir(&projects) {
            for entry in entries.flatten() {
                if is_directory(&entry.path()) {
                    if let Ok(name) = entry.file_name().into_string() {
                        dirs.push((entry.path(), "project".to_owned(), name));
                    }
                }
            }
        }
    }
    for (dir, scope, project_dir) in dirs {
        if !is_directory(&dir) { continue; }
        let Ok(entries) = fs::read_dir(dir) else { continue; };
        for entry in entries.flatten() {
            let p = entry.path();
            let Ok(file) = entry.file_name().into_string() else { continue; };
            if !file.ends_with(".md") || file.starts_with('.') { continue; }
            let Ok(meta) = fs::symlink_metadata(&p) else { continue; };
            if !meta.is_file() { continue; }
            let Ok(content) = fs::read_to_string(&p) else { continue; };
            let content = content.replace("\r\n", "\n");
            let mut fields = std::collections::HashMap::new();
            let mut text = content.as_str();
            if let Some(rest) = content.strip_prefix("---\n") {
                if let Some((header, body)) = rest.split_once("\n---\n") {
                    for line in header.lines() {
                        if let Some((key, value)) = line.split_once(':') {
                            fields.insert(key.trim().to_ascii_lowercase(), value.trim());
                        }
                    }
                    text = body;
                }
            }
            let field = |key: &str| fields.get(key).copied().unwrap_or("").to_owned();
            let mut description = field("description");
            if description.is_empty() {
                description = text.lines().map(str::trim).find(|l| !l.is_empty())
                    .unwrap_or("").chars().take(120).collect();
            }
            let updated = chrono::DateTime::parse_from_rfc3339(&field("updated"))
                .ok().map(|t| t.timestamp_millis()).unwrap_or_else(|| meta.modified().ok()
                    .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                    .map(|d| d.as_millis() as i64).unwrap_or(0));
            let mode = match field("mode").to_ascii_lowercase().as_str() {
                "always" | "pinned" | "default" | "always-on" => "always",
                _ => "passive",
            };
            let id = if scope == "project" { format!("projects/{project_dir}/{file}") }
                else { format!("global/{file}") };
            items.push(MemoryItem { id, file, scope: scope.clone(), project: field("project"),
                project_dir: project_dir.clone(), mode: mode.to_owned(), description,
                text: text.trim().to_owned(), updated, agent: field("agent"), source: field("source"),
                path: p.to_string_lossy().into_owned() });
        }
    }
    items.sort_by(|a, b| b.updated.cmp(&a.updated));
    items
}

fn pending(domain: &str, route: &str) -> Response {
    (StatusCode::NOT_IMPLEMENTED, Json(json!({
        "success": false, "error": format!("{domain}/{route} migration incomplete"),
        "code": "migration_incomplete"
    }))).into_response()
}

pub async fn memory_dispatch(
    State(state): State<SharedStoreState>,
    method: Method,
    AxumPath(route): AxumPath<String>,
) -> Response {
    let root = state.memory_root();
    let route = route.trim_matches('/');
    match (method.as_str(), route) {
        ("GET", "list") => Json(json!({
            "success": true, "memories": collect_memories(&root), "root": root.to_string_lossy()
        })).into_response(),
        // These operations require the original front matter, INDEX and applied/history
        // state semantics. Never overwrite existing memory with the incomplete port.
        ("POST", "save" | "delete" | "context" | "sync" | "undo" | "history/save" | "history/delete" | "history/clear")
        | ("GET", "search" | "applied" | "history/list" | "history/get") => pending("memory", route),
        _ => (StatusCode::NOT_FOUND, Json(json!({"success": false, "error": format!("unknown memory call: {route}")}))).into_response(),
    }
}

// ============================================================================
// Checkpoints — Go-compatible settings location; snapshot migration pending.
// ============================================================================

pub async fn checkpoints_dispatch(
    State(state): State<SharedStoreState>,
    method: Method,
    AxumPath(route): AxumPath<String>,
) -> Response {
    let settings_file = state.checkpoints_root().join("settings.json");
    let route = route.trim_matches('/');
    match (method.as_str(), route) {
        ("GET", "settings") => {
            let mut settings = json!({
                "mode": "off", "retention_days": 30, "max_per_chat": 100,
                "max_project_mb": 500, "max_file_mb": 20, "projects": {}
            });
            match fs::read_to_string(&settings_file) {
                Ok(raw) => match serde_json::from_str::<Value>(&raw) {
                    Ok(Value::Object(stored)) => {
                        if let Some(obj) = settings.as_object_mut() {
                            for (key, value) in stored { obj.insert(key, value); }
                        }
                    }
                    _ => return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({
                        "success": false, "error": "invalid checkpoint settings"
                    }))).into_response(),
                },
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {},
                Err(e) => return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({
                    "success": false, "error": e.to_string()
                }))).into_response(),
            }
            Json(json!({"success": true, "settings": settings})).into_response()
        }
        ("POST", "settings" | "project" | "lookup" | "turn" | "bind" | "preview" | "restore" | "diff" | "delete")
        | ("GET", "project" | "projects" | "history") => pending("checkpoints", route),
        _ => (StatusCode::NOT_FOUND, Json(json!({"success": false, "error": format!("unknown checkpoints call: {route}")}))).into_response(),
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
