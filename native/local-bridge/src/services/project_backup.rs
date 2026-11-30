//! Native project backup orchestration. Git, tar and Info-ZIP retain their
//! native formats; project selection, staging, manifest and publication belong
//! to Rust. No Python source interpolation or second archive format.
use super::fs_actions::{open_directory, rename_entry, Stage};
use super::fs_stream::open_regular;
use serde::Deserialize;
use serde_json::json;
use std::{
    collections::BTreeMap, env, ffi::{CString, OsStr}, fs::{self, File},
    io::{self, Write}, os::{fd::AsRawFd, unix::ffi::OsStrExt},
    path::{Component, Path, PathBuf}, process::{Command, Stdio},
};

const MANIFEST: &str = "antigem_project_manifest.json";
const EXCLUDES: &[&str] = &["node_modules", ".venv", "venv", "__pycache__", ".next",
    ".turbo", ".gradle", "target", "build", ".cache", "*.sock", "*.pyc", "*.log"];

fn invalid(message: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, message.into())
}
fn checked(status: std::process::ExitStatus, tool: &str) -> io::Result<()> {
    if status.success() { Ok(()) } else { Err(io::Error::other(format!("{tool} failed: {status}"))) }
}
fn stage_path(stage: &Stage) -> io::Result<PathBuf> {
    fs::read_link(format!("/proc/self/fd/{}", stage.dir.as_raw_fd()))
}

fn select(home: &Path, raw: &[String]) -> io::Result<Vec<(PathBuf, PathBuf)>> {
    let home = home.canonicalize()?;
    let mut selected = BTreeMap::new();
    for raw in raw {
        let text = raw.trim();
        if text.is_empty() { continue; }
        let path = if text == "~" { home.clone() }
            else if let Some(rest) = text.strip_prefix("~/") { home.join(rest) }
            else if Path::new(text).is_absolute() { PathBuf::from(text) }
            else { env::current_dir()?.join(text) };
        let canonical = path.canonicalize()?;
        if home.starts_with(&canonical) || !canonical.is_dir() {
            return Err(invalid(format!("Not a specific project directory: {}", path.display())));
        }
        // Keep the legacy original path spelling for restore; use the actual
        // filesystem identity for deduplication and ancestor detection.
        selected.entry(canonical).or_insert(path);
    }
    if selected.is_empty() { return Err(invalid("No valid project directories selected")); }
    let mut paths: Vec<_> = selected.into_iter().collect();
    paths.sort_by(|a,b| a.0.components().count().cmp(&b.0.components().count()).then(a.0.cmp(&b.0)));
    Ok(paths)
}

// A Git index path is relative and may be a symlink only at its leaf.
// Missing tracked files are legitimate working-tree deletions.
fn existing_member(root: &Path, path: &Path) -> io::Result<bool> {
    let mut current = root.to_owned();
    let mut components = path.components().peekable();
    if components.peek().is_none() { return Err(invalid("Empty Git path")); }
    while let Some(component) = components.next() {
        let Component::Normal(name) = component else { return Err(invalid("Unsafe Git path")); };
        current.push(name);
        match fs::symlink_metadata(&current) {
            Ok(meta) if components.peek().is_none() => return Ok(meta.is_file() || meta.is_dir() || meta.file_type().is_symlink()),
            Ok(meta) if meta.is_dir() && !meta.file_type().is_symlink() => {},
            Ok(_) => return Err(invalid(format!("Unsafe Git path ancestor: {}", current.display()))),
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(false),
            Err(e) => return Err(e),
        }
    }
    Ok(false)
}

