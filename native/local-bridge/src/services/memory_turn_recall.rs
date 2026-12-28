//! Scope-bound local send-time memory recall using the existing storage service.
use super::*;

/// Same scoped lexical recall as /api/memory/context, without transport or
/// Android's duplicate round trip. Shared HOME is supplied by the APP host.
pub(crate) fn recall_scoped_memory_text(
    home: &Path, profile: &str, namespace: &str, project: &str, message: &str, limit: u64,
) -> Option<String> {
    let state = SharedStoreState {
        home_dir: home.to_owned(),
        memory_namespace: sanitize_memory_namespace(Some(namespace)),
    };
    let mut headers = axum::http::HeaderMap::new();
    headers.insert("x-agclio-persistence-environment", format!("shared:{profile}").parse().ok()?);
    let body = json!({"recall_only": true, "project": project, "message": message, "limit": limit.min(3)});
    let value = persistence_scope::with_scope(&state, &headers, |state|
        legacy_persistence::locked(state, || legacy_persistence::memory_write(state, "context", &body))
    ).ok()?;
    let text = value.get("text")?.as_str()?.trim();
    (!text.is_empty()).then(|| text.to_owned())
}


#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn native_recall_uses_shared_profile_namespace_project_and_limit() {
        let root = tempfile::tempdir().unwrap();
        let project = root.path().join("project");
        std::fs::create_dir(&project).unwrap();
        for (profile, ns, content) in [
            ("one","default","owner-pinned"), ("one","dot","dot-pinned"), ("two","default","foreign-pinned"),
        ] {
            let base = SharedStoreState { home_dir: root.path().to_owned(), memory_namespace: sanitize_memory_namespace(Some(ns)) };
            let mut headers = axum::http::HeaderMap::new();
            headers.insert("x-agclio-persistence-environment", format!("shared:{profile}").parse().unwrap());
            persistence_scope::with_scope(&base, &headers, |state| {
                legacy_persistence::locked(state, || {
                    legacy_persistence::memory_write(state, "save", &json!({"file":"rule","scope":"global","mode":"always",
                        "description":"规则","text": content}))?;
                    legacy_persistence::memory_write(state, "save", &json!({"file":"compile","scope":"project","project":project,
                        "mode":"passive","description":"编译版本","text":"匹配的项目规则"}))?;
                    Ok(())
                })
            }).unwrap();
        }
        let project = project.to_str().unwrap();
        let owner = recall_scoped_memory_text(root.path(),"one","default",project,"编译版本",3).unwrap();
        assert!(owner.contains("owner-pinned") && owner.contains("匹配的项目规则"));
        assert!(!owner.contains("dot-pinned") && !owner.contains("foreign-pinned"));
        let zero = recall_scoped_memory_text(root.path(),"one","default",project,"编译版本",0).unwrap();
        assert!(!zero.contains("匹配的项目规则") && zero.contains("owner-pinned"));
        let dot = recall_scoped_memory_text(root.path(),"one","dot","","编译版本",3).unwrap();
        assert!(dot.contains("dot-pinned") && !dot.contains("匹配的项目规则") && !dot.contains("owner-pinned"));
        assert!(recall_scoped_memory_text(root.path(),"../escape","default",project,"编译版本",3).is_none());
    }
}
