use serde::{Deserialize, Serialize};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::fd::AsRawFd;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};

#[derive(Clone, Copy, Deserialize, Serialize, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum Phase {
    Launching,
    Running,
    Exited,
    Cancelled,
    Failed,
    Lost,
}

#[derive(Deserialize, Serialize)]
pub struct Snapshot {
    id: String,
    transport: String,
    revision: u8,
    phase: Phase,
    exit_code: Option<i32>,
    #[serde(default)]
    registered_at_ms: Option<u64>,
    #[serde(default)]
    terminal_at_ms: Option<u64>,
    #[serde(default)]
    cleanup_confirmed: bool,
    #[serde(default)]
    lease_inactive: bool,
}

fn now_ms() -> u64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default().as_millis() as u64
}

pub struct Registration {
    _lease: File,
    // OFD read lock conflicts with traditional POSIX maintenance locks.
    // The outer supervisor and forked worker share the open description;
    // the descriptor is close-on-exec, so guest executables do not own it.
    _environment_use: Option<File>,
    directory: PathBuf,
    snapshot: Snapshot,
}

pub fn valid_id(id: &str) -> bool {
    id.len() == 32
        && id
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn directory_id(directory: &Path) -> io::Result<&str> {
    let id = directory
        .file_name()
        .and_then(|name| name.to_str())
        .filter(|id| valid_id(id));
    let metadata = fs::symlink_metadata(directory)?;
    if !directory.is_absolute()
        || !metadata.is_dir()
        || metadata.uid() != unsafe { libc::geteuid() }
        || metadata.mode() & 0o077 != 0
    {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "session directory is not private",
        ));
    }
    id.ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "invalid execution ID"))
}

fn lock(lease: &File, mode: libc::c_int) -> io::Result<bool> {
    if unsafe { libc::flock(lease.as_raw_fd(), mode | libc::LOCK_NB) } == 0 {
        return Ok(true);
    }
    let error = io::Error::last_os_error();
    if error.kind() == io::ErrorKind::WouldBlock {
        return Ok(false);
    }
    Err(error)
}

/// Optional binding written by the Android launch owner before the handoff.
/// Existing unbound Android/Termux records retain their previous contract.
fn environment_use(directory: &Path) -> io::Result<Option<File>> {
    let marker = directory.join("environment-use");
    let file = match OpenOptions::new().read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(&marker) {
        Ok(file) => file,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(error),
    };
    let meta = file.metadata()?;
    if !meta.is_file() || meta.uid() != unsafe { libc::geteuid() } || meta.len() > 4096 {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid environment binding"));
    }
    let mut value = String::new();
    file.take(4097).read_to_string(&mut value)?;
    let path = Path::new(&value);
    // Record directory lives under <app>/files/runtime-{stdio,pty}/<id>.
    // Only the existing app-private environment lease root is allowed.
    let canonical_record = directory.canonicalize()?;
    let app = canonical_record.ancestors().nth(3)
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "missing app root"))?;
    let root = app.join("no_backup/linux-environment-leases-v1");
    environment_use_lock(path, &root).map(Some)
}

fn environment_use_lock(path: &Path, root: &Path) -> io::Result<File> {
    let parent = path.parent()
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "missing environment lease directory"))?;
    if path.file_name().and_then(|v| v.to_str()) != Some("use.lock")
        || parent.parent() != Some(root)
        || path.canonicalize()? != path
        || path.as_os_str().len() > 4096
    {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "invalid environment lease path"));
    }
    let held = OpenOptions::new().read(true).write(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path)?;
    let meta = held.metadata()?;
    if !meta.is_file() || meta.uid() != unsafe { libc::geteuid() } {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "invalid environment lease inode"));
    }
    let mut lock: libc::flock = unsafe { std::mem::zeroed() };
    lock.l_type = libc::F_RDLCK as _;
    lock.l_whence = libc::SEEK_SET as _;
    // Keep the lock through fork even if the outer supervisor dies. Do not
    // silently downgrade to a process-scoped lock on unsupported kernels.
    if unsafe { libc::fcntl(held.as_raw_fd(), libc::F_OFD_SETLK, &lock) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(held)
}

