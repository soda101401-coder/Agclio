//! Environment-local OpenCode v2 overlay. The CLI still owns authentication and execution.
//! Existing Go-format files are retained; a private redo record makes three-file updates recoverable.
use axum::{extract::State, http::{header, StatusCode}, response::{IntoResponse, Response}, routing::post, Json, Router};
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
struct ConfigState { base: PathBuf, lock: Arc<Mutex<()>> }
#[derive(Deserialize)]
struct Command {
    #[serde(default)] distro: String,
    #[serde(default)] runtime: String,
    #[serde(default)] home_identity: String,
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
    let meta = fs::symlink_metadata(&home)?;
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
    let after = fs::symlink_metadata(&home)?;
    if after.dev() != meta.dev() || after.ino() != meta.ino() || dir.canonicalize()? != dir {
        return Err(err("Termux HOME changed during ownership check"));
    }
    Ok((dir, owner))
}

fn command_directory(state: &ConfigState, c: &Command) -> io::Result<(PathBuf, Option<File>)> {
    match c.runtime.as_str() {
        "" | "linux" if c.home_identity.is_empty() => Ok((directory(&state.base, &c.distro)?, None)),
        "termux" if c.distro.is_empty() => termux_directory(&state.base, &c.home_identity).map(|(dir, lock)| (dir, Some(lock))),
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
fn model_request(state: &ConfigState, c: Command) -> io::Result<(PathBuf,String,String,bool,Option<File>)> {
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
async fn command(State(state): State<ConfigState>, Json(command): Json<Command>) -> Response {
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
        Ok(Ok(body)) => (StatusCode::OK, body),
        // Do not echo paths, provider credentials or raw JSON in diagnostics.
        Ok(Err(e)) if e.kind()==io::ErrorKind::InvalidData => (StatusCode::BAD_REQUEST, json!({"success":false,"error":e.to_string()})),
        _ => (StatusCode::INTERNAL_SERVER_ERROR, json!({"success":false,"error":"OpenCode config I/O failed; retry to recover pending update"})),
    };
    (code, [(header::CACHE_CONTROL,"no-store")], Json(body)).into_response()
}
pub(crate) fn routes<S: Clone + Send + Sync + 'static>(home: PathBuf) -> Router<S> {
    Router::new().route("/api/local/opencode/config", post(command))
        .with_state(ConfigState { base: home.canonicalize().unwrap_or(home).join("linux-runtimes"), lock: Arc::new(Mutex::new(())) })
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
        let state = ConfigState { base, lock: Arc::new(Mutex::new(())) };
        let reply = run(&state, Command { distro:"ubuntu".into(), runtime:String::new(), home_identity:String::new(), action:"providers.update".into(), id:"custom".into(), value:json!({"name":"B","base_url":"https://example.org/v1","models":[{"id":"m"}]}) }).unwrap();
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
        let state = ConfigState { base, lock: Arc::new(Mutex::new(())) };
        assert!(run(&state, Command { distro:"ubuntu".into(), runtime:String::new(), home_identity:String::new(), action:"mcp.delete".into(), id:"test".into(), value:Value::Null }).is_err());
        assert_eq!(fs::read(config.join(MCP)).unwrap(), b"{invalid");
    }
}