fn git_members(root: &Path) -> io::Result<Vec<u8>> {
    let output = Command::new("git").current_dir(root)
        .env_remove("GIT_DIR").env_remove("GIT_WORK_TREE").env_remove("GIT_INDEX_FILE")
        .env_remove("GIT_COMMON_DIR").env_remove("GIT_OBJECT_DIRECTORY").env_remove("GIT_ALTERNATE_OBJECT_DIRECTORIES")
        .args(["ls-files", "--cached", "--others", "--exclude-standard", "-z"])
        .output()?;
    if !output.status.success() {
        return Err(io::Error::other(format!("git ls-files failed: {}", String::from_utf8_lossy(&output.stderr))));
    }
    let mut list = Vec::new();
    let mut seen = std::collections::HashSet::new();
    for raw in output.stdout.split(|b| *b == 0).filter(|p| !p.is_empty())
        .chain([b".git/config".as_slice(), b".git/HEAD", b".git/description", b".git/refs"])
    {
        if seen.insert(raw) && existing_member(root, Path::new(OsStr::from_bytes(raw)))? {
            list.extend_from_slice(raw);
            list.push(0);
        }
    }
    Ok(list)
}

fn copy_project(source: &Path, target: &Path, mode: &str) -> io::Result<()> {
    fs::create_dir_all(target)?;
    let git = mode == "git" && fs::symlink_metadata(source.join(".git")).is_ok_and(|m| m.is_dir());
    let members = if git { Some(git_members(source)?) } else { None };
    if members.as_ref().is_some_and(Vec::is_empty) { return Ok(()); }
    let mut create = Command::new("tar");
    create.current_dir(source).args(["-cf", "-"]).stdout(Stdio::piped());
    if members.is_some() {
        create.args(["--null", "-T", "-"]).stdin(Stdio::piped());
    } else {
        if mode == "git" {
            for pattern in EXCLUDES { create.arg(format!("--exclude={pattern}")); }
        }
        create.arg(".").stdin(Stdio::null());
    }
    let mut producer = create.spawn()?;
    let pipe = producer.stdout.take().ok_or_else(|| io::Error::other("Missing tar pipe"))?;
    let mut consumer = match Command::new("tar").current_dir(target)
        .args(["-xpf", "-"]).stdin(Stdio::from(pipe)).spawn()
    {
        Ok(child) => child,
        Err(e) => { let _ = producer.kill(); let _ = producer.wait(); return Err(e); }
    };
    let sent = if let Some(list) = members {
        producer.stdin.take().ok_or_else(|| io::Error::other("Missing tar input"))
            .and_then(|mut input| input.write_all(&list))
    } else { Ok(()) };
    let producer_status = producer.wait();
    let consumer_status = consumer.wait();
    sent?;
    checked(producer_status?, "tar create")?;
    checked(consumer_status?, "tar extract")
}

fn backup(home: &Path, temp: &Path, target: &Path, mode: &str, raw: &[String], stamp: &str) -> io::Result<PathBuf> {
    if !matches!(mode, "git" | "full") { return Err(invalid("Backup mode must be git or full")); }
    let selected = select(home, raw)?;
    let parent = target.parent().ok_or_else(|| invalid("Output parent required"))?;
    fs::create_dir_all(parent)?;
    let parent = parent.canonicalize()?;
    let temp = temp.canonicalize()?;
    for (source, _) in &selected {
        if parent.starts_with(source) || temp.starts_with(source) {
            return Err(invalid("Backup output or staging is inside a selected project"));
        }
    }
    let name = target.file_name().ok_or_else(|| invalid("Output filename required"))?;
    if fs::symlink_metadata(parent.join(name)).is_ok() {
        return Err(invalid("Backup output already exists"));
    }
    let content = Stage::new(&File::open(&temp)?)?;
    let content_path = stage_path(&content)?;
    fs::create_dir(content_path.join("projects"))?;
    let mut roots: Vec<(PathBuf, PathBuf, PathBuf)> = Vec::new();
    let mut entries = Vec::new();
    for (source, original) in selected {
        let label = original.file_name().and_then(OsStr::to_str)
            .ok_or_else(|| invalid("Invalid project name"))?;
        if label.contains('\\') { return Err(invalid("Invalid archive project name")); }
        let subpath;
        let mut entry = json!({"name": label, "original_path": original});
        if let Some((root, root_original, relative)) = roots.iter().find(|(root, _, _)| source.starts_with(root)) {
            subpath = relative.join(source.strip_prefix(root).map_err(io::Error::other)?);
            if !content_path.join(&subpath).is_dir() {
                return Err(invalid(format!("Nested selected project excluded from backup: {}", original.display())));
            }
            entry["parent_root"] = json!(root_original);
        } else {
            subpath = PathBuf::from("projects").join(format!("proj_{}_{label}", roots.len() + 1));
            println!("Packaging {}", original.display());
            copy_project(&source, &content_path.join(&subpath), mode)?;
            roots.push((source, original.clone(), subpath.clone()));
        }
        entry["backup_subpath"] = json!(subpath);
        entries.push(entry);
    }
    let manifest = json!({"version":1, "timestamp":stamp, "backup_mode":mode,
        "total_projects":entries.len(), "projects":entries});
    let bytes = serde_json::to_vec_pretty(&manifest).map_err(io::Error::other)?;
    fs::write(content_path.join(MANIFEST), bytes)?;

    // Write in a private sibling stage; never publish a partial or invalid ZIP.
    let destination = File::open(&parent)?;
    let archive_stage = Stage::new(&destination)?;
    let archive = stage_path(&archive_stage)?.join("backup.zip");
    println!("Compressing project archive...");
    checked(Command::new("zip").current_dir(&content_path).args(["-q", "-r", "-y"])
        .arg(&archive).arg(".").status()?, "zip")?;
    checked(Command::new("unzip").arg("-tqq").arg(&archive).status()?, "unzip verification")?;
    File::open(&archive)?.sync_all()?;
    let target_name = CString::new(name.as_bytes()).map_err(io::Error::other)?;
    rename_entry(&archive_stage.dir, &CString::new("backup.zip").unwrap(), &destination, &target_name, false)?;
    Ok(parent.join(name))
}

