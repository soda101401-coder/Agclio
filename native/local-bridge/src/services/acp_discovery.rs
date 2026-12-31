//! Read-only ACP local discovery and persistent provider registry (`/api/v2/acp/*`).
//!
//! Safety guarantees:
//! - Never executes any discovered Agent binary, `npm`, `node`, `npx`, or `uvx`.
//! - Never installs or modifies packages; discovery is strictly filesystem metadata + `package.json` reads.
//! - Saved manual configurations and managed installs always take precedence over scan results.

use crate::services::storage::{reply_err, write_json_atomic};
use axum::{
    extract::{DefaultBodyLimit, Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
    routing::get,
    Json, Router,
};
use chrono::Utc;
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, HashSet},
    env, fs, io,
    os::unix::fs::PermissionsExt,
    path::{Path, PathBuf},
    sync::{atomic::{AtomicU64, Ordering}, Arc, Mutex},
};

const MAX_BODY_BYTES: usize = 1024 * 1024;
const MAX_ID_LEN: usize = 128;
const MAX_PACKAGE_JSON_BYTES: u64 = 512 * 1024;
static MANUAL_ID_SEQ: AtomicU64 = AtomicU64::new(1);

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum ProviderSource { Manual, Managed, Path, Npm }

fn default_true() -> bool { true }
fn default_manual_source() -> ProviderSource { ProviderSource::Manual }
fn default_schema_version() -> u32 { 1 }
fn default_upsert_action() -> String { "upsert".to_owned() }

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AcpProviderConfig {
    #[serde(default)] pub id: String,
    pub name: String,
    pub command: Vec<String>,
    #[serde(default)] pub directory: String,
    #[serde(default)] pub environment: BTreeMap<String, String>,
    #[serde(default)] pub mcp_servers: Vec<serde_json::Value>,
    #[serde(default = "default_true")] pub enabled: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")] pub registry_id: Option<String>,
    #[serde(default)] pub uses_agy_account: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")] pub icon_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")] pub version: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")] pub managed_install_dir: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")] pub detected_runtime_id: Option<String>,
    #[serde(default = "default_manual_source")] pub source: ProviderSource,
}

