use super::*;
#[test]
fn legacy_undo_requires_review_and_restores_all_files_transactionally() {
    let home = tempfile::tempdir().unwrap();
    let state = SharedStoreState {
        home_dir: home.path().into(),
        memory_namespace: None,
    };
    let dest = format!("{MEM}/global/lesson.md");
    let old = format!("{MEM}/projects/example-12345678/lesson.md");
    let original = "---\nmode: always\nproject: /example\n---\noriginal\n";
    write(&state.home_dir, &dest, Some("moved")).unwrap();
    let record = json!({"applied":{"key":{"id":"global/lesson.md","action":"updated","at":1,
            "changes":[{"id":"global/lesson.md","prev":null},{"id":"projects/example-12345678/lesson.md","prev":original}]}},
            "chats":{},"excluded":{},"future_field":42});
    write(&state.home_dir, STATE, Some(&record.to_string())).unwrap();
    let preview = memory_write(&state, "undo/preview", &json!({"key":"key"})).unwrap();
    assert_eq!(preview["preview"]["changes"][0]["previous"], original);
    let token = preview["preview"]["token"].clone();
    write(&state.home_dir, &dest, Some("later edit")).unwrap();
    assert!(memory_write(&state, "undo", &json!({"key":"key","token":token})).is_err());
    assert_eq!(
        read(&state.home_dir, &dest).unwrap().as_deref(),
        Some("later edit")
    );
    assert!(read(&state.home_dir, &old).unwrap().is_none());
    let reviewed = memory_write(&state, "undo/preview", &json!({"key":"key"})).unwrap();
    assert_eq!(reviewed["preview"]["changes"][1]["current"], "later edit");
    let reply = memory_write(
        &state,
        "undo",
        &json!({"key":"key","token":reviewed["preview"]["token"]}),
    )
    .unwrap();
    assert_eq!(reply["applied"]["undone"], true);
    assert!(read(&state.home_dir, &dest).unwrap().is_none());
    assert_eq!(
        read(&state.home_dir, &old).unwrap().as_deref(),
        Some(original)
    );
    assert!(
        read(&state.home_dir, &format!("{MEM}/INDEX.md"))
            .unwrap()
            .unwrap()
            .contains("projects/example-12345678/lesson.md")
    );
    assert_eq!(raw_state(&state).unwrap()["future_field"], 42);
}
#[test]
fn legacy_undo_rejects_missing_before_images_and_unsafe_ids() {
    let home = tempfile::tempdir().unwrap();
    let state = SharedStoreState {
        home_dir: home.path().into(),
        memory_namespace: None,
    };
    for file in [
        json!({"id":"global/lesson.md"}),
        json!({"id":"global/../secret.md","prev":null}),
    ] {
        let raw =
            json!({"applied":{"key":{"id":"global/lesson.md","action":"saved","changes":[file]}}});
        write(&state.home_dir, STATE, Some(&raw.to_string())).unwrap();
        assert!(memory_write(&state, "undo/preview", &json!({"key":"key"})).is_err());
    }
}

#[test]
fn history_archive_roundtrip_and_conflict_does_not_overwrite() {
    let home = tempfile::tempdir().unwrap();
    let state = SharedStoreState {
        home_dir: home.path().to_path_buf(),
        memory_namespace: None,
    };
    let text = "# Saved\n\nOriginal content\n";
    let entry = json!({"file":"history/no-project/saved.md","title":"Saved","agent":"codex",
            "project":"","started":1,"updated":2,"turns":1,"edited":false});
    let archive = json!({"format":ARCHIVE_FORMAT,"entries":[{"chat_id":"legacy-id","entry":entry,
            "text":text,"sha1":hex::encode(Sha1::digest(text.as_bytes()))}]});
    let body = json!({"archive":archive});
    assert_eq!(history_import(&state, &body).unwrap()["imported"], 1);
    assert_eq!(history_import(&state, &body).unwrap()["unchanged"], 1);
    let exported = history_export(&state, &HashMap::new()).unwrap();
    assert_eq!(exported["archive"], body["archive"]);
    let mut bad = body.clone();
    bad["archive"]["entries"][0]["text"] = json!("different");
    assert!(history_import(&state, &bad).is_err());
    assert_eq!(
        read(
            &state.home_dir,
            ".antigem/memory/history/no-project/saved.md"
        )
        .unwrap()
        .as_deref(),
        Some(text)
    );
}

