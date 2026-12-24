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
    if std::env::var_os("AGCLIO_SHARED_MCP_CATALOG").is_none() { return Router::new(); }
    Router::new().route("/api/local/extensions/skills", post(dispatch))
        .with_state(Store { home, lock: Arc::new(Mutex::new(())) })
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
fn copy_legacy_tree(source: &Path, target: &Path) -> io::Result<()> {
    let meta = fs::symlink_metadata(source)?;
    if meta.file_type().is_symlink() {
        symlink(fs::read_link(source)?, target)?;
    } else if meta.is_dir() {
        fs::create_dir(target)?;
        for entry in fs::read_dir(source)? {
            let entry = entry?;
            copy_legacy_tree(&entry.path(), &target.join(entry.file_name()))?;
        }
    } else if meta.is_file() {
        let mut input = OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(source)?;
        if !input.metadata()?.is_file() { return Err(invalid("Legacy skills changed during import")); }
        let mut output = OpenOptions::new().write(true).create_new(true).open(target)?;
        io::copy(&mut input, &mut output)?;
        output.set_permissions(meta.permissions())?;
        output.sync_all()?;
    } else { return Err(invalid("Unsupported native skill filesystem entry")); }
    Ok(())
}
fn exists_entry(path: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(path) {
        Ok(_) => Ok(true),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    }
}
fn same_legacy_tree(left: &Path, right: &Path) -> io::Result<bool> {
    let l = fs::symlink_metadata(left)?;
    let r = fs::symlink_metadata(right)?;
    if l.file_type().is_symlink() && r.file_type().is_symlink() {
        return Ok(fs::read_link(left)? == fs::read_link(right)?);
    }
    if l.is_dir() && r.is_dir() {
        let a = fs::read_dir(left)?.map(|e| e.map(|e| e.file_name())).collect::<io::Result<std::collections::BTreeSet<_>>>()?;
        let b = fs::read_dir(right)?.map(|e| e.map(|e| e.file_name())).collect::<io::Result<std::collections::BTreeSet<_>>>()?;
        if a != b { return Ok(false); }
        for item in a { if !same_legacy_tree(&left.join(&item), &right.join(&item))? { return Ok(false); } }
        return Ok(true);
    }
    if !l.is_file() || !r.is_file() || l.len() != r.len() { return Ok(false); }
    let open = |p: &Path| OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(p);
    let (mut a, mut b) = (open(left)?, open(right)?);
    let mut x = [0u8; 8192]; let mut y = [0u8; 8192];
    let mut remaining = l.len();
    while remaining > 0 {
        let n = remaining.min(x.len() as u64) as usize;
        a.read_exact(&mut x[..n])?; b.read_exact(&mut y[..n])?;
        if x[..n] != y[..n] { return Ok(false); }
        remaining -= n as u64;
    }
    Ok(a.read(&mut x[..1])? == 0 && b.read(&mut y[..1])? == 0)
}
fn import_default_skills(old: &Layout, new: &Layout, container: &str) -> io::Result<()> {
    let marker_dir = checked_dir(&new.home, &Path::new("runtime-skills").join(container), true)?;
    let marker = marker_dir.join(".managed-skills-import-v3");
    if exists_entry(&marker)? { return Ok(()); }
    archive::recover(old, "shared")?;
    archive::recover(new, "shared")?;
    let destination = dir(new, "shared", true)?;
    let legacy = dir(old, "shared", false)?;
    if !exists_entry(&legacy)? {
        OpenOptions::new().write(true).create_new(true).open(marker)?.sync_all()?;
        return Ok(());
    }
    for entry in fs::read_dir(&legacy)? {
        let entry = entry?;
        let Some(id) = entry.file_name().to_str().map(str::to_owned) else { continue; };
        if !valid_id(&id) || !entry.file_type()?.is_dir() ||
            !fs::symlink_metadata(entry.path().join("SKILL.md")).is_ok_and(|m| m.is_file()) { continue; }
        let target = destination.join(&id);
        if exists_entry(&target)? {
            if !same_legacy_tree(&entry.path(), &target)? {
                return Err(invalid("Conflicting legacy and profile skill; existing data preserved"));
            }
        } else {
            let stage = tempfile::tempdir_in(&destination)?;
            let staged = stage.path().join("skill");
            copy_legacy_tree(&entry.path(), &staged)?;
            if !same_legacy_tree(&entry.path(), &staged)? { return Err(invalid("Legacy skill copy verification failed")); }
            archive::publish(&staged, &target, false)?;
        }
        for agent in AGENTS {
            if !owned_link(old, agent, &id)? { continue; }
            let old_link = dir(old, agent, false)?.join(&id);
            let native = dir(new, agent, true)?;
            let link = native.join(&id);
            if owned_link(new, agent, &id)? { continue; }
            if exists_entry(&link)? {
                // Only rebase an exact copy of our former managed link. Never
                // remove or replace an unrelated native skill or user symlink.
                if !fs::symlink_metadata(&link)?.file_type().is_symlink() || fs::read_link(&link)? != fs::read_link(&old_link)? {
                    return Err(invalid("Conflicting private native skill; existing data preserved"));
                }
                let stage = tempfile::tempdir_in(&native)?;
                let staged = stage.path().join("link");
                symlink(guest_path(new,"shared")?.join(&id), &staged)?;
                archive::publish(&staged, &link, true)?;
            } else { assign(new, agent, &id, true)?; }
        }
    }
    OpenOptions::new().write(true).create_new(true).open(marker)?.sync_all()?;
    Ok(())
}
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
mod tests {
    use super::*;
    #[test]
    fn actual_profile_native_skill_paths_and_private_generic_survive_assignment() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path();
        let prepare = |profile: &str| {
            let p = root.join("agent-data/profiles").join(profile).join("runtime-skills/agclio-test/agents");
            fs::create_dir_all(p.join("skills")).unwrap();
            fs::write(p.join(".ready"), "").unwrap();
            Layout::profile(root, profile, "agclio-test").unwrap()
        };
        let a = prepare("default"); let b = prepare("work");
        let shared = dir(&a, "shared", true).unwrap().join("lint");
        fs::create_dir(&shared).unwrap(); fs::write(shared.join("SKILL.md"), "# lint").unwrap();
        assert_eq!(guest_path(&a,"codex").unwrap(), Path::new("/opt/agclio/agent-data/profiles/default/codex/skills"));
        assert_eq!(guest_path(&a,"agy").unwrap(), Path::new("/root/.gemini/antigravity/skills"));
        assert_eq!(guest_path(&a,"agents").unwrap(), Path::new("/root/.agents/skills"));
        let private = dir(&a,"agents",true).unwrap().join("private");
        fs::create_dir(&private).unwrap(); fs::write(private.join("SKILL.md"), "native").unwrap();
        for agent in AGENTS { assign(&a,agent,"lint",true).unwrap(); assert!(owned_link(&a,agent,"lint").unwrap()); }
        assert!(!owned_link(&b,"agents","lint").unwrap());
        assert!(assign(&a,"agents","private",false).is_err());
        assert!(private.join("SKILL.md").is_file());
        for agent in AGENTS { assign(&a,agent,"lint",false).unwrap(); }
        assert!(private.join("SKILL.md").is_file());
    }
    #[test]
    fn shared_delete_requires_revoking_same_profile_other_runtime_native_link() {
        let tmp=tempfile::tempdir().unwrap(); let root=tmp.path();
        let mount=|container:&str| {
            let p=root.join("agent-data/profiles/work/runtime-skills").join(container).join("agents");
            fs::create_dir_all(p.join("skills")).unwrap(); fs::write(p.join(".ready"),"").unwrap();
            Layout::profile(root,"work",container).unwrap()
        };
        let a=mount("agclio-debian"); let b=mount("agclio-fedora");
        let source=dir(&a,"shared",true).unwrap().join("lint"); fs::create_dir(&source).unwrap();
        fs::write(source.join("SKILL.md"),"# Native link fixture").unwrap();
        assign(&b,"agents","lint",true).unwrap();
        assert!(fs::symlink_metadata(dir(&b,"agents",false).unwrap().join("lint")).unwrap().file_type().is_symlink());
        assert!(!owned_link(&a,"agents","lint").unwrap());
        assert!(archive::remove(&a,"shared","lint").is_err());
        assert!(source.join("SKILL.md").is_file());
        assign(&b,"agents","lint",false).unwrap();
        archive::remove(&a,"shared","lint").unwrap();
        assert!(!source.exists());
    }
    #[test]
    fn default_import_keeps_native_private_and_rebases_managed_links() {
        let tmp=tempfile::tempdir().unwrap(); let root=tmp.path();
        let legacy=root.join("legacy-home"); fs::create_dir_all(&legacy).unwrap();
        let old=Layout::independent(&legacy);
        let original=dir(&old,"shared",true).unwrap().join("lint");
        fs::create_dir(&original).unwrap(); fs::write(original.join("SKILL.md"),"# lint").unwrap();
        assign(&old,"agents","lint",true).unwrap();
        let ready=root.join("agent-data/profiles/default/runtime-skills/agclio-test/agents");
        fs::create_dir_all(ready.join("skills/private")).unwrap(); fs::write(ready.join(".ready"),"").unwrap();
        fs::write(ready.join("skills/private/SKILL.md"),"native").unwrap();
        symlink(guest_path(&old,"shared").unwrap().join("lint"), ready.join("skills/lint")).unwrap();
        let new=Layout::profile(root,"default","agclio-test").unwrap();
        import_default_skills(&old,&new,"agclio-test").unwrap();
        assert!(owned_link(&new,"agents","lint").unwrap());
        assert!(original.join("SKILL.md").is_file());
        assign(&new,"agents","lint",false).unwrap();
        import_default_skills(&old,&new,"agclio-test").unwrap();
        assert!(!owned_link(&new,"agents","lint").unwrap());
        assert!(ready.join("skills/private/SKILL.md").is_file());
    }
    #[test]
    fn chat_preview_reads_only_bounded_shared_skill_bytes() {
        let tmp = tempfile::tempdir().unwrap();
        let app = tmp.path();
        let home = app.join("linux-runtimes/agclio-test/rootfs/root");
        let shared = home.join(SHARED);
        let selected = shared.join("review");
        fs::create_dir_all(&selected).unwrap();
        let skill = "# Review

/trust and $ARGUMENTS
";
        fs::write(selected.join("SKILL.md"), skill).unwrap();
        let layout = Layout::independent(&home);
        let stamp = fs::metadata(&home).unwrap();
        let stamp = format!("{}:{}", stamp.dev(), stamp.ino());
        assert_eq!(preview_shared(app, &layout, "shared", "review", &stamp).unwrap(), skill);
        assert!(preview_shared(app, &layout, "codex", "review", &stamp).is_err());
        assert!(preview_shared(app, &layout, "shared", "../review", &stamp).is_err());
        assert!(preview_shared(app, &layout, "shared", "review", "0:0").is_err());
        symlink(&selected, shared.join("redirected-entry")).unwrap();
        assert!(preview_shared(app, &layout, "shared", "redirected-entry", &stamp).is_err());
        fs::write(selected.join("SKILL.md"), vec![b'x'; 32 * 1024 + 1]).unwrap();
        assert!(preview_shared(app, &layout, "shared", "review", &stamp).is_err());
        fs::remove_file(selected.join("SKILL.md")).unwrap();
        symlink(app.join("outside.md"), selected.join("SKILL.md")).unwrap();
        fs::write(app.join("outside.md"), "not a skill").unwrap();
        assert!(preview_shared(app, &layout, "shared", "review", &stamp).is_err());
    }

    #[test]
    fn guest_inventory_and_assignment_keep_existing_private_skill() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path();
        let shared = home.join(SHARED).join("one");
        let layout = Layout::independent(home);
        fs::create_dir_all(&shared).unwrap();
        fs::write(shared.join("SKILL.md"), "---\nname: First\ndescription: >\n  first line\n  second line\n---\n").unwrap();
        fs::write(shared.join(".antigem-source.json"), r#"{"repo":"owner/repo","ref":"main","path":"one","installed_at":"now"}"#).unwrap();
        assign(&layout, "codex", "one", true).unwrap();
        assert_eq!(fs::read_link(home.join(".codex/skills/one")).unwrap(), Path::new("/root/.agclio/skills/one"));
        let catalog = list(&layout, "shared").unwrap();
        assert_eq!(catalog[0]["assigned"], json!(["codex"]));
        assert_eq!(catalog[0]["description"], "first line second line");
        assert_eq!(list(&layout, "codex").unwrap()[0]["shared"], true);
        assign(&layout, "codex", "one", false).unwrap();
        fs::create_dir(home.join(".codex/skills/one")).unwrap();
        assert!(assign(&layout, "codex", "one", true).is_err());
        assert!(assign(&layout, "codex", "one", false).is_err());
        assert!(home.join(".codex/skills/one").is_dir());
    }
    #[test]
    fn custom_config_roots_remain_in_selected_home() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path();
        let mut layout = Layout::independent(home);
        let mut overrides = std::collections::BTreeMap::new();
        overrides.insert("CODEX_HOME".into(), "/root/config/codex".into());
        layout.configure(&overrides).unwrap();
        assert_eq!(guest_path(&layout, "codex").unwrap(), Path::new("/root/config/codex/skills"));
        assert_eq!(dir(&layout, "codex", true).unwrap(), home.join("config/codex/skills"));
        overrides.insert("CODEX_HOME".into(), "/tmp/other".into());
        assert!(layout.configure(&overrides).is_err());
        overrides.insert("CODEX_HOME".into(), "/root/.claude".into());
        assert!(layout.configure(&overrides).is_err());
    }
    #[test]
    fn termux_preserves_legacy_component_library() {
        let tmp = tempfile::tempdir().unwrap();
        let app = tmp.path();
        fs::create_dir(app.join("home")).unwrap();
        let shared = app.join("components/skills/one");
        fs::create_dir_all(&shared).unwrap();
        fs::write(shared.join("SKILL.md"), "---\nname: One\n---").unwrap();
        let layout = Layout::termux(app).unwrap();
        assign(&layout, "codex", "one", true).unwrap();
        assert_eq!(fs::read_link(app.join("home/.codex/skills/one")).unwrap(), shared);
        assert_eq!(list(&layout, "shared").unwrap()[0]["assigned"], json!(["codex"]));
        assert_eq!(list(&layout, "codex").unwrap()[0]["shared"], true);
        assign(&layout, "codex", "one", false).unwrap();
        assert!(shared.is_dir());
    }

    #[test]
    fn cross_client_agents_skills_dir_is_supported() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path();
        let shared = home.join(SHARED).join("shared-skill");
        let layout = Layout::independent(home);
        fs::create_dir_all(&shared).unwrap();
        fs::write(shared.join("SKILL.md"), "---
name: Shared Skill
---
").unwrap();
        assign(&layout, "agents", "shared-skill", true).unwrap();
        assert_eq!(
            fs::read_link(home.join(".agents/skills/shared-skill")).unwrap(),
            Path::new("/root/.agclio/skills/shared-skill")
        );
        let listed = list(&layout, "agents").unwrap();
        assert_eq!(listed[0]["id"], "shared-skill");
        assert_eq!(listed[0]["shared"], true);
    }

    #[test]
    fn agent_skills_six_field_frontmatter_and_trust_metadata() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path();
        let skill_dir = home.join(SHARED).join("pdf-helper");
        let layout = Layout::independent(home);
        fs::create_dir_all(&skill_dir).unwrap();
        fs::write(
            skill_dir.join("SKILL.md"),
            r#"---
name: pdf-helper
description: Extract text from PDFs
license: Apache-2.0
compatibility: Requires poppler
allowed-tools: Bash(pdftotext:*) Read
metadata:
  author: agclio
  version: "1.0"
---
"#,
        ).unwrap();
        let listed = list(&layout, "shared").unwrap();
        assert_eq!(listed[0]["license"], "Apache-2.0");
        assert_eq!(listed[0]["compatibility"], "Requires poppler");
        assert_eq!(listed[0]["allowedTools"], json!(["Bash(pdftotext:*)", "Read"]));
        assert_eq!(listed[0]["metadata"]["author"], "agclio");
        assert_eq!(listed[0]["metadata"]["version"], "1.0");
        assert_eq!(listed[0]["trust"], "local");
        assert!(listed[0].get("validationWarnings").is_none());
    }
}
