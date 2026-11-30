use axum::{
    body::Body,
    extract::{Path as AxumPath, Query, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use base64::Engine as _;
use flate2::{read::GzDecoder, write::GzEncoder, Compression};
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::{Digest, Sha256};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    sync::atomic::{AtomicU64, Ordering},
    os::unix::fs::PermissionsExt,
    path::{Component, Path, PathBuf},
    time::UNIX_EPOCH,
};
use tar::{Archive, Builder};
use zip::ZipArchive;

#[derive(Clone)]
pub struct FsState {
    pub home_dir: PathBuf,
    pub workspace_dir: PathBuf,
    pub projects_dir: PathBuf,
}

impl FsState {
    pub fn resolve_project_path(&self, project: Option<&str>, rel: &str) -> Result<PathBuf, String> {
        let base = project
            .filter(|s| !s.trim().is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| self.workspace_dir.clone());
        let candidate = if Path::new(rel).is_absolute() {
            PathBuf::from(rel)
        } else {
            base.join(rel)
        };
        if candidate
            .components()
            .any(|c| matches!(c, Component::ParentDir))
        {
            return Err("path traversal is not allowed".to_owned());
        }
        Ok(candidate)
    }

    pub fn attachments_dir(&self) -> PathBuf {
        self.home_dir.join(".antigem").join("attachments")
    }

    pub fn artifacts_dir(&self) -> PathBuf {
        self.home_dir.join(".antigem").join("artifacts")
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct FsItemNode {
    name: String,
    path: String,
    is_dir: bool,
    size: u64,
    mod_time: i64,
    hidden: bool,
    symlink: bool,
    ext: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    mode: Option<String>,
}

fn node_from_path(path: &Path) -> Option<FsItemNode> {
    let meta = fs::symlink_metadata(path).ok()?;
    let mod_time = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis().min(i64::MAX as u128) as i64)
        .unwrap_or(0);
    let name = path
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_else(|| path.to_string_lossy().into_owned());
    let hidden = name.starts_with('.');
    let ext = if meta.is_dir() { String::new() } else { path.extension().map(|e| format!(".{}", e.to_string_lossy().to_lowercase())).unwrap_or_default() };
    Some(FsItemNode {
        name,
        hidden,
        symlink: meta.file_type().is_symlink(),
        ext,
        path: path.to_string_lossy().into_owned(),
        is_dir: meta.is_dir(),
        size: meta.len(),
        mod_time,
        mode: Some(format!("{:o}", meta.permissions().mode() & 0o7777)),
    })
}

#[derive(Deserialize)]
pub struct TreeQuery {
    #[serde(default)]
    pub project: Option<String>,
    #[serde(default, alias = "dir")]
    pub path: Option<String>,
    #[serde(default)]
    pub android_compat: bool,
    #[serde(default = "default_depth")]
    pub depth: usize,
}

fn default_depth() -> usize {
    2
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct TreeNode {
    name: String,
    path: String,
    is_dir: bool,
    size: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    children: Option<Vec<TreeNode>>,
}

fn build_tree(dir: &Path, depth: usize, count: &mut usize) -> Vec<TreeNode> {
    if depth == 0 || *count > 5000 {
        return Vec::new();
    }
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut items: Vec<PathBuf> = entries.flatten().map(|e| e.path()).collect();
    items.sort_by(|a, b| {
        let ad = a.is_dir();
        let bd = b.is_dir();
        bd.cmp(&ad).then_with(|| a.file_name().cmp(&b.file_name()))
    });

    let mut nodes = Vec::new();
    for path in items {
        if *count > 5000 {
            break;
        }
        let name = path
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_default();
        if matches!(name.as_str(), ".git" | "node_modules" | "target" | ".gradle") {
            continue;
        }
        let Ok(meta) = fs::symlink_metadata(&path) else {
            continue;
        };
        *count += 1;
        let is_dir = meta.is_dir();
        let children = if is_dir && depth > 1 {
            Some(build_tree(&path, depth - 1, count))
        } else {
            None
        };
        nodes.push(TreeNode {
            name,
            path: path.to_string_lossy().into_owned(),
            is_dir,
            size: meta.len(),
            children,
        });
    }
    nodes
}

pub async fn file_tree(State(state): State<FsState>, Query(q): Query<TreeQuery>) -> Response {
    let root = match state.resolve_project_path(q.project.as_deref(), q.path.as_deref().unwrap_or("")) {
        Ok(p) => p,
        Err(e) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": e})),
            )
                .into_response()
        }
    };
    let mut count = 0;
    let tree = build_tree(&root, q.depth.min(6), &mut count);
    if q.android_compat {
        return Json(tree).into_response();
    }
    Json(json!({
        "success": true,
        "root": root.to_string_lossy(),
        "tree": tree,
    }))
    .into_response()
}

#[derive(Deserialize)]
pub struct FileReadQuery {
    #[serde(default)]
    pub project: Option<String>,
    pub path: String,
    #[serde(default)]
    pub android_compat: bool,
}

pub async fn file_read(State(state): State<FsState>, Query(q): Query<FileReadQuery>) -> Response {
    let path = match state.resolve_project_path(q.project.as_deref(), &q.path) {
        Ok(p) => p,
        Err(e) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": e})),
            )
                .into_response()
        }
    };
    let read = File::open(&path).and_then(|file| {
        let mut bytes = Vec::new();
        file.take((16 << 20) + 1).read_to_end(&mut bytes)?;
        Ok(bytes)
    });
    match read {
        Ok(bytes) => {
            if bytes.len() > 16 << 20 {
                return (
                    StatusCode::PAYLOAD_TOO_LARGE,
                    Json(json!({"success": false, "error": "file too large"})),
                )
                    .into_response();
            }
            if q.android_compat {
                let mime = guess_mime(&path);
                let category = if mime.starts_with("image/") { "image" }
                    else if mime.starts_with("audio/") { "audio" }
                    else if mime.starts_with("video/") { "video" }
                    else if mime == "application/pdf" { "pdf" }
                    else if std::str::from_utf8(&bytes).is_ok() && !bytes.contains(&0) { "text" }
                    else { "binary" };
                return Response::builder()
                    .header(header::CONTENT_TYPE, if category == "text" { "text/plain; charset=utf-8" } else { mime })
                    .header("X-File-Category", category)
                    .header("X-File-Mime", mime)
                    .body(Body::from(bytes))
                    .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
            }
            let content = String::from_utf8_lossy(&bytes).into_owned();
            Json(json!({
                "success": true,
                "path": path.to_string_lossy(),
                "content": content,
                "size": bytes.len(),
            }))
            .into_response()
        }
        Err(e) => (
            StatusCode::NOT_FOUND,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileSaveReq {
    #[serde(default)]
    pub project: Option<String>,
    pub path: String,
    pub content: String,
    #[serde(default)]
    pub expected_hash: Option<String>,
    #[serde(default)]
    pub force: bool,
}

// Serialize competing app writes and publish through a private unique sibling.
// External processes can still race the final comparison and rename.
static FILE_WRITES: std::sync::Mutex<()> = std::sync::Mutex::new(());
static TEMP_ID: AtomicU64 = AtomicU64::new(0);

fn digest(bytes: &[u8]) -> String {
    hex::encode(Sha256::digest(bytes))
}

pub(super) fn atomic_save(path: &Path, content: &[u8]) -> io::Result<()> {
    let parent = path.parent().ok_or_else(|| io::Error::other("missing parent"))?;
    fs::create_dir_all(parent)?;
    let mode = fs::metadata(path).map(|m| m.permissions().mode() & 0o777).unwrap_or(0o644);
    let temp = parent.join(format!(".agclio-save-{}-{}", std::process::id(),
        TEMP_ID.fetch_add(1, Ordering::Relaxed)));
    let mut file = OpenOptions::new().write(true).create_new(true).open(&temp)?;
    let result = (|| {
        file.set_permissions(fs::Permissions::from_mode(mode))?;
        file.write_all(content)?;
        file.sync_all()?;
        fs::rename(&temp, path)
    })();
    if result.is_err() { let _ = fs::remove_file(&temp); }
    result
}

pub async fn file_save(State(state): State<FsState>, Json(req): Json<FileSaveReq>) -> Response {
    let path = match state.resolve_project_path(req.project.as_deref(), &req.path) {
        Ok(p) => p,
        Err(e) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": e})),
            )
                .into_response()
        }
    };
    let _guard = FILE_WRITES.lock().unwrap_or_else(|e| e.into_inner());
    if !req.force {
        if let Some(expected) = req.expected_hash.as_deref().filter(|v| !v.is_empty()) {
            match fs::read(&path) {
                Ok(bytes) if digest(&bytes).eq_ignore_ascii_case(expected) => {},
                Ok(bytes) => return (StatusCode::CONFLICT, Json(json!({
                    "status": "conflict", "error": "CONFLICT",
                    "message": "File on disk has been modified externally",
                    "diskHash": digest(&bytes), "diskContent": String::from_utf8_lossy(&bytes)
                }))).into_response(),
                Err(e) if e.kind() == io::ErrorKind::NotFound => return (StatusCode::CONFLICT, Json(json!({
                    "status": "conflict", "error": "CONFLICT",
                    "message": "File on disk was removed", "diskHash": "", "diskContent": ""
                }))).into_response(),
                Err(e) => return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
            }
        }
    }
    match atomic_save(&path, req.content.as_bytes()) {
        Ok(()) => Json(json!({
            "success": true,
            "path": path.to_string_lossy(),
            "size": req.content.len(),
            "hash": digest(req.content.as_bytes()),
        }))
        .into_response(),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FilePatchReq {
    #[serde(default)]
    pub project: Option<String>,
    pub path: String,
    #[serde(default)]
    pub old_text: Option<String>,
    #[serde(default)]
    pub new_text: Option<String>,
    #[serde(default)]
    pub start_line: Option<usize>,
    #[serde(default)]
    pub end_line: Option<usize>,
    #[serde(default)]
    pub replacement: Option<String>,
}

pub async fn file_patch(State(state): State<FsState>, Json(req): Json<FilePatchReq>) -> Response {
    let path = match state.resolve_project_path(req.project.as_deref(), &req.path) {
        Ok(p) => p,
        Err(e) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": e})),
            )
                .into_response()
        }
    };
    let _guard = FILE_WRITES.lock().unwrap_or_else(|e| e.into_inner());
    let content = match fs::read_to_string(&path) {
        Ok(c) => c,
        Err(e) => {
            return (
                StatusCode::NOT_FOUND,
                Json(json!({"success": false, "error": e.to_string()})),
            )
                .into_response()
        }
    };
    let updated = match (req.start_line, req.end_line, req.replacement, req.old_text, req.new_text) {
        (Some(start), Some(end), Some(replacement), None, None) => {
            let mut lines: Vec<&str> = content.split('\n').collect();
            if start == 0 || start > end || end > lines.len() {
                return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "invalid line range"}))).into_response();
            }
            lines.splice(start - 1..end, replacement.split('\n'));
            lines.join("\n")
        }
        (None, None, None, Some(old), Some(new)) if !old.is_empty() && content.contains(&old) =>
            content.replacen(&old, &new, 1),
        (None, None, None, Some(_), Some(_)) =>
            return (StatusCode::CONFLICT, Json(json!({"success": false, "error": "target text not found"}))).into_response(),
        _ => return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "invalid patch parameters"}))).into_response(),
    };
    match atomic_save(&path, updated.as_bytes()) {
        Ok(()) => Json(json!({"success": true, "path": path.to_string_lossy()})).into_response(),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileCreateReq {
    #[serde(default)]
    pub project: Option<String>,
    pub path: String,
    #[serde(default)]
    pub is_dir: bool,
    #[serde(default)]
    pub content: Option<String>,
}

pub async fn file_create(State(state): State<FsState>, Json(req): Json<FileCreateReq>) -> Response {
    let path = match state.resolve_project_path(req.project.as_deref(), &req.path) {
        Ok(p) => p,
        Err(e) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": e})),
            )
                .into_response()
        }
    };
    let res = if req.is_dir {
        fs::create_dir_all(&path)
    } else {
        if let Some(parent) = path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        OpenOptions::new().write(true).create_new(true).open(&path)
            .and_then(|mut file| file.write_all(req.content.unwrap_or_default().as_bytes()))
    };
    match res {
        Ok(()) => Json(json!({"success": true, "path": path.to_string_lossy()})).into_response(),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

#[derive(Deserialize)]
pub struct FileDeleteReq {
    #[serde(default)]
    pub project: Option<String>,
    #[serde(default)]
    pub path: Option<String>,
    #[serde(default)]
    pub paths: Vec<String>,
}

pub async fn file_delete(State(state): State<FsState>, Json(req): Json<FileDeleteReq>) -> Response {
    let mut targets = req.paths;
    if let Some(p) = req.path {
        targets.push(p);
    }
    if targets.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "missing path"})),
        )
            .into_response();
    }
    for t in targets {
        let path = match state.resolve_project_path(req.project.as_deref(), &t) {
            Ok(p) => p,
            Err(e) => {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(json!({"success": false, "error": e})),
                )
                    .into_response()
            }
        };
        if path == Path::new("/") {
            return (
                StatusCode::FORBIDDEN,
                Json(json!({"success": false, "error": "refusing to delete root"})),
            )
                .into_response();
        }
        let res = match fs::symlink_metadata(&path) {
            Ok(m) if m.is_dir() => fs::remove_dir_all(&path),
            Ok(_) => fs::remove_file(&path),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(e),
        };
        if let Err(e) = res {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(json!({"success": false, "error": e.to_string()})),
            )
                .into_response();
        }
    }
    Json(json!({"success": true})).into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileRenameReq {
    #[serde(default)]
    pub project: Option<String>,
    #[serde(alias = "from", alias = "path", alias = "sourcePath")]
    pub old_path: String,
    #[serde(alias = "to", alias = "targetPath")]
    pub new_path: String,
}

