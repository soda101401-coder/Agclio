use serde::{Deserialize, Serialize};
use std::{
    fs::{self, OpenOptions},
    io::{self, Write},
    os::unix::fs::{OpenOptionsExt, PermissionsExt},
    path::{Path, PathBuf},
};

pub const TOOL_TARGET: &str = "linux-arm64";
#[path = "dsh_preview.rs"]
pub(super) mod dsh_preview;
pub const ARM64_MUSL_CLI_TARGET: &str = "linux-arm64-musl";
pub const X64_CLI_TARGET: &str = "linux-x64";

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Key {
    pub name: String,
    pub target: String,
    pub version: String,
}

#[derive(Clone, Debug)]
pub struct Store {
    pub root: PathBuf,
    cli_target: &'static str,
}

#[derive(Clone, Debug, Serialize)]
pub struct ComponentReleaseInfo {
    pub version: String,
    pub bytes: u64,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ComponentTargetInventory {
    pub target: String,
    pub active: Option<String>,
    pub releases: Vec<ComponentReleaseInfo>,
    pub bytes: u64,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ComponentInventory {
    pub tool: String,
    pub active: Option<String>,
    pub releases: Vec<ComponentReleaseInfo>,
    pub bytes: u64,
    pub cache_bytes: u64,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub targets: Vec<ComponentTargetInventory>,
}

pub fn is_valid_segment(s: &str) -> bool {
    let bytes = s.as_bytes();
    if bytes.is_empty() || bytes.len() > 128 {
        return false;
    }
    if !bytes[0].is_ascii_alphanumeric() {
        return false;
    }
    bytes[1..]
        .iter()
        .all(|&b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'+' | b'-'))
}

pub fn is_valid_sha256(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

pub fn is_valid_sha1(s: &str) -> bool {
    s.len() == 40 && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

pub fn is_valid_sha512(s: &str) -> bool {
    s.len() == 128 && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

pub fn is_sdk_package(name: &str) -> bool {
    matches!(
        name,
        "android-ndk-28" | "android-platform-36" | "android-platform-37-1" | "android-java-tools"
    )
}

pub fn is_cli_tool(name: &str) -> bool {
    matches!(name, "opencode" | "claude" | "codex" | "agy" | "dsh" | "gh")
}

pub fn entrypoint(name: &str) -> &'static str {
    match name {
        "android-ndk-28" => "ndk/28.2.13676358/source.properties",
        "android-platform-36" => "platforms/android-36/android.jar",
        "android-platform-37-1" => "platforms/android-37.1/android.jar",
        "android-java-tools" => "build-tools/36.0.0/lib/d8.jar",
        "node" => "bin/node",
        "go" => "bin/go",
        "bun" => "bin/bun",
        "rg" => "bin/rg",
        "jq" => "bin/jq",
        "fd" => "bin/fd",
        "cmake" => "bin/cmake",
        "ninja" => "bin/ninja",
        "gradle" => "bin/gradle",
        "uv" => "bin/uv",
        "git" => "bin/git",
        "codex" => "bin/codex",
        "codex-acp" => "bin/codex-acp",
        "rust" => "bin/rustc",
        "android-build-tools" => "bin/aapt2",
        "python" => "bin/python3.12",
        "java" => "bin/java",
        "opencode" => "opencode",
        "claude" => "claude",
        "agy" => "agy",
        "dsh" => "bin/dsh",
        "gh" => "gh",
        _ => "",
    }
}

pub fn entrypoint_for(name: &str) -> PathBuf {
    let ep = entrypoint(name);
    if ep.is_empty() {
        PathBuf::from(name)
    } else {
        PathBuf::from(ep)
    }
}

pub fn require_executable(path: &Path) -> io::Result<()> {
    let meta = fs::symlink_metadata(path)?;
    if !meta.file_type().is_file() || (meta.permissions().mode() & 0o100 == 0) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("invalid component executable: {}", path.display()),
        ));
    }
    Ok(())
}

