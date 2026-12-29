//! Existing extension inventory for the selected local runtime, never the host HOME by default.
//! Downloads and plugin installation remain Android/native-Agent responsibilities.
use axum::{extract::State, http::{header, StatusCode}, response::{IntoResponse, Response},
    routing::post, Json, Router};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    fs::{self, OpenOptions},
    io::{self, Read},
    os::unix::fs::{symlink, MetadataExt, OpenOptionsExt},
    path::{Component, Path, PathBuf},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

#[path = "skills_archive.rs"]
mod archive;
#[path = "codex_workspace_plugin.rs"]
mod codex_plugin;
pub(crate) use codex_plugin::{WorkspacePlugin,stage_workspace_plugin,publish_workspace_marketplace,enable_workspace_plugin,workspace_plugin_source_current};

#[path = "skills_authoring.rs"]
mod authoring;
pub(crate) use authoring::{AuthorAction, execute as execute_authored_skill, verifies_workspace_entry};
#[path = "skills_authoring_schema.rs"]
mod authoring_schema;
pub(crate) use authoring_schema::authored_skill_spec;

fn author_lock() -> &'static Arc<Mutex<()>> {
    static LOCK: std::sync::OnceLock<Arc<Mutex<()>>> = std::sync::OnceLock::new();
    LOCK.get_or_init(|| Arc::new(Mutex::new(())))
}

#[path = "skills_remote.rs"]
mod remote;
pub(super) use remote::{remote_root_dispatch, remote_subroute_dispatch};

const AGENTS: [&str; 5] = ["claude", "codex", "agy", "opencode", "agents"];
const SHARED: &str = ".agclio/skills";
const MAX_ENTRIES: usize = 4096;
const DISCOVERY_TIMEOUT: Duration = Duration::from_secs(60);

#[derive(Clone)]
struct Store { home: PathBuf, lock: Arc<Mutex<()>> }

#[derive(Deserialize)]
struct Request {
    container: String,
    #[serde(default)]
    termux: bool,
    home_identity: String,
    #[serde(default)]
    profile: String,
    operation: String,
    agent: String,
    #[serde(default)]
    id: String,
    #[serde(default)]
    enabled: bool,
    #[serde(default)]
    archive: String,
    #[serde(default)]
    repo: String,
    #[serde(default)]
    reference: String,
    #[serde(default)]
    subpath: String,
    #[serde(default)]
    paths: Vec<String>,
    #[serde(default)]
    replace: bool,
    #[serde(default)]
    expected_source: Option<Value>,
    #[serde(default)]
    config_dirs: std::collections::BTreeMap<String, String>,
}

pub(super) fn routes<S: Clone + Send + Sync + 'static>(home: PathBuf) -> Router<S> {
    if crate::bootstrap::shared_mcp_catalog().is_none() { return Router::new(); }
    Router::new().route("/api/local/extensions/skills", post(dispatch))
        .with_state(Store { home, lock: author_lock().clone() })
}

fn invalid(message: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidInput, message) }

fn valid_id(s: &str) -> bool {
    !s.is_empty() && s.len() <= 64 && s.as_bytes()[0].is_ascii_alphanumeric()
        && s.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
}

fn relative_dir(agent: &str) -> io::Result<&'static str> {
    match agent {
        "shared" => Ok(SHARED),
        "claude" => Ok(".claude/skills"),
        "codex" => Ok(".codex/skills"),
        "agy" => Ok(".gemini/antigravity/skills"),
        "opencode" => Ok(".config/opencode/skills"),
        "agents" => Ok(".agents/skills"),
        _ => Err(invalid("Unknown Agent")),
    }
}

// No intermediate symlink may map guest paths into Android or another guest.
fn checked_dir(base: &Path, relative: &Path, create: bool) -> io::Result<PathBuf> {
    let mut path = base.to_path_buf();
    for component in relative.components() {
        let Component::Normal(part) = component else { return Err(invalid("Unsafe guest path")); };
        path.push(part);
        match fs::symlink_metadata(&path) {
            Ok(meta) if !meta.is_dir() => return Err(invalid("Guest directory is redirected")),
            Ok(_) => {},
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                if create {
                    match fs::create_dir(&path) {
                        Ok(_) => {},
                        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {},
                        Err(e) => return Err(e),
                    }
                    if !fs::symlink_metadata(&path)?.is_dir() {
                        return Err(invalid("Guest directory is redirected"));
                    }
                }
            },
            Err(e) => return Err(e),
        }
    }
    Ok(path)
}