pub async fn file_rename(State(state): State<FsState>, Json(req): Json<FileRenameReq>) -> Response {
    let from = match state.resolve_project_path(req.project.as_deref(), &req.old_path) {
        Ok(p) => p,
        Err(e) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": e})),
            )
                .into_response()
        }
    };
    let to = match state.resolve_project_path(req.project.as_deref(), &req.new_path) {
        Ok(p) => p,
        Err(e) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": e})),
            )
                .into_response()
        }
    };
    if let Some(parent) = to.parent() {
        let _ = fs::create_dir_all(parent);
    }
    match fs::rename(&from, &to) {
        Ok(()) => Json(json!({"success": true, "path": to.to_string_lossy()})).into_response(),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

fn copy_recursive(src: &Path, dst: &Path) -> io::Result<()> {
    let meta = fs::symlink_metadata(src)?;
    if meta.file_type().is_symlink() || fs::symlink_metadata(dst).is_ok_and(|m| m.file_type().is_symlink()) {
        return Err(io::Error::other("copying through symlinks is not supported"));
    }
    if meta.is_dir() {
        fs::create_dir_all(dst)?;
        for entry in fs::read_dir(src)? {
            let entry = entry?;
            copy_recursive(&entry.path(), &dst.join(entry.file_name()))?;
        }
    } else {
        if let Some(parent) = dst.parent() {
            fs::create_dir_all(parent)?;
        }
        fs::copy(src, dst)?;
    }
    Ok(())
}

pub async fn file_copy(State(state): State<FsState>, Json(req): Json<FileRenameReq>) -> Response {
    let from = match state.resolve_project_path(req.project.as_deref(), &req.old_path) {
        Ok(p) => p,
        Err(e) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": e})),
            )
                .into_response()
        }
    };
    let to = match state.resolve_project_path(req.project.as_deref(), &req.new_path) {
        Ok(p) => p,
        Err(e) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": e})),
            )
                .into_response()
        }
    };
    if to.starts_with(&from) {
        return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "cannot copy into the source"}))).into_response();
    }
    match copy_recursive(&from, &to) {
        Ok(()) => Json(json!({"success": true, "path": to.to_string_lossy()})).into_response(),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

// Resolve only the shared host tree; refuse symlink components.
pub(super) fn shared_project_path(root: &Path, input: &Path) -> io::Result<PathBuf> {
    let denied = || io::Error::new(io::ErrorKind::PermissionDenied, "path outside shared projects or symbolic link");
    let canonical = root.canonicalize()?;
    let relative = input.strip_prefix(root).or_else(|_| input.strip_prefix(&canonical)).map_err(|_| denied())?;
    let mut path = canonical.clone();
    for component in relative.components() {
        let Component::Normal(name) = component else { return Err(denied()); };
        path.push(name);
        if fs::symlink_metadata(&path)?.file_type().is_symlink() { return Err(denied()); }
    }
    Ok(path)
}

#[derive(Deserialize)]
pub struct ContentSearchQuery {
    #[serde(alias = "q")]
    query: String,
    #[serde(default, alias = "dir")]
    path: Option<String>,
    #[serde(default = "default_search_limit")]
    limit: usize,
}

pub async fn content_search(State(state): State<FsState>, Query(q): Query<ContentSearchQuery>) -> Response {
    let root = match shared_project_path(&state.projects_dir, q.path.as_deref().map(Path::new).unwrap_or(&state.projects_dir)) {
        Ok(path) if path.is_dir() => path,
        _ => return (StatusCode::BAD_REQUEST, Json(json!({"error": "invalid shared project directory"}))).into_response(),
    };
    if q.query.trim().is_empty() || q.query.len() > 4096 {
        return (StatusCode::BAD_REQUEST, Json(json!({"error": "invalid search pattern"}))).into_response();
    }
    let pattern = match regex::RegexBuilder::new(&q.query).size_limit(2 << 20).build() {
        Ok(pattern) => pattern,
        Err(e) => return (StatusCode::BAD_REQUEST, Json(json!({"error": e.to_string()}))).into_response(),
    };
    let limit = q.limit.clamp(1, 500);
    let result = tokio::task::spawn_blocking(move || {
        use std::os::unix::fs::OpenOptionsExt;
        let mut matches = Vec::new();
        let mut pending = vec![root.clone()];
        let mut visited = 0usize;
        let mut budget = 64usize << 20;
        let mut truncated = false;
        'walk: while let Some(dir) = pending.pop() {
            if shared_project_path(&root, &dir).is_err() || fs::symlink_metadata(&dir).map(|m| !m.is_dir()).unwrap_or(true) { continue; }
            let Ok(entries) = fs::read_dir(dir) else { continue };
            for entry in entries.flatten() {
                visited += 1;
                if visited > 20_000 || budget == 0 || matches.len() == limit {
                    truncated = true;
                    break 'walk;
                }
                let name = entry.file_name();
                let name = name.to_string_lossy();
                if name.starts_with('.') || matches!(name.as_ref(), "node_modules" | "target" | "build") { continue; }
                let path = entry.path();
                let Ok(meta) = fs::symlink_metadata(&path) else { continue };
                if meta.is_dir() { pending.push(path); continue; }
                if !meta.is_file() || meta.len() > 1 << 20 { continue; }
                let Ok(file) = OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(&path) else { continue };
                if !file.metadata().map(|m| m.is_file()).unwrap_or(false) { continue; }
                let mut bytes = Vec::new();
                let cap = budget.min((1 << 20) + 1);
                if file.take(cap as u64).read_to_end(&mut bytes).is_err() { continue; }
                budget -= bytes.len();
                if bytes.len() == cap { truncated = true; continue; }
                if bytes.contains(&0) { continue; }
                let Ok(content) = std::str::from_utf8(&bytes) else { continue };
                for (i, line) in content.lines().enumerate() {
                    if pattern.is_match(line) {
                        matches.push(json!({"path": path.to_string_lossy(), "lineNumber": i + 1, "lineText": line.trim()}));
                        if matches.len() == limit { truncated = true; break 'walk; }
                    }
                }
            }
        }
        (matches, truncated)
    }).await;
    match result {
        Ok((matches, truncated)) => {
            let mut response = Json(matches).into_response();
            if truncated { response.headers_mut().insert("X-Search-Truncated", axum::http::HeaderValue::from_static("true")); }
            response
        }
        Err(_) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": "search interrupted"}))).into_response(),
    }
}

#[derive(Deserialize)]
pub struct SearchQuery {
    #[serde(default, alias = "dir")]
    pub path: Option<String>,
    #[serde(alias = "q")]
    pub query: String,
    #[serde(default = "explorer_search_limit")]
    pub limit: usize,
    #[serde(default)]
    pub hidden: Option<u8>,
    #[serde(default)]
    pub files: Option<u8>,
}
fn explorer_search_limit() -> usize { 300 }
fn default_search_limit() -> usize { 100 }

pub async fn file_search(State(state): State<FsState>, Query(q): Query<SearchQuery>) -> Response {
    let root = match shared_project_path(&state.projects_dir, q.path.as_deref().map(Path::new).unwrap_or(&state.projects_dir)) {
        Ok(p) if p.is_dir() => p,
        _ => return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "invalid shared project directory"}))).into_response(),
    };
    let needle = q.query.trim().to_lowercase();
    let max_results = q.limit.clamp(1, 2000);
    let include_hidden = q.hidden == Some(1);
    let files_only = q.files == Some(1);
    let result = tokio::task::spawn_blocking(move || {
        let mut results = Vec::new();
        let mut stack = vec![root.clone()];
        let mut visited = 0usize;
        let mut truncated = false;
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(8);
        if !needle.is_empty() {
            'walk: while let Some(dir) = stack.pop() {
                if shared_project_path(&root, &dir).is_err() { continue; }
                let Ok(entries) = fs::read_dir(&dir) else { continue };
                for entry in entries.flatten() {
                    visited += 1;
                    if visited > 100_000 || std::time::Instant::now() >= deadline || results.len() >= max_results {
                        truncated = true;
                        break 'walk;
                    }
                    let path = entry.path();
                    let name = entry.file_name().to_string_lossy().into_owned();
                    if !include_hidden && name.starts_with('.') { continue; }
                    let Ok(meta) = fs::symlink_metadata(&path) else { continue; };
                    if meta.is_dir() && !matches!(name.as_str(), ".git" | ".gradle" | "node_modules" | "target" | "build") {
                        stack.push(path.clone());
                    }
                    let matched = if needle.contains('/') {
                        path.strip_prefix(&root).map(|p| p.to_string_lossy().to_lowercase().contains(&needle)).unwrap_or(false)
                    } else { name.to_lowercase().contains(&needle) };
                    if matched && (!files_only || !meta.is_dir()) {
                        if let Some(node) = node_from_path(&path) { results.push(node); }
                    }
                }
            }
        }
        results.sort_by(|a,b| b.is_dir.cmp(&a.is_dir).then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase())));
        (results, truncated)
    }).await;
    match result {
        Ok((items, truncated)) => Json(json!({"success": true, "items": items, "truncated": truncated})).into_response(),
        Err(_) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success": false, "error": "search interrupted"}))).into_response(),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UploadReq {
    pub filename: String,
    pub base64_data: String,
    #[serde(default)]
    #[allow(dead_code)]
    pub project_path: Option<String>,
}

