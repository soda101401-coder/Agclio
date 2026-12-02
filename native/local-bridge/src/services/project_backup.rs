//! Native project backup orchestration. Git, tar and Info-ZIP retain their
//! native formats; project selection, staging, manifest and publication belong
//! to Rust. No Python source interpolation or second archive format.
use super::fs_actions::{copy_opened, open_directory, remove_entry, rename_entry, Stage};
use super::fs_stream::{c_name, open_at, open_regular};
use serde::Deserialize;
use serde_json::json;
use std::{
    collections::BTreeMap, env, ffi::{CString, OsStr}, fs::{self, File},
    io::{self, Write}, os::{fd::AsRawFd, unix::{ffi::OsStrExt, fs::{MetadataExt, OpenOptionsExt, PermissionsExt}}},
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

    publish_zip(&parent, name, &content_path, &["."], &[], None, false)
}

// Native archive publication shared by project and AGY backup. Info-ZIP
// retains the legacy on-disk format, including optional ZipCrypto passwords.
fn publish_zip(parent: &Path, name: &OsStr, cwd: &Path, roots: &[&str],
    excludes: &[&str], password: Option<&str>, bootstrap: bool) -> io::Result<PathBuf> {
    let destination = File::open(parent)?;
    let stage = Stage::new(&destination)?;
    let archive = stage_path(&stage)?.join("backup.zip");
    println!("Compressing archive...");
    let mut zip = Command::new("zip");
    zip.current_dir(cwd).args(["-q", "-r", "-y"]);
    if let Some(password) = password { zip.args(["-P", password]); }
    zip.arg(&archive).args(roots);
    if !excludes.is_empty() { zip.arg("-x").args(excludes); }
    let status = zip.status()?;
    // Info-ZIP 18 means some files were unreadable; retain the standalone
    // bootstrap export's warning semantics, but verify the result below.
    if bootstrap && status.code() == Some(18) {
        eprintln!("Warning: some files were unreadable and are absent from the backup.");
    } else { checked(status, "zip")?; }
    let mut test = Command::new("unzip");
    test.arg("-tqq");
    if let Some(password) = password { test.args(["-P", password]); }
    checked(test.arg(&archive).status()?, "unzip verification")?;
    if bootstrap {
        let mut zip = zip::ZipArchive::new(File::open(&archive)?).map_err(io::Error::other)?;
        let has_shell = ["usr/bin/bash", "usr/bin/sh"].iter().any(|name| {
            zip.by_name(name).is_ok_and(|entry| !entry.is_dir() && entry.size() > 0)
        });
        if !has_shell { return Err(invalid("Bootstrap ZIP has no usr/bin/bash or usr/bin/sh")); }
    }
    File::open(&archive)?.sync_all()?;
    rename_entry(&stage.dir, &CString::new("backup.zip").unwrap(), &destination, &c_name(name)?, false)?;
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

// Canonicalize existing ancestors (including Android's storage aliases).
// A project directory itself must never be a symbolic link.
fn canonical_destination(path: &Path) -> io::Result<PathBuf> {
    let path = absolute_target(path)?;
    if fs::symlink_metadata(&path).is_ok_and(|m| m.file_type().is_symlink()) {
        return Err(invalid("Restore destination is a symbolic link"));
    }
    let mut ancestor = path.as_path();
    loop {
        match fs::canonicalize(ancestor) {
            Ok(base) => return Ok(base.join(path.strip_prefix(ancestor).map_err(io::Error::other)?)),
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                ancestor = ancestor.parent().ok_or(e)?;
            }
            Err(e) => return Err(e),
        }
    }
}

