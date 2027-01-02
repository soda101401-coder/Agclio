//! Durability and deletion regression tests for SessionRuntime.

use super::*;

#[test]
fn reconnect_reloads_evicted_durable_snapshot_and_advances_revision() {
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(home.path().to_path_buf());
    let chosen = SessionKey::validated("work", ProviderId::Dsh, "same-id").unwrap();
    let same_id_other_profile = SessionKey::validated("personal", ProviderId::Dsh, "same-id").unwrap();
    let same_id_other_provider = SessionKey::validated("work", ProviderId::Codex, "same-id").unwrap();
    let mut old = SessionSnapshot::empty(chosen.clone());
    old.revision = 12;
    old.native_ext = json!({"value":"durable chosen"});
    let old = store.replace_snapshot(old);
    for key in [&same_id_other_profile, &same_id_other_provider] {
        let mut other = SessionSnapshot::empty(key.clone());
        other.native_ext = json!({"value":"other scope"});
        store.replace_snapshot(other);
    }
    std::thread::sleep(std::time::Duration::from_millis(10));
    for index in 0..258 {
        let unrelated = SessionKey::validated("work", ProviderId::Dsh, format!("other-{index}")).unwrap();
        let (_unused_receiver, _) = store.subscribe(&unrelated, None);
    }
    assert!(store.list_keys_for("work", Some(ProviderId::Dsh)).contains(&chosen));

    let snapshot = store.snapshot(&chosen).expect("snapshot read must fall back to disk");
    assert_eq!(snapshot.key, chosen);
    assert_eq!(snapshot.revision, old.revision);
    assert_eq!(snapshot.native_ext, old.native_ext);
    for key in [&same_id_other_profile, &same_id_other_provider] {
        assert_eq!(store.snapshot(key).unwrap().native_ext, json!({"value":"other scope"}));
    }
    let (mut first, replay) = store.subscribe_with_epoch(&chosen, Some(old.revision-1), Some(old.bridge_epoch));
    match replay {
        ReplayResult::FullSnapshot(snapshot) => {
            assert_eq!(snapshot.revision, old.revision);
            assert_eq!(snapshot.bridge_epoch, old.bridge_epoch);
            assert_eq!(snapshot.native_ext, old.native_ext);
        }
        ReplayResult::Events(_) => panic!("eviction drops replay deltas; send the restored snapshot"),
    }
    let (mut second, replay) = store.subscribe_with_epoch(&chosen, Some(old.revision), Some(old.bridge_epoch));
    assert!(matches!(replay, ReplayResult::Events(events) if events.is_empty()));
    let event = store.apply_delta(&chosen, SessionDelta::MessageAppend {
        message_id: "post-eviction".into(), role: "assistant".into(), turn_id: None, delta: "live".into(),
    });
    assert_eq!(event.revision, old.revision+1);
    assert_eq!(first.try_recv().unwrap().revision, event.revision);
    assert_eq!(second.try_recv().unwrap().key, chosen);

    store.remove_session(&chosen).unwrap();
    assert!(store.snapshot(&chosen).is_none());
    assert_eq!(store.snapshot_or_empty(&chosen).revision, 0);
    assert!(!store.list_keys_for("work", Some(ProviderId::Dsh)).contains(&chosen));
}

#[test]
fn evicted_slot_rejects_corrupt_durable_snapshot_and_does_not_mix_scope() {
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(home.path().to_path_buf());
    let chosen = SessionKey::validated("personal", ProviderId::Dsh, "chosen").unwrap();
    let alternate = SessionKey::validated("work", ProviderId::Dsh, "chosen").unwrap();
    let mut initial = SessionSnapshot::empty(chosen.clone());
    initial.native_ext = json!({"value":"original"});
    store.replace_snapshot(initial);
    let root=home.path().join("agent-data/profiles/personal");
    let conn=crate::services::app_db::open_write(&root).unwrap();
    std::thread::sleep(std::time::Duration::from_millis(10));
    for index in 0..256 {
        let unrelated = SessionKey::validated("work", ProviderId::Codex, format!("other-{index}")).unwrap();
        let (_unused_receiver, _) = store.subscribe(&unrelated, None);
    }
    assert!(store.list_keys_for("personal", Some(ProviderId::Dsh)).contains(&chosen));
    conn.execute("UPDATE runtime_snapshot SET header='truncated{' WHERE provider='dsh' AND conversation='chosen'",[]).unwrap();
    assert!(store.snapshot(&chosen).is_none());
    let mut wrong = SessionSnapshot::empty(alternate.clone());
    wrong.native_ext = json!({"value":"other scope"});
    conn.execute("UPDATE runtime_snapshot SET header=?1 WHERE provider='dsh' AND conversation='chosen'",[serde_json::to_string(&wrong).unwrap()]).unwrap();
    assert!(store.snapshot(&chosen).is_none());
    let (_rx, opened) = store.subscribe(&chosen, None);
    assert!(matches!(opened, ReplayResult::FullSnapshot(snapshot) if snapshot.key == chosen && snapshot.native_ext.is_null()));
}

#[test]
fn eviction_keeps_unflushed_and_running_slots_without_subscribers() {
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(home.path().to_path_buf());
    let dirty = SessionKey::validated("default", ProviderId::Dsh, "offscreen-dirty").unwrap();
    let running = SessionKey::validated("default", ProviderId::Codex, "offscreen-running").unwrap();
    let unchanged = SessionKey::validated("default", ProviderId::Dsh, "idle-evictable").unwrap();
    store.replace_snapshot(SessionSnapshot::empty(dirty.clone()));
    store.replace_snapshot(SessionSnapshot::empty(unchanged.clone()));
    let mut active = SessionSnapshot::empty(running.clone());
    active.run_state.phase = RunPhase::Running;
    let active = store.replace_snapshot(active);
    let append = |chunk: &str| SessionDelta::MessageAppend {
        message_id: "m".into(), role: "assistant".into(), turn_id: None, delta: chunk.into(),
    };
    let dirty_revision = store.apply_delta(&dirty, append("unflushed")).revision;
    std::thread::sleep(std::time::Duration::from_millis(10));
    for index in 0..258 {
        let scratch = SessionKey::validated("default", ProviderId::Dsh, format!("scratch-scope-{index}")).unwrap();
        let (_rx, _) = store.subscribe(&scratch, None);
    }
    assert!(store.list_keys_for("default", Some(ProviderId::Codex)).contains(&running));
    let restored = store.snapshot(&dirty).unwrap();
    assert_eq!(restored.revision, dirty_revision);
    assert_eq!(restored.messages[0].text, "unflushed");
    assert!(store.list_keys_for("default", Some(ProviderId::Dsh)).contains(&unchanged));
    let (_, replay) = store.subscribe_with_epoch(&dirty, Some(dirty_revision), Some(restored.bridge_epoch));
    assert!(matches!(replay, ReplayResult::Events(events) if events.is_empty()));
    assert_eq!(store.apply_delta(&dirty, append(" tail")).revision, dirty_revision + 1);
    assert_eq!(store.snapshot(&running).unwrap().revision, active.revision);
}