pub async fn upload_base64(State(state): State<FsState>, Json(req): Json<UploadReq>) -> Response {
    let safe_name = Path::new(&req.filename)
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("upload.bin")
        .to_owned();
    let raw = match base64::engine::general_purpose::STANDARD.decode(req.base64_data.trim()) {
        Ok(b) => b,
        Err(e) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": format!("invalid base64: {e}")})),
            )
                .into_response()
        }
    };
    let dir = state.attachments_dir();
    if let Err(e) = fs::create_dir_all(&dir) {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response();
    }
    let id = format!(
        "{}",
        std::time::SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0)
    );
    let saved_name = format!("{id}_{safe_name}");
    let dest = dir.join(&saved_name);
    if let Err(e) = fs::write(&dest, &raw) {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response();
    }
    let ext = Path::new(&safe_name)
        .extension()
        .and_then(|s| s.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    let is_image = matches!(ext.as_str(), "png" | "jpg" | "jpeg" | "gif" | "webp" | "bmp");
    Json(json!({
        "success": true,
        "id": id,
        "name": safe_name,
        "savedName": saved_name,
        "path": dest.to_string_lossy(),
        "isImage": is_image,
        "size": raw.len(),
        "url": format!("/attachments/{saved_name}"),
    }))
    .into_response()
}