impl AcpProviderConfig {
    fn discovered(
        runtime_id: &str, registry_id: &str, name: &str, command: Vec<String>,
        source: ProviderSource, uses_agy_account: bool, version: Option<String>,
    ) -> Self {
        Self {
            id: deterministic_local_id(runtime_id, registry_id), name: name.to_owned(), command,
            directory: String::new(), environment: BTreeMap::new(), mcp_servers: Vec::new(), enabled: true,
            registry_id: Some(registry_id.to_owned()), uses_agy_account, icon_url: None, version,
            managed_install_dir: None, detected_runtime_id: Some(runtime_id.to_owned()), source,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AcpRegistryFile {
    #[serde(default = "default_schema_version")] pub schema_version: u32,
    #[serde(default)] pub updated_at_ms: i64,
    #[serde(default)] pub legacy_android_imported: bool,
    #[serde(default)] pub providers: Vec<AcpProviderConfig>,
}

impl Default for AcpRegistryFile {
    fn default() -> Self {
        Self { schema_version: default_schema_version(), updated_at_ms: 0, legacy_android_imported: false, providers: Vec::new() }
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DiscoverResponse {
    pub success: bool,
    pub runtime_id: String,
    pub providers: Vec<AcpProviderConfig>,
    pub saved_count: usize,
    pub discovered_count: usize,
}

#[derive(Debug, Clone)]
pub struct DiscoveryEnv {
    pub runtime_id: String,
    pub home_dir: PathBuf,
    pub path_dirs: Vec<PathBuf>,
    pub npm_roots: Vec<PathBuf>,
}

impl DiscoveryEnv {
    pub fn from_process(home_dir: PathBuf) -> Self {
        let runtime_id = env::var("AGCLIO_RUNTIME_ID")
            .ok().map(|s| s.trim().to_owned()).filter(|s| !s.is_empty())
            .unwrap_or_else(|| "local".to_owned());
        let path_dirs = env::var_os("PATH")
            .map(|raw| env::split_paths(&raw).filter(|p| !p.as_os_str().is_empty()).collect())
            .unwrap_or_default();
        let mut npm_roots = Vec::new();
        if let Some(node_path) = env::var_os("NODE_PATH") {
            npm_roots.extend(env::split_paths(&node_path).filter(|p| !p.as_os_str().is_empty()));
        }
        if let Some(prefix) = env::var_os("npm_config_prefix").filter(|v| !v.is_empty()) {
            npm_roots.push(PathBuf::from(prefix).join("lib/node_modules"));
        }
        for rel in ["npm_global/lib/node_modules", ".npm-global/lib/node_modules", ".local/lib/node_modules"] {
            npm_roots.push(home_dir.join(rel));
        }
        npm_roots.push(PathBuf::from("/usr/local/lib/node_modules"));
        npm_roots.push(PathBuf::from("/usr/lib/node_modules"));
        Self { runtime_id, home_dir, path_dirs, npm_roots }
    }
}

/// Known ACP CLI commands derived from `AcpPreferences.builtIn` and `AcpRegistry.builtInCliPresets`.
/// `(registry_id, display_name, candidate_executables, default_args, uses_agy_account)`.
const CLI_PRESETS: &[(&str, &str, &[&str], &[&str], bool)] = &[
    ("agy", "Antigravity", &["agy"], &["acp"], true),
    ("claude-acp", "Claude Code (ACP)", &["claude-agent-acp", "claude-code-acp"], &[], false),
    ("opencode", "OpenCode", &["opencode"], &["acp"], false),
    ("codex-acp", "Codex", &["codex-acp"], &[], false),
    ("gemini", "Gemini CLI", &["gemini"], &["--acp"], false),
    ("qwen-code", "Qwen Code", &["qwen"], &["--acp"], false),
    ("kimi", "Kimi CLI", &["kimi"], &["acp"], false),
    ("deepseek-harness", "DeepSeek Harness", &["dsh"], &["acp"], false),
    ("codebuddy", "CodeBuddy", &["codebuddy"], &["--acp"], false),
    ("cursor", "Cursor CLI", &["cursor-agent"], &["acp"], false),
    ("github-copilot", "GitHub Copilot CLI", &["copilot"], &["--acp", "--stdio"], false),
    ("kiro", "Kiro CLI", &["kiro-cli"], &["acp"], false),
    ("factory-droid", "Factory Droid", &["droid"], &["exec", "--output-format", "acp"], false),
    ("iflow", "iFlow CLI", &["iflow"], &["--experimental-acp"], false),
    ("kilocode", "Kilocode", &["kilocode"], &["acp"], false),
    ("pi", "Pi Coding Agent", &["pi-acp"], &[], false),
    ("goose", "Goose", &["goose"], &["acp"], false),
    ("auggie", "Auggie CLI", &["auggie"], &["--acp"], false),
    ("mistral-vibe", "Mistral Vibe", &["vibe-acp"], &[], false),
    ("junie", "JetBrains Junie", &["junie"], &["--acp", "true"], false),
    ("cline", "Cline", &["cline"], &["--acp"], false),
    ("traecli", "Trae CLI", &["traecli"], &["acp", "serve"], false),
    ("devin", "Devin CLI", &["devin"], &["acp"], false),
];

/// Known npm ACP packages scanned read-only from global `node_modules` directories.
/// `(package_name, registry_id, display_name, default_args)`.
const KNOWN_NPM_PACKAGES: &[(&str, &str, &str, &[&str])] = &[
    ("@google/gemini-cli", "gemini", "Gemini CLI", &["--acp"]),
    ("@zed-industries/claude-agent-acp", "claude-acp", "Claude Code (ACP)", &[]),
    ("@zed-industries/claude-code-acp", "claude-acp", "Claude Code (ACP)", &[]),
    ("@zed-industries/codex-acp", "codex-acp", "Codex", &[]),
    ("@qwen-code/qwen-code", "qwen-code", "Qwen Code", &["--acp"]),
    ("@github/copilot", "github-copilot", "GitHub Copilot CLI", &["--acp", "--stdio"]),
    ("opencode-ai", "opencode", "OpenCode", &["acp"]),
    ("@kilocode/cli", "kilocode", "Kilocode", &["acp"]),
    ("pi-acp", "pi", "Pi Coding Agent", &[]),
    ("cline", "cline", "Cline", &["--acp"]),
];

#[derive(Clone)]
pub struct AcpDiscoveryService {
    home_dir: PathBuf,
    env_override: Option<DiscoveryEnv>,
    write_lock: Arc<Mutex<()>>,
}

impl AcpDiscoveryService {
    pub fn new(home_dir: PathBuf) -> Self {
        Self { home_dir, env_override: None, write_lock: Arc::new(Mutex::new(())) }
    }
    pub fn with_env(home_dir: PathBuf, env: DiscoveryEnv) -> Self {
        Self { home_dir, env_override: Some(env), write_lock: Arc::new(Mutex::new(())) }
    }
    pub fn registry_path(&self) -> PathBuf {
        self.home_dir.join(".agclio").join("acp_registry.json")
    }
    fn effective_env(&self, runtime_override: Option<&str>) -> DiscoveryEnv {
        let mut env = self.env_override.clone()
            .unwrap_or_else(|| DiscoveryEnv::from_process(self.home_dir.clone()));
        if let Some(rt) = runtime_override.map(str::trim).filter(|s| !s.is_empty()) {
            env.runtime_id = rt.to_owned();
        }
        env
    }
    pub fn load_registry(&self) -> io::Result<AcpRegistryFile> {
        let bytes = match fs::read(self.registry_path()) {
            Ok(bytes) => bytes,
            Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(AcpRegistryFile::default()),
            Err(err) => return Err(err),
        };
        serde_json::from_slice(&bytes)
            .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, format!("invalid acp_registry.json: {err}")))
    }
    pub fn save_registry(&self, registry: &AcpRegistryFile) -> io::Result<()> {
        write_json_atomic(&self.registry_path(), registry)
    }
    pub fn discover_merged(&self, runtime_override: Option<&str>) -> io::Result<DiscoverResponse> {
        let env = self.effective_env(runtime_override);
        let saved = self.load_registry()?.providers;
        let detected = discover_local_providers(&env);
        let merged = merge_providers(&saved, &detected);
        let discovered_count = merged.len().saturating_sub(saved.len());
        Ok(DiscoverResponse {
            success: true, runtime_id: env.runtime_id, providers: merged,
            saved_count: saved.len(), discovered_count,
        })
    }
    pub fn resolve_provider(&self, id: &str, runtime_id: &str) -> io::Result<AcpProviderConfig> {
        if id.trim().is_empty() || runtime_id.trim().is_empty() {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "ACP provider and runtime IDs are required"));
        }
        let mut matching = self.load_registry()?.providers.into_iter().filter(|provider| provider.id == id);
        if let Some(provider) = matching.next() {
            if !provider.enabled || provider.detected_runtime_id.as_deref().is_some_and(|id| id != runtime_id) {
                return Err(io::Error::new(io::ErrorKind::PermissionDenied, "ACP provider is not enabled in this runtime"));
            }
            return Ok(provider);
        }

        // Built-in provider IDs are the public selection IDs, not scan-result IDs.
        let registry_id = match id {
            "claude" => "claude-acp",
            "codex" => "codex-acp",
            "dsh" => "deepseek-harness",
            id => id,
        };
        let Some(&(_, name, programs, args, uses_agy_account)) = CLI_PRESETS.iter().find(|row| row.0 == registry_id) else {
            return Err(io::Error::new(io::ErrorKind::NotFound, "ACP provider is not registered"));
        };
        let command = std::iter::once(programs[0]).chain(args.iter().copied()).map(str::to_owned).collect();
        let mut provider = AcpProviderConfig::discovered(runtime_id, registry_id, name, command, ProviderSource::Path, uses_agy_account, None);
        provider.id = id.to_owned();
        Ok(provider)
    }

    pub fn mutate_registry(&self, req: RegistryMutationReq) -> io::Result<AcpRegistryFile> {
        let _guard = self.write_lock.lock().unwrap_or_else(|err| err.into_inner());
        let mut registry = self.load_registry()?;
        match req.action.trim().to_ascii_lowercase().as_str() {
            "importandroidlegacy" => {
                if registry.legacy_android_imported { return Ok(registry); }
                for mut provider in req.providers {
                    if provider.id.trim().is_empty() { return Err(io::Error::new(io::ErrorKind::InvalidInput, "Legacy ACP provider id is required")); }
                    provider.id = provider.id.trim().to_owned();
                    if registry.providers.iter().any(|existing| existing.id == provider.id) { continue; }
                    normalize_and_validate_provider(&mut provider)?;
                    registry.providers.push(provider);
                }
                registry.legacy_android_imported = true;
            }
            "upsert" | "add" | "update" => {
                let mut provider = req.provider
                    .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "missing provider payload"))?;
                normalize_and_validate_provider(&mut provider)?;
                if let Some(existing) = registry.providers.iter_mut().find(|p| p.id == provider.id) {
                    *existing = provider;
                } else {
                    registry.providers.push(provider);
                }
            }
            "delete" | "remove" => {
                let expected = req.provider;
                let target_id = req.id.or_else(|| expected.as_ref().map(|p| p.id.clone()))
                    .map(|s| s.trim().to_owned()).filter(|s| !s.is_empty())
                    .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "missing provider id"))?;
                if let Some(expected) = expected.as_ref() {
                    if expected.id != target_id || registry.providers.iter().find(|p| p.id == target_id) != Some(expected) {
                        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "ACP registration changed; refresh before removing"));
                    }
                }
                let before = registry.providers.len();
                registry.providers.retain(|p| p.id != target_id);
                if registry.providers.len() == before {
                    return Err(io::Error::new(io::ErrorKind::NotFound, "provider not found"));
                }
            }
            _ => return Err(io::Error::new(io::ErrorKind::InvalidInput, "unsupported action")),
        }
        registry.updated_at_ms = Utc::now().timestamp_millis();
        self.save_registry(&registry)?;
        Ok(registry)
    }
    pub fn routes<S: Clone + Send + Sync + 'static>(self) -> Router<S> {
        Router::new()
            .route("/api/v2/acp/discover", get(handle_discover))
            .route("/api/v2/acp/provider", get(handle_provider))
            .route(
                "/api/v2/acp/registry",
                get(handle_get_registry).post(handle_post_registry).layer(DefaultBodyLimit::max(MAX_BODY_BYTES)),
            )
            .with_state(self)
    }
}