fn restore_plan(stage: &Path, home: &Path, custom: Option<&Path>, approved: &[PathBuf],
    stamp: &str) -> io::Result<Vec<RestoreProject>> {
    let home = canonical_destination(home)?;
    let custom = custom.map(canonical_destination).transpose()?;
    let approved: Vec<_> = approved.iter().filter_map(|p| canonical_destination(p).ok()).collect();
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
                else { canonical_destination(&item.original_path)? };
            let destination = canonical_destination(&destination)?;
            let home_project = destination.strip_prefix(&home).ok().and_then(|p| p.components().next())
                .is_some_and(|c| matches!(c, Component::Normal(n) if !n.as_bytes().starts_with(b".")));
            if destination == home || home.starts_with(&destination) ||
                (custom.is_none() && !home_project && !approved.contains(&destination)) {
                return Err(invalid(format!("Restore destination needs explicit approval: {}", destination.display())));
            }
            if destination.starts_with(stage) || stage.starts_with(&destination) {
                return Err(invalid("Destination overlaps restore staging"));
            }
            plan.push(RestoreProject { name: item.name, source, destination, covered_by_parent: false });
        }
    } else {
        let destination = canonical_destination(&custom.unwrap_or_else(|| home.join(format!("restored_project_{stamp}"))))?;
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

// Create the target parent without following a link introduced after planning.
fn restore_parent(path: &Path) -> io::Result<File> {
    // Android grants search on system ancestors, including /, without read access.
    let flags = libc::O_PATH | libc::O_DIRECTORY;
    let mut parent = fs::OpenOptions::new().read(true)
        .custom_flags(flags | libc::O_NOFOLLOW).open("/")?;
    for part in path.components().skip(1) {
        let Component::Normal(name) = part else { return Err(invalid("Invalid restore parent")); };
        parent = match open_at(&parent, name, flags, 0) {
            Ok(dir) => dir,
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                let c = c_name(name)?;
                if unsafe { libc::mkdirat(parent.as_raw_fd(), c.as_ptr(), 0o700) } != 0 {
                    let e = io::Error::last_os_error();
                    if e.kind() != io::ErrorKind::AlreadyExists { return Err(e); }
                }
                open_at(&parent, name, flags, 0)?
            }
            Err(e) => return Err(e),
        };
    }
    // Stage and descriptor iteration need a readable final directory.
    open_at(&parent, OsStr::new("."), libc::O_RDONLY | libc::O_DIRECTORY, 0)
}

fn descriptor_path(dir: &File, name: &OsStr) -> PathBuf {
    PathBuf::from(format!("/proc/self/fd/{}", dir.as_raw_fd())).join(name)
}

fn validate_links(root: &Path, path: &Path) -> io::Result<()> {
    for entry in fs::read_dir(path)? {
        let entry = entry?;
        let kind = entry.file_type()?;
        let child = entry.path();
        if kind.is_symlink() {
            let resolved = child.canonicalize().map_err(|_| invalid(format!("Unresolved archive link: {}", child.display())))?;
            if !resolved.starts_with(root) { return Err(invalid("Archive link escapes restored project")); }
        } else if kind.is_dir() { validate_links(root, &child)?; }
    }
    Ok(())
}