// ============================================================================
// Filesystem Explorer Endpoints (/api/fs/*)
// ============================================================================

pub async fn fs_roots(State(state): State<FsState>) -> impl IntoResponse {
    Json(json!({"success": true, "home": state.projects_dir.to_string_lossy(),
        "roots": [{"name": "Projects", "path": state.projects_dir.to_string_lossy(), "kind": "projects"}]}))
}

#[derive(Deserialize)]
pub struct PathQuery {
    #[serde(default, alias = "dir")]
    pub path: Option<String>,
    #[serde(default)]
    pub android_compat: bool,
}

pub async fn fs_browse(State(state): State<FsState>, Query(q): Query<PathQuery>) -> Response {
    let dir = q
        .path
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(|| state.projects_dir.clone());
    let dir = match shared_project_path(&state.projects_dir, &dir) {
        Ok(dir) if dir.is_dir() => dir,
        _ => return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "invalid shared project directory"}))).into_response(),
    };
    let entries = match fs::read_dir(&dir) {
        Ok(e) => e,
        Err(e) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": e.to_string()})),
            )
                .into_response()
        }
    };
    let mut items: Vec<FsItemNode> = entries
        .flatten()
        .filter_map(|e| node_from_path(&e.path()))
        .collect();
    items.sort_by(|a, b| b.is_dir.cmp(&a.is_dir).then_with(|| a.name.cmp(&b.name)));
    let parent = dir.parent().filter(|p| p.starts_with(&state.projects_dir))
        .map(|p| p.to_string_lossy().into_owned());
    let home = &state.projects_dir;
    Json(json!({
        "success": true,
        "path": dir.to_string_lossy(),
        "parent": parent,
        "currentPath": dir.to_string_lossy(),
        "parentPath": parent,
        "homePath": home.to_string_lossy(),
        "directories": items.iter().filter(|item| item.is_dir).collect::<Vec<_>>(),
        "items": items,
    }))
    .into_response()
}