// Host filesystem paths and the paths visible to the Agent are distinct.
// Both layouts reuse the original Go directories and never accept arbitrary paths.
struct Layout {
    home: PathBuf,
    shared: PathBuf,
    visible_home: PathBuf,
    visible_shared: PathBuf,
    agent_dirs: std::collections::BTreeMap<String, PathBuf>,
}
impl Layout {
    fn standalone(home: &Path) -> io::Result<Self> {
        let home = fs::canonicalize(home)?;
        let shared = home.join(SHARED);
        Ok(Self {
            visible_home: home.clone(),
            visible_shared: shared.clone(),
            home,
            shared,
            agent_dirs: Default::default(),
        })
    }
    fn independent(home: &Path) -> Self {
        Self { home: home.to_path_buf(), shared: home.join(SHARED),
            visible_home: PathBuf::from("/root"), visible_shared: Path::new("/root").join(SHARED),
            agent_dirs: Default::default() }
    }
    fn profile(app: &Path, profile: &str, container: &str) -> io::Result<Self> {
        if !super::mcp_memory::persistence_scope::shared_profile(profile) ||
            !container.starts_with("agclio-") || container.len() > 80 ||
            !container.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-') {
            return Err(invalid("Invalid skill profile or environment"));
        }
        let home = checked_dir(&fs::canonicalize(app)?, &Path::new("agent-data/profiles").join(profile), true)?;
        let visible_home = Path::new("/opt/agclio/agent-data/profiles").join(profile);
        let generic = Path::new("runtime-skills").join(container).join("agents");
        let generic_root = checked_dir(&home, &generic, false)?;
        if !fs::symlink_metadata(generic_root.join(".ready"))?.is_file() {
            return Err(invalid("Native skills volume has not been safely prepared"));
        }
        let agent_dirs = [
            ("codex", PathBuf::from("codex/skills")),
            ("claude", PathBuf::from("claude/skills")),
            ("agy", PathBuf::from("agy-home/.gemini/antigravity/skills")),
            ("opencode", PathBuf::from("xdg/config/opencode/skills")),
            ("agents", generic.join("skills")),
        ].into_iter().map(|(agent, dir)| (agent.to_owned(), dir)).collect();
        Ok(Self { shared: home.join(SHARED), visible_shared: visible_home.join(SHARED),
            home, visible_home, agent_dirs })
    }
    fn termux(app: &Path) -> io::Result<Self> {
        let app = fs::canonicalize(app)?;
        let home = checked_dir(&app, Path::new("home"), false)?;
        if !fs::symlink_metadata(&home)?.is_dir() { return Err(invalid("Termux HOME is missing")); }
        let shared = checked_dir(&app, Path::new("components/skills"), false)?;
        Ok(Self { visible_home: home.clone(), visible_shared: shared.clone(), home, shared, agent_dirs: Default::default() })
    }

    fn relative_agent_dir(&self, agent: &str) -> io::Result<PathBuf> {
        if let Some(path) = self.agent_dirs.get(agent) { Ok(path.clone()) }
        else { Ok(PathBuf::from(relative_dir(agent)?)) }
    }

    // Accept only effective absolute config roots inside this runtime HOME.
    // No arbitrary host paths, parent traversal, redirected directory or
    // collision with another Agent or the shared library is permitted.
    fn configure(&mut self, overrides: &std::collections::BTreeMap<String, String>) -> io::Result<()> {
        for (key, value) in overrides {
            let (agent, suffix) = match key.as_str() {
                "CLAUDE_CONFIG_DIR" => ("claude", "skills"),
                "CODEX_HOME" => ("codex", "skills"),
                "XDG_CONFIG_HOME" => ("opencode", "opencode/skills"),
                _ => return Err(invalid("Unknown Agent config override")),
            };
            let path = Path::new(value);
            if value.len() > 4096 || value.chars().any(char::is_control) || !path.is_absolute() ||
                path.components().any(|part| matches!(part, Component::ParentDir | Component::CurDir)) {
                return Err(invalid("Unsafe Agent config directory"));
            }
            let visible = if self.visible_home == Path::new("/root") { path.to_path_buf() }
                else { android_alias(path) };
            let root = if self.visible_home == Path::new("/root") { self.visible_home.clone() }
                else { android_alias(&self.visible_home) };
            let relative = visible.strip_prefix(&root).map_err(|_| invalid("Agent config directory is outside runtime HOME"))?;
            let relative = relative.join(suffix);
            if relative.starts_with(".agclio") { return Err(invalid("Agent config overlaps managed extension directory")); }
            checked_dir(&self.home, &relative, false)?;
            self.agent_dirs.insert(agent.into(), relative);
        }
        let dirs = AGENTS.iter().map(|agent| self.relative_agent_dir(agent)).collect::<io::Result<Vec<_>>>()?;
        for (i, dir) in dirs.iter().enumerate() {
            if dirs.iter().skip(i + 1).any(|other| dir.starts_with(other) || other.starts_with(dir)) {
                return Err(invalid("Agent skills directories overlap"));
            }
        }
        Ok(())
    }
}
fn android_alias(path: &Path) -> PathBuf {
    path.strip_prefix("/data/data").map(|p| Path::new("/data/user/0").join(p))
        .unwrap_or_else(|_| path.to_path_buf())
}
fn dir(home: &Layout, agent: &str, create: bool) -> io::Result<PathBuf> {
    if agent == "shared" {
        // Check all intermediate components before creating or using the shared directory.
        let (base, rel): (&Path, &Path) = if home.shared.starts_with(&home.home) {
            (&home.home, Path::new(SHARED))
        } else {
            (home.home.parent().ok_or_else(|| invalid("Invalid Termux home"))?, Path::new("components/skills"))
        };
        return checked_dir(base, rel, create);
    }
    checked_dir(&home.home, &home.relative_agent_dir(agent)?, create)
}

