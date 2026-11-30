//! App-owned shared MCP catalog. Native Agent clients retain execution and authentication.
use axum::{
    extract::State,
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    collections::HashSet,
    fs::{self, OpenOptions},
    io::{self, Read, Write},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::{SystemTime, UNIX_EPOCH},
};

const MAX_BYTES: u64 = 2 * 1024 * 1024 - 4096;

#[derive(Clone)]
struct Catalog {
    path: PathBuf,
    lock: Arc<Mutex<()>>,
}

#[derive(Deserialize)]
struct Update {
    revision: String,
    catalog: Value,
}

pub(super) fn routes<S: Clone + Send + Sync + 'static>() -> Router<S> {
    let Some(path) = std::env::var_os("AGCLIO_SHARED_MCP_CATALOG").map(PathBuf::from) else {
        return Router::new();
    };
    if !path.is_absolute() || path.file_name().and_then(|s| s.to_str()) != Some("shared-mcp.json") {
        return Router::new();
    }
    Router::new()
        .route("/api/local/shared-mcp/catalog", get(read).post(write))
        .with_state(Catalog { path, lock: Arc::new(Mutex::new(())) })
}

fn revision(bytes: &[u8]) -> String {
    hex::encode(Sha256::digest(bytes))
}

fn validate(value: &Value) -> io::Result<()> {
    let invalid = || io::Error::new(io::ErrorKind::InvalidData, "Invalid shared MCP catalog");
    let list = value.as_array().ok_or_else(invalid)?;
    let mut ids = HashSet::new();
    let mut names = HashSet::new();
    for item in list {
        let id = item.get("id").and_then(Value::as_str).ok_or_else(invalid)?;
        let name = item.get("name").and_then(Value::as_str).ok_or_else(invalid)?;
        if id.len() != 32 || !id.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
            || name.is_empty() || name.len() > 64
            || !name.as_bytes()[0].is_ascii_alphanumeric()
            || !name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
            || !ids.insert(id) || !names.insert(format!("{}_{}", &name[..name.len().min(32)], &id[..12]))
            || !item.get("assignments").and_then(Value::as_array)
                .is_none_or(|a| a.iter().all(Value::is_string))
        {
            return Err(invalid());
        }
        if item.get("assignments").is_some_and(|a| !a.is_array()) { return Err(invalid()); }
    }
    Ok(())
}

fn load(path: &Path) -> io::Result<(Value, String)> {
    let bytes = match OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path) {
        Ok(file) => {
            let metadata = file.metadata()?;
            if !metadata.is_file() || metadata.len() > MAX_BYTES {
                return Err(io::Error::other("Invalid catalog file"));
            }
            let mut bytes = Vec::new();
            file.take(MAX_BYTES + 1).read_to_end(&mut bytes)?;
            if bytes.len() as u64 > MAX_BYTES { return Err(io::Error::other("Catalog too large")); }
            bytes
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => b"[]".to_vec(),
        Err(e) => return Err(e),
    };
    let value: Value = serde_json::from_slice(&bytes).map_err(io::Error::other)?;
    validate(&value)?;
    Ok((value, revision(&bytes)))
}

fn store(path: &Path, update: Update) -> io::Result<Option<String>> {
    let (_, current) = load(path)?;
    if current != update.revision { return Ok(None); }
    validate(&update.catalog)?;
    let bytes = serde_json::to_vec(&update.catalog).map_err(io::Error::other)?;
    if bytes.len() as u64 > MAX_BYTES { return Err(io::Error::other("Catalog too large")); }
    let parent = path.parent().ok_or_else(|| io::Error::other("Missing catalog directory"))?;
    let stamp = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_nanos();
    let temporary = parent.join(format!(".shared-mcp-{}-{stamp}.tmp", std::process::id()));
    let mut file = OpenOptions::new().create_new(true).write(true).mode(0o600).open(&temporary)?;
    let result = (|| -> io::Result<()> {
        file.write_all(&bytes)?;
        file.sync_all()?;
        drop(file);
        fs::rename(&temporary, path)?;
        fs::File::open(parent)?.sync_all()?;
        Ok(())
    })();
    if result.is_err() { let _ = fs::remove_file(&temporary); }
    result?;
    Ok(Some(revision(&bytes)))
}

fn response(status: StatusCode, body: Value) -> Response {
    (status, [(header::CACHE_CONTROL, "no-store")], Json(body)).into_response()
}
fn failure(status: StatusCode, message: &str) -> Response {
    response(status, json!({"success": false, "error": message}))
}

async fn read(State(state): State<Catalog>) -> Response {
    let Ok(_lock) = state.lock.lock() else { return failure(StatusCode::INTERNAL_SERVER_ERROR, "Catalog lock failed"); };
    match load(&state.path) {
        Ok((catalog, revision)) => response(StatusCode::OK, json!({"success": true, "catalog": catalog, "revision": revision})),
        Err(_) => failure(StatusCode::INTERNAL_SERVER_ERROR, "Cannot read existing shared MCP catalog"),
    }
}
async fn write(State(state): State<Catalog>, Json(update): Json<Update>) -> Response {
    let Ok(_lock) = state.lock.lock() else { return failure(StatusCode::INTERNAL_SERVER_ERROR, "Catalog lock failed"); };
    match store(&state.path, update) {
        Ok(Some(revision)) => response(StatusCode::OK, json!({"success": true, "revision": revision})),
        Ok(None) => failure(StatusCode::CONFLICT, "Shared MCP catalog changed; reload before editing"),
        Err(_) => failure(StatusCode::BAD_REQUEST, "Cannot save shared MCP catalog"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn preserves_existing_catalog_and_rejects_stale_or_corrupt_updates() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("shared-mcp.json");
        let old = json!([{"id":"1234567890abcdef1234567890abcdef","name":"test","command":["tool"],"assignments":["env|AGY|acp"]}]);
        fs::write(&path, serde_json::to_vec_pretty(&old).unwrap()).unwrap();
        let (existing, rev) = load(&path).unwrap();
        assert_eq!(existing, old);
        let mut next = old.clone();
        next[0]["assignments"] = json!(["env|AGY|acp", "env2|CODEX"]);
        assert!(store(&path, Update { revision: rev.clone(), catalog: next.clone() }).unwrap().is_some());
        assert!(store(&path, Update { revision: rev, catalog: old }).unwrap().is_none());
        assert_eq!(load(&path).unwrap().0, next);
        fs::write(&path, "broken").unwrap();
        assert!(store(&path, Update { revision: String::new(), catalog: json!([]) }).is_err());
        assert_eq!(fs::read_to_string(&path).unwrap(), "broken");
    }
}