pub async fn fs_stat(State(state): State<FsState>, Query(q): Query<PathQuery>) -> Response {
    let Some(p) = q.path else { return StatusCode::BAD_REQUEST.into_response(); };
    let path = match shared_project_path(&state.projects_dir, Path::new(&p)) {
        Ok(path) => path,
        Err(e) => return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": e.to_string()}))).into_response(),
    };
    let Some(node) = node_from_path(&path) else { return StatusCode::NOT_FOUND.into_response(); };
    let meta = match fs::symlink_metadata(&path) {
        Ok(m) => m,
        Err(_) => return StatusCode::NOT_FOUND.into_response(),
    };
    let mode = meta.permissions().mode() & 0o777;
    let mut result = serde_json::to_value(&node).unwrap_or_else(|_| json!({}));
    if let Some(obj) = result.as_object_mut() {
        obj.insert("success".into(), json!(true));
        obj.insert("modeOctal".into(), json!(format!("{mode:04o}")));
        obj.insert("mime".into(), json!(if meta.is_dir() { "inode/directory" } else { guess_mime(&path) }));
        obj.insert("readable".into(), json!(mode & 0o400 != 0));
        obj.insert("writable".into(), json!(mode & 0o200 != 0));
        obj.insert("executable".into(), json!(!meta.is_dir() && mode & 0o100 != 0));
        obj.insert("partial".into(), json!(meta.is_dir()));
    }
    Json(result).into_response()
}

