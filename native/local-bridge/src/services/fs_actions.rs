//! Explorer mutations use the same anchored directory traversal as uploads.
use super::{fs::FsState, fs_stream::{c_name, open_at, parent_and_name}};
use axum::{body::Body, extract::State, http::{header, HeaderMap, StatusCode}, response::{IntoResponse, Response}, Json};
use serde::Deserialize;
use serde_json::json;
use std::{collections::HashSet, ffi::{CString, OsStr}, fs::{self, File}, io::{self, Read, Write}, os::{fd::AsRawFd, unix::{ffi::OsStrExt, fs::{MetadataExt, PermissionsExt}}}, path::Path};

fn bad(message: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidInput, message) }
fn valid_name(name: &str) -> io::Result<CString> {
    let name = name.trim();
    if name.is_empty() || matches!(name, "." | "..") || name.contains('/') || name.contains('\\') {
        return Err(bad("invalid name"));
    }
    c_name(OsStr::new(name))
}
pub(super) fn result_response(result: io::Result<serde_json::Value>) -> Response {
    match result {
        Ok(value) => Json(value).into_response(),
        Err(e) => {
            let status = match e.kind() {
                io::ErrorKind::AlreadyExists | io::ErrorKind::WouldBlock => StatusCode::CONFLICT,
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
pub(super) fn create_sync(root: &Path, req: NewReq) -> io::Result<serde_json::Value> {
    (|| {
        let name = valid_name(&req.name)?;
        let target = Path::new(&req.dir).join(OsStr::from_bytes(name.as_bytes()));
        let (parent, shown, name) = parent_and_name(root, &target)?;
        if req.is_dir {
            checked(unsafe { libc::mkdirat(parent.as_raw_fd(), name.as_ptr(), 0o755) })?;
        } else {
            open_at(&parent, OsStr::from_bytes(name.as_bytes()), libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL, 0o644)?;
        }
        Ok(json!({"success": true, "path": shown.join(OsStr::from_bytes(name.as_bytes())).to_string_lossy()}))
    })()
}


pub async fn create(State(state): State<FsState>, Json(req): Json<NewReq>) -> Response {
    let result = tokio::task::spawn_blocking(move || create_sync(&state.projects_dir, req)).await;
    result_response(result.map_err(io::Error::other).and_then(|value| value))
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RenameReq { path: String, new_name: String }
pub(super) fn rename_sync(root: &Path, req: RenameReq) -> io::Result<serde_json::Value> {
    (|| {
        let target = valid_name(&req.new_name)?;
        let (parent, shown, source) = parent_and_name(root, Path::new(&req.path))?;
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
    })()
}


pub async fn rename(State(state): State<FsState>, Json(req): Json<RenameReq>) -> Response {
    let result = tokio::task::spawn_blocking(move || rename_sync(&state.projects_dir, req)).await;
    result_response(result.map_err(io::Error::other).and_then(|value| value))
}
#[derive(Deserialize)]
pub struct ChmodReq { path: String, mode: String }
pub(super) fn chmod_sync(root: &Path, req: ChmodReq) -> io::Result<serde_json::Value> {
    (|| {
        let mode = u32::from_str_radix(req.mode.trim(), 8).map_err(|_| bad("invalid octal mode"))?;
        if mode > 0o777 { return Err(bad("special permission bits are not supported")); }
        let (parent, _, name) = parent_and_name(root, Path::new(&req.path))?;
        let file = open_at(&parent, OsStr::from_bytes(name.as_bytes()), libc::O_RDONLY | libc::O_NONBLOCK, 0)?;
        let meta = file.metadata()?;
        if !meta.is_file() && !meta.is_dir() { return Err(bad("not a regular file or directory")); }
        checked(unsafe { libc::fchmod(file.as_raw_fd(), mode as libc::mode_t) })?;
        Ok(json!({"success": true}))
    })()
}


pub async fn chmod(State(state): State<FsState>, Json(req): Json<ChmodReq>) -> Response {
    let result = tokio::task::spawn_blocking(move || chmod_sync(&state.projects_dir, req)).await;
    result_response(result.map_err(io::Error::other).and_then(|value| value))
}
#[derive(Deserialize)]
pub struct DeleteReq { paths: Vec<String> }

// Walk directories using opened descriptors. A symlink is unlinked as an
// entry, never traversed. Depth and item limits bound a single operation.
pub(super) fn remove_entry(parent: &File, name: &OsStr, depth: usize, budget: &mut usize) -> io::Result<()> {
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
pub(super) fn delete_sync(root: &Path, req: DeleteReq) -> io::Result<serde_json::Value> {
    if req.paths.is_empty() || req.paths.len() > 1000 { return Err(bad("invalid number of selected paths")); }
        let mut results = Vec::with_capacity(req.paths.len());
        let mut failed = 0;
        let mut budget = 100_000usize;
        for source in req.paths {
            let result = parent_and_name(root, Path::new(&source)).and_then(|(parent, _, name)| {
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
        Ok(json!({"success": failed == 0, "failed": failed, "results": results}))
}

pub async fn delete(State(state): State<FsState>, Json(req): Json<DeleteReq>) -> Response {
    let result = tokio::task::spawn_blocking(move || {
        delete_sync(&state.projects_dir, req)
    }).await;
    result_response(result.map_err(|e| io::Error::other(e.to_string())).and_then(|r|r))
}


static STAGE_ID: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

pub(crate) fn rename_entry(from: &File, src: &CString, to: &File, dst: &CString, overwrite: bool) -> io::Result<()> {
    let rc = if overwrite {
        unsafe { libc::renameat(from.as_raw_fd(), src.as_ptr(), to.as_raw_fd(), dst.as_ptr()) }
    } else {
        let rc = unsafe { libc::syscall(libc::SYS_renameat2, from.as_raw_fd(), src.as_ptr(), to.as_raw_fd(), dst.as_ptr(), 1u32) };
        if rc == 0 { 0 } else { -1 }
    };
    checked(rc)
}

pub(super) fn open_directory(root: &Path, path: &Path) -> io::Result<File> {
    // Resolve a sentinel final name without opening it; the parent descriptor
    // is the selected directory, including when it is the shared root.
    let (dir, _, _) = parent_and_name(root, &path.join(".agclio-dir-probe"))?;
    Ok(dir)
}

fn same_file(a: &File, b: &File) -> io::Result<bool> {
    let (a, b) = (a.metadata()?, b.metadata()?);
    Ok(a.dev() == b.dev() && a.ino() == b.ino())
}

// Check descriptor ancestry, not just the textual pathname.
pub(super) fn inside(source: &File, target: &File) -> io::Result<bool> {
    let mut dir = target.try_clone()?;
    for _ in 0..256 {
        if same_file(source, &dir)? { return Ok(true); }
        let parent = open_at(&dir, OsStr::new(".."), libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
        if same_file(&dir, &parent)? { return Ok(false); }
        dir = parent;
    }
    Err(bad("directory ancestry too deep"))
}

pub(super) struct Stage {
    parent: File,
    name: CString,
    pub dir: File,
    cleanup: bool,
}
impl Stage {
    pub(super) fn path_under(&self, directory: &Path) -> std::path::PathBuf {
        directory.join(OsStr::from_bytes(self.name.as_bytes()))
    }

    pub fn new(parent: &File) -> io::Result<Self> {
        for _ in 0..32 {
            let name = CString::new(format!(".agclio-stage-{}-{}", std::process::id(),
                STAGE_ID.fetch_add(1, std::sync::atomic::Ordering::Relaxed))).unwrap();
            let rc = unsafe { libc::mkdirat(parent.as_raw_fd(), name.as_ptr(), 0o700) };
            if rc != 0 {
                let e = io::Error::last_os_error();
                if e.kind() == io::ErrorKind::AlreadyExists { continue; }
                return Err(e);
            }
            let dir = match open_at(parent, OsStr::from_bytes(name.as_bytes()), libc::O_RDONLY | libc::O_DIRECTORY, 0) {
                Ok(dir) => dir,
                Err(e) => {
                    unsafe { libc::unlinkat(parent.as_raw_fd(), name.as_ptr(), libc::AT_REMOVEDIR); }
                    return Err(e);
                }
            };
            return Ok(Self { parent: parent.try_clone()?, name, dir, cleanup: true });
        }
        Err(io::Error::other("could not reserve temporary directory"))
    }
}
impl Drop for Stage {
    fn drop(&mut self) {
        if self.cleanup {
            let _ = remove_entry(&self.parent, OsStr::from_bytes(self.name.as_bytes()), 0, &mut 100_001);
        }
    }
}

pub(super) fn unique_name(original: &CString, i: usize) -> io::Result<CString> {
    if i == 1 { return Ok(original.clone()); }
    let path = Path::new(OsStr::from_bytes(original.as_bytes()));
    let stem = path.file_stem().unwrap_or_default().to_string_lossy();
    let ext = path.extension().map(|s| format!(".{}", s.to_string_lossy())).unwrap_or_default();
    CString::new(format!("{stem} ({i}){ext}")).map_err(|_| bad("invalid name"))
}

pub(super) fn copy_opened(source: File, dest: &File, name: &OsStr, depth: usize,
    nodes: &mut usize, bytes: &mut u64, buffer: &mut Vec<u8>) -> io::Result<()> {
    copy_opened_with(source, dest, name, depth, nodes, bytes, buffer, &mut |_| Ok(()))
}

fn copy_opened_with(mut source: File, dest: &File, name: &OsStr, depth: usize,
    nodes: &mut usize, bytes: &mut u64, buffer: &mut Vec<u8>, progress: &mut impl FnMut(u64) -> io::Result<()>) -> io::Result<()> {
    progress(0)?;
    if depth > 128 || *nodes == 0 { return Err(bad("copy entry limit exceeded")); }
    *nodes -= 1;
    let meta = source.metadata()?;
    if meta.is_dir() {
        let c = c_name(name)?;
        checked(unsafe { libc::mkdirat(dest.as_raw_fd(), c.as_ptr(), 0o700) })?;
        let child = open_at(dest, name, libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
        for entry in fs::read_dir(format!("/proc/self/fd/{}", source.as_raw_fd()))? {
            let name = entry?.file_name();
            let item = open_at(&source, &name, libc::O_RDONLY | libc::O_NONBLOCK, 0)?;
            copy_opened_with(item, &child, &name, depth + 1, nodes, bytes, buffer, progress)?;
        }
        child.set_permissions(fs::Permissions::from_mode(meta.mode() & 0o777))?;
    } else if meta.is_file() {
        if meta.len() > *bytes { return Err(bad("copy size limit exceeded")); }
        let mut out = open_at(dest, name, libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL, 0o600)?;
        let mut input = Read::by_ref(&mut source).take(meta.len().saturating_add(1));
        buffer.resize(64 * 1024, 0);
        let mut n = 0u64;
        loop {
            progress(0)?;
            let count = match input.read(buffer) {
                Ok(count) => count,
                Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                Err(error) => return Err(error),
            };
            if count == 0 { break; }
            if count as u64 > *bytes { return Err(bad("copy size limit exceeded")); }
            out.write_all(&buffer[..count])?;
            n += count as u64;
            *bytes -= count as u64;
            progress(count as u64)?;
        }
        if n != meta.len() || source.metadata()?.modified()? != meta.modified()? { return Err(io::Error::other("source changed during copy")); }
        out.set_permissions(fs::Permissions::from_mode(meta.mode() & 0o777))?;
        out.sync_all()?;
    } else { return Err(bad("unsupported file type")); }
    Ok(())
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TransferReq {
    sources: Vec<String>,
    target_dir: String,
    #[serde(default, rename = "move")]
    moving: bool,
    #[serde(default = "rename_policy")]
    conflict: String,
    // Names shown in the client's replacement confirmation. Older clients
    // omit this field and can replace targets present at the start of the batch.
    overwrite_names: Option<HashSet<String>>,
}
fn rename_policy() -> String { "rename".into() }

// EXDEV is not a normal rename. The fallback supports ordinary files only:
// recursive removal of a live directory could remove files created by an
// Agent after the copy. Likewise, avoid dropping hard-link or extra metadata.
fn move_file_metadata(file: &File) -> io::Result<fs::Metadata> {
    let meta = file.metadata()?;
    if !meta.is_file() || meta.nlink() != 1 || meta.mode() & 0o7000 != 0 {
        return Err(bad("cross-filesystem move requires an ordinary, single-link file; copy manually if needed"));
    }
    let size = unsafe { libc::flistxattr(file.as_raw_fd(), std::ptr::null_mut(), 0) };
    if size < 0 {
        let error = io::Error::last_os_error();
        if error.raw_os_error() != Some(libc::ENOTSUP) { return Err(error); }
    } else if size > 0 {
        if size > 64 * 1024 { return Err(bad("file has unsupported extended attributes")); }
        let mut names = vec![0u8; size as usize];
        let n = unsafe { libc::flistxattr(file.as_raw_fd(), names.as_mut_ptr().cast(), names.len()) };
        if n < 0 { return Err(io::Error::last_os_error()); }
        // The Android SELinux label belongs to the destination filesystem.
        if names[..n as usize].split(|b| *b == 0).any(|name| !name.is_empty() && name != b"security.selinux") {
            return Err(bad("cross-filesystem move cannot preserve extended attributes; source retained"));
        }
    }
    Ok(meta)
}

fn unchanged_file(before: &fs::Metadata, after: &fs::Metadata, check_ctime: bool) -> bool {
    before.dev() == after.dev() && before.ino() == after.ino()
        && before.len() == after.len() && before.nlink() == after.nlink()
        && before.mode() == after.mode() && before.uid() == after.uid() && before.gid() == after.gid()
        && before.mtime() == after.mtime() && before.mtime_nsec() == after.mtime_nsec()
        && (!check_ctime || before.ctime() == after.ctime() && before.ctime_nsec() == after.ctime_nsec())
}

fn verify_source(parent: &File, name: &CString, before: &fs::Metadata, check_ctime: bool) -> io::Result<File> {
    let file = open_at(parent, OsStr::from_bytes(name.as_bytes()), libc::O_RDONLY | libc::O_NONBLOCK, 0)?;
    if !unchanged_file(before, &move_file_metadata(&file)?, check_ctime) {
        return Err(io::Error::other("source changed during move; source retained"));
    }
    Ok(file)
}

// After destination publication, claim the exact source into a private
// directory on its own filesystem before unlinking. Never let Stage::drop
// delete a claimed original if verification, cancellation or restoration fails.
fn retire_source(parent: &File, shown: &Path, name: &CString, before: &fs::Metadata,
    progress: &mut impl FnMut(u64) -> io::Result<()>) -> io::Result<()> {
    progress(0)?;
    verify_source(parent, name, before, true)?;
    let mut recovery = Stage::new(parent)?;
    recovery.cleanup = false;
    if let Err(error) = rename_entry(parent, name, &recovery.dir, name, false) {
        recovery.cleanup = true;
        return Err(error);
    }
    let result = (|| -> io::Result<()> {
        let claimed = verify_source(&recovery.dir, name, before, false)?;
        progress(0)?;
        // Confirm again after the cancellation checkpoint.
        if !unchanged_file(before, &move_file_metadata(&claimed)?, false) {
            return Err(io::Error::other("source changed during move"));
        }
        checked(unsafe { libc::unlinkat(recovery.dir.as_raw_fd(), name.as_ptr(), 0) })
    })();
    match result {
        Ok(()) => { recovery.cleanup = true; Ok(()) }
        Err(error) => match rename_entry(&recovery.dir, name, parent, name, false) {
            Ok(()) => { recovery.cleanup = true; Err(error) }
            Err(restore) => {
                let path = shown.join(OsStr::from_bytes(recovery.name.as_bytes())).join(OsStr::from_bytes(name.as_bytes()));
                Err(io::Error::other(format!("{error}; source preserved at {} (restore failed: {restore})", path.display())))
            }
        }
    }
}

/// Allocate every requested name before any mutation. A suffix must not take
/// another selected item's original name, and an overwrite can only consume
/// an existing, confirmed destination once, never a sibling source.
fn transfer_targets(root: &Path, dest: &File, req: &TransferReq) -> io::Result<Vec<io::Result<Option<(CString, bool)>>>> {
    let existing: HashSet<CString> = fs::read_dir(format!("/proc/self/fd/{}", dest.as_raw_fd()))?
        .map(|entry| c_name(&entry?.file_name())).collect::<io::Result<_>>()?;
    let source_names: Vec<_> = req.sources.iter().map(|source| {
        let (parent, _, name) = parent_and_name(root, Path::new(source))?;
        Ok((name, same_file(&parent, dest)?))
    }).collect::<Vec<io::Result<(CString, bool)>>>();
    let originals: HashSet<_> = source_names.iter().filter_map(|item| item.as_ref().ok().map(|(name, _)| name.clone())).collect();
    let protected: HashSet<_> = source_names.iter().filter_map(|item| item.as_ref().ok().filter(|(_, same)| *same).map(|(name, _)| name.clone())).collect();
    let mut reserved = HashSet::new();
    Ok(source_names.into_iter().map(|item| {
        let (name, same_parent) = item?;
        if same_parent && req.moving { return Ok(None); }
        let policy = if same_parent { "rename" } else { req.conflict.as_str() };
        let confirmed = req.overwrite_names.as_ref().is_none_or(|names| name.to_str().is_ok_and(|n| names.contains(n)));
        if !reserved.contains(&name) && !protected.contains(&name) {
            let present = existing.contains(&name);
            if !present || (policy == "overwrite" && confirmed) {
                reserved.insert(name.clone());
                return Ok(Some((name, present)));
            }
        }
        if policy == "skip" { return Ok(None); }
        for i in 2..=10_000 {
            let candidate = unique_name(&name, i)?;
            if !existing.contains(&candidate) && !originals.contains(&candidate) && reserved.insert(candidate.clone()) {
                return Ok(Some((candidate, false)));
            }
        }
        Err(io::Error::other("could not reserve destination name"))
    }).collect())
}

fn transfer_one(root: &Path, source: &str, dest: &File, req: &TransferReq, target: Option<(CString, bool)>, nodes: &mut usize, bytes: &mut u64, buffer: &mut Vec<u8>,
    progress: &mut impl FnMut(u64) -> io::Result<()>, validate_target: &impl Fn(&Path) -> io::Result<()>) -> io::Result<serde_json::Value> {
    progress(0)?;
    let (parent, shown, name) = parent_and_name(root, Path::new(source))?;
    let original = OsStr::from_bytes(name.as_bytes());
    let input = open_at(&parent, original, libc::O_RDONLY | libc::O_NONBLOCK, 0)?;
    let metadata = input.metadata()?;
    if !metadata.is_file() && !metadata.is_dir() { return Err(bad("unsupported file type")); }
    if metadata.is_dir() && inside(&input, dest)? { return Err(bad("cannot put a folder inside itself")); }
    let Some((candidate, overwrite)) = target else {
        let target = Path::new(&req.target_dir).join(original);
        return Ok(json!({"source": source, "target": target.to_string_lossy(), "skipped": true}));
    };
    let mut stage = None;
    let mut snapshot = None;
    let payload = CString::new("payload").unwrap();
    if !req.moving {
        let prepared = Stage::new(dest)?;
        copy_opened_with(input.try_clone()?, &prepared.dir, OsStr::new("payload"), 0, nodes, bytes, buffer, progress)?;
        stage = Some(prepared);
    }
    progress(0)?;
    let target = Path::new(&req.target_dir).join(OsStr::from_bytes(candidate.as_bytes()));
    validate_target(&target)?;
    let mut result = if let Some(prepared) = &stage {
        rename_entry(&prepared.dir, &payload, dest, &candidate, overwrite)
    } else {
        rename_entry(&parent, &name, dest, &candidate, overwrite)
    };
    if req.moving && stage.is_none() && result.as_ref().err().and_then(io::Error::raw_os_error) == Some(libc::EXDEV) {
        let before = move_file_metadata(&input)?;
        verify_source(&parent, &name, &before, true)?;
        let prepared = Stage::new(dest)?;
        copy_opened_with(input.try_clone()?, &prepared.dir, OsStr::new("payload"), 0, nodes, bytes, buffer, progress)?;
        let copied = open_at(&prepared.dir, OsStr::new("payload"), libc::O_RDONLY | libc::O_NONBLOCK, 0)?;
        let meta = copied.metadata()?;
        if meta.uid() != before.uid() || meta.gid() != before.gid() || meta.mode() & 0o777 != before.mode() & 0o777 {
            return Err(bad("destination cannot preserve file ownership or permissions; source retained"));
        }
        let times = [
            libc::timespec { tv_sec: before.atime() as _, tv_nsec: before.atime_nsec() as _ },
            libc::timespec { tv_sec: before.mtime() as _, tv_nsec: before.mtime_nsec() as _ },
        ];
        checked(unsafe { libc::futimens(copied.as_raw_fd(), times.as_ptr()) })?;
        copied.sync_all()?;
        verify_source(&parent, &name, &before, true)?;
        progress(0)?;
        result = rename_entry(&prepared.dir, &payload, dest, &candidate, overwrite);
        snapshot = Some(before);
        stage = Some(prepared);
    }
    let out = match result {
        Ok(()) => {
            if let Some(before) = &snapshot {
                // Sync the published directory before removing the only
                // original. On failure, report both copies, never delete.
                let retired = dest.sync_all().and_then(|_| retire_source(&parent, &shown, &name, before, progress));
                if let Err(error) = retired {
                    drop(stage);
                    return Err(io::Error::other(format!("copied to {}; source not removed: {error}", target.display())));
                }
            }
            Ok(json!({"source": source, "target": target.to_string_lossy()}))
        }
        Err(e) => Err(e),
    };
    drop(stage);
    out
}

// The existing JSON contract remains available to clone publication and older clients.
// NDJSON is opt-in; dropping its response closes the bounded channel and the
// blocking worker cooperatively stops before the next chunk or publication.
pub(super) type ProgressSender = tokio::sync::mpsc::Sender<Vec<u8>>;
pub(super) fn event_line(value: serde_json::Value) -> Vec<u8> {
    let mut line = value.to_string().into_bytes();
    line.push(b'\n');
    line
}
pub(super) fn check_connected(sender: Option<&ProgressSender>) -> io::Result<()> {
    if sender.is_some_and(|sender| sender.is_closed()) {
        Err(io::Error::new(io::ErrorKind::Interrupted, "transfer cancelled"))
    } else { Ok(()) }
}
pub(super) fn transfer_sync(source_root: &Path, target_root: &Path, req: TransferReq, sender: Option<&ProgressSender>,
    validate_target: impl Fn(&Path) -> io::Result<()>) -> io::Result<serde_json::Value> {
    if req.sources.is_empty() || req.sources.len() > 1000 || !matches!(req.conflict.as_str(), "rename" | "skip" | "overwrite") {
        return Err(bad("invalid transfer request"));
    }
    check_connected(sender)?;
    let dest = open_directory(target_root, Path::new(&req.target_dir))?;
    let targets = transfer_targets(source_root, &dest, &req)?;
    let total = req.sources.len();
    let mut results = Vec::with_capacity(total);
    let mut failed = 0;
    let mut nodes = 100_000;
    let mut bytes = 8u64 << 30;
    let mut copied = 0u64;
    let mut buffer = Vec::new();
    for (source, target) in req.sources.iter().zip(targets) {
        check_connected(sender)?;
        let processed = results.len();
        let mut last = std::time::Instant::now();
        if let Some(tx) = sender {
            let _ = tx.try_send(event_line(json!({"type":"progress","processed":processed,"total":total,"bytesCopied":copied})));
        }
        let mut progress = |delta: u64| -> io::Result<()> {
            check_connected(sender)?;
            copied += delta;
            if last.elapsed() >= std::time::Duration::from_millis(200) {
                if let Some(tx) = sender {
                    let _ = tx.try_send(event_line(json!({"type":"progress","processed":processed,"total":total,"bytesCopied":copied})));
                }
                last = std::time::Instant::now();
            }
            Ok(())
        };
        let result = match target {
            Ok(target) => transfer_one(source_root, source, &dest, &req, target, &mut nodes, &mut bytes, &mut buffer, &mut progress, &validate_target),
            Err(error) => Err(error),
        };
        check_connected(sender)?;
        match result {
            Ok(value) => results.push(value),
            Err(error) => {
                failed += 1;
                results.push(json!({"source":source,"error":error.to_string()}));
            }
        }
        if let Some(tx) = sender {
            let _ = tx.try_send(event_line(json!({"type":"progress","processed":results.len(),"total":total,"bytesCopied":copied})));
        }
    }
    Ok(json!({"success":failed==0,"failed":failed,"results":results}))
}

pub async fn transfer(State(state): State<FsState>, headers: HeaderMap, Json(req): Json<TransferReq>) -> Response {
    progress_job(headers, move |sender| transfer_sync(&state.projects_dir, &state.projects_dir, req, sender, |_| Ok(()))).await
}

/// Run blocking filesystem work with the existing JSON or negotiated NDJSON
/// response. A dropped stream closes the bounded channel.
pub(super) async fn progress_job(headers: HeaderMap,
    job: impl FnOnce(Option<&ProgressSender>) -> io::Result<serde_json::Value> + Send + 'static) -> Response {
    let streaming = headers.get(header::ACCEPT).and_then(|v|v.to_str().ok()) == Some("application/x-ndjson");
    if !streaming {
        let result = tokio::task::spawn_blocking(move || job(None)).await;
        return result_response(result.map_err(|e| io::Error::other(e.to_string())).and_then(|v| v));
    }
    let (tx, rx) = tokio::sync::mpsc::channel::<Vec<u8>>(8);
    tokio::task::spawn_blocking(move || {
        let result = job(Some(&tx)).unwrap_or_else(|error| json!({"success":false,"error":error.to_string()}));
        let _ = tx.blocking_send(event_line(json!({"type":"result","result":result})));
    });
    let stream = futures_util::stream::unfold(rx, |mut rx| async {
        rx.recv().await.map(|line| (Ok::<_, io::Error>(line), rx))
    });
    Response::builder().header(header::CONTENT_TYPE, "application/x-ndjson")
        .header(header::CACHE_CONTROL, "no-store")
        .body(Body::from_stream(stream))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

#[cfg(test)]
mod transfer_batch_tests {
    use super::*;

    #[test]
    fn overwrite_allocates_distinct_targets_before_moving() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        for folder in ["a", "b", "c", "dest"] {
            fs::create_dir(root.join(folder)).unwrap();
        }
        for (path, content) in [("a/x.txt", "A"), ("b/x.txt", "B"), ("c/x (2).txt", "C"), ("dest/x.txt", "old")] {
            fs::write(root.join(path), content).unwrap();
        }
        let request = serde_json::from_value(json!({
            "sources": [root.join("a/x.txt"), root.join("b/x.txt"), root.join("c/x (2).txt")],
            "targetDir": root.join("dest"), "move": true, "conflict": "overwrite", "overwriteNames": ["x.txt"]
        })).unwrap();
        let receipt = transfer_sync(root, root, request, None, |_| Ok(())).unwrap();
        assert_eq!(receipt["failed"], 0);
        assert_eq!(fs::read(root.join("dest/x.txt")).unwrap(), b"A");
        assert_eq!(fs::read(root.join("dest/x (3).txt")).unwrap(), b"B");
        assert_eq!(fs::read(root.join("dest/x (2).txt")).unwrap(), b"C");
    }

    #[test]
    fn newly_created_unconfirmed_target_never_replaces_source() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let src = root.join("x");
        fs::write(&src, "source").unwrap();
        fs::create_dir(root.join("dest")).unwrap();
        let request = serde_json::from_value(json!({
            "sources": [&src], "targetDir": root.join("dest"), "move": true,
            "conflict": "overwrite", "overwriteNames": []
        })).unwrap();
        let receipt = transfer_sync(root, root, request, None, |target| fs::write(target, "late")).unwrap();
        assert_eq!(receipt["failed"], 1);
        assert_eq!(fs::read(&src).unwrap(), b"source");
        assert_eq!(fs::read(root.join("dest/x")).unwrap(), b"late");
    }
}
