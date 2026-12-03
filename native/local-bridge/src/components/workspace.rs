use crate::components::{sources::ToolRelease, store::Store};
use sha2::{Digest, Sha256};
use std::{
    collections::HashSet,
    fs::{self, File},
    io,
    os::unix::{
        ffi::OsStrExt,
        fs::PermissionsExt,
        io::{AsRawFd, FromRawFd},
    },
    path::{Path, PathBuf},
};

/// Per-tool OS file lock surviving independent processes and released by the
/// kernel on crash/kill. Never sweeps generic `.stage-*` directories.
pub struct ToolWorkspace {
    pub root: PathBuf,
    pub name: String,
    pub dir: PathBuf,
    _lock: File,
}

impl ToolWorkspace {
    pub fn open(store: &Store, name: &str) -> io::Result<Self> {
        Self::open_inner(store, name, false)
    }

    /// Standalone component workers wait for the existing repository lock.
    /// The OS releases the lock when a cancelled worker exits.
    pub(super) fn open_wait(store: &Store, name: &str) -> io::Result<Self> {
        Self::open_inner(store, name, true)
    }

    pub(super) fn lock_deployment(store: &Store, name: &str, home: &Path) -> io::Result<File> {
        let home = home.canonicalize()?;
        let key = hex::encode(Sha256::digest(home.as_os_str().as_bytes()));
        let dir = Self::directory(store, name)?;
        Self::lock_file(&dir.join(format!("deploy-{key}.lock")), false)
    }

    pub(super) fn lock_termux_preparation(store: &Store, name: &str) -> io::Result<File> {
        Self::directory(store, name)?;
        Self::lock_file(&store.root.join(".tool-work/termux-glibc.lock"), true)
    }

    fn open_inner(store: &Store, name: &str, wait: bool) -> io::Result<Self> {
        let dir = Self::directory(store, name)?;
        let lock = Self::lock_file(&dir.join("lock"), wait)?;
        let ws = Self { root: store.root.clone(), name: name.to_owned(), dir, _lock: lock };
        ws.clean_interrupted()?;
        Ok(ws)
    }

