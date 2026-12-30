use super::store::dsh_package::require_supported as require_supported_dsh;
use super::{store::{Key, Store, entrypoint_for, is_valid_segment, require_executable}, workspace::ToolWorkspace};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    fs::{self, File, Metadata, OpenOptions},
    io::{self, BufReader, Read},
    os::{fd::AsRawFd, unix::{ffi::OsStrExt, fs::{PermissionsExt, symlink}}},
    path::{Component, Path, PathBuf},
};

const CLI_HOME: &str = ".local/share/agclio/cli";
const SOURCE_MARKER: &str = ".agclio-source-sha256";

pub(super) struct ImportRequest {
    home: PathBuf,
    target: String,
    version: String,
    entry: String,
    generation: String,
    pub(super) termux: Option<TermuxLauncher>,
    pub(super) store_guest_root: Option<String>,
}

impl ImportRequest {
    pub(super) fn from_release(home: PathBuf,
        release: super::store::CliRelease) -> io::Result<Self> {
        let mut bytes = [0u8; 16];
        File::open("/dev/urandom")?.read_exact(&mut bytes)?;
        bytes[6] = (bytes[6] & 0x0f) | 0x40;
        bytes[8] = (bytes[8] & 0x3f) | 0x80;
        let id = hex::encode(bytes);
        let generation = format!("{}-{}-{}-{}-{}", &id[..8], &id[8..12], &id[12..16], &id[16..20], &id[20..]);
        Ok(Self {
            home,
            target: release.directory.parent().and_then(Path::file_name)
                .and_then(|name| name.to_str()).ok_or_else(|| invalid("Missing component target"))?.to_owned(),
            version: release.version,
            entry: release.entry.to_str().ok_or_else(|| invalid("Invalid component entrypoint"))?.to_owned(),
            generation,
            termux: None,
            store_guest_root: None,
        })
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct TermuxLauncher {
    shell: PathBuf,
    loader: PathBuf,
    library_dir: PathBuf,
    audit: Option<PathBuf>,
}

impl TermuxLauncher {
    pub(super) fn available(&self) -> bool {
        self.loader.is_file() && self.audit.as_ref().is_none_or(|path| path.is_file())
    }

    fn script(&self, executable: &Path) -> String {
        fn quote(value: &Path) -> String {
            format!("'{}'", value.to_string_lossy().replace('\'', "'\\''"))
        }
        let audit = self.audit.as_ref().map(|path|
            format!("export LD_AUDIT={}; ", quote(path))).unwrap_or_default();
        format!("#!{}\nunset LD_PRELOAD LD_AUDIT; {audit}exec {} '--library-path' {} {} \"$@\"\n",
            self.shell.display(), quote(&self.loader), quote(&self.library_dir), quote(executable))
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct ImportedCli {
    pub version: String,
    pub reused: bool,
    pub activated: bool,
    // Relative to the target HOME, so the same result works for Termux and guest Linux.
    pub payload: PathBuf,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct ExistingCli {
    pub path: PathBuf,
    pub executable: String,
    pub version: Option<String>,
}

impl ExistingCli {
    pub(super) fn compatible(&self, tool: &str, query: &super::store::CliReleaseQuery,
        loader_available: bool) -> bool {
        if require_executable(&self.path).is_err() { return false; }
        if query.version.as_ref().is_some_and(|v| self.version.as_ref() != Some(v)) { return false; }
        if tool == "dsh" && self.path.ends_with("bin/dsh") && self.path.parent().and_then(Path::parent)
            .is_some_and(|package| require_supported_dsh(package, self.version.as_deref()).is_err()) {
            return false;
        }
        let standalone = tool == "codex" && self.path.parent().and_then(Path::file_name).is_some_and(|name| name == "bin")
            && self.path.ancestors().any(|parent| parent.ends_with(".codex/packages/standalone") || parent.ends_with(CLI_HOME));
        let elf = match super::extract::read_cli_elf(&self.path) {
            Ok(elf) => elf,
            Err(_) => {
                // User-installed CLI scripts are valid external entries, but
                // an unreadable or incompatible ELF is not a shell script.
                let mut magic = [0u8; 2];
                return !standalone && File::open(&self.path).and_then(|mut file| file.read_exact(&mut magic)).is_ok()
                    && magic == *b"#!";
            }
        };
        if !elf.compatible(&query.abi, &query.libc, query.allow_glibc_loader && loader_available) {
            return false;
        }
        if standalone {
            let Some(package) = self.path.parent().and_then(Path::parent) else { return false; };
            return super::sources::require_codex_package(package, None, elf.codex_target()).is_ok();
        }
        true
    }
}

#[derive(Deserialize)]
pub(super) struct CaptureRequest {
    source: PathBuf,
    #[serde(default)]
    target: Option<String>,
    #[serde(default)]
    version: Option<String>,
    #[serde(default)]
    activate: bool,
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

// Same POSIX record lock used by Android's existing LinuxPreparationGate.
// The component worker holds it only while publishing the imported generation.
pub(super) fn preparation_lock(path: &Path) -> io::Result<File> {
    let file = OpenOptions::new().read(true).write(true).create(true).truncate(false).open(path)?;
    let mut lock: libc::flock = unsafe { std::mem::zeroed() };
    lock.l_type = libc::F_WRLCK as _;
    lock.l_whence = libc::SEEK_SET as _;
    loop {
        if unsafe { libc::fcntl(file.as_raw_fd(), libc::F_SETLKW, &lock) } == 0 {
            return Ok(file);
        }
        let error = io::Error::last_os_error();
        if error.kind() != io::ErrorKind::Interrupted { return Err(error); }
    }
}

fn canonical_directory(path: &Path) -> io::Result<()> {
    if path.is_absolute() && path.canonicalize()? == path && path.is_dir() {
        Ok(())
    } else {
        Err(invalid("CLI directory was redirected"))
    }
}

fn copy_package(source: &Path, destination: &Path, root: &Path) -> io::Result<()> {
    fs::create_dir(destination)?;
    for item in fs::read_dir(source)? {
        let item = item?;
        let path = item.path();
        let out = destination.join(item.file_name());
        let kind = item.file_type()?;
        if kind.is_dir() {
            copy_package(&path, &out, root)?;
        } else if kind.is_file() {
            let executable = item.metadata()?.permissions().mode() & 0o100 != 0;
            fs::copy(&path, &out)?;
            fs::set_permissions(&out, fs::Permissions::from_mode(if executable { 0o700 } else { 0o600 }))?;
        } else if kind.is_symlink() {
            let link = fs::read_link(&path)?;
            let relative = path.strip_prefix(root).map_err(io::Error::other)?;
            let mut depth = relative.components().count() - 1;
            for part in link.components() {
                match part {
                    Component::Normal(_) => depth += 1,
                    Component::CurDir => {}
                    Component::ParentDir if depth > 0 => depth -= 1,
                    _ => return Err(invalid("Unsafe component symlink")),
                }
            }
            if !path.canonicalize()?.starts_with(root) {
                return Err(invalid("Unsafe component symlink"));
            }
            symlink(link, out)?;
        } else {
            return Err(invalid("Unsupported component entry"));
        }
    }
    Ok(())
}

fn identical_package(left: &Path, right: &Path) -> io::Result<bool> {
    let mut right_count = fs::read_dir(right)?.count();
    for item in fs::read_dir(left)? {
        let item = item?;
        let from = item.path();
        let to = right.join(item.file_name());
        let from_meta = from.symlink_metadata()?;
        let to_meta = to.symlink_metadata()?;
        let same = if from_meta.file_type() != to_meta.file_type() {
            false
        } else if from_meta.is_dir() {
            identical_package(&from, &to)?
        } else if from_meta.is_symlink() {
            fs::read_link(&from)? == fs::read_link(&to)?
        } else {
            equal_files(&from, &from_meta, &to, &to_meta)?
        };
        if !same {
            return Ok(false);
        }
        let Some(remaining) = right_count.checked_sub(1) else { return Ok(false) };
        right_count = remaining;
    }
    Ok(right_count == 0)
}

fn equal_files(left: &Path, left_meta: &Metadata, right: &Path, right_meta: &Metadata) -> io::Result<bool> {
    if !left_meta.is_file() || left_meta.len() != right_meta.len()
        || (left_meta.permissions().mode() ^ right_meta.permissions().mode()) & 0o100 != 0 {
        return Ok(false);
    }
    let mut left = BufReader::new(File::open(left)?);
    let mut right = BufReader::new(File::open(right)?);
    let mut len = left_meta.len();
    let mut first = [0; 8192];
    let mut second = [0; 8192];
    while len > 0 {
        let count = len.min(first.len() as u64) as usize;
        left.read_exact(&mut first[..count])?;
        right.read_exact(&mut second[..count])?;
        if first[..count] != second[..count] {
            return Ok(false);
        }
        len -= count as u64;
    }
    Ok(true)
}

fn hash_file(path: &Path, hash: &mut Sha256) -> io::Result<()> {
    let mut file = File::open(path)?;
    let mut buffer = [0u8; 128 * 1024];
    loop {
        let count = file.read(&mut buffer)?;
        if count == 0 { return Ok(()); }
        hash.update(&buffer[..count]);
    }
}

fn package_entries(root: &Path, dir: &Path, entries: &mut Vec<PathBuf>) -> io::Result<()> {
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let path = entry.path();
        if path == root.join(SOURCE_MARKER) { continue; }
        if entry.file_type()?.is_dir() {
            package_entries(root, &path, entries)?;
        }
        entries.push(path);
    }
    Ok(())
}

// Preserve the original local-Codex package identity, including path order,
// entry types and executable bits. The marker is not part of its own digest.
fn package_digest(root: &Path) -> io::Result<String> {
    fn field(hash: &mut Sha256, value: &[u8]) {
        hash.update(value);
        hash.update([0]);
    }
    let mut entries = Vec::new();
    package_entries(root, root, &mut entries)?;
    entries.sort_by(|a, b| a.as_os_str().as_bytes().cmp(b.as_os_str().as_bytes()));
    let mut hash = Sha256::new();
    for path in entries {
        let relative = path.strip_prefix(root).map_err(io::Error::other)?;
        field(&mut hash, relative.as_os_str().as_bytes());
        let metadata = path.symlink_metadata()?;
        if metadata.file_type().is_symlink() {
            field(&mut hash, b"link");
            field(&mut hash, fs::read_link(&path)?.as_os_str().as_bytes());
        } else if metadata.is_dir() {
            field(&mut hash, b"directory");
        } else if metadata.is_file() {
            field(&mut hash, if metadata.permissions().mode() & 0o100 != 0 { b"executable" } else { b"file" });
            field(&mut hash, metadata.len().to_string().as_bytes());
            hash_file(&path, &mut hash)?;
        } else {
            return Err(invalid("Unsupported component entry"));
        }
    }
    Ok(hex::encode(hash.finalize()))
}

fn codex_metadata_target(target: &str) -> &'static str {
    if target.starts_with("linux-x64") || target.starts_with("android-x64") {
        "x86_64-unknown-linux-musl"
    } else {
        "aarch64-unknown-linux-musl"
    }
}

// An unchanged managed import is already a repository release. Capture it by
// identity rather than copying the same package into a second local-* release.
fn retained_import(store: &Store, tool: &str, executable: &Path) -> Option<String> {
    let entry = if tool == "codex" && executable.parent()?.file_name()? == "bin" {
        PathBuf::from("bin/codex")
    } else if tool == "dsh" && executable.parent()?.file_name()? == "bin" {
        PathBuf::from("bin/dsh")
    } else { PathBuf::from(tool) };
    let package = executable.ancestors().nth(entry.components().count())?;
    if package.file_name()? != "package" || package.join(&entry) != executable {
        return None;
    }
    let version_dir = package.parent()?.parent()?;
    let version = version_dir.file_name()?.to_str()?;
    if !is_valid_segment(version) || version_dir.parent()?.file_name()? != tool
        || !version_dir.parent()?.parent()?.ends_with(CLI_HOME) {
        return None;
    }
    let component = store.root.join(tool).canonicalize().ok()?;
    for target in fs::read_dir(&component).ok()?.flatten() {
        if !target.file_type().is_ok_and(|kind| kind.is_dir()) { continue; }
        let release = target.path().join(version);
        if canonical_directory(&release).is_err() {
            continue;
        }
        let entry_ok = if tool == "dsh" {
            super::store::inspect_dsh_release(&release).is_some_and(|selected| selected == entry)
        } else {
            super::store::inspect_cli_release(&release, tool, version)
                .is_some_and(|(selected, _)| selected == entry)
        };
        if !entry_ok {
            continue;
        }
        if identical_package(&release, package).unwrap_or(false) {
            return Some(version.to_owned());
        }
    }
    None
}

fn read_dsh_package_version(package_root: &Path) -> Option<String> {
    let pkg = package_root.join("node_modules/@deepseek-ai/dsh/package.json");
    let raw = fs::read_to_string(pkg).ok()?;
    #[derive(Deserialize)]
    struct Pkg { version: Option<String> }
    serde_json::from_str::<Pkg>(&raw).ok()?.version.filter(|v| is_valid_segment(v))
}

fn capture_dsh(store: &Store, request: CaptureRequest) -> io::Result<String> {
    let source = request.source.canonicalize()?;
    let source_dir = if source.is_dir()
        && source.join("node_modules/@deepseek-ai/dsh/package.json").is_file()
    {
        source
    } else if source.is_file()
        && source.parent().and_then(Path::file_name).is_some_and(|name| name == "bin")
        && source.parent().and_then(Path::parent)
            .is_some_and(|root| root.join("node_modules/@deepseek-ai/dsh/package.json").is_file())
    {
        source.parent().unwrap().parent().unwrap().to_path_buf()
    } else {
        return Err(invalid("仅支持采集自包含的 DSH 安装包；请先通过 Agclio 重新安装或更新 DSH 以写入公共仓库"));
    };
    canonical_directory(&source_dir)?;
    let bin = source_dir.join("bin/dsh");
    require_executable(&bin)?;
    let target = request.target
        .filter(|t| is_valid_segment(t))
        .unwrap_or_else(|| super::store::TOOL_TARGET.to_owned());
    require_supported_dsh(&source_dir, request.version.as_deref())?;
    let work = ToolWorkspace::open_wait(store, "dsh")?;
    if !request.activate {
        if let Some(version) = retained_import(store, "dsh", &bin) {
            return Ok(version);
        }
    }
    let stage = work.create_stage_dir()?;
    let package = stage.join("package");
    let result = (|| {
        copy_package(&source_dir, &package, &source_dir)?;
        require_executable(&package.join("bin/dsh"))?;
        if !package.join("node_modules/@deepseek-ai/dsh/package.json").is_file() {
            return Err(invalid("Incomplete DSH package"));
        }
        let digest = package_digest(&package)?;
        let requested_version = request.version
            .filter(|v| is_valid_segment(v))
            .or_else(|| read_dsh_package_version(&package))
            .unwrap_or_else(|| format!("local-{}", &digest[..10]));
        require_supported_dsh(&package, Some(&requested_version))?;
        let mut key = Key { name: "dsh".into(), target: target.clone(), version: requested_version };
        let mut dest = store.release_dir(&key)?;
        if dest.symlink_metadata().is_ok() {
            let same = fs::read_to_string(dest.join(SOURCE_MARKER))
                .ok()
                .is_some_and(|m| m.trim() == digest)
                && package_digest(&dest).ok().as_deref() == Some(digest.as_str());
            if same {
                if request.activate {
                    store.activate(&key)?;
                    let _ = store.prune_other_versions(&key);
                }
                return Ok(key.version);
            }
            key.version = format!("local-{}", &digest[..10]);
            dest = store.release_dir(&key)?;
            if dest.symlink_metadata().is_ok() {
                let existing = package_digest(&dest)?;
                if existing != digest {
                    return Err(invalid("Local DSH release content differs"));
                }
                if request.activate {
                    store.activate(&key)?;
                    let _ = store.prune_other_versions(&key);
                }
                return Ok(key.version);
            }
        }
        let marker = package.join(SOURCE_MARKER);
        match fs::remove_file(&marker) {
            Ok(()) => {}
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }
        fs::write(&marker, format!("{digest}\n"))?;
        fs::create_dir_all(dest.parent().ok_or_else(|| invalid("Missing component target"))?)?;
        fs::rename(&package, &dest)?;
        if request.activate {
            store.activate(&key)?;
            let _ = store.prune_other_versions(&key);
        }
        Ok(key.version)
    })();
    let _ = fs::remove_dir_all(stage);
    result
}

/// Capture executable content only. The repository lock and immutable release
/// layout are shared with normal downloads; capture never changes selection.
pub(super) fn capture_cli(store: &Store, tool: &str, request: CaptureRequest) -> io::Result<String> {
    if tool == "dsh" {
        return capture_dsh(store, request);
    }
    let executable = request.source.canonicalize()?;
    let elf = super::extract::read_cli_elf(&executable)?;
    let target = elf.repository_target();
    let work = ToolWorkspace::open_wait(store, tool)?;
    if let Some(version) = retained_import(store, tool, &executable) {
        return Ok(version);
    }
    let source = if tool == "codex" {
        executable.parent().filter(|dir| dir.file_name().is_some_and(|name| name == "bin"))
            .and_then(Path::parent).ok_or_else(|| invalid("Expected standalone Codex package"))?.to_path_buf()
    } else {
        executable
    };
    let stage = work.create_stage_dir()?;
    let package = stage.join("package");
    let result = (|| {
        let digest = if tool == "codex" {
            super::sources::require_codex_package(&source, None, elf.codex_target())?;
            copy_package(&source, &package, &source)?;
            super::sources::require_codex_package(&package, None, elf.codex_target())?;
            package_digest(&package)?
        } else {
            require_executable(&source)?;
            fs::create_dir(&package)?;
            let bin = package.join(tool);
            fs::copy(&source, &bin)?;
            fs::set_permissions(&bin, fs::Permissions::from_mode(0o700))?;
            let mut hash = Sha256::new();
            hash_file(&bin, &mut hash)?;
            hex::encode(hash.finalize())
        };
        let version = if tool == "codex" { format!("local-{digest}") }
            else { format!("local-{}", &digest[..10]) };
        let key = Key { name: tool.into(), target: target.into(), version: version.clone() };
        let dest = store.release_dir(&key)?;
        if dest.symlink_metadata().is_ok() {
            let marker = fs::read_to_string(dest.join(SOURCE_MARKER))?;
            if marker.trim() != digest { return Err(invalid("Local release identity differs")); }
            let existing = if tool == "codex" {
                super::sources::require_codex_package(&dest, None, codex_metadata_target(&key.target))?;
                package_digest(&dest)?
            } else {
                let mut hash = Sha256::new();
                let bin = dest.join(tool);
                require_executable(&bin)?;
                hash_file(&bin, &mut hash)?;
                hex::encode(hash.finalize())
            };
            if existing != digest { return Err(invalid("Local release content differs")); }
            return Ok(version);
        }
        let marker = package.join(SOURCE_MARKER);
        match fs::remove_file(&marker) {
            Ok(()) => {}
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }
        fs::write(&marker, format!("{digest}\n"))?;
        fs::create_dir_all(dest.parent().ok_or_else(|| invalid("Missing component target"))?)?;
        fs::rename(&package, dest)?;
        Ok(version)
    })();
    let _ = fs::remove_dir_all(stage);
    result
}

fn prepare_directory(path: &Path) -> io::Result<()> {
    let ancestor = path.ancestors().find(|ancestor| ancestor.symlink_metadata().is_ok())
        .ok_or_else(|| invalid("Missing CLI installation directory"))?;
    canonical_directory(ancestor)?;
    fs::create_dir_all(path)?;
    canonical_directory(path)
}

fn alias_generation_dir(home: &Path, tool: &str, link: &Path) -> Option<PathBuf> {
    let raw = link.to_str()?;
    let rel_prefix = format!("../share/agclio/cli/{tool}/");
    let guest_prefix = format!("/root/.local/share/agclio/cli/{tool}/");
    let rest = raw.strip_prefix(&rel_prefix).or_else(|| raw.strip_prefix(&guest_prefix))?;
    let mut parts = rest.split('/');
    let ver = parts.next().filter(|v| is_valid_segment(v))?;
    let gen_id = parts.next().filter(|g| is_valid_segment(g))?;
    let sub = parts.next()?;
    if sub != "package" && sub != "launcher" {
        return None;
    }
    Some(home.join(CLI_HOME).join(tool).join(ver).join(gen_id))
}

fn prune_inactive_generations(home: &Path, tool: &str, keep_generation: &Path) {
    let tool_dir = home.join(CLI_HOME).join(tool);
    if canonical_directory(&tool_dir).is_err() {
        return;
    }
    let mut protected = std::collections::HashSet::new();
    protected.insert(keep_generation.to_path_buf());
    if let Ok(entries) = fs::read_dir(home.join(".local/bin")) {
        for entry in entries.flatten() {
            let Ok(link) = fs::read_link(entry.path()) else { continue };
            if let Some(gen_dir) = alias_generation_dir(home, tool, &link) {
                protected.insert(gen_dir);
            }
        }
    }
    let Ok(versions) = fs::read_dir(&tool_dir) else { return };
    for ver_entry in versions.flatten() {
        let ver_path = ver_entry.path();
        if !ver_entry.file_type().is_ok_and(|k| k.is_dir())
            || !ver_entry.file_name().to_str().is_some_and(is_valid_segment)
        {
            continue;
        }
        if let Ok(gens) = fs::read_dir(&ver_path) {
            for gen_entry in gens.flatten() {
                let gen_path = gen_entry.path();
                if !gen_entry.file_type().is_ok_and(|k| k.is_dir())
                    || !gen_entry.file_name().to_str().is_some_and(is_valid_segment)
                {
                    continue;
                }
                if !protected.contains(&gen_path) {
                    let _ = fs::remove_dir_all(&gen_path);
                }
            }
        }
        let _ = fs::remove_dir(&ver_path);
    }
}

fn activate_generation(home: &Path, tool: &str, executable: &Path) -> io::Result<()> {
    let bin = home.join(".local/bin");
    prepare_directory(&bin)?;
    let alias = tempfile::Builder::new().prefix(".cli-alias-").tempdir_in(&bin)?;
    let temporary_alias = alias.path().join(tool);
    let relative = executable.strip_prefix(home.join(".local")).map_err(io::Error::other)?;
    symlink(Path::new("..").join(relative), &temporary_alias)?;
    fs::rename(temporary_alias, bin.join(tool))
}

// Retain the environment's immutable version layout. Existing processes can
// keep their pinned payload while the terminal alias atomically switches.
pub(super) fn import_cli(store: &Store, tool: &str, request: ImportRequest) -> io::Result<ImportedCli> {
    let version = &request.version;
    if !is_valid_segment(version) || !is_valid_segment(&request.generation)
        || (Path::new(&request.entry) != entrypoint_for(tool).as_path()
            && !(tool == "codex" && request.entry == "codex"))
    {
        return Err(invalid("Invalid CLI import package"));
    }
    let key = Key { name: tool.into(), target: request.target, version: version.to_owned() };
    let root = store.root.parent().ok_or_else(|| invalid("Missing CLI repository parent"))?.canonicalize()?
        .join(store.root.file_name().ok_or_else(|| invalid("Missing CLI repository directory"))?);
    let source = Store::new(root.clone()).release_dir(&key)?;
    canonical_directory(&source)?;
    canonical_directory(&request.home)?;
    let marker = source.join(SOURCE_MARKER);
    if !marker.symlink_metadata()?.is_file() || !matches!(marker.metadata()?.len(), 64..=65)
        || !super::store::is_valid_sha256(fs::read_to_string(marker)?.trim())
    {
        return Err(invalid("CLI release is missing its provenance marker"));
    }
    require_executable(&source.join(&request.entry))?;
    if tool == "codex" && request.entry == "bin/codex" {
        super::sources::require_codex_package(&source,
            (!version.starts_with("local-")).then_some(version.as_str()),
            codex_metadata_target(&key.target))?;
        if version.starts_with("local-") && version.as_str() != format!("local-{}", package_digest(&source)?) {
            return Err(invalid("Local Codex package identity differs"));
        }
    }
    if tool == "dsh" {
        require_supported_dsh(&source, Some(version))?;
        if !source.join("node_modules/@deepseek-ai/dsh/package.json").is_file() {
            return Err(invalid("DSH release is missing @deepseek-ai/dsh/package.json"));
        }
    }

    let versions = request.home.join(CLI_HOME).join(tool).join(version);
    let entry = Path::new(&request.entry);
    // Zero-copy guest link: point the generation package directly at the shared read-only store mount
    // and reclaim stale legacy copies instead of duplicating 100+ MB binaries per container.
    if request.termux.is_none() {
        if let Some(guest_store) = request.store_guest_root.as_deref() {
            if !guest_store.starts_with('/') || guest_store.contains('\0')
                || Path::new(guest_store).components().any(|c| matches!(c, Component::ParentDir))
            {
                return Err(invalid("Invalid store guest root"));
            }
            let rel = source.strip_prefix(&root).map_err(io::Error::other)?;
            let expected_link = Path::new(guest_store).join(rel);
            if let Ok(link) = fs::read_link(request.home.join(".local/bin").join(tool)) {
                if let Some(gen_dir) = alias_generation_dir(&request.home, tool, &link) {
                    let pkg = gen_dir.join("package");
                    if gen_dir.parent() == Some(versions.as_path())
                        && fs::symlink_metadata(&pkg).is_ok_and(|m| m.file_type().is_symlink())
                        && fs::read_link(&pkg).ok().as_ref() == Some(&expected_link)
                    {
                        prune_inactive_generations(&request.home, tool, &gen_dir);
                        return Ok(ImportedCli {
                            version: version.to_owned(),
                            reused: true,
                            activated: false,
                            payload: pkg.join(entry).strip_prefix(&request.home)
                                .map_err(io::Error::other)?.to_path_buf(),
                        });
                    }
                }
            }
            prepare_directory(&versions)?;
            let stage = tempfile::Builder::new().prefix(".cli-import-").tempdir_in(&versions)?;
            symlink(&expected_link, stage.path().join("package"))?;
            let generation = versions.join(&request.generation);
            if generation.symlink_metadata().is_ok() {
                return Err(io::Error::new(io::ErrorKind::AlreadyExists, "CLI generation already exists"));
            }
            fs::rename(stage.path(), &generation)?;
            if let Err(error) = activate_generation(&request.home, tool, &generation.join("package").join(&request.entry)) {
                let _ = fs::remove_dir_all(&generation);
                return Err(error);
            }
            prune_inactive_generations(&request.home, tool, &generation);
            return Ok(ImportedCli {
                version: version.to_owned(),
                reused: false,
                activated: true,
                payload: generation.join("package").join(&request.entry)
                    .strip_prefix(&request.home).map_err(io::Error::other)?.to_path_buf(),
            });
        }
    }
    if let Some(platform) = &request.termux {
        require_executable(&platform.shell.canonicalize()?)?;
        let elf = super::extract::read_cli_elf(&source.join(entry))?;
        let loader = super::extract::read_cli_elf(&platform.loader.canonicalize()?)?;
        if loader.machine != elf.machine || loader.interpreter.is_some() {
            return Err(invalid("Termux glibc loader ABI is incompatible"));
        }
    }
    // Both direct binaries and generated launchers are resolved from the
    // environment's actual alias, without a second Kotlin package lookup.
    let active_package = request.home.join(".local/bin").join(tool).canonicalize().ok()
        .and_then(|resolved| {
            if let Some(platform) = &request.termux {
                let package = resolved.parent()?.join("package");
                if resolved.file_name()?.to_str()? != "launcher" ||
                    require_executable(&resolved).is_err() ||
                    fs::read_to_string(&resolved).ok()? != platform.script(&package.join(entry)) {
                    return None;
                }
                Some(package)
            } else {
                let package = resolved.ancestors().nth(entry.components().count())?;
                (package.join(entry) == resolved).then(|| package.to_path_buf())
            }
        });
    let reusable = |package: &Path| {
        if package.parent().and_then(Path::parent) != Some(versions.as_path())
            || canonical_directory(package).is_err() {
            return false;
        }
        if let Some(platform) = &request.termux {
            let Some(generation) = package.parent() else { return false; };
            let launcher = generation.join("launcher");
            if require_executable(&launcher).is_err()
                || fs::read_to_string(launcher).ok().as_deref() != Some(platform.script(&package.join(entry)).as_str()) {
                return false;
            }
        }
        identical_package(&source, package).unwrap_or(false)
    };
    let result_for = |package: &Path, activated: bool| -> io::Result<ImportedCli> {
        Ok(ImportedCli {
            version: version.to_owned(), reused: true, activated,
            payload: package.join(entry).strip_prefix(&request.home)
                .map_err(io::Error::other)?.to_path_buf(),
        })
    };
    if let Some(active) = &active_package {
        if reusable(active) { return result_for(active, false); }
    }
    // Returning to a retained version should switch the alias, not copy a
    // second complete package. Old running instances keep their pinned paths.
    if let Ok(generations) = fs::read_dir(&versions) {
        for generation in generations.flatten() {
            if !generation.file_type().is_ok_and(|kind| kind.is_dir())
                || !generation.file_name().to_str().is_some_and(is_valid_segment) {
                continue;
            }
            let package = generation.path().join("package");
            if active_package.as_ref() == Some(&package) || !reusable(&package) {
                continue;
            }
            let executable = if request.termux.is_some() {
                generation.path().join("launcher")
            } else { package.join(entry) };
            activate_generation(&request.home, tool, &executable)?;
            return result_for(&package, true);
        }
    }

    prepare_directory(&versions)?;
    let stage = tempfile::Builder::new().prefix(".cli-import-").tempdir_in(&versions)?;
    copy_package(&source, &stage.path().join("package"), &source)?;
    require_executable(&stage.path().join("package").join(&request.entry))?;
    let relative_entry = if let Some(platform) = request.termux {
        let path = stage.path().join("launcher");
        let payload = versions.join(&request.generation).join("package").join(&request.entry);
        fs::write(&path, platform.script(&payload))?;
        fs::set_permissions(path, fs::Permissions::from_mode(0o700))?;
        PathBuf::from("launcher")
    } else {
        Path::new("package").join(&request.entry)
    };

    let generation = versions.join(&request.generation);
    if generation.symlink_metadata().is_ok() {
        return Err(io::Error::new(io::ErrorKind::AlreadyExists, "CLI generation already exists"));
    }
    fs::rename(stage.path(), &generation)?;
    if let Err(error) = activate_generation(&request.home, tool, &generation.join(relative_entry)) {
        let _ = fs::remove_dir_all(generation);
        return Err(error);
    }
    Ok(ImportedCli {
        version: version.to_owned(),
        reused: false,
        activated: true,
        payload: generation.join("package").join(&request.entry)
            .strip_prefix(&request.home).map_err(io::Error::other)?.to_path_buf(),
    })
}

#[cfg(test)]
#[path = "dsh_package_tests.rs"]
mod dsh_package_tests;

#[cfg(test)]
#[path = "import_tests.rs"]
mod tests;
