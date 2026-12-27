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

#[path = "fs_mutation.rs"]
mod mutation;
pub use mutation::{FileCreateReq, FileDeleteReq, FilePatchReq, FileRenameReq, FileSaveReq, file_copy, file_create, file_delete, file_patch, file_rename, file_save};
pub(super) use mutation::{atomic_save, file_copy_under, file_create_under, file_patch_under, file_rename_under, file_save_under};
use mutation::digest;

#[path = "fs_search.rs"]
mod search;
pub use search::{ContentSearchQuery, SearchQuery, content_search, file_search};
pub(super) use search::content_search_under;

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
#[path = "fs_editor_tests.rs"]
mod editor_tests;