// Restore planning is independent of conflict execution: all archive
// members and destinations must be resolved before replacing any project.
#[derive(Deserialize)]
struct RestoreManifest {
    #[serde(default = "manifest_version")]
    version: u32,
    projects: Vec<ManifestProject>,
}
fn manifest_version() -> u32 { 1 }

#[derive(Deserialize)]
struct ManifestProject {
    name: String,
    #[serde(default)]
    original_path: PathBuf,
    backup_subpath: PathBuf,
}

#[derive(Debug)]
struct RestoreProject {
    name: String,
    source: PathBuf,
    destination: PathBuf,
    covered_by_parent: bool,
}

fn normal_relative(path: &Path) -> bool {
    !path.as_os_str().is_empty() && path.components().all(|c| {
        matches!(c, Component::Normal(name) if !name.as_bytes().contains(&b'\\'))
    })
}

fn absolute_target(path: &Path) -> io::Result<PathBuf> {
    if !path.is_absolute() || !path.components().skip(1).all(|c| matches!(c, Component::Normal(_))) {
        return Err(invalid("Invalid absolute project destination"));
    }
    Ok(path.components().collect())
}

#[allow(dead_code)] // Production publication is connected after conflict handling.
fn restore_plan(stage: &Path, home: &Path, custom: Option<&Path>, approved: &[PathBuf],
    stamp: &str) -> io::Result<Vec<RestoreProject>> {
    let home = absolute_target(home)?;
    let custom = custom.map(absolute_target).transpose()?;
    let manifest_path = [MANIFEST, ".antigem_project_manifest.json"].into_iter()
        .map(|name| stage.join(name))
        .find(|p| !matches!(fs::symlink_metadata(p), Err(e) if e.kind() == io::ErrorKind::NotFound));
    let mut plan = Vec::new();
    if let Some(path) = manifest_path {
        let file = open_regular(stage, &path)?;
        if file.metadata()?.len() > 4 * 1024 * 1024 { return Err(invalid("Manifest too large")); }
        let manifest: RestoreManifest = serde_json::from_reader(file).map_err(io::Error::other)?;
        if manifest.version != 1 || manifest.projects.is_empty() || manifest.projects.len() > 1000 {
            return Err(invalid("Unsupported or empty project manifest"));
        }
        for item in manifest.projects {
            if !normal_relative(Path::new(&item.name)) ||
                Path::new(&item.name).components().count() != 1 ||
                item.name.contains(['\r', '\n']) || !normal_relative(&item.backup_subpath) {
                return Err(invalid("Invalid manifest project name or source"));
            }
            let source = stage.join(&item.backup_subpath);
            // Reject even an intermediate archive symlink.
            open_directory(stage, &source)?;
            let destination = if let Some(root) = &custom { root.join(&item.name) }
                else if item.original_path.as_os_str().is_empty() { home.join(&item.name) }
                else { absolute_target(&item.original_path)? };
            if destination == home || home.starts_with(&destination) ||
                (custom.is_none() && !destination.starts_with(&home) && !approved.contains(&destination)) {
                return Err(invalid(format!("Restore destination needs explicit approval: {}", destination.display())));
            }
            if destination.starts_with(stage) || stage.starts_with(&destination) {
                return Err(invalid("Destination overlaps restore staging"));
            }
            plan.push(RestoreProject { name: item.name, source, destination, covered_by_parent: false });
        }
    } else {
        let destination = custom.unwrap_or_else(|| home.join(format!("restored_project_{stamp}")));
        if home.starts_with(&destination) || stage.starts_with(&destination) || destination.starts_with(stage) {
            return Err(invalid("Invalid raw ZIP restore destination"));
        }
        let name = destination.file_name().and_then(OsStr::to_str)
            .ok_or_else(|| invalid("Missing restore directory name"))?.to_owned();
        plan.push(RestoreProject { name, source: stage.to_owned(), destination, covered_by_parent: false });
    }
    plan.sort_by(|a, b| a.destination.components().count().cmp(&b.destination.components().count())
        .then(a.destination.cmp(&b.destination)));
    for i in 0..plan.len() {
        let (previous, current) = plan.split_at_mut(i);
        let item = &mut current[0];
        for parent in previous {
            if item.destination == parent.destination { return Err(invalid("Duplicate restore destination")); }
            if let Ok(relative) = item.destination.strip_prefix(&parent.destination) {
                if parent.source.join(relative) != item.source {
                    return Err(invalid("Overlapping restore destinations have different archive sources"));
                }
                item.covered_by_parent = true;
            }
        }
    }
    Ok(plan)
}

