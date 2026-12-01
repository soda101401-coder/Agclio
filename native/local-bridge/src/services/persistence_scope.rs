//! Lightweight persistence path resolver.
//! Shared host HOME is the default source of truth; explicit guest distro IDs are resolved
//! without blocking on cross-distro OFD locks, /proc scans, maintenance markers, or inode checks.
use super::SharedStoreState;
use axum::http::HeaderMap;
use std::{
    fs, io,
    path::{Path, PathBuf},
};

const HEADER: &str = "x-agclio-persistence-environment";

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, message)
}

fn distro(value: &str) -> bool {
    value.starts_with("agclio-")
        && value.len() <= 80
        && value
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
}

fn resolve_home(base: &Path, id: &str) -> io::Result<PathBuf> {
    let root = base.canonicalize()?;
    if id == "termux" {
        let candidate = root.join("home");
        return Ok(if candidate.is_dir() { candidate } else { root });
    }
    if !distro(id) {
        return Err(invalid("invalid persistence environment"));
    }
    let path = root.join("linux-runtimes").join(id).join("rootfs/root");
    if path.is_dir() {
        Ok(path)
    } else {
        Ok(root)
    }
}

pub(in crate::services) fn acquire_shared_project_use() -> io::Result<Option<fs::File>> {
    Ok(None)
}

pub(in crate::services) fn shared_project_admission_lock_path() -> io::Result<Option<PathBuf>> {
    Ok(None)
}

pub(in crate::services) fn with_memory_scope<T>(
    state: &SharedStoreState,
    headers: &HeaderMap,
    action: impl FnOnce(&SharedStoreState) -> io::Result<T>,
) -> io::Result<T> {
    with_scope(state, headers, false, action)
}

pub(in crate::services) fn with_scope<T>(
    state: &SharedStoreState,
    headers: &HeaderMap,
    _restore: bool,
    action: impl FnOnce(&SharedStoreState) -> io::Result<T>,
) -> io::Result<T> {
    let Some(id) = headers.get(HEADER).and_then(|v| v.to_str().ok()) else {
        return action(state);
    };
    let home = resolve_home(&state.home_dir, id)?;
    let scoped = SharedStoreState { home_dir: home };
    action(&scoped)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resolves_termux_and_distro_or_falls_back_to_host_home() {
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path().canonicalize().unwrap();
        let termux = root.join("home");
        fs::create_dir(&termux).unwrap();
        assert_eq!(resolve_home(&root, "termux").unwrap(), termux);

        let guest = root.join("linux-runtimes/agclio-test/rootfs/root");
        fs::create_dir_all(&guest).unwrap();
        assert_eq!(resolve_home(&root, "agclio-test").unwrap(), guest);
        assert_eq!(resolve_home(&root, "agclio-missing").unwrap(), root);
        assert!(resolve_home(&root, "../escape").is_err());
    }
}