#[test]
fn history_clear_requires_the_reviewed_inventory_when_provided() {
    let home = tempfile::tempdir().unwrap();
    let state = SharedStoreState {
        home_dir: home.path().into(),
        memory_namespace: None,
    };
    let row = |id: &str, file: &str| {
        json!({"chat_id":id,"entry":{"file":file,"title":id,"agent":"codex",
            "project":"","started":1,"updated":2,"turns":1},"text":"saved","sha1":hex::encode(Sha1::digest(b"saved"))})
    };
    let first = "history/no-project/first.md";
    let second = "history/no-project/second.md";
    history_import(
        &state,
        &json!({"archive":{"format":ARCHIVE_FORMAT,"entries":[row("first",first)]}}),
    )
    .unwrap();
    let digest = hex::encode(sha2::Sha256::digest(b"saved"));
    let expected = json!({"first":{"file":first,"updated":2,"size":5,"text_sha256":digest}});
    history_import(
        &state,
        &json!({"archive":{"format":ARCHIVE_FORMAT,"entries":[row("second",second)]}}),
    )
    .unwrap();
    assert!(memory_write(&state, "history/clear", &json!({"expected":expected})).is_err());
    assert_eq!(
        raw_state(&state).unwrap()["chats"]
            .as_object()
            .unwrap()
            .len(),
        2
    );
    assert_eq!(
        read(&state.home_dir, &format!("{MEM}/{first}"))
            .unwrap()
            .as_deref(),
        Some("saved")
    );
    let updated = json!({"first":{"file":first,"updated":2,"size":5,"text_sha256":digest},"second":{"file":second,"updated":2,"size":5,"text_sha256":digest}});
    write(&state.home_dir, &format!("{MEM}/{first}"), Some("other")).unwrap();
    assert!(memory_write(&state, "history/clear", &json!({"expected":updated})).is_err());
    assert_eq!(
        read(&state.home_dir, &format!("{MEM}/{first}"))
            .unwrap()
            .as_deref(),
        Some("other")
    );
    write(&state.home_dir, &format!("{MEM}/{first}"), Some("saved")).unwrap();
    assert_eq!(
        memory_write(&state, "history/clear", &json!({"expected":updated})).unwrap()["removed"],
        2
    );
    assert_eq!(
        raw_state(&state).unwrap()["excluded"]
            .as_object()
            .unwrap()
            .len(),
        2
    );
}

#[test]
fn history_revision_rejects_stale_edits_and_deletes() {
    use sha2::Digest as _;
    let home = tempfile::tempdir().unwrap();
    let state = SharedStoreState {
        home_dir: home.path().to_path_buf(),
        memory_namespace: None,
    };
    let text = "# Saved\n";
    let file = "history/no-project/saved.md";
    let entry = json!({"file":file,"title":"Saved","agent":"codex","project":"",
            "started":1,"updated":2,"edited":false});
    let archive = json!({"format":ARCHIVE_FORMAT,"entries":[{"chat_id":"legacy-id","entry":entry,
            "text":text,"sha1":hex::encode(Sha1::digest(text.as_bytes()))}]});
    history_import(&state, &json!({"archive":archive})).unwrap();
    let expected = json!({"file":file,"updated":2,"text_sha256":hex::encode(sha2::Sha256::digest(text.as_bytes()))});
    memory_write(
        &state,
        "history/save",
        &json!({"chat_id":"legacy-id","text":"new","expected":expected}),
    )
    .unwrap();
    assert!(
        memory_write(
            &state,
            "history/save",
            &json!({"chat_id":"legacy-id","text":"stale","expected":expected})
        )
        .is_err()
    );
    assert!(
        memory_write(
            &state,
            "history/delete",
            &json!({"chat_id":"legacy-id","expected":expected})
        )
        .is_err()
    );
    assert_eq!(
        read(&state.home_dir, &format!("{MEM}/{file}"))
            .unwrap()
            .as_deref(),
        Some("new\n")
    );
}