#[derive(Deserialize)]
pub struct MkdirReq {
    pub path: String,
}

pub async fn fs_mkdir(Json(req): Json<MkdirReq>) -> Response {
    match fs::create_dir_all(&req.path) {
        Ok(()) => Json(json!({"success": true, "path": req.path})).into_response(),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

#[derive(Deserialize)]
pub struct ChmodReq {
    pub path: String,
    pub mode: String,
}

pub async fn fs_chmod(Json(req): Json<ChmodReq>) -> Response {
    let parsed = u32::from_str_radix(req.mode.trim().trim_start_matches('0'), 8)
        .or_else(|_| u32::from_str_radix(req.mode.trim(), 8));
    let Ok(mode) = parsed else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "invalid octal mode"})),
        )
            .into_response();
    };
    match fs::set_permissions(&req.path, fs::Permissions::from_mode(mode)) {
        Ok(()) => Json(json!({"success": true})).into_response(),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

#[derive(Deserialize)]
pub struct TransferReq {
    pub op: String, // "copy" | "move"
    pub sources: Vec<String>,
    pub destination: String,
}

pub async fn fs_transfer(Json(req): Json<TransferReq>) -> Response {
    let dest_dir = PathBuf::from(&req.destination);
    if !dest_dir.is_dir() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "destination is not a directory"})),
        )
            .into_response();
    }
    for src in &req.sources {
        let src_path = Path::new(src);
        let Some(name) = src_path.file_name() else {
            continue;
        };
        let target = dest_dir.join(name);
        let res = match req.op.as_str() {
            "move" => fs::rename(src_path, &target).or_else(|_| {
                copy_recursive(src_path, &target)?;
                if src_path.is_dir() {
                    fs::remove_dir_all(src_path)
                } else {
                    fs::remove_file(src_path)
                }
            }),
            "copy" => copy_recursive(src_path, &target),
            _ => Err(io::Error::new(io::ErrorKind::InvalidInput, "unknown op")),
        };
        if let Err(e) = res {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(json!({"success": false, "error": e.to_string()})),
            )
                .into_response();
        }
    }
    Json(json!({"success": true})).into_response()
}

