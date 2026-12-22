//! Platform-independent, Rust-owned model catalog cache & snapshot broadcaster.
//!
//! Layout under profile-scoped app storage (zero `libc`, zero `/proc`, async `RwLock`):
//! `<home>/agent-data/profiles/<profile>/model_catalogs/<safe_provider>.json`
//!
//! Parity with Kotlin `AgentModelCatalogCache.kt`:
//! - Preserves canonical camelCase fields (`displayName`, `supportsThinking`, `isDefault`, etc.)
//! - Transparently decodes legacy compact OpenCode aliases (`name`, `desc`, `base`, `thinking`, `images`, `def`)
//! - Caps stored models to `MAX_CACHED_MODELS = 100`
//! - Emits v1 `ModelCatalogSnapshot` / `ModelCatalogCleared` envelopes on `WsHub`

use super::{mcp_memory::persistence_scope::shared_profile, ws_hub::WsHub};
use axum::{
    extract::{DefaultBodyLimit, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Json, Router,
};
use chrono::Utc;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, HashMap},
    fs, io,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc,
    },
};
use tokio::sync::RwLock;

const ENV_HEADER: &str = "x-agclio-persistence-environment";
const DEFAULT_PROFILE: &str = "default";
const MAX_CACHED_MODELS: usize = 100;
const MAX_PROVIDER_LEN: usize = 64;
const MAX_BODY_BYTES: usize = 4 * 1024 * 1024;

static TMP_COUNTER: AtomicU64 = AtomicU64::new(1);

#[derive(Clone)]
struct ModelCatalogState {
    home_dir: PathBuf,
    ws_hub: WsHub,
    lock: Arc<RwLock<()>>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ModelEntry {
    pub id: String,
    pub display_name: String,
    pub family: String,
    pub supports_thinking: bool,
    pub description: String,
    pub is_default: bool,
    pub key: String,
    pub base_name: String,
    pub tier: Option<String>,
    pub supports_images: Option<bool>,
    pub native_max_tokens: Option<i64>,
    pub native_max_output_tokens: Option<i64>,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ModelCatalogSnapshot {
    pub provider: String,
    pub default_model_id: Option<String>,
    pub updated_at_ms: i64,
    #[serde(default)]
    pub revision: u64,
    pub models: Vec<ModelEntry>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct UpsertCatalogRequest {
    provider: String,
    #[serde(default)]
    default_model_id: Option<String>,
    #[serde(default)]
    default_family: Option<String>,
    #[serde(default)]
    default_base_name: Option<String>,
    #[serde(default)]
    updated_at_ms: Option<i64>,
    #[serde(default)]
    max_count: Option<usize>,
    #[serde(default)]
    models: Vec<Value>,
}

pub(super) fn routes<S: Clone + Send + Sync + 'static>(
    home_dir: PathBuf,
    ws_hub: WsHub,
) -> Router<S> {
    let state = ModelCatalogState {
        home_dir,
        ws_hub,
        lock: Arc::new(RwLock::new(())),
    };
    Router::new()
        .route(
            "/api/models/catalog",
            get(get_catalog)
                .post(upsert_catalog)
                .delete(delete_catalog)
                .layer(DefaultBodyLimit::max(MAX_BODY_BYTES)),
        )
        .route("/api/models/catalogs", get(list_catalogs))
        .with_state(state)
}

fn resolve_profile(headers: &HeaderMap) -> io::Result<String> {
    match headers.get(ENV_HEADER).and_then(|v| v.to_str().ok()) {
        Some(raw) => {
            let candidate = raw.strip_prefix("shared:").unwrap_or(raw);
            if shared_profile(candidate) {
                Ok(candidate.to_owned())
            } else {
                Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "invalid shared model catalog profile",
                ))
            }
        }
        None => Ok(DEFAULT_PROFILE.to_owned()),
    }
}

fn resolve_catalog_dir(base: &Path, profile: &str) -> io::Result<PathBuf> {
    let root = base
        .canonicalize()
        .unwrap_or_else(|_| base.to_path_buf())
        .join("agent-data")
        .join("profiles")
        .join(profile)
        .join("model_catalogs");
    fs::create_dir_all(&root)?;
    Ok(root)
}

fn sanitize_provider(raw: &str) -> io::Result<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_PROVIDER_LEN {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid provider identifier",
        ));
    }
    if trimmed.contains("..") || trimmed.contains('/') || trimmed.contains('\\') {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "provider identifier contains forbidden path characters",
        ));
    }
    if !trimmed
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | ':' | '.'))
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "provider identifier contains unsupported characters",
        ));
    }
    Ok(trimmed.to_ascii_lowercase())
}

