use axum::{
    extract::{Path as AxumPath, Query, State},
    http::{Method, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use serde::Serialize;
#[path = "memory_excerpt.rs"]
mod memory_excerpt;
#[path = "persistence_scope.rs"]
pub(super) mod persistence_scope;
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

pub(super) const MEMORY_NAMESPACE_HEADER: &str = "x-memory-namespace";

pub(super) fn sanitize_memory_namespace(raw: Option<&str>) -> Option<String> {
    let trimmed = raw?.trim().to_ascii_lowercase();
    if trimmed.is_empty() || trimmed == "default" || trimmed.len() > 24 {
        return None;
    }
    if trimmed.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_' || b == b'-') {
        Some(trimmed)
    } else {
        None
    }
}

#[derive(Clone)]
pub struct SharedStoreState {
    pub home_dir: PathBuf,
    pub memory_namespace: Option<String>,
}

impl SharedStoreState {
    pub(super) fn with_namespace(&self, memory_namespace: Option<String>) -> Self {
        Self {
            home_dir: self.home_dir.clone(),
            memory_namespace,
        }
    }

    pub(super) fn memory_rel(&self) -> String {
        match self.memory_namespace.as_deref() {
            Some(ns) => format!(".antigem/memory-{ns}"),
            None => ".antigem/memory".to_owned(),
        }
    }

    pub(super) fn state_rel(&self) -> String {
        match self.memory_namespace.as_deref() {
            Some(ns) => format!(".antigem_bridge/memory-{ns}/state.json"),
            None => ".antigem_bridge/memory/state.json".to_owned(),
        }
    }

    fn mcp_config_paths(&self) -> [PathBuf; 2] {
        ["config", "antigravity"].map(|dir| self.home_dir.join(".gemini").join(dir).join("mcp_config.json"))
    }

    fn memory_root(&self) -> PathBuf {
        self.home_dir.join(self.memory_rel())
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
                if content.trim().is_empty() {
                    return Ok((path.clone(), json!({"mcpServers": {}})));
                }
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
    headers: axum::http::HeaderMap,
    method: Method,
    body: Option<Json<Value>>,
) -> Response {
    if method != Method::GET && method != Method::POST {
        return StatusCode::METHOD_NOT_ALLOWED.into_response();
    }
    let decoded = if method == Method::POST {
        let Some(Json(body)) = body else {
            return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "Missing JSON body"}))).into_response();
        };
        match decode_mcp_config(body) {
            Ok(value) => Some(value),
            Err(_) => return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "Invalid MCP configuration"}))).into_response(),
        }
    } else {
        None
    };
    let scoped_request = headers.contains_key("x-agclio-persistence-environment");
    let run = move |store: &SharedStoreState| -> Result<Value, (StatusCode, &'static str)> {
        let (path, current) = read_mcp_config(store)
            .map_err(|_| (StatusCode::INTERNAL_SERVER_ERROR, "Cannot read existing MCP configuration"))?;
        if let Some(value) = decoded {
            // Never mirror writes across independent primary/legacy configurations.
            write_mcp_config(&path, &value)
                .map_err(|_| (StatusCode::INTERNAL_SERVER_ERROR, "Cannot save MCP configuration"))?;
            Ok(json!({"success": true, "path": path}))
        } else {
            Ok(json!({"success": true, "path": path, "content": current.to_string(), "config": current}))
        }
    };
    let result = if scoped_request {
        tokio::task::spawn_blocking(move || {
            persistence_scope::with_scope(&state, &headers, |scoped| {
                run(scoped).map_err(|(_, msg)| io::Error::other(msg))
            })
        })
        .await
        .map_err(|_| (StatusCode::INTERNAL_SERVER_ERROR, "MCP configuration task stopped".to_owned()))
        .and_then(|inner| inner.map_err(|err| (StatusCode::CONFLICT, err.to_string())))
    } else {
        run(&state).map_err(|(code, msg)| (code, msg.to_owned()))
    };
    match result {
        Ok(payload) => Json(payload).into_response(),
        Err((code, error)) => (code, Json(json!({"success": false, "error": error}))).into_response(),
    }
}

#[cfg(test)]
mod mcp_config_tests {
    use super::*;

