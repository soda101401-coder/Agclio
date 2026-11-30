//! Android downloads an ephemeral archive; the Rust service owns the existing
//! guest skill directory, metadata and publication. No second installed catalog.
use super::*;
use std::{collections::{BTreeMap, HashSet}, fs::File, io::Write, os::unix::fs::MetadataExt};
use zip::ZipArchive;

const ARCHIVE_LIMIT: u64 = 256 * 1024 * 1024;
const TOTAL_LIMIT: u64 = 128 * 1024 * 1024;
const FILE_LIMIT: u64 = 32 * 1024 * 1024;
const SOURCE: &str = ".antigem-source.json";

fn valid_path(s: &str) -> bool {
    s.is_empty() || (s.len() <= 4096 && s.split('/').all(|p| !p.is_empty() && p != "." && p != ".."
        && !p.contains(['\\', ':', '\0', '\n', '\r'])))
}
fn valid_repo(s: &str) -> bool {
    let parts: Vec<_> = s.split('/').collect();
    parts.len() == 2 && parts.iter().all(|p| !p.is_empty() && p.len() <= 100 && *p != "." && *p != ".."
        && p.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b)))
}
fn under(path: &str, base: &str) -> bool {
    base.is_empty() || path == base || path.strip_prefix(base).is_some_and(|tail| tail.starts_with('/'))
}
fn skill_id(s: &str) -> String {
    let mut id = String::new();
    for ch in s.trim().chars() {
        if ch.is_ascii_alphanumeric() || "._-".contains(ch) { id.push(ch); }
        else if !id.ends_with('-') { id.push('-'); }
    }
    let id: String = id.trim_matches(['.', '_', '-']).chars().take(64).collect();
    let id = id.trim_matches(['.', '_', '-']);
    if id.is_empty() { "skill".to_owned() } else { id.to_owned() }
}
fn source(path: &Path) -> io::Result<Option<Value>> {
    if !fs::symlink_metadata(path)?.is_dir() { return Err(invalid("Invalid native skill directory")); }
    match read_small(&path.join(SOURCE), 64 * 1024) {
        Ok(text) => {
            let v: Value = serde_json::from_str(&text).map_err(io::Error::other)?;
            if !v["repo"].as_str().is_some_and(valid_repo) || !v["ref"].as_str().is_some_and(valid_path)
                || !v["path"].as_str().is_some_and(valid_path) { return Err(invalid("Invalid existing source")); }
            Ok(Some(v))
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}
fn same_source(value: Option<&Value>, repo: &str, path: &str) -> bool {
    value.is_some_and(|v| v["repo"].as_str().is_some_and(|r| r.eq_ignore_ascii_case(repo)) && v["path"] == path)
}
fn assigned(home: &Layout, id: &str) -> io::Result<bool> {
    for agent in AGENTS { if owned_link(home, agent, id)? { return Ok(true); } }
    Ok(false)
}
pub(super) fn source_for_update(home: &Layout, agent: &str, id: &str) -> io::Result<Value> {
    if !valid_id(id) { return Err(invalid("Invalid skill ID")); }
    if agent != "shared" && owned_link(home, agent, id)? { return Err(invalid("Update the shared skill in its library")); }
    source(&dir(home, agent, false)?.join(id))?.ok_or_else(|| invalid("Skill has no GitHub source"))
}
pub(super) fn remove(home: &Layout, agent: &str, id: &str) -> io::Result<()> {
    if !valid_id(id) { return Err(invalid("Invalid skill ID")); }
    if agent == "shared" && assigned(home, id)? { return Err(invalid("Disable the skill for all Agents first")); }
    let target = dir(home, agent, false)?.join(id);
    if agent != "shared" && owned_link(home, agent, id)? { return fs::remove_file(target); }
    if !fs::symlink_metadata(&target)?.is_dir() || !fs::symlink_metadata(target.join("SKILL.md"))?.is_file() {
        return Err(invalid("Refusing to remove an unknown directory or native plugin"));
    }
    fs::remove_dir_all(target)
}

struct Skill { path: String, id: String, name: String, description: String }
struct Snapshot { zip: ZipArchive<File>, files: BTreeMap<String, (usize, u64)> }

impl Snapshot {
    fn open(host: &Path, token: &str) -> io::Result<Self> {
        if token.len() != 32 || !token.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
            return Err(invalid("Invalid archive staging token"));
        }
        let root = checked_dir(&fs::canonicalize(host)?, Path::new(".extension-staging"), false)?;
        let file = OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(root.join(format!("{token}.zip")))?;
        let meta = file.metadata()?;
        if !meta.is_file() || meta.nlink() != 1 || meta.len() > ARCHIVE_LIMIT { return Err(invalid("Invalid archive")); }
        let mut zip = ZipArchive::new(file).map_err(io::Error::other)?;
        if zip.len() > 100_000 { return Err(invalid("Repository archive too large")); }
        let mut files = BTreeMap::new();
        let mut first: Option<String> = None;
        for i in 0..zip.len() {
            let entry = zip.by_index(i).map_err(io::Error::other)?;
            if entry.enclosed_name().is_none() || entry.name().contains('\\') { return Err(invalid("Unsafe archive path")); }
            let (root, path) = entry.name().split_once('/').ok_or_else(|| invalid("Missing archive root"))?;
            if root.is_empty() || !valid_path(root) || !valid_path(path.trim_end_matches('/'))
                || first.as_deref().is_some_and(|old| old != root) { return Err(invalid("Unsafe archive root")); }
            if first.is_none() { first = Some(root.into()); }
            if entry.is_dir() || path.is_empty() { continue; }
            // Do not import archive symlinks or special files.
            if entry.unix_mode().is_some_and(|m| m & 0o170000 != 0 && m & 0o170000 != 0o100000) { continue; }
            if files.insert(path.to_owned(), (i, entry.size())).is_some() { return Err(invalid("Duplicate archive path")); }
        }
        Ok(Self { zip, files })
    }
    fn skills(&mut self, prefix: &str, repo: &str) -> io::Result<Vec<Skill>> {
        let mut directories: Vec<String> = self.files.keys().filter_map(|p| {
            let d = if p == "SKILL.md" { "" } else { p.strip_suffix("/SKILL.md")? };
            (under(d, prefix) && !d.split('/').any(|p| matches!(p, ".git" | "node_modules"))).then(|| d.to_owned())
        }).collect();
        directories.sort();
        let mut selected: Vec<String> = Vec::new();
        for d in directories {
            if !selected.iter().any(|p| under(&d,p)) { selected.push(d); }
        }
        if selected.len() > 300 { return Err(invalid("Too many skills; select a repository subfolder")); }
        let mut skills = Vec::new();
        let mut used = HashSet::new();
        for path in selected {
            let file = if path.is_empty() { "SKILL.md".to_owned() } else { format!("{path}/SKILL.md") };
            let (index, size) = self.files[&file];
            if size > 64 * 1024 { return Err(invalid("Skill metadata too large")); }
            let mut bytes = Vec::new();
            self.zip.by_index(index).map_err(io::Error::other)?.take(size + 1).read_to_end(&mut bytes)?;
            if bytes.len() as u64 != size { return Err(invalid("Invalid skill metadata size")); }
            let (mut name, description) = frontmatter(&String::from_utf8(bytes).map_err(io::Error::other)?);
            let base = if path.is_empty() {
                if name.is_empty() { repo.rsplit('/').next().unwrap_or("skill") } else { &name }
            } else { path.rsplit('/').next().unwrap_or("skill") };
            let base = skill_id(base);
            let mut id = base.clone();
            let mut n = 2;
            while !used.insert(id.to_ascii_lowercase()) {
                let suffix = format!("-{n}");
                id = format!("{}{}", &base[..base.len().min(64 - suffix.len())], suffix);
                n += 1;
            }
            if name.is_empty() { name = id.clone(); }
            skills.push(Skill { path, id, name, description });
        }
        Ok(skills)
    }
    fn plugin_kinds(&self, sub: &str) -> Vec<&'static str> {
        let has = |p: &str| self.files.contains_key(&if sub.is_empty() { p.to_owned() } else { format!("{sub}/{p}") });
        let mut result = Vec::new();
        if has(".claude-plugin/marketplace.json") { result.push("claude-marketplace"); }
        if has(".claude-plugin/plugin.json") { result.push("claude-plugin"); }
        if has(".codex-plugin/plugin.json") || has(".agents/plugins/marketplace.json") { result.push("codex-plugin"); }
        if has("plugin.json") { result.push("agy-plugin"); }
        result
    }
    fn extract(&mut self, prefix: &str, dest: &Path, remaining: &mut u64, skill: bool) -> io::Result<()> {
        let mut count = 0;
        for (path, &(index,size)) in &self.files {
            if !under(path, prefix) { continue; }
            let rel = if prefix.is_empty() { path.as_str() } else { path.strip_prefix(prefix).unwrap_or_default().trim_start_matches('/') };
            if rel.is_empty() || rel == SOURCE { continue; }
            count += 1;
            if count > 2000 || size > FILE_LIMIT || size > *remaining { return Err(invalid("Skill extraction exceeds limits")); }
            *remaining -= size;
            let path = Path::new(rel);
            let parent = checked_dir(dest, path.parent().ok_or_else(|| invalid("Invalid entry"))?, true)?;
            let target = parent.join(path.file_name().ok_or_else(|| invalid("Invalid entry"))?);
            let mut out = OpenOptions::new().write(true).create_new(true).custom_flags(libc::O_NOFOLLOW).open(target)?;
            let written = io::copy(&mut self.zip.by_index(index).map_err(io::Error::other)?.take(size + 1), &mut out)?;
            if written != size { return Err(invalid("Invalid archive entry size")); }
            out.sync_all()?;
        }
        if count == 0 { return Err(invalid("Selected repository folder is empty")); }
        if skill && !fs::symlink_metadata(dest.join("SKILL.md"))?.is_file() { return Err(invalid("Missing SKILL.md")); }
        Ok(())
    }
}