fn provider_filename(provider: &str) -> String {
    let safe: String = provider
        .chars()
        .map(|c| if c == ':' { '_' } else { c })
        .collect();
    format!("{safe}.json")
}

fn write_json_atomic<T: Serialize>(path: &Path, value: &T) -> io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let bytes = serde_json::to_vec_pretty(value).map_err(io::Error::other)?;
    let seq = TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    let pid = std::process::id();
    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("catalog.json");
    let tmp = path.with_file_name(format!(".{file_name}.{pid}.{seq}.tmp"));
    fs::write(&tmp, bytes)?;
    if let Err(err) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(err);
    }
    Ok(())
}

fn normalize_model_value(
    val: Value,
    default_family: &str,
    default_base_name: &str,
    default_model_id: Option<&str>,
) -> Option<ModelEntry> {
    let mut obj = match val {
        Value::Object(map) => map,
        _ => return None,
    };

    let id = take_non_blank_string(&mut obj, &["id"])?;
    let family = take_non_blank_string(&mut obj, &["family"])
        .unwrap_or_else(|| default_family.to_owned());
    let display_name = take_non_blank_string(&mut obj, &["displayName", "name"])
        .unwrap_or_else(|| id.clone());
    let description =
        take_string(&mut obj, &["description", "desc"]).unwrap_or_default();
    let base_name = take_string(&mut obj, &["baseName", "base"])
        .unwrap_or_else(|| default_base_name.to_owned());
    let key = take_non_blank_string(&mut obj, &["key"]).unwrap_or_else(|| id.clone());
    let supports_thinking =
        take_bool(&mut obj, &["supportsThinking", "thinking"]).unwrap_or(false);
    let supports_images = take_bool(&mut obj, &["supportsImages", "images"]);
    let raw_is_default = take_bool(&mut obj, &["isDefault", "def"]).unwrap_or(false);
    let is_default = raw_is_default
        || default_model_id
            .map(|d| !d.trim().is_empty() && d == id)
            .unwrap_or(false);
    let tier = take_non_blank_string(&mut obj, &["tier"]);
    let native_max_tokens = take_positive_i64(&mut obj, &["nativeMaxTokens"]);
    let native_max_output_tokens = take_positive_i64(&mut obj, &["nativeMaxOutputTokens"]);

    // Preserve any provider-specific extra fields (excluding explicit null leftovers).
    let mut extra = BTreeMap::new();
    if let Some(Value::Object(nested)) = obj.remove("extra") {
        for (k, v) in nested {
            if !v.is_null() {
                extra.insert(k, v);
            }
        }
    }
    for (k, v) in obj {
        if !v.is_null() {
            extra.insert(k, v);
        }
    }

    Some(ModelEntry {
        id,
        display_name,
        family,
        supports_thinking,
        description,
        is_default,
        key,
        base_name,
        tier,
        supports_images,
        native_max_tokens,
        native_max_output_tokens,
        extra,
    })
}

fn take_string(obj: &mut serde_json::Map<String, Value>, keys: &[&str]) -> Option<String> {
    let mut found = None;
    for key in keys {
        if let Some(v) = obj.remove(*key) {
            if found.is_none() {
                if let Some(s) = v.as_str() {
                    found = Some(s.to_owned());
                }
            }
        }
    }
    found
}

fn take_non_blank_string(
    obj: &mut serde_json::Map<String, Value>,
    keys: &[&str],
) -> Option<String> {
    take_string(obj, keys).and_then(|s| if s.trim().is_empty() { None } else { Some(s) })
}

fn take_bool(obj: &mut serde_json::Map<String, Value>, keys: &[&str]) -> Option<bool> {
    let mut found = None;
    for key in keys {
        if let Some(v) = obj.remove(*key) {
            if found.is_none() {
                if let Some(b) = v.as_bool() {
                    found = Some(b);
                }
            }
        }
    }
    found
}

fn take_positive_i64(obj: &mut serde_json::Map<String, Value>, keys: &[&str]) -> Option<i64> {
    let mut found = None;
    for key in keys {
        if let Some(v) = obj.remove(*key) {
            if found.is_none() {
                if let Some(n) = v.as_i64() {
                    if n > 0 {
                        found = Some(n);
                    }
                }
            }
        }
    }
    found
}

