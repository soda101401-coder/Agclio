//! Archive operations for the shared workspace. Never unpack through an
//! archive-provided link or write directly into a pre-existing destination.
use super::{
    fs::FsState,
    fs_actions::{check_connected, event_line, inside, open_directory, progress_job, rename_entry, result_response, unique_name, ProgressSender, Stage},
    fs_stream::{c_name, open_at, parent_and_name},
};
use axum::{extract::{Query, State}, http::HeaderMap, response::Response, Json};
use flate2::read::GzDecoder;
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::HashSet, ffi::{CString, OsStr}, fs::{self, File}, io::{self, Read, Seek, SeekFrom, Write},
    os::{fd::AsRawFd, unix::{ffi::OsStrExt, fs::{MetadataExt, PermissionsExt}}},
    path::{Component, Path, PathBuf},
};
use tar::Archive;
use zip::{write::SimpleFileOptions, CompressionMethod, ZipArchive, ZipWriter};

const MAX_BYTES: u64 = 8u64 << 30;
const MAX_ENTRIES: usize = 100_000;
const LIST_LIMIT: usize = 2000;

fn invalid(message: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidInput, message) }
fn zip_error(e: zip::result::ZipError) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, e.to_string()) }
fn mkdir(dir: &File, name: &OsStr) -> io::Result<()> {
    let name = c_name(name)?;
    if unsafe { libc::mkdirat(dir.as_raw_fd(), name.as_ptr(), 0o755) } == 0 { Ok(()) }
    else { Err(io::Error::last_os_error()) }
}
fn open_source(root: &Path, path: &Path) -> io::Result<(File, CString)> {
    let (parent, _, name) = parent_and_name(root, path)?;
    let f = open_at(&parent, OsStr::from_bytes(name.as_bytes()), libc::O_RDONLY | libc::O_NONBLOCK, 0)?;
    Ok((f, name))
}
fn archive_file(root: &Path, path: &Path) -> io::Result<File> {
    let (file, _) = open_source(root, path)?;
    if !file.metadata()?.is_file() { return Err(invalid("not a regular archive file")); }
    Ok(file)
}
fn publish_unique(from: &File, source: &CString, to: &File, name: &CString, validate: impl Fn(&OsStr) -> io::Result<()>) -> io::Result<CString> {
    for i in 1..=10_000 {
        let candidate = unique_name(name, i)?;
        validate(OsStr::from_bytes(candidate.as_bytes()))?;
        match rename_entry(from, source, to, &candidate, false) {
            Ok(()) => return Ok(candidate),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(e) => return Err(e),
        }
    }
    Err(io::Error::other("could not reserve archive destination"))
}
struct Budget<'a> {
    entries: usize,
    bytes: u64,
    files: usize,
    buffer: Vec<u8>,
    strict: bool,
    sender: Option<&'a ProgressSender>,
    last: std::time::Instant,
}
impl<'a> Budget<'a> {
    fn new(sender: Option<&'a ProgressSender>) -> Self {
        Self { entries: MAX_ENTRIES, bytes: MAX_BYTES, files: 0, buffer: Vec::new(), strict: false, sender, last: std::time::Instant::now() }
    }
    fn checkpoint(&mut self, report: bool) -> io::Result<()> {
        check_connected(self.sender)?;
        if let Some(tx) = self.sender {
            if report || self.last.elapsed() >= std::time::Duration::from_millis(200) {
                let _ = tx.try_send(event_line(json!({
                    "type":"progress","processed":self.files,"total":0,"bytesCopied":MAX_BYTES-self.bytes
                })));
                self.last = std::time::Instant::now();
            }
        }
        Ok(())
    }
    fn entry(&mut self) -> io::Result<()> {
        self.checkpoint(false)?;
        if self.entries == 0 { return Err(invalid("archive entry limit exceeded")); }
        self.entries -= 1;
        Ok(())
    }
    fn copy(&mut self, input: &mut impl Read, output: &mut impl io::Write, expected: Option<u64>) -> io::Result<()> {
        if expected.is_some_and(|n| n > self.bytes) { return Err(invalid("archive size limit exceeded")); }
        let cap = expected.unwrap_or(self.bytes).min(self.bytes);
        let mut input = input.take(cap.saturating_add(1));
        self.buffer.resize(64 * 1024, 0);
        let mut n = 0u64;
        loop {
            self.checkpoint(false)?;
            let count = match input.read(&mut self.buffer) {
                Ok(count) => count,
                Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                Err(error) => return Err(error),
            };
            if count == 0 { break; }
            if count as u64 > self.bytes || n + count as u64 > cap {
                return Err(invalid("archive size mismatch or limit exceeded"));
            }
            output.write_all(&self.buffer[..count])?;
            n += count as u64;
            self.bytes -= count as u64;
        }
        if expected.is_some_and(|len| len != n) { return Err(invalid("archive size mismatch")); }
        self.files += 1;
        self.checkpoint(true)
    }
}

