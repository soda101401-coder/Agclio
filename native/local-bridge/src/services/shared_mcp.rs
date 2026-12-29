//! App-owned shared MCP catalog. Native Agent clients retain execution and authentication.
use axum::{
    extract::State,
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    routing::{get,post},
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    collections::HashSet,
    fs::{self, OpenOptions},
    io::{self, Read, Write},
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
    sync::Arc,
    time::{SystemTime, UNIX_EPOCH},
};

const MAX_BYTES: u64 = 2 * 1024 * 1024 - 4096;

#[derive(Clone)]
struct Catalog {
    path: PathBuf,
    lock: Arc<tokio::sync::Mutex<()>>,
    broker: Option<crate::session_runtime::host_requests::HostRequests>,
    runtime: Option<crate::session_runtime::SessionRuntime>,
    builtin_receipts: Arc<std::sync::Mutex<ops::BuiltinReceipts>>,
}

#[derive(Deserialize)]
struct Update {
    revision: String,
    catalog: Value,
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(broker:Option<crate::session_runtime::host_requests::HostRequests>,runtime:crate::session_runtime::SessionRuntime) -> Router<S> {
    let Some(path) = crate::bootstrap::shared_mcp_catalog() else {
        return Router::new();
    };
    if !path.is_absolute() || path.file_name().and_then(|s| s.to_str()) != Some("shared-mcp.json") {
        return Router::new();
    }
    Router::new()
        .route("/api/local/shared-mcp/catalog", get(read).post(write))
        .route("/api/local/shared-mcp/change",post(ops::change))
        .route("/api/local/shared-mcp/native",post(ops::native_assignment))
        .route("/api/local/shared-mcp/native/batch",post(ops::native_batch))
        .route("/api/local/shared-mcp/manage",post(ops::manage))
        .with_state(Catalog { path, lock:Arc::new(tokio::sync::Mutex::new(())),broker,runtime:Some(runtime),builtin_receipts:Default::default() })
}

#[path="shared_mcp_ops.rs"]
mod ops;
pub(crate) use ops::{assigned_acp,merge_acp_servers,validate_revealed_acp};

fn revision(bytes: &[u8]) -> String {
    hex::encode(Sha256::digest(bytes))
}

// Match SharedMcpDefinition's Kotlin schema. A native transport is only
// projected after validation; do not accept invalid catalog data at the host boundary.
fn valid_transport(item: &Value) -> bool {
    let Some(fields) = item.as_object() else { return false; };
    if fields.keys().any(|k| !matches!(k.as_str(), "id" | "name" | "url" | "headers" | "command" | "env" | "assignments" | "credential_v1" | "targetScopes")) {
        return false;
    }
    let url = match fields.get("url") {
        Some(v) => match v.as_str() { Some(s) => s, None => return false },
        None => "",
    };
    let command = match fields.get("command") {
        Some(v) => match v.as_array() {
            Some(a) if a.iter().all(Value::is_string) => Some(a),
            _ => return false,
        },
        None => None,
    };
    for key in ["headers", "env"] {
        if fields.get(key).is_some_and(|v| !v.as_object().is_some_and(|m| m.values().all(Value::is_string))) {
            return false;
        }
    }
    let empty_map = |key: &str| fields.get(key).and_then(Value::as_object).is_none_or(|m| m.is_empty());
    // The encrypted envelope binds the record ID and transport on Android.
    // Rust has no access to the Keystore key and must not accept mixed records.
    if let Some(encrypted) = fields.get("credential_v1") {
        use base64::Engine as _;
        let Some(encoded) = encrypted.as_str() else { return false; };
        if !empty_map("headers") || !empty_map("env") || encoded.len() as u64 > MAX_BYTES {
            return false;
        }
        if !base64::engine::general_purpose::STANDARD.decode(encoded).is_ok_and(|bytes|
            bytes.len() >= 29 && matches!(bytes[0],1|2)) { return false; }
    }
    if url.trim().is_empty() {
        return command.and_then(|a| a.first()).and_then(Value::as_str)
            .is_some_and(|s| !s.trim().is_empty()) && empty_map("headers");
    }
    if !command.is_none_or(|a| a.is_empty()) || !empty_map("env") ||
        url.chars().any(|ch| ch.is_whitespace() || ch.is_control() || ch == '\\') {
        return false;
    }
    let authority = match url.strip_prefix("http://").or_else(|| url.strip_prefix("https://")) {
        Some(s) => s.split(['/', '?', '#']).next().unwrap_or_default(),
        None => return false,
    };
    if authority.is_empty() || authority.contains('@') { return false; }
    url::Url::parse(url).is_ok_and(|u| u.host_str().is_some_and(|host| !host.is_empty())
        && u.username().is_empty() && u.password().is_none())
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
        if item.get("assignments").is_some_and(|a| !a.is_array()) || !valid_transport(item) || !ops::valid_target_scopes(item) {
            return Err(invalid());
        }
    }
    Ok(())
}