// Reject symlinks in repository directories, not only at the final entrypoint.
fn checked_dir(path: &Path) -> io::Result<()> {
    match fs::symlink_metadata(path) {
        Ok(m) if m.is_dir() => Ok(()),
        Ok(_) => Err(io::Error::new(io::ErrorKind::InvalidData, "invalid component directory")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
    }
}

fn read_small(path: &Path, max: u64) -> io::Result<String> {
    use std::io::Read;
    let file = OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    let meta = file.metadata()?;
    if !meta.is_file() || meta.len() > max {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid component metadata"));
    }
    let mut value = String::new();
    file.take(max + 1).read_to_string(&mut value)?;
    if value.len() as u64 > max { return Err(io::Error::other("component metadata too large")); }
    Ok(value)
}

pub(super) fn checked_marker(release: &Path) -> io::Result<()> {
    source_digest(release).map(drop)
}

pub(super) fn source_digest(release: &Path) -> io::Result<String> {
    let value = read_small(&release.join(".agclio-source-sha256"), 65)?;
    let digest = value.trim();
    if !is_valid_sha256(digest) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid component checksum"));
    }
    Ok(digest.to_owned())
}

pub fn require_component(name: &str, filename: &Path) -> io::Result<()> {
    let mut root = filename;
    for _ in entrypoint_for(name).components() {
        root = root.parent().ok_or_else(|| io::Error::other("invalid component entrypoint"))?;
        checked_dir(root)?;
    }
    if name == "codex-acp" {
        require_executable(filename)?;
        let root = filename
            .parent()
            .and_then(|p| p.parent())
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "invalid codex-acp path"))?;
        checked_dir(&root.join("lib"))?;
        for rel in ["lib/index.mjs", "lib/codex-version"] {
            let p = root.join(rel);
            let meta = fs::symlink_metadata(&p)?;
            if !meta.file_type().is_file() || meta.len() == 0 {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("invalid Codex ACP resource: {rel}"),
                ));
            }
        }
        return Ok(());
    }
    if name == "dsh" {
        require_executable(filename)?;
        let root = filename
            .parent()
            .and_then(|p| p.parent())
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "invalid dsh path"))?;
        let pkg = root.join("node_modules/@deepseek-ai/dsh/package.json");
        let meta = fs::symlink_metadata(&pkg)?;
        if !meta.file_type().is_file() || meta.len() == 0 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid DSH package: missing @deepseek-ai/dsh/package.json",
            ));
        }
        return Ok(());
    }
    if !is_sdk_package(name) {
        return require_executable(filename);
    }
    let meta = fs::symlink_metadata(filename)?;
    if !meta.file_type().is_file() || meta.len() == 0 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("invalid SDK resource: {}", filename.display()),
        ));
    }
    Ok(())
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct CliReleaseQuery {
    pub abi: String,
    pub libc: String,
    pub allow_glibc_loader: bool,
    pub version: Option<String>,
}

impl CliReleaseQuery {
    fn preferred_targets(&self) -> &'static [&'static str] {
        match (self.abi.as_str(), self.libc.as_str(), self.allow_glibc_loader) {
            ("arm64-v8a", "glibc", _) => &["linux-arm64", "linux-arm64-glibc", "linux-arm64-musl"],
            ("arm64-v8a", "musl", _) => &["linux-arm64-musl", "linux-arm64"],
            ("arm64-v8a", "bionic", true) => &["android-arm64", "linux-arm64-musl", "linux-arm64", "linux-arm64-glibc"],
            ("arm64-v8a", "bionic", false) => &["android-arm64", "linux-arm64-musl", "linux-arm64"],
            ("x86_64", "glibc", _) => &["linux-x64", "linux-x64-glibc", "linux-x64-musl"],
            ("x86_64", "musl", _) => &["linux-x64-musl", "linux-x64"],
            ("x86_64", "bionic", _) => &["android-x64", "linux-x64-musl", "linux-x64"],
            _ => &[TOOL_TARGET],
        }
    }
}