    #[test]
    fn legacy_content_round_trip_and_corrupt_primary_are_safe() {
        let home = tempfile::tempdir().unwrap();
        let state = SharedStoreState { home_dir: home.path().to_path_buf(), memory_namespace: None };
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

    #[test]
    fn empty_primary_mcp_config_treated_as_empty_servers() {
        let home = tempfile::tempdir().unwrap();
        let state = SharedStoreState { home_dir: home.path().to_path_buf(), memory_namespace: None };
        let [primary, _legacy] = state.mcp_config_paths();
        fs::create_dir_all(primary.parent().unwrap()).unwrap();
        fs::write(&primary, "").unwrap();
        assert_eq!(read_mcp_config(&state).unwrap(), (primary, json!({"mcpServers": {}})));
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

// Shared parser for inventory and transactional restoration of legacy raw files.
fn parse_memory_item(p: &Path, file: String, scope: String, project_dir: String,
    content: &str, fallback_updated: i64) -> MemoryItem {
    let content = content.replace("\r\n", "\n");
    let mut fields = std::collections::HashMap::new();
    let mut text = content.as_str();
    // Go accepted whitespace around delimiters, empty metadata and a closing
    // delimiter at EOF. Only parse fields after finding a complete header.
    if let Some((first, rest)) = content.split_once('\n') {
        if first.trim() == "---" {
            let mut offset = 0;
            for line in rest.split_inclusive('\n') {
                if line.trim() == "---" {
                    for header in rest[..offset].lines() {
                        if let Some((key, value)) = header.split_once(':') {
                            fields.insert(key.trim().to_ascii_lowercase(), value.trim());
                        }
                    }
                    text = &rest[offset + line.len()..];
                    break;
                }
                offset += line.len();
            }
        }
    }
    let field = |key: &str| fields.get(key).copied().unwrap_or("").to_owned();
    let mut description = field("description");
    if description.is_empty() {
        description = text.lines().map(str::trim).find(|l| !l.is_empty())
            .unwrap_or("").chars().take(120).collect();
    }
    let updated = chrono::DateTime::parse_from_rfc3339(&field("updated"))
        .ok().map(|t| t.timestamp_millis()).filter(|ms| *ms != 0).unwrap_or(fallback_updated);
    let mode = match field("mode").to_ascii_lowercase().as_str() {
        "always" | "pinned" | "default" | "always-on" => "always",
        _ => "passive",
    };
    let id = if scope == "project" { format!("projects/{project_dir}/{file}") }
        else { format!("global/{file}") };
    MemoryItem { id, file, scope, project: field("project"),
        project_dir, mode: mode.to_owned(), description,
        text: text.trim().to_owned(), updated, agent: field("agent"), source: field("source"),
        path: p.to_string_lossy().into_owned() }
}

#[cfg(test)]
mod memory_format_tests {
    use super::*;

    #[test]
    fn parses_legacy_markdown_delimiters_without_losing_plain_text() {
        let parse = |text: &str| parse_memory_item(Path::new("global/lesson.md"),
            "lesson.md".into(), "global".into(), String::new(), text, 1234);
        let item = parse(" --- \r\nMODE: PINNED\r\nupdated: 1970-01-01T00:00:00Z\r\n  --- \r\n正文\r\n");
        assert_eq!(item.mode, "always");
        assert_eq!(item.text, "正文");
        assert_eq!(item.updated, 1234);
        assert_eq!(parse("---\n---\nbody").text, "body");
        assert_eq!(parse("---\nmode: always\n---").mode, "always");
        assert_eq!(parse("---\nmode: always\n---").text, "");
        assert_eq!(parse("---\nmode: always\nbody").text, "---\nmode: always\nbody");
    }
}

fn collect_memories(root: &Path) -> io::Result<Vec<MemoryItem>> {
    let mut items = Vec::new();
    match fs::symlink_metadata(root) {
        Ok(meta) if meta.is_dir() => {},
        Ok(_) => return Err(io::Error::other("invalid memory directory")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(items),
        Err(e) => return Err(e),
    }
    let mut dirs = vec![(root.join("global"), "global".to_owned(), String::new())];
    let projects = root.join("projects");
    match fs::symlink_metadata(&projects) {
        Ok(meta) if meta.is_dir() => {
            for entry in fs::read_dir(&projects)? {
                let entry = entry?;
                if entry.file_type()?.is_symlink() { return Err(io::Error::other("symlink in memory projects")); }
                if entry.file_type()?.is_dir() {
                    let name=entry.file_name().into_string().map_err(|_|io::Error::other("invalid project memory name"))?;
                    dirs.push((entry.path(), "project".to_owned(), name));
                }
            }
        }
        Ok(_) => return Err(io::Error::other("invalid memory projects directory")),
        Err(e) if e.kind()==io::ErrorKind::NotFound => {},
        Err(e) => return Err(e),
    }
    for (dir, scope, project_dir) in dirs {
        match fs::symlink_metadata(&dir) {
            Ok(meta) if meta.is_dir() => {},
            Ok(_) => return Err(io::Error::other("invalid memory scope directory")),
            Err(e) if e.kind()==io::ErrorKind::NotFound => continue,
            Err(e) => return Err(e),
        }
        for entry in fs::read_dir(dir)? {
            let entry=entry?;
            let p = entry.path();
            let file = entry.file_name().into_string().map_err(|_|io::Error::other("invalid memory file name"))?;
            if !file.ends_with(".md") || file.starts_with('.') || file.eq_ignore_ascii_case("INDEX.md") { continue; }
            let meta = fs::symlink_metadata(&p)?;
            if !meta.is_file() { return Err(io::Error::other("memory path is not a regular file")); }
            let content = fs::read_to_string(&p)?;
            let fallback_updated = meta.modified().ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as i64).unwrap_or(0);
            items.push(parse_memory_item(&p, file, scope.clone(), project_dir.clone(), &content, fallback_updated));
        }
    }
    items.sort_by(|a, b| b.updated.cmp(&a.updated));
    Ok(items)
}

fn persistence_reply(result: io::Result<Value>) -> Response {
    match result {
        Ok(value) => Json(value).into_response(),
        Err(e) => {
            let status = match e.kind() {
                io::ErrorKind::InvalidInput => StatusCode::BAD_REQUEST,
                io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
                io::ErrorKind::Unsupported => StatusCode::NOT_IMPLEMENTED,
                io::ErrorKind::WouldBlock => StatusCode::CONFLICT,
                _ => StatusCode::INTERNAL_SERVER_ERROR,
            };
            (status, Json(json!({"success": false, "error": e.to_string()}))).into_response()
        }
    }
}

// This operation runs in the authenticated native host, not a Termux
// child holding its own shared use.lock. Keep admission until the blocking
// worker returns even if the HTTP client disconnects.
pub(super) async fn archive_restore(
    State(state): State<SharedStoreState>,
    headers: axum::http::HeaderMap,
    Json(request): Json<Value>,
) -> Response {
    if std::env::var_os("AGCLIO_RUNTIME_CORE").is_none() ||
        headers.get("x-agclio-persistence-environment").and_then(|v| v.to_str().ok()) != Some("termux") {
        return persistence_reply(Err(io::Error::new(io::ErrorKind::InvalidInput,
            "Local Termux restore scope required")));
    }
    persistence_reply(tokio::task::spawn_blocking(move || {
        persistence_scope::with_scope(&state, &headers, |scoped| {
            let kind = request.get("kind").and_then(Value::as_str)
                .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "Missing restore kind"))?;
            let args: Vec<String> = serde_json::from_value(request.get("args").cloned().unwrap_or(Value::Null))
                .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "Invalid restore arguments"))?;
            let home = &scoped.home_dir;
            let temp = home.parent().ok_or_else(|| io::Error::other("Missing Termux files root"))?.join("usr/tmp");
            if kind == "project" && (!fs::symlink_metadata(&temp)?.is_dir() || temp.canonicalize()? != temp) {
                return Err(io::Error::new(io::ErrorKind::InvalidInput, "Unsafe Termux staging directory"));
            }
            let lines = super::project_backup::restore_scoped(home, &temp, kind, &args)?;
            Ok(json!({"success": true, "lines": lines}))
        })
    }).await.unwrap_or_else(|e| Err(io::Error::other(e))))
}

