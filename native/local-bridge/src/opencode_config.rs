//! Edit the environment's native OpenCode v2 configuration directly.
use crate::opencode_proxy::OpenCodeProxy;
use axum::{extract::State, http::{header, HeaderMap, StatusCode}, response::{IntoResponse, Response}, routing::post, Extension, Json, Router};
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use std::{fs::{self, File, OpenOptions}, io::{self, Read, Write}, os::{fd::AsRawFd, unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt}}, path::{Path, PathBuf}, sync::{Arc, Mutex}, time::{SystemTime, UNIX_EPOCH}};

const LIMIT: u64 = 8 * 1024 * 1024;
const PROVIDERS: &str = "custom_providers.json";
const MCP: &str = "mcp_servers.json";
const CONFIG: &str = "opencode.json";
const JOURNAL: &str = ".agclio-config-redo.json";
const BUILTIN: &[&str] = &["opencode","openrouter","openai","anthropic","google","google-vertex","azure","amazon-bedrock","github-copilot","groq","mistral","deepseek","xai","togetherai","fireworks-ai","cerebras","deepinfra","huggingface","ollama","lmstudio","vercel","zai","moonshotai","alibaba","perplexity","cohere","nvidia","gitlab"];

#[derive(Clone)]
pub(crate) struct ConfigState {
    lock: Arc<Mutex<()>>,
    remote: Option<(PathBuf,Arc<File>)>,
}

impl ConfigState {
    pub(crate) fn local(_home: PathBuf) -> Self {
        Self { lock: Arc::new(Mutex::new(())), remote: None }
    }

    // Same configuration owner and lock as native MCP edits. Only project
    // credentials into the verified Android profile's private config directory.
    pub(crate) fn prepare_video(&self, directory: &Path,
        video: &crate::services::video_transport::VideoMcp) -> io::Result<()> {
        let Some(android) = crate::bootstrap::android() else { return Ok(()) };
        let Some(profile) = profile_for_config_directory(directory) else { return Ok(()) };
        let expected = android.files_dir.join("agent-data/profiles").join(profile)
            .join("xdg/config/opencode-agclio");
        let _guard = self.lock.lock().map_err(|_| err("OpenCode config lock unavailable"))?;
        if self.remote.is_some() || directory != expected || directory.canonicalize()? != expected {
            return Err(err("OpenCode configuration owner changed"));
        }
        let mut config = load(directory)?;
        let mcp = object_field(&mut config, "mcp")?;
        let Some(next) = video.transport(mcp.get("servers").unwrap_or(&Value::Null),
            crate::session_runtime::types::ProviderId::Opencode) else { return Ok(()) };
        let name = crate::services::video_transport::NAME;
        object_field(mcp, "servers")?.insert(name.into(), next.clone());
        write_json(&directory.join(CONFIG), &config)?;
        if load(directory)?.get("mcp").and_then(|v| v["servers"].get(name)) != Some(&next) {
            return Err(err("OpenCode video MCP write unconfirmed"));
        }
        Ok(())
    }

    pub(crate) fn prepare(&self, directory: PathBuf) -> io::Result<()> {
        run(self, Command { directory: Some(directory), action: "prepare".into(),
            id: String::new(), value: Value::Null, extra: Map::new() }).map(|_| ())
    }
}
#[derive(Deserialize)]
struct Command {
    #[serde(default)] directory: Option<PathBuf>,
    action: String,
    #[serde(default)] id: String,
    #[serde(default)] value: Value,
    #[serde(flatten)] extra: Map<String, Value>,
}