pub(crate) fn run(args: &[String]) -> io::Result<()> {
    let home = PathBuf::from(env::var_os("HOME").ok_or_else(|| invalid("HOME is required"))?);
    let temp = PathBuf::from(env::var_os("TMPDIR").unwrap_or_else(|| env::temp_dir().into_os_string()));
    let stamp = chrono::Utc::now().format("%Y-%m-%d-%H-%M-%S").to_string();
    let default = format!("/sdcard/Download/Antigem/backups/projects_backup_{stamp}.zip");
    let output = args.first().filter(|v| !v.is_empty()).map(String::as_str).unwrap_or(&default);
    let output = if Path::new(output).is_absolute() { PathBuf::from(output) } else { env::current_dir()?.join(output) };
    let mode = args.get(1).map(String::as_str).unwrap_or("git");
    let paths = if args.get(2).is_some_and(|v| v == "--paths-file") {
        if args.len() != 4 { return Err(invalid("Expected one paths file")); }
        fs::read_to_string(&args[3])?.lines().map(str::to_owned).collect()
    } else { args.get(2..).unwrap_or_default().to_vec() };
    let result = backup(&home, &temp, &output, mode, &paths, &stamp)?;
    println!("Saved to: {}", result.display());
    println!("STATUS_SUCCESS");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn nested_selection_and_legacy_manifest() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path().join("home");
        let root = home.join("project");
        let child = root.join("child");
        fs::create_dir_all(&child).unwrap();
        assert!(select(&home, &[home.to_string_lossy().into_owned()]).is_err());
        let chosen = select(&home, &[child.to_string_lossy().into_owned(), root.to_string_lossy().into_owned()]).unwrap();
        assert_eq!(chosen[0].0, root.canonicalize().unwrap());
        assert_eq!(chosen.len(), 2);
        assert!(!existing_member(&root, Path::new("missing")).unwrap());
        assert!(existing_member(&root, Path::new("../project")).is_err());
    }

    #[test]
    fn restore_plan_validates_all_destinations_and_nested_members() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path().join("home");
        let stage = temp.path().join("stage");
        fs::create_dir_all(stage.join("projects/root/child")).unwrap();
        let root = home.join("root");
        let child = root.join("child");
        let manifest = |entries: serde_json::Value| {
            fs::write(stage.join(MANIFEST), serde_json::to_vec(&json!({
                "version": 1, "projects": entries
            })).unwrap()).unwrap();
        };
        let valid = json!([
            {"name":"child","original_path":child,"backup_subpath":"projects/root/child"},
            {"name":"root","original_path":root,"backup_subpath":"projects/root"}
        ]);
        manifest(valid.clone());
        let plan = restore_plan(&stage, &home, None, &[], "fixture").unwrap();
        assert_eq!(plan.len(), 2);
        assert_eq!(plan[0].name, "root");
        assert!(!plan[0].covered_by_parent);
        assert!(plan[1].covered_by_parent);
        assert!(!home.exists());

        let mut broken = valid.clone();
        broken[0]["backup_subpath"] = json!("../outside");
        manifest(broken);
        assert!(restore_plan(&stage, &home, None, &[], "fixture").is_err());

        let external = temp.path().join("external");
        manifest(json!([{"name":"root","original_path":external,"backup_subpath":"projects/root"}]));
        assert!(restore_plan(&stage, &home, None, &[], "fixture").is_err());
        assert!(restore_plan(&stage, &home, None, &[external], "fixture").is_ok());

        manifest(valid);
        assert!(restore_plan(&stage, &home, Some(&home), &[], "fixture").is_ok());
    }

    #[test]
    fn git_mode_keeps_tracked_and_unignored_files_without_cache() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path().join("home");
        let root = home.join("repo");
        fs::create_dir_all(root.join("node_modules")).unwrap();
        fs::write(root.join(".gitignore"), b"node_modules/\n").unwrap();
        fs::write(root.join("tracked.txt"), b"tracked").unwrap();
        fs::write(root.join("new.txt"), b"untracked").unwrap();
        fs::write(root.join("node_modules/cache"), b"ignored").unwrap();
        assert!(Command::new("git").current_dir(&root).args(["init", "-q"]).status().unwrap().success());
        assert!(Command::new("git").current_dir(&root).args(["add", "tracked.txt"]).status().unwrap().success());
        let output = temp.path().join("clean.zip");
        backup(&home, temp.path(), &output, "git", &[root.to_string_lossy().into_owned()], "fixture").unwrap();
        let mut zip = zip::ZipArchive::new(File::open(output).unwrap()).unwrap();
        assert!(zip.by_name("projects/proj_1_repo/tracked.txt").is_ok());
        assert!(zip.by_name("projects/proj_1_repo/new.txt").is_ok());
        assert!(zip.by_name("projects/proj_1_repo/.git/HEAD").is_ok());
        assert!(zip.by_name("projects/proj_1_repo/node_modules/cache").is_err());
    }

    #[test]
    fn full_backup_is_readable_by_legacy_zip_reader() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path().join("home");
        let root = home.join("project");
        let child = root.join("child");
        fs::create_dir_all(&child).unwrap();
        fs::write(child.join("file.txt"), b"hello").unwrap();
        std::os::unix::fs::symlink("child/file.txt", root.join("link")).unwrap();
        let output = temp.path().join("out.zip");
        backup(&home, temp.path(), &output, "full",
            &[root.to_string_lossy().into_owned(), child.to_string_lossy().into_owned()], "fixture").unwrap();
        let mut archive = zip::ZipArchive::new(File::open(&output).unwrap()).unwrap();
        let manifest: serde_json::Value = serde_json::from_reader(archive.by_name(MANIFEST).unwrap()).unwrap();
        assert_eq!(manifest["version"], 1);
        assert_eq!(manifest["projects"][1]["backup_subpath"], "projects/proj_1_project/child");
        assert_eq!(archive.by_name("projects/proj_1_project/link").unwrap().unix_mode().unwrap() & 0o170000, 0o120000);
        assert!(backup(&home, temp.path(), &output, "full", &[root.to_string_lossy().into_owned()], "fixture").is_err());
    }
}
