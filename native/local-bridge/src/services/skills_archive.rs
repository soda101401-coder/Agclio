//! Android downloads an ephemeral archive; the Rust service owns the existing
//! guest skill directory, metadata and publication. No second installed catalog.
use super::*;
use std::{collections::{BTreeMap, HashSet}, fs::File, io::Write, os::unix::fs::MetadataExt};
use zip::ZipArchive;

const ARCHIVE_LIMIT: u64 = 256 * 1024 * 1024;
const TOTAL_LIMIT: u64 = 128 * 1024 * 1024;
const FILE_LIMIT: u64 = 32 * 1024 * 1024;
const SOURCE: &str = ".antigem-source.json";
const AUTHORED_SOURCE: &str = ".agclio-local-source.json";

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
    assigned_any_runtime(home,id)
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
            let fm = frontmatter(&String::from_utf8(bytes).map_err(io::Error::other)?);
            let (mut name, description) = (fm.name, fm.description);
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
            if rel.is_empty() || rel == SOURCE || rel == AUTHORED_SOURCE { continue; }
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
pub(super) fn publish(from: &Path, to: &Path, exchange: bool) -> io::Result<()> {
    use std::{ffi::CString, os::unix::ffi::OsStrExt};
    let from = CString::new(from.as_os_str().as_bytes()).map_err(io::Error::other)?;
    let to = CString::new(to.as_os_str().as_bytes()).map_err(io::Error::other)?;
    let result = unsafe { libc::syscall(libc::SYS_renameat2, libc::AT_FDCWD, from.as_ptr(),
        libc::AT_FDCWD, to.as_ptr(), if exchange { 2u32 } else { 1u32 }) };
    if result == 0 { Ok(()) } else { Err(io::Error::last_os_error()) }
}

// The durable plan uses directory identities, not arbitrary paths or names from
// the request. The filesystem exchange can be observed after process death.
#[derive(serde::Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct InstallPlan {
    id: String,
    before: Option<(u64, u64)>,
    after: (u64, u64),
}

const STAGE: &str = ".agclio-stage-v2-";
const CLEAN: &str = ".agclio-clean-v2-";
const PLAN: &str = ".plan.json";
const COMMITTED: &str = ".committed";