#[derive(Serialize)]
pub(super) struct CliRelease {
    pub directory: PathBuf,
    pub entry: PathBuf,
    pub version: String,
    #[serde(skip_serializing)]
    pub requires_glibc: bool,
}

// Publisher versions have numeric precedence; local captures have no
// publisher release order and remain selectable by their exact identity.
fn cli_version_order(a: &str, b: &str) -> std::cmp::Ordering {
    use std::cmp::Ordering;
    fn parse(value: &str) -> Option<([u64; 3], Option<&str>)> {
        let value = value.strip_prefix("v").unwrap_or(value);
        let value = value.split('+').next()?;
        let (core, pre) = value.split_once('-').map_or((value, None), |(core, pre)| (core, Some(pre)));
        let mut pieces = core.split('.');
        let numbers = [pieces.next()?.parse().ok()?, pieces.next()?.parse().ok()?, pieces.next()?.parse().ok()?];
        if pieces.next().is_some() { return None; }
        Some((numbers, pre))
    }
    match (parse(a), parse(b)) {
        (Some((av, ap)), Some((bv, bp))) => {
            let core = av.cmp(&bv);
            if core != Ordering::Equal { return core; }
            match (ap, bp) {
                (None, Some(_)) => Ordering::Greater,
                (Some(_), None) => Ordering::Less,
                (Some(ap), Some(bp)) => {
                    let mut left = ap.split('.');
                    let mut right = bp.split('.');
                    loop {
                        match (left.next(), right.next()) {
                            (None, None) => break,
                            (None, Some(_)) => return Ordering::Less,
                            (Some(_), None) => return Ordering::Greater,
                            (Some(x), Some(y)) => {
                                let order = match (x.parse::<u64>(), y.parse::<u64>()) {
                                    (Ok(x), Ok(y)) => x.cmp(&y),
                                    (Ok(_), Err(_)) => Ordering::Less,
                                    (Err(_), Ok(_)) => Ordering::Greater,
                                    (Err(_), Err(_)) => x.cmp(y),
                                };
                                if order != Ordering::Equal { return order; }
                            }
                        }
                    }
                    a.cmp(b)
                }
                (None, None) => a.cmp(b),
            }
        }
        (Some(_), None) => Ordering::Greater,
        (None, Some(_)) => Ordering::Less,
        (None, None) => a.cmp(b),
    }
}

pub(super) fn dsh_target_compatible(target: &str, query: &CliReleaseQuery) -> bool {
    match (query.abi.as_str(), query.libc.as_str()) {
        ("arm64-v8a", "glibc") => matches!(target, "linux-arm64" | "linux-arm64-glibc"),
        ("arm64-v8a", "musl") => target == "linux-arm64-musl",
        ("arm64-v8a", "bionic") => target == "android-arm64",
        ("x86_64", "glibc") => matches!(target, "linux-x64" | "linux-x64-glibc"),
        ("x86_64", "musl") => target == "linux-x64-musl",
        ("x86_64", "bionic") => target == "android-x64",
        _ => false,
    }
}

pub(super) fn inspect_dsh_release(directory: &Path) -> Option<PathBuf> {
    checked_marker(directory).ok()?;
    dsh_preview::valid_release(directory)?;
    let entry = PathBuf::from("bin/dsh");
    let binary = directory.join(&entry);
    if binary.canonicalize().ok().as_ref() != Some(&binary) {
        return None;
    }
    require_executable(&binary).ok()?;
    let pkg = directory.join("node_modules/@deepseek-ai/dsh/package.json");
    let meta = fs::symlink_metadata(&pkg).ok()?;
    if !meta.file_type().is_file() || meta.len() == 0 {
        return None;
    }
    if !pkg.canonicalize().ok()?.starts_with(directory) {
        return None;
    }
    Some(entry)
}

