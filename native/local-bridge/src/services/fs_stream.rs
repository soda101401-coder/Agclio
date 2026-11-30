//! Shared host file streams. Resolve every parent through a directory descriptor;
//! a guest-private path is never interpreted as an Android host path.
use super::fs::{guess_mime, FsState};
use axum::{
    body::Body, extract::{Query, State}, http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response}, Json,
};
use futures_util::{stream, StreamExt};
use serde::Deserialize;
use serde_json::json;
use std::{
    ffi::{CString, OsStr},
    fs::{self, File, OpenOptions},
    io,
    os::{fd::{AsRawFd, FromRawFd}, unix::{ffi::OsStrExt, fs::OpenOptionsExt}},
    path::{Component, Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering},
};
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};

static TEMP: AtomicU64 = AtomicU64::new(0);
const MAX_UPLOAD: u64 = 8 * 1024 * 1024 * 1024;

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, message)
}
pub(super) fn c_name(name: &OsStr) -> io::Result<CString> {
    CString::new(name.as_bytes()).map_err(|_| invalid("invalid path"))
}
pub(super) fn open_at(dir: &File, name: &OsStr, flags: i32, mode: libc::mode_t) -> io::Result<File> {
    let name = c_name(name)?;
    let fd = unsafe { libc::openat(dir.as_raw_fd(), name.as_ptr(), flags | libc::O_CLOEXEC | libc::O_NOFOLLOW, mode) };
    if fd < 0 { Err(io::Error::last_os_error()) } else { Ok(unsafe { File::from_raw_fd(fd) }) }
}

// The configured shared root is trusted; every component below it is opened
// without following symlinks, including components replaced concurrently.
pub(super) fn parent_and_name(root: &Path, target: &Path) -> io::Result<(File, PathBuf, CString)> {
    let canonical = root.canonicalize()?;
    let relative = target.strip_prefix(root).or_else(|_| target.strip_prefix(&canonical))
        .map_err(|_| invalid("path outside shared projects"))?;
    let mut parts = relative.components().peekable();
    let mut dir = OpenOptions::new().read(true).custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW).open(&canonical)?;
    let mut shown = canonical;
    while let Some(component) = parts.next() {
        let Component::Normal(name) = component else { return Err(invalid("invalid path component")); };
        if parts.peek().is_none() { return Ok((dir, shown, c_name(name)?)); }
        dir = open_at(&dir, name, libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
        shown.push(name);
    }
    Err(invalid("file path required"))
}
pub(super) fn open_regular(root: &Path, path: &Path) -> io::Result<File> {
    let (dir, _, name) = parent_and_name(root, path)?;
    let file = open_at(&dir, OsStr::from_bytes(name.as_bytes()), libc::O_RDONLY | libc::O_NONBLOCK, 0)?;
    if !file.metadata()?.is_file() { return Err(invalid("not a regular file")); }
    Ok(file)
}

#[derive(Deserialize)]
pub struct StreamQuery { path: String }
fn legacy_claude_path(home:&Path,path:&Path)->bool{
    let Ok(relative)=path.strip_prefix(home)else{return false;};
    let parts:Vec<_>=relative.components().collect();
    parts.len()==4 && parts[0].as_os_str()==".antigem" && parts[1].as_os_str()=="claude-attachments" &&
        parts.iter().all(|p|matches!(p,Component::Normal(_))) &&
        parts[2].as_os_str().to_str().is_some_and(|id|
            id.len()==36 && id.bytes().enumerate().all(|(i,b)|if matches!(i,8|13|18|23){b==b'-'}else{b.is_ascii_hexdigit()}))
}
pub async fn download(State(state): State<FsState>, Query(q): Query<StreamQuery>, headers: HeaderMap) -> Response {
    let path=Path::new(&q.path);
    if legacy_claude_path(&state.home_dir,path){
        return stream_under(&state.home_dir,path,&headers).await;
    }
    stream_under(&state.projects_dir,path,&headers).await
}
pub async fn download_claude_attachment(State(state):State<FsState>,Query(q):Query<StreamQuery>,headers:HeaderMap)->Response{
    let path=Path::new(&q.path);
    if !legacy_claude_path(&state.home_dir,path){return fail(StatusCode::FORBIDDEN,"Not a Claude attachment");}
    stream_under(&state.home_dir,path,&headers).await
}