/// A Git command has no Android execution record. Admit its existing
/// environment lease under the same trusted no_backup root as the
/// supervisor's shared-worktree file, before accepting the launch frame.
pub fn environment_use_from_env() -> io::Result<Option<File>> {
    let Some(path) = std::env::var_os("AGCLIO_ENVIRONMENT_USE_LOCK") else {return Ok(None);};
    let global=std::env::var_os("AGCLIO_SHARED_ADMISSION_LOCK")
        .ok_or_else(||io::Error::new(io::ErrorKind::PermissionDenied,"Missing shared admission lock"))?;
    let global=Path::new(&global);
    let parent=global.parent().ok_or_else(||io::Error::other("Missing admission parent"))?;
    if global.file_name().and_then(|n|n.to_str())!=Some("linux-environment-admission-v1.lock")
        || parent.file_name().and_then(|n|n.to_str())!=Some("no_backup") ||
        parent.canonicalize()?!=parent {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied,"Invalid admission parent"));
    }
    environment_use_lock(Path::new(&path), &parent.join("linux-environment-leases-v1")).map(Some)
}

/// Hold the Android-hosted shared-worktree admission lock for the entire
/// Runtime Core supervisor lifetime. The fd is inherited across fork and is
/// CLOEXEC, so guest executables cannot retain the lock after exec.
fn shared_admission_lock(path: &Path) -> io::Result<File> {
    let parent = path.parent().ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "missing shared admission parent"))?;
    if !path.is_absolute()
        || path.file_name().and_then(|name| name.to_str()) != Some("linux-environment-admission-v1.lock")
        || parent.file_name().and_then(|name| name.to_str()) != Some("no_backup")
        || parent.canonicalize()? != parent
    {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "invalid shared admission path"));
    }
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    let meta = file.metadata()?;
    if !meta.is_file()
        || meta.uid() != unsafe { libc::geteuid() }
        || meta.nlink() != 1
        || meta.mode() & 0o022 != 0 // existing app-private lock inode may be 0644; never writable by another UID
        || path.canonicalize()? != path
    {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "invalid shared admission inode"));
    }
    let mut lock: libc::flock = unsafe { std::mem::zeroed() };
    lock.l_type = libc::F_RDLCK as _;
    lock.l_whence = libc::SEEK_SET as _;
    if unsafe { libc::fcntl(file.as_raw_fd(), libc::F_OFD_SETLK, &lock) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(file)
}

/// Git's Android-hosted shared-worktree runner passes this exact app-private
/// lock path. The guard lives in both bridge and Runtime Core until reaping.
pub fn shared_admission_from_env() -> io::Result<Option<File>> {
    let Some(path) = std::env::var_os("AGCLIO_SHARED_ADMISSION_LOCK") else {
        return Ok(None);
    };
    shared_admission_lock(Path::new(&path)).map(Some)
}

impl Registration {
    pub fn claim(directory: &Path, mode: &str) -> io::Result<Self> {
        let id = directory_id(directory)?.to_owned();
        let lease = OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(false)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW)
            .open(directory.join("lease"))?;
        if !lock(&lease, libc::LOCK_EX)? || directory.join("status.json").try_exists()?
            || directory.join("retired").try_exists()? {
            return Err(io::Error::new(
                io::ErrorKind::AlreadyExists,
                "execution ID already claimed",
            ));
        }
        let environment = environment_use(directory)?;
        let registration = Self {
            _lease: lease,
            _environment_use: environment,
            directory: directory.to_owned(),
            snapshot: Snapshot {
                id,
                transport: mode.to_owned(),
                revision: 1,
                phase: Phase::Launching,
                exit_code: None,
                registered_at_ms: Some(now_ms()),
                terminal_at_ms: None,
                cleanup_confirmed: false,
                lease_inactive: false,
            },
        };
        // Registration must be durable before the startup handshake allows
        // Android to publish its execution ticket.
        write_snapshot(&registration.directory, &registration.snapshot, true)?;
        Ok(registration)
    }

    pub fn transition(&mut self, phase: Phase, exit_code: Option<i32>) -> io::Result<()> {
        self.snapshot.phase = phase;
        self.snapshot.exit_code = exit_code;
        if matches!(phase, Phase::Exited | Phase::Cancelled | Phase::Failed) &&
            self.snapshot.terminal_at_ms.is_none() {
            self.snapshot.terminal_at_ms = Some(now_ms());
        }
        self.snapshot.revision += 1;
        self.save()
    }

    pub fn environment_bound(&self) -> bool {
        self._environment_use.is_some()
    }

    pub fn directory(&self) -> &Path {
        &self.directory
    }

    fn save(&self) -> io::Result<()> {
        write_snapshot(&self.directory, &self.snapshot, false)
    }
}