fn guest_path(home: &Layout, agent: &str) -> io::Result<PathBuf> {
    if agent == "shared" { Ok(home.visible_shared.clone()) }
    else if home.visible_home.starts_with("/opt/agclio/agent-data/profiles") {
        match agent {
            "agents" => Ok(PathBuf::from("/root/.agents/skills")),
            "agy" => Ok(PathBuf::from("/root/.gemini/antigravity/skills")),
            _ => Ok(home.visible_home.join(home.relative_agent_dir(agent)?)),
        }
    } else { Ok(home.visible_home.join(home.relative_agent_dir(agent)?)) }
}

fn normalized_absolute(path: &Path) -> Option<PathBuf> {
    if !path.is_absolute() { return None; }
    let mut out = PathBuf::from("/");
    for component in path.components() {
        match component {
            Component::RootDir | Component::CurDir => {},
            Component::Normal(part) => out.push(part),
            Component::ParentDir if out != Path::new("/") => { out.pop(); },
            _ => return None,
        }
    }
    Some(out)
}

fn owned_link(home: &Layout, agent: &str, id: &str) -> io::Result<bool> {
    let target = dir(home, agent, false)?.join(id);
    let meta = match fs::symlink_metadata(&target) {
        Ok(meta) => meta,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(false),
        Err(e) => return Err(e),
    };
    if !meta.file_type().is_symlink() { return Ok(false); }
    let link = fs::read_link(&target)?;
    let guest = if link.is_absolute() { link } else { guest_path(home, agent)?.join(link) };
    let expected = guest_path(home, "shared")?.join(id);
    // Android's legacy /data/data and /data/user/0 aliases refer to the same
    // app directory. Compare only these exact normalized path spellings.
    let actual = normalized_absolute(&guest);
    Ok(if home.visible_home == Path::new("/root") { actual == Some(expected) }
        else { actual.as_deref().map(android_alias) == Some(android_alias(&expected)) })
}