// Inventory and selection use the same package inspection. Do not advertise
// incomplete standalone Codex bundles or omit the supported legacy static release.
pub(super) fn inspect_cli_release(directory: &Path, tool: &str, version: &str) -> Option<(PathBuf, super::extract::CliElf)> {
    checked_marker(directory).ok()?;
    let mut entry = entrypoint_for(tool);
    let legacy_codex = tool == "codex" && !directory.join(&entry).exists();
    if legacy_codex { entry = PathBuf::from("codex"); }
    let binary = directory.join(&entry);
    if binary.canonicalize().ok().as_ref() != Some(&binary) { return None; }
    let elf = super::extract::read_cli_elf(&binary).ok()?;
    if legacy_codex && (elf.machine != 183 || elf.interpreter.is_some()) { return None; }
    if tool == "codex" && !legacy_codex {
        super::sources::require_codex_package(directory,
            (!version.starts_with("local-")).then_some(version), elf.codex_target()).ok()?;
    }
    Some((entry, elf))
}

fn release_entry(directory: &Path, tool: &str, version: &str) -> io::Result<PathBuf> {
    if tool == "dsh" {
        let canonical = directory.canonicalize()?;
        let entry = inspect_dsh_release(&canonical)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "Incomplete DSH release"))?;
        return Ok(directory.join(entry));
    }
    if is_cli_tool(tool) {
        let canonical = directory.canonicalize()?;
        let (entry, _) = inspect_cli_release(&canonical, tool, version)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "Incomplete CLI release"))?;
        return Ok(directory.join(entry));
    }
    checked_marker(directory)?;
    let entry = directory.join(entrypoint_for(tool));
    require_component(tool, &entry)?;
    Ok(entry)
}

impl Store {
    /// Select retained releases using the requesting environment's actual ABI
    /// and loader, not the repository's globally active version alone.
    pub(super) fn resolve_cli_release(&self, tool: &str, query: &CliReleaseQuery) -> io::Result<Option<CliRelease>> {
        let root = self.root.parent().ok_or_else(|| io::Error::other("Missing component parent"))?.canonicalize()?
            .join(self.root.file_name().ok_or_else(|| io::Error::other("Missing component root"))?);
        checked_dir(&root)?;
        let component = root.join(tool);
        checked_dir(&component)?;
        let mut targets: Vec<_> = match fs::read_dir(&component) {
            Ok(entries) => entries.filter_map(Result::ok).filter_map(|entry| {
                let name = entry.file_name().into_string().ok()?;
                (is_valid_segment(&name) && entry.file_type().ok()?.is_dir()).then_some(name)
            }).collect(),
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(e),
        };
        let preferred = query.preferred_targets();
        targets.sort_by(|a, b| {
            let rank = |name: &str| preferred.iter().position(|&t| t == name).unwrap_or(usize::MAX);
            rank(a).cmp(&rank(b)).then_with(|| a.cmp(b))
        });
        for target in targets {
            if tool == "dsh" && !dsh_target_compatible(&target, query) {
                continue;
            }
            let target_dir = component.join(&target);
            let inspect = |version: &str| -> Option<CliRelease> {
                if !is_valid_segment(version) { return None; }
                let directory = target_dir.join(version);
                if !fs::symlink_metadata(&directory).is_ok_and(|m| m.is_dir()) { return None; }
                if tool == "dsh" {
                    // A cached trial is not a default fallback, even with no active official package.
                    if version == dsh_preview::VERSION &&
                        (query.version.as_deref() != Some(dsh_preview::VERSION) || target != TOOL_TARGET) {
                        return None;
                    }
                    let entry = inspect_dsh_release(&directory)?;
                    return Some(CliRelease { directory, entry, version: version.to_owned(), requires_glibc: false });
                }
                let (entry, elf) = inspect_cli_release(&directory, tool, version)?;
                if !elf.compatible(&query.abi, &query.libc, query.allow_glibc_loader) { return None; }
                Some(CliRelease { directory, entry, version: version.to_owned(), requires_glibc: elf.libc() == Some("glibc") })
            };
            if let Some(version) = &query.version {
                if let Some(release) = inspect(version) { return Ok(Some(release)); }
                continue;
            }
            let active = read_small(&target_dir.join("active"), 129).ok()
                .map(|v| v.trim().to_owned()).filter(|v| is_valid_segment(v));
            if let Some(release) = active.as_deref().and_then(&inspect) {
                return Ok(Some(release));
            }
            let mut versions: Vec<_> = fs::read_dir(&target_dir)?.filter_map(Result::ok).filter_map(|entry| {
                let name = entry.file_name().into_string().ok()?;
                (is_valid_segment(&name) && entry.file_type().ok()?.is_dir() && Some(&name) != active.as_ref()).then_some(name)
            }).collect();
            versions.sort_by(|a, b| cli_version_order(b, a));
            if let Some(release) = versions.iter().find_map(|version| inspect(version)) {
                return Ok(Some(release));
            }
        }
        Ok(None)
    }