pub fn routes<S: Clone + Send + Sync + 'static>(home_dir: PathBuf) -> Router<S> {
    AcpDiscoveryService::new(home_dir).routes()
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct DiscoverQuery {
    #[serde(default)] runtime_id: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ProviderQuery {
    provider_id: String,
    runtime_id: String,
}

async fn handle_provider(State(s): State<AcpDiscoveryService>, Query(q): Query<ProviderQuery>) -> Response {
    match tokio::task::spawn_blocking(move || s.resolve_provider(&q.provider_id, &q.runtime_id)).await {
        Ok(Ok(provider)) => (StatusCode::OK, Json(json!({ "success":true, "provider":provider }))).into_response(),
        Ok(Err(error)) => {
            let status = match error.kind() {
                io::ErrorKind::InvalidInput => StatusCode::BAD_REQUEST,
                io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
                io::ErrorKind::PermissionDenied => StatusCode::CONFLICT,
                _ => StatusCode::INTERNAL_SERVER_ERROR,
            };
            (status, Json(json!({"success":false,"error":error.to_string()}))).into_response()
        }
        Err(error) => reply_err(io::Error::other(error)),
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RegistryMutationReq {
    #[serde(default = "default_upsert_action")] pub action: String,
    #[serde(default)] pub provider: Option<AcpProviderConfig>,
    #[serde(default)] pub providers: Vec<AcpProviderConfig>,
    #[serde(default)] pub id: Option<String>,
}

fn registry_response(r: AcpRegistryFile) -> Response {
    (StatusCode::OK, Json(json!({
        "success": true, "schemaVersion": r.schema_version,
        "updatedAtMs": r.updated_at_ms, "providers": r.providers,
        "legacyAndroidImported": r.legacy_android_imported,
    }))).into_response()
}

async fn handle_discover(State(s): State<AcpDiscoveryService>, Query(q): Query<DiscoverQuery>) -> Response {
    match tokio::task::spawn_blocking(move || s.discover_merged(q.runtime_id.as_deref())).await {
        Ok(Ok(resp)) => (StatusCode::OK, Json(resp)).into_response(),
        Ok(Err(err)) => reply_err(err),
        Err(err) => reply_err(io::Error::other(err.to_string())),
    }
}

async fn handle_get_registry(State(s): State<AcpDiscoveryService>) -> Response {
    match tokio::task::spawn_blocking(move || s.load_registry()).await {
        Ok(Ok(registry)) => registry_response(registry),
        Ok(Err(err)) => reply_err(err),
        Err(err) => reply_err(io::Error::other(err.to_string())),
    }
}

async fn handle_post_registry(State(s): State<AcpDiscoveryService>, Json(req): Json<RegistryMutationReq>) -> Response {
    match tokio::task::spawn_blocking(move || s.mutate_registry(req)).await {
        Ok(Ok(registry)) => registry_response(registry),
        Ok(Err(err)) if err.kind() == io::ErrorKind::PermissionDenied =>
            (StatusCode::CONFLICT, Json(json!({"success":false,"error":err.to_string()}))).into_response(),
        Ok(Err(err)) => reply_err(err),
        Err(err) => reply_err(io::Error::other(err.to_string())),
    }
}

fn normalize_and_validate_provider(provider: &mut AcpProviderConfig) -> io::Result<()> {
    if provider.mcp_servers.iter().any(|server| !server.is_object()) { return Err(io::Error::new(io::ErrorKind::InvalidInput, "ACP MCP servers must be objects")); }
    provider.name = provider.name.trim().to_owned();
    if provider.name.is_empty() {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "provider name is required"));
    }
    if provider.command.is_empty() || provider.command[0].trim().is_empty() {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "provider command is required"));
    }
    provider.id = provider.id.trim().to_owned();
    if provider.id.is_empty() {
        let seq = MANUAL_ID_SEQ.fetch_add(1, Ordering::Relaxed);
        let raw = format!("{}:{}:{}:{}", Utc::now().timestamp_nanos_opt().unwrap_or(0), seq, provider.name, provider.command[0]);
        provider.id = format!("provider:manual:{}", &hex::encode(Sha256::digest(raw.as_bytes()))[..16]);
    }
    if provider.id.len() > MAX_ID_LEN || provider.id.chars().any(char::is_control) {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid provider id"));
    }
    if provider.managed_install_dir.as_deref().is_some_and(|d| !d.trim().is_empty()) {
        provider.source = ProviderSource::Managed;
    } else if !matches!(provider.source, ProviderSource::Managed) {
        provider.source = ProviderSource::Manual;
    }
    Ok(())
}

