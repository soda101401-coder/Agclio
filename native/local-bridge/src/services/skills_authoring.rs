//! Agent-authored Skill installation into an actual, mapped native workspace.
//! Reuses the archive transaction; no separate catalog or executable plugin host.
use super::*;
use sha2::{Digest, Sha256};
use std::{ffi::{CString, OsStr}, fs::File, io::Write, os::{fd::{AsRawFd, FromRawFd}, unix::ffi::OsStrExt}};
use zip::{ZipWriter, write::SimpleFileOptions};

const LIMIT: u64 = 32 * 1024 * 1024;
const LOCAL_SOURCE: &str = ".agclio-local-source.json";

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case", rename_all_fields = "camelCase", deny_unknown_fields)]
pub(crate) enum AuthorAction {
    List,
    Read { id: String },
    Inspect { source_path: Option<String>, markdown: Option<String> },
    Install { source_path: Option<String>, markdown: Option<String>, #[serde(default)] paths: Vec<String> },
}

pub(super) fn fd_path(file: &File) -> PathBuf { PathBuf::from(format!("/proc/self/fd/{}", file.as_raw_fd())) }

fn valid_component(part: &OsStr) -> io::Result<CString> {
    if part.is_empty() || part == "." || part == ".." { return Err(invalid("Unsafe workspace path")); }
    CString::new(part.as_bytes()).map_err(io::Error::other)
}

pub(super) fn open_child(parent: &File, part: &OsStr, directory: bool, create: bool) -> io::Result<File> {
    let name = valid_component(part)?;
    if create && unsafe { libc::mkdirat(parent.as_raw_fd(), name.as_ptr(), 0o700) } != 0 {
        let error = io::Error::last_os_error();
        if error.kind() != io::ErrorKind::AlreadyExists { return Err(error); }
    }
    let flags = libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW | libc::O_NONBLOCK
        | if directory { libc::O_DIRECTORY } else { 0 };
    let fd = unsafe { libc::openat(parent.as_raw_fd(), name.as_ptr(), flags) };
    if fd < 0 { return Err(io::Error::last_os_error()); }
    let file = unsafe { File::from_raw_fd(fd) };
    let metadata = file.metadata()?;
    if !metadata.is_dir() && (!metadata.is_file() || metadata.nlink() != 1) { return Err(invalid("Unsafe workspace source")); }
    Ok(file)
}

pub(super) fn relative_open(root: &File, path: &Path) -> io::Result<File> {
    let components: Vec<_> = path.components().collect();
    if components.is_empty() || components.iter().any(|p| !matches!(p, Component::Normal(_))) {
        return Err(invalid("Specify a relative path inside this workspace"));
    }
    let mut current = root.try_clone()?;
    for (idx, component) in components.iter().enumerate() {
        let Component::Normal(part) = component else { unreachable!() };
        current = open_child(&current, part, idx + 1 != components.len(), false)?;
    }
    Ok(current)
}

/// Existing Android shared-project mapping. Native adapters provide the real destination. Do not reinterpret a private guest
/// /root path as the Android host filesystem. Direct host project paths also
/// occur for Termux; both use the same actual projects directory.
pub(crate) fn mapped_workspace(projects: &Path, cwd: &str) -> io::Result<File> {
    let cwd = Path::new(cwd);
    let relative = cwd.strip_prefix("/opt/agclio/projects")
        .or_else(|_| cwd.strip_prefix(projects))
        .map_err(|_| invalid("Workspace has no verified host project mapping"))?;
    let root = OpenOptions::new().read(true).custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC).open(projects)?;
    if relative.as_os_str().is_empty() { return Ok(root); }
    let file = relative_open(&root, relative)?;
    if !file.metadata()?.is_dir() { return Err(invalid("Workspace is not a directory")); }
    Ok(file)
}

pub(crate) fn verifies_workspace_entry(projects: &Path, cwd: &str, entry: &str) -> bool {
    let Ok(relative) = Path::new(entry).strip_prefix(cwd) else { return false; };
    mapped_workspace(projects,cwd).and_then(|root|relative_open(&root,relative)).is_ok()
}

fn skill_dir(workspace: &File, native_dir: &str, create: bool) -> io::Result<Option<File>> {
    let components:Vec<_>=Path::new(native_dir).components().collect();
    if components.is_empty() || components.iter().any(|part|!matches!(part,Component::Normal(_))){
        return Err(invalid("Invalid native workspace Skill directory contract"));
    }
    let result=(||->io::Result<File>{
        let mut current=workspace.try_clone()?;
        for part in components {
            let Component::Normal(part)=part else{unreachable!()};
            current=open_child(&current,part,true,create)?;
        }
        Ok(current)
    })();
    match result {
        Ok(dir) => Ok(Some(dir)),
        Err(error) if !create && error.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error),
    }
}