    pub fn new(root: impl Into<PathBuf>) -> Self {
        Self { root: root.into(), cli_target: TOOL_TARGET }
    }

    /// Keep the Android guest store ARM64; native server Agent executables
    /// must instead match the server CPU.
    pub fn for_server(root: impl Into<PathBuf>) -> Self {
        let mut store = Self::new(root);
        if cfg!(all(target_os = "linux", target_arch = "x86_64")) {
            store.cli_target = X64_CLI_TARGET;
        }
        store
    }

    pub fn for_arm64_musl(root: impl Into<PathBuf>) -> Self {
        Self { root: root.into(), cli_target: ARM64_MUSL_CLI_TARGET }
    }

    pub fn target_for(&self, name: &str) -> &'static str {
        if is_cli_tool(name) { self.cli_target } else { TOOL_TARGET }
    }

    pub fn path(&self, key: &Key) -> io::Result<PathBuf> {
        if !self.root.is_absolute()
            || !is_valid_segment(&key.name)
            || !is_valid_segment(&key.target)
            || !is_valid_segment(&key.version)
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid component store or release key",
            ));
        }
        checked_dir(&self.root)?;
        checked_dir(&self.root.join(&key.name))?;
        checked_dir(&self.root.join(&key.name).join(&key.target))?;
        checked_dir(&self.root.join(&key.name).join(&key.target).join(&key.version))?;
        Ok(self
            .root
            .join(&key.name)
            .join(&key.target)
            .join(&key.version)
            .join(entrypoint_for(&key.name)))
    }

    pub fn release_dir(&self, key: &Key) -> io::Result<PathBuf> {
        let _ = self.path(key)?;
        Ok(self
            .root
            .join(&key.name)
            .join(&key.target)
            .join(&key.version))
    }

    pub fn active(&self, name: &str, target: &str) -> io::Result<PathBuf> {
        let dummy = Key {
            name: name.to_owned(),
            target: target.to_owned(),
            version: "unused".to_owned(),
        };
        let parent = self
            .release_dir(&dummy)?
            .parent()
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "invalid store path"))?
            .to_path_buf();
        let active = read_small(&parent.join("active"), 129)?;
        let version = active.trim().to_owned();
        let key = Key {
            name: name.to_owned(),
            target: target.to_owned(),
            version,
        };
        release_entry(&self.release_dir(&key)?, name, &key.version)
    }

    pub fn activate(&self, key: &Key) -> io::Result<()> {
        if key.name == "dsh" && key.version == dsh_preview::VERSION {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "DSH preview cannot be a global default"));
        }
        let release = self.release_dir(key)?;
        release_entry(&release, &key.name, &key.version)?;
        let parent = release
            .parent()
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "invalid store path"))?;
        let tmp_name = format!(
            ".active-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0)
        );
        let tmp_path = parent.join(tmp_name);
        let write_result = (|| -> io::Result<()> {
            let mut f = OpenOptions::new()
                .create_new(true)
                .write(true)
                .mode(0o600)
                .open(&tmp_path)?;
            f.write_all(format!("{}\n", key.version).as_bytes())?;
            f.sync_all()?;
            Ok(())
        })();
        if let Err(err) = write_result {
            let _ = fs::remove_file(&tmp_path);
            return Err(err);
        }
        if let Err(err) = fs::rename(&tmp_path, parent.join("active")) {
            let _ = fs::remove_file(&tmp_path);
            return Err(err);
        }
        Ok(())
    }

    pub fn deactivate(&self, name: &str, target: &str) -> io::Result<()> {
        if !self.root.is_absolute() || !is_valid_segment(name) || !is_valid_segment(target) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid component key",
            ));
        }
        checked_dir(&self.root)?;
        checked_dir(&self.root.join(name))?;
        checked_dir(&self.root.join(name).join(target))?;
        let active = self.root.join(name).join(target).join("active");
        match fs::remove_file(active) {
            Ok(()) => Ok(()),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(e),
        }
    }

    pub fn publish(&self, key: &Key, stage: &Path) -> io::Result<()> {
        let dest = self.release_dir(key)?;
        let stage_parent = stage.parent();
        let stage_name = stage.file_name().and_then(|n| n.to_str()).unwrap_or("");
        if stage_parent != Some(self.root.as_path()) || !stage_name.starts_with(".stage-") {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid component staging directory",
            ));
        }
        checked_dir(stage)?;
        release_entry(stage, &key.name, &key.version)?;
        if let Some(parent) = dest.parent() {
            fs::create_dir_all(parent)?;
            let _ = fs::set_permissions(parent, fs::Permissions::from_mode(0o700));
        }
        if let Err(err) = fs::rename(stage, &dest) {
            if release_entry(&dest, &key.name, &key.version).is_err() {
                return Err(err);
            }
        }
        self.activate(key)
    }

    /// Remove older release directories for the same `(name, target)` after activating `key`,
    /// keeping only the active version so updates do not accumulate stale releases on disk.
    pub fn prune_other_versions(&self, key: &Key) -> io::Result<usize> {
        let keep = self.release_dir(key)?;
        let parent = keep
            .parent()
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "invalid store path"))?;
        checked_dir(&self.root)?;
        checked_dir(&self.root.join(&key.name))?;
        checked_dir(parent)?;
        let mut removed = 0usize;
        for entry in fs::read_dir(parent)? {
            let Ok(entry) = entry else { continue; };
            let name = entry.file_name();
            let Some(name_str) = name.to_str() else { continue; };
            if name_str == key.version || name_str == "active" || !is_valid_segment(name_str) {
                continue;
            }
            let path = entry.path();
            let Ok(meta) = fs::symlink_metadata(&path) else { continue; };
            if meta.file_type().is_dir() && fs::remove_dir_all(&path).is_ok() {
                removed += 1;
            }
        }
        Ok(removed)
    }

    pub fn inventory_target(&self, tool: &str, target: &str) -> ComponentTargetInventory {
        let target_dir = self.root.join(tool).join(target);
        if !is_valid_segment(target)
            || checked_dir(&self.root)
                .and_then(|_| checked_dir(&self.root.join(tool)))
                .and_then(|_| checked_dir(&target_dir))
                .is_err()
        {
            return ComponentTargetInventory {
                target: target.to_owned(),
                active: None,
                releases: vec![],
                bytes: 0,
            };
        }
        let active = read_small(&target_dir.join("active"), 129)
            .ok()
            .map(|s| s.trim().to_owned())
            .filter(|v| is_valid_segment(v));

        let mut releases = Vec::new();
        if let Ok(entries) = fs::read_dir(&target_dir) {
            for entry in entries.flatten() {
                let name = entry.file_name().to_string_lossy().into_owned();
                if self.is_verified_release(&target_dir, tool, &name) {
                    let bytes = logical_dir_bytes(&target_dir.join(&name));
                    releases.push(ComponentReleaseInfo {
                        version: name,
                        bytes,
                    });
                }
            }
        }
        if is_cli_tool(tool) {
            releases.sort_by(|a, b| cli_version_order(&b.version, &a.version));
        } else {
            releases.sort_by(|a, b| b.version.cmp(&a.version));
        }
        // The same inventory pass has already inspected every listed release.
        let active = active.filter(|version| releases.iter().any(|release| &release.version == version));
        let bytes = releases.iter().map(|r| r.bytes).sum();
        ComponentTargetInventory {
            target: target.to_owned(),
            active,
            releases,
            bytes,
        }
    }

    pub fn inventory_tool(&self, tool: &str) -> ComponentInventory {
        let default_target = self.target_for(tool);
        let cache_bytes = self.cache_bytes_for(tool);
        let tool_dir = self.root.join(tool);
        if checked_dir(&self.root)
            .and_then(|_| checked_dir(&tool_dir))
            .is_err()
        {
            return ComponentInventory {
                tool: tool.to_owned(),
                active: None,
                releases: vec![],
                bytes: 0,
                cache_bytes: 0,
                targets: vec![],
            };
        }
        let mut target_names = Vec::new();
        if let Ok(entries) = fs::read_dir(&tool_dir) {
            for entry in entries.flatten() {
                let name = entry.file_name().to_string_lossy().into_owned();
                if is_valid_segment(&name)
                    && fs::symlink_metadata(entry.path()).is_ok_and(|m| m.is_dir())
                {
                    target_names.push(name);
                }
            }
        }
        target_names.sort();
        let mut targets = Vec::new();
        for name in &target_names {
            let inv = self.inventory_target(tool, name);
            if !inv.releases.is_empty() || inv.active.is_some() {
                targets.push(inv);
            }
        }
        let primary = targets
            .iter()
            .find(|t| t.target == default_target)
            .cloned()
            .unwrap_or_else(|| self.inventory_target(tool, default_target));
        let total_bytes = if targets.is_empty() {
            primary.bytes
        } else {
            targets.iter().map(|t| t.bytes).sum()
        };
        ComponentInventory {
            tool: tool.to_owned(),
            active: primary.active,
            releases: primary.releases,
            bytes: total_bytes,
            cache_bytes,
            targets,
        }
    }

    fn is_verified_release(&self, target_dir: &Path, tool: &str, version: &str) -> bool {
        if !is_valid_segment(version) {
            return false;
        }
        let release = target_dir.join(version);
        let Ok(meta) = fs::symlink_metadata(&release) else {
            return false;
        };
        if !meta.file_type().is_dir() {
            return false;
        }
        release_entry(&release, tool, version).is_ok()
    }

    fn cache_bytes_for(&self, tool: &str) -> u64 {
        if checked_dir(&self.root).and_then(|_| checked_dir(&self.root.join(".tool-work"))).is_err() { return 0; }
        let cache_dir = self.root.join(".tool-work").join(tool);
        let Ok(meta) = fs::symlink_metadata(&cache_dir) else {
            return 0;
        };
        if !meta.file_type().is_dir() {
            return 0;
        }
        let Ok(entries) = fs::read_dir(&cache_dir) else {
            return 0;
        };
        let mut total = 0u64;
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().into_owned();
            if name.starts_with("archive-") || name.starts_with(".partial-") {
                if let Ok(m) = fs::symlink_metadata(entry.path()) {
                    if m.file_type().is_file() {
                        total = total.saturating_add(m.len());
                    }
                }
            }
        }
        total
    }
}

