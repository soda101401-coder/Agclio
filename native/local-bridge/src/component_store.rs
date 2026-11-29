//! Host-owned management of the existing component repository.
use crate::component_workspace::{self, Workspace};
use axum::{
    extract::{Path as RoutePath, State},
    http::StatusCode,
    routing::{get, post},
    Json, Router,
};
use serde::Serialize;
use serde_json::{json, Value};
use std::{
    collections::BTreeMap,
    fs::{self, Metadata, OpenOptions},
    io::{self, Read, Write},
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
    sync::{Arc, atomic::{AtomicU64, Ordering}},
};

const TARGET: &str = "linux-arm64";
const TOOLS: &[(&str, &str, bool)] = &[
    ("node", "bin/node", false), ("go", "bin/go", false),
    ("rust", "bin/rustc", false), ("python", "bin/python3.12", false),
    ("bun", "bin/bun", false), ("java", "bin/java", false),
    ("git", "bin/git", false), ("codex-acp", "bin/codex-acp", false),
    ("rg", "bin/rg", false), ("jq", "bin/jq", false),
    ("fd", "bin/fd", false), ("uv", "bin/uv", false),
    ("cmake", "bin/cmake", false), ("ninja", "bin/ninja", false),
    ("gradle", "bin/gradle", false), ("android-build-tools", "bin/aapt2", false),
    ("android-platform-36", "platforms/android-36/android.jar", true),
    ("android-platform-37-1", "platforms/android-37.1/android.jar", true),
    ("android-java-tools", "build-tools/36.0.0/lib/d8.jar", true),
    ("android-ndk-28", "ndk/28.2.13676358/source.properties", true),
    ("agy", "agy", false), ("claude", "claude", false),
    ("codex", "bin/codex", false), ("opencode", "opencode", false),
];
static TEMP_ID: AtomicU64 = AtomicU64::new(0);

fn spec(tool: &str) -> Option<(&'static str, bool)> {
    TOOLS.iter().find(|item| item.0 == tool).map(|item| (item.1, item.2))
}

pub(crate) fn known_tool(tool: &str) -> bool { spec(tool).is_some() }

pub(crate) fn valid_segment(s: &str) -> bool {
    let bytes = s.as_bytes();
    (1..=128).contains(&bytes.len()) && bytes[0].is_ascii_alphanumeric()
        && bytes.iter().all(|b| b.is_ascii_alphanumeric() || b"._+-".contains(b))
}

// Validate each repository directory separately; never traverse a symlink.
fn directory(path: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(path) {
        Ok(meta) if meta.is_dir() => Ok(true),
        Ok(_) => Err(io::Error::other("invalid component directory")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    }
}

fn target(root: &Path, tool: &str) -> io::Result<Option<PathBuf>> {
    if !known_tool(tool) { return Err(io::Error::other("unknown component")); }
    let name = root.join(tool);
    let path = name.join(TARGET);
    for dir in [root, &name, &path] {
        if !directory(dir)? { return Ok(None); }
    }
    Ok(Some(path))
}

fn regular(root: &Path, relative: &str) -> io::Result<Metadata> {
    let path = root.join(relative);
    let mut parent = path.parent().ok_or_else(|| io::Error::other("invalid component path"))?;
    while parent != root {
        if !directory(parent)? { return Err(io::Error::other("missing component directory")); }
        parent = parent.parent().ok_or_else(|| io::Error::other("invalid component parent"))?;
    }
    let meta = fs::symlink_metadata(path)?;
    if !meta.is_file() { return Err(io::Error::other("invalid component file")); }
    Ok(meta)
}

fn read_small(path: &Path, limit: u64) -> io::Result<String> {
    let file = OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path)?;
    let meta = file.metadata()?;
    if !meta.is_file() || meta.len() > limit { return Err(io::Error::other("invalid component metadata")); }
    let mut bytes = Vec::new();
    file.take(limit + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > limit { return Err(io::Error::other("invalid component metadata")); }
    String::from_utf8(bytes).map_err(|_| io::Error::other("invalid component metadata encoding"))
}

fn verified(target: &Path, tool: &str, version: &str) -> Option<PathBuf> {
    if !valid_segment(version) { return None; }
    let (entry, data) = spec(tool)?;
    let release = target.join(version);
    if !directory(&release).ok()? { return None; }
    let meta = regular(&release, entry).ok()?;
    if (data && meta.len() == 0) || (!data && meta.mode() & 0o100 == 0) { return None; }
    let marker = read_small(&release.join(".agclio-source-sha256"), 65).ok()?;
    let digest = marker.trim();
    if digest.len() != 64 || !digest.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
        return None;
    }
    if tool == "codex-acp" && ["lib/index.mjs", "lib/codex-version"].iter()
        .any(|path| !regular(&release, path).is_ok_and(|meta| meta.len() > 0)) { return None; }
    Some(release)
}