#[test]
fn journal_recovers_partial_commit_and_rejects_external_edits() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let a = format!("{MEM}/global/a.md");
    let b = format!("{MEM}/INDEX.md");
    let changes = vec![
        change(root, a.clone(), Some("a".into())).unwrap(),
        change(root, b.clone(), Some("b".into())).unwrap(),
    ];
    write(
        root,
        JOURNAL,
        Some(&serde_json::to_string(&changes).unwrap()),
    )
    .unwrap();
    write(root, &a, Some("a")).unwrap();
    recover(root).unwrap();
    assert_eq!(read(root, &b).unwrap().as_deref(), Some("b"));
    assert!(read(root, JOURNAL).unwrap().is_none());
    let changes = vec![change(root, a.clone(), Some("new".into())).unwrap()];
    write(
        root,
        JOURNAL,
        Some(&serde_json::to_string(&changes).unwrap()),
    )
    .unwrap();
    write(root, &a, Some("external")).unwrap();
    assert!(recover(root).is_err());
    assert_eq!(read(root, &a).unwrap().as_deref(), Some("external"));
}
#[test]
fn recall_only_injects_matching_notes_and_pinned_context() {
    let tmp = tempfile::tempdir().unwrap();
    let state = SharedStoreState {
        home_dir: tmp.path().into(),
        memory_namespace: None,
    };
    let save = |body: Value| memory_write(&state, "save", &body).unwrap();
    save(json!({"file":"ui","scope":"global","description":"聊天界面","text":"圆角使用公共组件"}));
    save(json!({"file":"music","scope":"global","description":"音乐偏好","text":"喜欢说唱"}));
    save(
        json!({"file":"pinned","scope":"global","description":"固定规则","text":"保留签名","mode":"always"}),
    );
    let q = |message: &str| {
        memory_write(
            &state,
            "context",
            &json!({
                "recall_only":true,"message":message,"limit":10
            }),
        )
        .unwrap()
    };
    let result = q("帮我修改聊天界面");
    let text = result["text"].as_str().unwrap();
    assert!(text.contains("圆角使用公共组件"));
    assert!(text.contains("保留签名"));
    assert!(!text.contains("喜欢说唱"));
    assert_eq!(result["listed"], 1);
    assert_eq!(q("继续")["listed"], 0);
    assert_eq!(q("继续")["always"], 1);
}

#[test]
fn recall_stays_in_project_and_has_bounded_output() {
    let tmp = tempfile::tempdir().unwrap();
    let state = SharedStoreState {
        home_dir: tmp.path().into(),
        memory_namespace: None,
    };
    let project_a = tmp.path().join("alpha").to_string_lossy().into_owned();
    let project_b = tmp.path().join("beta").to_string_lossy().into_owned();
    for n in 0..6 {
        memory_write(
            &state,
            "save",
            &json!({"file":format!("layout-{n}"),"scope":"project","project":project_a,
                "description":"layout", "text":"A".repeat(3000)}),
        )
        .unwrap();
    }
    memory_write(
        &state,
        "save",
        &json!({"file":"layout","scope":"project","project":project_b,
            "description":"layout","text":"B_PRIVATE"}),
    )
    .unwrap();
    let result = memory_write(
        &state,
        "context",
        &json!({"recall_only":true,"message":"layout",
            "project":project_a,"limit":50}),
    )
    .unwrap();
    let text = result["text"].as_str().unwrap();
    assert_eq!(result["listed"], 3);
    assert!(text.chars().count() <= 2600);
    assert!(text.contains('…'));
    assert!(!text.contains("B_PRIVATE"));
    let no_project = memory_write(
        &state,
        "context",
        &json!({"recall_only":true,"message":"layout"}),
    )
    .unwrap();
    assert_eq!(no_project["text"], "");
}