fn zip_item(zip: &mut ZipWriter<File>, mut file: File, name: &str, depth: usize, budget: &mut Budget<'_>) -> io::Result<()> {
    if depth > if budget.strict { 64 } else { 128 } || (budget.strict && name.len() > 4096) { return Err(invalid("archive path limit exceeded")); }
    budget.entry()?;
    let meta = file.metadata()?;
    let opts = SimpleFileOptions::default().unix_permissions(if budget.strict { if meta.is_dir() { 0o700 } else { 0o600 } } else { meta.mode() & 0o777 });
    if meta.is_dir() {
        zip.add_directory(format!("{name}/"), opts).map_err(zip_error)?;
        for item in fs::read_dir(format!("/proc/self/fd/{}", file.as_raw_fd()))? {
            let item = item?;
            let basename = item.file_name();
            let component = basename.to_str().ok_or_else(|| invalid("non-UTF8 archive name"))?;
            if component.contains('\\') { return Err(invalid("invalid archive name")); }
            let child = match open_at(&file, &basename, libc::O_RDONLY | libc::O_NONBLOCK, 0) {
                Ok(child) => child,
                Err(e) if !budget.strict && e.raw_os_error() == Some(libc::ELOOP) => continue,
                Err(e) => return Err(e),
            };
            let m = child.metadata()?;
            if m.is_file() || m.is_dir() || budget.strict { zip_item(zip, child, &format!("{name}/{component}"), depth + 1, budget)?; }
        }
    } else if meta.is_file() {
        if budget.strict && meta.nlink() != 1 { return Err(invalid("hard-linked archive member")); }
        zip.start_file(name, opts.compression_method(CompressionMethod::Deflated).large_file(meta.len() >= u32::MAX as u64)).map_err(zip_error)?;
        budget.copy(&mut file, zip, Some(meta.len()))?;
        if file.metadata()?.modified()? != meta.modified()? { return Err(io::Error::other("source changed during compression")); }
    } else { return Err(invalid("unsupported archive source")); }
    Ok(())
}