fn bytes(root: &Path) -> io::Result<u64> {
    let mut total = 0u64;
    let mut pending = vec![root.to_path_buf()];
    while let Some(dir) = pending.pop() {
        for entry in fs::read_dir(dir)? {
            let entry = entry?;
            let meta = fs::symlink_metadata(entry.path())?;
            if meta.is_dir() { pending.push(entry.path()); }
            else if meta.is_file() { total = total.saturating_add(meta.len()); }
        }
    }
    Ok(total)
}

fn cache_bytes(root: &Path, tool: &str) -> io::Result<u64> {
    let work = root.join(".tool-work");
    let cache = work.join(tool);
    for dir in [root, &work, &cache] {
        if !directory(dir)? { return Ok(0); }
    }
    let mut total = 0u64;
    for entry in fs::read_dir(cache)? {
        let entry = entry?;
        let name = entry.file_name();
        let name = name.to_string_lossy();
        if name.starts_with("archive-") || name.starts_with(".partial-") {
            let meta = fs::symlink_metadata(entry.path())?;
            if meta.is_file() { total = total.saturating_add(meta.len()); }
        }
    }
    Ok(total)
}

#[derive(Serialize)]
struct Release { version: String, bytes: u64 }

#[derive(Serialize)]
struct Inventory { active: Option<String>, releases: Vec<Release>, cache_bytes: u64 }

fn inventory(root: &Path, tool: &str) -> io::Result<Inventory> {
    let mut result = Inventory { active: None, releases: Vec::new(), cache_bytes: cache_bytes(root, tool)? };
    let Some(target) = target(root, tool)? else { return Ok(result); };
    let active = read_small(&target.join("active"), 129).ok().map(|s| s.trim().to_owned());
    for entry in fs::read_dir(&target)? {
        let entry = entry?;
        let Ok(version) = entry.file_name().into_string() else { continue; };
        if let Some(path) = verified(&target, tool, &version) {
            if active.as_ref() == Some(&version) { result.active = Some(version.clone()); }
            result.releases.push(Release { version, bytes: bytes(&path)? });
        }
    }
    result.releases.sort_by(|a,b| b.version.cmp(&a.version));
    Ok(result)
}

fn select(root: &Path, tool: &str, version: Option<&str>) -> io::Result<()> {
    let _lock = Workspace::open(root, tool)?;
    let target = target(root, tool)?.ok_or_else(|| io::Error::other("component not installed"))?;
    let index = target.join("active");
    let Some(version) = version else {
        return match fs::remove_file(index) {
            Ok(()) => Ok(()),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(e),
        };
    };
    if verified(&target, tool, version).is_none() { return Err(io::Error::other("invalid component release")); }
    for _ in 0..32 {
        let tmp = target.join(format!(".active-rust-{}-{}", std::process::id(), TEMP_ID.fetch_add(1, Ordering::Relaxed)));
        let mut file = match OpenOptions::new().write(true).create_new(true).mode(0o600).open(&tmp) {
            Ok(file) => file,
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(e) => return Err(e),
        };
        let result = (|| {
            writeln!(file, "{version}")?;
            file.sync_all()?;
            fs::rename(&tmp, &index)
        })();
        if result.is_err() { let _ = fs::remove_file(tmp); }
        return result;
    }
    Err(io::Error::other("could not allocate active index"))
}

type Root = Arc<PathBuf>;
type Reply = (StatusCode, Json<Value>);

async fn run(f: impl FnOnce() -> io::Result<Value> + Send + 'static) -> Reply {
    match tokio::task::spawn_blocking(f).await {
        Ok(Ok(value)) => (StatusCode::OK, Json(value)),
        Ok(Err(error)) => (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": error.to_string()}))),
        Err(_) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success": false, "error": "component operation failed"}))),
    }
}

async fn list(State(root): State<Root>) -> Reply {
    run(move || {
        let mut items = BTreeMap::new();
        for (tool, _, _) in TOOLS { items.insert(*tool, inventory(&root, tool)?); }
        Ok(json!({"success": true, "components": items}))
    }).await
}

async fn choose(State(root): State<Root>, RoutePath(tool): RoutePath<String>, Json(body): Json<Value>) -> Reply {
    run(move || {
        let version = match body.get("version") {
            Some(Value::Null) => None,
            Some(Value::String(s)) => Some(s.as_str()),
            _ => return Err(io::Error::other("version must be a string or null")),
        };
        select(&root, &tool, version)?;
        Ok(json!({"success": true}))
    }).await
}

async fn clear(State(root): State<Root>, RoutePath(tool): RoutePath<String>) -> Reply {
    run(move || {
        component_workspace::clear_cache(&root, &tool)?;
        Ok(json!({"success": true}))
    }).await
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(home: &Path) -> io::Result<Router<S>> {
    if !home.is_absolute() { return Err(io::Error::other("invalid host home")); }
    let root = Arc::new(fs::canonicalize(home)?.join("components"));
    Ok(Router::new()
        .route("/api/local/components", get(list))
        .route("/api/local/components/{tool}/select", post(choose))
        .route("/api/local/components/{tool}/clear-cache", post(clear))
        .with_state(root))
}