#[test]
fn failed_snapshot_write_does_not_make_a_revision_evictable() {
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(home.path().to_path_buf());
    let chosen = SessionKey::validated("default", ProviderId::Dsh, "write-fails").unwrap();
    store.replace_snapshot(SessionSnapshot::empty(chosen.clone()));
    let conn=crate::services::app_db::open_write(&home.path().join("agent-data/profiles/default")).unwrap();
    conn.execute_batch("CREATE TRIGGER fail_snapshot_write BEFORE UPDATE ON runtime_snapshot WHEN NEW.conversation='write-fails' BEGIN SELECT RAISE(ABORT,'injected write failure'); END;").unwrap();
    let mut intended = SessionSnapshot::empty(chosen.clone());
    intended.native_ext = json!({"kept":"last in-memory revision"});
    let updated = store.replace_snapshot(intended);
    std::thread::sleep(std::time::Duration::from_millis(10));
    for index in 0..256 {
        let scratch = SessionKey::validated("default", ProviderId::Dsh, format!("full-{index}")).unwrap();
        let (_rx, _) = store.subscribe(&scratch, None);
    }
    let actual = store.snapshot(&chosen).unwrap();
    assert_eq!(actual.revision, updated.revision);
    assert_eq!(actual.native_ext, updated.native_ext);
}

#[tokio::test]
async fn delete_reports_native_accept_and_local_unlink_failure_separately() {
    use axum::{Json, body::to_bytes, extract::State, http::{HeaderMap, StatusCode}};
    use std::sync::atomic::Ordering;
    use super::super::types::SessionCommand;

    async fn delete(runtime: &SessionRuntime, id: &str) -> (StatusCode, Value) {
        let mut headers = HeaderMap::new();
        headers.insert("x-agclio-persistence-environment", "shared:work".parse().unwrap());
        let response = super::super::dispatch_command(
            State(runtime.clone()),
            headers,
            axum::extract::Query(super::super::CommandQuery { profile: None, runtime_id: None }),
            Json(SessionCommand::Delete { provider: ProviderId::Codex, conversation_id: id.into() }),
        ).await;
        let status = response.status();
        let body = to_bytes(response.into_body(), 65536).await.unwrap();
        (status, serde_json::from_slice(&body).unwrap())
    }

    let home = tempfile::tempdir().unwrap();
    let builder = SessionRuntime::builder_with_home(home.path().to_path_buf());
    let store = builder.store();
    let runtime = builder.register_driver(Arc::new(MockDriver { provider: ProviderId::Codex, store: store.clone() })).build();
    let blocked = SessionKey::validated("work", ProviderId::Codex, "blocked").unwrap();
    let clean = SessionKey::validated("work", ProviderId::Codex, "clean").unwrap();
    let other = SessionKey::validated("personal", ProviderId::Codex, "clean").unwrap();
    let refused = SessionKey::validated("work", ProviderId::Codex, "native-rejected").unwrap();
    for key in [&blocked, &clean, &other, &refused] {
        store.replace_snapshot(SessionSnapshot::empty(key.clone()));
    }
    let start = MOCK_DELETES.load(Ordering::Relaxed);
    // Real SQL transaction deletion failure; the header/body delete must roll
    // back, the native acceptance must still be reported separately.
    let conn=crate::services::app_db::open_write(&home.path().join("agent-data/profiles/work")).unwrap();
    conn.execute_batch("CREATE TRIGGER fail_snapshot_delete BEFORE DELETE ON runtime_snapshot WHEN OLD.conversation='blocked' BEGIN SELECT RAISE(ABORT,'injected deletion failure'); END;").unwrap();
    let (status, body) = delete(&runtime, &blocked.conversation_id).await;
    assert_eq!(status, StatusCode::INTERNAL_SERVER_ERROR);
    assert_eq!(body["success"], false);
    assert!(body["error"].as_str().unwrap().contains("Session delete command completed, but the local session snapshot could not be removed"));
    assert_eq!(MOCK_DELETES.load(Ordering::Relaxed), start + 1);
    assert!(store.snapshot(&blocked).is_some(), "do not evict the local view on cleanup failure");
    assert_eq!(conn.query_row("SELECT count(*) FROM runtime_snapshot WHERE conversation='blocked'",[],|r|r.get::<_,i64>(0)).unwrap(),1,"failed SQL delete must retain authoritative row");

    let (status, body) = delete(&runtime, &clean.conversation_id).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(body["result"]["fixtureNativeAccepted"], true);
    assert!(store.snapshot(&clean).is_none());
    assert!(store.snapshot(&other).is_some(), "same ID in another profile is untouched");

    let (status, _) = delete(&runtime, "missing-local").await;
    assert_eq!(status, StatusCode::OK, "missing snapshot is an idempotent local outcome");
    let (status, body) = delete(&runtime, &refused.conversation_id).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(body["error"], "provider denied the fixture request");
    assert!(store.snapshot(&refused).is_some());
    assert_eq!(MOCK_DELETES.load(Ordering::Relaxed), start + 4);
}

