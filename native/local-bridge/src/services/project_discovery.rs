//! On-demand project candidates and associations derived from real file receipts.
//! Directory organization is metadata only; it never changes cwd or grants access.
use super::*;
use crate::services::workspace_policy::WORK_FOLDERS;

#[derive(Default, Deserialize)]
pub(crate) struct ProjectDiscoveryQuery {
    #[serde(default)]
    pub(super) discover: bool,
    pub(super) q: Option<String>,
    pub(super) limit: Option<usize>,
}
impl ProjectDiscoveryQuery {
    pub(super) fn requested(&self) -> bool {
        self.discover || self.q.is_some()
    }
}

impl ProjectsState {
    pub(super) fn discover(&self, query: &ProjectDiscoveryQuery) -> io::Result<Vec<ProjectSummary>> {
        let mut rows = self.list()?;
        // Categories organize shared storage; they are not named projects unless
        // explicitly registered. Their actual children are the project entries.
        let root = self.projects_dir.canonicalize().unwrap_or_else(|_| self.projects_dir.clone());
        rows.retain(|row| row.is_custom || !WORK_FOLDERS.iter().any(|category| {
            self.host_path(&row.path) == root.join(category)
        }));
        let mut seen = HashSet::new();
        rows.retain(|row| seen.insert(self.host_path(&row.path).canonicalize()
            .map(|p| self.project_identity(&p.to_string_lossy()))
            .unwrap_or_else(|_| self.project_identity(&row.path))));
        // The category names are existing organization defaults, not a restriction:
        // ordinary projects and explicit custom directories remain in the same result.
        for category in WORK_FOLDERS {
            let folder = self.projects_dir.join(category);
            // Categories are physical application folders, not links to unrelated storage.
            if fs::symlink_metadata(&folder).is_ok_and(|meta| !meta.is_dir()) { continue; }
            let entries = match fs::read_dir(&folder) {
                Ok(rows) => rows,
                Err(err) if matches!(err.kind(), io::ErrorKind::NotFound | io::ErrorKind::NotADirectory) => continue,
                Err(err) => return Err(err),
            };
            for entry in entries {
                let entry = entry?;
                if !entry.file_type()?.is_dir() || entry.file_name().to_string_lossy().starts_with('.') {
                    continue;
                }
                let dir = entry.path();
                let path = dir.to_string_lossy().into_owned();
                let identity = self.project_identity(&dir.canonicalize()?.to_string_lossy());
                if seen.insert(identity) {
                    rows.push(ProjectSummary {
                        name: entry.file_name().to_string_lossy().into_owned(), path, is_custom: false,
                    });
                }
            }
        }
        let needle = query.q.as_deref().unwrap_or("").trim().to_lowercase();
        let rank = |row: &ProjectSummary| {
            let name = row.name.to_lowercase();
            let path = row.path.to_lowercase();
            if needle.is_empty() || name == needle || path == needle { 0 }
            else if name.starts_with(&needle) { 1 }
            else if name.contains(&needle) { 2 }
            else if path.contains(&needle) { 3 }
            else { 4 }
        };
        rows.retain(|row| rank(row) < 4);
        rows.sort_by_key(|row| (rank(row), row.name.to_lowercase(), row.path.clone()));
        // An unfiltered workspace-management read needs the entire registry.
        // Model search and explicitly bounded requests retain their existing limit.
        if let Some(limit) = query.limit.or_else(|| query.q.as_ref().map(|_| 100)) {
            rows.truncate(limit.clamp(1, 500));
        }
        Ok(rows)
    }

