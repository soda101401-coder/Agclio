use std::{fs, io, path::Path};

pub(in crate::components) const VERSION: &str = "0.3.0-rc.2-agclio-exdev1";
pub(in crate::components) const MARKER: &str = ".agclio-dsh-exdev-preview";

fn has_trial_marker(directory: &Path) -> io::Result<bool> {
    let marker = directory.join(MARKER);
    match fs::symlink_metadata(&marker) {
        Ok(meta) if meta.is_file() && meta.len() <= 128 &&
            fs::read_to_string(marker)?.trim() == VERSION => Ok(true),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(false),
        Ok(_) => Err(io::Error::new(io::ErrorKind::InvalidData, "Invalid DSH preview marker")),
        Err(error) => Err(error),
    }
}

pub(super) fn valid_release(directory: &Path) -> Option<()> {
    let is_trial = directory.file_name().and_then(|s| s.to_str()) == Some(VERSION);
    (has_trial_marker(directory).ok()? == is_trial).then_some(())
}

pub(in crate::components) fn check_capture(
    directory: &Path, target: &str, version: Option<&str>, activate: bool,
) -> io::Result<bool> {
    let trial = has_trial_marker(directory)?;
    if (trial && (activate || target != super::TOOL_TARGET || version.is_some_and(|v| v != VERSION))) ||
        (!trial && version == Some(VERSION)) {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "DSH trial requires its distinct inactive Linux ARM64 slot"));
    }
    Ok(trial)
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::{CliReleaseQuery, Key, Store, TOOL_TARGET};
    use std::os::unix::fs::PermissionsExt;

    #[test]
    fn dsh_trial_requires_explicit_version_and_cannot_be_default() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path().join("components");
        let store = Store::new(&root);
        let key = Key { name: "dsh".into(), target: TOOL_TARGET.into(), version: VERSION.into() };
        let release = root.join(&key.name).join(&key.target).join(&key.version);
        fs::create_dir_all(release.join("bin")).unwrap();
        let npm = release.join("node_modules/@deepseek-ai/dsh");
        fs::create_dir_all(&npm).unwrap();
        fs::write(npm.join("package.json"), "{}").unwrap();
        fs::write(release.join("bin/dsh"), "#!/bin/sh\nexit 0\n").unwrap();
        fs::set_permissions(release.join("bin/dsh"), fs::Permissions::from_mode(0o700)).unwrap();
        fs::write(release.join(".agclio-source-sha256"), "a".repeat(64)).unwrap();
        fs::write(release.join(MARKER), VERSION).unwrap();
        let mut query = CliReleaseQuery { abi: "arm64-v8a".into(), libc: "glibc".into(),
            allow_glibc_loader: false, version: None };
        assert!(store.resolve_cli_release("dsh", &query).unwrap().is_none());
        query.version = Some(VERSION.into());
        assert_eq!(store.resolve_cli_release("dsh", &query).unwrap().unwrap().version, VERSION);
        assert!(store.activate(&key).is_err());
        query.libc = "musl".into();
        assert!(store.resolve_cli_release("dsh", &query).unwrap().is_none());
    }

}