#[test]
fn tool_output_append_and_upsert_stay_bounded_and_utf8_safe() {
    use super::super::store::MAX_TOOL_OUTPUT_BYTES;
    use super::super::types::ToolRecord;

    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "bounded-tool").unwrap();
    let oversized = "日".repeat((MAX_TOOL_OUTPUT_BYTES / 3) + 1024);
    let first = store.apply_delta(
        &key,
        SessionDelta::ToolRecordUpsert {
            message_id: "m1".into(),
            turn_id: Some("t1".into()),
            tool: ToolRecord {
                id: "tool-1".into(),
                kind: "bash".into(),
                name: "bash".into(),
                status: "RUNNING".into(),
                command: Some("cargo test".into()),
                output: oversized,
                exit_code: None,
                meta: Value::Null,
            },
        },
    );
    let second = store.apply_delta(
        &key,
        SessionDelta::ToolOutputAppend {
            message_id: "m1".into(),
            tool_id: "tool-1".into(),
            delta: "FINAL_TAIL_MARKER".into(),
        },
    );

    let snap = store.snapshot(&key).unwrap();
    let output = &snap.messages[0].tool_calls[0].output;
    assert!(output.len() <= MAX_TOOL_OUTPUT_BYTES);
    assert!(output.starts_with("\n...[output truncated]...\n"));
    assert!(output.ends_with("FINAL_TAIL_MARKER"));
    let SessionDelta::ToolRecordUpsert { tool, .. } = &first.delta else { panic!("expected bounded upsert") };
    assert!(tool.output.len() <= MAX_TOOL_OUTPUT_BYTES);
    let SessionDelta::ToolRecordUpsert { tool, .. } = &second.delta else { panic!("expected bounded replacement") };
    assert_eq!(&tool.output, output);
    assert_eq!(tool.command.as_deref(), Some("cargo test"));
    assert_eq!(snap.revision, second.revision);
}

#[test]
fn eviction_reclaims_multiple_eligible_slots_after_burst() {
    let store = SessionStore::new();
    let mut live_receivers = Vec::new();
    for index in 0..270 {
        let key = SessionKey::validated("default", ProviderId::Codex, format!("burst-{index}")).unwrap();
        let (rx, _) = store.subscribe(&key, None);
        live_receivers.push(rx);
    }
    assert_eq!(store.list_keys_for("default", Some(ProviderId::Codex)).len(), 270);

    // Drop all subscribers so burst slots become eligible, then insert one more slot.
    drop(live_receivers);
    let fresh = SessionKey::validated("default", ProviderId::Codex, "post-burst").unwrap();
    let (_rx, _) = store.subscribe(&fresh, None);
    assert_eq!(store.list_keys_for("default", Some(ProviderId::Codex)).len(), 256);
    assert!(store.list_keys_for("default", Some(ProviderId::Codex)).contains(&fresh));
}

#[test]
fn interrupt_receipt_only_marks_the_same_live_turn() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "cancel-owner").unwrap();
    let set_run = |phase, turn: Option<&str>| {
        store.apply_delta(&key, SessionDelta::RunStateChanged {
            run_state: super::super::types::RunState {
                phase, active_turn_id: turn.map(str::to_owned), status_text: None, error: None,
            },
        });
    };
    let owner = || store.snapshot(&key).map(|snap| (snap.revision, snap.run_state.active_turn_id));
    set_run(RunPhase::Running, Some("old"));
    let previous = owner();
    set_run(RunPhase::Idle, None);
    store.mark_turn_cancelling(&key, previous.clone());
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase, RunPhase::Idle);
    set_run(RunPhase::Running, Some("new"));
    store.mark_turn_cancelling(&key, previous);
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase, RunPhase::Running);
    store.mark_turn_cancelling(&key, owner());
    let live = store.snapshot(&key).unwrap().run_state;
    assert_eq!(live.phase, RunPhase::Cancelling);
    assert_eq!(live.active_turn_id.as_deref(), Some("new"));
    set_run(RunPhase::Running, None);
    let unlabelled = owner();
    set_run(RunPhase::Running, None);
    store.mark_turn_cancelling(&key, unlabelled);
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase, RunPhase::Running);
}

#[test]
fn canonical_meta_syncs_from_native_ext_config_and_disk_reload() {
    use super::super::types::ConfigOption;

    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(home.path().to_path_buf());
    let key = SessionKey::validated("default", ProviderId::Claude, "canonical-meta-1").unwrap();

    store.apply_delta(
        &key,
        SessionDelta::NativeExtPatched {
            patch: json!({
                "title": "  Refactor Core  ",
                "cwd": "/workspace/agclio",
                "archived": true,
                "compacting": true,
                "supportsSteeringExtension": true,
                "queuedMessages": ["follow-up 1", "follow-up 2"]
            }),
        },
    );
    store.apply_delta(
        &key,
        SessionDelta::ConfigUpdated {
            config_options: vec![ConfigOption {
                id: "permissionMode".into(),
                category: "mode".into(),
                label: "Mode".into(),
                description: None,
                control_type: Some("select".into()),
                value: json!("plan"),
                choices: vec![json!("default"), json!("plan")],
            }],
        },
    );

    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.canonical_meta.title.as_deref(), Some("Refactor Core"));
    assert_eq!(snap.canonical_meta.cwd.as_deref(), Some("/workspace/agclio"));
    assert!(snap.canonical_meta.archived);
    assert!(snap.canonical_meta.compacting);
    assert!(snap.canonical_meta.plan_mode);
    assert!(snap.canonical_meta.can_steer);
    assert_eq!(snap.canonical_meta.queued_count, 2);

    // Reload from disk and verify canonical_meta is preserved and synced
    // (compacting is intentionally cleared on recovery so crashed sessions never wedge).
    let reloaded = SessionStore::with_home_dir(home.path().to_path_buf());
    let restored = reloaded.snapshot(&key).unwrap();
    let mut expected_restored = snap.canonical_meta.clone();
    expected_restored.compacting = false;
    assert_eq!(restored.canonical_meta, expected_restored);

    // Clearing fields updates canonical_meta cleanly.
    store.apply_delta(
        &key,
        SessionDelta::NativeExtPatched {
            patch: json!({
                "archived": false,
                "compacting": false,
                "queuedMessages": null
            }),
        },
    );
    let cleared = store.snapshot(&key).unwrap();
    assert!(!cleared.canonical_meta.archived);
    assert!(!cleared.canonical_meta.compacting);
    assert_eq!(cleared.canonical_meta.queued_count, 0);
}


