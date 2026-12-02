//! Environment-local OpenCode v2 overlay. The CLI still owns authentication and execution.
//! Existing Go-format files are retained; a private redo record makes three-file updates recoverable.
use crate::opencode_proxy::OpenCodeProxy;
use axum::{extract::State, http::{header, HeaderMap, StatusCode}, response::{IntoResponse, Response}, routing::post, Extension, Json, Router};
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use std::{fs::{self, File, OpenOptions}, io::{self, Read, Write}, os::{fd::AsRawFd, unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt}}, path::{Path, PathBuf}, sync::{Arc, Mutex}, time::{SystemTime, UNIX_EPOCH}};

const LIMIT: u64 = 8 * 1024 * 1024;
const PROVIDERS: &str = "custom_providers.json";
const MCP: &str = "mcp_servers.json";
const CONFIG: &str = "opencode.json";
const JOURNAL: &str = ".agclio-config-redo.json";
const BUILTIN: &[&str] = &["opencode","openrouter","openai","anthropic","google","google-vertex","azure","amazon-bedrock","github-copilot","groq","mistral","deepseek","xai","togetherai","fireworks-ai","cerebras","deepinfra","huggingface","ollama","lmstudio","vercel","zai","moonshotai","alibaba","perplexity","cohere","nvidia","gitlab"];

#[derive(Clone)]
pub(crate) struct ConfigState {
    base: PathBuf,
    lock: Arc<Mutex<()>>,
    termux_owner: Arc<Mutex<Option<TermuxOwner>>>,
    remote: Option<(PathBuf,Arc<File>)>,
}

impl ConfigState {
    pub(crate) fn local(home: PathBuf) -> Self {
        Self { base: home.canonicalize().unwrap_or(home).join("linux-runtimes"),
            lock: Arc::new(Mutex::new(())), termux_owner: Arc::new(Mutex::new(None)), remote: None }
    }

    pub(crate) fn termux_owner(&self, identity: &str, record: &str, acquire: bool) -> io::Result<()> {
        let command = Command {
            distro: String::new(), runtime: "termux".into(), home_identity: identity.into(),
            owner_record: record.into(), id: String::new(), value: Value::Null,
            action: if acquire { "owner.acquire" } else { "owner.release" }.into(),
        };
        run(self, command).map(|_| ())
    }

    pub(crate) fn prepare(&self, runtime: &str, identity: Option<&str>) -> io::Result<()> {
        let (runtime, distro) = match identity {
            Some(_) if runtime == "app:termux" => ("termux", ""),
            None => ("linux", runtime.strip_prefix("app:linux:").ok_or_else(|| err("Invalid OpenCode runtime"))?),
            _ => return Err(err("Invalid OpenCode runtime")),
        };
        run(self, Command {
            distro: distro.into(), runtime: runtime.into(), home_identity: identity.unwrap_or_default().into(),
            owner_record: String::new(), action: "prepare".into(), id: String::new(), value: Value::Null,
        }).map(|_| ())
    }
}
struct TermuxOwner {
    identity: String,
    record: String,
    dir: PathBuf,
    lease: Arc<File>,
}
const OWNER_MARKER: &str = ".opencode-rust-owner.json";
#[derive(Deserialize)]
struct Command {
    #[serde(default)] distro: String,
    #[serde(default)] runtime: String,
    #[serde(default)] home_identity: String,
    #[serde(default)] owner_record: String,
    action: String,
    #[serde(default)] id: String,
    #[serde(default)] value: Value,
}
#[derive(Serialize, Deserialize)]
struct Snapshot { providers: Vec<Value>, mcp: Map<String, Value>, config: Map<String, Value> }