// A single inclusive byte range, as used by native media players.
// Multiple ranges are ignored (200), not concatenated into a false response.
fn single_range(value: &str, len: u64) -> Result<Option<(u64, u64)>, ()> {
    let Some(spec) = value.strip_prefix("bytes=") else { return Ok(None); };
    if spec.contains(',') { return Ok(None); }
    let (start, end) = spec.trim().split_once('-').ok_or(())?;
    if len == 0 { return Err(()); }
    if start.is_empty() {
        let suffix = end.parse::<u64>().map_err(|_| ())?;
        if suffix == 0 { return Err(()); }
        return Ok(Some((len.saturating_sub(suffix), len - 1)));
    }
    let start = start.parse::<u64>().map_err(|_| ())?;
    if start >= len { return Err(()); }
    let end = if end.is_empty() { len - 1 } else { end.parse::<u64>().map_err(|_| ())?.min(len - 1) };
    if end < start { return Err(()); }
    Ok(Some((start, end)))
}

pub(super) async fn stream_under(root: &Path, path: &Path, headers: &HeaderMap) -> Response {
    let file = match open_regular(root, path) {
        Ok(file) => file,
        Err(e) => return fail(StatusCode::NOT_FOUND, &e.to_string()),
    };
    stream_file(file, path, headers).await
}

pub(super) async fn stream_file(file: File, path: &Path, headers: &HeaderMap) -> Response {
    let len = match file.metadata() {
        Ok(meta) => meta.len(),
        Err(e) => return fail(StatusCode::INTERNAL_SERVER_ERROR, &e.to_string()),
    };
    // No stable validator is issued for a mutable workspace file. If-Range
    // therefore deliberately falls back to a full response.
    let range = if headers.contains_key(header::IF_RANGE) {
        None
    } else if let Some(value) = headers.get(header::RANGE) {
        match value.to_str().map_err(|_| ()).and_then(|value| single_range(value, len)) {
            Ok(value) => value,
            Err(()) => return Response::builder()
                .status(StatusCode::RANGE_NOT_SATISFIABLE)
                .header(header::CONTENT_RANGE, format!("bytes */{len}"))
                .header(header::ACCEPT_RANGES, "bytes")
                .header(header::CONTENT_LENGTH, "0")
                .body(Body::empty()).unwrap(),
        }
    } else { None };
    let mut file = tokio::fs::File::from_std(file);
    let (status, count) = match range {
        Some((start, end)) => {
            if let Err(e) = file.seek(std::io::SeekFrom::Start(start)).await {
                return fail(StatusCode::INTERNAL_SERVER_ERROR, &e.to_string());
            }
            (StatusCode::PARTIAL_CONTENT, end - start + 1)
        }
        None => (StatusCode::OK, len),
    };
    let chunks = stream::try_unfold((file, count), |(mut file, remaining)| async move {
        if remaining == 0 { return Ok::<_, io::Error>(None); }
        let mut bytes = vec![0u8; remaining.min(64 * 1024) as usize];
        let n = file.read(&mut bytes).await?;
        if n == 0 { return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "file changed during download")); }
        bytes.truncate(n);
        Ok(Some((bytes, (file, remaining - n as u64))))
    });
    let mut response = Response::builder().status(status)
        .header(header::CONTENT_TYPE, guess_mime(path))
        .header(header::CONTENT_LENGTH, count.to_string())
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CACHE_CONTROL, "no-store")
        .header("X-Content-Type-Options", "nosniff");
    if let Some((start, end)) = range {
        response = response.header(header::CONTENT_RANGE, format!("bytes {start}-{end}/{len}"));
    }
    response.body(Body::from_stream(chunks))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

#[cfg(test)]
mod range_tests {
    use super::single_range;
    #[test]
    fn byte_range_bounds() {
        assert_eq!(single_range("bytes=0-0", 100), Ok(Some((0,0))));
        assert_eq!(single_range("bytes=90-", 100), Ok(Some((90,99))));
        assert_eq!(single_range("bytes=-10", 100), Ok(Some((90,99))));
        assert_eq!(single_range("bytes=10-900", 100), Ok(Some((10,99))));
        assert_eq!(single_range("bytes=-900", 100), Ok(Some((0,99))));
        assert!(single_range("bytes=100-", 100).is_err());
        assert!(single_range("bytes=0-", 0).is_err());
        assert!(single_range("bytes=9-1", 100).is_err());
        assert_eq!(single_range("bytes=1-2,4-5", 100), Ok(None));
    }
}

