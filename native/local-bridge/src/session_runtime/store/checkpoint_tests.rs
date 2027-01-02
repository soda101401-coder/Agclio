use super::*;

#[test]
fn stale_checkpoint_after_remove_cannot_restore_deleted_snapshot() {
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(home.path().to_owned());
    let key = SessionKey::validated("default", ProviderId::Dsh, "deleted-checkpoint").unwrap();
    let current = store.replace_snapshot(SessionSnapshot::empty(key.clone()));
    // Exact state captured by the old stream checkpoint before acquiring its shard.
    let mut stale = current.clone();
    stale.revision += 1;
    store.remove_session(&key).unwrap();
    {
        let _persistence = store.lock_persistence(&key);
        store.persist_snapshot(&stale);
    }
    assert!(store.snapshot(&key).is_none(), "late checkpoint cannot recreate deleted durable session");
    assert!(SessionStore::with_home_dir(home.path().to_owned()).snapshot(&key).is_none());

    let latest = store.replace_snapshot(SessionSnapshot::empty(key.clone()));
    let event = store.apply_delta(&key, SessionDelta::MessageAppend {
        message_id: "new".into(), role: "assistant".into(), turn_id: None, delta: "x".repeat(STREAM_CHECKPOINT_BYTES),
    });
    assert_eq!(event.revision, latest.revision+1);
    let durable = SessionStore::with_home_dir(home.path().to_owned()).snapshot(&key).unwrap();
    assert_eq!(durable.revision, event.revision);
    assert_eq!(durable.messages[0].text.len(), STREAM_CHECKPOINT_BYTES);
}

#[test]
fn metadata_inspection_matches_snapshot_for_loaded_cold_and_missing_sessions() {
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(home.path().to_owned());
    let key = SessionKey::validated("work", ProviderId::Acp, "metadata-read").unwrap();
    let missing = SessionKey::validated("work", ProviderId::Acp, "missing").unwrap();
    let mut snap = SessionSnapshot::empty(key.clone());
    snap.native_ext = serde_json::json!({
        "runtimeId": "runtime", "acpProvider": "agent", "cwd": "/project",
        "executionId": "exec", "pendingConfig": {"modelId": "native"}
    });
    store.replace_snapshot(snap);
    store.apply_delta(&key, SessionDelta::MessageAppend {
        message_id: "long".into(), role: "assistant".into(), turn_id: None,
        delta: "long transcript ".repeat(32_768),
    });
    let fields = |s: &SessionSnapshot| {
        (s.revision, s.native_ext["runtimeId"].as_str().map(str::to_owned),
            s.native_ext.get("pendingConfig").and_then(Value::as_object).cloned(),
            s.messages.is_empty(), s.run_state.active_turn_id.clone())
    };
    let cold = SessionStore::with_home_dir(home.path().to_owned());
    for source in [&store, &cold] {
        assert_eq!(source.inspect_snapshot(&key, fields), source.snapshot(&key).as_ref().map(fields));
        assert_eq!(source.inspect_snapshot(&missing, fields), None);
        assert_eq!(source.inspect_snapshot(&key, |s| s.native_ext.get("unknown").cloned()).flatten(), None);
    }
}

#[test]
fn legacy_is_read_only_until_first_mutation_then_retires_and_sql_stays_authoritative(){
    let home=tempfile::tempdir().unwrap();
    let key=SessionKey::validated("work",ProviderId::Codex,"legacy-promotion").unwrap();
    let dir=home.path().join(".agclio/session_runtime");fs::create_dir_all(&dir).unwrap();
    let path=snapshot_file_path(&dir,&key);
    let mut old=SessionSnapshot::empty(key.clone());old.revision=8;old.bridge_epoch=123;
    old.messages=serde_json::from_value(serde_json::json!([{"id":"same","role":"assistant","text":"old","updatedAtMs":1}])).unwrap();
    cold_history::write_snapshot(&path,&old).unwrap();
    let store=SessionStore::with_home_dir(home.path().to_owned());
    assert!(path.exists());
    assert_eq!(store.memory_completion_snapshot(&key,123).unwrap().bridge_epoch,123);
    assert_eq!(store.snapshot(&key).unwrap().messages[0].text,"old");
    let event=store.apply_delta(&key,SessionDelta::MessageAppend{message_id:"same".into(),role:"assistant".into(),turn_id:None,delta:"x".repeat(STREAM_CHECKPOINT_BYTES)});
    assert!(!path.exists());let backup=path.with_extension("json.sqlite-migrated-v1");assert!(backup.is_file());
    let raw=snapshot_backend::read(&dir,&key).unwrap().unwrap();assert_eq!(raw.revision,event.revision);assert_eq!(raw.messages[0].text.len(),3+STREAM_CHECKPOINT_BYTES);
    let restarted=SessionStore::with_home_dir(home.path().to_owned());assert_eq!(restarted.snapshot(&key).unwrap().revision,event.revision);
    assert!(restarted.memory_completion_snapshot(&key,123).is_none());
    restarted.remove_session(&key).unwrap();assert!(!backup.exists());assert!(SessionStore::with_home_dir(home.path().to_owned()).snapshot(&key).is_none());
}