fn err(message: &'static str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, message) }
fn valid_id(id: &str, max: usize, lowercase: bool) -> bool {
    !id.is_empty() && id.len() <= max && id.as_bytes()[0].is_ascii_alphanumeric() &&
        id.bytes().all(|b| (b.is_ascii_alphanumeric() && (!lowercase || !b.is_ascii_uppercase())) || b == b'-' || b == b'_')
}
// Remote daemon retains its existing fixed-home compatibility lock.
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

pub(crate) fn profile_for_config_directory(path: &Path) -> Option<String> {
    if path.file_name()?.to_str()? != "opencode-agclio" {return None}
    let config=path.parent()?;if config.file_name()?.to_str()? != "config"{return None}
    let xdg=config.parent()?;if xdg.file_name()?.to_str()? != "xdg"{return None}
    let profile=xdg.parent()?;let profiles=profile.parent()?;
    if profiles.file_name()?.to_str()? != "profiles"||profiles.parent()?.file_name()?.to_str()? != "agent-data"{return None}
    let profile=profile.file_name()?.to_str()?;
    crate::session_runtime::types::SessionKey::validated(profile,crate::session_runtime::types::ProviderId::Opencode,"probe").ok().map(|k|k.profile)
}

fn command_directory(state: &ConfigState, c: &Command) -> io::Result<(PathBuf, Option<Arc<File>>)> {
    if let Some((dir, lease)) = &state.remote {
        if c.directory.is_some() || !c.extra.is_empty() {
            return Err(err("Remote OpenCode configuration uses the server-owned environment"));
        }
        return Ok((dir.clone(), Some(lease.clone())));
    }
    // Android supplies the actual environment directory and holds its use lease.
    let dir = c.directory.as_ref().filter(|path| path.is_absolute())
        .ok_or_else(|| err("Missing OpenCode configuration directory"))?;
    fs::DirBuilder::new().recursive(true).mode(0o700).create(dir)?;
    Ok((dir.clone(), None))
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
fn load(dir: &Path) -> io::Result<Map<String, Value>> {
    let path = dir.join(CONFIG);
    // Complete a pending legacy three-file transaction before retiring that format.
    let journal = dir.join(JOURNAL);
    if journal.try_exists()? {
        let redo = read_json(&journal, Value::Null)?;
        let config = redo.get("config").filter(|value| value.is_object())
            .ok_or_else(|| err("Invalid OpenCode recovery record"))?;
        write_json(&path, config)?;
        fs::remove_file(&journal)?;
    }
    if path.try_exists()? {
        return read_json(&path, json!({}))?.as_object().cloned()
            .ok_or_else(|| err("Invalid OpenCode configuration"));
    }
    // Older installations may have only the bridge-side lists. Convert once;
    // after the native file exists, those lists are never consulted or rewritten.
    let mut config = Map::new();
    config.insert("$schema".into(), json!("https://opencode.ai/config.json"));
    let legacy = read_json(&dir.join(PROVIDERS), json!([]))?;
    let providers = object_field(&mut config, "providers")?;
    let entries = if legacy.is_null() { &[][..] } else {
        legacy.as_array().ok_or_else(|| err("Invalid legacy provider list"))?.as_slice()
    };
    for provider in entries {
        let id = provider["id"].as_str().ok_or_else(|| err("Invalid stored provider"))?;
        providers.insert(id.to_owned(), provider_entry(provider));
    }
    let mcp = read_json(&dir.join(MCP), json!({}))?;
    if !mcp.is_object() { return Err(err("Invalid legacy MCP configuration")); }
    object_field(&mut config, "mcp")?.insert("servers".into(), mcp);
    write_json(&path, &config)?;
    Ok(config)
}

fn provider_projection(id: &str, entry: &Value) -> Option<Value> {
    let kind = match entry["package"].as_str()? {
        "@opencode/ai/providers/openai-compatible" => "openai",
        "@opencode/ai/providers/anthropic-compatible" => "anthropic",
        _ => return None,
    };
    let base = entry["settings"]["baseURL"].as_str()?;
    let models: Vec<Value> = entry["models"].as_object()?.iter().map(|(id, model)| {
        json!({"id":id, "name":model["name"], "context_length":model["limit"]["context"],
            "max_output_tokens":model["limit"]["output"],
            "images":model["capabilities"]["input"].as_array().is_some_and(|v| v.iter().any(|x| x == "image")),
            "no_tools":model["capabilities"]["tools"] == false,
            "reasoning":model["compatibility"]["reasoningField"].is_string()
                || model["capabilities"]["reasoning"].is_object()})
    }).collect();
    Some(json!({"id":id, "name":entry["name"].as_str().unwrap_or(id), "kind":kind,
        "base_url":base, "api_key":entry["settings"]["apiKey"].as_str().filter(|key| *key != "none").unwrap_or(""),
        "headers":entry["headers"], "models":models}))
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
// Preserve native fields that the app's compact provider editor does not expose.
fn update_provider(previous: Value, p: &Value) -> Value {
    let mut next = previous;
    let edited = provider_entry(p);
    for key in ["name", "package"] { next[key] = edited[key].clone(); }
    next["settings"]["baseURL"] = edited["settings"]["baseURL"].clone();
    if next["settings"].get("apiKey").is_some() || p["api_key"].as_str().is_some_and(|key| !key.is_empty()) {
        next["settings"]["apiKey"] = edited["settings"]["apiKey"].clone();
    }
    if let Some(headers) = edited.get("headers") { next["headers"] = headers.clone(); }
    else if let Some(object) = next.as_object_mut() { object.remove("headers"); }
    let mut models = Map::new();
    if let Some(entries) = edited["models"].as_object() {
        for (id, edit) in entries {
            let mut model = next["models"].get(id).cloned().filter(Value::is_object).unwrap_or_else(|| json!({}));
            if let Some(fields) = model.as_object_mut() {
                fields.remove("name");
                if let Some(value) = edit.get("name") { fields.insert("name".into(), value.clone()); }
            }
            for (group, keys) in [("limit", &["context", "output"][..]), ("compatibility", &["reasoningField"][..])] {
                for key in keys {
                    if let Some(value) = edit[group].get(*key) {
                        model[group][*key] = value.clone();
                    } else if let Some(fields) = model[group].as_object_mut() {
                        fields.remove(*key);
                    }
                }
            }
            if !model["capabilities"].is_object() { model["capabilities"] = json!({}); }
            for field in ["tools", "input", "output"] {
                model["capabilities"][field] = edit["capabilities"][field].clone();
            }
            models.insert(id.clone(), model);
        }
    }
    next["models"] = Value::Object(models);
    next
}
const REDACTED_SECRET: &str = "[REDACTED]";

fn is_env_indirection(value: &str) -> bool {
    let trimmed = value.trim();
    (trimmed.starts_with("{env:") && trimmed.ends_with('}'))
        || (trimmed.starts_with("${") && trimmed.ends_with('}'))
}

fn redact_secret_map(value: &Value) -> Value {
    let Some(map) = value.as_object() else {
        return value.clone();
    };
    let mut out = Map::new();
    for (k, v) in map {
        let redacted = match v.as_str() {
            Some(s) if s.is_empty() || is_env_indirection(s) => Value::String(s.to_owned()),
            Some(_) => Value::String(REDACTED_SECRET.to_owned()),
            None => Value::String(REDACTED_SECRET.to_owned()),
        };
        out.insert(k.clone(), redacted);
    }
    Value::Object(out)
}

fn redact_mcp_servers(servers: &Value) -> Value {
    let Some(map) = servers.as_object() else {
        return json!({});
    };
    let mut out = Map::new();
    for (id, entry) in map {
        let mut sanitized = entry.clone();
        if let Some(obj) = sanitized.as_object_mut() {
            for field in ["headers", "environment"] {
                if let Some(raw) = obj.get(field).cloned() {
                    obj.insert(field.to_owned(), redact_secret_map(&raw));
                }
            }
        }
        out.insert(id.clone(), sanitized);
    }
    Value::Object(out)
}

fn mcp_inventory(saved: &Value, live: Vec<Value>) -> Vec<Value> {
    use std::collections::{BTreeMap, BTreeSet};
    let live: BTreeMap<_, _> = live.iter().filter_map(|row| Some((row["name"].as_str()?, row))).collect();
    let saved = saved.as_object();
    let names: BTreeSet<_> = saved.into_iter().flat_map(|map| map.keys().map(String::as_str))
        .chain(live.keys().copied()).filter(|name| !name.trim().is_empty()).collect();
    names.into_iter().map(|name| {
        let config = saved.and_then(|map| map.get(name));
        let state = live.get(name).copied().unwrap_or(&Value::Null);
        json!({
            "name": name,
            "saved": config.is_some(),
            "config": config.filter(|value| value.is_object()),
            "status": state["status"]["status"].as_str(),
            "error": state["status"]["error"].as_str(),
            "integrationId": state["integrationID"].as_str(),
            "title": state["title"].as_str(),
        })
    }).collect()
}

fn restore_redacted_map(previous_map: Option<&Map<String, Value>>, incoming: &Value) -> Value {
    let Some(map) = incoming.as_object() else {
        return incoming.clone();
    };
    let mut out = Map::new();
    for (k, v) in map {
        if v.as_str() == Some(REDACTED_SECRET) {
            if let Some(prev_val) = previous_map.and_then(|m| m.get(k)) {
                out.insert(k.clone(), prev_val.clone());
                continue;
            }
        }
        out.insert(k.clone(), v.clone());
    }
    Value::Object(out)
}

fn update_mcp_server(previous: Option<&Value>, patch: Value) -> io::Result<Value> {
    let fields = patch.as_object().ok_or_else(|| err("Invalid MCP server configuration"))?;
    let kind = fields.get("type").and_then(Value::as_str).ok_or_else(|| err("Missing MCP transport"))?;
    if !matches!(kind, "local" | "remote") { return Err(err("Invalid MCP transport")); }
    let prev_obj = previous.and_then(Value::as_object);
    let mut next = prev_obj.cloned().unwrap_or_default();
    // Remove transport-specific fields only if they cannot apply to the selected transport.
    let incompatible: &[&str] = if kind == "local" { &["url", "headers", "oauth"] } else { &["command", "environment", "cwd"] };
    for key in incompatible { next.remove(*key); }
    // An omitted editable map means the user cleared it; unknown native fields stay intact.
    let map_field = if kind == "local" { "environment" } else { "headers" };
    let prev_secret_map = prev_obj.and_then(|o| o.get(map_field)).and_then(Value::as_object);
    next.remove(map_field);
    for (key, value) in fields {
        if key == map_field {
            next.insert(key.clone(), restore_redacted_map(prev_secret_map, value));
        } else {
            next.insert(key.clone(), value.clone());
        }
    }
    Ok(Value::Object(next))
}

fn matches_shared_mcp(expected:&Value,actual:&Value)->bool{
 let (Some(expected),Some(actual))=(expected.as_object(),actual.as_object())else{return false};
 expected.iter().all(|(k,v)|actual.get(k)==Some(v)||(actual.get(k).is_none_or(Value::is_null)&&(v.as_object().is_some_and(|m|m.is_empty())||v.as_array().is_some_and(|a|a.is_empty()))))&&if expected.contains_key("url"){actual.get("command").is_none_or(Value::is_null)}else{actual.get("url").is_none_or(Value::is_null)}
}
fn run(state: &ConfigState, c: Command) -> io::Result<Value> {
    let _guard = state.lock.lock().map_err(|_| err("OpenCode config lock unavailable"))?;
    let (dir, _owner) = command_directory(state, &c)?;
    let mut config = load(&dir)?;
    let result = match c.action.as_str() {
        "prepare" => return Ok(json!({"success":true})),
        "providers.list" => {
            let mut providers: Vec<_> = config.get("providers").and_then(Value::as_object)
                .into_iter().flatten().filter_map(|(id, entry)| provider_projection(id, entry))
                .map(|p| public_provider(&p)).collect();
            providers.sort_by_key(|p| p["name"].as_str().unwrap_or("").to_lowercase());
            return Ok(json!({"success":true,"providers":providers}));
        }
        "mcp.inspect"|"mcp.apply"=>{
            if state.remote.is_some()||!valid_id(&c.id,128,false){return Err(err("Native shared MCP requires its local owner"));}
            let expected=if c.action=="mcp.inspect"{&c.value}else{&c.value["expected"]};
            let current=config["mcp"]["servers"].get(&c.id);let matches=|v:&Value|matches_shared_mcp(expected,v);
            if c.action=="mcp.inspect"{return Ok(json!({"success":true,"present":current.is_some(),"matching":current.is_some_and(matches)}));}
            let enable=c.value["enabled"].as_bool().ok_or_else(||err("Invalid shared MCP intent"))?;
            if enable{if current.is_some(){return Err(err("Native MCP name collision"));}}else if !current.is_some_and(matches){return Err(err("Native MCP configuration changed"));}
            let servers=object_field(object_field(&mut config,"mcp")?,"servers")?;if enable{servers.insert(c.id,update_mcp_server(None,expected.clone())?);}else{servers.remove(&c.id);}
            json!({"success":true})
        },
        "mcp.list" | "mcp.inventory" => {
            let raw = config.get("mcp").and_then(|m| m.get("servers")).cloned().unwrap_or_else(|| json!({}));
            return Ok(json!({"success":true,"servers": redact_mcp_servers(&raw)}));
        }
        "providers.add" | "providers.update" => {
            let mut p = normalize_provider(c.value)?;
            let providers = object_field(&mut config, "providers")?;
            if c.action == "providers.update" {
                let entry = providers.get(&c.id).cloned().ok_or_else(|| err("No such provider"))?;
                let previous = provider_projection(&c.id, &entry).ok_or_else(|| err("Provider uses a different native format"))?;
                p["id"] = json!(c.id);
                let key = p["api_key"].as_str().unwrap_or("").trim();
                p["api_key"] = match key {
                    "" if previous["base_url"] == p["base_url"] && previous["kind"] == p["kind"] => previous["api_key"].clone(),
                    "" | "-" => json!(""),
                    _ => json!(key),
                };
                providers.insert(c.id, update_provider(entry, &p));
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
                while providers.contains_key(&id) || BUILTIN.contains(&id.as_str()) || crate::opencode_models::reserved_provider(&dir, &id) {
                    id = format!("{base}-{n}"); n += 1;
                }
                p["id"] = json!(id);
                if p["api_key"].as_str()==Some("-") { p["api_key"] = json!(""); }
                providers.insert(id, provider_entry(&p));
            }
            json!({"success":true,"provider":public_provider(&p)})
        }
        "providers.delete" => {
            let providers = object_field(&mut config, "providers")?;
            if providers.get(&c.id).and_then(|entry| provider_projection(&c.id, entry)).is_none() {
                return Err(err("No such custom provider"));
            }
            providers.remove(&c.id);
            json!({"success":true})
        }
        "mcp.put" => {
            let servers = object_field(object_field(&mut config, "mcp")?, "servers")?;
            let next = update_mcp_server(servers.get(&c.id), c.value)?;
            servers.insert(c.id, next);
            json!({"success":true})
        }
        "mcp.delete" => {
            object_field(object_field(&mut config, "mcp")?, "servers")?.remove(&c.id);
            json!({"success":true})
        }
        _ => return Err(err("Unknown OpenCode config action")),
    };
    write_json(&dir.join(CONFIG), &config)?;
    Ok(result)
}
fn model_request(state: &ConfigState, c: Command) -> io::Result<(String,String,bool,Option<Arc<File>>)> {
    let _guard=state.lock.lock().map_err(|_|err("OpenCode config lock unavailable"))?;
    let (dir,owner)=command_directory(state,&c)?;
    let config=load(&dir)?;
    let base=c.value["base_url"].as_str().unwrap_or("").trim().trim_end_matches('/').to_owned();
    if !http_url(&base) {return Err(err("Invalid provider URL"));}
    let kind=c.value["kind"].as_str().unwrap_or("openai");
    if !matches!(kind,"openai"|"anthropic") {return Err(err("Invalid provider kind"));}
    let mut key=c.value["api_key"].as_str().unwrap_or("").trim().to_owned();
    if key=="-" {key.clear();}
    else if key.is_empty() {
        if let Some(id)=c.value["id"].as_str().filter(|s|!s.is_empty()) {
            let p=config.get("providers").and_then(|providers| providers.get(id))
                .and_then(|entry| provider_projection(id, entry)).ok_or_else(||err("No such provider"))?;
            // Never send a retained credential to a different endpoint or auth scheme.
            if p["base_url"].as_str().unwrap_or("").trim_end_matches('/')==base && p["kind"].as_str().unwrap_or("openai")==kind {
                key=p["api_key"].as_str().unwrap_or("").to_owned();
            }
        }
    }
    Ok((base,key,kind=="anthropic",owner))
}
async fn command(State(state): State<ConfigState>, proxy: Option<Extension<OpenCodeProxy>>,
    headers: HeaderMap, Json(command): Json<Command>) -> Response {
    let generation = headers.get("x-agclio-opencode-generation");
    // Existing remote clients own the second (reload) request. Only clients
    // using the negotiated inventory contract give that step to this handler.
    let remote_reload = state.remote.is_some() &&
        headers.get("x-agclio-opencode-config-reload").is_some_and(|v| v == "1");
    let reload = (state.remote.is_none() && generation.is_some() &&
        matches!(command.action.as_str(), "providers.add" | "providers.update" | "providers.delete" | "mcp.put" | "mcp.delete" | "mcp.apply"))
        || (remote_reload && matches!(command.action.as_str(), "mcp.put" | "mcp.delete"));
    let inventory = if command.action == "mcp.inventory" {
        let remote = state.remote.is_some();
        let native = match (remote || generation.is_some(), proxy.as_ref()) {
            (false, _) => Ok(Vec::new()),
            (true, Some(Extension(proxy))) => {
                let scope = command.directory.as_deref().and_then(profile_for_config_directory);
                proxy.mcp_status(&headers, remote, scope.as_deref(), &command.value).await
            }
            (true, None) => Err(StatusCode::SERVICE_UNAVAILABLE),
        };
        match native {
            Ok(rows) => Some(rows),
            Err(status) => return (status, [(header::CACHE_CONTROL, "no-store")],
                Json(json!({"success": false, "error": "OpenCode 原生 MCP 状态未确认。"}))).into_response(),
        }
    } else { None };
    let result = if command.action=="models.fetch" {
        match tokio::task::spawn_blocking(move || model_request(&state,command)).await {
            Ok(Ok((base,key,anthropic,owner))) => {
                let result = crate::opencode_models::discover(base,key,anthropic).await;
                drop(owner);
                Ok(result)
            },
            Ok(Err(e))=>Ok(Err(e)),
            Err(e)=>Err(e),
        }
    } else {tokio::task::spawn_blocking(move || run(&state, command)).await};
    let (code, body) = match result {
        Ok(Ok(body)) => {
            if let Some(rows) = inventory {
                let reply = json!({"success": true, "inventory": mcp_inventory(&body["servers"], rows)});
                return (StatusCode::OK, [(header::CACHE_CONTROL, "no-store")], Json(reply)).into_response();
            }
            let reload_failed = if reload {
                match proxy {
                    Some(Extension(proxy)) => proxy.reload(&headers).await.is_err(),
                    None => remote_reload,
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
        _ => (StatusCode::INTERNAL_SERVER_ERROR, json!({"success":false,"error":"OpenCode config I/O failed"})),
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
        let state=ConfigState{lock:Arc::new(Mutex::new(())),remote:Some((dir,Arc::new(lease)))};
        run(&state,Command{directory:None,action:"prepare".into(),id:String::new(),value:Value::Null,extra:Map::new()})?;
        Ok(Self(state))
    }
    pub(crate) fn path(&self)->PathBuf{self.0.remote.as_ref().expect("fixed remote config").0.join(CONFIG)}
    pub(crate) fn routes<S:Clone+Send+Sync+'static>(self, proxy:OpenCodeProxy)->Router<S>{
        Router::new().route("/api/opencode/config",post(command))
            .layer(Extension(proxy))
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
#[path = "opencode_mcp_tests.rs"]
mod mcp_tests;

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn local_shared_mcp_compare_confirms_credentials_without_exposing_them(){
      let home=tempfile::tempdir().unwrap();let state=ConfigState::local(home.path().to_path_buf());let expected=json!({"type":"remote","url":"https://example.invalid/mcp","headers":{"Authorization":"secret"}});
      let call=|op:&str,value:Value|run(&state,serde_json::from_value(json!({"directory":home.path(),"action":op,"id":"shared","value":value})).unwrap());
      assert!(call("mcp.apply",json!({"enabled":true,"expected":expected})).is_ok());let inspected=call("mcp.inspect",expected.clone()).unwrap();assert_eq!(inspected["matching"],true);assert!(!inspected.to_string().contains("secret"));assert!(call("mcp.apply",json!({"enabled":false,"expected":{"type":"remote","url":"https://example.invalid/mcp","headers":{"Authorization":"wrong"}}})).is_err());assert!(call("mcp.apply",json!({"enabled":false,"expected":expected})).is_ok());assert_eq!(call("mcp.inspect",json!({})).unwrap()["present"],false);
    }
    #[test]
    fn remote_configuration_rejects_other_environment_selectors() {
        let home = tempfile::tempdir().unwrap();
        let remote = RemoteConfig::prepare(home.path()).unwrap();
        for request in [
            json!({"action":"providers.list","distro":"ubuntu"}),
            json!({"action":"providers.list","directory":"/other/home"}),
            json!({"action":"mcp.put","runtimeId":"other","id":"fixture",
                "value":{"type":"local","command":["demo"]}}),
        ] {
            let command: Command = serde_json::from_value(request).unwrap();
            assert_eq!(run(&remote.0, command).unwrap_err().kind(), io::ErrorKind::InvalidData);
        }
        let command = serde_json::from_value(json!({"action":"providers.list"})).unwrap();
        assert_eq!(run(&remote.0, command).unwrap()["success"], true);
        assert!(load(remote.path().parent().unwrap()).unwrap()["mcp"]["servers"].get("fixture").is_none());
    }

    #[test]
    fn native_config_is_authoritative_and_preserves_unmanaged_fields() {
        let dir = tempfile::tempdir().unwrap();
        let config = dir.path();
        let p = json!({"id":"custom","name":"A","kind":"openai","base_url":"https://example.org/v1","api_key":"secret1234","models":[{"id":"m"}]});
        let mut entry = provider_entry(&p);
        entry["models"]["m"]["settings"] = json!({"encoding":"native"});
        write_json(&config.join(CONFIG), &json!({"providers":{"custom":entry,"user":{"name":"untouched"}},"other":true})).unwrap();
        // A stale sidecar is deliberately not authoritative.
        write_json(&config.join(PROVIDERS), &json!([])).unwrap();
        let state = ConfigState::local(config.to_owned());
        let reply = run(&state, Command { directory:Some(config.to_owned()), action:"providers.update".into(), id:"custom".into(), value:json!({"name":"B","base_url":"https://example.org/v1","models":[{"id":"m"}]}), extra:Map::new() }).unwrap();
        assert!(reply["provider"].get("api_key").is_none());
        let saved = load(config).unwrap();
        assert_eq!(saved["providers"]["custom"]["settings"]["apiKey"], "secret1234");
        assert_eq!(saved["providers"]["custom"]["models"]["m"]["settings"]["encoding"], "native");
        assert_eq!(saved["providers"]["user"]["name"], "untouched");
        assert_eq!(saved["other"], true);
        assert_eq!(read_json(&config.join(PROVIDERS), Value::Null).unwrap(), json!([]));
    }

    #[test]
    fn mcp_edit_preserves_native_fields_and_clears_edited_maps() {
        let previous = json!({"type":"remote","url":"https://example.org/mcp","headers":{"old":"value"},
            "disabled":true,"oauth":false,"timeout":12000,"codemode":false,"protocol":"auto","pool":true});
        let edited = update_mcp_server(Some(&previous), json!({"type":"remote","url":"https://example.org/new"})).unwrap();
        assert_eq!(edited["disabled"], true);
        assert_eq!(edited["oauth"], false);
        assert_eq!(edited["timeout"], 12000);
        assert_eq!(edited["codemode"], false);
        assert_eq!(edited["protocol"], "auto");
        assert_eq!(edited["pool"], true);
        assert!(edited.get("headers").is_none());
        let local = update_mcp_server(Some(&edited), json!({"type":"local","command":["demo"],"disabled":false})).unwrap();
        assert_eq!(local["disabled"], false);
        assert_eq!(local["timeout"], 12000);
        assert!(local.get("oauth").is_none());
        assert!(local.get("url").is_none());
        let previous_local = json!({"type":"local","command":["demo"],"environment":{"A":"B"},"cwd":"/work","timeout":1000});
        let edited_local = update_mcp_server(Some(&previous_local), json!({"type":"local","command":["next"]})).unwrap();
        assert_eq!(edited_local["cwd"], "/work");
        assert!(edited_local.get("environment").is_none());
    }

    #[test]
    fn local_configuration_uses_the_supplied_environment_directory() {
        let tmp = tempfile::tempdir().unwrap();
        let state = ConfigState::local(tmp.path().to_owned());
        let termux = tmp.path().join("home/.antigem_bridge/opencode");
        let linux = tmp.path().join("linux/rootfs/root/.antigem_bridge/opencode");
        state.prepare(termux.clone()).unwrap();
        state.prepare(linux.clone()).unwrap();
        assert!(termux.join(CONFIG).is_file());
        assert!(linux.join(CONFIG).is_file());
    }

    #[test]
    fn legacy_lists_are_used_only_when_native_config_is_missing() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path();
        write_json(&dir.join(PROVIDERS), &json!([{"id":"custom","name":"Custom","kind":"openai",
            "base_url":"https://example.org/v1","api_key":"secret","models":[{"id":"m"}]}])).unwrap();
        write_json(&dir.join(MCP), &json!({"demo":{"type":"local","command":["demo"]}})).unwrap();
        let mut config = load(dir).unwrap();
        assert_eq!(config["providers"]["custom"]["settings"]["apiKey"], "secret");
        assert_eq!(config["mcp"]["servers"]["demo"]["type"], "local");
        config.remove("providers");
        write_json(&dir.join(CONFIG), &config).unwrap();
        assert!(!load(dir).unwrap().contains_key("providers"));
    }

    #[test]
    fn invalid_json_is_not_overwritten() {
        let dir = tempfile::tempdir().unwrap();
        let base = dir.path().join("linux-runtimes");
        let config = base.join("ubuntu/rootfs/root/.antigem_bridge/opencode");
        fs::create_dir_all(&config).unwrap();
        fs::write(config.join(CONFIG), b"{invalid").unwrap();
        let state = ConfigState::local(dir.path().to_owned());
        assert!(run(&state, Command { directory:Some(config.clone()), action:"mcp.delete".into(), id:"test".into(), value:Value::Null, extra:Map::new() }).is_err());
        assert_eq!(fs::read(config.join(CONFIG)).unwrap(), b"{invalid");
    }
}

#[path="opencode_shared_mcp.rs"]
mod shared_mcp;