pub async fn memory_dispatch(
    State(state): State<SharedStoreState>,
    method: Method,
    AxumPath(route): AxumPath<String>,
    Query(query): Query<HashMap<String, String>>,
    headers: axum::http::HeaderMap,
    body: Option<Json<Value>>,
) -> Response {
    let route = route.trim_matches('/').to_owned();
    let query_ns = sanitize_memory_namespace(query.get("namespace").map(String::as_str));
    let state = if query_ns.is_some() {
        state.with_namespace(query_ns)
    } else {
        state
    };

    persistence_reply(tokio::task::spawn_blocking(move || persistence_scope::with_scope(&state, &headers, |state| legacy_persistence::locked(state, || {
        match (method.as_str(),route.as_str()) {
            ("GET","list") => Ok(json!({"success":true,"memories":collect_memories(&state.memory_root())?,"root":state.memory_root()})),
            ("GET","history/export") => legacy_persistence::history_export(state,&query),
            ("GET","search"|"applied"|"history/list"|"history/get") => legacy_persistence::memory_read(state,&route,&query),
            ("POST","context"|"sync"|"save"|"delete"|"history/save"|"history/delete"|"history/clear"|"history/import"|"undo/preview"|"undo") => {
                let value=body.map(|Json(v)|v).ok_or_else(||io::Error::new(io::ErrorKind::InvalidInput,"missing JSON body"))?;
                legacy_persistence::memory_write(state,&route,&value)
            }
            _ => Err(io::Error::new(io::ErrorKind::NotFound,"unknown memory operation")),
        }
    }))).await.unwrap_or_else(|e| Err(io::Error::other(e))))
}

// ============================================================================
// Checkpoints — legacy-compatible storage, supervised Git and restore leases.
// ============================================================================