#[test]
fn app_memory_output_saves_updates_and_ignores_replays() {
    let tmp = tempfile::tempdir().unwrap();
    let state = SharedStoreState {
        home_dir: tmp.path().into(),
        memory_namespace: None,
    };
    let sync = |text: &str| {
        memory_write(
            &state,
            "sync",
            &json!({
                "write_only":true,"agent":"codex","turns":[{"role":"assistant","text":text}]
            }),
        )
        .unwrap()
    };
    let first = "```antigem-memory\nfile: preference.md\nscope: global\n---\nfirst\n```";
    let update = "```antigem-memory\nfile: preference.md\nscope: global\n---\nupdated\n```";
    assert_eq!(sync(first)["applied"][0]["action"], "saved");
    assert_eq!(sync(update)["applied"][0]["action"], "updated");
    assert_eq!(sync(first)["count"], 0);
    assert_eq!(
        sync("```antigem-memory\nfile: preference.md\nscope: global\ndelete: true\n```")["applied"]
            [0]["action"],
        "error"
    );
    assert_eq!(
        sync("```antigem-memory\nfile: unsafe.md\nscope: project\n---\nno project\n```")["applied"]
            [0]["action"],
        "error"
    );
    assert_eq!(
        sync("~~~md\n```antigem-memory\nfile: example.md\nscope: global\n---\nexample\n```\n~~~")["count"],
        0
    );
    assert_eq!(
        sync("```antigem-memory\nfile: incomplete.md\nscope: global\n---\nincomplete")["count"],
        0
    );
    assert!(
        read(tmp.path(), &format!("{MEM}/global/preference.md"))
            .unwrap()
            .unwrap()
            .contains("updated")
    );
}
#[test]
fn native_import_provenance_survives_user_edits() {
    use sha2::Digest as _;
    let tmp = tempfile::tempdir().unwrap();
    let state = SharedStoreState {
        home_dir: tmp.path().into(),
        memory_namespace: None,
    };
    let hash = hex::encode(sha2::Sha256::digest(b"lesson"));
    let source = format!("native-v1:agy:rule:{hash}:{hash}:{hash}");
    let saved = memory_write(
        &state,
        "save",
        &json!({"file":"lesson","scope":"global","text":"lesson","source":source}),
    )
    .unwrap();
    assert_eq!(saved["memory"]["source"].as_str(), Some(source.as_str()));
    let edited = memory_write(
        &state,
        "save",
        &json!({"id":"global/lesson.md","file":"lesson","scope":"global","text":"edited"}),
    )
    .unwrap();
    assert_eq!(edited["memory"]["source"].as_str(), Some(source.as_str()));
    assert!(
        memory_write(
            &state,
            "save",
            &json!({"file":"invalid","text":"different","source":source})
        )
        .is_err()
    );
    assert!(
        memory_write(
            &state,
            "save",
            &json!({"id":"global/lesson.md","file":"lesson","text":"lesson","source":source})
        )
        .is_err()
    );
}
#[test]
fn unchanged_transaction_preserves_file_and_rejects_stale_preflight() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let path = format!("{MEM}/global/lesson.md");
    write(root, &path, Some("same")).unwrap();
    let metadata = fs::metadata(root.join(&path)).unwrap();
    let unchanged = change(root, path.clone(), Some("same".into())).unwrap();
    commit(root, vec![unchanged]).unwrap();
    assert_eq!(
        fs::metadata(root.join(&path)).unwrap().modified().unwrap(),
        metadata.modified().unwrap()
    );
    assert!(read(root, JOURNAL).unwrap().is_none());
    let stale = change(root, path.clone(), Some("same".into())).unwrap();
    write(root, &path, Some("external")).unwrap();
    assert!(commit(root, vec![stale]).is_err());
    assert_eq!(read(root, &path).unwrap().as_deref(), Some("external"));
}
#[test]
fn transaction_does_not_replace_a_newly_occupied_destination() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let dest = format!("{MEM}/global/lesson.md");
    let planned = change(root, dest.clone(), Some("new".into())).unwrap();
    assert!(planned.before.is_none());
    write(root, &dest, Some("external")).unwrap();
    assert!(commit(root, vec![planned]).is_err());
    assert_eq!(read(root, &dest).unwrap().as_deref(), Some("external"));
}
#[test]
fn stale_memory_revision_cannot_overwrite_or_delete() {
    use sha2::Digest as _;
    let tmp = tempfile::tempdir().unwrap();
    let state = SharedStoreState {
        home_dir: tmp.path().into(),
        memory_namespace: None,
    };
    memory_write(&state, "save", &json!({"file":"lesson","text":"first"})).unwrap();
    let mut expected = memory_values(&state).unwrap().remove(0);
    expected["text_sha256"] = json!(hex::encode(sha2::Sha256::digest(b"first")));
    memory_write(
        &state,
        "save",
        &json!({"id":"global/lesson.md","file":"lesson","text":"second","expected":expected}),
    )
    .unwrap();
    assert!(
        memory_write(
            &state,
            "save",
            &json!({"id":"global/lesson.md","file":"lesson","text":"stale","expected":expected})
        )
        .is_err()
    );
    assert!(
        memory_write(
            &state,
            "delete",
            &json!({"id":"global/lesson.md","expected":expected})
        )
        .is_err()
    );
    assert_eq!(memory_values(&state).unwrap()[0]["text"], "second");
}
#[test]
fn memory_save_reply_is_the_persisted_revision() {
    let tmp = tempfile::tempdir().unwrap();
    let state = SharedStoreState {
        home_dir: tmp.path().into(),
        memory_namespace: None,
    };
    let saved = memory_write(
        &state,
        "save",
        &json!({"file":"lesson","text":"one\r\ntwo","mode":" PINNED "}),
    )
    .unwrap();
    let mut expected = saved["memory"].clone();
    let inventory = memory_values(&state).unwrap().remove(0);
    assert_eq!(expected, inventory);
    assert_eq!(expected["mode"], "always");
    assert_eq!(expected["text"], "one\ntwo");
    expected["text_sha256"] = json!(hex::encode(sha2::Sha256::digest(b"one\ntwo")));
    memory_write(
        &state,
        "save",
        &json!({"id":"global/lesson.md","file":"lesson","text":"edited","expected":expected}),
    )
    .unwrap();
}
#[test]
fn manual_memory_roundtrip_retains_format_and_index() {
    let tmp = tempfile::tempdir().unwrap();
    let state = SharedStoreState {
        home_dir: tmp.path().into(),
        memory_namespace: None,
    };
    let value = memory_write(
        &state,
        "save",
        &json!({"file":"My memory","scope":"global","text":"keep me","mode":"always"}),
    )
    .unwrap();
    assert_eq!(value["memory"]["id"], "global/my-memory.md");
    assert!(
        read(tmp.path(), ".antigem/memory/INDEX.md")
            .unwrap()
            .unwrap()
            .contains("global/my-memory.md")
    );
    memory_write(&state, "delete", &json!({"id":"global/my-memory.md"})).unwrap();
    assert!(
        read(tmp.path(), ".antigem/memory/global/my-memory.md")
            .unwrap()
            .is_none()
    );
}

