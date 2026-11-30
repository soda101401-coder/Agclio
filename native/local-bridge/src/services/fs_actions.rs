//! Explorer mutations use the same anchored directory traversal as uploads.
use super::{fs::FsState, fs_stream::{c_name, open_at, parent_and_name}};
use axum::{extract::State, http::StatusCode, response::{IntoResponse, Response}, Json};
use serde::Deserialize;
use serde_json::json;
use std::{ffi::{CString, OsStr}, fs::{self, File}, io, os::{fd::AsRawFd, unix::ffi::OsStrExt}, path::Path};

fn bad(message: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidInput, message) }
fn valid_name(name: &str) -> io::Result<CString> {
    let name = name.trim();
    if name.is_empty() || matches!(name, "." | "..") || name.contains('/') || name.contains('\\') {
        return Err(bad("invalid name"));
    }
    c_name(OsStr::new(name))
}
fn result_response(result: io::Result<serde_json::Value>) -> Response {
    match result {
        Ok(value) => Json(value).into_response(),
        Err(e) => {
            let status = match e.kind() {
                io::ErrorKind::AlreadyExists => StatusCode::CONFLICT,
                io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
                io::ErrorKind::InvalidInput => StatusCode::BAD_REQUEST,
                io::ErrorKind::PermissionDenied => StatusCode::FORBIDDEN,
                _ => StatusCode::INTERNAL_SERVER_ERROR,
            };
            (status, Json(json!({"success": false, "error": e.to_string()}))).into_response()
        }
    }
}
fn checked(rc: libc::c_int) -> io::Result<()> {
    if rc == 0 { Ok(()) } else { Err(io::Error::last_os_error()) }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NewReq { dir: String, name: String, is_dir: bool }
pub async fn create(State(state): State<FsState>, Json(req): Json<NewReq>) -> Response {
    result_response((|| {
        let name = valid_name(&req.name)?;
        let target = Path::new(&req.dir).join(OsStr::from_bytes(name.as_bytes()));
        let (parent, shown, name) = parent_and_name(&state.projects_dir, &target)?;
        if req.is_dir {
            checked(unsafe { libc::mkdirat(parent.as_raw_fd(), name.as_ptr(), 0o755) })?;
        } else {
            open_at(&parent, OsStr::from_bytes(name.as_bytes()), libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL, 0o644)?;
        }
        Ok(json!({"success": true, "path": shown.join(OsStr::from_bytes(name.as_bytes())).to_string_lossy()}))
    })())
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RenameReq { path: String, new_name: String }
pub async fn rename(State(state): State<FsState>, Json(req): Json<RenameReq>) -> Response {
    result_response((|| {
        let target = valid_name(&req.new_name)?;
        let (parent, shown, source) = parent_and_name(&state.projects_dir, Path::new(&req.path))?;
        if source != target {
            // RENAME_NOREPLACE prevents replacement even if a second process creates
            // the destination between validation and the operation.
            let fd = parent.as_raw_fd();
            let rc = unsafe { libc::syscall(libc::SYS_renameat2, fd, source.as_ptr(), fd, target.as_ptr(), 1u32) };
            if rc != 0 { return Err(io::Error::last_os_error()); }
        } else {
            // Same-name rename must still refer to an existing entry.
            fs::symlink_metadata(format!("/proc/self/fd/{}/{}", parent.as_raw_fd(), source.to_string_lossy()))?;
        }
        Ok(json!({"success": true, "path": shown.join(OsStr::from_bytes(target.as_bytes())).to_string_lossy()}))
    })())
}

#[derive(Deserialize)]
pub struct ChmodReq { path: String, mode: String }
pub async fn chmod(State(state): State<FsState>, Json(req): Json<ChmodReq>) -> Response {
    result_response((|| {
        let mode = u32::from_str_radix(req.mode.trim(), 8).map_err(|_| bad("invalid octal mode"))?;
        if mode > 0o777 { return Err(bad("special permission bits are not supported")); }
        let (parent, _, name) = parent_and_name(&state.projects_dir, Path::new(&req.path))?;
        let file = open_at(&parent, OsStr::from_bytes(name.as_bytes()), libc::O_RDONLY | libc::O_NONBLOCK, 0)?;
        let meta = file.metadata()?;
        if !meta.is_file() && !meta.is_dir() { return Err(bad("not a regular file or directory")); }
        checked(unsafe { libc::fchmod(file.as_raw_fd(), mode as libc::mode_t) })?;
        Ok(json!({"success": true}))
    })())
}

#[derive(Deserialize)]
pub struct DeleteReq { paths: Vec<String> }

// Walk directories using opened descriptors. A symlink is unlinked as an
// entry, never traversed. Depth and item limits bound a single operation.
fn remove_entry(parent: &File, name: &OsStr, depth: usize, budget: &mut usize) -> io::Result<()> {
    if depth > 128 || *budget == 0 { return Err(bad("delete limit exceeded")); }
    *budget -= 1;
    let c = c_name(name)?;
    let fd = parent.as_raw_fd();
    match open_at(parent, name, libc::O_RDONLY | libc::O_DIRECTORY, 0) {
        Ok(dir) => {
            let entries = fs::read_dir(format!("/proc/self/fd/{}", dir.as_raw_fd()))?;
            for entry in entries { remove_entry(&dir, &entry?.file_name(), depth + 1, budget)?; }
            checked(unsafe { libc::unlinkat(fd, c.as_ptr(), libc::AT_REMOVEDIR) })
        }
        Err(e) if matches!(e.raw_os_error(), Some(libc::ENOTDIR) | Some(libc::ELOOP)) =>
            checked(unsafe { libc::unlinkat(fd, c.as_ptr(), 0) }),
        Err(e) => Err(e),
    }
}
pub async fn delete(State(state): State<FsState>, Json(req): Json<DeleteReq>) -> Response {
    if req.paths.is_empty() || req.paths.len() > 1000 {
        return result_response(Err(bad("invalid number of selected paths")));
    }
    let result = tokio::task::spawn_blocking(move || {
        let mut results = Vec::with_capacity(req.paths.len());
        let mut failed = 0;
        let mut budget = 100_000usize;
        for source in req.paths {
            let result = parent_and_name(&state.projects_dir, Path::new(&source)).and_then(|(parent, _, name)| {
                remove_entry(&parent, OsStr::from_bytes(name.as_bytes()), 0, &mut budget)
            });
            match result {
                Ok(()) => results.push(json!({"source": source, "success": true})),
                Err(e) => {
                    failed += 1;
                    results.push(json!({"source": source, "success": false, "error": e.to_string()}));
                }
            }
        }
        json!({"success": failed == 0, "failed": failed, "results": results})
    }).await;
    result_response(result.map_err(|e| io::Error::other(e.to_string())))
}
