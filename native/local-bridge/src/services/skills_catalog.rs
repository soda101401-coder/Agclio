//! Compatibility inventory and assignment for an independent guest, not the host HOME.
//! Downloads and plugin installation remain Android/native-Agent responsibilities.
use axum::{extract::State, http::{header, StatusCode}, response::{IntoResponse, Response},
    routing::post, Json, Router};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    fs::{self, OpenOptions},
    io::{self, Read},
    os::unix::fs::{symlink, OpenOptionsExt},
    path::{Component, Path, PathBuf},
    sync::{Arc, Mutex},
};

#[path = "skills_archive.rs"]
mod archive;

const AGENTS: [&str; 4] = ["claude", "codex", "agy", "opencode"];
const SHARED: &str = ".agclio/skills";
const MAX_ENTRIES: usize = 4096;

#[derive(Clone)]
struct Store { home: PathBuf, lock: Arc<Mutex<()>> }

#[derive(Deserialize)]
struct Request {
    container: String,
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

fn guest_home(home: &Path, container: &str) -> io::Result<PathBuf> {
    if !valid_id(container) { return Err(invalid("Invalid runtime identity")); }
    let home = fs::canonicalize(home)?;
    let path = checked_dir(&home, &Path::new("linux-runtimes").join(container).join("rootfs/root"), false)?;
    if !fs::symlink_metadata(&path)?.is_dir() { return Err(invalid("Guest HOME is missing")); }
    Ok(path)
}

fn dir(home: &Path, agent: &str, create: bool) -> io::Result<PathBuf> {
    checked_dir(home, Path::new(relative_dir(agent)?), create)
}

fn guest_path(agent: &str) -> io::Result<PathBuf> { Ok(Path::new("/root").join(relative_dir(agent)?)) }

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

fn owned_link(home: &Path, agent: &str, id: &str) -> io::Result<bool> {
    let target = dir(home, agent, false)?.join(id);
    let meta = match fs::symlink_metadata(&target) {
        Ok(meta) => meta,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(false),
        Err(e) => return Err(e),
    };
    if !meta.file_type().is_symlink() { return Ok(false); }
    let link = fs::read_link(&target)?;
    let guest = if link.is_absolute() { link } else { guest_path(agent)?.join(link) };
    Ok(normalized_absolute(&guest) == Some(guest_path("shared")?.join(id)))
}

fn read_small(path: &Path, max: u64) -> io::Result<String> {
    let f = OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path)?;
    if !f.metadata()?.is_file() { return Err(invalid("Invalid skill metadata file")); }
    let mut bytes = Vec::new();
    f.take(max + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > max { return Err(invalid("Skill metadata exceeds limit")); }
    String::from_utf8(bytes).map_err(io::Error::other)
}

fn frontmatter(text: &str) -> (String, String) {
    let mut lines = text.trim_start_matches('\u{feff}').lines().peekable();
    if lines.next().map(str::trim) != Some("---") { return (String::new(), String::new()); }
    let (mut name, mut description) = (String::new(), String::new());
    while let Some(line) = lines.next() {
        if line.trim() == "---" { break; }
        if line.starts_with([' ', '\t', '#']) { continue; }
        let Some((key, value)) = line.split_once(':') else { continue; };
        let key = key.trim();
        if key != "name" && key != "description" { continue; }
        let mut value = value.trim().to_owned();
        if value.starts_with(['>', '|']) {
            let mut parts = Vec::new();
            while lines.peek().is_some_and(|line| line.starts_with([' ', '\t']) || line.trim().is_empty()) {
                let part = lines.next().unwrap_or_default().trim();
                if !part.is_empty() { parts.push(part); }
            }
            value = parts.join(" ");
        } else if value.len() >= 2 && ((value.starts_with('"') && value.ends_with('"'))
            || (value.starts_with('\'') && value.ends_with('\''))) {
            value = value[1..value.len()-1].to_owned();
        }
        if key == "name" { name = value; } else { description = value; }
    }
    (name, description)
}

fn list(home: &Path, agent: &str) -> io::Result<Value> {
    let directory = dir(home, agent, false)?;
    let entries = match fs::read_dir(&directory) {
        Ok(entries) => entries,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(json!([])),
        Err(e) => return Err(e),
    };
    let mut out = Vec::new();
    for (index, entry) in entries.enumerate() {
        if index >= MAX_ENTRIES { return Err(invalid("Too many skill directory entries")); }
        let entry = entry?;
        let id = entry.file_name().to_string_lossy().into_owned();
        if id.starts_with('.') { continue; }
        let file_type = entry.file_type()?;
        let linked = agent != "shared" && owned_link(home, agent, &id)?;
        let path = if linked {
            checked_dir(home, &Path::new(SHARED).join(&id), false)?
        } else if file_type.is_dir() {
            entry.path()
        } else if file_type.is_symlink() {
            // Never follow arbitrary native symlinks using the host kernel.
            // Refuse to claim a complete inventory when one cannot be resolved.
            return Err(invalid("Native skill symlink requires guest-side inventory"));
        } else { continue; };
        if !fs::symlink_metadata(&path)?.is_dir() { return Err(invalid("Skill directory is missing")); }
        let (mut name, description, kind) = match read_small(&path.join("SKILL.md"), 64 * 1024) {
            Ok(text) => { let (name, desc) = frontmatter(&text); (name, desc, "skill") },
            Err(e) if e.kind() == io::ErrorKind::NotFound && agent == "claude" => {
                let plugin = checked_dir(&path, Path::new(".claude-plugin"), false)?;
                let text = match read_small(&plugin.join("plugin.json"), 256 * 1024) {
                    Ok(text) => text,
                    Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                    Err(e) => return Err(e),
                };
                let manifest: Value = serde_json::from_str(&text).map_err(io::Error::other)?;
                (manifest["name"].as_str().unwrap_or_default().to_owned(),
                    manifest["description"].as_str().unwrap_or_default().to_owned(), "plugin")
            },
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            Err(e) => return Err(e),
        };
        if name.is_empty() { name = id.clone(); }
        let source = read_small(&path.join(".antigem-source.json"), 64 * 1024).ok()
            .and_then(|text| serde_json::from_str::<Value>(&text).ok())
            .filter(|value| value["repo"].as_str().is_some_and(|s| !s.is_empty()))
            .map(|value| json!({"repo": value["repo"], "ref": value["ref"].as_str().unwrap_or_default(),
                "path": value["path"].as_str().unwrap_or_default(), "installed_at": value["installed_at"].as_str().unwrap_or_default()}));
        let mut assigned = Vec::new();
        if agent == "shared" {
            for target in AGENTS { if owned_link(home, target, &id)? { assigned.push(target); } }
        }
        out.push(json!({"id": id, "name": name, "description": description, "kind": kind,
            "path": guest_path(agent)?.join(&id), "source": source, "assigned": assigned, "shared": linked}));
    }
    out.sort_by_key(|item| item["name"].as_str().unwrap_or_default().to_lowercase());
    Ok(json!(out))
}

fn assign(home: &Path, agent: &str, id: &str, enabled: bool) -> io::Result<()> {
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
    let source = checked_dir(home, &Path::new(SHARED).join(id), false)?;
    if !fs::symlink_metadata(&source)?.is_dir() || !fs::symlink_metadata(source.join("SKILL.md"))?.is_file() {
        return Err(invalid("Shared skill has no regular SKILL.md"));
    }
    if owned_link(home, agent, id)? { return Ok(()); }
    let target = dir(home, agent, true)?.join(id);
    // symlink creation is exclusive; never overwrite a native private entry.
    symlink(guest_path("shared")?.join(id), target)
}

fn operation(state: &Store, request: Request) -> io::Result<Value> {
    let home = guest_home(&state.home, &request.container)?;
    match request.operation.as_str() {
        "source" => Ok(json!({"success": true, "source": archive::source_for_update(&home, &request.agent, &request.id)?})),
        "remove" => {
            archive::remove(&home, &request.agent, &request.id)?;
            Ok(json!({"success": true}))
        }
        "inspect" | "install" | "update" => archive::operate(&state.home, &home, &request),
        "list" => Ok(json!({"success": true, "dir": guest_path(&request.agent)?, "skills": list(&home, &request.agent)?})),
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
    fn guest_inventory_and_assignment_keep_existing_private_skill() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path();
        let shared = home.join(SHARED).join("one");
        fs::create_dir_all(&shared).unwrap();
        fs::write(shared.join("SKILL.md"), "---\nname: First\ndescription: >\n  first line\n  second line\n---\n").unwrap();
        fs::write(shared.join(".antigem-source.json"), r#"{"repo":"owner/repo","ref":"main","path":"one","installed_at":"now"}"#).unwrap();
        assign(home, "codex", "one", true).unwrap();
        assert_eq!(fs::read_link(home.join(".codex/skills/one")).unwrap(), Path::new("/root/.agclio/skills/one"));
        let catalog = list(home, "shared").unwrap();
        assert_eq!(catalog[0]["assigned"], json!(["codex"]));
        assert_eq!(catalog[0]["description"], "first line second line");
        assert_eq!(list(home, "codex").unwrap()[0]["shared"], true);
        assign(home, "codex", "one", false).unwrap();
        fs::create_dir(home.join(".codex/skills/one")).unwrap();
        assert!(assign(home, "codex", "one", true).is_err());
        assert!(assign(home, "codex", "one", false).is_err());
        assert!(home.join(".codex/skills/one").is_dir());
    }
}
