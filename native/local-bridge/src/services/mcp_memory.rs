use axum::{
    extract::{Path as AxumPath, Query, State},
    http::{Method, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use serde::Serialize;
use std::collections::HashMap;
#[path = "legacy_persistence.rs"]
mod legacy_persistence;
use serde_json::{json, Value};
use std::{
    fs::{self, OpenOptions},
    io::{self, Write},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
    time::UNIX_EPOCH,
};

#[derive(Clone)]
pub struct SharedStoreState {
    pub home_dir: PathBuf,
}

impl SharedStoreState {
    fn mcp_config_paths(&self) -> [PathBuf; 2] {
        ["config", "antigravity"].map(|dir| self.home_dir.join(".gemini").join(dir).join("mcp_config.json"))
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

// Existing IDE clients exchange a JSON-encoded content string. Resolve the
// legacy path only when the primary file is absent, not when it is corrupt.
fn valid_mcp_config(value: &Value) -> bool {
    value.as_object().is_some_and(|obj| obj.get("mcpServers").is_none_or(Value::is_object))
}

fn read_mcp_config(state: &SharedStoreState) -> io::Result<(PathBuf, Value)> {
    let paths = state.mcp_config_paths();
    for path in &paths {
        match fs::symlink_metadata(path) {
            Ok(meta) if !meta.is_file() => return Err(io::Error::other("MCP configuration is not a regular file")),
            Ok(_) => {
                let content = fs::read_to_string(path)?;
                let value: Value = serde_json::from_str(&content).map_err(io::Error::other)?;
                if !valid_mcp_config(&value) {
                    return Err(io::Error::other("Invalid MCP configuration"));
                }
                return Ok((path.clone(), value));
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }
    }
    Ok((paths[0].clone(), json!({"mcpServers": {}})))
}

fn decode_mcp_config(body: Value) -> io::Result<Value> {
    let value = if let Some(content) = body.get("content") {
        let text = content.as_str().ok_or_else(|| io::Error::other("content must be a JSON string"))?;
        serde_json::from_str(text).map_err(io::Error::other)?
    } else if let Some(config) = body.get("config") {
        config.clone()
    } else {
        body
    };
    if !valid_mcp_config(&value) {
        return Err(io::Error::other("Invalid MCP configuration"));
    }
    Ok(value)
}

fn write_mcp_config(path: &Path, value: &Value) -> io::Result<()> {
    let parent = path.parent().ok_or_else(|| io::Error::other("Missing MCP config directory"))?;
    fs::create_dir_all(parent)?;
    let bytes = serde_json::to_vec_pretty(value).map_err(io::Error::other)?;
    let stamp = std::time::SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_nanos();
    let temporary = parent.join(format!(".mcp-config-{}-{stamp}.tmp", std::process::id()));
    let mut file = OpenOptions::new().write(true).create_new(true).mode(0o600).open(&temporary)?;
    let result = (|| {
        file.write_all(&bytes)?;
        file.sync_all()?;
        drop(file);
        fs::rename(&temporary, path)?;
        Ok(())
    })();
    if result.is_err() { let _ = fs::remove_file(&temporary); }
    result
}

pub async fn mcp_config(
    State(state): State<SharedStoreState>,
    method: Method,
    body: Option<Json<Value>>,
) -> Response {
    if method != Method::GET && method != Method::POST {
        return StatusCode::METHOD_NOT_ALLOWED.into_response();
    }
    let (path, current) = match read_mcp_config(&state) {
        Ok(value) => value,
        Err(_) => return (StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": "Cannot read existing MCP configuration"}))).into_response(),
    };
    if method == Method::GET {
        return Json(json!({"success": true, "path": path, "content": current.to_string(), "config": current})).into_response();
    }
    let Some(Json(body)) = body else {
        return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "Missing JSON body"}))).into_response();
    };
    let value = match decode_mcp_config(body) {
        Ok(value) => value,
        Err(_) => return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "Invalid MCP configuration"}))).into_response(),
    };
    // Never mirror writes across independent primary/legacy configurations.
    match write_mcp_config(&path, &value) {
        Ok(()) => Json(json!({"success": true, "path": path})).into_response(),
        Err(_) => (StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": "Cannot save MCP configuration"}))).into_response(),
    }
}

#[cfg(test)]
mod mcp_config_tests {
    use super::*;

    #[test]
    fn legacy_content_round_trip_and_corrupt_primary_are_safe() {
        let home = tempfile::tempdir().unwrap();
        let state = SharedStoreState { home_dir: home.path().to_path_buf() };
        let [primary, legacy] = state.mcp_config_paths();
        let config = json!({"mcpServers": {"private": {"command": "server"}}, "other": true});
        let parsed = decode_mcp_config(json!({"content": config.to_string()})).unwrap();
        assert_eq!(parsed, config);
        assert!(decode_mcp_config(json!({"content": "{invalid"})).is_err());
        write_mcp_config(&legacy, &parsed).unwrap();
        assert_eq!(read_mcp_config(&state).unwrap(), (legacy.clone(), config.clone()));
        assert!(!primary.exists());
        fs::create_dir_all(primary.parent().unwrap()).unwrap();
        fs::write(&primary, "{corrupt").unwrap();
        assert!(read_mcp_config(&state).is_err());
        assert_eq!(fs::read_to_string(&primary).unwrap(), "{corrupt");
        assert_eq!(serde_json::from_str::<Value>(&fs::read_to_string(legacy).unwrap()).unwrap(), config);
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

fn persistence_reply(result: io::Result<Value>) -> Response {
    match result {
        Ok(value) => Json(value).into_response(),
        Err(e) => {
            let status = match e.kind() {
                io::ErrorKind::InvalidInput => StatusCode::BAD_REQUEST,
                io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
                _ => StatusCode::INTERNAL_SERVER_ERROR,
            };
            (status, Json(json!({"success": false, "error": e.to_string()}))).into_response()
        }
    }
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
    Query(query): Query<HashMap<String, String>>,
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
            => pending("memory", route),
        ("GET", "search" | "applied" | "history/list" | "history/get") =>
            persistence_reply(legacy_persistence::memory_read(&state, route, &query)),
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
    Query(query): Query<HashMap<String, String>>,
    body: Option<Json<Value>>,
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
        ("GET", "history") => persistence_reply(legacy_persistence::checkpoint_history(&state, &query)),
        ("POST", "lookup") => match body {
            Some(Json(body)) => persistence_reply(legacy_persistence::checkpoint_lookup(&state, &body)),
            None => (StatusCode::BAD_REQUEST, Json(json!({"success":false,"error":"missing JSON body"}))).into_response(),
        },
        ("POST", "settings" | "project" | "turn" | "bind" | "preview" | "restore" | "diff" | "delete")
        | ("GET", "project" | "projects") => pending("checkpoints", route),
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
