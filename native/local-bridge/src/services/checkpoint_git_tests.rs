use super::*;
#[test]
fn legacy_head_comparison_preserves_history() {
    assert!(!head_changed("main@main", "main@0123456789"));
    assert!(!head_changed("HEAD@HEAD", "HEAD@0123456789"));
    assert!(head_changed("main@main", "other@0123456789"));
    assert!(head_changed("main@0123456789", "main@abcdef0123"));
    assert!(!head_changed("main@0123456789", "main@0123456789"));
    assert!(!head_changed("", "main@0123456789"));
}
#[test]
fn retired_store_names_are_narrow() {
    assert!(valid_retired_name(
        ".rust-deleted-0123456789abcdef-1234-0123456789abcdef0123456789abcdef"
    ));
    assert!(!valid_retired_name(".rust-deleted-0123456789abcdef"));
    assert!(!valid_retired_name(
        ".rust-deleted-0123456789abcdef-1234-0123456789abcdef0123456789abcdeg"
    ));
}
#[test]
fn snapshot_uses_current_ignore_rules_and_preserves_new_nested_repository() {
    let home = tempfile::tempdir().unwrap();
    let project = tempfile::tempdir().unwrap();
    let p = project.path().canonicalize().unwrap();
    assert!(
        Command::new("git")
            .args(["init", "-q"])
            .current_dir(&p)
            .status()
            .unwrap()
            .success()
    );
    fs::create_dir(p.join("nested")).unwrap();
    fs::write(p.join("nested/old.txt"), "old").unwrap();
    fs::write(p.join("a.txt"), "first").unwrap();
    let state = SharedStoreState {
        home_dir: home.path().canonicalize().unwrap(),
        memory_namespace: None,
    };
    write(&state.home_dir, SETTINGS, Some(r#"{"mode":"all"}"#)).unwrap();
    let first = dispatch(&state, "turn", &json!({"project":p,"key":"first"})).unwrap();
    let id = first["result"]["checkpoint"]["id"].as_str().unwrap();
    let store = Store::open(
        &state,
        p.to_str().unwrap().to_owned(),
        settings(&state).unwrap(),
        false,
    )
    .unwrap();
    // Go stored an old copy of project excludes inside the shadow.
    fs::write(store.shadow.join("info/exclude"), "a.txt\n").unwrap();
    drop(store);
    fs::write(p.join("a.txt"), "second").unwrap();
    fs::remove_file(p.join("nested/old.txt")).unwrap();
    assert!(
        Command::new("git")
            .args(["init", "-q"])
            .current_dir(p.join("nested"))
            .status()
            .unwrap()
            .success()
    );
    fs::write(p.join("nested/new.txt"), "new").unwrap();
    let preview = dispatch(&state, "preview", &json!({"project":p,"id":id})).unwrap();
    let files = preview["preview"]["files"].as_array().unwrap();
    assert!(
        files
            .iter()
            .any(|f| f["path"] == "a.txt" && f["change"] == "modified")
    );
    assert!(
        !files
            .iter()
            .any(|f| f["path"].as_str().unwrap().starts_with("nested/"))
    );
    assert!(
        preview["preview"]["warnings"]
            .as_array()
            .unwrap()
            .iter()
            .any(|w| w["kind"] == "repo_new")
    );
    let restore = dispatch(&state, "restore", &json!({"project":p,"id":id})).unwrap();
    assert_eq!(restore["result"]["errors"], json!([]));
    assert_eq!(fs::read_to_string(p.join("a.txt")).unwrap(), "first");
    assert!(!p.join("nested/old.txt").exists());
    assert_eq!(fs::read_to_string(p.join("nested/new.txt")).unwrap(), "new");
    assert!(p.join("nested/.git").is_dir());
}
#[test]
fn truncated_legacy_skip_list_does_not_delete_unrecorded_files() {
    let home = tempfile::tempdir().unwrap();
    let project = tempfile::tempdir().unwrap();
    let p = project.path().canonicalize().unwrap();
    assert!(
        Command::new("git")
            .args(["init", "-q"])
            .current_dir(&p)
            .status()
            .unwrap()
            .success()
    );
    fs::write(p.join("known.txt"), "before").unwrap();
    let state = SharedStoreState {
        home_dir: home.path().canonicalize().unwrap(),
        memory_namespace: None,
    };
    write(&state.home_dir, SETTINGS, Some(r#"{"mode":"all"}"#)).unwrap();
    let first = dispatch(&state, "turn", &json!({"project":p})).unwrap();
    let id = first["result"]["checkpoint"]["id"].as_str().unwrap();
    let store = Store::open(
        &state,
        p.to_str().unwrap().to_owned(),
        settings(&state).unwrap(),
        false,
    )
    .unwrap();
    let mut record = store.find(id).unwrap().clone();
    record["units"][0]
        .as_object_mut()
        .unwrap()
        .remove("skipped_complete");
    record["units"][0]["skipped"] =
        json!((0..200).map(|n| format!("large-{n}")).collect::<Vec<_>>());
    fs::write(p.join("unknown.txt"), "could be a formerly oversized file").unwrap();
    fs::write(p.join("known.txt"), "after").unwrap();
    let current = store.snapshot().unwrap();
    let preview = store.preview(&record, &current).unwrap();
    assert_eq!(preview["deleted"], 0);
    assert_eq!(preview["modified"], 1);
    assert!(
        preview["kept"]
            .as_array()
            .unwrap()
            .iter()
            .any(|p| p == "unknown.txt")
    );
    let current_record = store.find(id).unwrap();
    assert_eq!(
        store.preview(current_record, &current).unwrap()["deleted"],
        1
    );
}
#[test]
fn recreation_uses_no_replace_and_preserves_new_file() {
    let root = tempfile::tempdir().unwrap();
    let plan = RestoreFile {
        root: root.path().canonicalize().unwrap(),
        relative: "restored.txt".into(),
        shown: "restored.txt".into(),
        expected: None,
        desired: Some(Blob {
            mode: "100644".into(),
            data: b"saved".to_vec(),
        }),
    };
    apply_file(&plan).unwrap();
    assert_eq!(
        fs::read(root.path().join("restored.txt")).unwrap(),
        b"saved"
    );
    fs::write(root.path().join("restored.txt"), b"new").unwrap();
    assert!(apply_file(&plan).is_err());
    assert_eq!(fs::read(root.path().join("restored.txt")).unwrap(), b"new");
}
#[test]
fn missing_shadow_never_reinitializes_existing_history() {
    let home = tempfile::tempdir().unwrap();
    let project = tempfile::tempdir().unwrap();
    let p = project.path().canonicalize().unwrap();
    assert!(
        Command::new("git")
            .args(["init", "-q"])
            .current_dir(&p)
            .status()
            .unwrap()
            .success()
    );
    fs::write(p.join("a.txt"), "first").unwrap();
    let state = SharedStoreState {
        home_dir: home.path().canonicalize().unwrap(),
        memory_namespace: None,
    };
    write(&state.home_dir, SETTINGS, Some(r#"{"mode":"all"}"#)).unwrap();
    dispatch(&state, "turn", &json!({"project":p,"chat_id":"c"})).unwrap();
    let store = Store::open(
        &state,
        p.to_str().unwrap().to_owned(),
        settings(&state).unwrap(),
        false,
    )
    .unwrap();
    let shadow = store.shadow.clone();
    let records = store.dir.join("records.json");
    let original = fs::read(&records).unwrap();
    drop(store);
    fs::remove_dir_all(&shadow).unwrap();
    assert!(dispatch(&state, "turn", &json!({"project":p,"chat_id":"c"})).is_err());
    assert!(!shadow.exists());
    assert_eq!(fs::read(records).unwrap(), original);
    assert_eq!(fs::read_to_string(p.join("a.txt")).unwrap(), "first");
}
#[test]
fn periodic_retention_can_expire_last_turn_but_keeps_fresh_undo() {
    let home = tempfile::tempdir().unwrap();
    let project = tempfile::tempdir().unwrap();
    let p = project.path().canonicalize().unwrap();
    assert!(
        Command::new("git")
            .args(["init", "-q"])
            .current_dir(&p)
            .status()
            .unwrap()
            .success()
    );
    fs::write(p.join("a.txt"), "before").unwrap();
    let state = SharedStoreState {
        home_dir: home.path().canonicalize().unwrap(),
        memory_namespace: None,
    };
    write(
        &state.home_dir,
        SETTINGS,
        Some(r#"{"mode":"all","retention_days":1}"#),
    )
    .unwrap();
    let first = dispatch(&state, "turn", &json!({"project":p})).unwrap();
    let id = first["result"]["checkpoint"]["id"].as_str().unwrap();
    let restored = dispatch(&state, "restore", &json!({"project":p,"id":id})).unwrap();
    let undo = restored["result"]["undo_id"].as_str().unwrap();
    let mut store = Store::open_storage(
        &state,
        p.to_str().unwrap().to_owned(),
        settings(&state).unwrap(),
    )
    .unwrap();
    // Make the original turn older than the configured retention.
    store
        .records
        .iter_mut()
        .find(|r| field(r, "id") == id)
        .unwrap()["time"] = json!(now() - 172_800_000);
    write(
        &state.home_dir,
        &format!("{}/records.json", store.relative),
        Some(&encode(&json!(store.records)).unwrap()),
    )
    .unwrap();
    assert_eq!(store.retain("").unwrap().0, 1);
    assert!(store.find(id).is_err());
    assert!(store.find(undo).is_ok());
    // Once the undo expires it is eligible for age retention as well.
    store.records[0]["time"] = json!(now() - 172_800_000);
    write(
        &state.home_dir,
        &format!("{}/records.json", store.relative),
        Some(&encode(&json!(store.records)).unwrap()),
    )
    .unwrap();
    assert_eq!(store.retain("").unwrap().0, 1);
    assert!(store.records.is_empty());
}
#[test]
fn retention_cleans_missing_projects_without_accessing_worktree() {
    let home = tempfile::tempdir().unwrap();
    let project = tempfile::tempdir().unwrap();
    let p = project.path().canonicalize().unwrap();
    assert!(
        Command::new("git")
            .args(["init", "-q"])
            .current_dir(&p)
            .status()
            .unwrap()
            .success()
    );
    fs::write(p.join("a.txt"), "first").unwrap();
    let state = SharedStoreState {
        home_dir: home.path().canonicalize().unwrap(),
        memory_namespace: None,
    };
    write(
        &state.home_dir,
        SETTINGS,
        Some(r#"{"mode":"all","max_per_chat":0}"#),
    )
    .unwrap();
    let first = dispatch(
        &state,
        "turn",
        &json!({"project":p,"agent":"codex","chat_id":"c"}),
    )
    .unwrap();
    let first_id = first["result"]["checkpoint"]["id"].as_str().unwrap();
    fs::write(p.join("a.txt"), "second").unwrap();
    let second = dispatch(
        &state,
        "turn",
        &json!({"project":p,"agent":"claude","chat_id":"c"}),
    )
    .unwrap();
    let second_id = second["result"]["checkpoint"]["id"].as_str().unwrap();
    project.close().unwrap();
    let mut policy = settings(&state).unwrap();
    policy["max_per_chat"] = json!(1);
    let cleanup = cleanup_if_due(&state, &policy).unwrap().unwrap();
    assert_eq!(cleanup["errors"], json!([]));
    assert_eq!(cleanup["pruned"], 1);
    assert!(cleanup_if_due(&state, &policy).unwrap().is_none());
    // A changed policy triggers another pass without waiting 12 hours.
    policy["retention_days"] = json!(1);
    assert!(cleanup_if_due(&state, &policy).unwrap().is_some());
    let store = Store::open_storage(&state, p.to_str().unwrap().to_owned(), policy).unwrap();
    assert!(store.find(first_id).is_err());
    assert!(store.find(second_id).is_ok());
    assert!(store.disk().is_err());
    drop(store);
    let deleted = dispatch(&state, "delete", &json!({"project":p,"all":true})).unwrap();
    assert_eq!(deleted["result"]["deleted"], 1);
    assert!(!p.exists());
}
#[test]
fn standalone_turn_keeps_user_index_and_legacy_ref() {
    let home = tempfile::tempdir().unwrap();
    let project = tempfile::tempdir().unwrap();
    let p = project.path();
    assert!(
        Command::new("git")
            .args(["init", "-q"])
            .current_dir(p)
            .status()
            .unwrap()
            .success()
    );
    fs::write(p.join("a.txt"), "before\n").unwrap();
    fs::write(p.join(".gitignore"), "ignored.txt\n").unwrap();
    fs::write(p.join("ignored.txt"), "private").unwrap();
    let state = SharedStoreState {
        home_dir: home.path().canonicalize().unwrap(),
        memory_namespace: None,
    };
    write(&state.home_dir, SETTINGS, Some(r#"{"mode":"all"}"#)).unwrap();
    let project = p.canonicalize().unwrap();
    let result = dispatch(
        &state,
        "turn",
        &json!({"project":project,"agent":"codex","chat_id":"c","key":"k"}),
    )
    .unwrap();
    assert_eq!(result["result"]["tracked"], true);
    assert!(!p.join(".git/index").exists());
    let id = result["result"]["checkpoint"]["id"].as_str().unwrap();
    fs::write(p.join("a.txt"), "after\n").unwrap();
    let preview = dispatch(&state, "preview", &json!({"project":project,"id":id})).unwrap();
    assert_eq!(preview["preview"]["modified"], 1);
    let diff = dispatch(
        &state,
        "diff",
        &json!({"project":project,"id":id,"path":"a.txt"}),
    )
    .unwrap();
    assert!(diff["diff"].as_str().unwrap().contains("+before"));
    assert_eq!(fs::read_to_string(p.join("a.txt")).unwrap(), "after\n");
    let restore = dispatch(&state, "restore", &json!({"project":project,"id":id})).unwrap();
    assert_eq!(restore["result"]["errors"], json!([]));
    assert_eq!(
        fs::read_to_string(p.join("a.txt")).unwrap(),
        "before
"
    );
    let undo = restore["result"]["undo_id"].as_str().unwrap();
    let undo_result = dispatch(&state, "restore", &json!({"project":project,"id":undo})).unwrap();
    assert_eq!(undo_result["result"]["errors"], json!([]));
    let undo_of_undo = undo_result["result"]["undo_id"].as_str().unwrap();
    assert_eq!(
        fs::read_to_string(p.join("a.txt")).unwrap(),
        "after
"
    );
    assert_eq!(
        fs::read_to_string(p.join("ignored.txt")).unwrap(),
        "private"
    );
    assert!(!p.join(".git/index").exists());
    let second = dispatch(
        &state,
        "turn",
        &json!({"project":project,"agent":"codex","chat_id":"c","key":"k2"}),
    )
    .unwrap();
    let second_id = second["result"]["checkpoint"]["id"].as_str().unwrap();
    let deleted = dispatch(&state, "delete", &json!({"project":project,"ids":[id]})).unwrap();
    assert_eq!(deleted["result"]["deleted"], 1);
    assert!(dispatch(&state, "preview", &json!({"project":project,"id":id})).is_err());
    assert!(
        dispatch(
            &state,
            "preview",
            &json!({"project":project,"id":second_id})
        )
        .is_ok()
    );
    assert_eq!(fs::read_to_string(p.join("a.txt")).unwrap(), "after\n");
    // The per-chat cap keeps the new checkpoint without rejecting turns.
    write(
        &state.home_dir,
        SETTINGS,
        Some(r#"{"mode":"all","max_per_chat":1}"#),
    )
    .unwrap();
    let latest = dispatch(
        &state,
        "turn",
        &json!({"project":project,"agent":"codex","chat_id":"c","key":"k3"}),
    )
    .unwrap();
    assert_eq!(latest["result"]["pruned"], 1);
    assert!(
        dispatch(
            &state,
            "preview",
            &json!({"project":project,"id":second_id})
        )
        .is_err()
    );
    assert!(dispatch(&state, "preview", &json!({"project":project,"id":undo})).is_ok());
    assert!(
        dispatch(
            &state,
            "preview",
            &json!({"project":project,"id":undo_of_undo})
        )
        .is_ok()
    );
    // Simulate a Go incremental index and its extra reachability root.
    let store = Store::open(
        &state,
        project.to_str().unwrap().to_owned(),
        settings(&state).unwrap(),
        false,
    )
    .unwrap();
    let latest_id = latest["result"]["checkpoint"]["id"].as_str().unwrap();
    let tree = store.record_units(store.find(latest_id).unwrap()).unwrap()[0]
        .tree
        .clone();
    store
        .git(None, None)
        .run(&["update-ref", "refs/antigem/last/root", &tree], b"")
        .unwrap();
    let legacy_index = store.dir.join("index/root");
    fs::write(&legacy_index, b"legacy index").unwrap();
    let dir = store.dir.clone();
    let stale = dir.join("index/rust-1234-0123456789abcdef0123456789abcdef");
    fs::create_dir(&stale).unwrap();
    let unknown = dir.join("index/unrecognized");
    fs::write(&unknown, b"preserve").unwrap();
    store
        .git(None, None)
        .run(&["update-ref", "refs/antigem/cp/orphan", &tree], b"")
        .unwrap();
    store.reclaim_caches().unwrap();
    assert!(!legacy_index.exists());
    assert!(!stale.exists());
    assert!(unknown.exists());
    assert!(store.scratch.0.exists());
    assert!(
        store
            .git(None, None)
            .run(&["rev-parse", "--verify", "refs/antigem/last/root"], b"")
            .is_err()
    );
    assert!(
        store
            .git(None, None)
            .run(&["rev-parse", "--verify", "refs/antigem/cp/orphan"], b"")
            .is_ok()
    );
    store.validate_live_refs().unwrap();
    drop(store);
    let all = dispatch(&state, "delete", &json!({"project":project,"all":true})).unwrap();
    // Each restore creates an undo checkpoint, including the restore of
    // the original undo. Both remain alongside the latest chat checkpoint.
    assert_eq!(all["result"]["deleted"], 3);
    assert!(!legacy_index.exists());
    assert!(!dir.exists());
    assert_eq!(all["result"]["size_after"], 0);
    assert!(
        Store::open(
            &state,
            project.to_str().unwrap().to_owned(),
            settings(&state).unwrap(),
            false
        )
        .is_err()
    );
    let fresh = dispatch(
        &state,
        "turn",
        &json!({"project":project,"agent":"codex","chat_id":"c","key":"fresh"}),
    )
    .unwrap();
    assert_eq!(fresh["result"]["tracked"], true);
    assert_eq!(fs::read_to_string(p.join("a.txt")).unwrap(), "after\n");
}