fn valid_token(token: &str) -> bool {
    token.len() == 32 && token.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn identity(path: &Path) -> io::Result<Option<(u64, u64)>> {
    match fs::symlink_metadata(path) {
        Ok(meta) if meta.is_dir() => Ok(Some((meta.dev(), meta.ino()))),
        Ok(_) => Err(invalid("Skill transaction directory changed")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

fn sync_dir(path: &Path) -> io::Result<()> { File::open(path)?.sync_all() }

fn sync_tree(path: &Path) -> io::Result<()> {
    for entry in fs::read_dir(path)? {
        let entry = entry?;
        let ty = entry.file_type()?;
        if ty.is_dir() { sync_tree(&entry.path())?; }
        else if !ty.is_file() { return Err(invalid("Unexpected staged file type")); }
    }
    sync_dir(path)
}

fn write_plan(stage: &Path, plans: &[InstallPlan]) -> io::Result<()> {
    let mut file = OpenOptions::new().write(true).create_new(true).mode(0o600)
        .open(stage.join(".plan.tmp"))?;
    file.write_all(&serde_json::to_vec(plans).map_err(io::Error::other)?)?;
    file.sync_all()?;
    fs::rename(stage.join(".plan.tmp"), stage.join(PLAN))?;
    sync_dir(stage)?;
    sync_dir(stage.parent().ok_or_else(|| invalid("Missing transaction parent"))?)
}

fn mark_committed(stage: &Path) -> io::Result<()> {
    let file = OpenOptions::new().write(true).create_new(true).mode(0o600).open(stage.join(COMMITTED))?;
    file.sync_all()?;
    sync_dir(stage)
}

fn retire_stage(dest: &Path, stage: &Path, token: &str) -> io::Result<()> {
    // Move a completely resolved transaction out of the recovery namespace
    // before recursive cleanup. Interrupted cleanup cannot lose its journal
    // while leaving the directory looking like a pending transaction.
    let clean = dest.join(format!("{CLEAN}{token}"));
    publish(stage, &clean, false)?;
    sync_dir(dest)?;
    fs::remove_dir_all(&clean)?;
    sync_dir(dest)
}

fn recover_stage(dest: &Path, stage: &Path, token: &str) -> io::Result<()> {
    if identity(stage)?.is_none() { return Ok(()); }
    let text = match read_small(&stage.join(PLAN), 256 * 1024) {
        Ok(text) => text,
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            // V2 never publishes before a durable plan. Never apply this
            // rule to pre-V2 backups, which may already contain old skills.
            if fs::symlink_metadata(stage.join(COMMITTED)).is_ok() {
                return Err(invalid("Skill transaction lost its plan; backups retained"));
            }
            return retire_stage(dest, stage, token);
        }
        Err(e) => return Err(e),
    };
    let plans: Vec<InstallPlan> = serde_json::from_str(&text).map_err(io::Error::other)?;
    if plans.is_empty() || plans.len() > 300 { return Err(invalid("Invalid skill transaction plan")); }
    let committed = match fs::symlink_metadata(stage.join(COMMITTED)) {
        Ok(meta) if meta.is_file() && meta.len() == 0 => true,
        Ok(_) => return Err(invalid("Invalid skill commit marker")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => false,
        Err(e) => return Err(e),
    };
    let mut ids = HashSet::new();
    let mut rollback = Vec::new();
    // Validate every plan entry before moving anything. On unexpected state
    // keep all backups and require explicit inspection.
    for plan in &plans {
        if !valid_id(&plan.id) || !ids.insert(plan.id.to_ascii_lowercase()) ||
            plan.before == Some(plan.after) {
            return Err(invalid("Invalid skill transaction identity"));
        }
        let target = dest.join(&plan.id);
        let incoming = stage.join(format!("new-{}", plan.id));
        let (a, b) = (identity(&target)?, identity(&incoming)?);
        if a == Some(plan.after) && b == plan.before {
            if !committed { rollback.push((target, incoming, plan.before.is_some())); }
        } else if !committed && a == plan.before && b == Some(plan.after) {
            // Not yet published, or already rolled back.
        } else {
            return Err(invalid("Skill transaction changed externally; backups retained"));
        }
    }
    for (target, incoming, exchange) in rollback.into_iter().rev() {
        publish(&target, &incoming, exchange)?;
        sync_dir(stage)?;
        sync_dir(dest)?;
    }
    retire_stage(dest, stage, token)
}

pub(super) fn recover(home: &Layout, agent: &str) -> io::Result<()> {
    let dest = dir(home, agent, false)?;
    let entries = match fs::read_dir(&dest) {
        Ok(entries) => entries,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(e),
    };
    let mut pending = Vec::new();
    let mut cleanup = Vec::new();
    for (index, entry) in entries.enumerate() {
        if index >= MAX_ENTRIES { return Err(invalid("Too many skill directory entries")); }
        let entry = entry?;
        let name = entry.file_name().to_string_lossy().into_owned();
        if let Some(token) = name.strip_prefix(STAGE).filter(|t| valid_token(t)) {
            pending.push((token.to_owned(), entry.path()));
        } else if name.strip_prefix(CLEAN).is_some_and(valid_token) {
            cleanup.push(entry.path());
        }
    }
    for path in cleanup {
        if identity(&path)?.is_some() { fs::remove_dir_all(&path)?; sync_dir(&dest)?; }
    }
    // One host lock serializes service operations; no new transaction starts
    // before previous transactions are either resolved or reported.
    for (token, path) in pending { recover_stage(&dest, &path, &token)?; }
    Ok(())
}

fn install(snapshot: &mut Snapshot, home: &Layout, req: &Request, skills: Vec<Skill>, authored_source: Option<&Value>) -> io::Result<Value> {
    if skills.is_empty() { return Err(invalid("No selected skills")); }
    let dest = dir(home, &req.agent, true)?;
    recover(home, &req.agent)?;
    if !valid_token(&req.archive) { return Err(invalid("Invalid transaction token")); }
    let stage = dest.join(format!("{STAGE}{}", req.archive));
    fs::DirBuilder::new().recursive(false).create(&stage)?;
    sync_dir(&dest)?;
    let result = (|| -> io::Result<Value> {
        let mut plans = Vec::new();
        let mut remaining = TOTAL_LIMIT;
        for skill in skills {
            if !valid_id(&skill.id) { return Err(invalid("Invalid skill ID")); }
            let target = dest.join(&skill.id);
            let existing = match fs::symlink_metadata(&target) {
                Ok(meta) if meta.is_dir() => {
                    // The explicit replace option applies to skills, not arbitrary
                    // directories or native plugins that happen to share an ID.
                    if !fs::symlink_metadata(target.join("SKILL.md")).is_ok_and(|m| m.is_file()) {
                        return Err(invalid("Refusing to replace a non-skill directory"));
                    }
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
            if req.operation != "install-local" {
                let meta = json!({"repo":req.repo,"ref":req.reference,"path":skill.path,"installed_at":crate::timestamp()});
                let mut file = OpenOptions::new().write(true).create_new(true).open(incoming.join(SOURCE))?;
                file.write_all(&serde_json::to_vec_pretty(&meta).map_err(io::Error::other)?)?;
                file.sync_all()?;
            }
            if let Some(source) = authored_source {
                let mut file = OpenOptions::new().write(true).create_new(true).open(incoming.join(AUTHORED_SOURCE))?;
                file.write_all(&serde_json::to_vec(source).map_err(io::Error::other)?)?;
                file.sync_all()?;
            }
            sync_tree(&incoming)?;
            let after = identity(&incoming)?.ok_or_else(|| invalid("Missing staged skill"))?;
            plans.push(InstallPlan { id: skill.id, before: existing, after });
        }
        write_plan(&stage, &plans)?;
        let mut installed = Vec::new();
        let mut replaced = Vec::new();
        for plan in &plans {
            let target = dest.join(&plan.id);
            let incoming = stage.join(format!("new-{}", plan.id));
            if identity(&target)? != plan.before || identity(&incoming)? != Some(plan.after) {
                return Err(invalid("Skill changed while staging"));
            }
            let swap = plan.before.is_some();
            publish(&incoming, &target, swap)?;
            sync_dir(&stage)?;
            sync_dir(&dest)?;
            if swap { replaced.push(plan.id.clone()); }
            installed.push(plan.id.clone());
        }
        mark_committed(&stage)?;
        Ok(json!({"success":true,"installed":installed,"replaced":replaced}))
    })();
    // The same durable recovery logic handles ordinary failures and process
    // death. A changed or ambiguous filesystem state never deletes backups.
    match recover_stage(&dest, &stage, &req.archive) {
        Ok(()) => result,
        Err(error) => Err(io::Error::other(format!("Skill transaction recovery required; backups retained: {error}"))),
    }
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
    operate_inner(host, home, req, None)
}

pub(super) fn operate_authored(host: &Path, home: &Layout, req: &Request, source: &Value) -> io::Result<Value> {
    if req.operation != "install-local" || req.replace { return Err(invalid("Invalid authored skill installation")); }
    operate_inner(host, home, req, Some(source))
}

fn operate_inner(host: &Path, home: &Layout, req: &Request, authored_source: Option<&Value>) -> io::Result<Value> {
    let local = matches!(req.operation.as_str(), "inspect-local" | "install-local");
    if local {
        if !req.repo.is_empty() || !req.reference.is_empty() || !req.subpath.is_empty() || req.expected_source.is_some() ||
            (req.operation == "install-local" && req.paths.is_empty()) {
            return Err(invalid("Invalid local skill import"));
        }
    } else if !valid_repo(&req.repo) || !valid_path(&req.reference) || !valid_path(&req.subpath) {
        return Err(invalid("Invalid repository source"));
    }
    let dest = dir(home, &req.agent, false)?;
    let mut snapshot = Snapshot::open(host,&req.archive)?;
    let mut skills = snapshot.skills(&req.subpath,if local { "local-skill" } else { &req.repo })?;
    if matches!(req.operation.as_str(), "inspect" | "inspect-local") {
        let mut items = Vec::new();
        for skill in skills {
            let target = dest.join(&skill.id);
            let (exists,same) = match fs::symlink_metadata(&target) {
                Ok(meta) if meta.is_dir() => (true,!local && same_source(source(&target)?.as_ref(),&req.repo,&skill.path)),
                Ok(_) => (true,false),
                Err(e) if e.kind() == io::ErrorKind::NotFound => (false,false),
                Err(e) => return Err(e),
            };
            items.push(json!({"path":skill.path,"id":skill.id,"name":skill.name,"description":skill.description,
                "exists":exists,"same_source":same}));
        }
        return Ok(json!({"success":true,"repo":req.repo,"ref":req.reference,"subpath":req.subpath,
            "skills":items,"plugin_kinds":if local { Vec::new() } else { snapshot.plugin_kinds(&req.subpath) }}));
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
    install(&mut snapshot,home,req,skills,authored_source)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn local_import_publishes_a_real_skill_without_forged_repository() {
        use zip::{ZipWriter, write::SimpleFileOptions};
        let temp=tempfile::tempdir().unwrap(); let root=temp.path();
        let layout=Layout::independent(root);
        fs::create_dir_all(root.join(".extension-staging")).unwrap();
        let token="0123456789abcdef0123456789abcdef";
        let mut zip=ZipWriter::new(File::create(root.join(".extension-staging").join(format!("{token}.zip"))).unwrap());
        zip.start_file("picked/SKILL.md", SimpleFileOptions::default()).unwrap();
        zip.write_all(b"---\nname: review\ndescription: Review files\n---\nCheck the files.").unwrap();
        zip.start_file("picked/references/example.md",SimpleFileOptions::default()).unwrap();zip.write_all(b"example").unwrap();
        zip.finish().unwrap();
        let request=|op:&str,paths:Vec<&str>|serde_json::from_value::<Request>(json!({"operation":op,"container":"","home_identity":"","agent":"shared","archive":token,"paths":paths})).unwrap();
        let preview=operate(root,&layout,&request("inspect-local",vec![])).unwrap();
        assert_eq!(preview["skills"][0]["id"],"review");assert_eq!(preview["skills"][0]["exists"],false);
        assert!(!root.join(SHARED).join("review").exists());
        assert!(operate(root,&layout,&request("install-local",vec![])).is_err());
        let installed=operate(root,&layout,&request("install-local",vec![""])).unwrap();
        assert_eq!(installed["installed"],json!(["review"]));let path=root.join(SHARED).join("review");
        assert!(path.join("SKILL.md").is_file());assert!(path.join("references/example.md").is_file());assert!(!path.join(SOURCE).exists());
        assert!(source_for_update(&layout,"shared","review").is_err());
        assert!(operate(root,&layout,&request("install-local",vec![""])).is_err());
    }
    #[test]
    fn source_and_folder_validation() {
        assert!(valid_path("skills/one"));
        assert!(!valid_path("skills/../one"));
        assert!(!valid_repo("owner/.."));
        assert_eq!(skill_id(" Test skill "), "Test-skill");
    }
    #[test]
    fn pending_transaction_rolls_back_published_replacement() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path();
        let token = "0123456789abcdef0123456789abcdef";
        let stage = root.join(format!("{STAGE}{token}"));
        fs::create_dir(&stage).unwrap();
        let target = root.join("one");
        let incoming = stage.join("new-one");
        fs::create_dir(&target).unwrap();
        fs::create_dir(&incoming).unwrap();
        fs::write(target.join("SKILL.md"), "old").unwrap();
        fs::write(incoming.join("SKILL.md"), "new").unwrap();
        let plan = InstallPlan { id:"one".into(), before:identity(&target).unwrap(), after:identity(&incoming).unwrap().unwrap() };
        write_plan(&stage, &[plan]).unwrap();
        publish(&incoming, &target, true).unwrap();
        recover_stage(root, &stage, token).unwrap();
        assert_eq!(fs::read_to_string(target.join("SKILL.md")).unwrap(), "old");
        assert!(!stage.exists());
    }
    #[test]
    fn committed_transaction_preserves_new_skill() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path();
        let token = "0123456789abcdef0123456789abcdef";
        let stage = root.join(format!("{STAGE}{token}"));
        fs::create_dir(&stage).unwrap();
        let target = root.join("one");
        let incoming = stage.join("new-one");
        fs::create_dir(&incoming).unwrap();
        fs::write(incoming.join("SKILL.md"), "new").unwrap();
        let plan = InstallPlan { id:"one".into(), before:None, after:identity(&incoming).unwrap().unwrap() };
        write_plan(&stage, &[plan]).unwrap();
        publish(&incoming, &target, false).unwrap();
        mark_committed(&stage).unwrap();
        recover_stage(root, &stage, token).unwrap();
        assert_eq!(fs::read_to_string(target.join("SKILL.md")).unwrap(), "new");
        assert!(!stage.exists());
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