// Called only after the outer owned supervisor successfully reaps descendants.
// A worker's terminal status is insufficient to authorize lease recovery.
pub fn confirm_owned_cleanup(directory: &Path, code: i32) -> io::Result<()> {
    let id = directory_id(directory)?;
    let status = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(directory.join("status.json"))?;
    let mut snapshot: Snapshot = serde_json::from_reader(status)?;
    if snapshot.id != id || !(0..=255).contains(&code) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "cleanup identity mismatch"));
    }
    // The outer supervisor has reaped every descendant, regardless of outcome.
    if snapshot.exit_code != Some(code) ||
        !matches!(snapshot.phase, Phase::Exited | Phase::Cancelled | Phase::Failed) {
        snapshot.phase = Phase::Failed;
        snapshot.exit_code = Some(code);
        snapshot.terminal_at_ms = Some(now_ms());
    }
    snapshot.cleanup_confirmed = true;
    snapshot.revision = snapshot.revision.saturating_add(1);
    write_snapshot(directory, &snapshot, true)
}

fn write_snapshot(directory: &Path, snapshot: &Snapshot, durable: bool) -> io::Result<()> {
        let temp = directory.join("status.tmp");
        let mut file = OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW)
            .open(&temp)?;
        serde_json::to_writer(&mut file, snapshot)?;
        file.flush()?;
        if durable { file.sync_all()?; }
        fs::rename(temp, directory.join("status.json"))?;
        if durable { File::open(directory)?.sync_all()?; }
        Ok(())
}

pub fn complete(
    registration: Option<&mut Registration>,
    result: io::Result<(Phase, i32)>,
) -> io::Result<i32> {
    if let Some(registration) = registration {
        match &result {
            Ok((phase, code)) => registration.transition(*phase, Some(*code))?,
            Err(_) => registration.transition(Phase::Failed, Some(125))?,
        }
    }
    result.map(|(_, code)| code)
}