/// Native AGY single-chat export, using the same descriptor-relative ZIP
/// writer as project archives. The caller must hold the stopped Hub owner.
pub(crate) fn export_agy_chat(home: &Path, id: &str) -> io::Result<Vec<u8>> {
    if id.is_empty() || id.len() > 128 || !id.as_bytes()[0].is_ascii_alphanumeric() ||
        !id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-') {
        return Err(invalid("invalid AGY conversation id"));
    }
    let root=home.join(".gemini/antigravity-cli");
    let members=[
        format!("conversations/{id}.db"), format!("conversations/{id}.db-wal"),
        format!("conversations/{id}.db-shm"), format!("brain/{id}"), format!("annotations/{id}.pbtxt"),
    ];
    let mut sources=Vec::new();
    let mut primary=false;
    for (index,name) in members.iter().enumerate() {
        let file=match open_source(home,&root.join(name)) {
            Ok((file,_))=>file,
            Err(e) if e.kind()==io::ErrorKind::NotFound=>continue,
            Err(e)=>return Err(e),
        };
        let m=file.metadata()?;
        if (index==3 && !m.is_dir()) || (index!=3 && (!m.is_file() || m.nlink()!=1)) {
            return Err(invalid("invalid native AGY archive member"));
        }
        if index==0 || index==3 {primary=true;}
        sources.push((file,name));
    }
    if !primary {return Err(io::Error::new(io::ErrorKind::NotFound,"AGY conversation not found"));}
    let title=match open_source(home,&root.join(format!("brain/{id}/custom_title.txt"))) {
        Ok((file,_))=>{
            let m=file.metadata()?;
            if !m.is_file() || m.nlink()!=1 {return Err(invalid("invalid AGY title file"));}
            let mut bytes=Vec::new();
            file.take(4096).read_to_end(&mut bytes)?;
            String::from_utf8_lossy(&bytes).trim().chars().take(200).collect::<String>()
        }
        Err(e) if e.kind()==io::ErrorKind::NotFound=>String::new(),
        Err(e)=>return Err(e),
    };
    let title=if title.is_empty() {id.chars().take(8).collect::<String>()} else {title};
    let mut zip=ZipWriter::new(tempfile::tempfile()?);
    zip.start_file("manifest.json",SimpleFileOptions::default().unix_permissions(0o600)).map_err(zip_error)?;
    zip.write_all(&serde_json::to_vec(&json!({"version":1,"format":"antigem_chat_archive","conversation_id":id,
        "title":title,"exported_at":chrono::Utc::now().format("%Y-%m-%dT%H:%M:%SZ").to_string()}))?)?;
    let mut budget=Budget::new(None);
    budget.entries=19_999;
    budget.bytes=512*1024*1024;
    budget.strict=true;
    for (file,name) in sources {zip_item(&mut zip,file,name,1,&mut budget)?;}
    let mut output=zip.finish().map_err(zip_error)?;
    if output.metadata()?.len()>128*1024*1024 {return Err(invalid("AGY archive size limit exceeded"));}
    output.seek(SeekFrom::Start(0))?;
    let mut bytes=Vec::new();
    output.take(128*1024*1024+1).read_to_end(&mut bytes)?;
    if bytes.len()>128*1024*1024 {return Err(invalid("AGY archive size limit exceeded"));}
    Ok(bytes)
}

