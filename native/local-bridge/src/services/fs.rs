use axum::{
    body::Body,
    extract::{Path as AxumPath, Query, State},
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use base64::Engine as _;
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::{Digest, Sha256};
use std::{
    ffi::OsStr,
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    sync::atomic::{AtomicU64, Ordering},
    os::{fd::AsRawFd, unix::{ffi::OsStrExt, fs::{OpenOptionsExt, PermissionsExt}}},
    path::{Component, Path, PathBuf},
    time::UNIX_EPOCH,
};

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
pub(super) struct FsItemNode {
    pub(super) name: String,
    pub(super) path: String,
    pub(super) is_dir: bool,
    size: u64,
    mod_time: i64,
    hidden: bool,
    symlink: bool,
    ext: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    mode: Option<String>,
}

pub(super) fn node_from_path(path: &Path) -> Option<FsItemNode> {
    let meta = fs::symlink_metadata(path).ok()?;
    Some(node_from_metadata(path, &meta))
}

pub(super) fn node_from_metadata(path: &Path, meta: &fs::Metadata) -> FsItemNode {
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
    FsItemNode {
        name,
        hidden,
        symlink: meta.file_type().is_symlink(),
        ext,
        path: path.to_string_lossy().into_owned(),
        is_dir: meta.is_dir(),
        size: meta.len(),
        mod_time,
        mode: Some(format!("{:o}", meta.permissions().mode() & 0o7777)),
    }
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

fn fd_path(dir: &File) -> PathBuf {
    PathBuf::from(format!("/proc/self/fd/{}", dir.as_raw_fd()))
}

fn build_tree(root: &Path, dir: &Path, displayed: &Path, depth: usize, count: &mut usize) -> Vec<TreeNode> {
    if depth == 0 || *count > 5000 { return Vec::new(); }
    let Ok(fd) = super::fs_actions::open_directory(root, dir) else { return Vec::new(); };
    let base = fd_path(&fd);
    let Ok(entries) = fs::read_dir(&base) else { return Vec::new(); };
    let mut items: Vec<(std::ffi::OsString, fs::Metadata)> = entries.flatten()
        .filter_map(|entry| {
            let name = entry.file_name();
            let meta = fs::symlink_metadata(base.join(&name)).ok()?;
            Some((name, meta))
        }).collect();
    items.sort_by(|(an,am),(bn,bm)| bm.is_dir().cmp(&am.is_dir()).then_with(|| an.cmp(bn)));
    let mut nodes = Vec::new();
    for (name, meta) in items {
        if *count >= 5000 { break; }
        let Some(label) = name.to_str() else { continue; };
        if matches!(label, ".git" | "node_modules" | "target" | ".gradle") { continue; }
        let path = dir.join(&name);
        let is_dir = meta.is_dir() && !meta.file_type().is_symlink();
        *count += 1;
        let children = if is_dir && depth > 1 { Some(build_tree(root, &path, &displayed.join(&name), depth - 1, count)) } else { None };
        nodes.push(TreeNode { name: label.to_owned(), path: displayed.join(&name).to_string_lossy().into_owned(), is_dir, size: meta.len(), children });
    }
    nodes
}

pub async fn file_tree(State(state): State<FsState>, Query(q): Query<TreeQuery>) -> Response {
    match tokio::task::spawn_blocking(move || {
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
        file_tree_under(&state.projects_dir, &root, &root, q.depth, q.android_compat)
    }).await {
        Ok(response) => response,
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub(super) fn file_tree_under(scope: &Path, dir: &Path, displayed: &Path, depth: usize, android_compat: bool) -> Response {
    if let Err(error)=super::fs_actions::open_directory(scope,dir) {
        return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":error.to_string()}))).into_response();
    }
    let mut count = 0;
    let tree = build_tree(scope, dir, displayed, depth.min(6), &mut count);
    if android_compat {
        return Json(tree).into_response();
    }
    Json(json!({
        "success": true,
        "root": displayed.to_string_lossy(),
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

pub async fn file_read(State(state): State<FsState>, Query(q): Query<FileReadQuery>, headers: HeaderMap) -> Response {
    match tokio::task::spawn_blocking(move || {
        let path = match state.resolve_project_path(q.project.as_deref(), &q.path) {
            Ok(path) => path,
            Err(error) => return (StatusCode::BAD_REQUEST, Json(json!({"success":false,"error":error}))).into_response(),
        };
        file_read_under(&state.projects_dir, &path, q.android_compat, &headers)
    }).await {
        Ok(response) => response,
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub(super) fn file_read_under(root: &Path, path: &Path, android_compat: bool, headers: &HeaderMap) -> Response {
    let read = super::fs_stream::open_regular(root, path).and_then(|file| {
        let mut bytes = Vec::new();
        file.take((16 << 20) + 1).read_to_end(&mut bytes)?;
        Ok(bytes)
    });
    match read {
        Ok(bytes) if bytes.len() > 16 << 20 =>
            (StatusCode::PAYLOAD_TOO_LARGE, Json(json!({"success":false,"error":"file too large"}))).into_response(),
        Ok(bytes) => {
            if android_compat {
                let mime = guess_mime(path);
                let category = if mime == "image/svg+xml" && std::str::from_utf8(&bytes).is_ok() && !bytes.contains(&0) {"text"}
                    else if mime.starts_with("image/") {"image"}
                    else if mime.starts_with("audio/") {"audio"}
                    else if mime.starts_with("video/") {"video"}
                    else if mime == "application/pdf" {"pdf"}
                    else if std::str::from_utf8(&bytes).is_ok() && !bytes.contains(&0) {"text"}
                    else {"binary"};
                let mut response = Response::builder()
                    .header(header::CONTENT_TYPE, if category == "text" {"text/plain; charset=utf-8"} else {mime})
                    .header("X-File-Category", category).header("X-File-Mime", mime);
                if category == "text" {
                    let hash = digest(&bytes);
                    let etag = format!("\"{hash}\"");
                    if headers.get(header::IF_NONE_MATCH).and_then(|v| v.to_str().ok()) == Some(etag.as_str()) {
                        return Response::builder().status(StatusCode::NOT_MODIFIED)
                            .header(header::ETAG, etag).header("X-Agclio-Text-Sha256", hash)
                            .body(Body::empty()).unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
                    }
                    response = response.header(header::ETAG, etag).header("X-Agclio-Text-Sha256", hash);
                }
                return response.body(Body::from(bytes)).unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
            }
            #[derive(Serialize)]
            struct FileReadBody<'a> {
                success: bool,
                path: std::borrow::Cow<'a, str>,
                content: std::borrow::Cow<'a, str>,
                size: usize,
            }
            Json(FileReadBody {
                success: true,
                path: path.to_string_lossy(),
                content: String::from_utf8_lossy(&bytes),
                size: bytes.len(),
            }).into_response()
        }
        Err(error) => {
            let status = if error.kind()==io::ErrorKind::NotFound {StatusCode::NOT_FOUND}
                else if error.kind()==io::ErrorKind::PermissionDenied {StatusCode::FORBIDDEN}
                else {StatusCode::BAD_REQUEST};
            (status,Json(json!({"success":false,"error":error.to_string()}))).into_response()
        }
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
    let mode = fs::metadata(path).map(|m| m.permissions().mode() & 0o777).unwrap_or(0o600);
    let temp = parent.join(format!(".agclio-save-{}-{}", std::process::id(),
        TEMP_ID.fetch_add(1, Ordering::Relaxed)));
    let mut file = OpenOptions::new().write(true).create_new(true).mode(mode).open(&temp)?;
    let result = (|| {
        file.set_permissions(fs::Permissions::from_mode(mode))?;
        file.write_all(content)?;
        file.sync_all()?;
        fs::rename(&temp, path)?;
        if let Ok(dir) = fs::File::open(parent) {
            let _ = dir.sync_all();
        }
        Ok(())
    })();
    if result.is_err() { let _ = fs::remove_file(&temp); }
    result
}

enum AtomicSaveResult { Saved, Conflict(Option<Vec<u8>>) }

fn atomic_save_under(root: &Path, path: &Path, content: &[u8], expected_hash: Option<&str>, force: bool)
    -> io::Result<AtomicSaveResult> {
    let (parent, _, name) = super::fs_stream::parent_and_name(root, path)?;
    let target = OsStr::from_bytes(name.as_bytes());
    let existing = super::fs_stream::open_at(&parent, target, libc::O_RDONLY | libc::O_NONBLOCK, 0);
    let mode = match existing {
        Ok(file) => {
            let meta = file.metadata()?;
            if !meta.is_file() { return Err(io::Error::new(io::ErrorKind::InvalidInput, "target is not a regular file")); }
            let mode = meta.permissions().mode() & 0o777;
            if !force {
                if let Some(expected) = expected_hash {
                    let mut bytes = Vec::new();
                    file.take((16 << 20) + 1).read_to_end(&mut bytes)?;
                    if bytes.len() > 16 << 20 { return Err(io::Error::new(io::ErrorKind::InvalidData, "conflict file exceeds editor limit")); }
                    if !digest(&bytes).eq_ignore_ascii_case(expected) {
                        return Ok(AtomicSaveResult::Conflict(Some(bytes)));
                    }
                }
            }
            mode
        }
        Err(error) if error.kind() == io::ErrorKind::NotFound => {
            if !force && expected_hash.is_some() { return Ok(AtomicSaveResult::Conflict(None)); }
            0o644
        }
        Err(error) => return Err(error),
    };
    let temporary = format!(".agclio-save-{}-{}", std::process::id(), TEMP_ID.fetch_add(1, Ordering::Relaxed));
    let temp_name = std::ffi::CString::new(temporary.as_str()).expect("generated temporary name");
    let mut file = super::fs_stream::open_at(&parent, OsStr::new(&temporary),
        libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL, 0o600)?;
    let result = (|| -> io::Result<AtomicSaveResult> {
        file.set_permissions(fs::Permissions::from_mode(mode))?;
        file.write_all(content)?;
        file.sync_all()?;
        // A CLI can write the target while the editor's temporary file is
        // being staged. Recheck the expected bytes immediately before publish.
        if !force {
            if let Some(expected) = expected_hash {
                match super::fs_stream::open_at(&parent, target, libc::O_RDONLY | libc::O_NONBLOCK, 0) {
                    Ok(current) => {
                        if !current.metadata()?.is_file() {
                            return Err(io::Error::new(io::ErrorKind::InvalidInput, "target is not a regular file"));
                        }
                        let mut bytes = Vec::new();
                        current.take((16 << 20) + 1).read_to_end(&mut bytes)?;
                        if bytes.len() > 16 << 20 {
                            return Err(io::Error::new(io::ErrorKind::InvalidData, "conflict file exceeds editor limit"));
                        }
                        if !digest(&bytes).eq_ignore_ascii_case(expected) {
                            return Ok(AtomicSaveResult::Conflict(Some(bytes)));
                        }
                    }
                    Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(AtomicSaveResult::Conflict(None)),
                    Err(error) => return Err(error),
                }
            }
        }
        let rc = unsafe { libc::renameat(parent.as_raw_fd(), temp_name.as_ptr(), parent.as_raw_fd(), name.as_ptr()) };
        if rc != 0 { return Err(io::Error::last_os_error()); }
        if unsafe { libc::fsync(parent.as_raw_fd()) } != 0 { return Err(io::Error::last_os_error()); }
        Ok(AtomicSaveResult::Saved)
    })();
    if !matches!(&result, Ok(AtomicSaveResult::Saved)) {
        unsafe { libc::unlinkat(parent.as_raw_fd(), temp_name.as_ptr(), 0); }
    }
    result
}

fn conflict_response(bytes: Option<Vec<u8>>, removed_message: &str) -> Response {
    match bytes {
        Some(bytes) => (StatusCode::CONFLICT, Json(json!({
            "status":"conflict","error":"CONFLICT","message":"File on disk has been modified externally",
            "diskHash":digest(&bytes),"diskContent":String::from_utf8_lossy(&bytes)
        }))).into_response(),
        None => (StatusCode::CONFLICT, Json(json!({
            "status":"conflict","error":"CONFLICT","message":removed_message,"diskHash":"","diskContent":""
        }))).into_response(),
    }
}

pub async fn file_save(State(state): State<FsState>, Json(req): Json<FileSaveReq>) -> Response {
    match tokio::task::spawn_blocking(move || {
        let path = match state.resolve_project_path(req.project.as_deref(), &req.path) {
            Ok(path) => path,
            Err(error) => return (StatusCode::BAD_REQUEST, Json(json!({"success":false,"error":error}))).into_response(),
        };
        file_save_under(&state.projects_dir, &path, &path, req)
    }).await {
        Ok(response) => response,
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub(super) fn file_save_under(root: &Path, path: &Path, displayed: &Path, req: FileSaveReq) -> Response {
    if req.content.len()>16<<20 { return (StatusCode::PAYLOAD_TOO_LARGE,Json(json!({"success":false,"error":"file too large"}))).into_response(); }
    let _guard = FILE_WRITES.lock().unwrap_or_else(|e| e.into_inner());
    let expected = req.expected_hash.as_deref().filter(|value| !value.is_empty());
    match atomic_save_under(root, path, req.content.as_bytes(), expected, req.force) {
        Ok(AtomicSaveResult::Saved) => Json(json!({
            "success":true,"path":displayed.to_string_lossy(),"size":req.content.len(),"hash":digest(req.content.as_bytes())
        })).into_response(),
        Ok(AtomicSaveResult::Conflict(bytes)) => conflict_response(bytes, "File on disk was removed"),
        Err(error) => {
            let status = match error.kind() {
                io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
                io::ErrorKind::PermissionDenied => StatusCode::FORBIDDEN,
                io::ErrorKind::InvalidInput | io::ErrorKind::InvalidData => StatusCode::BAD_REQUEST,
                _ => StatusCode::INTERNAL_SERVER_ERROR,
            };
            (status,Json(json!({"success":false,"error":error.to_string()}))).into_response()
        }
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
    match tokio::task::spawn_blocking(move || {
        let path = match state.resolve_project_path(req.project.as_deref(), &req.path) {
            Ok(path) => path,
            Err(error) => return (StatusCode::BAD_REQUEST, Json(json!({"success":false,"error":error}))).into_response(),
        };
        file_patch_under(&state.projects_dir, &path, &path, req)
    }).await {
        Ok(response) => response,
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub(super) fn file_patch_under(root: &Path, path: &Path, displayed: &Path, req: FilePatchReq) -> Response {
    let _guard = FILE_WRITES.lock().unwrap_or_else(|e| e.into_inner());
    let mut bytes = Vec::new();
    let file = match super::fs_stream::open_regular(root, path) {
        Ok(file) => file,
        Err(error) => return (StatusCode::NOT_FOUND,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    };
    if let Err(error) = file.take((16 << 20) + 1).read_to_end(&mut bytes) {
        return (StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":error.to_string()}))).into_response();
    }
    if bytes.len() > 16 << 20 { return (StatusCode::PAYLOAD_TOO_LARGE,Json(json!({"success":false,"error":"file too large"}))).into_response(); }
    let content = match std::str::from_utf8(&bytes) {
        Ok(content) if !content.contains('\0') => content,
        _ => return (StatusCode::UNSUPPORTED_MEDIA_TYPE,Json(json!({"success":false,"error":"file is not UTF-8 text"}))).into_response(),
    };
    let updated = match (req.start_line,req.end_line,req.replacement,req.old_text,req.new_text) {
        (Some(start),Some(end),Some(replacement),None,None) => {
            let mut lines: Vec<&str> = content.split('\n').collect();
            if start==0 || start>end || end>lines.len() {
                return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":"invalid line range"}))).into_response();
            }
            lines.splice(start-1..end,replacement.split('\n'));
            lines.join("\n")
        }
        (None,None,None,Some(old),Some(new)) if !old.is_empty() && content.contains(&old) => content.replacen(&old,&new,1),
        (None,None,None,Some(_),Some(_)) => return (StatusCode::CONFLICT,Json(json!({"success":false,"error":"target text not found"}))).into_response(),
        _ => return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":"invalid patch parameters"}))).into_response(),
    };
    if updated.len()>16<<20 { return (StatusCode::PAYLOAD_TOO_LARGE,Json(json!({"success":false,"error":"file too large"}))).into_response(); }
    match atomic_save_under(root,path,updated.as_bytes(),Some(&digest(&bytes)),false) {
        Ok(AtomicSaveResult::Saved) => Json(json!({"success":true,"path":displayed.to_string_lossy()})).into_response(),
        Ok(AtomicSaveResult::Conflict(disk)) => conflict_response(disk,"File on disk was removed"),
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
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
    match tokio::task::spawn_blocking(move || {
        let path = match state.resolve_project_path(req.project.as_deref(), &req.path) {
            Ok(path) => path,
            Err(error) => return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":error}))).into_response(),
        };
        file_create_under(&state.projects_dir,&path,&path,req)
    }).await {
        Ok(response) => response,
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub(super) fn file_create_under(root:&Path,path:&Path,displayed:&Path,req:FileCreateReq)->Response {
    let result = (|| -> io::Result<()> {
        let (parent,_,name) = super::fs_stream::parent_and_name(root,path)?;
        let target = OsStr::from_bytes(name.as_bytes());
        if req.is_dir {
            if unsafe { libc::mkdirat(parent.as_raw_fd(),name.as_ptr(),0o755) } != 0 {
                return Err(io::Error::last_os_error());
            }
        } else {
            let mut file = super::fs_stream::open_at(&parent,target,libc::O_WRONLY|libc::O_CREAT|libc::O_EXCL,0o644)?;
            file.write_all(req.content.unwrap_or_default().as_bytes())?;
            file.sync_all()?;
        }
        Ok(())
    })();
    match result {
        Ok(()) => Json(json!({"success":true,"path":displayed.to_string_lossy()})).into_response(),
        Err(error) => {
            let status = match error.kind() {
                io::ErrorKind::AlreadyExists => StatusCode::CONFLICT,
                io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
                io::ErrorKind::InvalidInput => StatusCode::BAD_REQUEST,
                io::ErrorKind::PermissionDenied => StatusCode::FORBIDDEN,
                _ => StatusCode::INTERNAL_SERVER_ERROR,
            };
            (status,Json(json!({"success":false,"error":error.to_string()}))).into_response()
        }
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
    let mut targets=req.paths;
    if let Some(path)=req.path { targets.push(path); }
    if targets.is_empty() { return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":"missing path"}))).into_response(); }
    if targets.len()>1000 { return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":"too many paths"}))).into_response(); }
    let project = req.project.clone();
    let result=tokio::task::spawn_blocking(move || -> io::Result<()> {
        let mut budget=100_000usize;
        for target in targets {
            let path=state.resolve_project_path(project.as_deref(),&target).map_err(|e|io::Error::new(io::ErrorKind::InvalidInput,e))?;
            let (parent,_,name)=super::fs_stream::parent_and_name(&state.projects_dir,&path)?;
            super::fs_actions::remove_entry(&parent,OsStr::from_bytes(name.as_bytes()),0,&mut budget)?;
        }
        Ok(())
    }).await;
    match result {
        Ok(Ok(()))=>Json(json!({"success":true})).into_response(),
        Ok(Err(error))=>{
            let status=match error.kind(){io::ErrorKind::NotFound=>StatusCode::NOT_FOUND,io::ErrorKind::InvalidInput=>StatusCode::BAD_REQUEST,io::ErrorKind::PermissionDenied=>StatusCode::FORBIDDEN,io::ErrorKind::WouldBlock=>StatusCode::CONFLICT,_=>StatusCode::INTERNAL_SERVER_ERROR};
            (status,Json(json!({"success":false,"error":error.to_string()}))).into_response()
        }
        Err(error)=>(StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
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
    match tokio::task::spawn_blocking(move || {
        let from=match state.resolve_project_path(req.project.as_deref(),&req.old_path){Ok(p)=>p,Err(e)=>return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":e}))).into_response()};
        let to=match state.resolve_project_path(req.project.as_deref(),&req.new_path){Ok(p)=>p,Err(e)=>return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":e}))).into_response()};
        file_rename_under(&state.projects_dir,&from,&to,&to)
    }).await {
        Ok(response) => response,
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub(super) fn file_rename_under(root:&Path,from:&Path,to:&Path,displayed:&Path)->Response {
    let result=(|| -> io::Result<()> {
        let (from_parent,_,from_name)=super::fs_stream::parent_and_name(root,from)?;
        let (to_parent,_,to_name)=super::fs_stream::parent_and_name(root,to)?;
        if from == to {
            super::fs_stream::open_at(&from_parent,OsStr::from_bytes(from_name.as_bytes()),libc::O_RDONLY|libc::O_NONBLOCK,0)?;
            return Ok(());
        }
        super::fs_actions::rename_entry(&from_parent,&from_name,&to_parent,&to_name,false)
    })();
    match result {
        Ok(())=>Json(json!({"success":true,"path":displayed.to_string_lossy()})).into_response(),
        Err(error)=>{
            let status=match error.kind(){io::ErrorKind::AlreadyExists=>StatusCode::CONFLICT,io::ErrorKind::NotFound=>StatusCode::NOT_FOUND,io::ErrorKind::InvalidInput=>StatusCode::BAD_REQUEST,io::ErrorKind::PermissionDenied=>StatusCode::FORBIDDEN,_=>StatusCode::INTERNAL_SERVER_ERROR};
            (status,Json(json!({"success":false,"error":error.to_string()}))).into_response()
        }
    }
}

pub async fn file_copy(State(state): State<FsState>, Json(req): Json<FileRenameReq>) -> Response {
    let from=match state.resolve_project_path(req.project.as_deref(),&req.old_path){Ok(p)=>p,Err(e)=>return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":e}))).into_response()};
    let to=match state.resolve_project_path(req.project.as_deref(),&req.new_path){Ok(p)=>p,Err(e)=>return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":e}))).into_response()};
    match tokio::task::spawn_blocking(move || {
        file_copy_under(&state.projects_dir,&from,&to,&to)
    }).await {
        Ok(response)=>response,
        Err(error)=>(StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub(super) fn file_copy_under(root:&Path,from:&Path,to:&Path,displayed:&Path)->Response {
    let result=(|| -> io::Result<()> {
        let (source_parent,_,source_name)=super::fs_stream::parent_and_name(root,from)?;
        let source=super::fs_stream::open_at(&source_parent,OsStr::from_bytes(source_name.as_bytes()),libc::O_RDONLY|libc::O_NONBLOCK,0)?;
        let metadata = source.metadata()?;
        if !metadata.is_file() && !metadata.is_dir(){return Err(io::Error::new(io::ErrorKind::InvalidInput,"unsupported source type"));}
        let (dest_parent,_,dest_name)=super::fs_stream::parent_and_name(root,to)?;
        if metadata.is_dir() && super::fs_actions::inside(&source,&dest_parent)? {
            return Err(io::Error::new(io::ErrorKind::InvalidInput,"cannot copy a directory into itself"));
        }
        let stage=super::fs_actions::Stage::new(&dest_parent)?;
        let mut nodes=100_000usize;
        let mut bytes=8u64<<30;
        super::fs_actions::copy_opened(source,&stage.dir,OsStr::new("payload"),0,&mut nodes,&mut bytes,&mut Vec::new())?;
        let payload=std::ffi::CString::new("payload").expect("static payload name");
        super::fs_actions::rename_entry(&stage.dir,&payload,&dest_parent,&dest_name,false)
    })();
    match result {
        Ok(())=>Json(json!({"success":true,"path":displayed.to_string_lossy()})).into_response(),
        Err(error)=>{
            let status=match error.kind(){io::ErrorKind::AlreadyExists=>StatusCode::CONFLICT,io::ErrorKind::NotFound=>StatusCode::NOT_FOUND,io::ErrorKind::InvalidInput=>StatusCode::BAD_REQUEST,io::ErrorKind::PermissionDenied=>StatusCode::FORBIDDEN,_=>StatusCode::INTERNAL_SERVER_ERROR};
            (status,Json(json!({"success":false,"error":error.to_string()}))).into_response()
        }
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
    let project_root = match state.projects_dir.canonicalize() {
        Ok(root) => root,
        Err(error) => return (StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    };
    let root = q.path.as_deref().map(PathBuf::from).unwrap_or_else(|| project_root.clone());
    if let Err(error) = super::fs_actions::open_directory(&project_root,&root) {
        return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":error.to_string()}))).into_response();
    }
    let needle=q.query.trim().to_lowercase();
    let path_query=needle.contains('/');
    let max_results=q.limit.clamp(1,2000);
    let include_hidden=q.hidden==Some(1);
    let files_only=q.files==Some(1);
    let result=tokio::task::spawn_blocking(move || {
        let mut results=Vec::new();
        let mut stack=vec![root.clone()];
        let mut visited=0usize;
        let mut truncated=false;
        let deadline=std::time::Instant::now()+std::time::Duration::from_secs(8);
        if !needle.is_empty() {
            'walk: while let Some(dir)=stack.pop() {
                let fd=match super::fs_actions::open_directory(&project_root,&dir) {
                    Ok(fd)=>fd,
                    Err(_) if dir!=root=>continue,
                    Err(_)=>break,
                };
                let base=fd_path(&fd);
                let Ok(entries)=fs::read_dir(&base) else {continue};
                for entry in entries.flatten() {
                    if visited>=100_000 || std::time::Instant::now()>=deadline || results.len()>=max_results {
                        truncated=true;
                        break 'walk;
                    }
                    visited+=1;
                    let name=entry.file_name();
                    let Some(label)=name.to_str() else {continue};
                    if !include_hidden && label.starts_with('.') {continue}
                    let entry_path=base.join(&name);
                    let Ok(meta)=fs::symlink_metadata(&entry_path) else {continue};
                    let is_dir=meta.is_dir() && !meta.file_type().is_symlink();
                    let descend=is_dir && !matches!(label,".git"|".gradle"|"node_modules"|"target"|"build");
                    let eligible=!files_only || !is_dir;
                    let match_relative=eligible && path_query;
                    let match_name=eligible && !path_query && label.to_lowercase().contains(&needle);
                    if !descend && !match_name && !match_relative {continue}
                    let display=dir.join(&name);
                    if descend {stack.push(display.clone());}
                    let matched=match_name || (match_relative &&
                        display.strip_prefix(&root).map(|p|p.to_string_lossy().to_lowercase().contains(&needle)).unwrap_or(false));
                    if matched {
                        let mut node = node_from_metadata(&entry_path, &meta);
                        node.path = display.to_string_lossy().into_owned();
                        results.push(node);
                    }
                }
            }
        }
        results.sort_by_cached_key(|node| (!node.is_dir, node.name.to_lowercase()));
        (results,truncated)
    }).await;
    match result {
        Ok((items,truncated))=>Json(json!({"success":true,"items":items,"truncated":truncated})).into_response(),
        Err(_)=>(StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":"search interrupted"}))).into_response(),
    }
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
    let project_root = match state.projects_dir.canonicalize() {
        Ok(root) => root,
        Err(error) => return (StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"error":error.to_string()}))).into_response(),
    };
    let root = q.path.as_deref().map(PathBuf::from).unwrap_or_else(||project_root.clone());
    match tokio::task::spawn_blocking(move || content_search_under(&project_root,&root,&root,&q.query,q.limit)).await {
        Ok(response)=>response,
        Err(_)=>(StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"error":"search interrupted"}))).into_response(),
    }
}

pub(super) fn content_search_under(project_root:&Path,root:&Path,displayed:&Path,query:&str,limit:usize)->Response {
    if let Err(error)=super::fs_actions::open_directory(project_root,root) {
        return (StatusCode::BAD_REQUEST,Json(json!({"error":"invalid shared project directory","detail":error.to_string()}))).into_response();
    }
    if query.trim().is_empty() || query.len()>4096 {
        return (StatusCode::BAD_REQUEST,Json(json!({"error":"invalid search pattern"}))).into_response();
    }
    let pattern=match regex::RegexBuilder::new(query).size_limit(2<<20).build() {
        Ok(pattern)=>pattern,
        Err(error)=>return (StatusCode::BAD_REQUEST,Json(json!({"error":error.to_string()}))).into_response(),
    };
    #[derive(Serialize)]
    #[serde(rename_all = "camelCase")]
    struct ContentMatch {
        path: String,
        line_number: usize,
        line_text: String,
    }
    let limit=limit.clamp(1,500);
    let (matches,truncated) = {
        let mut matches=Vec::new();
        let mut pending=vec![root.to_owned()];
        let mut visited=0usize;
        let mut budget=64usize<<20;
        let mut bytes=Vec::new();
        let mut truncated=false;
        'walk: while let Some(dir)=pending.pop() {
            let fd=match super::fs_actions::open_directory(project_root,&dir) {
                Ok(fd)=>fd,
                Err(_) if dir!=root=>continue,
                Err(_)=>break,
            };
            let base=fd_path(&fd);
            let Ok(entries)=fs::read_dir(&base) else {continue};
            for entry in entries.flatten() {
                if visited>=20_000 || budget==0 || matches.len()>=limit {
                    truncated=true;
                    break 'walk;
                }
                visited+=1;
                let name=entry.file_name();
                let Some(label)=name.to_str() else {continue};
                if label.starts_with('.') || matches!(label,"node_modules"|"target"|"build") {continue;}
                let entry_path=base.join(&name);
                let Ok(meta)=fs::symlink_metadata(&entry_path) else {continue};
                let display=dir.join(&name);
                let is_dir=meta.is_dir() && !meta.file_type().is_symlink();
                if is_dir {
                    pending.push(display);
                    continue;
                }
                if !meta.is_file() || meta.len()>1<<20 {continue;}
                let Ok(file)=super::fs_stream::open_at(&fd,&name,libc::O_RDONLY|libc::O_NONBLOCK,0) else {continue};
                if !file.metadata().map(|m|m.is_file()).unwrap_or(false){continue;}
                let cap=budget.min((1<<20)+1);
                bytes.clear();
                if file.take(cap as u64).read_to_end(&mut bytes).is_err(){continue;}
                budget=budget.saturating_sub(bytes.len());
                if bytes.len()==cap {truncated=true;continue;}
                if bytes.contains(&0){continue;}
                let Ok(content)=std::str::from_utf8(&bytes) else {continue};
                for (line_number,line) in content.lines().enumerate() {
                    if pattern.is_match(line) {
                        let Ok(rel)=display.strip_prefix(root) else {continue;};
                        matches.push(ContentMatch {
                            path: displayed.join(rel).to_string_lossy().into_owned(),
                            line_number: line_number + 1,
                            line_text: line.trim().to_owned(),
                        });
                        if matches.len()>=limit {truncated=true;break 'walk;}
                    }
                }
            }
        }
        (matches,truncated)
    };
    let mut response=Json(matches).into_response();
    if truncated {response.headers_mut().insert("X-Search-Truncated",axum::http::HeaderValue::from_static("true"));}
    response
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UploadReq {
    pub filename: String,
    pub base64_data: String,
    #[serde(default)]
    pub project_path: Option<String>,
}

pub async fn upload_base64(State(state): State<FsState>, Json(req): Json<UploadReq>) -> Response {
    let result = tokio::task::spawn_blocking(move || {
        save_attachment(state, req)
    }).await
        .map_err(|e| io::Error::other(e.to_string())).and_then(|r| r);
    super::fs_actions::result_response(result)
}

fn save_attachment(state: FsState, req: UploadReq) -> io::Result<serde_json::Value> {
    use super::fs_actions::{open_directory, rename_entry, Stage};
    use super::fs_stream::{c_name, open_at};
    use std::{ffi::OsStr, os::fd::AsRawFd, os::unix::ffi::OsStrExt};
    const MAX: usize = 16 << 20;
    let invalid = |s: &str| io::Error::new(io::ErrorKind::InvalidInput, s);
    let name = req.filename.trim();
    if name.is_empty() || name.len() > 180 || name == "." || name == ".." ||
        name.contains('/') || name.contains('\\') || name.chars().any(char::is_control) {
        return Err(invalid("invalid attachment name"));
    }
    if req.base64_data.len() > ((MAX + 2) / 3) * 4 { return Err(invalid("attachment exceeds 16 MiB")); }
    let raw = base64::engine::general_purpose::STANDARD.decode(req.base64_data.trim())
        .map_err(|_| invalid("invalid base64"))?;
    if raw.len() > MAX { return Err(invalid("attachment exceeds 16 MiB")); }
    let root = state.projects_dir.canonicalize()?;
    let project = req.project_path.as_deref().filter(|p| !p.trim().is_empty()).map(Path::new).unwrap_or(&root);
    let dir = open_directory(&root, project)?;
    fn ensure(parent: &File, name: &str) -> io::Result<File> {
        let c = c_name(OsStr::new(name))?;
        let rc = unsafe { libc::mkdirat(parent.as_raw_fd(), c.as_ptr(), 0o700) };
        if rc != 0 {
            let e = io::Error::last_os_error();
            if e.kind() != io::ErrorKind::AlreadyExists { return Err(e); }
        }
        open_at(parent, OsStr::new(name), libc::O_RDONLY | libc::O_DIRECTORY, 0)
    }
    let attachments = ensure(&ensure(&dir, ".agclio")?, "attachments")?;
    let stage = Stage::new(&attachments)?;
    let mut output = open_at(&stage.dir, OsStr::new("upload"), libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL, 0o600)?;
    output.write_all(&raw)?;
    output.sync_all()?;
    drop(output);
    static NEXT: AtomicU64 = AtomicU64::new(0);
    let id = format!("att_{}_{}_{}", std::time::SystemTime::now().duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis()).unwrap_or_default(), std::process::id(), NEXT.fetch_add(1, Ordering::Relaxed));
    let safe_name: String = name.chars().map(|c| if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_') { c } else { '_' }).collect();
    let saved_name = format!("{id}_{safe_name}");
    let relative = project.strip_prefix(&root).map_err(|_| invalid("project outside shared root"))?
        .join(".agclio").join("attachments").join(&saved_name);
    let saved = c_name(OsStr::new(&saved_name))?;
    rename_entry(&stage.dir, &c_name(OsStr::new("upload"))?, &attachments, &saved, false)?;
    let encoded = relative.components().map(|c| {
        url::form_urlencoded::byte_serialize(c.as_os_str().as_bytes()).collect::<String>().replace('+', "%20")
    }).collect::<Vec<_>>().join("/");
    let path = root.join(relative);
    let ext = Path::new(name).extension().and_then(OsStr::to_str).unwrap_or("").to_ascii_lowercase();
    Ok(json!({"success": true, "id": id, "name": name, "savedName": saved_name,
        "path": path.to_string_lossy(), "isImage": matches!(ext.as_str(), "png" | "jpg" | "jpeg" | "gif" | "webp" | "bmp" | "svg"),
        "size": raw.len(), "url": format!("/attachments/project/{encoded}")}))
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
    match tokio::task::spawn_blocking(move || {
        let root=match state.projects_dir.canonicalize(){Ok(root)=>root,Err(error)=>return (StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":error.to_string()}))).into_response()};
        let dir=q.path.filter(|s|!s.trim().is_empty()).map(PathBuf::from).unwrap_or_else(||root.clone());
        let fd=match super::fs_actions::open_directory(&root,&dir) {
            Ok(fd)=>fd,
            Err(error)=>return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
        };
        let base=fd_path(&fd);
        let entries=match fs::read_dir(&base) {
            Ok(entries)=>entries,
            Err(error)=>return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
        };
        let mut items:Vec<FsItemNode>=entries.flatten().filter_map(|entry|{
            let name=entry.file_name();
            let mut node=node_from_path(&base.join(&name))?;
            node.path=dir.join(&name).to_string_lossy().into_owned();
            Some(node)
        }).collect();
        items.sort_by(|a,b|b.is_dir.cmp(&a.is_dir).then_with(||a.name.cmp(&b.name)));
        let parent=dir.parent().filter(|p|p.starts_with(&root)).map(|p|p.to_string_lossy().into_owned());
        Json(json!({
            "success":true,"path":dir.to_string_lossy(),"parent":parent,"currentPath":dir.to_string_lossy(),
            "parentPath":parent,"homePath":root.to_string_lossy(),
            "directories":items.iter().filter(|item|item.is_dir).collect::<Vec<_>>(),"items":items
        })).into_response()
    }).await {
        Ok(response) => response,
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub async fn fs_stat(State(state): State<FsState>, Query(q): Query<PathQuery>) -> Response {
    match tokio::task::spawn_blocking(move || {
        let Some(input)=q.path else{return StatusCode::BAD_REQUEST.into_response()};
        let root=match state.projects_dir.canonicalize(){Ok(root)=>root,Err(error)=>return (StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":error.to_string()}))).into_response()};
        let path=PathBuf::from(input);
        let (meta,node)=if path==root {
            let fd=match super::fs_actions::open_directory(&root,&root){Ok(fd)=>fd,Err(error)=>return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":error.to_string()}))).into_response()};
            let meta=match fd.metadata(){Ok(meta)=>meta,Err(error)=>return (StatusCode::NOT_FOUND,Json(json!({"success":false,"error":error.to_string()}))).into_response()};
            let mut node = node_from_metadata(&root, &meta);
            node.path=root.to_string_lossy().into_owned();
            (meta,node)
        } else {
            let (parent,_,name)=match super::fs_stream::parent_and_name(&root,&path) {
                Ok(value)=>value,
                Err(error)=>return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
            };
            let entry=fd_path(&parent).join(OsStr::from_bytes(name.as_bytes()));
            let meta=match fs::symlink_metadata(&entry){Ok(meta)=>meta,Err(error)=>return (StatusCode::NOT_FOUND,Json(json!({"success":false,"error":error.to_string()}))).into_response()};
            let mut node = node_from_metadata(&entry, &meta);
            node.path=path.to_string_lossy().into_owned();
            (meta,node)
        };
        let mode=meta.permissions().mode()&0o777;
        let mut result=serde_json::to_value(&node).unwrap_or_else(|_|json!({}));
        if let Some(obj)=result.as_object_mut(){
            obj.insert("success".into(),json!(true));
            obj.insert("modeOctal".into(),json!(format!("{mode:04o}")));
            obj.insert("mime".into(),json!(if meta.is_dir(){"inode/directory"}else{guess_mime(&path)}));
            obj.insert("readable".into(),json!(mode&0o400!=0));
            obj.insert("writable".into(),json!(mode&0o200!=0));
            obj.insert("executable".into(),json!(!meta.is_dir()&&mode&0o100!=0));
            obj.insert("partial".into(),json!(meta.is_dir()));
        }
        Json(result).into_response()
    }).await {
        Ok(response) => response,
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
pub struct MkdirReq {
    pub path: String,
}

pub async fn fs_mkdir(State(state): State<FsState>, Json(req): Json<MkdirReq>) -> Response {
    use super::fs_stream::{c_name, open_at};
    use std::{os::fd::AsRawFd, os::unix::fs::OpenOptionsExt};
    let result = tokio::task::spawn_blocking(move || -> io::Result<serde_json::Value> {
        let root = state.projects_dir.canonicalize()?;
        let input = Path::new(&req.path);
        let relative = input.strip_prefix(&state.projects_dir).or_else(|_| input.strip_prefix(&root))
            .map_err(|_| io::Error::new(io::ErrorKind::PermissionDenied, "directory outside shared projects"))?;
        if relative.as_os_str().is_empty() || relative.components().any(|c| !matches!(c, Component::Normal(_))) {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid directory path"));
        }
        let mut dir = OpenOptions::new().read(true).custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW).open(&root)?;
        for part in relative.components() {
            let Component::Normal(name) = part else { unreachable!() };
            let c = c_name(name)?;
            let rc = unsafe { libc::mkdirat(dir.as_raw_fd(), c.as_ptr(), 0o755) };
            if rc != 0 {
                let err = io::Error::last_os_error();
                if err.kind() != io::ErrorKind::AlreadyExists { return Err(err); }
            }
            dir = open_at(&dir, name, libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
        }
        Ok(json!({"success": true, "path": root.join(relative)}))
    }).await;
    super::fs_actions::result_response(result.map_err(io::Error::other).and_then(|value| value))
}

pub async fn serve_attachment(State(state): State<FsState>, AxumPath(rel): AxumPath<String>, headers: HeaderMap) -> Response {
    if let Some(relative) = rel.strip_prefix("project/") {
        let path = Path::new(relative);
        let parts: Vec<_> = path.components().collect();
        let valid = parts.len() >= 3 && parts.iter().all(|c| matches!(c, Component::Normal(_)))
            && parts[parts.len() - 3].as_os_str() == ".agclio"
            && parts[parts.len() - 2].as_os_str() == "attachments";
        if !valid { return StatusCode::BAD_REQUEST.into_response(); }
        return super::fs_stream::stream_under(&state.projects_dir, &state.projects_dir.join(path), &headers).await;
    }
    serve_under(&state.attachments_dir(), &rel, &headers).await
}
pub async fn serve_artifact(State(state): State<FsState>, AxumPath(rel): AxumPath<String>, headers: HeaderMap) -> Response {
    serve_under(&state.artifacts_dir(), &rel, &headers).await
}
async fn serve_under(base: &Path, rel: &str, headers: &HeaderMap) -> Response {
    if Path::new(rel).components().any(|c| !matches!(c, Component::Normal(_))) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    super::fs_stream::stream_under(base, &base.join(rel), headers).await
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
        "yaml" | "yml" => "application/yaml",
        "html" | "htm" => "text/html; charset=utf-8",
        "css" => "text/css; charset=utf-8",
        "js" | "mjs" => "application/javascript; charset=utf-8",
        "txt" | "md" | "rs" | "kt" | "go" | "py" => "text/plain; charset=utf-8",
        "pdf" => "application/pdf",
        "mp4" | "m4v" => "video/mp4",
        "webm" => "video/webm",
        "mkv" => "video/x-matroska",
        "mov" => "video/quicktime",
        "mp3" => "audio/mpeg",
        "m4a" => "audio/mp4",
        "wav" => "audio/wav",
        "ogg" | "opus" => "audio/ogg",
        "flac" => "audio/flac",
        "zip" => "application/zip",
        "apk" => "application/vnd.android.package-archive",
        _ => "application/octet-stream",
    }
}

#[cfg(test)]
mod editor_tests {
    use super::*;
    use axum::body::to_bytes;
    use tempfile::TempDir;

    #[tokio::test]
    async fn legacy_file_read_preserves_json_contract() {
        let dir = TempDir::new().unwrap();
        let root = dir.path().canonicalize().unwrap();
        let file = root.join("sample.txt");
        let original = b"hello\n\xff";
        fs::write(&file, original).unwrap();
        let response = file_read_under(&root, &file, false, &HeaderMap::new());
        assert_eq!(response.status(), StatusCode::OK);
        let body = to_bytes(response.into_body(), 65536).await.unwrap();
        let value: serde_json::Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(value, json!({
            "success": true, "path": file.to_string_lossy(),
            "content": String::from_utf8_lossy(original), "size": original.len()
        }));
    }

    #[tokio::test]
    async fn editor_text_hash_preserves_utf8_bom() {
        let dir = TempDir::new().unwrap();
        let root = dir.path().canonicalize().unwrap();
        let file = root.join("bom.txt");
        let original = b"\xef\xbb\xbfhello\n";
        fs::write(&file, original).unwrap();
        let response = file_read_under(&root, &file, true, &HeaderMap::new());
        assert_eq!(response.status(), StatusCode::OK);
        assert_eq!(response.headers()["X-Agclio-Text-Sha256"].to_str().unwrap(), digest(original));
        assert_eq!(&to_bytes(response.into_body(), 1024).await.unwrap()[..], original);
    }

    #[tokio::test]
    async fn editor_conditional_read_uses_exact_bytes_and_returns_changed_content() {
        let dir = TempDir::new().unwrap();
        let root = dir.path().canonicalize().unwrap();
        let file = root.join("text.txt");
        fs::write(&file, b"first").unwrap();
        let response = file_read_under(&root, &file, true, &HeaderMap::new());
        let mut headers = HeaderMap::new();
        headers.insert(header::IF_NONE_MATCH, response.headers()[header::ETAG].clone());
        let unchanged = file_read_under(&root, &file, true, &headers);
        assert_eq!(unchanged.status(), StatusCode::NOT_MODIFIED);
        assert!(to_bytes(unchanged.into_body(), 1024).await.unwrap().is_empty());
        fs::write(&file, b"other").unwrap();
        let changed = file_read_under(&root, &file, true, &headers);
        assert_eq!(changed.status(), StatusCode::OK);
        assert_eq!(&to_bytes(changed.into_body(), 1024).await.unwrap()[..], b"other");
    }

    #[tokio::test]
    async fn scoped_editor_returns_display_paths_and_patches_under_root() {
        let dir = TempDir::new().unwrap();
        let root = dir.path().canonicalize().unwrap();
        let file = root.join("sample.txt");
        fs::write(&file, "alpha\nbeta").unwrap();
        let display = Path::new("/@agclio-guest/agclio-test/1:2/root");
        let response = file_tree_under(&root,&root,display,2,true);
        assert_eq!(response.status(),StatusCode::OK);
        let bytes=to_bytes(response.into_body(),65536).await.unwrap();
        let nodes:serde_json::Value=serde_json::from_slice(&bytes).unwrap();
        assert_eq!(nodes[0]["path"],json!(display.join("sample.txt")));
        let response=content_search_under(&root,&root,display,"beta",10);
        let bytes=to_bytes(response.into_body(),65536).await.unwrap();
        let matches:serde_json::Value=serde_json::from_slice(&bytes).unwrap();
        assert_eq!(matches[0],json!({"path":display.join("sample.txt"),"lineNumber":2,"lineText":"beta"}));
        let response=file_patch_under(&root,&file,&display.join("sample.txt"),FilePatchReq{
            project:None,path:display.join("sample.txt").to_string_lossy().into_owned(),
            old_text:None,new_text:None,start_line:Some(2),end_line:Some(2),replacement:Some("gamma".into()),
        });
        assert_eq!(response.status(),StatusCode::OK);
        assert_eq!(fs::read_to_string(&file).unwrap(),"alpha\ngamma");
    }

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
        }), HeaderMap::new()).await;
        assert_eq!(response.headers()["X-File-Category"], "text");
        assert_eq!(&to_bytes(response.into_body(), 1024).await.unwrap()[..], b"new");
    }
}