#[test]
fn sql_legacy_directory_failure_does_not_remove_authoritative_row(){
    let home=tempfile::tempdir().unwrap();let store=SessionStore::with_home_dir(home.path().to_owned());
    let key=SessionKey::validated("default",ProviderId::Codex,"blocked-old-path").unwrap();
    let current=store.replace_snapshot(SessionSnapshot::empty(key.clone()));
    let dir=home.path().join(".agclio/session_runtime");fs::create_dir_all(&dir).unwrap();
    let path=snapshot_file_path(&dir,&key);fs::create_dir(&path).unwrap();
    assert!(store.remove_session(&key).is_err());assert!(path.is_dir());
    assert_eq!(snapshot_backend::read(&dir,&key).unwrap().unwrap().revision,current.revision);
}

#[test]
fn claude_fold_cross_row_digests_and_late_tags_survive_raw_sql_checkpoint(){
    let home=tempfile::tempdir().unwrap();
    let store=SessionStore::with_home_dir(home.path().to_owned());
    let key=SessionKey::validated("default",ProviderId::Claude,"fold-durable").unwrap();
    let dir=home.path().join(".agclio/session_runtime");
    let child=serde_json::from_value(serde_json::json!({"id":"child","role":"assistant","text":"first","updatedAtMs":10,
        "meta":{"parent_tool_use_id":"agent-tool"}})).unwrap();
    store.apply_delta(&key,SessionDelta::MessageUpsert{message:child});
    let raw=snapshot_backend::read(&dir,&key).unwrap().unwrap();
    assert!(raw.messages[0].meta.get("foldedIntoParentToolId").is_none());
    let parent=serde_json::from_value(serde_json::json!({"id":"parent","role":"assistant","text":"","updatedAtMs":11,
        "toolCalls":[{"id":"agent-tool","kind":"subagent","name":"Agent","status":"running","meta":{"prompt":"Audit"}}]})).unwrap();
    // Late parent inserts a tag into an already durable child ordinal.
    let folded=store.apply_delta(&key,SessionDelta::MessageUpsert{message:parent});
    assert_eq!(folded.folded_children[0].message_id,"child");
    assert_eq!(folded.folded_children[0].parent_tool_id.as_deref(),Some("agent-tool"));
    assert_eq!(folded.resolved_subagents.as_ref().unwrap()[0].child_activity.as_ref().unwrap().last_text_snippet.as_deref(),Some("first"));
    let raw=snapshot_backend::read(&dir,&key).unwrap().unwrap();
    assert_eq!(raw.messages[0].meta["foldedIntoParentToolId"],"agent-tool");
    assert!(raw.messages[1].tool_calls[0].meta.get("childActivity").is_none());
    assert_eq!(raw.subagents[0].child_activity.as_ref().unwrap().last_text_snippet.as_deref(),Some("first"));
    // Child stream checkpoint modifies a different previously durable parent.
    let event=store.apply_delta(&key,SessionDelta::MessageAppend{message_id:"child".into(),role:"assistant".into(),turn_id:None,delta:"x".repeat(STREAM_CHECKPOINT_BYTES)});
    let raw=snapshot_backend::read(&dir,&key).unwrap().unwrap();
    let live=store.snapshot(&key).unwrap();
    assert_eq!(raw.revision,event.revision);
    assert_eq!(raw.messages,live.messages,"raw SQL rows must match live before normalization can reconstruct missing fold");
    assert!(event.folded_children.is_empty());
    assert_eq!(raw.subagents,event.resolved_subagents.as_ref().unwrap().clone());
    assert_eq!(raw.subagents[0].child_activity.as_ref().unwrap().last_text_snippet.as_deref(),Some(format!("first{}","x".repeat(115)).as_str()));
    let mut stable=raw.clone();
    let (rows,changed,folded)=fold_claude_subagent_digests(&mut stable);
    assert!(rows.is_empty() && !changed && folded.is_empty(),"repeated equal fold must not mark rows");
    let restarted=SessionStore::with_home_dir(home.path().to_owned()).snapshot(&key).unwrap();
    assert_eq!(restarted.messages[1].tool_calls[0].meta,raw.messages[1].tool_calls[0].meta);
    assert_eq!(restarted.subagents[0].child_activity,raw.subagents[0].child_activity);
}
