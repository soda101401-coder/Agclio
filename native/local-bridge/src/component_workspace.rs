//! App-owned component cache operations. Share the existing on-disk layout
//! and OS lock with the publisher until the remaining installer is migrated.
use std::{
    fs::{self, DirBuilder, File, OpenOptions},
    io,
    os::{fd::AsRawFd, unix::fs::{DirBuilderExt, OpenOptionsExt}},
    path::{Path, PathBuf},
};

fn known_tool(tool: &str) -> bool {
    matches!(tool, "node" | "go" | "rust" | "python" | "bun" | "java" | "git"
        | "codex-acp" | "rg" | "jq" | "fd" | "uv" | "cmake" | "ninja" | "gradle"
        | "android-build-tools" | "android-platform-36" | "android-platform-37-1"
        | "android-java-tools" | "android-ndk-28" | "agy" | "claude" | "codex" | "opencode")
}

fn ensure_dir(path: &Path) -> io::Result<()> {
    match DirBuilder::new().mode(0o700).create(path) {
        Ok(()) => (),
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => (),
        Err(e) => return Err(e),
    }
    if !fs::symlink_metadata(path)?.is_dir() {
        return Err(io::Error::other("invalid component workspace directory"));
    }
    Ok(())
}

struct Workspace {
    root: PathBuf,
    dir: PathBuf,
    tool: String,
    // Closing the descriptor also releases the interprocess flock.
    _lock: File,
}

impl Workspace {
    fn open(root: &Path, tool: &str) -> io::Result<Self> {
        if !root.is_absolute() || !known_tool(tool) {
            return Err(io::Error::other("invalid component workspace"));
        }
        ensure_dir(root)?;
        let parent = root.join(".tool-work");
        ensure_dir(&parent)?;
        let dir = parent.join(tool);
        ensure_dir(&dir)?;
        let lock = OpenOptions::new().read(true).write(true).create(true)
            .mode(0o600).custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC | libc::O_NONBLOCK)
            .open(dir.join("lock"))?;
        if !lock.metadata()?.is_file() {
            return Err(io::Error::other("invalid component workspace lock"));
        }
        // SAFETY: lock owns a valid descriptor for the duration of the call.
        if unsafe { libc::flock(lock.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
            return Err(io::Error::other(format!("component operation already running: {}", io::Error::last_os_error())));
        }
        Ok(Self { root: root.into(), dir, tool: tool.into(), _lock: lock })
    }

    fn clear(&self) -> io::Result<()> {
        remove_matching(&self.root, &format!(".stage-tool-{}--", self.tool))?;
        remove_matching(&self.dir, ".partial-")?;
        remove_matching(&self.dir, "archive-")
    }
}

fn remove_matching(dir: &Path, prefix: &str) -> io::Result<()> {
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        if !entry.file_name().to_string_lossy().starts_with(prefix) {
            continue;
        }
        // file_type does not follow links; remove_dir_all does not traverse symlinks.
        if entry.file_type()?.is_dir() {
            fs::remove_dir_all(entry.path())?;
        } else {
            fs::remove_file(entry.path())?;
        }
    }
    Ok(())
}

pub(crate) fn clear_cache(root: &Path, tool: &str) -> io::Result<()> {
    Workspace::open(root, tool)?.clear()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{os::unix::fs::symlink, sync::atomic::{AtomicU64, Ordering}};

    static NEXT: AtomicU64 = AtomicU64::new(0);
    struct Fixture(PathBuf);
    impl Fixture {
        fn new() -> Self {
            let path = std::env::temp_dir().join(format!("agclio-component-test-{}-{}", std::process::id(), NEXT.fetch_add(1, Ordering::Relaxed)));
            fs::create_dir(&path).unwrap();
            Self(path)
        }
    }
    impl Drop for Fixture {
        fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
    }

    #[test]
    fn clears_only_owned_cache_and_respects_existing_lock() {
        let fixture = Fixture::new();
        let root = &fixture.0;
        let workspace = Workspace::open(root, "node").unwrap();
        let cache = workspace.dir.join("archive-test");
        let partial = workspace.dir.join(".partial-test");
        let stage = root.join(".stage-tool-node--old");
        let other_stage = root.join(".stage-other-agent");
        let release = root.join("node");
        let other = root.join(".tool-work/go");
        for dir in [&stage, &other_stage, &release, &other] { fs::create_dir(dir).unwrap(); }
        for file in [&cache, &partial, &other.join("archive-test")] { fs::write(file, b"fixture").unwrap(); }
        assert!(clear_cache(root, "node").is_err());
        assert!(cache.is_file());
        drop(workspace);
        clear_cache(root, "node").unwrap();
        assert!(!cache.exists() && !partial.exists() && !stage.exists());
        assert!(other_stage.is_dir() && release.is_dir() && other.join("archive-test").is_file());
        assert!(root.join(".tool-work/node/lock").is_file());
    }

    #[test]
    fn rejects_redirected_workspace_and_removes_only_cache_symlink() {
        let fixture = Fixture::new();
        let root = &fixture.0;
        let outside = root.join("outside");
        fs::create_dir(&outside).unwrap();
        fs::write(outside.join("keep"), b"fixture").unwrap();
        symlink(&outside, root.join(".tool-work")).unwrap();
        assert!(clear_cache(root, "node").is_err());
        fs::remove_file(root.join(".tool-work")).unwrap();
        let workspace = Workspace::open(root, "node").unwrap();
        symlink(&outside, workspace.dir.join("archive-link")).unwrap();
        drop(workspace);
        clear_cache(root, "node").unwrap();
        assert!(outside.join("keep").is_file());
        assert!(clear_cache(root, "../outside").is_err());
    }
}