fn assigned_any_runtime(home: &Layout, id: &str) -> io::Result<bool> {
    for agent in AGENTS { if owned_link(home, agent, id)? { return Ok(true); } }
    if !home.visible_home.starts_with("/opt/agclio/agent-data/profiles") { return Ok(false); }
    let volumes = checked_dir(&home.home, Path::new("runtime-skills"), false)?;
    let entries = match fs::read_dir(volumes) { Ok(v) => v, Err(e) if e.kind()==io::ErrorKind::NotFound => return Ok(false), Err(e)=>return Err(e) };
    for entry in entries {
        let entry=entry?;
        if !entry.file_type()?.is_dir() { continue; }
        let generic=Path::new("runtime-skills").join(entry.file_name()).join("agents/skills");
        let path=checked_dir(&home.home,&generic,false)?;
        if !exists_entry(&path)? { continue; }
        let mut dirs=home.agent_dirs.clone(); dirs.insert("agents".into(),generic);
        let other=Layout {home:home.home.clone(),shared:home.shared.clone(),visible_home:home.visible_home.clone(),visible_shared:home.visible_shared.clone(),agent_dirs:dirs};
        if owned_link(&other,"agents",id)? {return Ok(true);}
    }
    Ok(false)
}

fn read_small(path: &Path, max: u64) -> io::Result<String> {
    let file = OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path)?;
    read_bounded_text(file, max)
}