fn fail(status: StatusCode, message: &str) -> Response {
    (status, Json(json!({"success": false, "error": message}))).into_response()
}

// Drop removes an unpublished upload on error, request cancellation or disconnect.
struct Pending {
    dir: File,
    name: CString,
}
impl Drop for Pending {
    fn drop(&mut self) {
        unsafe { libc::unlinkat(self.dir.as_raw_fd(), self.name.as_ptr(), 0); }
    }
}
impl Pending {
    fn link(&self, target: &CString) -> io::Result<()> {
        let fd = self.dir.as_raw_fd();
        let rc = unsafe { libc::linkat(fd, self.name.as_ptr(), fd, target.as_ptr(), 0) };
        if rc == 0 { Ok(()) } else { Err(io::Error::last_os_error()) }
    }
    fn replace(&self, target: &CString) -> io::Result<()> {
        let fd = self.dir.as_raw_fd();
        // renameat replaces a directory entry; it never writes through a symlink.
        let rc = unsafe { libc::renameat(fd, self.name.as_ptr(), fd, target.as_ptr()) };
        if rc == 0 { Ok(()) } else { Err(io::Error::last_os_error()) }
    }
}

#[derive(Deserialize)]
pub struct UploadQuery {
    pub(super) path: String,
    #[serde(default = "default_conflict")]
    conflict: String,
}
fn default_conflict() -> String { "rename".into() }

// Only app-owned chat upload folders may be implicitly created. General
// explorer uploads must still name an existing parent directory.
fn upload_parent(root: &Path, target: &Path) -> io::Result<(File, PathBuf, CString)> {
    let canonical = root.canonicalize()?;
    let rel = target.strip_prefix(root).or_else(|_| target.strip_prefix(&canonical))
        .map_err(|_| invalid("path outside shared projects"))?;
    let parts: Vec<_> = rel.components().collect();
    if parts.len() != 4 || parts[0].as_os_str() != ".antigem" || parts[1].as_os_str() != "uploads" {
        return parent_and_name(root, target);
    }
    let id = parts[2].as_os_str().to_str().ok_or_else(|| invalid("invalid upload folder"))?;
    if id.len() != 16 || !id.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
        return Err(invalid("invalid upload folder"));
    }
    let Component::Normal(name) = parts[3] else { return Err(invalid("invalid upload filename")); };
    let mut dir = OpenOptions::new().read(true).custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW).open(&canonical)?;
    let mut shown = canonical;
    for component in &parts[..3] {
        let Component::Normal(part) = component else { return Err(invalid("invalid upload folder")); };
        let name = c_name(part)?;
        let rc = unsafe { libc::mkdirat(dir.as_raw_fd(), name.as_ptr(), 0o700) };
        if rc != 0 {
            let e = io::Error::last_os_error();
            if e.kind() != io::ErrorKind::AlreadyExists { return Err(e); }
        }
        dir = open_at(&dir, part, libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
        shown.push(part);
    }
    Ok((dir, shown, c_name(name)?))
}

pub async fn upload(State(state): State<FsState>, Query(mut q): Query<UploadQuery>, headers: HeaderMap, body: Body) -> Response {
    let _admission = match super::mcp_memory::persistence_scope::acquire_shared_project_use() {
        Ok(guard) => guard,
        Err(error) => return super::fs_actions::result_response(Err(error)),
    };
    // The old remote Android picker sends this exact HOME-relative form.
    // Map only its reserved upload namespace into the existing shared root,
    // not arbitrary HOME paths. Return the actual native absolute path.
    if let Some(suffix)=q.path.strip_prefix("~/.antigem/uploads/"){
        let parts:Vec<_>=Path::new(suffix).components().collect();
        if parts.len()!=2 || !parts.iter().all(|p|matches!(p,Component::Normal(_))) {
            return fail(StatusCode::BAD_REQUEST,"Invalid chat upload path");
        }
        q.path=state.projects_dir.join(".antigem/uploads").join(suffix).to_string_lossy().into_owned();
    }
    upload_under(&state.projects_dir, None, q, headers, body, |_| Ok(())).await
}

