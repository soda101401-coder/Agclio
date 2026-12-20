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

#[test]
fn inventory_reports_download_cache_without_a_published_tool() {
    let temp = tempfile::tempdir().unwrap();
    let store = Store::new(temp.path().canonicalize().unwrap());
    let cache = store.root.join(".tool-work").join("node");
    fs::create_dir_all(&cache).unwrap();
    fs::write(cache.join("archive-fixture"), b"cache").unwrap();
    fs::write(cache.join(".partial-fixture"), b"partial").unwrap();
    fs::write(cache.join("lock"), b"ignore").unwrap();

    assert!(!store.root.join("node").exists());
    let inventory = store.inventory_tool("node");
    assert_eq!(inventory.cache_bytes, 12);
    assert_eq!(inventory.bytes, 0);
    assert!(inventory.active.is_none());
    assert!(inventory.releases.is_empty());
    assert!(inventory.targets.is_empty());
}