// Run storage-only maintenance under the same HOME lease, immutable Git
// binding and transaction lock used by the HTTP checkpoint routes.
pub(super) fn checkpoint_maintenance(state:&SharedStoreState,binding:Option<std::sync::Arc<super::git_runtime::Binding>>)->io::Result<()>{
    let mut headers=axum::http::HeaderMap::new();
    if let Some(binding)=binding.as_ref(){
        let (environment,identity)=binding.persistence_identity().ok_or_else(||io::Error::other("missing checkpoint maintenance identity"))?;
        headers.insert("x-agclio-persistence-environment",environment.parse().map_err(io::Error::other)?);
        headers.insert("x-agclio-persistence-home-identity",identity.parse().map_err(io::Error::other)?);
    }else if std::env::var_os("AGCLIO_RUNTIME_CORE").is_some(){
        return Ok(());
    }
    persistence_scope::with_scope(state,&headers,|state|{
        let env=headers.get("x-agclio-persistence-environment").and_then(|h|h.to_str().ok());
        let identity=headers.get("x-agclio-persistence-home-identity").and_then(|h|h.to_str().ok());
        // A never-used HOME has nothing to maintain.
        match fs::symlink_metadata(state.checkpoints_root()){
            Ok(meta) if meta.is_dir()=>{},
            Ok(_)=>return Err(io::Error::other("invalid checkpoint storage")),
            Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(()),
            Err(e)=>return Err(e),
        }
        legacy_persistence::checkpoint_scope(state,binding,env,identity,||legacy_persistence::locked(state,||{
            if let Some(result)=legacy_persistence::checkpoint_cleanup(state)?{
                if let Some(errors)=result["errors"].as_array().filter(|v|!v.is_empty()){
                    eprintln!("checkpoint maintenance: {} store(s) require attention",errors.len());
                }
            }
            Ok(())
        }))
    })
}

pub async fn checkpoints_dispatch(
    State(state): State<SharedStoreState>,
    method: Method,
    AxumPath(route): AxumPath<String>,
    Query(query): Query<HashMap<String, String>>,
    headers: axum::http::HeaderMap,
    body: Option<Json<Value>>,
) -> Response {
    let route = route.trim_matches('/').to_owned();
    let binding=super::git_runtime::captured();
    persistence_reply(tokio::task::spawn_blocking(move || persistence_scope::with_scope(&state,&headers,|state| {
        let env=headers.get("x-agclio-persistence-environment").and_then(|h|h.to_str().ok());
        let identity=headers.get("x-agclio-persistence-home-identity").and_then(|h|h.to_str().ok());
        legacy_persistence::checkpoint_scope(state,binding,env,identity,||legacy_persistence::locked(state, || {
        match (method.as_str(),route.as_str()) {
            ("GET","settings")=>legacy_persistence::settings_read(state),
            ("GET","project")=>legacy_persistence::checkpoint_project(state,&query),
            ("GET","projects")=>legacy_persistence::checkpoint_projects(state),
            ("GET","history")=>legacy_persistence::checkpoint_history(state,&query),
            ("POST","lookup"|"settings"|"project"|"bind"|"turn"|"preview"|"diff"|"delete"|"restore")=>{
                let value=body.map(|Json(v)|v).ok_or_else(||io::Error::new(io::ErrorKind::InvalidInput,"missing JSON body"))?;
                if route=="lookup"{legacy_persistence::checkpoint_lookup(state,&value)}
                else{legacy_persistence::checkpoint_write(state,&route,&value)}
            }
            _=>Err(io::Error::new(io::ErrorKind::NotFound,"unknown checkpoint operation")),
        }
    }))})).await.unwrap_or_else(|e| Err(io::Error::other(e))))
}

// ============================================================================
// Agent Skills (/api/agent-skills/*)
// ============================================================================

pub(crate) fn recall_memory_text(
    home_dir: &Path,
    project: Option<&str>,
    message: &str,
) -> Option<String> {
    let state = SharedStoreState {
        home_dir: home_dir.to_path_buf(),
        memory_namespace: None,
    };
    let body = json!({
        "recall_only": true,
        "project": project.unwrap_or(""),
        "message": message,
        "limit": 3,
    });
    let value = legacy_persistence::memory_write(&state, "context", &body).ok()?;
    let text = value.get("text").and_then(Value::as_str)?.trim();
    if text.is_empty() {
        None
    } else {
        Some(text.to_owned())
    }
}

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


// ============================================================================
// Built-in Local Memory MCP (/api/mcp/memory) — JSON-RPC 2.0 Streamable HTTP
// Shared across all CLIs (Claude Code, Codex, OpenCode, Antigravity, ACP).
// Modeled after basic-memory (Markdown SoT) + claude-mem (progressive search).
// ============================================================================

fn mcp_json_ok(id: Value, mut result: Value) -> Response {
    if let Some(obj) = result.as_object_mut() {
        obj.entry("resultType".to_owned()).or_insert_with(|| json!("complete"));
    }
    (StatusCode::OK, Json(json!({ "jsonrpc": "2.0", "id": id, "result": result }))).into_response()
}

fn mcp_http_err(status: StatusCode, id: Value, code: i64, message: &str) -> Response {
    (status, Json(json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": { "code": code, "message": message }
    }))).into_response()
}

fn mcp_http_err_with_data(status: StatusCode, id: Value, code: i64, message: &str, data: Value) -> Response {
    (status, Json(json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": { "code": code, "message": message, "data": data }
    }))).into_response()
}