#[derive(Deserialize)]
pub struct CompressReq { sources: Vec<String>, target: String }
pub(super) fn compress_sync(root: &Path, req: CompressReq, sender: Option<&ProgressSender>, validate_target: impl Fn(&Path) -> io::Result<()>) -> io::Result<Value> {
    check_connected(sender)?;
    if req.sources.is_empty() || req.sources.len() > 1000 { return Err(invalid("invalid archive source count")); }
    let target = if req.target.to_lowercase().ends_with(".zip") { req.target } else { format!("{}.zip", req.target) };
    let (dest, shown, name) = parent_and_name(root, Path::new(&target))?;
    let mut sources = Vec::new();
    let mut names = HashSet::new();
    for source in req.sources {
        check_connected(sender)?;
        let (file, name) = open_source(root, Path::new(&source))?;
        let label = name.to_str().map_err(|_| invalid("non-UTF8 archive name"))?.to_owned();
        if label.contains('\\') || !names.insert(label.clone()) { return Err(invalid("duplicate or invalid archive root name")); }
        if file.metadata()?.is_dir() && inside(&file, &dest)? { return Err(invalid("archive destination is inside a source directory")); }
        sources.push((file, label));
    }
    let stage = Stage::new(&dest)?;
    let output = open_at(&stage.dir, OsStr::new("archive"), libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL, 0o600)?;
    let mut zip = ZipWriter::new(output);
    let mut budget = Budget::new(sender);
    budget.checkpoint(true)?;
    for (file, label) in sources { zip_item(&mut zip, file, &label, 0, &mut budget)?; }
    budget.checkpoint(true)?;
    let output = zip.finish().map_err(zip_error)?;
    output.sync_all()?;
    let size = output.metadata()?.len();
    budget.checkpoint(true)?;
    let name = publish_unique(&stage.dir, &CString::new("archive").unwrap(), &dest, &name, |name| validate_target(&shown.join(name)))?;
    Ok(json!({"success": true, "path": shown.join(OsStr::from_bytes(name.as_bytes())).to_string_lossy(), "files": budget.files, "size": size}))
}
pub async fn compress(State(state): State<FsState>, headers: HeaderMap, Json(req): Json<CompressReq>) -> Response {
    progress_job(headers, move |sender| compress_sync(&state.projects_dir, req, sender, |_| Ok(()))).await
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Kind { Zip, Tar, Tgz, Gz }
fn kind(path: &Path) -> io::Result<(Kind, String)> {
    let name = path.file_name().and_then(OsStr::to_str).ok_or_else(|| invalid("invalid archive name"))?;
    let lower = name.to_lowercase();
    for (suffix, kind) in [
        (".tar.gz", Kind::Tgz), (".tgz", Kind::Tgz), (".tar", Kind::Tar),
        (".zip", Kind::Zip), (".jar", Kind::Zip), (".apk", Kind::Zip), (".aar", Kind::Zip),
        (".whl", Kind::Zip), (".epub", Kind::Zip), (".gz", Kind::Gz)
    ] {
        if lower.ends_with(suffix) && name.len() > suffix.len() { return Ok((kind, name[..name.len()-suffix.len()].to_owned())); }
    }
    Err(invalid("unsupported archive format"))
}
fn relative_name(path: &Path) -> io::Result<PathBuf> {
    let mut result = PathBuf::new();
    for component in path.components() {
        match component {
            Component::Normal(name) if !name.as_bytes().contains(&b'\\') => result.push(name),
            Component::CurDir => {},
            _ => return Err(invalid("unsafe archive entry path")),
        }
        if result.components().count() > 128 { return Err(invalid("archive path too deep")); }
    }
    Ok(result)
}
fn ensure_dir(parent: &File, name: &OsStr) -> io::Result<File> {
    match mkdir(parent, name) {
        Ok(()) => {},
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {},
        Err(e) => return Err(e),
    }
    open_at(parent, name, libc::O_RDONLY | libc::O_DIRECTORY, 0)
}
fn unpack_item(root: &File, name: &Path, is_dir: bool, reader: &mut impl Read, size: Option<u64>, mode: Option<u32>, budget: &mut Budget<'_>) -> io::Result<()> {
    budget.entry()?;
    let path = relative_name(name)?;
    if path.as_os_str().is_empty() { return if is_dir { Ok(()) } else { Err(invalid("empty archive entry")) }; }
    let mut current = root.try_clone()?;
    let mut parts = path.components().peekable();
    while let Some(Component::Normal(name)) = parts.next() {
        if parts.peek().is_some() || is_dir {
            current = ensure_dir(&current, name)?;
        } else {
            let mut output = open_at(&current, name, libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL, 0o644)?;
            budget.copy(reader, &mut output, size)?;
            if let Some(mode) = mode {
                output.set_permissions(fs::Permissions::from_mode(mode & 0o777))?;
            }
            output.sync_all()?;
        }
    }
    Ok(())
}
// Project backups can contain relative symlinks. Never follow one during
// extraction: every ancestor is opened with O_NOFOLLOW, including entries
// appearing after a link in the archive.
fn unpack_link(root: &File, name: &Path, reader: &mut impl Read, size: u64, budget: &mut Budget<'_>) -> io::Result<()> {
    budget.entry()?;
    let path = relative_name(name)?;
    let leaf = path.file_name().ok_or_else(|| invalid("empty link name"))?;
    if size == 0 || size > 4096 { return Err(invalid("invalid link target size")); }
    let mut bytes = Vec::new();
    budget.copy(reader, &mut bytes, Some(size))?;
    let target = Path::new(OsStr::from_bytes(&bytes));
    let parent = path.parent().ok_or_else(|| invalid("invalid link path"))?;
    let mut depth = parent.components().count();
    for part in target.components() {
        match part {
            Component::Normal(name) if !name.as_bytes().contains(&b'\\') => depth += 1,
            Component::CurDir => {},
            Component::ParentDir if depth > 0 => depth -= 1,
            _ => return Err(invalid("link target escapes archive")),
        }
    }
    let mut dir = root.try_clone()?;
    for part in parent.components() {
        if let Component::Normal(name) = part { dir = ensure_dir(&dir, name)?; }
    }
    let target = c_name(target.as_os_str())?;
    let name = c_name(leaf)?;
    if unsafe { libc::symlinkat(target.as_ptr(), dir.as_raw_fd(), name.as_ptr()) } != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn unpack_zip(root: &File, input: File, project: bool, password: Option<&[u8]>, budget: &mut Budget<'_>) -> io::Result<()> {
    let mut archive = ZipArchive::new(input).map_err(zip_error)?;
    if archive.len() > MAX_ENTRIES { return Err(invalid("archive entry limit exceeded")); }
    for i in 0..archive.len() {
        let mut entry = match password {
            Some(password) => archive.by_index_decrypt(i, password),
            None => archive.by_index(i),
        }.map_err(zip_error)?;
        let mode = entry.unix_mode();
        let name = PathBuf::from(entry.name());
        let size = entry.size();
        let is_dir = entry.is_dir();
        match mode.unwrap_or(0) & 0o170000 {
            0 | 0o100000 | 0o040000 =>
                unpack_item(root, &name, is_dir, &mut entry, Some(size),
                    if project { mode } else { None }, budget)?,
            0o120000 if project && !is_dir => unpack_link(root, &name, &mut entry, size, budget)?,
            _ => return Err(invalid("archive contains links or special files")),
        }
    }
    Ok(())
}

// Restore will use a private Stage, never an existing project directory.
// The caller must validate link targets again relative to each restored root.
pub(super) fn unpack_project_zip(root: &File, input: File) -> io::Result<()> {
    unpack_zip(root, input, true, None, &mut Budget::new(None))
}

pub(super) fn unpack_chat_zip(root: &File, input: File, password: Option<&[u8]>) -> io::Result<()> {
    unpack_zip(root, input, true, password, &mut Budget::new(None))
}

fn unpack_tar(root: &File, reader: impl Read, budget: &mut Budget<'_>) -> io::Result<()> {
    // Cap decompressed headers and padding as well as regular file content.
    let mut archive = Archive::new(reader.take(MAX_BYTES + (256 << 20)));
    for entry in archive.entries()? {
        let mut entry = entry?;
        let ty = entry.header().entry_type();
        if !ty.is_file() && !ty.is_dir() { return Err(invalid("archive contains links or special files")); }
        let path = entry.path()?.into_owned();
        let size = entry.size();
        unpack_item(root, &path, ty.is_dir(), &mut entry, Some(size), None, budget)?;
    }
    Ok(())
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtractReq {
    path: String,
    #[serde(default)]
    target_dir: String,
    #[serde(default)]
    overwrite: bool,
}
pub(super) fn extract_sync(scope_root: &Path, req: ExtractReq, sender: Option<&ProgressSender>, validate_target: impl Fn(&Path) -> io::Result<()>) -> io::Result<Value> {
    check_connected(sender)?;
    if req.overwrite { return Err(invalid("archive overwrite is not supported; existing entries are preserved")); }
    let path = Path::new(&req.path);
    let (kind, stem) = kind(path)?;
    let input = archive_file(scope_root, path)?;
    let explicit = !req.target_dir.trim().is_empty();
    let dest_path = if explicit { PathBuf::from(&req.target_dir) } else {
        path.parent().ok_or_else(|| invalid("archive has no parent"))?.to_owned()
    };
    let dest = open_directory(scope_root, &dest_path)?;
    let stage = Stage::new(&dest)?;
    let root = ensure_dir(&stage.dir, OsStr::new("payload"))?;
    let mut budget = Budget::new(sender);
    budget.checkpoint(true)?;
    match kind {
        Kind::Zip => unpack_zip(&root, input, false, None, &mut budget)?,
        Kind::Tar => unpack_tar(&root, input, &mut budget)?,
        Kind::Tgz => unpack_tar(&root, GzDecoder::new(input), &mut budget)?,
        Kind::Gz => unpack_item(&root, Path::new(&stem), false, &mut GzDecoder::new(input), None, None, &mut budget)?,
    }
    budget.checkpoint(true)?;
    let result_dir = if !explicit && kind != Kind::Gz {
        let name = c_name(OsStr::new(&stem))?;
        let name = publish_unique(&stage.dir, &CString::new("payload").unwrap(), &dest, &name, |name| validate_target(&dest_path.join(name)))?;
        dest_path.join(OsStr::from_bytes(name.as_bytes()))
    } else {
        // The entire archive is validated before publishing. Each top-level
        // entry is installed atomically under an unused name.
        let names: Vec<_> = fs::read_dir(format!("/proc/self/fd/{}", root.as_raw_fd()))?
            .map(|item| item.map(|e| e.file_name())).collect::<io::Result<_>>()?;
        for name in &names { validate_target(&dest_path.join(name))?; }
        for name in names {
            budget.checkpoint(false)?;
            let name = c_name(&name)?;
            publish_unique(&root, &name, &dest, &name, |name| validate_target(&dest_path.join(name)))?;
        }
        dest_path
    };
    Ok(json!({"success": true, "targetDir": result_dir.to_string_lossy(), "files": budget.files}))
}
pub async fn extract(State(state): State<FsState>, headers: HeaderMap, Json(req): Json<ExtractReq>) -> Response {
    progress_job(headers, move |sender| extract_sync(&state.projects_dir, req, sender, |_| Ok(()))).await
}

#[derive(Deserialize)]
pub struct ListQuery { pub(super) path: String }
fn list_tar(reader: impl Read) -> io::Result<(Vec<Value>, bool)> {
    let mut archive = Archive::new(reader.take(MAX_BYTES + (256 << 20)));
    let mut out = Vec::new();
    let mut total = 0u64;
    for entry in archive.entries()? {
        let entry = entry?;
        if out.len() == LIST_LIMIT || total.saturating_add(entry.size()) > MAX_BYTES { return Ok((out, true)); }
        total += entry.size();
        out.push(json!({"name": entry.path()?.to_string_lossy(), "size": entry.size(), "isDir": entry.header().entry_type().is_dir()}));
    }
    Ok((out, false))
}
pub(super) fn list_sync(root: &Path, req: ListQuery) -> io::Result<Value> {
    let path = Path::new(&req.path);
    let (kind, _) = kind(path)?;
    let file = archive_file(root, path)?;
    let (entries, truncated) = match kind {
        Kind::Zip => {
            let mut archive = ZipArchive::new(file).map_err(zip_error)?;
            let mut entries = Vec::new();
            for i in 0..archive.len().min(LIST_LIMIT) {
                let entry = archive.by_index(i).map_err(zip_error)?;
                entries.push(json!({"name": entry.name(), "size": entry.size(), "isDir": entry.is_dir()}));
            }
            (entries, archive.len() > LIST_LIMIT)
        }
        Kind::Tar => list_tar(file)?,
        Kind::Tgz => list_tar(GzDecoder::new(file))?,
        Kind::Gz => return Err(invalid("not a browsable archive")),
    };
    Ok(json!({"success": true, "entries": entries, "truncated": truncated}))
}
pub async fn list(State(state): State<FsState>, Query(req): Query<ListQuery>) -> Response {
    result_response(tokio::task::spawn_blocking(move || list_sync(&state.projects_dir, req)).await.map_err(|e| io::Error::other(e.to_string())).and_then(|r| r))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn archive_copy_reuses_buffer_without_leaking_previous_file_bytes() {
        let mut budget = Budget::new(None);
        let mut first = Vec::new();
        let original = vec![0x5a; 64 * 1024 + 3];
        budget.copy(&mut original.as_slice(), &mut first, Some(original.len() as u64)).unwrap();
        let address = budget.buffer.as_ptr();
        let mut second = Vec::new();
        budget.copy(&mut &b"next"[..], &mut second, Some(4)).unwrap();
        assert_eq!(first, original);
        assert_eq!(second, b"next");
        assert_eq!(budget.buffer.as_ptr(), address);
        assert_eq!(budget.files, 2);
        assert_eq!(budget.bytes, MAX_BYTES - first.len() as u64 - second.len() as u64);
    }

    #[test]
    fn archive_copy_stops_on_disconnect_and_enforces_limit() {
        let (tx, rx) = tokio::sync::mpsc::channel(1);
        drop(rx);
        let mut budget = Budget::new(Some(&tx));
        let mut out = Vec::new();
        assert!(budget.copy(&mut &b"hello"[..], &mut out, Some(5)).is_err());
        assert!(out.is_empty());

        let mut budget = Budget::new(None);
        budget.bytes = 3;
        assert!(budget.copy(&mut &b"hello"[..], &mut out, None).is_err());
        assert!(out.len() <= 3);
    }
    #[test]
    fn project_zip_links_cannot_redirect_extraction() {
        let tmp = tempfile::tempdir().unwrap();
        let root = File::open(tmp.path()).unwrap();
        let mut budget = Budget::new(None);
        unpack_link(&root, Path::new("dir/link"), &mut &b"../other"[..], 8, &mut budget).unwrap();
        assert_eq!(fs::read_link(tmp.path().join("dir/link")).unwrap(), Path::new("../other"));
        assert!(unpack_item(&root, Path::new("dir/link/file"), false, &mut &b"x"[..],
            Some(1), Some(0o755), &mut budget).is_err());
        assert!(unpack_link(&root, Path::new("dir/escape"), &mut &b"../../outside"[..], 13, &mut budget).is_err());
        unpack_item(&root, Path::new("dir/script"), false, &mut &b"x"[..],
            Some(1), Some(0o755), &mut budget).unwrap();
        assert_eq!(fs::metadata(tmp.path().join("dir/script")).unwrap().mode() & 0o777, 0o755);
    }

    #[test]
    fn reject_escape_paths() {
        assert!(relative_name(Path::new("../escape")).is_err());
        assert!(relative_name(Path::new("/etc/passwd")).is_err());
        assert!(relative_name(Path::new("dir/../../escape")).is_err());
        assert!(relative_name(Path::new("dir\\escape")).is_err());
        assert_eq!(relative_name(Path::new("./folder/file")).unwrap(), PathBuf::from("folder/file"));
    }
}

#[cfg(test)]
mod agy_export_tests {
    use super::*;
    #[test]
    fn native_export_contains_only_selected_chat_and_rejects_links() {
        let home=tempfile::tempdir().unwrap();
        let root=home.path().join(".gemini/antigravity-cli");
        fs::create_dir_all(root.join("conversations")).unwrap();
        fs::create_dir_all(root.join("brain/chat-1")).unwrap();
        fs::write(root.join("conversations/chat-1.db"),b"db").unwrap();
        fs::write(root.join("conversations/other.db"),b"other").unwrap();
        fs::write(root.join("brain/chat-1/custom_title.txt"),"会话").unwrap();
        let bytes=export_agy_chat(home.path(),"chat-1").unwrap();
        let mut zip=ZipArchive::new(io::Cursor::new(bytes)).unwrap();
        let manifest:Value=serde_json::from_reader(zip.by_name("manifest.json").unwrap()).unwrap();
        assert_eq!(manifest["title"],"会话");
        assert_eq!(manifest["conversation_id"],"chat-1");
        assert!(zip.by_name("conversations/chat-1.db").is_ok());
        assert!(zip.by_name("conversations/other.db").is_err());
        assert!(export_agy_chat(home.path(),"../other").is_err());
        std::os::unix::fs::symlink(root.join("conversations/other.db"),root.join("brain/chat-1/link")).unwrap();
        assert!(export_agy_chat(home.path(),"chat-1").is_err());
    }
}