fn load(path: &Path) -> io::Result<(Value, String)> {
    let bytes = match OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path) {
        Ok(file) => {
            let metadata = file.metadata()?;
            if !metadata.is_file() || metadata.nlink() != 1 || metadata.len() > MAX_BYTES {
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
    let (previous, current) = load(path)?;
    if current != update.revision { return Ok(None); }
    validate(&update.catalog)?;
    // Legacy plaintext can be read for migration, but new writes must protect
    // credentials before crossing the host boundary.
    if update.catalog.as_array().is_some_and(|items| items.iter().any(|item|
        ["headers", "env"].iter().any(|key| item.get(*key).and_then(Value::as_object).is_some_and(|m| !m.is_empty())))) {
        return Err(io::Error::other("Shared MCP credentials require Android encryption"));
    }
    // The old credential envelope only bound record ID + transport kind. Never allow it
    // to be retargeted to a different URL/argv. v2 Android AAD also binds that source.
    use base64::Engine as _;
    for item in update.catalog.as_array().into_iter().flatten(){
        if let Some(encoded)=item["credential_v1"].as_str(){
            if base64::engine::general_purpose::STANDARD.decode(encoded).is_ok_and(|v|v.first()==Some(&1)){
                let prior=previous.as_array().into_iter().flatten().find(|old|old["id"]==item["id"]&&old["credential_v1"]==item["credential_v1"]);
                if !prior.is_some_and(|old|["name","url","command"].iter().all(|k|old.get(*k)==item.get(*k))){return Err(io::Error::other("Legacy MCP credentials must be resealed for changed target"));}
            }
        }
    }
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
    let _lock=state.lock.clone().lock_owned().await;
    let result = tokio::task::spawn_blocking(move || {
        load(&state.path).map_err(|_| "Cannot read existing shared MCP catalog")
    })
    .await;
    match result {
        Ok(Ok((catalog, revision))) => response(StatusCode::OK, json!({"success": true, "catalog": catalog, "revision": revision})),
        Ok(Err(msg)) => failure(StatusCode::INTERNAL_SERVER_ERROR, msg),
        Err(_) => failure(StatusCode::INTERNAL_SERVER_ERROR, "Catalog worker failed"),
    }
}
async fn write(State(state): State<Catalog>, Json(update): Json<Update>) -> Response {
    let _lock=state.lock.clone().lock_owned().await;
    let result = tokio::task::spawn_blocking(move || {
        let (old,rev)=load(&state.path).map_err(|_|(StatusCode::INTERNAL_SERVER_ERROR,"Cannot read MCP catalog"))?;
        if rev!=update.revision{return Err((StatusCode::CONFLICT,"Shared MCP catalog changed; reload before editing"));}
        if !ops::credential_migration_only(&old,&update.catalog){return Err((StatusCode::BAD_REQUEST,"Use typed shared MCP catalog operations"));}
        match store(&state.path, update) {
            Ok(Some(revision)) => Ok(revision),
            Ok(None) => Err((StatusCode::CONFLICT, "Shared MCP catalog changed; reload before editing")),
            Err(_) => Err((StatusCode::BAD_REQUEST, "Cannot save shared MCP catalog")),
        }
    })
    .await;
    match result {
        Ok(Ok(revision)) => response(StatusCode::OK, json!({"success": true, "revision": revision})),
        Ok(Err((status, msg))) => failure(status, msg),
        Err(_) => failure(StatusCode::INTERNAL_SERVER_ERROR, "Catalog worker failed"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn transport_validation_rejects_mixed_or_malformed_config() {
        let base = json!({"id":"1234567890abcdef1234567890abcdef","name":"test","url":"https://example.com/mcp",
            "headers":{"Authorization":"Bearer example"}});
        assert!(validate(&json!([base.clone()])).is_ok());
        for (key, value) in [
            ("url", json!("https://@example.com/mcp")),
            ("url", json!("file:///tmp/mcp")),
            ("headers", json!({"Authorization":42})),
            ("env", json!({"SECRET":"x"})),
            ("command", json!(["tool"])),
            ("unknown", json!(true)),
        ] {
            let mut next = base.clone();
            next[key] = value;
            assert!(validate(&json!([next])).is_err(), "{key}");
        }
        let mut local = json!({"id":"1234567890abcdef1234567890abcdef","name":"test","command":["tool"],"env":{"TOKEN":"example"}});
        assert!(validate(&json!([local.clone()])).is_ok());
        local["command"] = json!([" "]);
        assert!(validate(&json!([local])).is_err());
    }

    #[test]
    fn legacy_plaintext_can_be_migrated_but_not_written_again() {
        use base64::Engine as _;
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("shared-mcp.json");
        let legacy = json!([{"id":"1234567890abcdef1234567890abcdef","name":"test","command":["tool"],"env":{"TOKEN":"example"}}]);
        fs::write(&path, serde_json::to_vec(&legacy).unwrap()).unwrap();
        let (_, rev) = load(&path).unwrap();
        assert!(store(&path, Update { revision: rev.clone(), catalog: legacy.clone() }).is_err());
        let mut next = legacy;
        next[0]["env"] = json!({});
        let mut envelope = vec![0u8; 29];
        envelope[0] = 2;
        next[0]["credential_v1"] = json!(base64::engine::general_purpose::STANDARD.encode(envelope));
        assert!(store(&path, Update { revision: rev, catalog: next.clone() }).unwrap().is_some());
        assert_eq!(load(&path).unwrap().0, next);
        assert!(!fs::read_to_string(path).unwrap().contains("example"));
    }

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
