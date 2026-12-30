//! A workspace identity is not an I/O path and never grants filesystem access.
use std::{path::{Component, Path, PathBuf}, sync::OnceLock};

use crate::services::workspace_policy::GUEST_PROJECTS;

pub(super) struct SharedWorkspace {
    host: PathBuf,
    aliases: Vec<PathBuf>,
}
impl SharedWorkspace {
    pub(super) fn new(host: &Path) -> Self {
        let canonical = host.canonicalize().unwrap_or_else(|_| host.to_owned());
        let mut aliases = vec![host.to_owned(), canonical.clone()];
        // Android's actual /data/data alias is verified against this installation,
        // never inferred from another package or a generic /data/user prefix.
        if let Ok(rel) = canonical.strip_prefix("/data/user/0") {
            let alias = Path::new("/data/data").join(rel);
            if alias.canonicalize().ok().as_ref() == Some(&canonical) { aliases.push(alias); }
        }
        Self { host: canonical, aliases }
    }
    fn relative<'a>(&self, raw: &'a str) -> Option<&'a Path> {
        let path = Path::new(raw.strip_prefix("file://").unwrap_or(raw));
        if !path.is_absolute() || path.components().any(|c| matches!(c, Component::ParentDir)) || raw.contains('\0') { return None; }
        path.strip_prefix(GUEST_PROJECTS).ok().or_else(|| self.aliases.iter().find_map(|r| path.strip_prefix(r).ok()))
    }
    pub(super) fn identity(&self, raw: &str) -> Option<PathBuf> {
        Some(Path::new(GUEST_PROJECTS).join(self.relative(raw)?))
    }
    pub(super) fn host_path(&self, raw: &str) -> Option<PathBuf> {
        Some(self.host.join(self.relative(raw)?))
    }
    fn uri(&self, raw: &str) -> String {
        self.identity(raw).map(|p| format!("file://{}", p.to_string_lossy())).unwrap_or_else(|| raw.to_owned())
    }
}

/// Only the verified local Android host has this shared project mount. Remote
/// Bridge paths and guest-private paths remain exactly as their owner reported.
pub(super) fn android_shared_workspace() -> Option<&'static SharedWorkspace> {
    static LOCAL: OnceLock<SharedWorkspace> = OnceLock::new();
    crate::bootstrap::android().map(|android| LOCAL.get_or_init(|| SharedWorkspace::new(&android.projects_dir())))
}
pub(crate) fn canonical_workspace_uri(raw: &str) -> String {
    android_shared_workspace().map(|workspace| workspace.uri(raw)).unwrap_or_else(|| raw.to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn shared_identity_joins_native_and_host_aliases_but_never_private_paths() {
        let host = tempfile::tempdir().unwrap();
        let map = SharedWorkspace::new(host.path());
        let physical = host.path().join("Project/sub");
        assert_eq!(map.uri(&format!("file://{}", physical.display())), "file:///opt/agclio/projects/Project/sub");
        assert_eq!(map.uri("/opt/agclio/projects/Project/sub/"), "file:///opt/agclio/projects/Project/sub");
        assert_eq!(map.host_path("file:///opt/agclio/projects/Project/sub").unwrap(), physical);
        for raw in ["/root/private", "/data/user/0/other/files/home/projects/Project", "/opt/agclio/projects-other/a", "/opt/agclio/projects/../other"] {
            assert_eq!(map.uri(raw), raw);
            assert!(map.host_path(raw).is_none());
        }
    }
}
