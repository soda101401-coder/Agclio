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
            store_guest_root: None,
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
            entry: "opencode".into(), generation: "first".into(), termux: None, store_guest_root: None,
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
            entry: "bin/codex".into(), generation: "first".into(), termux: None, store_guest_root: None,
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
            store_guest_root: None,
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

    #[test]
    fn zero_copy_guest_cli_import_preserves_pinned_generation() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let store = Store::new(temp.path().join("components"));
        let home = temp.path().join("home");
        fs::create_dir(&home)?;
        for (version, payload) in [("1.6.4", b"old-agy"), ("1.6.5", b"new-agy")] {
            let release = store.root.join("agy/linux-arm64").join(version);
            fs::create_dir_all(&release)?;
            fs::write(release.join(SOURCE_MARKER), format!("{}\n", "a".repeat(64)))?;
            fs::write(release.join("agy"), payload)?;
            fs::set_permissions(release.join("agy"), fs::Permissions::from_mode(0o700))?;
        }
        // Seed a legacy physical copy first.
        let legacy = import_cli(&store, "agy", ImportRequest {
            home: home.clone(),
            target: "linux-arm64".into(),
            version: "1.6.4".into(),
            entry: "agy".into(),
            generation: "01234567-1234-1234-1234-012345678900".into(),
            termux: None,
            store_guest_root: None,
        })?;
        assert!(!legacy.reused);
        assert!(home.join(CLI_HOME).join("agy/1.6.4/01234567-1234-1234-1234-012345678900/package").is_dir());

        // Import 1.6.5 in zero-copy mode. The old generation remains usable
        // until Android's verified, idle retirement removes it.
        let linked = import_cli(&store, "agy", ImportRequest {
            home: home.clone(),
            target: "linux-arm64".into(),
            version: "1.6.5".into(),
            entry: "agy".into(),
            generation: "01234567-1234-1234-1234-012345678901".into(),
            termux: None,
            store_guest_root: Some("/opt/agclio/components".into()),
        })?;
        assert!(!linked.reused && linked.activated);
        let pkg = home.join(CLI_HOME).join("agy/1.6.5/01234567-1234-1234-1234-012345678901/package");
        assert!(fs::symlink_metadata(&pkg)?.file_type().is_symlink());
        assert_eq!(fs::read_link(&pkg)?, Path::new("/opt/agclio/components/agy/linux-arm64/1.6.5"));
        assert_eq!(fs::read(home.join(&legacy.payload))?, b"old-agy");

        // Repeat import reuses the existing zero-copy symlink generation.
        let reused = import_cli(&store, "agy", ImportRequest {
            home: home.clone(),
            target: "linux-arm64".into(),
            version: "1.6.5".into(),
            entry: "agy".into(),
            generation: "01234567-1234-1234-1234-012345678902".into(),
            termux: None,
            store_guest_root: Some("/opt/agclio/components".into()),
        })?;
        assert!(reused.reused && !reused.activated);
        assert!(!home.join(CLI_HOME).join("agy/1.6.5/01234567-1234-1234-1234-012345678902").exists());
        assert_eq!(fs::read(home.join(&legacy.payload))?, b"old-agy");
        Ok(())
    }