#[test]
fn terminal_run_state_clears_orphaned_approvals_and_seals_streaming_messages() {
    use super::super::types::ApprovalItem;

    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "orphan-approval").unwrap();
    store.apply_delta(
        &key,
        SessionDelta::MessageAppend {
            message_id: "m1".into(),
            role: "assistant".into(),
            turn_id: Some("t1".into()),
            delta: "partial reply".into(),
        },
    );
    store.apply_delta(
        &key,
        SessionDelta::ApprovalAdded {
            approval: ApprovalItem {
                request_id: "req-1".into(),
                kind: "permission".into(),
                title: "Run bash".into(),
                preview: Some("cargo test".into()),
                options: Vec::new(),
                payload: Value::Null,
            },
        },
    );
    let mid = store.snapshot(&key).unwrap();
    assert_eq!(mid.run_state.phase, RunPhase::WaitingApproval);
    assert_eq!(mid.pending_approvals.len(), 1);
    assert!(mid.messages[0].streaming);

    store.apply_delta(
        &key,
        SessionDelta::RunStateChanged {
            run_state: RunState {
                phase: RunPhase::Error,
                active_turn_id: None,
                status_text: None,
                error: Some("stream dropped".into()),
            },
        },
    );
    let after = store.snapshot(&key).unwrap();
    assert!(after.pending_approvals.is_empty());
    assert!(!after.messages[0].streaming);
    assert_eq!(after.messages[0].meta["aborted"], true);
}

#[test]
fn crash_recovery_normalizes_non_terminal_snapshots_and_checkpoints_long_streams() {
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(home.path().to_path_buf());
    let key = SessionKey::validated("default", ProviderId::Codex, "crash-recover").unwrap();

    store.apply_delta(
        &key,
        SessionDelta::RunStateChanged {
            run_state: RunState {
                phase: RunPhase::Running,
                active_turn_id: Some("t-live".into()),
                status_text: Some("Streaming".into()),
                error: None,
            },
        },
    );
    // Exceed 4 KiB stream checkpoint threshold without sending MessageFinish.
    let chunk = "x".repeat(5 * 1024);
    store.apply_delta(
        &key,
        SessionDelta::MessageAppend {
            message_id: "m-stream".into(),
            role: "assistant".into(),
            turn_id: Some("t-live".into()),
            delta: chunk.clone(),
        },
    );

    // Simulate daemon restart by reloading from disk.
    let reloaded = SessionStore::with_home_dir(home.path().to_path_buf());
    let restored = reloaded.snapshot(&key).unwrap();
    assert_eq!(restored.run_state.phase, RunPhase::Idle);
    assert!(restored.run_state.active_turn_id.is_none());
    assert!(restored.pending_approvals.is_empty());
    assert_eq!(restored.messages.len(), 1);
    assert_eq!(restored.messages[0].text, chunk);
    assert!(!restored.messages[0].streaming);
    assert_eq!(restored.messages[0].meta["aborted"], true);
    assert_eq!(restored.native_ext["interruptedTurn"]["turnId"], "t-live");
    assert_eq!(restored.native_ext["interruptedTurn"]["previousPhase"], "running");
    assert_eq!(restored.native_ext["interruptedTurn"]["resumable"], true);
}

#[test]
fn recovery_snapshot_cannot_overwrite_a_newer_live_revision() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Opencode, "session").unwrap();
    let stale = store.snapshot_or_empty(&key);
    let revision = stale.revision;
    store.apply_delta(&key, SessionDelta::RunStateChanged {
        run_state: RunState { phase: RunPhase::Running, ..RunState::default() },
    });

    assert!(store.replace_snapshot_at_revision(stale, Some(revision)).is_none());
    assert_eq!(store.snapshot_or_empty(&key).run_state.phase, RunPhase::Running);
}


#[test]
fn evicted_owner_is_not_available_for_rebinding() {
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(home.path().to_path_buf());
    let key = SessionKey::validated("work", ProviderId::Codex, "owned").unwrap();
    let mut snap = SessionSnapshot::empty(key.clone());
    snap.native_ext = json!({"codexOwner":{"runtimeId":"app:linux:a"}});
    let stored = store.replace_snapshot(snap);
    std::thread::sleep(std::time::Duration::from_millis(10));
    for index in 0..258 {
        let k = SessionKey::validated("work", ProviderId::Codex, format!("evict-{index}")).unwrap();
        let (_rx, _) = store.subscribe(&k, None);
    }
    // Eviction preserves the directory entry, not a new native owner.
    assert!(store.list_keys_for("work", Some(ProviderId::Codex)).contains(&key));
    let conflict = store.apply_delta_if(&key, SessionDelta::NativeExtPatched { patch: json!({"codexOwner":{"runtimeId":"app:linux:b"}}) }, |current| current.is_none_or(|s| s.native_ext.pointer("/codexOwner/runtimeId").and_then(Value::as_str).is_none()));
    assert!(conflict.is_none());
    let after = store.snapshot(&key).unwrap();
    assert_eq!(after.revision, stored.revision);
    assert_eq!(after.canonical_meta.runtime_id.as_deref(), Some("app:linux:a"));
}

#[test]
fn markdown_upsert_has_identical_wire_live_and_replay_blocks() {
    use super::super::types::{MessageBlock,SessionMessage};
    let store=SessionStore::new();
    let key=SessionKey::validated("default",ProviderId::Codex,"markdown-upsert").unwrap();
    let (mut rx,_)=store.subscribe(&key,None);
    let mut revision=None;
    for text in ["# Heading\n\n- first", "# Heading\n\n- first\n- second"] {
        let message:SessionMessage=serde_json::from_value(json!({"id":"msg","role":"assistant","text":text})).unwrap();
        let event=store.apply_delta(&key,SessionDelta::MessageUpsert{message});
        let snapshot=store.snapshot(&key).unwrap();
        assert!(matches!(&snapshot.messages[0].blocks[..],[MessageBlock::Text{text:actual,markdown_blocks}] if actual==text && !markdown_blocks.is_empty()));
        assert_eq!(serde_json::to_value(&*event).unwrap()["delta"]["message"],serde_json::to_value(&snapshot.messages[0]).unwrap());
        assert_eq!(serde_json::to_value(&*rx.try_recv().unwrap()).unwrap(),serde_json::to_value(&*event).unwrap());
        if let Some(previous)=revision {
            let (_,replay)=store.subscribe_with_epoch(&key,Some(previous),Some(event.bridge_epoch));
            let ReplayResult::Events(events)=replay else {panic!("expected replay")};
            assert_eq!(events.len(),1);assert_eq!(serde_json::to_value(&*events[0]).unwrap(),serde_json::to_value(&*event).unwrap());
        }
        revision=Some(event.revision);
    }
}