// Exclusive rename or atomic exchange, never delete an old folder before its
// replacement exists. Android's supported Linux filesystems must support renameat2.
fn publish(from: &Path, to: &Path, exchange: bool) -> io::Result<()> {
    use std::{ffi::CString, os::unix::ffi::OsStrExt};
    let from = CString::new(from.as_os_str().as_bytes()).map_err(io::Error::other)?;
    let to = CString::new(to.as_os_str().as_bytes()).map_err(io::Error::other)?;
    let result = unsafe { libc::syscall(libc::SYS_renameat2, libc::AT_FDCWD, from.as_ptr(),
        libc::AT_FDCWD, to.as_ptr(), if exchange { 2u32 } else { 1u32 }) };
    if result == 0 { Ok(()) } else { Err(io::Error::last_os_error()) }
}

fn install(snapshot: &mut Snapshot, home: &Layout, req: &Request, skills: Vec<Skill>) -> io::Result<Value> {
    if skills.is_empty() { return Err(invalid("No selected skills")); }
    let dest = dir(home, &req.agent, true)?;
    let stage = dest.join(format!(".agclio-stage-{}", req.archive));
    fs::create_dir(&stage)?;
    let result = (|| -> io::Result<Value> {
        let mut plans = Vec::new();
        let mut remaining = TOTAL_LIMIT;
        for skill in skills {
            if !valid_id(&skill.id) { return Err(invalid("Invalid skill ID")); }
            let target = dest.join(&skill.id);
            let existing = match fs::symlink_metadata(&target) {
                Ok(meta) if meta.is_dir() => {
                    let old = source(&target)?;
                    if req.operation == "update" && old.as_ref() != req.expected_source.as_ref() {
                        return Err(invalid("Source changed; refresh before updating"));
                    }
                    if !same_source(old.as_ref(), &req.repo, &skill.path)
                        && (!req.replace || req.agent == "shared" && assigned(home, &skill.id)?) {
                        return Err(invalid("Different skill uses this ID; detach or explicitly replace it"));
                    }
                    Some((meta.dev(),meta.ino()))
                }
                Ok(_) => return Err(invalid("Refusing to replace native link or file")),
                Err(e) if e.kind() == io::ErrorKind::NotFound && req.operation != "update" => None,
                Err(e) => return Err(e),
            };
            let incoming = stage.join(format!("new-{}", skill.id));
            fs::create_dir(&incoming)?;
            snapshot.extract(&skill.path, &incoming, &mut remaining, true)?;
            let meta = json!({"repo":req.repo,"ref":req.reference,"path":skill.path,"installed_at":crate::timestamp()});
            let mut file = OpenOptions::new().write(true).create_new(true).open(incoming.join(SOURCE))?;
            file.write_all(&serde_json::to_vec_pretty(&meta).map_err(io::Error::other)?)?;
            file.sync_all()?;
            plans.push((skill.id,target,incoming,existing));
        }
        let mut done: Vec<(PathBuf,PathBuf,bool)> = Vec::new();
        let mut installed = Vec::new();
        let mut replaced = Vec::new();
        for (id,target,incoming,existing) in plans {
            let current = match fs::symlink_metadata(&target) {
                Ok(meta) if meta.is_dir() => Some((meta.dev(),meta.ino())),
                Err(e) if e.kind() == io::ErrorKind::NotFound => None,
                _ => Some((0,0)),
            };
            let swap = existing.is_some();
            let attempt = if current == existing { publish(&incoming,&target,swap) }
                else { Err(invalid("Skill changed while staging")) };
            if let Err(e) = attempt {
                let mut rollback = true;
                for (old_in,old_target,old_swap) in done.iter().rev() {
                    if publish(old_target,old_in,*old_swap).is_err() { rollback = false; }
                }
                return if rollback { Err(e) } else { Err(io::Error::other("Skill rollback incomplete; backups retained")) };
            }
            done.push((incoming,target,swap));
            if swap { replaced.push(id.clone()); }
            installed.push(id);
        }
        Ok(json!({"success":true,"installed":installed,"replaced":replaced}))
    })();
    if !result.as_ref().err().is_some_and(|e| e.to_string().contains("backups retained")) {
        fs::remove_dir_all(&stage)?;
    }
    result
}

