use super::*;

#[tokio::test]
async fn offline_deployment_preserves_external_script_without_repository_release() {
    let temp = tempfile::tempdir().unwrap();
    let store = Store::new(temp.path().join("components"));
    let home = temp.path().join("home");
    fs::create_dir(&home).unwrap();
    let executable = home.join("opencode");
    fs::write(&executable, b"#!/bin/sh\nexit 0\n").unwrap();
    fs::set_permissions(&executable, fs::Permissions::from_mode(0o700)).unwrap();
    let request = |existing| DeployCli {
        home: home.clone(), preparation_lock: None, termux: None, existing,
        action: DeployAction::Import, store_guest_root: None, job:None,
        query: store::CliReleaseQuery {
            abi: "arm64-v8a".into(), libc: "glibc".into(), allow_glibc_loader: false, version: None,
        },
    };
    let existing = import::ExistingCli { path: executable.clone(), executable: "/root/opencode".into(), version: None };
    let result = deploy_cli(&store, "opencode", request(Some(existing)), |_| {}).await.unwrap();
    assert!(matches!(result, Deployment::Existing { existing: true, version: None, .. }));
    assert!(matches!(deploy_cli(&store, "opencode", request(None), |_| {}).await.unwrap(),
        Deployment::Missing { missing: true }));
    assert_eq!(fs::read(&executable).unwrap(), b"#!/bin/sh\nexit 0\n");
    assert!(!home.join(".local/bin/opencode").exists());
}

#[tokio::test]
async fn deployment_selects_and_imports_without_downloading_or_changing_repository_selection() {
    let temp = tempfile::tempdir().unwrap();
    let store = Store::new(temp.path().join("components"));
    let home = temp.path().join("home");
    fs::create_dir(&home).unwrap();
    let directory = store.root.join("opencode/linux-arm64/1.2.3");
    fs::create_dir_all(&directory).unwrap();
    let mut elf = [0u8; 64];
    elf[..6].copy_from_slice(b"\x7fELF\x02\x01");
    elf[16..18].copy_from_slice(&3u16.to_le_bytes());
    elf[18..20].copy_from_slice(&183u16.to_le_bytes());
    elf[54..56].copy_from_slice(&56u16.to_le_bytes());
    fs::write(directory.join("opencode"), elf).unwrap();
    fs::set_permissions(directory.join("opencode"), fs::Permissions::from_mode(0o700)).unwrap();
    fs::write(directory.join(".agclio-source-sha256"), format!("{}\n", "a".repeat(64))).unwrap();
    let request = |version: &str| DeployCli {
        home: home.clone(),
        preparation_lock: Some(temp.path().join("preparation.lock")), termux: None, existing: None,
        action: DeployAction::Select, store_guest_root: None, job:None,
        query: store::CliReleaseQuery {
            abi: "arm64-v8a".into(), libc: "glibc".into(), allow_glibc_loader: false,
            version: Some(version.into()),
        },
    };
    assert!(matches!(deploy_cli(&store, "opencode", request("missing"), |_| {}).await.unwrap(),
        Deployment::Missing { .. }));
    let Deployment::Imported(selected) = deploy_cli(&store, "opencode", request("1.2.3"), |_| {}).await.unwrap()
        else { panic!("expected native import") };
    assert_eq!(selected.version, "1.2.3");
    assert_eq!(home.join(selected.payload), home.join(".local/bin/opencode").canonicalize().unwrap());
    assert!(store.active("opencode", TOOL_TARGET).is_err());
}

#[test]
fn inventory_only_reads_requested_components() {
    let temp = tempfile::tempdir().unwrap();
    let store = Store::new(temp.path());
    let payload = inventory_payload(&store, ["opencode"]);
    let components = payload["components"].as_array().unwrap();
    assert_eq!(components.len(), 1);
    assert_eq!(components[0]["tool"], "opencode");
    let cli = inventory_payload(&store, ALL_CLI_TOOLS.iter().copied());
    assert_eq!(cli["components"].as_array().unwrap().len(), ALL_CLI_TOOLS.len());
    assert!(cli["components"].as_array().unwrap().iter().all(|item|
        item["tool"].as_str().is_some_and(is_cli_tool)));
}

#[tokio::test]
async fn cli_worker_reuses_release_published_while_waiting() {
    let temp = tempfile::tempdir().unwrap();
    let store = Store::for_arm64_musl(temp.path());
    let key = Key {
        name: "opencode".into(),
        target: store.target_for("opencode").into(),
        version: "1.2.3".into(),
    };
    let work = ToolWorkspace::open(&store, "opencode").unwrap();
    let stage = work.create_stage_dir().unwrap();
    let mut elf = [0u8; 64];
    elf[..6].copy_from_slice(b"\x7fELF\x02\x01");
    elf[16..18].copy_from_slice(&3u16.to_le_bytes());
    elf[18..20].copy_from_slice(&183u16.to_le_bytes());
    elf[54..56].copy_from_slice(&56u16.to_le_bytes());
    let bin = stage.join("opencode");
    fs::write(&bin, elf).unwrap();
    fs::set_permissions(&bin, fs::Permissions::from_mode(0o700)).unwrap();
    fs::write(stage.join(".agclio-source-sha256"), format!("{}\n", "a".repeat(64))).unwrap();

    // Simulate another environment's worker publishing while it owns the lock.
    let publisher_store = store.clone();
    let publisher_key = key.clone();
    let publisher = std::thread::spawn(move || {
        publisher_store.publish(&publisher_key, &stage).unwrap();
        drop(work);
    });
    let mut log = Vec::new();
    let query = store::CliReleaseQuery {
        abi: "arm64-v8a".into(), libc: "musl".into(), allow_glibc_loader: false,
        version: None,
    };
    let work = ToolWorkspace::open_wait(&store, "opencode").unwrap();
    let release = prepare_cli_release(&store, "opencode", &work, query, true, |line| log.push(line.to_owned()))
        .await.unwrap();
    publisher.join().unwrap();

    assert_eq!(release.version, key.version);
    assert_eq!(release.directory.join(release.entry), store.active("opencode", &key.target).unwrap());
    assert_eq!(log, vec!["Reusing opencode 1.2.3".to_owned()]);
    assert!(store.active("opencode", &key.target).is_ok());
    assert!(store.active("opencode", TOOL_TARGET).is_err());
}