fn read_bounded_text(file: fs::File, max: u64) -> io::Result<String> {
    if !file.metadata()?.is_file() { return Err(invalid("Invalid skill metadata file")); }
    let mut bytes = Vec::new();
    file.take(max + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > max { return Err(invalid("Skill metadata exceeds limit")); }
    String::from_utf8(bytes).map_err(io::Error::other)
}

fn preview_shared(app: &Path, home: &Layout, agent: &str, id: &str, identity: &str) -> io::Result<String> {
    if agent != "shared" || !valid_id(id) { return Err(invalid("An installed shared skill is required")); }
    let guest = fs::symlink_metadata(&home.home)?;
    if !guest.is_dir() || identity != format!("{}:{}", guest.dev(), guest.ino()) {
        return Err(invalid("Skills HOME was replaced; reopen the picker"));
    }
    let file = super::fs_stream::open_regular(app, &home.shared.join(id).join("SKILL.md"))?;
    read_bounded_text(file, 32 * 1024)
}

#[derive(Default)]
struct SkillFrontmatter {
    name: String,
    description: String,
    license: Option<String>,
    compatibility: Option<String>,
    metadata: std::collections::BTreeMap<String, String>,
    allowed_tools: Vec<String>,
}

fn unquote_yaml(raw: &str) -> String {
    let value = raw.trim();
    if value.len() >= 2
        && ((value.starts_with('"') && value.ends_with('"'))
            || (value.starts_with('\'') && value.ends_with('\'')))
    {
        value[1..value.len() - 1].to_owned()
    } else {
        value.to_owned()
    }
}

fn frontmatter(text: &str) -> SkillFrontmatter {
    let mut out = SkillFrontmatter::default();
    let mut lines = text.trim_start_matches('\u{feff}').lines().peekable();
    if lines.next().map(str::trim) != Some("---") { return out; }
    while let Some(line) = lines.next() {
        if line.trim() == "---" { break; }
        if line.starts_with([' ', '\t', '#']) { continue; }
        let Some((key, raw_value)) = line.split_once(':') else { continue; };
        let key = key.trim();
        let trimmed = raw_value.trim();
        if key == "metadata" && trimmed.is_empty() {
            while lines.peek().is_some_and(|l| l.starts_with([' ', '\t']) || l.trim().is_empty()) {
                let sub = lines.next().unwrap_or_default().trim();
                if sub.is_empty() || sub.starts_with('#') { continue; }
                if let Some((mk, mv)) = sub.split_once(':') {
                    let mk = mk.trim();
                    if !mk.is_empty() {
                        out.metadata.insert(mk.to_owned(), unquote_yaml(mv));
                    }
                }
            }
            continue;
        }
        if !matches!(key, "name" | "description" | "license" | "compatibility" | "allowed-tools") {
            continue;
        }
        let value = if trimmed.starts_with(['>', '|']) {
            let mut parts = Vec::new();
            while lines.peek().is_some_and(|l| l.starts_with([' ', '\t']) || l.trim().is_empty()) {
                let part = lines.next().unwrap_or_default().trim();
                if !part.is_empty() { parts.push(part); }
            }
            parts.join(" ")
        } else {
            unquote_yaml(trimmed)
        };
        match key {
            "name" => out.name = value,
            "description" => out.description = value,
            "license" if !value.is_empty() => out.license = Some(value),
            "compatibility" if !value.is_empty() => out.compatibility = Some(value),
            "allowed-tools" if !value.is_empty() => {
                out.allowed_tools = value.split_whitespace().map(str::to_owned).collect();
            }
            _ => {}
        }
    }
    out
}

fn validate_skill_frontmatter(id: &str, fm: &SkillFrontmatter) -> Vec<String> {
    let mut warnings = Vec::new();
    if !fm.name.is_empty() {
        let valid_name = fm.name.len() <= 64
            && !fm.name.starts_with('-')
            && !fm.name.ends_with('-')
            && !fm.name.contains("--")
            && fm.name.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-');
        if !valid_name {
            warnings.push("Skill frontmatter 'name' should be 1-64 lowercase alphanumeric/hyphen chars".to_owned());
        } else if fm.name != id {
            warnings.push(format!("Skill frontmatter 'name' ('{}') differs from directory '{id}'", fm.name));
        }
    }
    if fm.description.len() > 1024 {
        warnings.push("Skill frontmatter 'description' exceeds 1024 characters".to_owned());
    }
    if fm.compatibility.as_deref().is_some_and(|c| c.len() > 500) {
        warnings.push("Skill frontmatter 'compatibility' exceeds 500 characters".to_owned());
    }
    warnings
}

fn list(home: &Layout, agent: &str) -> io::Result<Value> {
    let directory = dir(home, agent, false)?;
    let entries = match fs::read_dir(&directory) {
        Ok(entries) => entries,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(json!([])),
        Err(e) => return Err(e),
    };
    let started = Instant::now();
    let mut out = Vec::new();
    for (index, entry) in entries.enumerate() {
        if index >= MAX_ENTRIES { return Err(invalid("Too many skill directory entries")); }
        if started.elapsed() > DISCOVERY_TIMEOUT {
            return Err(io::Error::new(io::ErrorKind::TimedOut, "Skill discovery timed out"));
        }
        let entry = entry?;
        let id = entry.file_name().to_string_lossy().into_owned();
        if id.starts_with('.') { continue; }
        let file_type = entry.file_type()?;
        let linked = agent != "shared" && owned_link(home, agent, &id)?;
        let path = if linked {
            checked_dir(&dir(home, "shared", false)?, Path::new(&id), false)?
        } else if file_type.is_dir() {
            entry.path()
        } else if file_type.is_symlink() {
            // Never follow arbitrary native symlinks using the host kernel.
            // Refuse to claim a complete inventory when one cannot be resolved.
            return Err(invalid("Native skill symlink requires guest-side inventory"));
        } else { continue; };
        if !fs::symlink_metadata(&path)?.is_dir() { return Err(invalid("Skill directory is missing")); }
        let mut fm_meta: Option<SkillFrontmatter> = None;
        let (mut name, description, kind) = match read_small(&path.join("SKILL.md"), 64 * 1024) {
            Ok(text) => {
                let parsed = frontmatter(&text);
                let name = parsed.name.clone();
                let desc = parsed.description.clone();
                fm_meta = Some(parsed);
                (name, desc, "skill")
            },
            Err(e) if e.kind() == io::ErrorKind::NotFound && agent == "claude" => {
                let plugin = checked_dir(&path, Path::new(".claude-plugin"), false)?;
                let text = match read_small(&plugin.join("plugin.json"), 256 * 1024) {
                    Ok(text) => text,
                    Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                    Err(e) => {
                        eprintln!("[skills_catalog] skipping unreadable plugin manifest for {id}: {e}");
                        continue;
                    }
                };
                let manifest: Value = match serde_json::from_str(&text) {
                    Ok(value) => value,
                    Err(e) => {
                        eprintln!("[skills_catalog] skipping malformed plugin.json for {id}: {e}");
                        continue;
                    }
                };
                (manifest["name"].as_str().unwrap_or_default().to_owned(),
                    manifest["description"].as_str().unwrap_or_default().to_owned(), "plugin")
            },
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            Err(e) => {
                eprintln!("[skills_catalog] skipping unreadable SKILL.md for {id}: {e}");
                continue;
            }
        };
        if name.is_empty() { name = id.clone(); }
        let raw_source = read_small(&path.join(".antigem-source.json"), 64 * 1024).ok()
            .and_then(|text| serde_json::from_str::<Value>(&text).ok())
            .filter(|value| value["repo"].as_str().is_some_and(|s| !s.is_empty()));
        let trust = match raw_source.as_ref() {
            None => "local",
            Some(v) if v["trusted"].as_bool() == Some(true) => "trusted",
            Some(_) => "untrusted",
        };
        let source = raw_source.map(|value| json!({"repo": value["repo"], "ref": value["ref"].as_str().unwrap_or_default(),
            "path": value["path"].as_str().unwrap_or_default(), "installed_at": value["installed_at"].as_str().unwrap_or_default()}));
        let mut assigned = Vec::new();
        if agent == "shared" {
            for target in AGENTS { if owned_link(home, target, &id)? { assigned.push(target); } }
        }
        let mut row = json!({"id": id, "name": name, "description": description, "kind": kind,
            "path": guest_path(home, agent)?.join(&id), "source": source, "trust": trust, "assigned": assigned, "shared": linked});
        if let Some(fm) = fm_meta.as_ref() {
            if let Some(license) = fm.license.as_deref() {
                row["license"] = json!(license);
            }
            if let Some(compat) = fm.compatibility.as_deref() {
                row["compatibility"] = json!(compat);
            }
            if !fm.metadata.is_empty() {
                row["metadata"] = json!(fm.metadata);
            }
            if !fm.allowed_tools.is_empty() {
                row["allowedTools"] = json!(fm.allowed_tools);
            }
            let warnings = validate_skill_frontmatter(&id, fm);
            if !warnings.is_empty() {
                row["validationWarnings"] = json!(warnings);
            }
        }
        out.push(row);
    }
    out.sort_by_key(|item| item["name"].as_str().unwrap_or_default().to_lowercase());
    Ok(json!(out))
}

fn assign(home: &Layout, agent: &str, id: &str, enabled: bool) -> io::Result<()> {
    if !AGENTS.contains(&agent) || !valid_id(id) { return Err(invalid("Invalid skill assignment")); }
    let target = dir(home, agent, false)?.join(id);
    if !enabled {
        if owned_link(home, agent, id)? { return fs::remove_file(target); }
        return match fs::symlink_metadata(&target) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(e),
            Ok(_) => Err(invalid("Refusing to remove a private skill")),
        };
    }
    let source = checked_dir(&dir(home, "shared", false)?, Path::new(id), false)?;
    if !fs::symlink_metadata(&source)?.is_dir() || !fs::symlink_metadata(source.join("SKILL.md"))?.is_file() {
        return Err(invalid("Shared skill has no regular SKILL.md"));
    }
    if owned_link(home, agent, id)? { return Ok(()); }
    let target = dir(home, agent, true)?.join(id);
    // symlink creation is exclusive; never overwrite a native private entry.
    symlink(guest_path(home, "shared")?.join(id), target)
}