#[test]
fn message_upsert_replay_and_live_events_match_canonical_snapshot() {
    use crate::session_runtime::types::SessionMessage;

    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "claude-live-fold").unwrap();
    let (mut receiver, _) = store.subscribe(&key, None);
    let mut message: SessionMessage = serde_json::from_value(json!({
        "id":"parent", "role":"assistant", "text":"",
        "toolCalls":[{"id":"agent-tu-1","kind":"subagent","name":"Agent","status":"running",
            "meta":{"description":"Inspect bridge","prompt":"Find all delta handlers"}}],
        "updatedAtMs":1000
    })).unwrap();
    assert!(message.blocks.is_empty());
    let first = store.apply_delta(&key, SessionDelta::MessageUpsert { message: message.clone() });
    let snap = store.snapshot(&key).unwrap();
    assert!(!snap.messages[0].blocks.is_empty());
    let wire = serde_json::to_value(&*first).unwrap();
    assert_eq!(wire["delta"]["message"], serde_json::to_value(&snap.messages[0]).unwrap());
    assert_eq!(receiver.try_recv().unwrap().revision, first.revision);

    message.text = "updated".into();
    message.updated_at_ms = 2000;
    let second = store.apply_delta(&key, SessionDelta::MessageUpsert { message });
    let snap = store.snapshot(&key).unwrap();
    assert!(snap.messages[0].content_rev > 1);
    let (.., replay) = store.subscribe_with_epoch(&key, Some(first.revision), Some(first.bridge_epoch));
    let ReplayResult::Events(replayed) = replay else { panic!("expected replay delta") };
    assert_eq!(replayed.len(), 1);
    assert_eq!(replayed[0].revision, second.revision);
    let second_wire = serde_json::to_value(&*second).unwrap();
    assert_eq!(second_wire["delta"]["message"], serde_json::to_value(&snap.messages[0]).unwrap());
    assert_eq!(serde_json::to_value(&*replayed[0]).unwrap(), second_wire);
    assert_eq!(serde_json::to_value(&*receiver.try_recv().unwrap()).unwrap(), second_wire);
}

#[test]
fn native_device_login_challenge_is_scoped_to_live_command_and_replayed_once() {
    use crate::session_runtime::types::ToolRecord;
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "github-login").unwrap();
    let other = SessionKey::validated("default", ProviderId::Codex, "unrelated-chat").unwrap();
    let tool = ToolRecord {
        id: "gh".into(), kind: "bash".into(), name: "commandExecution".into(), status: "RUNNING".into(),
        command: Some("gh auth login --web".into()), output: String::new(), exit_code: None, meta: json!({}),
    };
    let (mut receiver, _) = store.subscribe(&key, None);
    let start = store.apply_delta(&key, SessionDelta::ToolRecordUpsert { message_id:"msg".into(), turn_id:Some("turn".into()), tool:tool.clone() });
    let append = |chunk: &str| SessionDelta::ToolOutputAppend { message_id:"msg".into(), tool_id:"gh".into(), delta:chunk.into() };
    store.apply_delta(&key, append("! First copy your one-time code: AB12-CD34\nOpen this URL to continue"));
    assert!(store.snapshot(&key).unwrap().messages[0].tool_calls[0].meta.get("externalConnectionRequest").is_none());
    let challenge = store.apply_delta(&key, append(" in your web browser: https://github.com/login/device\n"));
    assert!(matches!(&challenge.delta, SessionDelta::ToolRecordUpsert { .. }));
    let snapshot = store.snapshot(&key).unwrap();
    assert_eq!(snapshot.messages[0].tool_calls.len(),1);
    assert_eq!(snapshot.messages[0].tool_calls[0].meta["externalConnectionRequest"]["kind"],"githubDevice");
    assert!(!snapshot.messages[0].tool_calls[0].meta.to_string().contains("AB12"));
    assert!(store.snapshot(&other).is_none());
    let (_rx, replay) = store.subscribe_with_epoch(&key,Some(start.revision),Some(start.bridge_epoch));
    let ReplayResult::Events(replayed) = replay else { panic!("expected replay") };
    assert_eq!(replayed.len(),2);
    assert_eq!(replayed.last().unwrap().revision,challenge.revision);
    assert_eq!(receiver.try_recv().unwrap().revision,start.revision);
    assert!(matches!(&store.apply_delta(&key,append("waiting\n")).delta,SessionDelta::ToolOutputAppend{..}));
    let mut completed = tool;
    completed.status = "SUCCESS".into(); completed.exit_code = Some(0);
    store.apply_delta(&key, SessionDelta::ToolRecordUpsert { message_id:"msg".into(), turn_id:Some("turn".into()), tool:completed });
    let snapshot=store.snapshot(&key).unwrap();
    assert_eq!(snapshot.messages[0].tool_calls[0].exit_code,Some(0));
    assert!(snapshot.messages[0].tool_calls[0].meta.get("externalConnectionRequest").is_none());
}