fn mcp_json_err(id: Value, code: i64, message: &str) -> Response {
    mcp_http_err(StatusCode::OK, id, code, message)
}

const MCP_2026_PROTOCOL_VERSION: &str = "2026-07-28";
const MCP_ERR_HEADER_MISMATCH: i64 = -32020;
const MCP_ERR_UNSUPPORTED_PROTOCOL_VERSION: i64 = -32022;

fn decode_sep2243_header_value(raw: &str) -> Result<String, &'static str> {
    let trimmed = raw.trim();
    if let Some(rest) = trimmed.strip_prefix("=?base64?").and_then(|s| s.strip_suffix("?=")) {
        use base64::Engine as _;
        let decoded = base64::engine::general_purpose::STANDARD
            .decode(rest.as_bytes())
            .map_err(|_| "Invalid base64 MCP header value")?;
        String::from_utf8(decoded).map_err(|_| "Invalid UTF-8 in base64 MCP header value")
    } else {
        Ok(trimmed.to_owned())
    }
}

fn validate_mcp_sep2243_headers(headers: &axum::http::HeaderMap, method: &str, req: &Value) -> Result<(), &'static str> {
    if let Some(hdr_ver) = headers
        .get("mcp-protocol-version")
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|v| !v.is_empty())
    {
        if let Some(meta_ver) = req
            .get("params")
            .and_then(|p| p.get("_meta"))
            .and_then(|m| m.get("io.modelcontextprotocol/protocolVersion"))
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|v| !v.is_empty())
        {
            if hdr_ver != meta_ver {
                return Err("MCP-Protocol-Version header does not match _meta protocolVersion");
            }
        }
    }
    if let Some(hdr_method) = headers
        .get("mcp-method")
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|v| !v.is_empty())
    {
        let decoded = decode_sep2243_header_value(hdr_method)?;
        if decoded != method {
            return Err("Mcp-Method header does not match JSON-RPC method");
        }
    }
    if method == "tools/call" {
        if let Some(hdr_name) = headers
            .get("mcp-name")
            .and_then(|v| v.to_str().ok())
            .map(str::trim)
            .filter(|v| !v.is_empty())
        {
            let decoded = decode_sep2243_header_value(hdr_name)?;
            let body_name = req
                .get("params")
                .and_then(|p| p.get("name"))
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim();
            if decoded != body_name {
                return Err("Mcp-Name header does not match tool name");
            }
        }
    }
    Ok(())
}

/// Legacy `initialize` negotiates up to `"2025-11-25"`. MCP `2026-07-28` removed
/// `initialize` in favor of stateless `server/discover` + `_meta` version headers.
fn negotiate_mcp_protocol_version(req: &Value, headers: &axum::http::HeaderMap) -> &'static str {
    let requested = req
        .get("params")
        .and_then(|p| p.get("protocolVersion"))
        .and_then(Value::as_str)
        .or_else(|| headers.get("mcp-protocol-version").and_then(|v| v.to_str().ok()))
        .map(str::trim);
    match requested {
        Some("2025-03-26") | None => "2025-03-26",
        Some("2025-06-18") => "2025-06-18",
        Some("2025-11-25") | Some(_) => "2025-11-25",
    }
}

fn validate_mcp_meta_version(req: &Value) -> Result<Option<&'static str>, ()> {
    let meta_ver = req
        .get("params")
        .and_then(|p| p.get("_meta"))
        .and_then(|m| m.get("io.modelcontextprotocol/protocolVersion"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|v| !v.is_empty());
    match meta_ver {
        None => Ok(None),
        Some("2026-07-28") => Ok(Some("2026-07-28")),
        Some("2025-11-25") => Ok(Some("2025-11-25")),
        Some("2025-06-18") => Ok(Some("2025-06-18")),
        Some("2025-03-26") => Ok(Some("2025-03-26")),
        Some(_) => Err(()),
    }
}

fn mcp_tool_result(id: Value, text: String, is_error: bool) -> Response {
    mcp_json_ok(id, json!({
        "content": [{ "type": "text", "text": text }],
        "isError": is_error,
        "resultType": "complete"
    }))
}

const MEMORY_ACCESS_HEADER: &str = "x-agclio-memory-access";

fn mcp_is_read_only(headers: &axum::http::HeaderMap) -> bool {
    headers
        .get(MEMORY_ACCESS_HEADER)
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.trim().eq_ignore_ascii_case("read-only"))
}

fn mcp_memory_instructions(read_only: bool) -> &'static str {
    if read_only {
        "agclio-memory (read-only): use memory_search and memory_read for missing preferences or project rules."
    } else {
        concat!(
            "agclio-memory: use memory_search and memory_read for missing preferences or project rules. ",
            "Use memory_save for confirmed, non-sensitive lasting preferences and rules when saving by tool. ",
            "Reuse ids for updates. Use memory_delete for explicit removals or clearly obsolete entries."
        )
    }
}