/// Seal a published execution record which never reached registration.
/// The session flock serializes with claim(); the durable terminal snapshot
/// prevents even an already queued launch from claiming this identity later.
pub fn seal_unstarted(directory: &Path, mode: &str) -> io::Result<()> {
    let id = directory_id(directory)?.to_owned();
    let canonical_directory = directory.canonicalize()?;
    let directory = canonical_directory.as_path();
    let directory_name = match mode {
        "stdio-v1" => "runtime-stdio",
        "pty-v1" => "runtime-pty",
        _ => return Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid execution transport")),
    };
    if directory.parent().and_then(Path::file_name).and_then(|v| v.to_str()) != Some(directory_name) ||
        directory.parent().and_then(Path::parent).and_then(Path::file_name).and_then(|v| v.to_str()) != Some("files")
    {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "invalid execution directory"));
    }
    let lease = OpenOptions::new().read(true).write(true).create(true).truncate(false)
        .mode(0o600).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(directory.join("lease"))?;
    let meta = lease.metadata()?;
    if !meta.is_file() || meta.uid() != unsafe { libc::geteuid() } || meta.nlink() != 1 ||
        !lock(&lease, libc::LOCK_EX)? {
        return Err(io::Error::new(io::ErrorKind::WouldBlock, "execution may be active"));
    }
    // An identical completed seal is already successful. Read the receipt
    // under the same exclusive lock, without launching another status command.
    match OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW)
        .open(directory.join("status.json")) {
        Ok(file) => {
            let snapshot: Snapshot = serde_json::from_reader(file)?;
            return if snapshot.id == id && snapshot.transport == mode &&
                snapshot.phase == Phase::Cancelled && snapshot.exit_code == Some(143) &&
                snapshot.registered_at_ms.is_none() && snapshot.cleanup_confirmed &&
                snapshot.revision >= 3 {
                Ok(())
            } else {
                Err(io::Error::new(io::ErrorKind::AlreadyExists, "execution already has evidence"))
            };
        }
        Err(error) if error.kind() == io::ErrorKind::NotFound => {},
        Err(error) => return Err(error),
    }
    // Never overwrite active or partially written registration evidence.
    for entry in fs::read_dir(directory)? {
        let entry = entry?;
        if !entry.file_type()?.is_file() ||
            !matches!(entry.file_name().to_str(), Some("lease" | "environment-use" | "claude-unstarted")) {
            return Err(io::Error::new(io::ErrorKind::AlreadyExists, "execution already has evidence"));
        }
    }
    let marker = fs::symlink_metadata(directory.join("environment-use"))?;
    if !marker.is_file() || marker.uid() != unsafe { libc::geteuid() } {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "execution is not environment-bound"));
    }
    write_snapshot(directory, &Snapshot {
        id, transport: mode.to_owned(), revision: 3, phase: Phase::Cancelled,
        exit_code: Some(143), registered_at_ms: None, terminal_at_ms: Some(now_ms()),
        cleanup_confirmed: true, lease_inactive: false,
    }, true)
}

/// Explicit historical retirement, not a cleanup attestation.
pub fn retire_inactive(directory: &Path) -> io::Result<()> {
    directory_id(directory)?;
    let lease = OpenOptions::new().read(true).write(true).create(true).truncate(false)
        .mode(0o600).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(directory.join("lease"))?;
    let meta = lease.metadata()?;
    if !meta.is_file() || meta.uid() != unsafe { libc::geteuid() } || meta.nlink() != 1 ||
        !lock(&lease, libc::LOCK_EX)? {
        return Err(io::Error::new(io::ErrorKind::WouldBlock, "execution is still active"));
    }
    let marker = OpenOptions::new().write(true).create(true).truncate(false)
        .mode(0o600).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(directory.join("retired"))?;
    if !marker.metadata()?.is_file() {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid retirement marker"));
    }
    marker.sync_all()?;
    File::open(directory)?.sync_all()
}

pub fn query(directory: &Path) -> io::Result<Snapshot> {
    let id = directory_id(directory)?;
    let lease = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(directory.join("lease"))?;
    let inactive = lock(&lease, libc::LOCK_SH)?;
    let status = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(directory.join("status.json"))?;
    let mut snapshot: Snapshot = serde_json::from_reader(status)?;
    if snapshot.id != id {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "execution ID mismatch",
        ));
    }
    if inactive && matches!(snapshot.phase, Phase::Launching | Phase::Running) {
        snapshot.phase = Phase::Lost;
        snapshot.revision += 1;
    }
    snapshot.lease_inactive = inactive;
    snapshot.cleanup_confirmed = snapshot.cleanup_confirmed && inactive;
    Ok(snapshot)
}

fn app_process_executable(path: Option<&Path>) -> bool {
    path.and_then(Path::file_name).and_then(|name| name.to_str())
        .is_some_and(|name| matches!(name, "app_process" | "app_process32" | "app_process64"))
}

fn tmux_executable(path: Option<&Path>) -> bool {
    path.and_then(Path::file_name).and_then(|name| name.to_str()) == Some("tmux")
}