fn plugin_stage(home: &Layout, token: &str, create: bool) -> io::Result<PathBuf> {
    if token.len() != 32 || !token.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
        return Err(invalid("Invalid plugin staging token"));
    }
    let root = checked_dir(&home.home, Path::new(".agclio/plugin-staging"), create)?;
    Ok(root.join(token))
}

pub(super) fn stage_plugin(host: &Path, home: &Layout, req: &Request) -> io::Result<Value> {
    use std::os::unix::fs::DirBuilderExt;
    if req.agent != "agy" || !valid_repo(&req.repo) || !valid_path(&req.reference) || !valid_path(&req.subpath) {
        return Err(invalid("Invalid plugin source"));
    }
    let mut snapshot = Snapshot::open(host, &req.archive)?;
    let stage = plugin_stage(home, &req.archive, true)?;
    fs::DirBuilder::new().mode(0o700).create(&stage)?;
    let result = (|| {
        // Preserve the original Go folder naming for plugins without a manifest name.
        let name = skill_id(if req.subpath.is_empty() {
            req.repo.rsplit('/').next().unwrap_or("plugin")
        } else { req.subpath.rsplit('/').next().unwrap_or("plugin") });
        let dest = stage.join(&name);
        fs::create_dir(&dest)?;
        let mut remaining = TOTAL_LIMIT;
        snapshot.extract(&req.subpath, &dest, &mut remaining, false)?;
        Ok(json!({"success":true,"path":home.visible_home.join(".agclio/plugin-staging").join(&req.archive).join(name)}))
    })();
    if result.is_err() { let _ = fs::remove_dir_all(&stage); }
    result
}