fn mcp_memory_tools_schema(read_only: bool) -> Value {
    let mut schema = json!({
        "cacheScope": "private",
        "ttlMs": 300_000,
        "tools": [
            {
                "name": "memory_search",
                "description": "Find preferences, decisions or rules by keyword. Returns ids for memory_read.",
                "annotations": {
                    "readOnlyHint": true,
                    "destructiveHint": false,
                    "idempotentHint": true,
                    "openWorldHint": false
                },
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "query": { "type": "string", "description": "Keywords or phrase to search (empty string lists recent memories)" },
                        "project": { "type": "string", "description": "Optional project name filter" },
                        "limit": { "type": "integer", "description": "Max results (default 10, max 30)" }
                    }
                }
            },
            {
                "name": "memory_read",
                "description": "Read a Markdown memory by id. Omit both line numbers for full text, or supply both (1-based, inclusive body lines; max 64 lines and 4096 characters).",
                "annotations": {
                    "readOnlyHint": true,
                    "destructiveHint": false,
                    "idempotentHint": true,
                    "openWorldHint": false
                },
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "id": { "type": "string", "description": "Exact memory id returned by memory_search" },
                        "start_line": { "type": "integer", "minimum": 1 },
                        "end_line": { "type": "integer", "minimum": 1 }
                    },
                    "required": ["id"]
                }
            }
        ]
    });
    if !read_only {
        if let Some(tools) = schema.get_mut("tools").and_then(Value::as_array_mut) {
            tools.push(json!({
                "name": "memory_save",
                "description": "Save a durable preference or project rule. Supply the existing id to update.",
                "annotations": {
                    "readOnlyHint": false,
                    "destructiveHint": true,
                    "idempotentHint": false,
                    "openWorldHint": false
                },
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "id": { "type": "string", "description": "Existing memory id when updating" },
                        "file": { "type": "string", "description": "Filename (e.g. 'workflow.md')" },
                        "description": { "type": "string", "description": "Short 1-line summary of this memory" },
                        "text": { "type": "string", "description": "Markdown body content" },
                        "scope": { "type": "string", "enum": ["global", "project"], "description": "Memory scope (default: global)" },
                        "project": { "type": "string", "description": "Project name when scope is 'project'" }
                    },
                    "required": ["text"]
                }
            }));
            tools.push(json!({
                "name": "memory_delete",
                "description": "Delete a shared memory by its exact id.",
                "annotations": {
                    "readOnlyHint": false,
                    "destructiveHint": true,
                    "idempotentHint": true,
                    "openWorldHint": false
                },
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "id": { "type": "string", "description": "Exact memory id to delete" }
                    },
                    "required": ["id"]
                }
            }));
        }
    }
    schema
}