    fn directory(store: &Store, name: &str) -> io::Result<PathBuf> {
        if !store.root.is_absolute() || !crate::components::known_tool(name) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid tool workspace",
            ));
        }
        fs::create_dir_all(&store.root)?;
        let _ = fs::set_permissions(&store.root, fs::Permissions::from_mode(0o700));
        let root_meta = fs::symlink_metadata(&store.root)?;
        if !root_meta.file_type().is_dir() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid component root",
            ));
        }

        let parent = store.root.join(".tool-work");
        let dir = parent.join(name);
        for path in [&parent, &dir] {
            match fs::create_dir(path) {
                Ok(()) => {
                    let _ = fs::set_permissions(path, fs::Permissions::from_mode(0o700));
                }
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
                Err(e) => return Err(e),
            }
            let meta = fs::symlink_metadata(path)?;
            if !meta.file_type().is_dir() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "invalid tool cache directory",
                ));
            }
        }

        Ok(dir)
    }

    fn lock_file(lock_path: &Path, wait: bool) -> io::Result<File> {
        let mut c_path = lock_path.as_os_str().as_bytes().to_vec();
        c_path.push(0);
        let fd = unsafe {
            libc::open(
                c_path.as_ptr() as *const libc::c_char,
                libc::O_CREAT | libc::O_RDWR | libc::O_NOFOLLOW | libc::O_CLOEXEC,
                0o600,
            )
        };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        let file = unsafe { File::from_raw_fd(fd) };
        let flags = libc::LOCK_EX | if wait { 0 } else { libc::LOCK_NB };
        loop {
            if unsafe { libc::flock(file.as_raw_fd(), flags) } == 0 {
                break;
            }
            let err = io::Error::last_os_error();
            if err.kind() == io::ErrorKind::Interrupted { continue; }
            if err.kind() == io::ErrorKind::WouldBlock {
                return Err(io::Error::new(
                    io::ErrorKind::WouldBlock,
                    format!("component operation already running: {err}"),
                ));
            }
            return Err(err);
        }

        Ok(file)
    }

    pub fn stage_prefix(&self) -> String {
        format!(".stage-tool-{}--", self.name)
    }

    pub fn create_stage_dir(&self) -> io::Result<PathBuf> {
        let base = format!(
            "{}{}-{}",
            self.stage_prefix(),
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0)
        );
        for attempt in 0..32u32 {
            let candidate = if attempt == 0 {
                self.root.join(&base)
            } else {
                self.root.join(format!("{base}-{attempt}"))
            };
            match fs::create_dir(&candidate) {
                Ok(()) => {
                    let _ = fs::set_permissions(&candidate, fs::Permissions::from_mode(0o700));
                    return Ok(candidate);
                }
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(e) => return Err(e),
            }
        }
        Err(io::Error::new(
            io::ErrorKind::AlreadyExists,
            "failed to allocate staging directory",
        ))
    }

    pub fn clean_interrupted(&self) -> io::Result<()> {
        let stage_prefix = self.stage_prefix();
        for (dir, prefix) in [
            (self.root.as_path(), stage_prefix.as_str()),
            (self.dir.as_path(), ".partial-"),
        ] {
            for entry in fs::read_dir(dir)? {
                let entry = entry?;
                let name = entry.file_name();
                if name.to_string_lossy().starts_with(prefix) {
                    let path = entry.path();
                    let meta = fs::symlink_metadata(&path)?;
                    if meta.file_type().is_dir() {
                        fs::remove_dir_all(&path)?;
                    } else {
                        fs::remove_file(&path)?;
                    }
                }
            }
        }
        Ok(())
    }

    pub fn keep_archives(&self, releases: &[ToolRelease]) -> io::Result<()> {
        let keep: HashSet<String> = releases
            .iter()
            .map(|r| format!("archive-{}", archive_digest(&r.sha)))
            .collect();
        for entry in fs::read_dir(&self.dir)? {
            let entry = entry?;
            let name = entry.file_name().to_string_lossy().into_owned();
            if name.starts_with("archive-") && !keep.contains(&name) {
                let path = entry.path();
                let meta = fs::symlink_metadata(&path)?;
                if meta.file_type().is_dir() {
                    fs::remove_dir_all(&path)?;
                } else {
                    fs::remove_file(&path)?;
                }
            }
        }
        Ok(())
    }

    pub fn clear_archives(&self) -> io::Result<()> {
        self.keep_archives(&[])
    }
}

pub fn archive_digest(value: &str) -> &str {
    value
        .strip_prefix("sha512:")
        .or_else(|| value.strip_prefix("sha1:"))
        .unwrap_or(value)
}

#[cfg(test)]
mod deployment_tests {
    use super::*;

    #[test]
    fn deployment_admission_is_scoped_to_the_same_tool_and_canonical_home() {
        let root = tempfile::tempdir().unwrap();
        let store = Store::new(root.path().join("store"));
        let home = root.path().join("termux");
        let guest = root.path().join("guest");
        let alias = root.path().join("alias");
        fs::create_dir(&home).unwrap();
        fs::create_dir(&guest).unwrap();
        std::os::unix::fs::symlink(&home, &alias).unwrap();

        let owner = ToolWorkspace::lock_deployment(&store, "agy", &home).unwrap();
        let blocked = ToolWorkspace::lock_deployment(&store, "agy", &alias).unwrap_err();
        assert_eq!(blocked.kind(), io::ErrorKind::WouldBlock);
        let _guest = ToolWorkspace::lock_deployment(&store, "agy", &guest).unwrap();
        let _other = ToolWorkspace::lock_deployment(&store, "opencode", &home).unwrap();

        drop(owner);
        assert!(ToolWorkspace::lock_deployment(&store, "agy", &alias).is_ok());
    }
}