// Caller holds exclusive host owner/use locks. Only the fixed app socket is
// eligible, and a missing/unresponsive socket alone is not process evidence.
pub fn recover_tmux_socket(base: &Path) -> io::Result<()> {
    use std::os::unix::fs::FileTypeExt;
    let base = base.canonicalize()?;
    if base.file_name().and_then(|n| n.to_str()) != Some("files") {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid app files directory"));
    }
    let socket = base.join("usr/tmp/agclio-pty.sock");
    let meta = match fs::symlink_metadata(&socket) {
        Ok(meta) => meta,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(e),
    };
    let parent = socket.parent().ok_or_else(|| io::Error::other("missing socket parent"))?;
    if !meta.file_type().is_socket() || meta.uid() != unsafe { libc::geteuid() } ||
        meta.nlink() != 1 || parent.canonicalize()? != parent {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "invalid tmux socket identity"));
    }
    // tmux can recreate a removed socket with SIGUSR1. Do not assume that a
    // stale inode means the former server is gone; inspect visible own-UID tasks.
    for entry in fs::read_dir("/proc")? {
        let entry = entry?;
        if entry.file_name().to_str().and_then(|s| s.parse::<u32>().ok()).is_none() { continue; }
        let path = entry.path();
        let owner = match fs::metadata(&path) {
            Ok(m) => m.uid(),
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            Err(e) => return Err(e),
        };
        if owner != unsafe { libc::geteuid() } { continue; }
        let executable = fs::read_link(path.join("exe")).ok();
        let cmd = match fs::File::open(path.join("cmdline")) {
            Ok(f) => { let mut bytes = Vec::new(); f.take(4096).read_to_end(&mut bytes)?; bytes },
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            Err(_) if app_process_executable(executable.as_deref()) => continue,
            Err(_) if tmux_executable(executable.as_deref()) =>
                return Err(io::Error::new(io::ErrorKind::WouldBlock, "a local tmux process is still present")),
            Err(_) => return Err(io::Error::new(io::ErrorKind::WouldBlock, "cannot verify same-UID process ownership; retry after stopping local tasks")),
        };
        let first = String::from_utf8_lossy(cmd.split(|b| *b == 0).next().unwrap_or_default());
        if first.starts_with("tmux:") || first == "tmux" ||
            Path::new(first.as_ref()).file_name().and_then(|v| v.to_str()) == Some("tmux") ||
            tmux_executable(executable.as_deref()) {
            return Err(io::Error::new(io::ErrorKind::WouldBlock, "a local tmux process is still present"));
        }
    }
    if !socket_refuses_connection(&socket)? {
        return Err(io::Error::new(io::ErrorKind::WouldBlock, "tmux socket is live or indeterminate"));
    }
    let current = fs::symlink_metadata(&socket)?;
    if !current.file_type().is_socket() || current.dev() != meta.dev() ||
        current.ino() != meta.ino() || current.uid() != meta.uid() || current.nlink() != 1 {
        return Err(io::Error::new(io::ErrorKind::WouldBlock, "tmux socket changed during recovery"));
    }
    fs::remove_file(socket)
}