pub fn logical_dir_bytes(dir: &Path) -> u64 {
    let mut total = 0u64;
    let mut stack = vec![dir.to_path_buf()];
    while let Some(cur) = stack.pop() {
        let Ok(entries) = fs::read_dir(&cur) else {
            continue;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            let Ok(meta) = fs::symlink_metadata(&path) else {
                continue;
            };
            if meta.file_type().is_symlink() {
                continue;
            }
            if meta.file_type().is_dir() {
                stack.push(path);
            } else if meta.file_type().is_file() {
                total = total.saturating_add(meta.len());
            }
        }
    }
    total
}


#[cfg(test)]
mod cli_inventory_tests {
    use super::*;

    #[test]
    fn cli_versions_use_numeric_release_precedence() {
        let mut versions = ["1.9.9", "local-a1", "1.10.0-rc.2", "1.10.0", "1.10.0-rc.10"];
        versions.sort_by(|a, b| cli_version_order(b, a));
        assert_eq!(versions, ["1.10.0", "1.10.0-rc.10", "1.10.0-rc.2", "1.9.9", "local-a1"]);
    }

    #[test]
    fn inventory_and_resolution_agree_on_legacy_and_incomplete_codex() {
        let temp = tempfile::tempdir().unwrap();
        let store = Store::new(temp.path().canonicalize().unwrap());
        let target = store.root.join("codex").join(TOOL_TARGET);
        let mut elf = [0u8; 64];
        elf[..6].copy_from_slice(b"\x7fELF\x02\x01");
        elf[16..18].copy_from_slice(&3u16.to_le_bytes());
        elf[18..20].copy_from_slice(&183u16.to_le_bytes());
        elf[54..56].copy_from_slice(&56u16.to_le_bytes());
        for (version, entry) in [("1.0.0", "codex"), ("2.0.0", "bin/codex")] {
            let release = target.join(version);
            let bin = release.join(entry);
            fs::create_dir_all(bin.parent().unwrap()).unwrap();
            fs::write(&bin, elf).unwrap();
            fs::set_permissions(&bin, fs::Permissions::from_mode(0o700)).unwrap();
            fs::write(release.join(".agclio-source-sha256"), format!("{}\n", "a".repeat(64))).unwrap();
        }
        fs::write(target.join("active"), "2.0.0\n").unwrap();
        let inventory = store.inventory_target("codex", TOOL_TARGET);
        assert_eq!(inventory.releases.len(), 1);
        assert_eq!(inventory.releases[0].version, "1.0.0");
        assert!(inventory.active.is_none());
        let query = CliReleaseQuery {
            abi: "arm64-v8a".into(), libc: "glibc".into(), allow_glibc_loader: false,
            version: None,
        };
        let release = store.resolve_cli_release("codex", &query).unwrap().unwrap();
        assert_eq!(release.version, "1.0.0");
        assert_eq!(release.entry, PathBuf::from("codex"));
        assert!(store.active("codex", TOOL_TARGET).is_err());
        let key = |version: &str| Key { name: "codex".into(), target: TOOL_TARGET.into(), version: version.into() };
        assert!(store.activate(&key("2.0.0")).is_err());
        store.activate(&key("1.0.0")).unwrap();
        assert_eq!(store.active("codex", TOOL_TARGET).unwrap(), target.join("1.0.0/codex"));
    }

