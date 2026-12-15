use super::*;

    #[test]
    fn dsh_trial_capture_switch_and_rollback_keep_official_default() -> io::Result<()> {
        use super::super::store::{dsh_preview::{MARKER, VERSION}, TOOL_TARGET};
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
        let capture = |source: &Path, version: &str, activate| capture_dsh(&repo, CaptureRequest {
            source: source.to_path_buf(), target: Some(TOOL_TARGET.into()), version: Some(version.into()), activate,
        });
        let official_version = capture(&official, "0.3.0-rc.2", true)?;
        let alias = home.join(".local/bin/dsh");
        let select = |version: &str, generation: &str| import_cli(&repo, "dsh", ImportRequest {
            home: home.clone(), target: TOOL_TARGET.into(), version: version.into(),
            entry: "bin/dsh".into(), generation: generation.into(), termux: None,
        });
        select(&official_version, "official")?;
        let initial = alias.canonicalize()?;
        assert!(capture(&trial, VERSION, true).is_err());
        assert!(capture(&trial, "0.3.0-rc.3", false).is_err());
        let selected = capture(&trial, VERSION, false)?;
        assert_eq!(selected, VERSION);
        assert_eq!(alias.canonicalize()?, initial);
        fs::write(trial.join("bin/dsh"), "changed test")?;
        assert!(capture(&trial, VERSION, false).is_err());
        assert_eq!(fs::read(repo.active("dsh", TOOL_TARGET)?)?, b"official");
        select(&selected, "trial")?;
        assert_eq!(fs::read(alias.canonicalize()?)?, b"test");
        assert_eq!(fs::read(repo.active("dsh", TOOL_TARGET)?)?, b"official");
        select(&official_version, "restore")?;
        assert_eq!(alias.canonicalize()?, initial);
        assert_eq!(fs::read(&initial)?, b"official");
        Ok(())
    }