fn socket_refuses_connection(path: &Path) -> io::Result<bool> {
    use std::os::fd::{FromRawFd, OwnedFd};
    use std::os::unix::ffi::OsStrExt;
    let bytes = path.as_os_str().as_bytes();
    let mut address: libc::sockaddr_un = unsafe { std::mem::zeroed() };
    if bytes.is_empty() || bytes.len() >= address.sun_path.len() || bytes.contains(&0) {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid tmux socket path"));
    }
    address.sun_family = libc::AF_UNIX as _;
    for (dst, src) in address.sun_path.iter_mut().zip(bytes) { *dst = *src as _; }
    let raw = unsafe { libc::socket(libc::AF_UNIX, libc::SOCK_STREAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC, 0) };
    if raw < 0 { return Err(io::Error::last_os_error()); }
    let fd = unsafe { OwnedFd::from_raw_fd(raw) };
    let rc = unsafe { libc::connect(fd.as_raw_fd(), &address as *const _ as *const libc::sockaddr,
        std::mem::size_of::<libc::sockaddr_un>() as libc::socklen_t) };
    if rc == 0 { return Ok(false); }
    let error = io::Error::last_os_error();
    if error.raw_os_error() == Some(libc::ECONNREFUSED) { Ok(true) }
    else if matches!(error.raw_os_error(), Some(libc::EAGAIN) | Some(libc::EINPROGRESS) | Some(libc::EALREADY)) { Ok(false) }
    else { Err(error) }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::DirBuilderExt;
    use std::sync::atomic::{AtomicU64, Ordering};
    static NEXT: AtomicU64 = AtomicU64::new(0);

    struct Fixture { base: PathBuf, record: PathBuf }
    impl Fixture {
        fn new() -> Self {
            let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos();
            let base = std::env::temp_dir().join(format!("agclio-seal-{}-{now}-{}", std::process::id(), NEXT.fetch_add(1, Ordering::Relaxed)));
            let base = {
                fs::DirBuilder::new().mode(0o700).create(&base).unwrap();
                base.canonicalize().unwrap()
            };
            let root = base.join("files/runtime-stdio");
            fs::DirBuilder::new().recursive(true).mode(0o700).create(&root).unwrap();
            let record = root.join("0123456789abcdef0123456789abcdef");
            fs::DirBuilder::new().mode(0o700).create(&record).unwrap();
            fs::write(record.join("environment-use"), b"fixture").unwrap();
            Self { base, record }
        }
    }
    impl Drop for Fixture { fn drop(&mut self) { let _ = fs::remove_dir_all(&self.base); } }

    #[test]
    fn shared_admission_lock_blocks_exclusive_restore_until_supervisor_exits() {
        let f = Fixture::new();
        let parent = f.base.join("no_backup");
        fs::create_dir(&parent).unwrap();
        let path = parent.join("linux-environment-admission-v1.lock");
        use std::os::unix::fs::PermissionsExt;
        fs::write(&path,b"").unwrap();
        fs::set_permissions(&path,fs::Permissions::from_mode(0o644)).unwrap();
        let shared = shared_admission_lock(&path).unwrap();
        let writer = OpenOptions::new().read(true).write(true).open(&path).unwrap();
        let mut request: libc::flock = unsafe { std::mem::zeroed() };
        request.l_type = libc::F_WRLCK as _;
        request.l_whence = libc::SEEK_SET as _;
        assert_eq!(unsafe { libc::fcntl(writer.as_raw_fd(), libc::F_OFD_SETLK, &request) }, -1);
        assert!(matches!(io::Error::last_os_error().raw_os_error(), Some(libc::EAGAIN) | Some(libc::EACCES)));
        drop(shared);
        assert_eq!(unsafe { libc::fcntl(writer.as_raw_fd(), libc::F_OFD_SETLK, &request) }, 0);
    }

    #[test]
    fn selected_environment_lease_blocks_maintenance_and_rejects_escape() {
        let f=Fixture::new();
        let root=f.base.join("no_backup/linux-environment-leases-v1");
        let dir=root.join("agclio-debian-test");
        fs::create_dir_all(&dir).unwrap();
        let path=dir.join("use.lock");
        fs::write(&path,b"").unwrap();
        let shared=environment_use_lock(&path,&root).unwrap();
        let writer=OpenOptions::new().read(true).write(true).open(&path).unwrap();
        let mut request:libc::flock=unsafe{std::mem::zeroed()};
        request.l_type=libc::F_WRLCK as _;
        request.l_whence=libc::SEEK_SET as _;
        assert_eq!(unsafe{libc::fcntl(writer.as_raw_fd(),libc::F_OFD_SETLK,&request)},-1);
        assert!(environment_use_lock(&path,&root.join("other")).is_err());
        drop(shared);
        assert_eq!(unsafe{libc::fcntl(writer.as_raw_fd(),libc::F_OFD_SETLK,&request)},0);
        assert!(environment_use_lock(&path,&root).is_err(),"an active maintenance writer must reject Git admission");
    }

    #[test]
    fn proc_executable_fallback_recognizes_android_and_tmux_binaries() {
        assert!(app_process_executable(Some(Path::new("/system/bin/app_process64"))));
        assert!(app_process_executable(Some(Path::new("/system/bin/app_process32"))));
        assert!(!app_process_executable(Some(Path::new("/data/local/tmp/agent"))));
        assert!(tmux_executable(Some(Path::new("/data/data/app/files/usr/bin/tmux"))));
        assert!(!tmux_executable(Some(Path::new("/system/bin/sh"))));
    }

    #[test]
    fn socket_probe_distinguishes_listener_and_stale_inode() {
        let f = Fixture::new();
        let socket = f.base.join("tmux.sock");
        let listener = std::os::unix::net::UnixListener::bind(&socket).unwrap();
        assert!(!socket_refuses_connection(&socket).unwrap());
        drop(listener);
        assert!(socket_refuses_connection(&socket).unwrap());
    }

    #[test]
    fn sealed_execution_cannot_be_claimed() {
        let f = Fixture::new();
        seal_unstarted(&f.record, "stdio-v1").unwrap();
        let original = fs::read(f.record.join("status.json")).unwrap();
        seal_unstarted(&f.record, "stdio-v1").unwrap();
        assert_eq!(fs::read(f.record.join("status.json")).unwrap(), original);
        let receipt = query(&f.record).unwrap();
        assert!(receipt.cleanup_confirmed && receipt.lease_inactive);
        assert!(receipt.phase == Phase::Cancelled && receipt.exit_code == Some(143));
        assert!(Registration::claim(&f.record, "stdio-v1").is_err());
    }

    #[test]
    fn failed_worker_with_reaped_descendants_has_cleanup_receipt() {
        let f = Fixture::new();
        seal_unstarted(&f.record, "stdio-v1").unwrap();
        confirm_owned_cleanup(&f.record, 125).unwrap();
        let receipt = query(&f.record).unwrap();
        assert!(receipt.cleanup_confirmed && receipt.lease_inactive);
        assert!(receipt.phase == Phase::Failed && receipt.exit_code == Some(125));
    }

    #[test]
    fn retirement_preserves_evidence_and_blocks_delayed_claims() {
        let f = Fixture::new();
        let lease = OpenOptions::new().read(true).write(true).create_new(true)
            .mode(0o600).open(f.record.join("lease")).unwrap();
        assert!(lock(&lease, libc::LOCK_EX).unwrap());
        assert!(retire_inactive(&f.record).is_err());
        drop(lease);
        fs::write(f.record.join("status.tmp"), b"partial evidence").unwrap();
        retire_inactive(&f.record).unwrap();
        assert_eq!(fs::read(f.record.join("status.tmp")).unwrap(), b"partial evidence");
        assert!(Registration::claim(&f.record, "stdio-v1").is_err());
        assert!(!f.record.join("status.json").exists());
    }

    #[test]
    fn seal_accepts_a_valid_app_private_parent_path_alias() {
        let f = Fixture::new();
        let alias = f.base.join("runtime-stdio-alias");
        std::os::unix::fs::symlink(f.record.parent().unwrap(), &alias).unwrap();
        let aliased_record = alias.join(f.record.file_name().unwrap());
        seal_unstarted(&aliased_record, "stdio-v1").unwrap();
        let receipt = query(&f.record).unwrap();
        assert!(receipt.cleanup_confirmed && receipt.lease_inactive);
    }

    #[test]
    fn seal_never_overwrites_active_or_partial_registration() {
        let f = Fixture::new();
        let lease = OpenOptions::new().read(true).write(true).create_new(true)
            .mode(0o600).open(f.record.join("lease")).unwrap();
        assert!(lock(&lease, libc::LOCK_EX).unwrap());
        assert!(seal_unstarted(&f.record, "stdio-v1").is_err());
        drop(lease);
        fs::write(f.record.join("status.tmp"), b"partial").unwrap();
        assert!(seal_unstarted(&f.record, "stdio-v1").is_err());
        assert!(!f.record.join("status.json").exists());
    }
}