struct Staging { token: String, path: PathBuf }
impl Drop for Staging { fn drop(&mut self) { let _ = fs::remove_file(&self.path); } }

fn stage(host: &Path) -> io::Result<(Staging, File)> {
    use std::sync::atomic::{AtomicU64, Ordering};
    static SEQ: AtomicU64 = AtomicU64::new(1);
    let root = checked_dir(&fs::canonicalize(host)?, Path::new(".extension-staging"), true)?;
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos();
    let token = hex::encode(&Sha256::digest(format!("{now}:{}:{}", std::process::id(), SEQ.fetch_add(1, Ordering::Relaxed)))[..16]);
    let path = root.join(format!("{token}.zip"));
    let file = OpenOptions::new().write(true).create_new(true).mode(0o600).custom_flags(libc::O_NOFOLLOW).open(&path)?;
    Ok((Staging { token, path }, file))
}

fn pack_directory(zip: &mut ZipWriter<File>, source: &File, prefix: &str, budget: &mut u64, count: &mut usize, depth: usize) -> io::Result<()> {
    if depth > 24 { return Err(invalid("Skill source nesting exceeds limit")); }
    let mut names = fs::read_dir(fd_path(source))?.map(|entry| entry.map(|e| e.file_name())).collect::<io::Result<Vec<_>>>()?;
    names.sort();
    for name in names {
        *count += 1;
        if *count > 2000 { return Err(invalid("Skill source contains too many entries")); }
        let name_text = name.to_str().ok_or_else(|| invalid("Skill source filename is not UTF-8"))?;
        if matches!(name_text, ".git" | "node_modules" | LOCAL_SOURCE | ".antigem-source.json") { continue; }
        let mut child = open_child(source, &name, false, false)?;
        let path = format!("{prefix}/{name_text}");
        let metadata = child.metadata()?;
        if metadata.is_dir() {
            pack_directory(zip, &child, &path, budget, count, depth + 1)?;
        } else {
            if metadata.len() > *budget { return Err(invalid("Skill source exceeds import budget")); }
            zip.start_file(path, SimpleFileOptions::default()).map_err(io::Error::other)?;
            let written = io::copy(&mut (&mut child).take(*budget + 1), zip)?;
            if written != metadata.len() || written > *budget { return Err(invalid("Skill source changed while packing")); }
            *budget -= written;
        }
    }
    Ok(())
}

fn prepare(host: &Path, workspace: &File, source_path: Option<String>, markdown: Option<String>) -> io::Result<(Staging, Value)> {
    let (staged, mut output) = stage(host)?;
    let source = match (source_path, markdown) {
        (Some(path), None) => {
            let mut input = relative_open(workspace, Path::new(&path))?;
            if input.metadata()?.is_dir() {
                let mut zip = ZipWriter::new(output);
                let mut budget = LIMIT; let mut count = 0;
                pack_directory(&mut zip, &input, "authored", &mut budget, &mut count, 0)?;
                zip.finish().map_err(io::Error::other)?.sync_all()?;
            } else {
                let length = input.metadata()?.len();
                if length > LIMIT || io::copy(&mut (&mut input).take(LIMIT + 1), &mut output)? != length {
                    return Err(invalid("Workspace archive changed or exceeds import budget"));
                }
                output.sync_all()?;
            }
            json!({"kind":"workspace","path":path})
        }
        (None, Some(markdown)) if !markdown.is_empty() && markdown.len() <= 64 * 1024 => {
            let mut zip = ZipWriter::new(output);
            zip.start_file("authored/SKILL.md", SimpleFileOptions::default()).map_err(io::Error::other)?;
            zip.write_all(markdown.as_bytes())?;
            zip.finish().map_err(io::Error::other)?.sync_all()?;
            json!({"kind":"authored-text"})
        }
        _ => return Err(invalid("Specify exactly one sourcePath (directory or ZIP) or markdown")),
    };
    let mut digest = Sha256::new();
    let mut input = File::open(&staged.path)?;
    let mut bytes = [0u8; 8192];
    loop { let n = input.read(&mut bytes)?; if n == 0 { break; } digest.update(&bytes[..n]); }
    let mut source = source;
    source["version"] = json!(hex::encode(digest.finalize()));
    Ok((staged, source))
}

fn layout(dir: &File, cwd: &str, native_dir: &str) -> Layout {
    let home = fd_path(dir);
    let visible_home = Path::new(cwd).join(native_dir);
    Layout { shared: home.join(".agclio/skills"), visible_shared: visible_home.join(".agclio/skills"),
        home, visible_home, agent_dirs: [("agents".into(), PathBuf::new())].into_iter().collect() }
}