pub(super) fn cleanup_plugin(home: &Layout, req: &Request) -> io::Result<Value> {
    if req.agent != "agy" { return Err(invalid("Invalid plugin Agent")); }
    let stage = plugin_stage(home, &req.archive, false)?;
    match fs::symlink_metadata(&stage) {
        Ok(meta) if meta.is_dir() => fs::remove_dir_all(stage)?,
        Ok(_) => return Err(invalid("Invalid staged plugin directory")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {},
        Err(e) => return Err(e),
    }
    Ok(json!({"success":true}))
}

pub(super) fn operate(host: &Path, home: &Layout, req: &Request) -> io::Result<Value> {
    if !valid_repo(&req.repo) || !valid_path(&req.reference) || !valid_path(&req.subpath) {
        return Err(invalid("Invalid repository source"));
    }
    let dest = dir(home, &req.agent, false)?;
    let mut snapshot = Snapshot::open(host,&req.archive)?;
    let mut skills = snapshot.skills(&req.subpath,&req.repo)?;
    if req.operation == "inspect" {
        let mut items = Vec::new();
        for skill in skills {
            let target = dest.join(&skill.id);
            let (exists,same) = match fs::symlink_metadata(&target) {
                Ok(meta) if meta.is_dir() => (true,same_source(source(&target)?.as_ref(),&req.repo,&skill.path)),
                Ok(_) => (true,false),
                Err(e) if e.kind() == io::ErrorKind::NotFound => (false,false),
                Err(e) => return Err(e),
            };
            items.push(json!({"path":skill.path,"id":skill.id,"name":skill.name,"description":skill.description,
                "exists":exists,"same_source":same}));
        }
        return Ok(json!({"success":true,"repo":req.repo,"ref":req.reference,"subpath":req.subpath,
            "skills":items,"plugin_kinds":snapshot.plugin_kinds(&req.subpath)}));
    }
    if req.operation == "update" {
        let expected = source_for_update(home,&req.agent,&req.id)?;
        if Some(&expected) != req.expected_source.as_ref() || expected["repo"] != req.repo || expected["ref"] != req.reference {
            return Err(invalid("Skill source changed; refresh before updating"));
        }
        let path = expected["path"].as_str().ok_or_else(|| invalid("Missing source path"))?;
        skills.retain(|s| s.path == path);
        if skills.len() != 1 { return Err(invalid("Original skill folder not found")); }
        skills[0].id = req.id.clone();
    } else if !req.paths.is_empty() {
        let wanted: HashSet<_> = req.paths.iter().collect();
        skills.retain(|s| wanted.contains(&s.path));
        if skills.len() != wanted.len() { return Err(invalid("Selected skill folder not found")); }
    }
    install(&mut snapshot,home,req,skills)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn source_and_folder_validation() {
        assert!(valid_path("skills/one"));
        assert!(!valid_path("skills/../one"));
        assert!(!valid_repo("owner/.."));
        assert_eq!(skill_id(" Test skill "), "Test-skill");
    }
    #[test]
    fn removal_preserves_assigned_library() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path();
        let skill = home.join(SHARED).join("one");
        let layout = Layout::independent(home);
        fs::create_dir_all(&skill).unwrap();
        fs::write(skill.join("SKILL.md"), "---\nname: one\n---").unwrap();
        assign(&layout,"codex","one",true).unwrap();
        assert!(remove(&layout,"shared","one").is_err());
        remove(&layout,"codex","one").unwrap();
        assert!(skill.is_dir());
        remove(&layout,"shared","one").unwrap();
        assert!(!skill.exists());
    }
}