fn is_executable_file(path: &Path) -> bool {
    fs::metadata(path).map(|m| m.is_file() && (m.permissions().mode() & 0o111 != 0)).unwrap_or(false)
}

fn resolve_on_path(binary: &str, path_dirs: &[PathBuf]) -> Option<PathBuf> {
    if binary.is_empty() || binary.contains('/') { return None; }
    path_dirs.iter().map(|d| d.join(binary)).find(|c| is_executable_file(c))
}

fn deterministic_local_id(runtime_id: &str, key: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(runtime_id.as_bytes());
    hasher.update(b"\0");
    hasher.update(key.as_bytes());
    format!("provider:local:{}", &hex::encode(hasher.finalize())[..16])
}

fn scan_path_presets(env: &DiscoveryEnv) -> Vec<AcpProviderConfig> {
    let mut found = Vec::new();
    for &(registry_id, name, executables, args, uses_agy_account) in CLI_PRESETS {
        let mut resolved = executables.iter().find_map(|bin| resolve_on_path(bin, &env.path_dirs));
        if resolved.is_none() && registry_id == "opencode" {
            let fallback = env.home_dir.join(".opencode/bin/opencode");
            if is_executable_file(&fallback) { resolved = Some(fallback); }
        }
        let Some(executable) = resolved else { continue };
        let mut command = vec![executable.to_string_lossy().into_owned()];
        command.extend(args.iter().map(|s| (*s).to_owned()));
        found.push(AcpProviderConfig::discovered(
            &env.runtime_id, registry_id, name, command, ProviderSource::Path, uses_agy_account, None,
        ));
    }
    found
}