fn read_snapshot_file(path: &Path) -> io::Result<Option<ModelCatalogSnapshot>> {
    match fs::read(path) {
        Ok(bytes) => {
            let snap: ModelCatalogSnapshot = serde_json::from_slice(&bytes)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
            Ok(Some(snap))
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

fn upsert_catalog_in_dir(
    dir: &Path,
    req: UpsertCatalogRequest,
) -> io::Result<ModelCatalogSnapshot> {
    let provider = sanitize_provider(&req.provider)?;
    let path = dir.join(provider_filename(&provider));
    let previous_rev = read_snapshot_file(&path)
        .ok()
        .flatten()
        .map(|s| s.revision)
        .unwrap_or(0);

    let default_family = req
        .default_family
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("OTHER");
    let default_base_name = req.default_base_name.as_deref().unwrap_or("");
    let default_model_id = req
        .default_model_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    let max_count = req
        .max_count
        .unwrap_or(MAX_CACHED_MODELS)
        .clamp(1, MAX_CACHED_MODELS);

    let mut models = Vec::with_capacity(req.models.len().min(max_count));
    for raw in req.models {
        if models.len() >= max_count {
            break;
        }
        if let Some(entry) = normalize_model_value(
            raw,
            default_family,
            default_base_name,
            default_model_id.as_deref(),
        ) {
            models.push(entry);
        }
    }

    let resolved_default = default_model_id.or_else(|| {
        models
            .iter()
            .find(|m| m.is_default)
            .map(|m| m.id.clone())
    });

    let snapshot = ModelCatalogSnapshot {
        provider,
        default_model_id: resolved_default,
        updated_at_ms: req
            .updated_at_ms
            .filter(|&ts| ts > 0)
            .unwrap_or_else(|| Utc::now().timestamp_millis()),
        revision: previous_rev + 1,
        models,
    };

    write_json_atomic(&path, &snapshot)?;
    Ok(snapshot)
}

fn list_catalogs_in_dir(dir: &Path) -> io::Result<Vec<ModelCatalogSnapshot>> {
    let mut snapshots = Vec::new();
    let entries = match fs::read_dir(dir) {
        Ok(rd) => rd,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(snapshots),
        Err(e) => return Err(e),
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) != Some("json") {
            continue;
        }
        if let Ok(Some(snap)) = read_snapshot_file(&path) {
            snapshots.push(snap);
        }
    }
    snapshots.sort_by(|a, b| a.provider.cmp(&b.provider));
    Ok(snapshots)
}

fn reply_err(err: io::Error) -> Response {
    let status = match err.kind() {
        io::ErrorKind::InvalidInput => StatusCode::BAD_REQUEST,
        io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
        _ => StatusCode::INTERNAL_SERVER_ERROR,
    };
    (
        status,
        Json(json!({ "success": false, "error": err.to_string() })),
    )
        .into_response()
}

async fn get_catalog(
    State(state): State<ModelCatalogState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };
    let provider = match query
        .get("provider")
        .map(|s| sanitize_provider(s))
        .transpose()
    {
        Ok(Some(p)) => p,
        Ok(None) => {
            return reply_err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "provider is required",
            ));
        }
        Err(e) => return reply_err(e),
    };

    let _guard = state.lock.read().await;
    let home_dir = state.home_dir.clone();
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<Option<ModelCatalogSnapshot>> {
        let dir = resolve_catalog_dir(&home_dir, &profile)?;
        read_snapshot_file(&dir.join(provider_filename(&provider)))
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

async fn list_catalogs(
    State(state): State<ModelCatalogState>,
    headers: HeaderMap,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };

    let _guard = state.lock.read().await;
    let home_dir = state.home_dir.clone();
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<Vec<ModelCatalogSnapshot>> {
        let dir = resolve_catalog_dir(&home_dir, &profile)?;
        list_catalogs_in_dir(&dir)
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(snapshots) => (
            StatusCode::OK,
            Json(json!({ "success": true, "snapshots": snapshots })),
        )
            .into_response(),
        Err(e) => reply_err(e),
    }
}

async fn upsert_catalog(
    State(state): State<ModelCatalogState>,
    headers: HeaderMap,
    Json(req): Json<UpsertCatalogRequest>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };

    let _guard = state.lock.write().await;
    let home_dir = state.home_dir.clone();
    let profile_for_io = profile.clone();
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<ModelCatalogSnapshot> {
        let dir = resolve_catalog_dir(&home_dir, &profile_for_io)?;
        upsert_catalog_in_dir(&dir, req)
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(snapshot) => {
            state
                .ws_hub
                .broadcast_v1(&profile, "ModelCatalogSnapshot", &snapshot);
            (
                StatusCode::OK,
                Json(json!({ "success": true, "snapshot": snapshot })),
            )
                .into_response()
        }
        Err(e) => reply_err(e),
    }
}

