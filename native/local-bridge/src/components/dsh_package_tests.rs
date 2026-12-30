use super::*;

#[test]
fn retired_dsh_cannot_replace_the_official_package() -> io::Result<()> {
    use super::super::store::{CliReleaseQuery, TOOL_TARGET};
    const VERSION: &str = "0.3.0-rc.2-agclio-exdev1";
    const MARKER: &str = ".agclio-dsh-exdev-preview";
    let temp = tempfile::tempdir()?;
    let repo = Store::new(temp.path().join("components"));
    let home = temp.path().join("home");
    fs::create_dir(&home)?;
    let package = |dir: &Path, body: &str| -> io::Result<()> {
        fs::create_dir_all(dir.join("bin"))?;
        let npm = dir.join("node_modules/@deepseek-ai/dsh");
        fs::create_dir_all(&npm)?;
        fs::write(npm.join("package.json"), r#"{"version":"0.3.0-rc.2"}"#)?;
        fs::write(dir.join("bin/dsh"), body)?;
        fs::set_permissions(dir.join("bin/dsh"), fs::Permissions::from_mode(0o700))
    };
    let official = temp.path().join("official");
    let trial = temp.path().join("trial");
    package(&official, "official")?;
    package(&trial, "test")?;
    fs::write(trial.join(MARKER), VERSION)?;
    let capture = |source: &Path, version: &str, activate| {
        capture_dsh(
            &repo,
            CaptureRequest {
                source: source.to_path_buf(),
                target: Some(TOOL_TARGET.into()),
                version: Some(version.into()),
                activate,
            },
        )
    };
    let official_version = capture(&official, "0.3.0-rc.2", true)?;
    let alias = home.join(".local/bin/dsh");
    let select = |version: &str, generation: &str| {
        import_cli(
            &repo,
            "dsh",
            ImportRequest {
                home: home.clone(),
                target: TOOL_TARGET.into(),
                version: version.into(),
                entry: "bin/dsh".into(),
                generation: generation.into(),
                termux: None,
                store_guest_root: None,
            },
        )
    };
    select(&official_version, "official")?;
    let initial = alias.canonicalize()?;
    assert!(capture(&trial, VERSION, true).is_err());
    assert!(capture(&trial, "0.3.0-rc.3", false).is_err());
    assert!(capture(&trial, VERSION, false).is_err());
    assert!(capture(&official, VERSION, false).is_err());
    let query = |v: Option<&str>| CliReleaseQuery {
        abi: "arm64-v8a".into(),
        libc: "glibc".into(),
        allow_glibc_loader: false,
        version: v.map(str::to_owned),
    };
    for version in [VERSION, "local-a3160e0bec"] {
        let key = Key {
            name: "dsh".into(),
            target: TOOL_TARGET.into(),
            version: version.into(),
        };
        let old = repo.release_dir(&key)?;
        package(&old, "#!/bin/sh\n# old")?;
        if version != VERSION {
            fs::write(old.join(MARKER), VERSION)?;
        }
        fs::write(old.join(SOURCE_MARKER), package_digest(&old)?)?;
        let existing = ExistingCli {
            path: old.join("bin/dsh"),
            version: Some(version.into()),
            executable: "dsh".into(),
        };
        assert!(!existing.compatible("dsh", &query(None), false));
        assert!(repo.resolve_cli_release("dsh", &query(Some(version)))?.is_none());
        assert!(repo.activate(&key).is_err());
        assert!(select(version, "retired").is_err());
    }
    let release = repo.resolve_cli_release("dsh", &query(None))?.unwrap();
    assert_eq!(release.version, official_version);
    assert_eq!(alias.canonicalize()?, initial);
    assert_eq!(fs::read(repo.active("dsh", TOOL_TARGET)?)?, b"official");
    assert_eq!(fs::read(&initial)?, b"official");
    Ok(())
}