fn valid_npm_package_name(name: &str) -> bool {
    if name.is_empty() || name.contains("..") || name.contains('\\') { return false; }
    let seg = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'));
    match name.split('/').collect::<Vec<_>>().as_slice() {
        [pkg] => seg(pkg),
        [scope, pkg] => scope.starts_with('@') && seg(&scope[1..]) && seg(pkg),
        _ => false,
    }
}

fn resolve_npm_package_bin(root: &Path, pkg_name: &str) -> Option<(PathBuf, Option<String>)> {
    if !valid_npm_package_name(pkg_name) { return None; }
    let pkg_dir = fs::canonicalize(root.join(pkg_name)).ok()?;
    let pkg_json = pkg_dir.join("package.json");
    let meta = fs::metadata(&pkg_json).ok()?;
    if !meta.is_file() || meta.len() > MAX_PACKAGE_JSON_BYTES { return None; }
    let parsed: serde_json::Value = serde_json::from_slice(&fs::read(&pkg_json).ok()?).ok()?;
    if parsed.get("name").and_then(|v| v.as_str()) != Some(pkg_name) { return None; }
    let version = parsed.get("version").and_then(|v| v.as_str())
        .map(str::trim).filter(|s| !s.is_empty()).map(ToOwned::to_owned);
    let preferred = pkg_name.rsplit('/').next()?;
    let bin_rel = match parsed.get("bin") {
        Some(serde_json::Value::String(s)) => s.as_str(),
        Some(serde_json::Value::Object(map)) if map.len() == 1 => map.values().next().and_then(|v| v.as_str())?,
        Some(serde_json::Value::Object(map)) => map.get(preferred).and_then(|v| v.as_str())?,
        _ => return None,
    };
    let executable = fs::canonicalize(pkg_dir.join(bin_rel)).ok()?;
    if !executable.starts_with(&pkg_dir) || !is_executable_file(&executable) { return None; }
    Some((executable, version))
}