async fn delete_catalog(
    State(state): State<ModelCatalogState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };
    let provider = match query
        .get("provider")
        .map(|s| sanitize_provider(s))
        .transpose()
    {
        Ok(Some(p)) => p,
        Ok(None) => {
            return reply_err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "provider is required",
            ));
        }
        Err(e) => return reply_err(e),
    };

    let _guard = state.lock.write().await;
    let home_dir = state.home_dir.clone();
    let profile_for_io = profile.clone();
    let provider_for_io = provider.clone();
    let outcome = tokio::task::spawn_blocking(move || -> io::Result<bool> {
        let dir = resolve_catalog_dir(&home_dir, &profile_for_io)?;
        let path = dir.join(provider_filename(&provider_for_io));
        match fs::remove_file(&path) {
            Ok(()) => Ok(true),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
            Err(e) => Err(e),
        }
    })
    .await
    .unwrap_or_else(|e| Err(io::Error::other(e)));

    match outcome {
        Ok(deleted) => {
            if deleted {
                state.ws_hub.broadcast_v1(
                    &profile,
                    "ModelCatalogCleared",
                    &json!({ "provider": provider }),
                );
            }
            (
                StatusCode::OK,
                Json(json!({ "success": true, "deleted": deleted })),
            )
                .into_response()
        }
        Err(e) => reply_err(e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_legacy_opencode_aliases_and_promotes_default_model() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = resolve_catalog_dir(tmp.path(), "default").unwrap();
        let req = UpsertCatalogRequest {
            provider: "OpenCode".to_owned(),
            default_model_id: Some("claude-sonnet-4".to_owned()),
            default_family: Some("CLAUDE".to_owned()),
            default_base_name: Some("claude".to_owned()),
            updated_at_ms: Some(1_766_000_000_000),
            max_count: None,
            models: vec![
                json!({
                    "id": "claude-sonnet-4",
                    "name": "Claude Sonnet 4",
                    "desc": "Fast reasoning",
                    "base": "anthropic/claude-sonnet-4",
                    "thinking": true,
                    "images": true,
                    "def": false,
                    "nativeMaxTokens": 200000,
                    "nativeMaxOutputTokens": 16384,
                    "vendorTag": "preview"
                }),
                json!({ "id": "   ", "name": "Ignored Blank" }),
            ],
        };

        let snap = upsert_catalog_in_dir(&dir, req).unwrap();
        assert_eq!(snap.provider, "opencode");
        assert_eq!(snap.revision, 1);
        assert_eq!(snap.default_model_id.as_deref(), Some("claude-sonnet-4"));
        assert_eq!(snap.models.len(), 1);
        let m = &snap.models[0];
        assert_eq!(m.display_name, "Claude Sonnet 4");
        assert_eq!(m.description, "Fast reasoning");
        assert_eq!(m.base_name, "anthropic/claude-sonnet-4");
        assert!(m.supports_thinking);
        assert_eq!(m.supports_images, Some(true));
        assert!(m.is_default);
        assert_eq!(m.native_max_tokens, Some(200_000));
        assert_eq!(m.extra.get("vendorTag").and_then(Value::as_str), Some("preview"));

        let loaded = read_snapshot_file(&dir.join(provider_filename("opencode")))
            .unwrap()
            .unwrap();
        assert_eq!(loaded, snap);
    }

    #[test]
    fn enforces_max_cached_models_cap_and_increments_revision() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = resolve_catalog_dir(tmp.path(), "default").unwrap();
        let models: Vec<Value> = (0..120)
            .map(|i| json!({ "id": format!("model-{i}"), "displayName": format!("Model {i}") }))
            .collect();

        let first = upsert_catalog_in_dir(
            &dir,
            UpsertCatalogRequest {
                provider: "codex".to_owned(),
                default_model_id: None,
                default_family: None,
                default_base_name: None,
                updated_at_ms: Some(100),
                max_count: Some(250),
                models: models.clone(),
            },
        )
        .unwrap();
        assert_eq!(first.models.len(), MAX_CACHED_MODELS);
        assert_eq!(first.revision, 1);

        let second = upsert_catalog_in_dir(
            &dir,
            UpsertCatalogRequest {
                provider: "codex".to_owned(),
                default_model_id: None,
                default_family: None,
                default_base_name: None,
                updated_at_ms: Some(200),
                max_count: Some(10),
                models,
            },
        )
        .unwrap();
        assert_eq!(second.models.len(), 10);
        assert_eq!(second.revision, 2);
    }

    #[test]
    fn rejects_path_traversal_providers_and_profiles() {
        assert!(sanitize_provider("../escape").is_err());
        assert!(sanitize_provider("codex/evil").is_err());
        assert!(sanitize_provider("").is_err());
        assert_eq!(sanitize_provider("acp:gemini").unwrap(), "acp:gemini");

        let mut headers = HeaderMap::new();
        headers.insert(ENV_HEADER, "shared:../escape".parse().unwrap());
        assert!(resolve_profile(&headers).is_err());
    }
}
