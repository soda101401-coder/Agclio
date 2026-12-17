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

#[derive(Deserialize)]
pub(super) struct ServicePackage {
    action: ServicePackageAction,
    fingerprint: String,
    version: String,
    path: PathBuf,
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum ServicePackageAction {
    Retain,
    Restore,
}

/// Preserve the existing npm cache layout and content markers so a package
/// retained by Android before the worker took ownership is still reusable.
pub(super) fn service_package(store: &Store, request: ServicePackage) -> io::Result<bool> {
    use super::store::{is_valid_sha256, source_digest};

    if !is_valid_segment(&request.version) || !is_valid_sha256(&request.fingerprint) {
        return Err(invalid("Invalid Paseo package identity"));
    }
    let root = store.root.parent().ok_or_else(|| invalid("Missing component repository parent"))?
        .canonicalize()?.join(store.root.file_name().ok_or_else(|| invalid("Missing component repository"))?);
    let parent = root.join("paseo").join(format!("npm-{}", request.fingerprint));
    let release = parent.join(request.version);

    match request.action {
        ServicePackageAction::Retain => {
            prepare_directory(&parent)?;
            let valid_release = || -> io::Result<bool> {
                canonical_directory(&release)?;
                Ok(source_digest(&release)? == package_digest(&release)?)
            };
            match release.symlink_metadata() {
                Ok(_) if valid_release().unwrap_or(false) => return Ok(true),
                Ok(_) => return Err(invalid("Cached Paseo package is incomplete")),
                Err(error) if error.kind() == io::ErrorKind::NotFound => {}
                Err(error) => return Err(error),
            }
            canonical_directory(&request.path)?;
            let stage = tempfile::Builder::new().prefix(".retain-").tempdir_in(parent)?;
            let package = stage.path().join("package");
            copy_package(&request.path, &package, &request.path)?;
            let digest = package_digest(&package)?;
            if package_digest(&request.path)? != digest {
                return Err(invalid("Paseo package changed during retention"));
            }
            let marker = package.join(SOURCE_MARKER);
            match fs::remove_file(&marker) {
                Ok(()) => {}
                Err(error) if error.kind() == io::ErrorKind::NotFound => {}
                Err(error) => return Err(error),
            }
            fs::write(&marker, format!("{digest}\n"))?;
            match fs::rename(&package, &release) {
                Ok(()) => Ok(true),
                Err(_) if valid_release().unwrap_or(false) => Ok(true),
                Err(error) => Err(error),
            }
        }
        ServicePackageAction::Restore => {
            match canonical_directory(&release) {
                Ok(()) => {}
                Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(false),
                Err(error) => return Err(error),
            }
            let Ok(digest) = source_digest(&release) else { return Ok(false); };
            let destination = request.path.parent().ok_or_else(|| invalid("Missing Paseo restore directory"))?;
            canonical_directory(destination)?;
            if request.path.symlink_metadata().is_ok() {
                return Err(invalid("Paseo restore destination already exists"));
            }
            let stage = tempfile::Builder::new().prefix(".restore-").tempdir_in(destination)?;
            let package = stage.path().join("package");
            copy_package(&release, &package, &release)?;
            if package_digest(&package)? != digest {
                return Ok(false);
            }
            fs::remove_file(package.join(SOURCE_MARKER))?;
            fs::rename(&package, request.path)?;
            Ok(true)
        }
    }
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
    let source = Store::new(root).release_dir(&key)?;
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
mod tests {
    use super::*;

    #[test]
    fn import_switches_only_the_alias_and_reuses_an_identical_package() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let store = Store::new(temp.path().join("components"));
        let home = temp.path().join("home");
        let source = store.root.join("opencode/linux-arm64/1.2.3");
        fs::create_dir(&home)?;
        fs::create_dir_all(source.join("helpers"))?;
        fs::write(source.join(SOURCE_MARKER), format!("{}\n", "a".repeat(64)))?;
        fs::write(source.join("opencode"), b"release")?;
        fs::set_permissions(source.join("opencode"), fs::Permissions::from_mode(0o700))?;
        symlink("../opencode", source.join("helpers/cli"))?;

        let request = |generation: &str| ImportRequest {
            home: home.clone(),
            target: "linux-arm64".into(),
            version: "1.2.3".into(),
            entry: "opencode".into(),
            generation: generation.into(),
            termux: None,
        };
        let versions = home.join(CLI_HOME).join("opencode/1.2.3");
        let alias = home.join(".local/bin/opencode");
        assert!(!import_cli(&store, "opencode", request("first"))?.reused);
        let first = versions.join("first/package");
        assert_eq!(alias.canonicalize()?, first.join("opencode"));
        // Rust discovers the active package without an Android-side lookup.
        let reused = import_cli(&store, "opencode", request("second"))?;
        assert!(reused.reused);
        assert!(!reused.activated);
        assert_eq!(reused.version, "1.2.3");
        assert_eq!(home.join(reused.payload), first.join("opencode"));
        assert!(!versions.join("second").exists());

        fs::write(first.join("opencode"), b"edited!")?;
        assert!(!import_cli(&store, "opencode", request("second"))?.reused);
        let second = versions.join("second/package");
        assert_eq!(alias.canonicalize()?, second.join("opencode"));
        assert_eq!(fs::read(first.join("opencode"))?, b"edited!");
        assert_eq!(fs::read(second.join("helpers/cli"))?, b"release");

        symlink(&home, source.join("invalid"))?;
        assert!(import_cli(&store, "opencode", request("third")).is_err());
        assert_eq!(alias.canonicalize()?, second.join("opencode"));
        assert!(!versions.join("third").exists());
        Ok(())
    }

    fn static_arm64() -> [u8; 120] {
        let mut elf = [0u8; 120];
        elf[..6].copy_from_slice(b"\x7fELF\x02\x01");
        elf[16..18].copy_from_slice(&3u16.to_le_bytes());
        elf[18..20].copy_from_slice(&183u16.to_le_bytes());
        elf[32..40].copy_from_slice(&64u64.to_le_bytes());
        elf[54..56].copy_from_slice(&56u16.to_le_bytes());
        elf[56..58].copy_from_slice(&1u16.to_le_bytes());
        elf[64..68].copy_from_slice(&1u32.to_le_bytes());
        elf
    }

    #[test]
    fn offline_reuse_uses_actual_elf_and_requested_version() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let path = temp.path().join("opencode");
        fs::write(&path, static_arm64())?;
        fs::set_permissions(&path, fs::Permissions::from_mode(0o700))?;
        let existing = ExistingCli { path: path.clone(), executable: "/root/.local/bin/opencode".into(),
            version: Some("1.2.3".into()) };
        let mut query = super::super::store::CliReleaseQuery {
            abi: "arm64-v8a".into(), libc: "glibc".into(), allow_glibc_loader: false, version: None,
        };
        assert!(existing.compatible("opencode", &query, false));
        query.version = Some("2.0.0".into());
        assert!(!existing.compatible("opencode", &query, false));
        query.version = None;
        query.abi = "x86_64".into();
        assert!(!existing.compatible("opencode", &query, false));
        fs::write(&path, b"#!/bin/sh\nexit 0\n")?;
        assert!(existing.compatible("opencode", &query, false));
        fs::write(&path, b"not an executable")?;
        assert!(!existing.compatible("opencode", &query, false));
        Ok(())
    }