fn scan_npm_packages(env: &DiscoveryEnv) -> Vec<AcpProviderConfig> {
    let mut found = Vec::new();
    let mut seen_roots = HashSet::new();
    for root in &env.npm_roots {
        let Ok(canonical_root) = fs::canonicalize(root) else { continue };
        if !canonical_root.is_dir() || !seen_roots.insert(canonical_root.clone()) { continue; }
        for &(package_name, registry_id, name, args) in KNOWN_NPM_PACKAGES {
            let Some((executable, version)) = resolve_npm_package_bin(&canonical_root, package_name) else { continue };
            let mut command = vec![executable.to_string_lossy().into_owned()];
            command.extend(args.iter().map(|s| (*s).to_owned()));
            found.push(AcpProviderConfig::discovered(
                &env.runtime_id, registry_id, name, command, ProviderSource::Npm, false, version,
            ));
        }
    }
    found
}

/// Perform read-only discovery (PATH first, then global npm `node_modules`) and deduplicate.
pub fn discover_local_providers(env: &DiscoveryEnv) -> Vec<AcpProviderConfig> {
    let mut result = Vec::new();
    let mut seen_keys = HashSet::new();
    for provider in scan_path_presets(env).into_iter().chain(scan_npm_packages(env)) {
        let key = provider.registry_id.clone().unwrap_or_else(|| provider.command.join("\0"));
        if seen_keys.insert(key) { result.push(provider); }
    }
    result
}