    /// A receipt represents a real existing file, not a guessed title or generic cwd.
    /// Resolve the deepest registered project or the actual named folder under the shared
    /// work root. This reads only the existing custom registry and these actual paths.
    pub(crate) fn projects_for_file_receipts<'a>(
        &self, paths: impl IntoIterator<Item = &'a str>,
    ) -> Vec<String> {
        let root = self.projects_dir.canonicalize().ok();
        let custom = self.load_custom().unwrap_or_default().into_iter().filter_map(|entry| {
            let dir = self.host_path(&entry.path).canonicalize().ok()?;
            dir.is_dir().then_some(dir)
        }).collect::<Vec<_>>();
        let mut refs = std::collections::BTreeSet::new();
        for raw in paths {
            let path = Path::new(raw.trim_start_matches("file://"));
            if raw.contains('\0') || !path.is_absolute() || path.components()
                .any(|part| matches!(part, Component::ParentDir)) { continue; }
            let Ok(file) = self.host_path(raw).canonicalize() else { continue; };
            if !file.is_file() { continue; }
            let mut chosen = root.as_ref().and_then(|root| {
                let relative = file.strip_prefix(root).ok()?;
                let mut parts = relative.components();
                let first = parts.next()?.as_os_str();
                let mut project = root.join(first);
                if WORK_FOLDERS.iter().any(|category| first == OsStr::new(category)) {
                    let second = parts.next()?.as_os_str();
                    project.push(second);
                }
                // A file directly at the root/category is not a named project.
                (parts.next().is_some() && project.is_dir()).then_some(project)
            });
            for dir in &custom {
                if root.as_ref() == Some(dir) || root.as_ref().is_some_and(|r|
                    WORK_FOLDERS.iter().any(|c| r.join(c) == *dir)) { continue; }
                if file.starts_with(dir) && chosen.as_ref().is_none_or(|prior|
                    dir.components().count() > prior.components().count()) {
                    chosen = Some(dir.clone());
                }
            }
            if let Some(project) = chosen {
                refs.insert(self.project_identity(&project.to_string_lossy()));
            }
        }
        refs.into_iter().collect()
    }
}


#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn workspace_picker_discovery_returns_all_real_projects_and_preserves_alias() {
        let home = tempfile::tempdir().unwrap();
        let projects = home.path().join("projects");
        for i in 0..510 {
            fs::create_dir_all(projects.join(format!("Development/repo-{i:03}"))).unwrap();
        }
        let aliased = projects.join("Development/repo-000");
        let state = ProjectsState { home_dir: home.path().to_owned(), projects_dir: projects.clone() };
        state.save_custom(&[ProjectSummary {
            name: "My repo".into(), path: aliased.display().to_string(), is_custom: true,
        }]).unwrap();
        let rows = state.discover(&ProjectDiscoveryQuery { discover: true, ..Default::default() }).unwrap();
        assert_eq!(rows.len(), 510);
        assert_eq!(rows.iter().filter(|row| row.path == aliased.display().to_string()).count(), 1);
        assert!(rows.iter().any(|row| row.name == "My repo" && row.is_custom));
        let searched = state.discover(&ProjectDiscoveryQuery {
            q: Some("repo".into()), ..Default::default()
        }).unwrap();
        assert_eq!(searched.len(), 100, "model search stays bounded");
    }

    #[test]
    fn actual_files_identify_named_projects_without_binding_cwd() {
        let home = tempfile::tempdir().unwrap();
        let projects = home.path().join("projects");
        let alpha = projects.join("Development/Alpha");
        let report = projects.join("Documents/Report");
        let existing = projects.join("Legacy");
        let custom = home.path().join("Custom/Project");
        for dir in [&alpha, &report, &existing, &custom] { fs::create_dir_all(dir).unwrap(); }
        let files = [alpha.join("code.rs"), report.join("notes.md"), existing.join("a"), custom.join("file.txt")];
        for file in &files { fs::write(file, b"confirmed fixture").unwrap(); }
        let loose = projects.join("Documents/loose.md");
        fs::write(&loose,b"not a named project").unwrap();
        let root_file = projects.join("root.txt");
        fs::write(&root_file,b"not a named project").unwrap();
        let state = ProjectsState { home_dir: home.path().to_owned(), projects_dir: projects.clone() };
        state.save_custom(&[ProjectSummary {name:"custom".into(),path:custom.display().to_string(),is_custom:true}]).unwrap();
        let missing = projects.join("Development/Unknown/missing");
        let raw = files.iter().chain([&loose,&root_file,&missing]).map(|p| p.to_str().unwrap());
        let actual = state.projects_for_file_receipts(raw);
        let mut expected = [&alpha,&report,&existing,&custom].map(|p| p.display().to_string()).to_vec();
        expected.sort();
        assert_eq!(actual, expected);
        assert!(state.projects_for_file_receipts(["relative/file","/unknown/file"]).is_empty());
        assert!(!missing.exists());
    }
}