#[derive(Deserialize)]
pub struct CompressReq {
    pub sources: Vec<String>,
    pub destination: String,
}

pub async fn fs_compress(Json(req): Json<CompressReq>) -> Response {
    let res = (|| -> io::Result<()> {
        let out = File::create(&req.destination)?;
        let enc = GzEncoder::new(out, Compression::default());
        let mut tar = Builder::new(enc);
        for src in &req.sources {
            let p = Path::new(src);
            let name = p
                .file_name()
                .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "invalid source"))?;
            if p.is_dir() {
                tar.append_dir_all(name, p)?;
            } else {
                tar.append_path_with_name(p, name)?;
            }
        }
        tar.finish()?;
        Ok(())
    })();
    match res {
        Ok(()) => Json(json!({"success": true, "path": req.destination})).into_response(),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

#[derive(Deserialize)]
pub struct ExtractReq {
    pub archive: String,
    pub destination: String,
}

pub async fn fs_extract(Json(req): Json<ExtractReq>) -> Response {
    let archive = Path::new(&req.archive);
    let dest = Path::new(&req.destination);
    let lower = req.archive.to_ascii_lowercase();
    let res = if lower.ends_with(".zip") {
        (|| -> io::Result<()> {
            fs::create_dir_all(dest)?;
            let f = File::open(archive)?;
            let mut zip = ZipArchive::new(f)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
            for i in 0..zip.len() {
                let mut entry = zip
                    .by_index(i)
                    .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
                let Some(rel) = entry.enclosed_name().map(|p| p.to_path_buf()) else {
                    continue;
                };
                let target = dest.join(rel);
                if entry.is_dir() {
                    fs::create_dir_all(&target)?;
                } else {
                    if let Some(p) = target.parent() {
                        fs::create_dir_all(p)?;
                    }
                    let mut out = File::create(&target)?;
                    io::copy(&mut entry, &mut out)?;
                }
            }
            Ok(())
        })()
    } else if lower.ends_with(".tar.gz") || lower.ends_with(".tgz") {
        fs::create_dir_all(dest)
            .and_then(|_| crate::components::extract::unpack_tar_gz(archive, dest, ""))
    } else {
        Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "unsupported archive format",
        ))
    };
    match res {
        Ok(()) => Json(json!({"success": true})).into_response(),
        Err(e) => (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

pub async fn fs_archive_list(Query(q): Query<PathQuery>) -> Response {
    let Some(p) = q.path else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "missing path"})),
        )
            .into_response();
    };
    let lower = p.to_ascii_lowercase();
    let mut entries = Vec::new();
    let res = if lower.ends_with(".zip") {
        File::open(&p)
            .and_then(|f| {
                ZipArchive::new(f)
                    .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
            })
            .and_then(|mut zip| {
                for i in 0..zip.len().min(5000) {
                    if let Ok(e) = zip.by_index(i) {
                        entries.push(json!({
                            "name": e.name(),
                            "size": e.size(),
                            "isDir": e.is_dir(),
                        }));
                    }
                }
                Ok(())
            })
    } else if lower.ends_with(".tar.gz") || lower.ends_with(".tgz") {
        File::open(&p).and_then(|f| {
            let mut tar = Archive::new(GzDecoder::new(f));
            for entry in tar.entries()?.take(5000) {
                if let Ok(e) = entry {
                    if let Ok(path) = e.path() {
                        entries.push(json!({
                            "name": path.to_string_lossy(),
                            "size": e.header().size().unwrap_or(0),
                            "isDir": e.header().entry_type().is_dir(),
                        }));
                    }
                }
            }
            Ok(())
        })
    } else {
        Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "unsupported archive format",
        ))
    };
    match res {
        Ok(()) => Json(json!({"success": true, "entries": entries})).into_response(),
        Err(e) => (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

pub async fn serve_attachment(State(state): State<FsState>, AxumPath(rel): AxumPath<String>) -> Response {
    serve_under(&state.attachments_dir(), &rel).await
}
pub async fn serve_artifact(State(state): State<FsState>, AxumPath(rel): AxumPath<String>) -> Response {
    serve_under(&state.artifacts_dir(), &rel).await
}
async fn serve_under(base: &Path, rel: &str) -> Response {
    if Path::new(rel).components().any(|c| !matches!(c, Component::Normal(_))) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    super::fs_stream::stream_under(base, &base.join(rel)).await
}

pub(super) fn guess_mime(path: &Path) -> &'static str {
    match path
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("")
        .to_ascii_lowercase()
        .as_str()
    {
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "svg" => "image/svg+xml",
        "json" => "application/json",
        "html" | "htm" => "text/html; charset=utf-8",
        "css" => "text/css; charset=utf-8",
        "js" | "mjs" => "application/javascript; charset=utf-8",
        "txt" | "md" | "rs" | "kt" | "go" | "py" => "text/plain; charset=utf-8",
        "pdf" => "application/pdf",
        _ => "application/octet-stream",
    }
}

#[cfg(test)]
mod editor_tests {
    use super::*;
    use axum::body::to_bytes;
    use tempfile::TempDir;

    #[tokio::test]
    async fn editor_save_conflicts_and_preserves_existing_content() {
        let dir = TempDir::new().unwrap();
        let file = dir.path().join("sample.txt");
        fs::write(&file, "disk").unwrap();
        let state = FsState { home_dir: dir.path().into(), workspace_dir: dir.path().into(), projects_dir: dir.path().into() };
        let response = file_save(State(state.clone()), Json(FileSaveReq {
            project: None, path: file.to_string_lossy().into_owned(), content: "new".into(),
            expected_hash: Some(digest(b"old")), force: false,
        })).await;
        assert_eq!(response.status(), StatusCode::CONFLICT);
        assert_eq!(fs::read_to_string(&file).unwrap(), "disk");
        let response = file_save(State(state.clone()), Json(FileSaveReq {
            project: None, path: file.to_string_lossy().into_owned(), content: "new".into(),
            expected_hash: Some(digest(b"disk")), force: false,
        })).await;
        assert_eq!(response.status(), StatusCode::OK);
        let response = file_read(State(state), Query(FileReadQuery {
            project: None, path: file.to_string_lossy().into_owned(), android_compat: true,
        })).await;
        assert_eq!(response.headers()["X-File-Category"], "text");
        assert_eq!(&to_bytes(response.into_body(), 1024).await.unwrap()[..], b"new");
    }
}