/// Merge saved manual/managed configs with newly discovered providers.
/// Existing manual and managed configs are always preserved and never overwritten by scans.
pub fn merge_providers(saved: &[AcpProviderConfig], detected: &[AcpProviderConfig]) -> Vec<AcpProviderConfig> {
    let mut merged = saved.to_vec();
    for local in detected {
        let shadowed = saved.iter().any(|existing| {
            let same_scope = existing.detected_runtime_id.is_none()
                || existing.detected_runtime_id == local.detected_runtime_id
                || existing.managed_install_dir.is_some();
            same_scope && (existing.id == local.id
                || existing.command == local.command
                || (local.registry_id.is_some() && existing.registry_id == local.registry_id))
        });
        if !shadowed { merged.push(local.clone()); }
    }
    merged
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn make_file(path: &Path, content: &str, mode: u32) {
        if let Some(parent) = path.parent() { fs::create_dir_all(parent).unwrap(); }
        let mut f = fs::File::create(path).unwrap();
        f.write_all(content.as_bytes()).unwrap();
        fs::set_permissions(path, fs::Permissions::from_mode(mode)).unwrap();
    }

    fn manual_provider(id: &str, name: &str, cmd: &[&str], reg_id: Option<&str>) -> AcpProviderConfig {
        AcpProviderConfig {
            id: id.to_owned(), name: name.to_owned(),
            command: cmd.iter().map(|s| (*s).to_owned()).collect(),
            directory: String::new(), environment: BTreeMap::new(), mcp_servers: Vec::new(), enabled: true,
            registry_id: reg_id.map(ToOwned::to_owned), uses_agy_account: false, icon_url: None,
            version: None, managed_install_dir: None, detected_runtime_id: None, source: ProviderSource::Manual,
        }
    }

    #[test]
    fn path_discovery_finds_executables_and_skips_non_executables() {
        let tmp = tempfile::tempdir().unwrap();
        let bin_dir = tmp.path().join("bin");
        for bin in ["gemini", "claude-code-acp", "opencode", "codex-acp", "agy"] {
            make_file(&bin_dir.join(bin), "#!/bin/sh\nexit 1\n", 0o755);
        }
        make_file(&bin_dir.join("qwen"), "not executable", 0o644);
        let env = DiscoveryEnv { runtime_id: "ubuntu-test".to_owned(), home_dir: tmp.path().to_path_buf(), path_dirs: vec![bin_dir], npm_roots: Vec::new() };
        let found = discover_local_providers(&env);
        let reg_ids: HashSet<_> = found.iter().filter_map(|p| p.registry_id.as_deref()).collect();
        for expected in ["gemini", "claude-acp", "opencode", "codex-acp", "agy"] { assert!(reg_ids.contains(expected), "missing {expected}"); }
        assert!(!reg_ids.contains("qwen-code"));
        assert!(found.iter().all(|p| p.detected_runtime_id.as_deref() == Some("ubuntu-test") && p.source == ProviderSource::Path));
    }

    #[test]
    fn npm_discovery_scans_valid_packages_and_blocks_escape() {
        let tmp = tempfile::tempdir().unwrap();
        let node_modules = tmp.path().join("npm_global/lib/node_modules");
        let gemini_dir = node_modules.join("@google/gemini-cli");
        make_file(&gemini_dir.join("package.json"), r#"{"name":"@google/gemini-cli","version":"0.4.2","bin":{"gemini-cli":"bin/gemini.js"}}"#, 0o644);
        make_file(&gemini_dir.join("bin/gemini.js"), "#!/usr/bin/env node\n", 0o755);
        make_file(&tmp.path().join("outside.sh"), "#!/bin/sh\n", 0o755);
        make_file(&node_modules.join("pi-acp/package.json"), r#"{"name":"pi-acp","version":"1.0.0","bin":"../../../../outside.sh"}"#, 0o644);
        let env = DiscoveryEnv { runtime_id: "termux-test".to_owned(), home_dir: tmp.path().to_path_buf(), path_dirs: Vec::new(), npm_roots: vec![node_modules] };
        let found = discover_local_providers(&env);
        assert_eq!(found.len(), 1);
        assert_eq!((found[0].registry_id.as_deref(), found[0].version.as_deref(), found[0].source), (Some("gemini"), Some("0.4.2"), ProviderSource::Npm));
        assert_eq!(found[0].command.last().map(String::as_str), Some("--acp"));
    }

    #[test]
    fn manual_and_managed_configs_take_precedence_over_discovered() {
        let tmp = tempfile::tempdir().unwrap();
        let bin_dir = tmp.path().join("bin");
        for bin in ["gemini", "codex-acp", "opencode"] { make_file(&bin_dir.join(bin), "#!/bin/sh\n", 0o755); }
        let env = DiscoveryEnv { runtime_id: "linux-arm64".to_owned(), home_dir: tmp.path().to_path_buf(), path_dirs: vec![bin_dir], npm_roots: Vec::new() };
        let service = AcpDiscoveryService::with_env(tmp.path().to_path_buf(), env);
        let manual = manual_provider("provider:manual:custom-gemini", "My Gemini", &["/custom/gemini", "--acp"], Some("gemini"));
        service.mutate_registry(RegistryMutationReq { providers: Vec::new(), action: "upsert".to_owned(), id: None, provider: Some(manual) }).unwrap();
        let mut managed = manual_provider("provider:managed:codex", "Managed Codex", &["/opt/managed/codex-acp"], Some("codex-acp"));
        managed.managed_install_dir = Some("/opt/managed".to_owned());
        managed.detected_runtime_id = Some("linux-arm64".to_owned());
        service.mutate_registry(RegistryMutationReq { providers: Vec::new(), action: "upsert".to_owned(), id: None, provider: Some(managed) }).unwrap();

        let resp = service.discover_merged(None).unwrap();
        assert_eq!((resp.saved_count, resp.discovered_count, resp.providers.len()), (2, 1, 3));
        assert_eq!((resp.providers[0].id.as_str(), resp.providers[0].command[0].as_str()), ("provider:manual:custom-gemini", "/custom/gemini"));
        assert_eq!(resp.providers[1].source, ProviderSource::Managed);
        assert_eq!((resp.providers[2].registry_id.as_deref(), resp.providers[2].source), (Some("opencode"), ProviderSource::Path));
    }

    #[test]
    fn registry_atomic_persistence_round_trip() {
        let tmp = tempfile::tempdir().unwrap();
        let service = AcpDiscoveryService::new(tmp.path().to_path_buf());
        let mut custom = manual_provider("", "Custom ACP", &["/usr/local/bin/my-acp", "--stdio"], None);
        custom.directory = "/workspace".to_owned();
        custom.environment.insert("FOO".to_owned(), "bar".to_owned());

        let created = service.mutate_registry(RegistryMutationReq { providers: Vec::new(), action: "upsert".to_owned(), id: None, provider: Some(custom) }).unwrap();
        let id = created.providers[0].id.clone();
        assert!(id.starts_with("provider:manual:") && service.registry_path().is_file());
        let reloaded = AcpDiscoveryService::new(tmp.path().to_path_buf()).load_registry().unwrap();
        assert_eq!(reloaded.providers, created.providers);

        let mut edited = reloaded.providers[0].clone();
        edited.name = "Custom ACP v2".to_owned();
        let updated = service.mutate_registry(RegistryMutationReq { providers: Vec::new(), action: "upsert".to_owned(), id: None, provider: Some(edited) }).unwrap();
        assert_eq!(updated.providers[0].name, "Custom ACP v2");

        let after_delete = service.mutate_registry(RegistryMutationReq { providers: Vec::new(), action: "delete".to_owned(), id: Some(id), provider: None }).unwrap();
        assert!(after_delete.providers.is_empty());
        assert!(AcpDiscoveryService::new(tmp.path().to_path_buf()).load_registry().unwrap().providers.is_empty());
    }
    #[test]
    fn legacy_import_is_atomic_one_time_and_preserves_native_registry_and_mcp() {
        let tmp = tempfile::tempdir().unwrap();
        let service = AcpDiscoveryService::new(tmp.path().to_path_buf());
        let mut native = manual_provider("provider:existing", "Native", &["native-acp"], None);
        native.mcp_servers = vec![serde_json::json!({"name":"files","command":"files-mcp","args":["--stdio"]})];
        service.mutate_registry(RegistryMutationReq { action:"upsert".into(), provider:Some(native.clone()), id:None, providers:Vec::new() }).unwrap();
        let stale = manual_provider("provider:existing", "Stale local", &["stale-cli"], None);
        let new = manual_provider("provider:new", "New", &["new-cli"], None);
        let mut invalid = manual_provider("provider:invalid", "Invalid", &["bad-cli"], None);
        invalid.mcp_servers = vec![serde_json::json!("not an object")];
        let request = |providers| RegistryMutationReq { action:"importAndroidLegacy".into(), provider:None, id:None, providers };
        assert!(service.mutate_registry(request(vec![new.clone(),invalid])).is_err());
        let unaffected = service.load_registry().unwrap();
        assert!(!unaffected.legacy_android_imported);
        assert_eq!(unaffected.providers, vec![native.clone()]);
        let imported = service.mutate_registry(request(vec![stale,new])).unwrap();
        assert!(imported.legacy_android_imported);
        assert_eq!(imported.providers.len(), 2);
        assert_eq!(imported.providers[0], native);
        let again = service.mutate_registry(request(vec![manual_provider("provider:later", "Later", &["later-cli"], None)])).unwrap();
        assert_eq!(again, imported);
        assert_eq!(AcpDiscoveryService::new(tmp.path().to_path_buf()).load_registry().unwrap(), imported);
    }

    #[test]
    fn managed_unregister_compares_native_row_and_preserves_other_references() {
        let temp=tempfile::tempdir().unwrap();
        let service=AcpDiscoveryService::new(temp.path().to_path_buf());
        let a: AcpProviderConfig=serde_json::from_value(json!({"id":"provider:a","name":"a","command":["/shared/agent/v1/agent"],"managedInstallDir":"/shared/agent","source":"managed"})).unwrap();
        let mut other=a.clone();other.id="provider:b".into();
        let upsert=|provider|RegistryMutationReq{action:"upsert".into(),provider:Some(provider),providers:vec![],id:None};
        service.mutate_registry(upsert(a.clone())).unwrap();
        service.mutate_registry(upsert(other.clone())).unwrap();
        let mut updated=a.clone();updated.command[0]="/shared/agent/v2/agent".into();
        service.mutate_registry(upsert(updated.clone())).unwrap();
        let remove=|expected:AcpProviderConfig|RegistryMutationReq{action:"delete".into(),id:Some(expected.id.clone()),provider:Some(expected),providers:vec![]};
        assert_eq!(service.mutate_registry(remove(a)).unwrap_err().kind(),io::ErrorKind::PermissionDenied);
        assert_eq!(service.load_registry().unwrap().providers.len(),2);
        let after=service.mutate_registry(remove(updated)).unwrap();
        assert_eq!(after.providers,vec![other]);
    }

}