    #[test]
    fn prune_other_versions_keeps_only_active_release() {
        let temp = tempfile::tempdir().unwrap();
        let store = Store::new(temp.path().canonicalize().unwrap());
        let target = store.root.join("opencode").join(TOOL_TARGET);
        let mut elf = [0u8; 64];
        elf[..6].copy_from_slice(b"\x7fELF\x02\x01");
        elf[16..18].copy_from_slice(&3u16.to_le_bytes());
        elf[18..20].copy_from_slice(&183u16.to_le_bytes());
        elf[54..56].copy_from_slice(&56u16.to_le_bytes());
        for ver in ["1.0.0", "1.1.0", "1.2.0"] {
            let dir = target.join(ver);
            fs::create_dir_all(&dir).unwrap();
            let bin = dir.join("opencode");
            fs::write(&bin, elf).unwrap();
            fs::set_permissions(&bin, fs::Permissions::from_mode(0o700)).unwrap();
            fs::write(dir.join(".agclio-source-sha256"), format!("{}\n", "a".repeat(64))).unwrap();
        }
        let latest = Key { name: "opencode".into(), target: TOOL_TARGET.into(), version: "1.2.0".into() };
        store.activate(&latest).unwrap();
        let removed = store.prune_other_versions(&latest).unwrap();
        assert_eq!(removed, 2);
        assert!(target.join("1.2.0").is_dir());
        assert!(!target.join("1.0.0").exists());
        assert!(!target.join("1.1.0").exists());
        assert_eq!(store.active("opencode", TOOL_TARGET).unwrap(), target.join("1.2.0/opencode"));
    }
}
