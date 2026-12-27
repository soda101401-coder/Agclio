//! Lightweight persistence path resolver.
//! Shared host HOME is the default source of truth; explicit guest distro IDs are resolved
//! without blocking on cross-distro OFD locks, /proc scans, maintenance markers, or inode checks.
use super::SharedStoreState;
use axum::http::HeaderMap;
use std::{
    io,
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

pub(crate) fn shared_profile(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 48
        && matches!(value.as_bytes()[0], b'a'..=b'z' | b'0'..=b'9')
        && value
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_' || b == b'-')
}

fn resolve_home(base: &Path, id: &str) -> io::Result<PathBuf> {
    let root = base.canonicalize()?;
    if let Some(profile) = id.strip_prefix("shared:") {
        if !shared_profile(profile) {
            return Err(invalid("invalid shared memory profile"));
        }
        let path = root.join("agent-data").join("profiles").join(profile).join("memory");
        std::fs::create_dir_all(&path)?;
        return Ok(path);
    }
    if id == "termux" {
        let candidate = root.join("home");
        return if candidate.is_dir() { Ok(candidate) } else {
            Err(io::Error::new(io::ErrorKind::NotFound, "Termux HOME not installed"))
        };
    }
    if !distro(id) {
        return Err(invalid("invalid persistence environment"));
    }
    let path = root.join("linux-runtimes").join(id).join("rootfs/root");
    if path.is_dir() {
        Ok(path)
    } else {
        Err(io::Error::new(io::ErrorKind::NotFound, "Requested Linux HOME not installed"))
    }
}

pub(in crate::services) fn with_scope<T>(
    state: &SharedStoreState,
    headers: &HeaderMap,
    action: impl FnOnce(&SharedStoreState) -> io::Result<T>,
) -> io::Result<T> {
    let header_ns = super::sanitize_memory_namespace(
        headers.get(super::MEMORY_NAMESPACE_HEADER).and_then(|v| v.to_str().ok()),
    );
    let ns = header_ns.or_else(|| state.memory_namespace.clone());
    let Some(id) = headers.get(HEADER).and_then(|v| v.to_str().ok()) else {
        if crate::bootstrap::runtime_core().is_some() {
            let home = resolve_home(&state.home_dir, "shared:default")?;
            let scoped = SharedStoreState {
                home_dir: home,
                memory_namespace: ns,
            };
            return action(&scoped);
        }
        if ns == state.memory_namespace {
            return action(state);
        }
        let scoped = SharedStoreState {
            home_dir: state.home_dir.clone(),
            memory_namespace: ns,
        };
        return action(&scoped);
    };
    let home = resolve_home(&state.home_dir, id)?;
    let scoped = SharedStoreState { home_dir: home, memory_namespace: ns };
    action(&scoped)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn resolves_only_the_requested_installed_environment() {
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path().canonicalize().unwrap();
        let termux = root.join("home");
        fs::create_dir(&termux).unwrap();
        assert_eq!(resolve_home(&root, "termux").unwrap(), termux);

        let guest = root.join("linux-runtimes/agclio-test/rootfs/root");
        fs::create_dir_all(&guest).unwrap();
        assert_eq!(resolve_home(&root, "agclio-test").unwrap(), guest);
        assert_eq!(resolve_home(&root, "agclio-missing").unwrap_err().kind(), io::ErrorKind::NotFound);
        assert!(resolve_home(&root, "../escape").is_err());
    }

    #[test]
    fn resolves_shared_profile_memory_and_rejects_traversal() {
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path().canonicalize().unwrap();
        let shared = resolve_home(&root, "shared:default").unwrap();
        assert_eq!(shared, root.join("agent-data/profiles/default/memory"));
        assert!(shared.is_dir());

        let custom = resolve_home(&root, "shared:work_1-a").unwrap();
        assert_eq!(custom, root.join("agent-data/profiles/work_1-a/memory"));
        assert!(custom.is_dir());

        assert!(resolve_home(&root, "shared:").is_err());
        assert!(resolve_home(&root, "shared:../escape").is_err());
        assert!(resolve_home(&root, "shared:UPPER").is_err());
    }
}