fn catalog(dir: &File, cwd: &str, native_dir: &str) -> io::Result<Value> {
    let home = layout(dir, cwd, native_dir);
    archive::recover(&home, "agents")?;
    let mut rows = list(&home, "agents")?;
    for row in rows.as_array_mut().into_iter().flatten() {
        if let Some(id) = row["id"].as_str().filter(|id| valid_id(id)) {
            if let Ok(file) = open_child(dir, OsStr::new(id), true, false)
                && let Ok(text) = read_small(&fd_path(&file).join(LOCAL_SOURCE), 64 * 1024)
                && let Ok(source) = serde_json::from_str::<Value>(&text) {
                row["authoredSource"] = source;
            }
        }
    }
    Ok(rows)
}

pub(crate) fn execute(host: &Path, projects: &Path, cwd: &str, native_dir: &str, action: AuthorAction, still_current: impl Fn() -> bool) -> io::Result<Value> {
    let workspace = mapped_workspace(projects, cwd)?;
    let _guard = author_lock().lock().map_err(|_| io::Error::other("Skill catalog unavailable"))?;
    if !still_current() { return Err(invalid("Native workspace or turn changed")); }
    match action {
        AuthorAction::List => {
            let rows = match skill_dir(&workspace, native_dir, false)? {
                Some(dir) => catalog(&dir, cwd, native_dir)?,
                None => json!([]),
            };
            Ok(json!({"success":true,"skills":rows}))
        }
        AuthorAction::Read { id } => {
            if !valid_id(&id) { return Err(invalid("Invalid skill ID")); }
            let dir = skill_dir(&workspace,native_dir,false)?.ok_or_else(|| invalid("Skill not installed"))?;
            archive::recover(&layout(&dir,cwd,native_dir),"agents")?;
            let skill = open_child(&dir, OsStr::new(&id), true, false)?;
            let doc = read_small(&fd_path(&skill).join("SKILL.md"),64*1024)?;
            Ok(json!({"success":true,"id":id,"markdown":doc,
                "version":hex::encode(Sha256::digest(doc.as_bytes()))}))
        }
        AuthorAction::Inspect { source_path, markdown } => {
            let (staged, source) = prepare(host, &workspace, source_path, markdown)?;
            let existing = skill_dir(&workspace, native_dir, false)?;
            let mut home = existing.as_ref().map(|d| layout(d, cwd, native_dir))
                .unwrap_or_else(|| Layout::independent(&fd_path(&workspace)));
            if existing.is_none() { home.agent_dirs.insert("agents".into(), PathBuf::from(native_dir)); }
            let req: Request = serde_json::from_value(json!({"container":"","home_identity":"","operation":"inspect-local",
                "agent":"agents","archive":staged.token})).map_err(io::Error::other)?;
            let mut value = archive::operate(host, &home, &req)?;
            value["authoredSource"] = source;
            Ok(value)
        }
        AuthorAction::Install { source_path, markdown, paths } => {
            let (staged, source) = prepare(host, &workspace, source_path, markdown)?;
            if !still_current() { return Err(invalid("Native workspace or turn changed")); }
            let dir = skill_dir(&workspace, native_dir, true)?.ok_or_else(|| invalid("Skill directory unavailable"))?;
            let home = layout(&dir, cwd, native_dir);
            archive::recover(&home, "agents")?;
            let mut req: Request = serde_json::from_value(json!({"container":"","home_identity":"","operation":"inspect-local",
                "agent":"agents","archive":staged.token})).map_err(io::Error::other)?;
            let preview = archive::operate(host, &home, &req)?;
            let selected = if paths.is_empty() {
                preview["skills"].as_array().ok_or_else(|| invalid("Missing skill source inventory"))?.iter()
                    .filter_map(|row| row["path"].as_str().map(str::to_owned)).collect()
            } else { paths };
            if selected.is_empty() { return Err(invalid("Source contains no Skill")); }
            req.operation = "install-local".into();
            req.paths = selected;
            if !still_current() { return Err(invalid("Native workspace or turn changed")); }
            let mut result = archive::operate_authored(host, &home, &req, &source)?;
            result["authoredSource"] = source;
            match catalog(&dir, cwd, native_dir) {
                Ok(rows)=>result["skills"]=rows,
                Err(error)=>result["inventoryError"]=json!(error.to_string()),
            }
            Ok(result)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    const CWD:&str="/opt/agclio/projects/one";
    fn fixture()->(tempfile::TempDir,PathBuf,PathBuf){
        let tmp=tempfile::tempdir().unwrap();
        let host=tmp.path().join("host");
        let projects=tmp.path().join("projects");
        fs::create_dir_all(&host).unwrap();fs::create_dir_all(projects.join("one")).unwrap();
        fs::create_dir_all(projects.join("two")).unwrap();
        (tmp,host,projects)
    }
    fn markdown(name:&str)->String{format!("---\nname: {name}\ndescription: Review files\n---\nInspect only.")}
    fn install_text(name:&str)->AuthorAction{AuthorAction::Install{source_path:None,markdown:Some(markdown(name)),paths:vec![]}}
    #[test]
    fn installs_real_workspace_skill_and_keeps_other_workspace_unchanged(){
        let (_temp,host,projects)=fixture();
        let v=execute(&host,&projects,CWD,".agents/skills",install_text("review"),||true).unwrap();
        assert_eq!(v["installed"],json!(["review"]));
        let skill=projects.join("one/.agents/skills/review");
        assert_eq!(fs::read_to_string(skill.join("SKILL.md")).unwrap(),markdown("review"));
        assert!(skill.join(LOCAL_SOURCE).is_file());
        assert!(!projects.join("two/.agents").exists());
        let listed=execute(&host,&projects,CWD,".agents/skills",AuthorAction::List,||true).unwrap();
        assert_eq!(listed["skills"][0]["authoredSource"]["kind"],"authored-text");
        assert_eq!(listed["skills"][0]["path"],format!("{CWD}/.agents/skills/review"));
        let read=execute(&host,&projects,CWD,".agents/skills",AuthorAction::Read{id:"review".into()},||true).unwrap();
        assert_eq!(read["markdown"],markdown("review"));
        assert!(execute(&host,&projects,CWD,".agents/skills",install_text("review"),||true).is_err());
        assert_eq!(fs::read_to_string(skill.join("SKILL.md")).unwrap(),markdown("review"));
    }
    #[test]
    fn directory_and_zip_use_existing_archive_and_source_receipt(){
        let (_temp,host,projects)=fixture();let workspace=projects.join("one");
        let source=workspace.join("example");fs::create_dir_all(source.join("references")).unwrap();
        fs::write(source.join("SKILL.md"),markdown("draft")).unwrap();
        fs::write(source.join("references/a.md"),"reference").unwrap();
        let preview=execute(&host,&projects,CWD,".agents/skills",AuthorAction::Inspect{source_path:Some("example".into()),markdown:None},||true).unwrap();
        assert_eq!(preview["skills"][0]["id"],"draft");
        assert!(!workspace.join(".agents").exists());
        let installed=execute(&host,&projects,CWD,".agents/skills",AuthorAction::Install{source_path:Some("example".into()),markdown:None,paths:vec!["".into()]},||true).unwrap();
        assert_eq!(installed["installed"],json!(["draft"]));
        assert_eq!(fs::read_to_string(workspace.join(".agents/skills/draft/references/a.md")).unwrap(),"reference");
        assert_eq!(installed["authoredSource"]["path"],"example");
        let mut zip=ZipWriter::new(File::create(workspace.join("example.zip")).unwrap());
        zip.start_file("authored/SKILL.md",SimpleFileOptions::default()).unwrap();
        zip.write_all(markdown("second").as_bytes()).unwrap();zip.finish().unwrap();
        let receipt=execute(&host,&projects,CWD,".agents/skills",AuthorAction::Install{source_path:Some("example.zip".into()),markdown:None,paths:vec![]},||true).unwrap();
        assert_eq!(receipt["installed"],json!(["second"]));
        assert_eq!(receipt["authoredSource"]["version"].as_str().unwrap().len(),64);
    }
    #[test]
    fn symlinks_unmapped_owner_and_retired_turn_do_not_publish(){
        let (_temp,host,projects)=fixture();let workspace=projects.join("one");
        symlink(projects.join("two"),workspace.join("outside")).unwrap();
        assert!(execute(&host,&projects,CWD,".agents/skills",AuthorAction::Install{source_path:Some("outside".into()),markdown:None,paths:vec![]},||true).is_err());
        assert!(execute(&host,&projects,CWD,".agents/skills",AuthorAction::Install{source_path:Some("../two".into()),markdown:None,paths:vec![]},||true).is_err());
        assert!(execute(&host,&projects,"/root",".agents/skills",install_text("unmapped"),||true).is_err());
        assert!(execute(&host,&projects,CWD,".agents/skills",install_text("retired"),||false).is_err());
        assert!(!workspace.join(".agents").exists());
        symlink(projects.join("two"),workspace.join(".agents")).unwrap();
        assert!(execute(&host,&projects,CWD,".agents/skills",install_text("redirected"),||true).is_err());
        assert!(!projects.join("two/skills").exists());
    }
}