pub async fn memory_mcp(
    State(state): State<SharedStoreState>,
    headers: axum::http::HeaderMap,
    Json(req): Json<Value>,
) -> Response {
    let method = req.get("method").and_then(Value::as_str).unwrap_or("");
    let id = req.get("id").cloned();

    if headers.contains_key(axum::http::header::ORIGIN) {
        return mcp_http_err(
            StatusCode::FORBIDDEN,
            id.unwrap_or(Value::Null),
            -32001,
            "Browser origins are not accepted",
        );
    }
    if let Some(host_val) = headers.get(axum::http::header::HOST) {
        if !host_val.to_str().is_ok_and(crate::auth::is_loopback_host) {
            return mcp_http_err(
                StatusCode::FORBIDDEN,
                id.unwrap_or(Value::Null),
                -32001,
                "Non-loopback Host header is not accepted",
            );
        }
    }

    if id.is_none() || method.starts_with("notifications/") {
        return StatusCode::ACCEPTED.into_response();
    }
    let id = id.unwrap_or(Value::Null);

    if let Err(msg) = validate_mcp_sep2243_headers(&headers, method, &req) {
        return mcp_http_err(StatusCode::BAD_REQUEST, id, MCP_ERR_HEADER_MISMATCH, msg);
    }
    if validate_mcp_meta_version(&req).is_err() {
        return mcp_http_err_with_data(
            StatusCode::BAD_REQUEST,
            id,
            MCP_ERR_UNSUPPORTED_PROTOCOL_VERSION,
            "Unsupported protocol version",
            json!({ "supportedVersions": ["2026-07-28", "2025-11-25", "2025-06-18", "2025-03-26"] }),
        );
    }

    let read_only = mcp_is_read_only(&headers);
    let protocol_version = negotiate_mcp_protocol_version(&req, &headers);

    match method {
        "initialize" => (
            StatusCode::OK,
            [("mcp-protocol-version", protocol_version)],
            Json(json!({
                "jsonrpc": "2.0",
                "id": id,
                "result": {
                    "protocolVersion": protocol_version,
                    "capabilities": { "tools": {} },
                    "serverInfo": { "name": "agclio-memory", "version": "1.0.0" },
                    "instructions": mcp_memory_instructions(read_only),
                    "resultType": "complete"
                }
            })),
        )
            .into_response(),
        "server/discover" => (
            StatusCode::OK,
            [("mcp-protocol-version", MCP_2026_PROTOCOL_VERSION)],
            Json(json!({
                "jsonrpc": "2.0",
                "id": id,
                "result": {
                    "protocolVersion": MCP_2026_PROTOCOL_VERSION,
                    "capabilities": { "tools": {} },
                    "serverInfo": { "name": "agclio-memory", "version": "1.0.0" },
                    "instructions": mcp_memory_instructions(read_only),
                    "cacheScope": "private",
                    "ttlMs": 300_000,
                    "resultType": "complete"
                }
            })),
        )
            .into_response(),
        "ping" => mcp_json_ok(id, json!({})),
        "tools/list" => mcp_json_ok(id, mcp_memory_tools_schema(read_only)),
        "tools/call" => {
            let params = req.get("params").cloned().unwrap_or_else(|| json!({}));
            let tool_name = params.get("name").and_then(Value::as_str).unwrap_or("").to_owned();
            let args = params.get("arguments").cloned().unwrap_or_else(|| json!({}));
            if !matches!(tool_name.as_str(), "memory_search" | "memory_read" | "memory_save" | "memory_delete") {
                return mcp_json_err(id, -32602, &format!("Unknown tool: {tool_name}"));
            }
            if read_only && matches!(tool_name.as_str(), "memory_save" | "memory_delete") {
                return mcp_tool_result(
                    id,
                    "Shared memory is read-only for this agent".to_owned(),
                    true,
                );
            }

            let outcome = tokio::task::spawn_blocking(move || {
                persistence_scope::with_scope(&state, &headers, |state| {
                    legacy_persistence::locked(state, || match tool_name.as_str() {
                        "memory_search" => {
                            let q = args.get("query").and_then(Value::as_str).unwrap_or("").trim().to_lowercase();
                            let proj = args.get("project").and_then(Value::as_str).unwrap_or("").trim().to_lowercase();
                            let limit = args.get("limit").and_then(Value::as_u64).unwrap_or(10).clamp(1, 30) as usize;
                            let items = collect_memories(&state.memory_root())?;
                            let terms: Vec<String> = q
                                .split(|c: char| c.is_whitespace() || matches!(c, ',' | '，' | '、' | ';' | '；' | '/' | '|' | ':' | '：'))
                                .map(str::trim)
                                .filter(|t| !t.is_empty())
                                .map(str::to_owned)
                                .collect();
                            let mut scored: Vec<(usize, MemoryItem)> = items.into_iter().filter_map(|m| {
                                if !proj.is_empty() && m.project.to_lowercase() != proj && m.project_dir.to_lowercase() != proj {
                                    return None;
                                }
                                if terms.is_empty() {
                                    return Some((1, m));
                                }
                                let hay = format!("{}\n{}\n{}\n{}", m.id, m.project, m.description, m.text).to_lowercase();
                                if hay.contains(&q) {
                                    return Some((terms.len() + 2, m));
                                }
                                let matched = terms.iter().filter(|t| hay.contains(t.as_str())).count();
                                if matched > 0 { Some((matched, m)) } else { None }
                            }).collect();
                            scored.sort_by(|(sa, a), (sb, b)| sb.cmp(sa).then_with(|| b.updated.cmp(&a.updated)));
                            let hits: Vec<Value> = scored.into_iter().take(limit).map(|(_, m)| {
                                let snippet = memory_excerpt::excerpt(&m.text, &terms, 180);
                                json!({
                                    "id": m.id,
                                    "scope": m.scope,
                                    "project": m.project,
                                    "description": m.description,
                                    "updated": m.updated,
                                    "snippet": snippet.text,
                                    "start_line": snippet.first,
                                    "end_line": snippet.last
                                })
                            }).collect();
                            Ok(serde_json::to_string_pretty(&json!({ "count": hits.len(), "memories": hits })).unwrap_or_default())
                        }
                        "memory_read" => {
                            let target_id = args.get("id").and_then(Value::as_str).unwrap_or("").trim();
                            if target_id.is_empty() {
                                return Err(io::Error::new(io::ErrorKind::InvalidInput, "id is required"));
                            }
                            let items = collect_memories(&state.memory_root())?;
                            let found = items.into_iter().find(|m| m.id == target_id)
                                .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, format!("memory not found: {target_id}")))?;
                            let result = memory_excerpt::read(&found, &args)?;
                            Ok(serde_json::to_string_pretty(&result).unwrap_or_default())
                        }
                        "memory_save" => {
                            let res = legacy_persistence::memory_write(state, "save", &args)?;
                            Ok(serde_json::to_string_pretty(&res).unwrap_or_default())
                        }
                        "memory_delete" => {
                            let res = legacy_persistence::memory_write(state, "delete", &args)?;
                            Ok(serde_json::to_string_pretty(&res).unwrap_or_default())
                        }
                        _ => Err(io::Error::new(io::ErrorKind::NotFound, format!("unknown tool: {tool_name}"))),
                    })
                })
            }).await.unwrap_or_else(|e| Err(io::Error::other(e)));

            match outcome {
                Ok(text) => mcp_tool_result(id, text, false),
                Err(err) => mcp_tool_result(id, err.to_string(), true),
            }
        }
        _ => mcp_http_err(StatusCode::NOT_FOUND, id, -32601, "Method not found"),
    }
}