fn err(message: &'static str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, message) }
fn valid_id(id: &str, max: usize, lowercase: bool) -> bool {
    !id.is_empty() && id.len() <= max && id.as_bytes()[0].is_ascii_alphanumeric() &&
        id.bytes().all(|b| (b.is_ascii_alphanumeric() && (!lowercase || !b.is_ascii_uppercase())) || b == b'-' || b == b'_')
}
fn directory(base: &Path, distro: &str) -> io::Result<PathBuf> {
    if !valid_id(distro, 80, true) { return Err(err("Invalid Linux environment")); }
    let root = base.join(distro).join("rootfs");
    if !root.is_dir() || root.canonicalize()? != root { return Err(err("Linux rootfs unavailable or redirected")); }
    let mut dir = root;
    for part in ["root", ".antigem_bridge", "opencode"] {
        dir.push(part);
        if !dir.exists() && part != "root" {
            match fs::create_dir(&dir) {
                Ok(()) => fs::set_permissions(&dir, fs::Permissions::from_mode(0o700))?,
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {},
                Err(e) => return Err(e),
            }
        }
        if !dir.is_dir() || dir.canonicalize()? != dir { return Err(err("OpenCode directory redirected")); }
    }
    Ok(dir)
}
// Termux shares the legacy HOME. Never accept an arbitrary caller-provided path.
fn termux_directory(base: &Path, identity: &str) -> io::Result<(PathBuf, File)> {
    let home = base.parent().ok_or_else(|| err("Missing host HOME"))?.join("home");
    owned_directory(&home, identity)
}
fn owned_directory(home:&Path,identity:&str)->io::Result<(PathBuf,File)> {
    let meta = fs::symlink_metadata(home)?;
    if !meta.is_dir() || home.canonicalize()? != home || meta.uid() != unsafe { libc::geteuid() } ||
        identity != format!("{}:{}", meta.dev(), meta.ino()) {
        return Err(err("Termux HOME identity changed"));
    }
    let parent = home.join(".antigem_bridge");
    let dir = parent.join("opencode");
    for path in [&parent, &dir] {
        match fs::create_dir(path) {
            Ok(()) => fs::set_permissions(path, fs::Permissions::from_mode(0o700))?,
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {},
            Err(e) => return Err(e),
        }
        let info = fs::symlink_metadata(path)?;
        if !info.is_dir() || info.uid() != meta.uid() || path.canonicalize()? != *path {
            return Err(err("Termux OpenCode directory redirected"));
        }
    }
    let owner = OpenOptions::new().create(true).read(true).write(true).mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(parent.join(".opencode-owner.lock"))?;
    let info = owner.metadata()?;
    if !info.is_file() || info.uid() != meta.uid() || info.nlink() != 1 || info.mode() & 0o077 != 0 {
        return Err(err("Invalid Termux OpenCode owner lock"));
    }
    if unsafe { libc::flock(owner.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
        return Err(err("Termux OpenCode is owned by the legacy bridge or another operation"));
    }
    let after = fs::symlink_metadata(home)?;
    if after.dev() != meta.dev() || after.ino() != meta.ino() || dir.canonicalize()? != dir {
        return Err(err("Termux HOME changed during ownership check"));
    }
    Ok((dir, owner))
}

fn record_id(id: &str) -> bool {
    id.len() == 32 && id.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}
fn owner_marker(dir: &Path) -> io::Result<PathBuf> {
    Ok(dir.parent().ok_or_else(|| err("Missing OpenCode parent"))?.join(OWNER_MARKER))
}
fn previous_owner(dir: &Path) -> io::Result<Option<String>> {
    let value = read_json(&owner_marker(dir)?, Value::Null)?;
    if value.is_null() {
        // An existing null/malformed record is not proof of a clean handoff.
        return match fs::symlink_metadata(owner_marker(dir)?) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
            _ => Err(err("Invalid OpenCode owner marker")),
        };
    }
    let id = value["record"].as_str().filter(|s| record_id(s))
        .ok_or_else(|| err("Invalid OpenCode owner marker"))?;
    Ok(Some(id.to_owned()))
}
fn execution_snapshot(state: &ConfigState, id: &str) -> io::Result<Value> {
    if !record_id(id) { return Err(err("Invalid OpenCode execution record")); }
    let files = state.base.parent().ok_or_else(|| err("Missing host HOME"))?;
    let dir = files.join("runtime-stdio").join(id);
    if !dir.is_dir() || dir.canonicalize()? != dir { return Err(err("OpenCode execution record unavailable")); }
    let core = std::env::var_os("AGCLIO_RUNTIME_CORE").ok_or_else(|| err("Rust runtime core unavailable"))?;
    let output = std::process::Command::new(core).env_clear()
        .arg("session-status-v1").arg(&dir).output()?;
    if !output.status.success() || output.stdout.len() > 4096 { return Err(err("OpenCode cleanup query failed")); }
    let v: Value = serde_json::from_slice(&output.stdout).map_err(|_| err("Invalid OpenCode cleanup record"))?;
    if v["id"].as_str() != Some(id) || v["transport"] != "stdio-v1" {
        return Err(err("OpenCode execution identity mismatch"));
    }
    Ok(v)
}
fn cleanup_proved(state: &ConfigState, id: &str) -> io::Result<()> {
    let v = execution_snapshot(state, id)?;
    let code = v["exit_code"].as_i64();
    if v["id"].as_str() != Some(id) || v["transport"] != "stdio-v1" ||
        v["revision"].as_u64().unwrap_or(0) < 3 || v["cleanup_confirmed"] != true ||
        v["lease_inactive"] != true ||
        !code.is_some_and(|c| (0..=255).contains(&c) && c != 125) ||
        !(v["phase"] == "exited" || (v["phase"] == "cancelled" && code == Some(143))) {
        return Err(err("OpenCode execution cleanup is not confirmed"));
    }
    Ok(())
}
// An interrupted acquire may have committed ownership before Android
// received its response. Reclaim only the exact, durably cleaned owner.
fn retire_confirmed_termux_owner(state: &ConfigState, owner: &TermuxOwner, identity: &str) -> io::Result<()> {
    let home = state.base.parent().ok_or_else(|| err("Missing host HOME"))?.join("home");
    let meta = fs::symlink_metadata(&home)?;
    if owner.identity != identity || !meta.is_dir() ||
        format!("{}:{}", meta.dev(), meta.ino()) != identity ||
        owner.dir.canonicalize()? != owner.dir ||
        Arc::strong_count(&owner.lease) != 1 ||
        previous_owner(&owner.dir)?.as_deref() != Some(owner.record.as_str()) {
        return Err(err("OpenCode service owner changed or configuration operation in progress"));
    }
    cleanup_proved(state, &owner.record)?;
    remove_owner_marker(&owner.dir)
}
fn termux_owner_command(state: &ConfigState, c: &Command) -> io::Result<Value> {
    if c.runtime != "termux" || !c.distro.is_empty() || !record_id(&c.owner_record) {
        return Err(err("Invalid OpenCode owner scope"));
    }
    let mut current = state.termux_owner.lock().map_err(|_| err("OpenCode owner unavailable"))?;
    if c.action == "owner.acquire" {
        if let Some(owner) = current.as_ref() {
            if owner.record == c.owner_record && owner.identity == c.home_identity {
                return Ok(json!({"success":true}));
            }
            retire_confirmed_termux_owner(state, owner, &c.home_identity)?;
            *current = None;
        }
        let (dir, lease) = termux_directory(&state.base, &c.home_identity)?;
        if let Some(old) = previous_owner(&dir)? {
            cleanup_proved(state, &old)?;
        }
        // The supervisor has registered, but Android has not sent its launch frame.
        // No ownership marker is created for a process that was never registered.
        let snapshot = execution_snapshot(state, &c.owner_record)?;
        if snapshot["phase"] != "launching" || snapshot["revision"] != 1 ||
            snapshot["lease_inactive"] != false {
            return Err(err("OpenCode supervisor is not awaiting admission"));
        }
        // Android prepares the overlay before starting the supervisor. Only
        // recover a transaction or initialize missing config during admission.
        if !dir.join(CONFIG).is_file() || dir.join(JOURNAL).try_exists()? {
            let mut config = load(&dir)?;
            if !dir.join(CONFIG).is_file() {
                let old_ids: Vec<String> = config.providers.iter().filter_map(|p| p["id"].as_str().map(str::to_owned)).collect();
                let old_mcp: Vec<String> = config.mcp.keys().cloned().collect();
                regenerate(&mut config, &old_ids, &old_mcp)?;
                save(&dir, &config)?;
            }
        }
        let snapshot = execution_snapshot(state, &c.owner_record)?;
        if snapshot["phase"] != "launching" || snapshot["revision"] != 1 ||
            snapshot["lease_inactive"] != false {
            return Err(err("OpenCode supervisor admission expired"));
        }
        write_json(&owner_marker(&dir)?, &json!({"record":c.owner_record}))?;
        *current = Some(TermuxOwner { identity:c.home_identity.clone(), record:c.owner_record.clone(), dir, lease:Arc::new(lease) });
    } else {
        // A host restart may have released flock, but never the durable marker.
        if current.is_none() {
            let (dir, _lease) = termux_directory(&state.base, &c.home_identity)?;
            match previous_owner(&dir)? {
                None => return Ok(json!({"success":true})),
                Some(id) if id == c.owner_record => {
                    cleanup_proved(state, &id)?;
                    remove_owner_marker(&dir)?;
                    return Ok(json!({"success":true}));
                }
                _ => return Err(err("OpenCode owner changed")),
            }
        }
        let owner = current.as_ref().ok_or_else(|| err("OpenCode service owner unavailable"))?;
        if owner.record != c.owner_record || owner.identity != c.home_identity ||
            Arc::strong_count(&owner.lease) != 1 {
            return Err(err("OpenCode owner changed or configuration operation in progress"));
        }
        retire_confirmed_termux_owner(state, owner, &c.home_identity)?;
        *current = None;
    }
    Ok(json!({"success":true}))
}
fn remove_owner_marker(dir: &Path) -> io::Result<()> {
    let marker = owner_marker(dir)?;
    fs::remove_file(&marker)?;
    File::open(marker.parent().ok_or_else(|| err("Missing owner directory"))?)?.sync_all()
}
fn command_directory(state: &ConfigState, c: &Command) -> io::Result<(PathBuf, Option<Arc<File>>)> {
    if let Some((dir,lease))=&state.remote {
        if !c.runtime.is_empty() || !c.distro.is_empty() || !c.home_identity.is_empty() || !c.owner_record.is_empty() ||
            dir.canonicalize()?!=*dir {return Err(err("Invalid remote OpenCode configuration scope"));}
        return Ok((dir.clone(),Some(lease.clone())));
    }
    match c.runtime.as_str() {
        "" | "linux" if c.home_identity.is_empty() && c.owner_record.is_empty() =>
            Ok((directory(&state.base, &c.distro)?, None)),
        "termux" if c.distro.is_empty() => {
            let mut current = state.termux_owner.lock().map_err(|_| err("OpenCode owner unavailable"))?;
            if c.action == "prepare" && c.owner_record.is_empty() {
                if let Some(owner) = current.as_ref() {
                    retire_confirmed_termux_owner(state, owner, &c.home_identity)?;
                    *current = None;
                }
            }
            if let Some(owner) = current.as_ref() {
                if owner.record != c.owner_record || owner.identity != c.home_identity ||
                    previous_owner(&owner.dir)?.as_deref() != Some(owner.record.as_str()) {
                    return Err(err("OpenCode service ownership changed"));
                }
                let home = state.base.parent().ok_or_else(|| err("Missing host HOME"))?.join("home");
                let meta = fs::symlink_metadata(&home)?;
                if !meta.is_dir() || format!("{}:{}",meta.dev(),meta.ino()) != owner.identity ||
                    owner.dir.canonicalize()? != owner.dir {
                    return Err(err("Termux HOME changed"));
                }
                return Ok((owner.dir.clone(), Some(owner.lease.clone())));
            }
            if !c.owner_record.is_empty() { return Err(err("OpenCode service owner unavailable")); }
            let (dir, lease) = termux_directory(&state.base, &c.home_identity)?;
            if let Some(id) = previous_owner(&dir)? {
                cleanup_proved(state, &id)?;
                remove_owner_marker(&dir)?;
            }
            Ok((dir, Some(Arc::new(lease))))
        }
        _ => Err(err("Invalid OpenCode runtime scope")),
    }
}

fn read_json(path: &Path, default: Value) -> io::Result<Value> {
    let file = match OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path) {
        Ok(f) => f,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(default),
        Err(e) => return Err(e),
    };
    let meta = file.metadata()?;
    if !meta.is_file() || meta.len() > LIMIT { return Err(err("Invalid OpenCode config file")); }
    let mut bytes = Vec::new();
    file.take(LIMIT + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > LIMIT { return Err(err("OpenCode config too large")); }
    serde_json::from_slice(&bytes).map_err(|_| err("Invalid OpenCode JSON; existing data retained"))
}
fn write_json(path: &Path, value: &impl Serialize) -> io::Result<()> {
    write_json_limit(path, value, LIMIT)
}
pub(crate) fn write_json_limit(path: &Path, value: &impl Serialize, limit: u64) -> io::Result<()> {
    let bytes = serde_json::to_vec_pretty(value).map_err(|_| err("Invalid OpenCode config"))?;
    if bytes.len() as u64 > limit { return Err(err("OpenCode config too large")); }
    let parent = path.parent().ok_or_else(|| err("Invalid config path"))?;
    let stamp = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_nanos();
    let temp = parent.join(format!(".opencode-{}-{stamp}.tmp", std::process::id()));
    let mut file = OpenOptions::new().create_new(true).mode(0o600).write(true).open(&temp)?;
    let result = (|| {
        file.write_all(&bytes)?;
        file.sync_all()?;
        drop(file);
        fs::rename(&temp, path)?;
        File::open(parent)?.sync_all()
    })();
    if result.is_err() { let _ = fs::remove_file(&temp); }
    result
}
fn apply(dir: &Path, snapshot: &Snapshot) -> io::Result<()> {
    write_json(&dir.join(PROVIDERS), &snapshot.providers)?;
    write_json(&dir.join(MCP), &snapshot.mcp)?;
    write_json(&dir.join(CONFIG), &snapshot.config)?;
    fs::remove_file(dir.join(JOURNAL))?;
    File::open(dir)?.sync_all()
}
fn load(dir: &Path) -> io::Result<Snapshot> {
    let redo = read_json(&dir.join(JOURNAL), Value::Null)?;
    if !redo.is_null() {
        let snapshot: Snapshot = serde_json::from_value(redo).map_err(|_| err("Invalid OpenCode recovery record"))?;
        apply(dir, &snapshot)?;
    }
    let p = read_json(&dir.join(PROVIDERS), json!([]))?;
    // Go serializes a nil slice as null.
    let providers = if p.is_null() { vec![] } else { p.as_array().cloned().ok_or_else(|| err("Invalid provider list"))? };
    let m = read_json(&dir.join(MCP), json!({}))?;
    let mcp = m.as_object().cloned().ok_or_else(|| err("Invalid MCP config"))?;
    let config = read_json(&dir.join(CONFIG), json!({}))?.as_object().cloned().ok_or_else(|| err("Invalid overlay"))?;
    let mut ids = std::collections::HashSet::new();
    for provider in &providers {
        let id = provider["id"].as_str().ok_or_else(|| err("Invalid stored provider"))?;
        if !valid_id(id, 80, true) || !ids.insert(id) || !provider["models"].is_array() {
            return Err(err("Invalid stored provider"));
        }
    }
    Ok(Snapshot { providers, mcp, config })
}
fn public_provider(p: &Value) -> Value {
    let mut out = p.clone();
    let key = out.as_object_mut().and_then(|o| o.remove("api_key")).and_then(|v| v.as_str().map(str::to_owned)).unwrap_or_default();
    out["has_api_key"] = json!(!key.is_empty());
    if key.chars().count() > 4 {
        let tail: String = key.chars().rev().take(4).collect::<Vec<_>>().into_iter().rev().collect();
        out["api_key_hint"] = json!(format!("…{tail}"));
    }
    out
}
fn http_url(s: &str) -> bool {
    url::Url::parse(s).is_ok_and(|u| matches!(u.scheme(), "http" | "https") && u.host_str().is_some() && u.username().is_empty() && u.password().is_none())
}
fn normalize_provider(value: Value) -> io::Result<Value> {
    let mut p = value.as_object().cloned().ok_or_else(|| err("Invalid provider"))?;
    let name = p.get("name").and_then(Value::as_str).unwrap_or("").trim().to_owned();
    let base = p.get("base_url").and_then(Value::as_str).unwrap_or("").trim().trim_end_matches('/').to_owned();
    let kind = p.get("kind").and_then(Value::as_str).filter(|s| !s.is_empty()).unwrap_or("openai").to_owned();
    if name.is_empty() || !http_url(&base) || !matches!(kind.as_str(), "openai" | "anthropic") { return Err(err("Invalid provider name, kind or URL")); }
    let mut seen = std::collections::HashSet::new();
    let mut models = Vec::new();
    for model in p.get("models").and_then(Value::as_array).ok_or_else(|| err("Add at least one model"))? {
        let id = model["id"].as_str().unwrap_or("").trim();
        if id.is_empty() || !seen.insert(id.to_owned()) { continue; }
        let mut m = model.clone();
        m["id"] = json!(id);
        if let Some(o) = m.as_object_mut() { o.remove("detected"); }
        models.push(m);
    }
    if models.is_empty() { return Err(err("Add at least one model")); }
    p.insert("name".into(), json!(name)); p.insert("base_url".into(), json!(base));
    p.insert("kind".into(), json!(kind)); p.insert("models".into(), json!(models));
    p.remove("has_api_key"); p.remove("api_key_hint");
    Ok(Value::Object(p))
}
fn provider_entry(p: &Value) -> Value {
    let anthropic = p["kind"] == "anthropic";
    let base = p["base_url"].as_str().unwrap_or("").trim_end_matches('/');
    let key = p["api_key"].as_str().filter(|s| !s.is_empty()).unwrap_or("none");
    let mut models = Map::new();
    for m in p["models"].as_array().into_iter().flatten() {
        let Some(id) = m["id"].as_str() else { continue; };
        let mut entry = json!({"capabilities":{"tools":m["no_tools"].as_bool()!=Some(true),"input":if m["images"].as_bool()==Some(true) {vec!["text","image"]} else {vec!["text"]},"output":["text"]}});
        if let Some(name) = m["name"].as_str().filter(|s| !s.is_empty()) { entry["name"] = json!(name); }
        let mut limit = Map::new();
        for (source, target) in [("context_length","context"),("max_output_tokens","output")] {
            if let Some(n) = m[source].as_u64().filter(|n| *n > 0) { limit.insert(target.into(), json!(n)); }
        }
        if !limit.is_empty() { entry["limit"] = Value::Object(limit); }
        if !anthropic && m["reasoning"].as_bool()==Some(true) {
            let openrouter = url::Url::parse(base).ok().and_then(|u| u.host_str().map(str::to_owned))
                .is_some_and(|h| h == "openrouter.ai" || h.ends_with(".openrouter.ai"));
            entry["compatibility"] = json!({"reasoningField":if openrouter {"reasoning"} else {"reasoning_content"}});
        }
        models.insert(id.to_owned(), entry);
    }
    let mut entry = json!({"name":p["name"],"package":if anthropic {"@opencode/ai/providers/anthropic-compatible"} else {"@opencode/ai/providers/openai-compatible"},
        "settings":{"baseURL":base,"apiKey":key},"models":models});
    if p["headers"].is_object() { entry["headers"] = p["headers"].clone(); }
    entry
}
fn object_field<'a>(object: &'a mut Map<String, Value>, key: &str) -> io::Result<&'a mut Map<String, Value>> {
    object.entry(key.to_owned()).or_insert_with(|| json!({})).as_object_mut().ok_or_else(|| err("Unexpected overlay format"))
}
fn regenerate(s: &mut Snapshot, old_ids: &[String], old_mcp: &[String]) -> io::Result<()> {
    s.config.entry("$schema".to_owned()).or_insert_with(|| json!("https://opencode.ai/config.json"));
    let providers = object_field(&mut s.config, "providers")?;
    for id in old_ids { providers.remove(id); }
    for p in &s.providers {
        let id = p["id"].as_str().ok_or_else(|| err("Invalid provider"))?;
        if providers.contains_key(id) { return Err(err("Provider conflicts with unmanaged overlay entry")); }
        providers.insert(id.to_owned(), provider_entry(p));
    }
    let mcp = object_field(&mut s.config, "mcp")?;
    let servers = object_field(mcp, "servers")?;
    for name in old_mcp { servers.remove(name); }
    for (name, config) in &s.mcp {
        if servers.contains_key(name) { return Err(err("MCP conflicts with unmanaged overlay entry")); }
        servers.insert(name.clone(), config.clone());
    }
    Ok(())
}
fn save(dir: &Path, s: &Snapshot) -> io::Result<()> {
    // Preflight all serialized sizes before recording a recoverable transaction.
    for v in [json!(s.providers), json!(s.mcp), json!(s.config), json!(s)] {
        if serde_json::to_vec_pretty(&v).map_err(|_| err("Invalid config"))?.len() as u64 > LIMIT {
            return Err(err("OpenCode config too large"));
        }
    }
    write_json(&dir.join(JOURNAL), s)?;
    apply(dir, s)
}
fn run(state: &ConfigState, c: Command) -> io::Result<Value> {
    let _guard = state.lock.lock().map_err(|_| err("OpenCode config lock unavailable"))?;
    if matches!(c.action.as_str(), "owner.acquire" | "owner.release") {
        if state.remote.is_some(){return Err(err("Remote OpenCode owner is fixed"));}
        return termux_owner_command(state, &c);
    }
    let (dir, _owner) = command_directory(state, &c)?;
    let mut s = load(&dir)?;
    let old_ids: Vec<String> = s.providers.iter().filter_map(|p| p["id"].as_str().map(str::to_owned)).collect();
    let old_mcp: Vec<String> = s.mcp.keys().cloned().collect();
    let result = match c.action.as_str() {
        "prepare" => {
            if !dir.join(CONFIG).is_file() {
                regenerate(&mut s, &old_ids, &old_mcp)?;
                save(&dir, &s)?;
            }
            return Ok(json!({"success":true}));
        }
        "providers.list" => return Ok(json!({"success":true,"providers":s.providers.iter().map(public_provider).collect::<Vec<_>>() })),
        "mcp.list" => return Ok(json!({"success":true,"servers":s.mcp})),
        "providers.add" | "providers.update" => {
            let mut p = normalize_provider(c.value)?;
            if c.action == "providers.update" {
                let i = s.providers.iter().position(|v| v["id"].as_str()==Some(c.id.as_str())).ok_or_else(|| err("No such provider"))?;
                p["id"] = json!(c.id);
                let key = p["api_key"].as_str().unwrap_or("").trim();
                p["api_key"] = match key { "" => s.providers[i]["api_key"].clone(), "-" => json!(""), _ => json!(key) };
                s.providers[i] = p.clone();
            } else {
                let mut id = p["id"].as_str().unwrap_or("").to_owned();
                if id.is_empty() {
                    id = p["name"].as_str().unwrap_or("").to_ascii_lowercase().split(|c: char| !c.is_ascii_alphanumeric()).filter(|s| !s.is_empty()).collect::<Vec<_>>().join("-");
                    id.truncate(id.len().min(32));
                }
                if !valid_id(&id, 40, true) { return Err(err("Invalid provider ID")); }
                if BUILTIN.contains(&id.as_str()) || crate::opencode_models::reserved_provider(&dir, &id) { id.push_str("-custom"); }
                let base = id.clone();
                let mut n = 2;
                while old_ids.contains(&id) || BUILTIN.contains(&id.as_str()) || crate::opencode_models::reserved_provider(&dir, &id) ||
                    s.config.get("providers").and_then(|v| v.get(&id)).is_some() {
                    id = format!("{base}-{n}"); n += 1;
                }
                p["id"] = json!(id);
                if p["api_key"].as_str()==Some("-") { p["api_key"] = json!(""); }
                s.providers.push(p.clone());
            }
            s.providers.sort_by_key(|p| p["name"].as_str().unwrap_or("").to_lowercase());
            json!({"success":true,"provider":public_provider(&p)})
        }
        "providers.delete" => {
            let i = s.providers.iter().position(|v| v["id"].as_str()==Some(c.id.as_str())).ok_or_else(|| err("No such provider"))?;
            s.providers.remove(i);
            json!({"success":true})
        }
        "mcp.put" => {
            if !valid_id(&c.id,64,false) { return Err(err("Invalid MCP name")); }
            let valid = match c.value["type"].as_str() {
                Some("remote") => c.value["url"].as_str().is_some_and(http_url),
                Some("local") => c.value["command"].as_array().is_some_and(|a| !a.is_empty() && a.iter().all(|v| v.as_str().is_some_and(|s| !s.contains('\0'))) && a[0].as_str().is_some_and(|s| !s.trim().is_empty())),
                _ => false,
            };
            if !valid { return Err(err("Invalid MCP configuration")); }
            s.mcp.insert(c.id, c.value);
            json!({"success":true})
        }
        "mcp.delete" => { s.mcp.remove(&c.id); json!({"success":true}) }
        _ => return Err(err("Unknown OpenCode config action")),
    };
    regenerate(&mut s, &old_ids, &old_mcp)?;
    save(&dir, &s)?;
    Ok(result)
}
fn model_request(state: &ConfigState, c: Command) -> io::Result<(PathBuf,String,String,bool,Option<Arc<File>>)> {
    let _guard=state.lock.lock().map_err(|_|err("OpenCode config lock unavailable"))?;
    let (dir,owner)=command_directory(state,&c)?;
    let s=load(&dir)?;
    let base=c.value["base_url"].as_str().unwrap_or("").trim().trim_end_matches('/').to_owned();
    if !http_url(&base) {return Err(err("Invalid provider URL"));}
    let kind=c.value["kind"].as_str().unwrap_or("openai");
    if !matches!(kind,"openai"|"anthropic") {return Err(err("Invalid provider kind"));}
    let mut key=c.value["api_key"].as_str().unwrap_or("").trim().to_owned();
    if key=="-" {key.clear();}
    else if key.is_empty() {
        if let Some(id)=c.value["id"].as_str().filter(|s|!s.is_empty()) {
            let p=s.providers.iter().find(|p|p["id"].as_str()==Some(id)).ok_or_else(||err("No such provider"))?;
            // Never send a retained credential to a different endpoint or auth scheme.
            if p["base_url"].as_str().unwrap_or("").trim_end_matches('/')==base && p["kind"].as_str().unwrap_or("openai")==kind {
                key=p["api_key"].as_str().unwrap_or("").to_owned();
            }
        }
    }
    Ok((dir,base,key,kind=="anthropic",owner))
}
async fn command(State(state): State<ConfigState>, proxy: Option<Extension<OpenCodeProxy>>,
    headers: HeaderMap, Json(command): Json<Command>) -> Response {
    let reload = headers.contains_key("x-agclio-opencode-generation")
        && matches!(command.action.as_str(), "providers.add" | "providers.update" | "providers.delete" | "mcp.put" | "mcp.delete");
    let result = if command.action=="models.fetch" {
        match tokio::task::spawn_blocking(move || model_request(&state,command)).await {
            Ok(Ok((dir,base,key,anthropic,owner))) => {
                let result = crate::opencode_models::discover(dir,base,key,anthropic).await;
                drop(owner);
                Ok(result)
            },
            Ok(Err(e))=>Ok(Err(e)),
            Err(e)=>Err(e),
        }
    } else {tokio::task::spawn_blocking(move || run(&state, command)).await};
    let (code, body) = match result {
        Ok(Ok(body)) => {
            let reload_failed = if reload {
                if let Some(Extension(proxy)) = proxy {
                    proxy.reload(&headers).await.is_err()
                } else {
                    false
                }
            } else {
                false
            };
            if reload_failed {
                (StatusCode::SERVICE_UNAVAILABLE, json!({"success":false,"error":"配置已保存，但 OpenCode 尚未重新加载；请重启 OpenCode 后检查。"}))
            } else {
                (StatusCode::OK, body)
            }
        },
        // Do not echo paths, provider credentials or raw JSON in diagnostics.
        Ok(Err(e)) if e.kind()==io::ErrorKind::InvalidData => (StatusCode::BAD_REQUEST, json!({"success":false,"error":e.to_string()})),
        _ => (StatusCode::INTERNAL_SERVER_ERROR, json!({"success":false,"error":"OpenCode config I/O failed; retry to recover pending update"})),
    };
    (code, [(header::CACHE_CONTROL,"no-store")], Json(body)).into_response()
}
// The Linux daemon holds the same Go-compatible owner lock throughout
// its lifetime. The HTTP API cannot select another HOME or runtime.
#[derive(Clone)]
pub(crate) struct RemoteConfig(ConfigState);
impl RemoteConfig {
    pub(crate) fn prepare(home:&Path)->io::Result<Self>{
        let home=home.canonicalize()?;
        let meta=home.metadata()?;
        let (dir,lease)=owned_directory(&home,&format!("{}:{}",meta.dev(),meta.ino()))?;
        if previous_owner(&dir)?.is_some(){return Err(err("Prior OpenCode runtime cleanup requires confirmation"));}
        let state=ConfigState{base:home,lock:Arc::new(Mutex::new(())),termux_owner:Arc::new(Mutex::new(None)),
            remote:Some((dir,Arc::new(lease)))};
        run(&state,Command{distro:String::new(),runtime:String::new(),home_identity:String::new(),
            owner_record:String::new(),action:"prepare".into(),id:String::new(),value:Value::Null})?;
        Ok(Self(state))
    }
    pub(crate) fn path(&self)->PathBuf{self.0.remote.as_ref().expect("fixed remote config").0.join(CONFIG)}
    pub(crate) fn routes<S:Clone+Send+Sync+'static>(self)->Router<S>{
        Router::new().route("/api/opencode/config",post(command))
            .layer(axum::extract::DefaultBodyLimit::max(2*1024*1024)).with_state(self.0)
    }
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(state: ConfigState, proxy: Option<OpenCodeProxy>) -> Router<S> {
    let routes = Router::new().route("/api/local/opencode/config", post(command))
        .with_state(state);
    match proxy {
        Some(proxy) => routes.layer(Extension(proxy)),
        None => routes,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn legacy_overlay_preserves_unmanaged_fields_and_keys() {
        let dir = tempfile::tempdir().unwrap();
        let base = dir.path().join("linux-runtimes");
        let config = base.join("ubuntu/rootfs/root/.antigem_bridge/opencode");
        fs::create_dir_all(&config).unwrap();
        write_json(&config.join(PROVIDERS), &json!([{"id":"custom","name":"A","kind":"openai","base_url":"https://example.org/v1","api_key":"secret1234","models":[{"id":"m"}]}])).unwrap();
        write_json(&config.join(CONFIG), &json!({"providers":{"custom":{},"user":{"name":"untouched"}},"other":true})).unwrap();
        let state = ConfigState { base, lock: Arc::new(Mutex::new(())), termux_owner: Arc::new(Mutex::new(None)), remote:None };
        let reply = run(&state, Command { distro:"ubuntu".into(), runtime:String::new(), home_identity:String::new(), owner_record:String::new(), action:"providers.update".into(), id:"custom".into(), value:json!({"name":"B","base_url":"https://example.org/v1","models":[{"id":"m"}]}) }).unwrap();
        assert!(reply["provider"].get("api_key").is_none());
        let saved = load(&config).unwrap();
        assert_eq!(saved.providers[0]["api_key"], "secret1234");
        assert_eq!(saved.config["providers"]["user"]["name"], "untouched");
        assert_eq!(saved.config["other"], true);
    }
    #[test]
    fn termux_scope_reuses_home_and_rejects_competing_owner() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path().join("home");
        fs::create_dir(&home).unwrap();
        let meta = home.metadata().unwrap();
        let identity = format!("{}:{}", meta.dev(), meta.ino());
        let base = tmp.path().join("linux-runtimes");
        let (dir, owner) = termux_directory(&base, &identity).unwrap();
        assert_eq!(dir, home.join(".antigem_bridge/opencode"));
        assert!(termux_directory(&base, &identity).is_err());
        drop(owner);
        assert!(termux_directory(&base, "wrong").is_err());
        assert!(termux_directory(&base, &identity).is_ok());
    }

    #[test]
    fn invalid_json_is_not_overwritten() {
        let dir = tempfile::tempdir().unwrap();
        let base = dir.path().join("linux-runtimes");
        let config = base.join("ubuntu/rootfs/root/.antigem_bridge/opencode");
        fs::create_dir_all(&config).unwrap();
        fs::write(config.join(MCP), b"{invalid").unwrap();
        let state = ConfigState { base, lock: Arc::new(Mutex::new(())), termux_owner: Arc::new(Mutex::new(None)), remote:None };
        assert!(run(&state, Command { distro:"ubuntu".into(), runtime:String::new(), home_identity:String::new(), owner_record:String::new(), action:"mcp.delete".into(), id:"test".into(), value:Value::Null }).is_err());
        assert_eq!(fs::read(config.join(MCP)).unwrap(), b"{invalid");
    }
}