#[test]
fn independent_projection_lanes_keep_transcript_and_usage_without_rewrites() {
    use super::super::types::{ContextWindowState, UsageSummary, ToolRecord};
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(home.path().to_owned());
    let key = SessionKey::validated("default", ProviderId::Codex, "projection-lanes").unwrap();
    let mut snapshot = SessionSnapshot::empty(key.clone());
    // Long but entirely synthetic history, representative of a large conversation.
    snapshot.messages = (0..100).map(|i| serde_json::from_value(json!({
        "id": format!("m-{i}"), "role":"user", "text":"abc ".repeat(1024), "updatedAtMs":i+1
    })).unwrap()).collect();
    snapshot.usage = UsageSummary { input_tokens: 30, output_tokens: 12, cached_input_tokens: 5, total_tokens: 42, ..UsageSummary::default() };
    store.replace_snapshot(snapshot);
    let root = home.path().join("agent-data/profiles/default");
    let db = rusqlite::Connection::open(root.join("app.sqlite3")).unwrap();
    db.execute_batch("CREATE TABLE fixture_usage_writes(n INTEGER NOT NULL); INSERT INTO fixture_usage_writes VALUES(0); CREATE TRIGGER fixture_usage_update AFTER UPDATE ON usage_summaries BEGIN UPDATE fixture_usage_writes SET n=n+1; END;").unwrap();
    let usage_writes = || db.query_row("SELECT n FROM fixture_usage_writes", [], |r| r.get::<_,i64>(0)).unwrap();
    let usage_payload = || db.query_row("SELECT payload FROM usage_summaries WHERE provider='codex' AND conversation_id='projection-lanes'", [], |r| r.get::<_,String>(0)).unwrap();
    db.execute_batch("CREATE TABLE fixture_history_writes(n INTEGER NOT NULL); INSERT INTO fixture_history_writes VALUES(0);
       CREATE TRIGGER fixture_history_update AFTER UPDATE ON history_threads BEGIN UPDATE fixture_history_writes SET n=n+1; END;
       CREATE TRIGGER fixture_message_update AFTER UPDATE ON history_messages BEGIN UPDATE fixture_history_writes SET n=n+1; END;").unwrap();
    let history_writes=||db.query_row("SELECT n FROM fixture_history_writes",[],|r|r.get::<_,i64>(0)).unwrap();
    let initial=(history_writes(),usage_writes());
    let thread_bytes:i64=db.query_row("SELECT COALESCE(SUM(length(payload)),0) FROM history_messages",[],|r|r.get(0)).unwrap();
    let index_bytes:i64=db.query_row("SELECT COALESCE(SUM(length(summary)),0) FROM history_threads",[],|r|r.get(0)).unwrap();
    let usage_bytes = usage_payload().len() as i64;
    let (_, initial_replay) = store.subscribe(&key, None);
    let ReplayResult::FullSnapshot(initial_snapshot) = initial_replay else { panic!("full snapshot") };
    for i in 0..5 {
        store.apply_delta(&key, SessionDelta::ContextUpdated { context_state: ContextWindowState { used_tokens:i+1, ..Default::default() } });
        assert_eq!((history_writes(),usage_writes()), initial, "unrelated metadata must not rewrite the transcript or usage");
    }
    println!("unchanged secondary payload bytes per durable context event: {}", thread_bytes+index_bytes+usage_bytes);
    store.apply_delta(&key, SessionDelta::UsageUpdated { usage: UsageSummary { input_tokens: 40, output_tokens: 15, cached_input_tokens: 5, total_tokens: 55, ..UsageSummary::default() } });
    assert_eq!(history_writes(), initial.0);
    assert_ne!(usage_writes(), initial.1);
    let usage_write_count = usage_writes();
    // Running tool-only rows do not change the completed transcript.
    let tool = ToolRecord { id:"tool".into(), kind:"shell".into(), name:"bash".into(), status:"RUNNING".into(),
        command:None, output:"partial tool log".into(), exit_code:None, meta:Value::Null };
    store.apply_delta(&key, SessionDelta::ToolRecordUpsert { message_id:"new-answer".into(),turn_id:Some("turn".into()),tool });
    assert_eq!((history_writes(),usage_writes()), (initial.0,usage_write_count));
    store.apply_delta(&key, SessionDelta::MessageUpsert { message:serde_json::from_value(json!({
        "id":"stream-upsert","role":"assistant","text":"streaming","streaming":true,"updatedAtMs":102
    })).unwrap() });
    assert_eq!(history_writes(), initial.0, "native AGY/OpenCode streaming upserts cannot clone completed history");
    store.apply_delta(&key, SessionDelta::MessageAppend { message_id:"stream-upsert".into(),role:"assistant".into(),turn_id:Some("turn".into()),delta:" answer".into() });
    let live = store.snapshot(&key).unwrap();
    assert_eq!(live.usage.total_tokens,55);
    assert_eq!(live.messages.last().unwrap().text,"streaming answer");
    assert_eq!(history_writes(), initial.0, "partial text is not a completed history message");
    let final_event=store.apply_delta(&key,SessionDelta::RunStateChanged { run_state:RunState::default() });
    let count:i64=db.query_row("SELECT COUNT(*) FROM history_messages",[],|r|r.get(0)).unwrap();
    let mirror:String=db.query_row("SELECT payload FROM history_messages WHERE ordinal=100",[],|r|r.get(0)).unwrap();
    assert_eq!(count,101);
    assert_eq!(serde_json::from_str::<Value>(&mirror).unwrap()["content"],"streaming answer");
    assert_eq!(usage_writes(),usage_write_count);
    let (_, replay)=store.subscribe_with_epoch(&key,Some(initial_snapshot.revision),Some(initial_snapshot.bridge_epoch));
    let ReplayResult::Events(events)=replay else { panic!("all real deltas must remain available") };
    assert_eq!(events.last().unwrap().revision,final_event.revision);
    assert!(events.windows(2).all(|pair|pair[1].revision==pair[0].revision+1));
    let reloaded=SessionStore::with_home_dir(home.path().to_owned()).snapshot(&key).unwrap();
    assert_eq!(reloaded.revision,final_event.revision);
    assert_eq!(reloaded.messages.last().unwrap().text,"streaming answer");
    assert!(!reloaded.messages.last().unwrap().streaming);
    assert_eq!(reloaded.usage.total_tokens,55);
}

#[test]
fn failed_independent_projections_retry_on_next_real_durable_delta() {
    use super::super::types::{ContextWindowState, UsageSummary};
    let home=tempfile::tempdir().unwrap();
    let store=SessionStore::with_home_dir(home.path().to_owned());
    let key=SessionKey::validated("default",ProviderId::Acp,"retry-lanes").unwrap();
    let mut snapshot=SessionSnapshot::empty(key.clone());
    snapshot.messages=serde_json::from_value(json!([{"id":"one","role":"user","text":"before","updatedAtMs":1}])).unwrap();
    snapshot.usage=UsageSummary{input_tokens:5,total_tokens:5,..Default::default()};
    store.replace_snapshot(snapshot);
    let root=home.path().join("agent-data/profiles/default");
    let db=rusqlite::Connection::open(root.join("app.sqlite3")).unwrap();
    db.execute_batch("CREATE TRIGGER fixture_history_fail BEFORE UPDATE ON history_threads BEGIN SELECT RAISE(ABORT,'fixture write failure'); END;").unwrap();
    db.execute_batch("CREATE TRIGGER fixture_usage_write_fail BEFORE UPDATE ON usage_summaries BEGIN SELECT RAISE(ABORT,'fixture write failure'); END;").unwrap();
    store.apply_delta(&key,SessionDelta::MessageUpsert{message:serde_json::from_value(json!({
        "id":"two","role":"assistant","text":"after","updatedAtMs":2
    })).unwrap()});
    store.apply_delta(&key,SessionDelta::UsageUpdated{usage:UsageSummary{input_tokens:9,total_tokens:9,..Default::default()}});
    db.execute_batch("DROP TRIGGER fixture_history_fail;").unwrap();
    db.execute_batch("DROP TRIGGER fixture_usage_write_fail;").unwrap();
    store.apply_delta(&key,SessionDelta::ContextUpdated{context_state:ContextWindowState::default()});
    let mirror:String=db.query_row("SELECT payload FROM history_messages WHERE ordinal=1",[],|r|r.get(0)).unwrap();
    assert_eq!(serde_json::from_str::<Value>(&mirror).unwrap()["content"],"after");
    let payload:String=db.query_row("SELECT payload FROM usage_summaries WHERE provider='acp' AND conversation_id='retry-lanes'",[],|r|r.get(0)).unwrap();
    assert_eq!(serde_json::from_str::<Value>(&payload).unwrap()["totalInputTokens"],9);
}

#[test]
fn authoritative_empty_history_retries_after_failed_projection() {
    use super::super::types::ContextWindowState;
    let home=tempfile::tempdir().unwrap();
    let store=SessionStore::with_home_dir(home.path().to_owned());
    let key=SessionKey::validated("default",ProviderId::Claude,"empty-retry").unwrap();
    let mut snapshot=SessionSnapshot::empty(key.clone());
    snapshot.messages=serde_json::from_value(json!([{"id":"one","role":"user","text":"old","updatedAtMs":1}])).unwrap();
    let previous=store.replace_snapshot(snapshot);
    let db=rusqlite::Connection::open(home.path().join("agent-data/profiles/default/app.sqlite3")).unwrap();
    db.execute_batch("CREATE TRIGGER fixture_history_fail BEFORE UPDATE ON history_threads BEGIN SELECT RAISE(ABORT,'fixture write failure'); END;").unwrap();
    let cleared=store.replace_snapshot_at_revision(SessionSnapshot::empty(key.clone()),Some(previous.revision)).unwrap();
    assert!(cleared.messages.is_empty());
    db.execute_batch("DROP TRIGGER fixture_history_fail;").unwrap();
    store.apply_delta(&key,SessionDelta::ContextUpdated{context_state:ContextWindowState::default()});
    let count:i64=db.query_row("SELECT COUNT(*) FROM history_messages",[],|r|r.get(0)).unwrap();
    assert_eq!(count,0);
}

#[test]
fn saturated_tool_append_preserves_full_wire_record_and_replay() {
    use super::super::{store::MAX_TOOL_OUTPUT_BYTES, types::ToolRecord};
    const MARKER: &str = "\n...[output truncated]...\n";
    let store=SessionStore::new();
    let key=SessionKey::validated("default",ProviderId::Dsh,"saturated-tool").unwrap();
    let cap=MAX_TOOL_OUTPUT_BYTES;
    let mut expected=ToolRecord{
        id:"tool".into(),kind:"bash".into(),name:"fixture".into(),status:"SUCCESS".into(),
        command:Some("echo fixture".into()),output:"日".repeat(cap/3),exit_code:Some(0),
        meta:json!({"nested":{"ids":[1,2],"text":"preserve all fields"}})
    };
    expected.output.push_str(&"x".repeat(cap-expected.output.len()));
    let (mut receiver,_)=store.subscribe(&key,None);
    let start=store.apply_delta(&key,SessionDelta::ToolRecordUpsert{
        message_id:"message".into(),turn_id:Some("turn".into()),tool:expected.clone(),
    });
    assert_eq!(receiver.try_recv().unwrap().revision,start.revision);
    let chunks=["Z".to_owned(),"🎵".repeat(4),"界".repeat(cap/3+20),"qrst".to_owned()];
    let mut live=Vec::new();
    for chunk in chunks {
        expected.output.push_str(&chunk);
        let mut start_at=expected.output.len()-(cap-MARKER.len());
        while !expected.output.is_char_boundary(start_at){start_at+=1;}
        expected.output=format!("{MARKER}{}",&expected.output[start_at..]);
        let event=store.apply_delta(&key,SessionDelta::ToolOutputAppend{
            message_id:"message".into(),tool_id:"tool".into(),delta:chunk,
        });
        let SessionDelta::ToolRecordUpsert{message_id,turn_id,tool}=&event.delta else{panic!("saturation must use full replacement")};
        assert_eq!(message_id,"message");
        assert_eq!(turn_id.as_deref(),Some("turn"));
        assert_eq!(tool,&expected);
        assert_eq!(store.inspect_snapshot(&key,|s|s.messages[0].tool_calls[0].clone()),Some(expected.clone()));
        let wire=serde_json::to_value(&*event).unwrap();
        assert_eq!(serde_json::to_value(&*receiver.try_recv().unwrap()).unwrap(),wire);
        live.push(wire);
    }
    let (_,replay)=store.subscribe_with_epoch(&key,Some(start.revision),Some(start.bridge_epoch));
    let ReplayResult::Events(events)=replay else{panic!("expected full replacement replay")};
    assert_eq!(events.iter().map(|event|serde_json::to_value(&**event).unwrap()).collect::<Vec<_>>(),live);
}

#[test]
fn saturated_native_device_login_preserves_challenge_and_terminal_record() {
    use super::super::{store::MAX_TOOL_OUTPUT_BYTES,types::ToolRecord};
    let store=SessionStore::new();
    let key=SessionKey::validated("default",ProviderId::Codex,"saturated-device-login").unwrap();
    let code="\n! First copy your one-time code: AB12-CD34\n";
    let prior=ToolRecord{
        id:"gh".into(),kind:"bash".into(),name:"commandExecution".into(),status:"RUNNING".into(),
        command:Some("gh auth login --web".into()),output:format!("{}{code}","x".repeat(MAX_TOOL_OUTPUT_BYTES-code.len())),
        exit_code:None,meta:json!({"retained":true}),
    };
    store.apply_delta(&key,SessionDelta::ToolRecordUpsert{
        message_id:"msg".into(),turn_id:Some("turn".into()),tool:prior.clone(),
    });
    let result=store.apply_delta(&key,SessionDelta::ToolOutputAppend{
        message_id:"msg".into(),tool_id:"gh".into(),
        delta:"Open this URL to continue in your web browser: https://github.com/login/device\n".into(),
    });
    let SessionDelta::ToolRecordUpsert{tool,..}=&result.delta else{panic!("expected saturated upsert")};
    assert_eq!(tool.meta["externalConnectionRequest"]["kind"],"githubDevice");
    assert_eq!(tool.meta["retained"],true);
    assert!(!tool.meta.to_string().contains("AB12"));
    let mut completed=prior;
    completed.output.clear();completed.status="SUCCESS".into();completed.exit_code=Some(0);
    store.apply_delta(&key,SessionDelta::ToolRecordUpsert{message_id:"msg".into(),turn_id:Some("turn".into()),tool:completed});
    let settled=store.inspect_snapshot(&key,|s|s.messages[0].tool_calls[0].clone()).unwrap();
    assert_eq!(settled.exit_code,Some(0));
    assert_eq!(settled.output,tool.output);
    assert!(settled.meta.get("externalConnectionRequest").is_none());
    assert_eq!(settled.meta["retained"],true);
}

#[test]
fn async_persistence_actor_coalesces_batches_and_honors_flush_and_remove_barriers() {
    use super::super::types::{ToolRecord, UsageSummary};

    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(home.path().to_path_buf()).with_async_persistence();
    let k1 = SessionKey::validated("default", ProviderId::Codex, "async-s1").unwrap();
    let k2 = SessionKey::validated("default", ProviderId::Claude, "async-s2").unwrap();
    let victim = SessionKey::validated("default", ProviderId::Acp, "async-victim").unwrap();

    // Seed all three sessions through the replace barrier.
    for key in [&k1, &k2, &victim] {
        store.replace_snapshot(SessionSnapshot::empty(key.clone()));
    }

    // Rapid burst of durable deltas across multiple sessions in the same profile.
    let mut last_k1_rev = 0;
    let mut last_k2_rev = 0;
    for i in 1..=12u64 {
        let ev1 = store.apply_delta(&k1, SessionDelta::ToolRecordUpsert {
            message_id: "m1".into(),
            turn_id: Some("t1".into()),
            tool: ToolRecord {
                id: format!("tool-{i}"),
                kind: "bash".into(),
                name: "bash".into(),
                status: "SUCCESS".into(),
                command: Some(format!("echo {i}")),
                output: format!("out-{i}"),
                exit_code: Some(0),
                meta: Value::Null,
            },
        });
        last_k1_rev = ev1.revision;
        let ev2 = store.apply_delta(&k2, SessionDelta::UsageUpdated {
            usage: UsageSummary {
                input_tokens: i * 10,
                output_tokens: i * 5,
                total_tokens: i * 15,
                ..Default::default()
            },
        });
        last_k2_rev = ev2.revision;
    }
    let final_k1 = store.apply_delta(&k1, SessionDelta::MessageUpsert {
        message: serde_json::from_value(json!({
            "id": "m-final", "role": "assistant", "text": "coalesced final reply", "updatedAtMs": 999
        })).unwrap(),
    });
    assert!(final_k1.revision > last_k1_rev);

    // Flush barrier guarantees all queued writes + secondary projections are durable.
    let _ = store.flush_dirty();
    let reloaded = SessionStore::with_home_dir(home.path().to_path_buf());
    let r1 = reloaded.snapshot(&k1).unwrap();
    let r2 = reloaded.snapshot(&k2).unwrap();
    assert_eq!(r1.revision, final_k1.revision);
    assert_eq!(r1.messages.last().unwrap().text, "coalesced final reply");
    assert_eq!(r2.revision, last_k2_rev);
    assert_eq!(r2.usage.total_tokens, 180);

    // Verify secondary projections (unified_history + usage_ledger) synced via actor.
    let db = rusqlite::Connection::open(home.path().join("agent-data/profiles/default/app.sqlite3")).unwrap();
    let usage_payload: String = db.query_row(
        "SELECT payload FROM usage_summaries WHERE provider='claude' AND conversation_id='async-s2'",
        [], |r| r.get(0),
    ).unwrap();
    assert_eq!(serde_json::from_str::<Value>(&usage_payload).unwrap()["totalInputTokens"], 120);

    // Enqueue rapid writes on victim, then immediately remove via barrier: must never resurrect.
    for i in 0..8 {
        store.apply_delta(&victim, SessionDelta::NativeExtPatched {
            patch: json!({"step": i}),
        });
    }
    store.remove_session(&victim).unwrap();
    assert!(store.snapshot(&victim).is_none());
    let after_remove = SessionStore::with_home_dir(home.path().to_path_buf());
    assert!(after_remove.snapshot(&victim).is_none(), "queued async writes must not resurrect removed session");

    // Verify Drop drains pending writes cleanly without explicit flush_dirty().
    let drop_ev = store.apply_delta(&k2, SessionDelta::NativeExtPatched {
        patch: json!({"title": "drained on drop"}),
    });
    drop(store);
    let after_drop = SessionStore::with_home_dir(home.path().to_path_buf());
    let r2_drop = after_drop.snapshot(&k2).unwrap();
    assert_eq!(r2_drop.revision, drop_ev.revision);
    assert_eq!(r2_drop.canonical_meta.title.as_deref(), Some("drained on drop"));
}
