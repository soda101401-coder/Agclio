use super::store::{Key, Store, entrypoint_for, is_valid_segment, require_executable};
use serde::Deserialize;
use std::{
    fs::{self, File, Metadata},
    io::{self, BufReader, Read},
    os::unix::fs::{PermissionsExt, symlink},
    path::{Component, Path, PathBuf},
};

const CLI_HOME: &str = ".local/share/agclio/cli";
const SOURCE_MARKER: &str = ".agclio-source-sha256";

#[derive(Deserialize)]
pub(super) struct ImportRequest {
    home: PathBuf,
    target: String,
    version: String,
    entry: String,
    generation: String,
    launcher: Option<String>,
    active_package: Option<PathBuf>,
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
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

// Retain the environment's immutable version layout. Existing processes can
// keep their pinned payload while the terminal alias atomically switches.
pub(super) fn import_cli(store: &Store, tool: &str, request: ImportRequest) -> io::Result<bool> {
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

    let versions = request.home.join(CLI_HOME).join(tool).join(version);
    // Direct CLI entries can be resolved from the actual environment alias.
    // Only Android-generated launchers need the caller's package hint.
    let active_package = if request.launcher.is_some() {
        request.active_package
    } else {
        let entry = Path::new(&request.entry);
        request.home.join(".local/bin").join(tool).canonicalize().ok()
            .and_then(|resolved| {
                let package = resolved.ancestors().nth(entry.components().count())?;
                (package.join(entry) == resolved).then(|| package.to_path_buf())
            })
    };
    if let Some(active) = active_package {
        if active.file_name().and_then(|v| v.to_str()) == Some("package")
            && active.parent().and_then(Path::parent) == Some(versions.as_path())
            && canonical_directory(&active).is_ok()
            && identical_package(&source, &active).unwrap_or(false)
        {
            return Ok(true);
        }
    }

    let bin = request.home.join(".local/bin");
    for path in [&bin, &versions] {
        // Inspect existing ancestors before creating directories so a symlink
        // cannot redirect a create into a different environment.
        let ancestor = path.ancestors().find(|ancestor| ancestor.symlink_metadata().is_ok())
            .ok_or_else(|| invalid("Missing CLI installation directory"))?;
        canonical_directory(ancestor)?;
        fs::create_dir_all(path)?;
        canonical_directory(path)?;
    }
    let stage = tempfile::Builder::new().prefix(".cli-import-").tempdir_in(&versions)?;
    copy_package(&source, &stage.path().join("package"), &source)?;
    require_executable(&stage.path().join("package").join(&request.entry))?;
    let relative_entry = if let Some(launcher) = request.launcher {
        let path = stage.path().join("launcher");
        fs::write(&path, launcher)?;
        fs::set_permissions(path, fs::Permissions::from_mode(0o700))?;
        PathBuf::from("launcher")
    } else {
        Path::new("package").join(&request.entry)
    };

    let alias = tempfile::Builder::new().prefix(".cli-alias-").tempdir_in(&bin)?;
    let temporary_alias = alias.path().join(tool);
    let generation = versions.join(&request.generation);
    if generation.symlink_metadata().is_ok() {
        return Err(io::Error::new(io::ErrorKind::AlreadyExists, "CLI generation already exists"));
    }
    let target = Path::new("../share/agclio/cli").join(tool).join(version).join(&request.generation).join(relative_entry);
    symlink(target, &temporary_alias)?;
    fs::rename(stage.path(), &generation)?;
    if let Err(error) = fs::rename(temporary_alias, bin.join(tool)) {
        let _ = fs::remove_dir_all(generation);
        return Err(error);
    }
    Ok(false)
}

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

        let request = |generation: &str, active_package| ImportRequest {
            home: home.clone(),
            target: "linux-arm64".into(),
            version: "1.2.3".into(),
            entry: "opencode".into(),
            generation: generation.into(),
            launcher: None,
            active_package,
        };
        let versions = home.join(CLI_HOME).join("opencode/1.2.3");
        let alias = home.join(".local/bin/opencode");
        assert!(!import_cli(&store, "opencode", request("first", None))?);
        let first = versions.join("first/package");
        assert_eq!(alias.canonicalize()?, first.join("opencode"));
        // Rust discovers the active package without an Android-side lookup.
        assert!(import_cli(&store, "opencode", request("second", None))?);
        assert!(!versions.join("second").exists());

        fs::write(first.join("opencode"), b"edited!")?;
        assert!(!import_cli(&store, "opencode", request("second", Some(first.clone())))?);
        let second = versions.join("second/package");
        assert_eq!(alias.canonicalize()?, second.join("opencode"));
        assert_eq!(fs::read(first.join("opencode"))?, b"edited!");
        assert_eq!(fs::read(second.join("helpers/cli"))?, b"release");

        symlink(&home, source.join("invalid"))?;
        assert!(import_cli(&store, "opencode", request("third", None)).is_err());
        assert_eq!(alias.canonicalize()?, second.join("opencode"));
        assert!(!versions.join("third").exists());
        Ok(())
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
            launcher: None,
            active_package: None,
        };
        let alias = ".local/bin/opencode";
        assert!(!import_cli(&store, "opencode", request(&termux, "1.2.3", "first"))?);
        assert!(!import_cli(&store, "opencode", request(&linux, "1.2.3", "first"))?);
        let pinned_termux = termux.join(alias).canonicalize()?;
        let pinned_linux = linux.join(alias).canonicalize()?;
        assert_ne!(pinned_termux, pinned_linux);

        assert!(!import_cli(&store, "opencode", request(&termux, "1.2.4", "second"))?);
        assert_ne!(termux.join(alias).canonicalize()?, pinned_termux);
        assert_eq!(fs::read(termux.join(alias))?, b"new-release");
        assert_eq!(fs::read(pinned_termux)?, b"old-release");
        assert_eq!(linux.join(alias).canonicalize()?, pinned_linux);
        assert_eq!(fs::read(linux.join(alias))?, b"old-release");
        assert_eq!(fs::read(termux.join(auth_path))?, b"termux-account");
        assert_eq!(fs::read(linux.join(auth_path))?, b"linux-account!");
        assert_eq!(
            fs::read(store.root.join("opencode/linux-arm64/1.2.3/opencode"))?,
            b"old-release"
        );
        Ok(())
    }
}
