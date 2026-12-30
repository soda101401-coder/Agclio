//! Android's shared user work root is a cwd default, never a capability boundary.
use serde_json::{Value, json};
use std::{fs, io, path::Path};

pub(crate) const GUEST_PROJECTS: &str = "/opt/agclio/projects";
pub(crate) const WORK_FOLDERS: [&str; 3] = ["Development", "Documents", "Video"];

/// Seed only missing categories. Existing files/projects are never moved,
/// and a collision/non-writable category must not stop an Agent from working.
pub(crate) fn seed_work_folders(root: &Path) {
    for folder in WORK_FOLDERS {
        if let Err(error) = fs::create_dir(root.join(folder)) {
            if error.kind() != io::ErrorKind::AlreadyExists {
                eprintln!("Could not initialize user work folder {folder}: {error}");
            }
        }
    }
}

pub(crate) fn local_work_root(android_projects: Option<&Path>, runtime_id: Option<&str>) -> Option<String> {
    let host_projects = android_projects?;
    let runtime = runtime_id?;
    if runtime.starts_with("app:linux:") {
        Some(GUEST_PROJECTS.into())
    } else if matches!(runtime, "app:android" | "app:termux") {
        Some(host_projects.to_string_lossy().into_owned())
    } else { None }
}

fn cloud(params: &Value) -> bool {
    params["cloud"] == true || params["isCloud"] == true ||
        params.get("cloudProjectId").is_some_and(|v| !v.is_null())
}

pub(crate) fn default_create_cwd(android_projects: Option<&Path>, runtime_id: Option<&str>, params: &mut Value) {
    if cloud(params) || ["cwd", "directory", "workspaceUri"].iter().any(|name|
        params[*name].as_str().is_some_and(|v| !v.trim().is_empty())) ||
        params["workspaceUris"].as_array().is_some_and(|v| !v.is_empty()) {
        return;
    }
    if let (Some(root), Some(obj)) = (local_work_root(android_projects, runtime_id), params.as_object_mut()) {
        obj.insert("cwd".into(), json!(root));
    }
}

pub(crate) fn work_layout_hint(root: &str) -> String {
    format!("Use {root} for user work. Before creating a named project, inspect existing folders in Development, Documents or Video using your native file tools; reuse the real matching project (verify Git identity for code, existing files for documents, supplied planId/assetId for video). Create a meaningful new subfolder only if none fits. Read applicable project AGENTS.md or native project instructions before editing. Existing and user-specified paths take precedence; the starting directory does not limit native-authorized file access.")
}

pub(crate) fn composer_hint(android_projects: Option<&Path>, runtime_id: Option<&str>, native_ext: &Value) -> Option<String> {
    if cloud(native_ext) { return None; }
    local_work_root(android_projects, runtime_id).map(|root| work_layout_hint(&root))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_new_local_defaults_use_shared_root() {
        let host = Path::new("/app/files/home/projects");
        for (runtime, original, expected) in [
            (Some("app:linux:debian"), json!({}), json!({"cwd":GUEST_PROJECTS})),
            (Some("app:android"), json!({}), json!({"cwd":host})),
            (Some("app:linux:debian"), json!({"cwd":"/existing"}), json!({"cwd":"/existing"})),
            (Some("app:linux:debian"), json!({"workspaceUri":"file:///existing"}), json!({"workspaceUri":"file:///existing"})),
            (Some("app:linux:debian"), json!({"cloud":true,"cloudProjectId":"cloud"}), json!({"cloud":true,"cloudProjectId":"cloud"})),
            (Some("remote"), json!({}), json!({})),
            (None, json!({}), json!({})),
        ] {
            let mut actual = original;
            default_create_cwd(Some(host), runtime, &mut actual);
            assert_eq!(actual, expected);
        }
        let mut remote = json!({});
        default_create_cwd(None, Some("app:linux:debian"), &mut remote);
        assert_eq!(remote, json!({}));
        assert!(composer_hint(Some(host), Some("app:linux:debian"), &json!({"cloud":true})).is_none());
        let hint = composer_hint(Some(host), Some("app:linux:debian"), &json!({})).unwrap();
        assert!(hint.contains(GUEST_PROJECTS) && hint.contains("user-specified paths take precedence"));
        assert!(hint.contains("Read applicable project AGENTS.md"));
    }

    #[test]
    fn category_creation_is_idempotent_and_preserves_existing_projects() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join("existing"), "keep").unwrap();
        fs::create_dir(dir.path().join("Documents")).unwrap();
        fs::write(dir.path().join("Documents/report"), "existing report").unwrap();
        fs::write(dir.path().join("Video"), "user file").unwrap();
        seed_work_folders(dir.path());
        seed_work_folders(dir.path());
        assert!(dir.path().join("Development").is_dir());
        assert_eq!(fs::read_to_string(dir.path().join("Documents/report")).unwrap(), "existing report");
        assert_eq!(fs::read_to_string(dir.path().join("Video")).unwrap(), "user file");
        assert_eq!(fs::read_to_string(dir.path().join("existing")).unwrap(), "keep");
    }
}