// Non-destructive import. Legacy data remains a backup, never a second writer.
// Copies (including native link text) are published atomically; no overwrite.
#[path = "skills_legacy_import.rs"]
mod legacy_import;
use legacy_import::{exists_entry, import_default_skills};

fn operation(state: &Store, mut request: Request) -> io::Result<Value> {
    if request.termux {
        if !request.container.is_empty() { return Err(invalid("Unexpected Termux container")); }
        let home = Layout::termux(&state.home)?;
        let meta = fs::symlink_metadata(&home.home)?;
        if !meta.is_dir() || request.home_identity != format!("{}:{}", meta.dev(), meta.ino()) {
            return Err(invalid("Termux HOME was replaced; reopen settings"));
        }
        return scoped_operation(state, home, request);
    }
    // Resolve the guest HOME using the same persistence scope as Memory and Checkpoint.
    use super::mcp_memory::{persistence_scope, SharedStoreState};
    use axum::http::{HeaderMap, HeaderValue};
    let mut headers = HeaderMap::new();
    headers.insert("x-agclio-persistence-environment", HeaderValue::from_str(&request.container)
        .map_err(|_| invalid("Invalid Skills environment"))?);
    headers.insert("x-agclio-persistence-home-identity", HeaderValue::from_str(&request.home_identity)
        .map_err(|_| invalid("Invalid Skills HOME identity"))?);
    let shared = SharedStoreState { home_dir: state.home.clone(), memory_namespace: None };
    persistence_scope::with_scope(&shared, &headers, |scope| {
        let legacy = Layout::independent(&scope.home_dir);
        let meta = fs::symlink_metadata(&legacy.home)?;
        if !meta.is_dir() || request.home_identity != format!("{}:{}", meta.dev(), meta.ino()) {
            return Err(invalid("Skills HOME was replaced; reopen settings"));
        }
        // Native AGY plugin staging and its cleanup still use the actual guest
        // HOME path handed to the Android host, not the external skill library.
        if matches!(request.operation.as_str(), "stage-plugin" | "cleanup-plugin") {
            return scoped_operation(state, legacy, request);
        }
        let home = Layout::profile(&state.home, &request.profile, &request.container)?;
        if request.profile == "default" { import_default_skills(&legacy, &home, &request.container)?; }
        // Android's host-supervised environment fixes these native config roots.
        // Do not reinterpret user-provided arbitrary filesystem paths as owners.
        request.config_dirs.clear();
        let meta = fs::symlink_metadata(&home.home)?;
        request.home_identity = format!("{}:{}", meta.dev(), meta.ino());
        scoped_operation(state, home, request)
    })
}