#[cfg(test)]
mod tests {
    use super::{mcp_is_read_only, mcp_memory_instructions, mcp_memory_tools_schema, negotiate_mcp_protocol_version, validate_mcp_meta_version, validate_mcp_sep2243_headers, MEMORY_ACCESS_HEADER};
    use axum::http::HeaderMap;

    #[test]
    fn model_contract_explains_the_single_shared_memory_entry_point() {
        let instructions = mcp_memory_instructions(false);
        assert!(instructions.contains("agclio-memory"));
        assert!(instructions.contains("memory_search"));
        assert!(instructions.contains("memory_read"));
        assert!(instructions.contains("memory_save"));
        assert!(instructions.contains("memory_delete"));
        assert!(instructions.contains("lasting preference"));

        let schema = mcp_memory_tools_schema(false);
        let tools = schema["tools"].as_array().unwrap();
        let names: Vec<&str> = tools.iter().filter_map(|tool| tool["name"].as_str()).collect();
        assert_eq!(names, vec!["memory_search", "memory_read", "memory_save", "memory_delete"]);
        assert_eq!(tools[0]["annotations"]["readOnlyHint"], true);
        assert_eq!(tools[0]["annotations"]["destructiveHint"], false);
        assert_eq!(tools[0]["annotations"]["openWorldHint"], false);
        assert_eq!(tools[1]["annotations"]["readOnlyHint"], true);
        assert_eq!(tools[1]["annotations"]["destructiveHint"], false);
        assert_eq!(tools[2]["annotations"]["readOnlyHint"], false);
        assert_eq!(tools[2]["annotations"]["destructiveHint"], true);
        assert_eq!(tools[3]["annotations"]["readOnlyHint"], false);
        assert_eq!(tools[3]["annotations"]["destructiveHint"], true);
    }

    #[test]
    fn read_only_mcp_hides_write_tools_and_updates_instructions() {
        let mut headers = HeaderMap::new();
        assert!(!mcp_is_read_only(&headers));
        headers.insert(MEMORY_ACCESS_HEADER, "read-only".parse().unwrap());
        assert!(mcp_is_read_only(&headers));

        let instructions = mcp_memory_instructions(true);
        assert!(instructions.contains("read-only"));
        assert!(instructions.contains("memory_search"));
        assert!(instructions.contains("memory_read"));
        assert!(!instructions.contains("call memory_save"));

        let schema = mcp_memory_tools_schema(true);
        let tools = schema["tools"].as_array().unwrap();
        let names: Vec<&str> = tools.iter().filter_map(|tool| tool["name"].as_str()).collect();
        assert_eq!(names, vec!["memory_search", "memory_read"]);
    }

    #[test]
    fn mcp_memory_negotiates_2026_and_legacy_versions() {
        let headers = HeaderMap::new();
        assert_eq!(negotiate_mcp_protocol_version(&serde_json::json!({}), &headers), "2025-03-26");
        assert_eq!(
            negotiate_mcp_protocol_version(&serde_json::json!({"params": {"protocolVersion": "2025-11-25"}}), &headers),
            "2025-11-25"
        );
        // Legacy `initialize` caps at 2025-11-25; stateless 2026-07-28 uses `_meta` + `server/discover`.
        assert_eq!(
            negotiate_mcp_protocol_version(&serde_json::json!({"params": {"protocolVersion": "2026-07-28"}}), &headers),
            "2025-11-25"
        );
        assert_eq!(
            validate_mcp_meta_version(&serde_json::json!({"params": {"_meta": {"io.modelcontextprotocol/protocolVersion": "2026-07-28"}}})),
            Ok(Some("2026-07-28"))
        );
        assert!(validate_mcp_meta_version(&serde_json::json!({"params": {"_meta": {"io.modelcontextprotocol/protocolVersion": "2099-01-01"}}})).is_err());

        let mut hdrs = HeaderMap::new();
        hdrs.insert("mcp-method", "tools/call".parse().unwrap());
        hdrs.insert("mcp-name", "memory_search".parse().unwrap());
        assert!(validate_mcp_sep2243_headers(&hdrs, "tools/call", &serde_json::json!({"params": {"name": "memory_search"}})).is_ok());
        assert!(validate_mcp_sep2243_headers(&hdrs, "tools/list", &serde_json::json!({})).is_err());
        assert!(validate_mcp_sep2243_headers(&hdrs, "tools/call", &serde_json::json!({"params": {"name": "memory_save"}})).is_err());
    }
}