#[test]
fn checkpoint_bind_keeps_unrecognized_fields_and_does_not_open_git() {
    let home = tempfile::tempdir().unwrap();
    let state = SharedStoreState { home_dir: home.path().into(), memory_namespace: None };
    let project = home.path().canonicalize().unwrap().join("absent-project");
    let project = project.to_str().unwrap();
    let dir = home.path().join(checkpoint_relative(project));
    let body = json!({"project":project,"id":"cp","key":"message"});
    assert_eq!(locked(&state, || checkpoint_write(&state, "bind", &body)).unwrap_err().kind(), io::ErrorKind::NotFound);
    assert!(!dir.exists());

    fs::create_dir_all(&dir).unwrap();
    let file = dir.join("records.json");
    fs::write(dir.join("project.json"), json!({"path":project}).to_string()).unwrap();
    let fixture = r#"[{"id":"cp","id":"cp","time":1,"kind":"turn","units":[]}]"#;
    fs::write(&file, fixture).unwrap();
    assert!(locked(&state, || checkpoint_write(&state, "bind", &body)).is_err());
    assert_eq!(fs::read_to_string(&file).unwrap(), fixture);

    let mut expected = json!([{"id":"cp","time":1,"kind":"turn","units":[{"tree":"existing","future":true}]}]);
    fs::write(&file, expected.to_string()).unwrap();
    for _ in 0..2 {
        assert_eq!(locked(&state, || checkpoint_write(&state, "bind", &body)).unwrap()["success"], true);
    }
    expected[0]["keys"] = json!(["message"]);
    assert_eq!(serde_json::from_slice::<Value>(&fs::read(&file).unwrap()).unwrap(), expected);
    assert_eq!(checkpoint_lookup(&state, &json!({"project":project,"keys":["message"]})).unwrap()["checkpoints"]["message"]["id"], "cp");
    assert!(!dir.join("git").exists() && !dir.join("index").exists());
    assert!(!home.path().join(JOURNAL).exists());
}