// Overlay only inside a private sibling stage. Shared descriptor-based copy
// and removal helpers never follow links. Preserve unrelated existing files.
fn merge_restore(source: &File, target: &File, depth: usize, nodes: &mut usize, bytes: &mut u64) -> io::Result<()> {
    if depth > 128 { return Err(invalid("Restore directory depth exceeded")); }
    for entry in fs::read_dir(format!("/proc/self/fd/{}", source.as_raw_fd()))? {
        let name = entry?.file_name();
        let src = descriptor_path(source, &name);
        let dst = descriptor_path(target, &name);
        let kind = fs::symlink_metadata(&src)?.file_type();
        let existing = match fs::symlink_metadata(&dst) {
            Ok(meta) => Some(meta.file_type()),
            Err(e) if e.kind() == io::ErrorKind::NotFound => None,
            Err(e) => return Err(e),
        };
        if kind.is_dir() {
            if *nodes == 0 { return Err(invalid("Restore entry limit exceeded")); }
            *nodes -= 1;
            if existing.is_some_and(|m| !m.is_dir()) {
                remove_entry(target, &name, 0, &mut 100_001)?;
            }
            let c = c_name(&name)?;
            if unsafe { libc::mkdirat(target.as_raw_fd(), c.as_ptr(), 0o700) } != 0 {
                let e = io::Error::last_os_error();
                if e.kind() != io::ErrorKind::AlreadyExists { return Err(e); }
            }
            let from = open_at(source, &name, libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
            let to = open_at(target, &name, libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
            merge_restore(&from, &to, depth + 1, nodes, bytes)?;
        } else {
            if existing.is_some() { remove_entry(target, &name, 0, &mut 100_001)?; }
            if kind.is_symlink() {
                if *nodes == 0 { return Err(invalid("Restore entry limit exceeded")); }
                *nodes -= 1;
                let link = c_name(fs::read_link(&src)?.as_os_str())?;
                let c = c_name(&name)?;
                if unsafe { libc::symlinkat(link.as_ptr(), target.as_raw_fd(), c.as_ptr()) } != 0 {
                    return Err(io::Error::last_os_error());
                }
            } else if kind.is_file() {
                let from = open_at(source, &name, libc::O_RDONLY | libc::O_NONBLOCK, 0)?;
                copy_opened(from, target, &name, depth, nodes, bytes)?;
            } else { return Err(invalid("Unsupported project file type")); }
        }
    }
    Ok(())
}

struct PreparedRestore {
    stage: Stage,
    parent: File,
    name: CString,
    backup: CString,
    original_identity: Option<(u64, u64)>,
    destination: PathBuf,
}

fn prepare_restore(item: &RestoreProject, overwrite: bool, stamp: &str) -> io::Result<PreparedRestore> {
    let parent = restore_parent(item.destination.parent().ok_or_else(|| invalid("Missing target parent"))?)?;
    let leaf = item.destination.file_name().ok_or_else(|| invalid("Missing target name"))?;
    let name = c_name(leaf)?;
    let original_identity = match fs::symlink_metadata(descriptor_path(&parent, leaf)) {
        Ok(meta) if meta.is_dir() => Some((meta.dev(), meta.ino())),
        Ok(_) => return Err(invalid("Restore target must be a real directory")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => None,
        Err(e) => return Err(e),
    };
    let existed = original_identity.is_some();
    let mut backup_name = leaf.to_os_string();
    backup_name.push(format!(".bak.{stamp}"));
    let backup = c_name(&backup_name)?;
    if existed && !matches!(fs::symlink_metadata(descriptor_path(&parent, &backup_name)),
        Err(e) if e.kind() == io::ErrorKind::NotFound) {
        return Err(invalid("Restore backup already exists"));
    }
    let stage = Stage::new(&parent)?;
    fs::create_dir(stage_path(&stage)?.join("payload"))?;
    let target = open_at(&stage.dir, OsStr::new("payload"), libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
    let mut nodes = 100_000;
    let mut bytes = 8u64 << 30;
    if existed && overwrite {
        let source = open_at(&parent, leaf, libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
        merge_restore(&source, &target, 0, &mut nodes, &mut bytes)?;
    }
    merge_restore(&File::open(&item.source)?, &target, 0, &mut nodes, &mut bytes)?;
    if existed && overwrite {
        let old = open_at(&parent, leaf, libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
        target.set_permissions(old.metadata()?.permissions())?;
    }
    Ok(PreparedRestore { stage, parent, name, backup, original_identity, destination: item.destination.clone() })
}

fn publish_restore(prepared: &PreparedRestore, overwrite: bool) -> io::Result<()> {
    let payload = CString::new("payload").unwrap();
    let current = match fs::symlink_metadata(descriptor_path(&prepared.parent,
        OsStr::from_bytes(prepared.name.as_bytes()))) {
        Ok(meta) if meta.is_dir() => Some((meta.dev(), meta.ino())),
        Ok(_) => return Err(invalid("Restore target changed during preparation")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => None,
        Err(e) => return Err(e),
    };
    if current != prepared.original_identity {
        return Err(invalid("Restore target changed during preparation"));
    }
    let existed = current.is_some();
    if existed {
        rename_entry(&prepared.parent, &prepared.name, &prepared.parent, &prepared.backup, false)?;
    }
    if let Err(error) = rename_entry(&prepared.stage.dir, &payload, &prepared.parent, &prepared.name, false) {
        if existed {
            if let Err(rollback) = rename_entry(&prepared.parent, &prepared.backup, &prepared.parent, &prepared.name, false) {
                return Err(io::Error::other(format!("Publication failed: {error}; original retained as {}: {rollback}",
                    prepared.backup.to_string_lossy())));
            }
        }
        return Err(error);
    }
    if existed && overwrite {
        if let Err(e) = remove_entry(&prepared.parent, OsStr::from_bytes(prepared.backup.as_bytes()), 0, &mut 100_001) {
            eprintln!("Restore succeeded; old directory cleanup incomplete: {e}");
        }
    }
    Ok(())
}

fn restore(home: &Path, temp: &Path, input: &Path, strategy: &str, custom: Option<&Path>,
    approved: &[PathBuf], stamp: &str) -> io::Result<Vec<String>> {
    if !matches!(strategy, "bak" | "overwrite") { return Err(invalid("Invalid conflict strategy")); }
    let input = input.canonicalize()?;
    let temp = temp.canonicalize()?;
    let file = File::open(&input)?;
    if !file.metadata()?.is_file() { return Err(invalid("Not a regular ZIP archive")); }
    let stage = Stage::new(&File::open(&temp)?)?;
    let path = stage_path(&stage)?;
    super::fs_archive::unpack_project_zip(&stage.dir, file)?;
    let plan = restore_plan(&path, home, custom, approved, stamp)?;
    let prefix = env::var_os("PREFIX").filter(|v| !v.is_empty()).map(PathBuf::from)
        .map(|p| canonical_destination(&p)).transpose()?;
    let home = canonical_destination(home)?;
    let mut prepared = Vec::new();
    for item in plan.iter().filter(|p| !p.covered_by_parent) {
        if input.starts_with(&item.destination) || temp.starts_with(&item.destination) ||
            item.destination.starts_with(&temp) || prefix.as_ref().is_some_and(|p|
                p.starts_with(&item.destination) || item.destination.starts_with(p)) ||
            home.parent().is_some_and(|p| item.destination.starts_with(p) && !item.destination.starts_with(&home)) {
            return Err(invalid("Restore destination overlaps archive or runtime files"));
        }
        validate_links(&item.source, &item.source)?;
    }
    // Prepare all candidates before modifying any existing project.
    for item in plan.iter().filter(|p| !p.covered_by_parent) {
        prepared.push(prepare_restore(item, strategy == "overwrite", stamp)?);
    }
    for item in &prepared {
        publish_restore(item, strategy == "overwrite")?;
    }
    Ok(plan.into_iter().map(|item|
        format!("RESTORED_PROJECT:{}:{}", item.destination.display(), item.name)).collect())
}

const CHAT_EXCLUDES: &[&str] = &["*.sock", "*/cache/*", "*/.cache/*", "*/log/*",
    "*.log", "*/crashes/*", "*/implicit/*", ".gemini/bin/*", ".gemini/*/bin/*"];

fn backup_chats(home: &Path, output: &Path, password: Option<&str>) -> io::Result<()> {
    let source = home.join(".gemini");
    if !fs::symlink_metadata(&source)?.is_dir() { return Err(invalid("Missing AGY data directory")); }
    let parent = output.parent().ok_or_else(|| invalid("Output parent required"))?;
    fs::create_dir_all(parent)?;
    let parent = parent.canonicalize()?;
    if parent.starts_with(&source.canonicalize()?) { return Err(invalid("Backup output is inside AGY data")); }
    let name = output.file_name().ok_or_else(|| invalid("Output name required"))?;
    let result = publish_zip(&parent, name, home, &[".gemini"], CHAT_EXCLUDES, password, false)?;
    println!("Saved to: {}", result.display());
    println!("STATUS_SUCCESS");
    Ok(())
}

fn chat_data_root(path: &Path) -> bool {
    ["antigravity-cli", "antigravity", "conversations", "conversation_summaries.db"]
        .iter().any(|name| fs::symlink_metadata(path.join(name)).is_ok_and(|m| m.is_dir() || m.is_file()))
}

fn secure_chat_data(path: &Path) -> io::Result<()> {
    let meta = fs::symlink_metadata(path)?;
    if meta.is_dir() {
        fs::set_permissions(path, fs::Permissions::from_mode(0o700))?;
        for child in fs::read_dir(path)? { secure_chat_data(&child?.path())?; }
    } else if meta.is_file() {
        fs::set_permissions(path, fs::Permissions::from_mode(0o600 | (meta.mode() & 0o100)))?;
    }
    Ok(())
}

fn restore_chats(home: &Path, input: &Path, password: Option<&str>, stamp: &str) -> io::Result<Vec<String>> {
    let destination = home.join(".gemini");
    let input = input.canonicalize()?;
    if input.starts_with(&destination) { return Err(invalid("Archive is inside AGY data")); }
    let file = File::open(&input)?;
    if !file.metadata()?.is_file() { return Err(invalid("Not a regular ZIP archive")); }
    let stage = Stage::new(&File::open(home)?)?;
    let path = stage_path(&stage)?;
    super::fs_archive::unpack_chat_zip(&stage.dir, file, password.map(str::as_bytes))?;
    let wrapped = path.join(".gemini");
    let source = if fs::symlink_metadata(&wrapped).is_ok_and(|m| m.is_dir()) {
        wrapped
    } else if chat_data_root(&path) {
        path.clone()
    } else {
        let candidates = fs::read_dir(&path)?.filter_map(Result::ok)
            .filter(|e| e.file_type().is_ok_and(|m| m.is_dir()) && chat_data_root(&e.path()))
            .map(|e| e.path()).collect::<Vec<_>>();
        if candidates.len() != 1 { return Err(invalid("Archive has no unique AGY data root")); }
        candidates.into_iter().next().unwrap()
    };
    validate_links(&source, &source)?;
    secure_chat_data(&source)?;
    let item = RestoreProject { name: ".gemini".into(), source, destination, covered_by_parent: false };
    let prepared = prepare_restore(&item, false, stamp)?;
    publish_restore(&prepared, false)?;
    // New directories are created with private modes; the old state stays
    // under its timestamped sibling name, including on publication failure.
    Ok(vec![format!("AGY data restored to {}", prepared.destination.display())])
}

// Keep the same usr/home layout consumed by the Termux ZIP installer.
const BOOTSTRAP_EXCLUDES: &[&str] = &["*.sock", "*/.cache/*", "usr/tmp/*"];
const BOOTSTRAP_SECRETS: &[&str] = &[
    "home/.ssh/*", "usr/etc/ssh/ssh_host_*",
    "home/.gemini/jetski-standalone-oauth-token*", "home/.gemini/*oauth*", "home/.gemini/*token*",
    "home/.claude/.credentials.json", "home/.codex/auth.json",
    "home/.local/share/opencode/auth.json", "home/.config/gh/hosts.yml",
    "home/.git-credentials", "home/.netrc", "home/.bash_history", "home/.zsh_history",
];

fn backup_bootstrap(prefix: &Path, home: &Path, output: &Path, include_secrets: bool) -> io::Result<PathBuf> {
    let prefix = prefix.canonicalize()?;
    let home = home.canonicalize()?;
    let root = prefix.parent().ok_or_else(|| invalid("Missing Termux files root"))?;
    if prefix != root.join("usr") || home != root.join("home") ||
        !prefix.is_dir() || !home.is_dir() {
        return Err(invalid("Expected sibling Termux usr and home directories"));
    }
    let parent = output.parent().ok_or_else(|| invalid("Output parent required"))?;
    // Check the destination before mkdir as well as after resolving aliases.
    let planned = canonical_destination(parent)?;
    if planned.starts_with(&prefix) || planned.starts_with(&home) {
        return Err(invalid("Backup output must not be inside usr or home"));
    }
    fs::create_dir_all(parent)?;
    let parent = parent.canonicalize()?;
    if parent.starts_with(&prefix) || parent.starts_with(&home) {
        return Err(invalid("Backup output must not be inside usr or home"));
    }
    let mut excludes = BOOTSTRAP_EXCLUDES.to_vec();
    if !include_secrets { excludes.extend_from_slice(BOOTSTRAP_SECRETS); }
    let name = output.file_name().ok_or_else(|| invalid("Output filename required"))?;
    publish_zip(&parent, name, root, &["usr", "home"], &excludes, None, true)
}

pub(crate) fn run_bootstrap(args: &[String]) -> io::Result<()> {
    let prefix = PathBuf::from(env::var_os("PREFIX").ok_or_else(|| invalid("PREFIX is required"))?);
    let home = PathBuf::from(env::var_os("HOME").ok_or_else(|| invalid("HOME is required"))?);
    let mut include_secrets = false;
    let mut output = None;
    for arg in args {
        match arg.as_str() {
            "--include-secrets" => include_secrets = true,
            value if !value.starts_with('-') && output.is_none() => output = Some(value),
            _ => return Err(invalid("Expected [--include-secrets] [output.zip]")),
        }
    }
    let stamp = chrono::Utc::now().format("%Y-%m-%d-%H-%M-%S").to_string();
    let default = format!("/sdcard/Download/Antigem/backups/bootrapz_{stamp}.zip");
    let path = PathBuf::from(output.unwrap_or(&default));
    let path = if path.is_absolute() { path } else { env::current_dir()?.join(path) };
    let result = backup_bootstrap(&prefix, &home, &path, include_secrets)?;
    println!("Saved to: {}", result.display());
    if include_secrets { println!("Warning: backup contains private credentials. Do not share it."); }
    println!("STATUS_SUCCESS");
    Ok(())
}

pub(crate) fn run_chats(args: &[String], restore: bool) -> io::Result<()> {
    let home = PathBuf::from(env::var_os("HOME").ok_or_else(|| invalid("HOME is required"))?).canonicalize()?;
    if args.len() > 2 { return Err(invalid("Expected ZIP path and optional password")); }
    let password = args.get(1).filter(|s| !s.is_empty()).map(String::as_str);
    let stamp = chrono::Utc::now().format("%Y-%m-%d-%H-%M-%S").to_string();
    let default = format!("/sdcard/Download/Antigem/backups/agy_chats_backup_{stamp}.zip");
    let value = args.first().filter(|s| !s.is_empty());
    if restore {
        require_standalone_restore()?;
        let input = value.ok_or_else(|| invalid("ZIP path required"))?;
        for line in restore_chats(&home, Path::new(input), password, &stamp)? { println!("{line}"); }
        println!("STATUS_SUCCESS");
        return Ok(());
    }
    let output = PathBuf::from(value.map(String::as_str).unwrap_or(&default));
    let output = if output.is_absolute() { output } else { env::current_dir()?.join(output) };
    backup_chats(&home, &output, password)
}

// Android terminal commands own shared execution leases. Never bypass
// exclusive restore admission from a terminal that is itself still running.
fn require_standalone_restore() -> io::Result<()> {
    if cfg!(target_os = "android") {
        return Err(io::Error::new(io::ErrorKind::WouldBlock,
            "Stop local tasks and restore from Agclio backup settings."));
    }
    Ok(())
}

// The authenticated local host passes an identity-checked Termux HOME
// under the existing exclusive persistence scope. No guest process is needed.
pub(super) fn restore_scoped(home: &Path, temp: &Path, kind: &str, args: &[String]) -> io::Result<Vec<String>> {
    let input = args.first().filter(|s| !s.is_empty()).ok_or_else(|| invalid("ZIP path required"))?;
    let stamp = chrono::Utc::now().format("%Y-%m-%d-%H-%M-%S").to_string();
    match kind {
        "chat" if args.len() <= 2 => restore_chats(home, Path::new(input),
            args.get(1).filter(|s| !s.is_empty()).map(String::as_str), &stamp),
        "project" if args.len() <= 1003 => {
            let strategy = args.get(1).map(String::as_str).unwrap_or("bak");
            let custom = args.get(2).filter(|s| !s.is_empty()).map(Path::new);
            let approved = args.get(3..).unwrap_or_default().iter().map(PathBuf::from).collect::<Vec<_>>();
            restore(home, temp, Path::new(input), strategy, custom, &approved, &stamp)
        }
        _ => Err(invalid("Invalid restore operation")),
    }
}

pub(crate) fn run_restore(args: &[String]) -> io::Result<()> {
    require_standalone_restore()?;
    let home = PathBuf::from(env::var_os("HOME").ok_or_else(|| invalid("HOME is required"))?);
    let temp = PathBuf::from(env::var_os("TMPDIR").unwrap_or_else(|| env::temp_dir().into_os_string()));
    for line in restore_scoped(&home, &temp, "project", args)? { println!("{line}"); }
    println!("STATUS_SUCCESS");
    Ok(())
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
    fn bootstrap_archive_keeps_layout_and_default_secret_exclusions() {
        let tmp = tempfile::tempdir().unwrap();
        let prefix = tmp.path().join("usr");
        let home = tmp.path().join("home");
        fs::create_dir_all(prefix.join("bin")).unwrap();
        fs::create_dir_all(home.join(".ssh")).unwrap();
        fs::write(prefix.join("bin/bash"), b"shell").unwrap();
        fs::write(home.join(".ssh/id_ed25519"), b"fixture").unwrap();
        fs::write(home.join("project"), b"project").unwrap();
        let output = tmp.path().join("bootstrap.zip");
        backup_bootstrap(&prefix, &home, &output, false).unwrap();
        let mut archive = zip::ZipArchive::new(File::open(&output).unwrap()).unwrap();
        assert!(archive.by_name("usr/bin/bash").is_ok());
        assert!(archive.by_name("home/project").is_ok());
        assert!(archive.by_name("home/.ssh/id_ed25519").is_err());
        assert!(backup_bootstrap(&prefix, &home, &home.join("nested/out.zip"), false).is_err());
        assert!(!home.join("nested").exists());
        fs::remove_file(prefix.join("bin/bash")).unwrap();
        let broken = tmp.path().join("broken.zip");
        assert!(backup_bootstrap(&prefix, &home, &broken, false).is_err());
        assert!(!broken.exists());
    }

    #[test]
    fn chat_archive_round_trip_preserves_previous_state_on_bad_password() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path().join("home");
        let data = home.join(".gemini");
        fs::create_dir_all(data.join("antigravity-cli")).unwrap();
        fs::write(data.join("antigravity-cli/state"), b"archived").unwrap();
        let archive = tmp.path().join("chats.zip");
        backup_chats(&home, &archive, Some("fixture-password")).unwrap();
        fs::write(data.join("antigravity-cli/state"), b"current").unwrap();
        assert!(restore_chats(&home, &archive, Some("wrong"), "bad").is_err());
        assert_eq!(fs::read(data.join("antigravity-cli/state")).unwrap(), b"current");
        restore_chats(&home, &archive, Some("fixture-password"), "good").unwrap();
        assert_eq!(fs::read(data.join("antigravity-cli/state")).unwrap(), b"archived");
        assert_eq!(fs::read(home.join(".gemini.bak.good/antigravity-cli/state")).unwrap(), b"current");
    }

    #[test]
    fn restore_retains_backup_and_merges_overwrite() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path().join("home");
        let work = tmp.path().join("tmp");
        let root = home.join("project");
        fs::create_dir_all(&root).unwrap();
        fs::create_dir(&work).unwrap();
        fs::write(root.join("file"), b"archived").unwrap();
        let archive = tmp.path().join("backup.zip");
        backup(&home, &work, &archive, "full", &[root.to_string_lossy().into_owned()], "fixture").unwrap();
        fs::write(root.join("file"), b"current").unwrap();
        fs::write(root.join("extra"), b"keep").unwrap();
        restore(&home, &work, &archive, "overwrite", None, &[], "overwrite").unwrap();
        assert_eq!(fs::read(root.join("file")).unwrap(), b"archived");
        assert_eq!(fs::read(root.join("extra")).unwrap(), b"keep");
        fs::write(root.join("file"), b"before-backup").unwrap();
        restore(&home, &work, &archive, "bak", None, &[], "bak").unwrap();
        assert_eq!(fs::read(root.join("file")).unwrap(), b"archived");
        assert_eq!(fs::read(home.join("project.bak.bak/file")).unwrap(), b"before-backup");
        assert!(!root.join("extra").exists());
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