fn scoped_operation(state: &Store, mut home: Layout, request: Request) -> io::Result<Value> {
    if request.operation == "preview" {
        let body = preview_shared(&state.home, &home, &request.agent, &request.id, &request.home_identity)?;
        return Ok(json!({"success": true, "body": body}));
    }
    home.configure(&request.config_dirs)?;
    // Resolve interrupted directory publications before exposing or mutating
    // their inventory. The shared library can affect every native assignment.
    if !matches!(request.operation.as_str(), "stage-plugin" | "cleanup-plugin") {
        archive::recover(&home, "shared")?;
        if request.agent != "shared" { archive::recover(&home, &request.agent)?; }
    }
    match request.operation.as_str() {
        "source" => Ok(json!({"success": true, "source": archive::source_for_update(&home, &request.agent, &request.id)?})),
        "remove" => {
            archive::remove(&home, &request.agent, &request.id)?;
            Ok(json!({"success": true}))
        }
        "inspect" | "install" | "update" | "inspect-local" | "install-local" => archive::operate(&state.home, &home, &request),
        "stage-plugin" => archive::stage_plugin(&state.home, &home, &request),
        "cleanup-plugin" => archive::cleanup_plugin(&home, &request),
        "list" => Ok(json!({"success": true, "dir": guest_path(&home, &request.agent)?, "skills": list(&home, &request.agent)?})),
        "assign" => {
            assign(&home, &request.agent, &request.id, request.enabled)?;
            Ok(json!({"success": true}))
        }
        _ => Err(invalid("Unsupported extension operation")),
    }
}

async fn dispatch(State(state): State<Store>, Json(request): Json<Request>) -> Response {
    let result = tokio::task::spawn_blocking(move || match state.lock.lock() {
        Ok(_guard) => operation(&state, request),
        Err(_) => Err(io::Error::other("Skills catalog lock failed")),
    }).await.unwrap_or_else(|_| Err(io::Error::other("Skills operation interrupted; refresh installed state")));
    let (status, body) = match result {
        Ok(value) => (StatusCode::OK, value),
        Err(e) => (StatusCode::BAD_REQUEST, json!({"success": false, "error": e.to_string()})),
    };
    (status, [(header::CACHE_CONTROL, "no-store")], Json(body)).into_response()
}

#[cfg(test)]
#[path = "skills_catalog_tests.rs"]
mod tests;