    #[test]
    fn capture_reuses_unchanged_managed_release_without_creating_local_copy() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let store = Store::new(temp.path().join("components"));
        let release = store.root.join("opencode/linux-arm64/1.2.3");
        fs::create_dir_all(&release)?;
        fs::write(release.join("opencode"), static_arm64())?;
        fs::set_permissions(release.join("opencode"), fs::Permissions::from_mode(0o700))?;
        fs::write(release.join(SOURCE_MARKER), format!("{}\n", "a".repeat(64)))?;
        let home = temp.path().join("home");
        fs::create_dir(&home)?;
        let imported = import_cli(&store, "opencode", ImportRequest {
            home: home.clone(), target: "linux-arm64".into(), version: "1.2.3".into(),
            entry: "opencode".into(), generation: "first".into(), termux: None,
        })?;
        let executable = home.join(imported.payload);
        let capture = || CaptureRequest { source: executable.clone(), target: None, version: None, activate: false };
        assert_eq!(capture_cli(&store, "opencode", capture())?, "1.2.3");
        assert_eq!(fs::read_dir(release.parent().unwrap())?.count(), 1);
        let mut modified = static_arm64();
        modified[119] = 1;
        fs::write(&executable, modified)?;
        assert!(capture_cli(&store, "opencode", capture())?.starts_with("local-"));
        assert_eq!(fs::read(release.join("opencode"))?, static_arm64());
        Ok(())
    }

    #[test]
    fn captured_release_is_reused_without_changing_selection() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let store = Store::new(temp.path().join("components"));
        let source = temp.path().join("opencode");
        fs::write(&source, static_arm64())?;
        fs::set_permissions(&source, fs::Permissions::from_mode(0o700))?;
        let capture = || CaptureRequest { source: source.clone(), target: None, version: None, activate: false };
        let version = capture_cli(&store, "opencode", capture())?;
        assert_eq!(capture_cli(&store, "opencode", capture())?, version);
        assert!(store.active("opencode", "linux-arm64").is_err());
        assert_eq!(fs::read(store.root.join("opencode/linux-arm64").join(&version).join("opencode"))?, static_arm64());
        Ok(())
    }

    #[test]
    fn captured_codex_identity_covers_helpers_but_not_marker() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let store = Store::new(temp.path().join("components"));
        let source = temp.path().join("codex");
        for entry in ["bin/codex", "codex-path/rg", "codex-resources/bwrap"] {
            let file = source.join(entry);
            fs::create_dir_all(file.parent().unwrap())?;
            fs::write(&file, if entry == "bin/codex" { static_arm64().to_vec() } else { entry.as_bytes().to_vec() })?;
            fs::set_permissions(&file, fs::Permissions::from_mode(0o700))?;
        }
        fs::write(source.join("codex-package.json"),
            br#"{"version":"1.2.3","target":"aarch64-unknown-linux-musl","entrypoint":"bin/codex"}"#)?;
        let capture = || CaptureRequest { source: source.join("bin/codex"), target: None, version: None, activate: false };
        let version = capture_cli(&store, "codex", capture())?;
        fs::write(source.join(SOURCE_MARKER), "old-marker")?;
        assert_eq!(capture_cli(&store, "codex", capture())?, version);
        fs::write(source.join("codex-path/rg"), b"updated-helper")?;
        assert_ne!(capture_cli(&store, "codex", capture())?, version);
        let home = temp.path().join("home");
        fs::create_dir(&home)?;
        let request = || ImportRequest {
            home: home.clone(), target: "linux-arm64".into(), version: version.clone(),
            entry: "bin/codex".into(), generation: "first".into(), termux: None,
        };
        let release = store.root.join("codex/linux-arm64").join(&version);
        fs::write(release.join("codex-path/rg"), b"tampered")?;
        assert!(import_cli(&store, "codex", request()).is_err());
        assert!(!home.join(".local/bin/codex").exists());
        Ok(())
    }

    #[test]
    fn native_termux_launcher_quotes_paths_and_forwards_arguments() {
        let platform = TermuxLauncher {
            shell: "/termux/bin/bash".into(),
            loader: "/termux/glibc/lib/ld-linux-aarch64.so.1".into(),
            library_dir: "/termux/glibc/lib".into(),
            audit: None,
        };
        assert_eq!(platform.script(Path::new("/home/user's package/agy")),
            "#!/termux/bin/bash\nunset LD_PRELOAD LD_AUDIT; exec '/termux/glibc/lib/ld-linux-aarch64.so.1' '--library-path' '/termux/glibc/lib' '/home/user'\\''s package/agy' \"$@\"\n");
    }

    #[test]
    fn shared_release_import_and_update_preserve_other_environment_and_auth() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let store = Store::new(temp.path().join("components"));
        let termux = temp.path().join("termux");
        let linux = temp.path().join("linux");
        let auth_path = ".local/share/opencode/auth.json";
        for (home, account) in [(&termux, b"termux-account".as_slice()), (&linux, b"linux-account!".as_slice())] {
            fs::create_dir_all(home.join(".local/share/opencode"))?;
            fs::write(home.join(auth_path), account)?;
        }
        for (version, payload) in [("1.2.3", b"old-release"), ("1.2.4", b"new-release")] {
            let release = store.root.join("opencode/linux-arm64").join(version);
            fs::create_dir_all(&release)?;
            fs::write(release.join(SOURCE_MARKER), format!("{}\n", "a".repeat(64)))?;
            fs::write(release.join("opencode"), payload)?;
            fs::set_permissions(release.join("opencode"), fs::Permissions::from_mode(0o700))?;
        }
        let request = |home: &Path, version: &str, generation: &str| ImportRequest {
            home: home.to_owned(),
            target: "linux-arm64".into(),
            version: version.into(),
            entry: "opencode".into(),
            generation: generation.into(),
            termux: None,
        };
        let alias = ".local/bin/opencode";
        assert!(!import_cli(&store, "opencode", request(&termux, "1.2.3", "first"))?.reused);
        assert!(!import_cli(&store, "opencode", request(&linux, "1.2.3", "first"))?.reused);
        let pinned_termux = termux.join(alias).canonicalize()?;
        let pinned_linux = linux.join(alias).canonicalize()?;
        assert_ne!(pinned_termux, pinned_linux);

        assert!(!import_cli(&store, "opencode", request(&termux, "1.2.4", "second"))?.reused);
        assert_ne!(termux.join(alias).canonicalize()?, pinned_termux);
        assert_eq!(fs::read(termux.join(alias))?, b"new-release");
        assert_eq!(fs::read(&pinned_termux)?, b"old-release");
        assert_eq!(linux.join(alias).canonicalize()?, pinned_linux);
        assert_eq!(fs::read(linux.join(alias))?, b"old-release");
        assert_eq!(fs::read(termux.join(auth_path))?, b"termux-account");
        assert_eq!(fs::read(linux.join(auth_path))?, b"linux-account!");
        let rollback = import_cli(&store, "opencode", request(&termux, "1.2.3", "third"))?;
        assert!(rollback.reused);
        assert!(rollback.activated);
        assert_eq!(termux.join(rollback.payload), pinned_termux);
        assert_eq!(termux.join(alias).canonicalize()?, pinned_termux);
        assert!(!termux.join(CLI_HOME).join("opencode/1.2.3/third").exists());
        fs::remove_dir_all(termux.join(".local/bin"))?;
        let restored = import_cli(&store, "opencode", request(&termux, "1.2.3", "fourth"))?;
        assert!(restored.reused && restored.activated);
        assert_eq!(termux.join(alias).canonicalize()?, pinned_termux);
        assert!(!termux.join(CLI_HOME).join("opencode/1.2.3/fourth").exists());
        assert_eq!(fs::read(linux.join(auth_path))?, b"linux-account!");
        assert_eq!(
            fs::read(store.root.join("opencode/linux-arm64/1.2.3/opencode"))?,
            b"old-release"
        );
        Ok(())
    }
}