pub(super) async fn upload_under(root: &Path, prefix: Option<&Path>, q: UploadQuery, headers: HeaderMap, body: Body,
    validate_target: impl Fn(&Path) -> io::Result<()>) -> Response {
    if !matches!(q.conflict.as_str(), "rename" | "overwrite" | "fail") {
        return fail(StatusCode::BAD_REQUEST, "invalid conflict policy");
    }
    let expected = headers.get(header::CONTENT_LENGTH).and_then(|h| h.to_str().ok()).and_then(|h| h.parse::<u64>().ok());
    if expected.is_some_and(|n| n > MAX_UPLOAD) { return fail(StatusCode::PAYLOAD_TOO_LARGE, "upload exceeds limit"); }
    let target = Path::new(&q.path);
    if let Err(e) = validate_target(target) { return fail(StatusCode::BAD_REQUEST, &e.to_string()); }
    let parent = if prefix.is_some() { parent_and_name(root, target) } else { upload_parent(root, target) };
    let (dir, shown, name) = match parent {
        Ok(v) => v,
        Err(e) => return fail(StatusCode::BAD_REQUEST, &e.to_string()),
    };
    let temporary = format!(".agclio-upload-{}-{}", std::process::id(), TEMP.fetch_add(1, Ordering::Relaxed));
    let temp_name = CString::new(temporary.as_str()).unwrap();
    let file = match open_at(&dir, OsStr::new(&temporary), libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL, 0o600) {
        Ok(file) => file,
        Err(e) => return fail(StatusCode::INTERNAL_SERVER_ERROR, &e.to_string()),
    };
    let pending = Pending { dir, name: temp_name };
    let mut file = tokio::fs::File::from_std(file);
    let mut chunks = body.into_data_stream();
    let mut total = 0u64;
    while let Some(chunk) = chunks.next().await {
        let chunk = match chunk { Ok(chunk) => chunk, Err(_) => return fail(StatusCode::BAD_REQUEST, "upload interrupted") };
        total = total.saturating_add(chunk.len() as u64);
        if total > MAX_UPLOAD { return fail(StatusCode::PAYLOAD_TOO_LARGE, "upload exceeds limit"); }
        if let Err(e) = file.write_all(&chunk).await { return fail(StatusCode::INTERNAL_SERVER_ERROR, &e.to_string()); }
    }
    if expected.is_some_and(|n| n != total) { return fail(StatusCode::BAD_REQUEST, "incomplete upload"); }
    if let Err(e) = file.sync_all().await { return fail(StatusCode::INTERNAL_SERVER_ERROR, &e.to_string()); }
    drop(file);
    let mut published = name;
    if let Err(e) = validate_target(&shown.join(OsStr::from_bytes(published.as_bytes()))) {
        return fail(StatusCode::BAD_REQUEST, &e.to_string());
    }
    let result = match q.conflict.as_str() {
        "overwrite" => pending.replace(&published),
        "fail" => pending.link(&published),
        _ => {
            let original = Path::new(OsStr::from_bytes(published.as_bytes()));
            let stem = original.file_stem().unwrap_or_default().to_string_lossy().into_owned();
            let extension = original.extension().map(|s| format!(".{}", s.to_string_lossy())).unwrap_or_default();
            let mut result = pending.link(&published);
            for i in 2..=10_000 {
                if !matches!(&result, Err(e) if e.kind() == io::ErrorKind::AlreadyExists) { break; }
                published = CString::new(format!("{stem} ({i}){extension}")).unwrap();
                if let Err(e) = validate_target(&shown.join(OsStr::from_bytes(published.as_bytes()))) {
                    return fail(StatusCode::BAD_REQUEST, &e.to_string());
                }
                result = pending.link(&published);
            }
            result
        }
    };
    if let Err(e) = result {
        let status = if e.kind() == io::ErrorKind::AlreadyExists { StatusCode::CONFLICT } else { StatusCode::INTERNAL_SERVER_ERROR };
        return fail(status, &e.to_string());
    }
    let path = shown.join(OsStr::from_bytes(published.as_bytes()));
    let displayed = if let Some(prefix) = prefix {
        match path.strip_prefix(root) {
            Ok(rel) => prefix.join(rel),
            Err(_) => return fail(StatusCode::INTERNAL_SERVER_ERROR, "upload destination outside HOME"),
        }
    } else { path };
    Json(json!({"success": true, "path": displayed.to_string_lossy(), "size": total})).into_response()
}
