use super::*;
use crate::session_runtime::types::{ProviderId, RunPhase, SessionDelta, SessionMessage};
use crate::services::storage::write_json_atomic;
use serde_json::json;
use std::fs;
use crate::session_runtime::store::ReplayResult;

fn key(profile: &str, provider: ProviderId, id: &str) -> SessionKey {
    SessionKey::validated(profile, provider, id).unwrap()
}

fn snapshot(k: SessionKey, body: String) -> SessionSnapshot {
    let mut snapshot = SessionSnapshot::empty(k);
    snapshot.revision = 12;
    snapshot.bridge_epoch = 7;
    snapshot.updated_at_ms = 100;
    snapshot.messages.push(serde_json::from_value::<SessionMessage>(json!({
        "id":"m", "role":"user", "text":body, "updatedAtMs":99
    })).unwrap());
    snapshot
}

#[test]
fn new_snapshot_header_reads_only_prefix_and_keeps_old_snapshot_schema() {
    let home = tempfile::tempdir().unwrap();
    let dir = home.path().join(".agclio/session_runtime");
    let k = key("work", ProviderId::Codex, "large");
    let path = snapshot_file_path(&dir, &k);
    let mut snap = snapshot(k.clone(), "text".repeat(256 * 1024));
    snap.native_ext = json!({"codexOwner":{"runtimeId":"exact-owner","generation":42}});
    write_snapshot(&path, &snap).unwrap();
    let bytes = fs::read(&path).unwrap();
    let mut cursor = io::Cursor::new(bytes.as_slice());
    let header = {
        let mut reader = BufReader::new(&mut cursor);
        first_header(&mut reader).unwrap()
    };
    assert!(header.valid_for(&path));
    assert!(!header.requires_full_recovery);
    assert_eq!(header.runtime_id.as_deref(), Some("exact-owner"));
    assert!(cursor.position() <= 8192, "body must not be read at cold startup");
    assert!(bytes.len() > 1024 * 1024);
    let restored: SessionSnapshot = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(restored, snap, "legacy reader ignores the optional header");
    // Corrupt/mismatched header: old body remains real authoritative material.
    let mut map: Value = serde_json::from_slice(&bytes).unwrap();
    map["recoveryHeader"]["key"]["conversationId"] = json!("foreign");
    // Write header first to exercise the bad-prefix branch (flattened objects
    // are ordered by serde's struct serializer, unlike a BTreeMap Value).
    let header = serde_json::to_string(&map["recoveryHeader"]).unwrap();
    let body = serde_json::to_string(&snap).unwrap();
    fs::write(&path, format!("{{\"recoveryHeader\":{header},{}", &body[1..])).unwrap();
    let recovered_header = read_header(&path).unwrap();
    assert_eq!(recovered_header.key,k);
    assert_eq!(recovered_header.runtime_id.as_deref(),Some("exact-owner"));
    println!("header startup read <=8192 bytes for {}-byte snapshot",bytes.len());
}

#[test]
fn many_cold_histories_stay_unmaterialized_and_exact_open_delete_scope() {
    let home=tempfile::tempdir().unwrap();
    let dir=home.path().join(".agclio/session_runtime");
    let providers=[ProviderId::Codex,ProviderId::Claude,ProviderId::Agy,ProviderId::Dsh,ProviderId::Opencode,ProviderId::Acp];
    let mut keys=Vec::new();
    for i in 0..300 {
        let k=key("work",providers[i%providers.len()],&format!("cold-{i}"));
        let snap=snapshot(k.clone(),"fixture ".repeat(1024));
        let path=snapshot_file_path(&dir,&k);
        // 150 new-header files, 150 old JSON files; no bulk rewrite of old files.
        if i%2==0 {write_snapshot(&path,&snap).unwrap();} else {write_json_atomic(&path,&snap).unwrap();}
        keys.push(k);
    }
    let foreign=key("other",ProviderId::Codex,"cold-0");
    write_snapshot(&snapshot_file_path(&dir,&foreign),&snapshot(foreign.clone(),"other profile".into())).unwrap();
    let store=SessionStore::with_home_dir(home.path().to_owned());
    let resident=|| {
        let inner=store.inner.read().unwrap();
        (inner.loaded.len(),inner.cold.len())
    };
    assert_eq!(resident(),(0,301));
    assert_eq!(store.list_keys_for("work",None).len(),300);
    let rows=store.run_directory("work",None);
    assert_eq!(rows.len(),300);
    assert!(rows.iter().all(|row| row.messages.is_empty() && row.pending_approvals.is_empty()));
    assert!(!store.any_active_work());
    for k in &keys { assert_eq!(store.history_phase(k),Some(RunPhase::Idle)); }
    assert_eq!(resident(),(0,301),"inventory phase lookups cannot materialize cold history");
    let k=&keys[1];
    let original=store.snapshot(k).unwrap();
    assert_eq!(original.messages[0].text,"fixture ".repeat(1024));
    assert_eq!(resident(),(0,301),"read-only history need not retain the body");
    let (_subscriber,initial)=store.subscribe_with_epoch(k,Some(11),Some(7));
    let ReplayResult::FullSnapshot(opened)=initial else { panic!("new epoch must hydrate complete snapshot"); };
    assert_eq!(opened.messages,original.messages);
    assert_eq!(opened.revision,12);
    assert_eq!(resident(),(1,300));
    let (_second,again)=store.subscribe_with_epoch(k,Some(12),Some(opened.bridge_epoch));
    assert!(matches!(again,ReplayResult::Events(events) if events.is_empty()));
    assert_eq!(resident(),(1,300));
    let removed=&keys[2];
    store.remove_session(removed).unwrap();
    assert_eq!(resident(),(1,299));
    assert!(store.snapshot(removed).is_none());
    assert!(!store.list_keys_for("work",None).contains(removed));
    assert!(!store.run_directory("work",None).iter().any(|row|row.key==*removed));
    assert_eq!(store.snapshot(&foreign).unwrap().messages[0].text,"other profile");
    drop(_subscriber);
    drop(_second);
    std::thread::sleep(std::time::Duration::from_millis(5));
    for i in 0..super::super::MAX_SESSIONS {
        let scratch=key("scratch",ProviderId::Dsh,&format!("slot-{i}"));
        let (_receiver,_) = store.subscribe(&scratch,None);
    }
    {
        let index = store.inner.read().unwrap();
        assert!(!index.loaded.contains_key(k));
        assert!(index.cold.contains_key(k), "evicted durable history remains indexed");
    }
    assert!(store.list_keys_for("work", None).contains(k));
    assert_eq!(store.list_keys_for("work", None).len(), 299);
    assert!(store.run_directory("work", None).iter().any(|row| row.key == *k));
    assert_eq!(store.snapshot(k).unwrap().messages,original.messages,"eviction never loses durable transcript");
    store.remove_session(k).unwrap();
    assert!(!store.list_keys_for("work", None).contains(k));
    assert!(!store.run_directory("work", None).iter().any(|row| row.key == *k));
    let restarted=SessionStore::with_home_dir(home.path().to_owned());
    assert!(restarted.snapshot(removed).is_none());
    assert!(restarted.snapshot(k).is_none());
    println!("301 recovered sessions: 0 resident transcript bodies; after one subscription: 1 body");
}

#[test]
fn interrupted_queued_and_terminal_native_receipts_keep_original_recovery_rules() {
    let home=tempfile::tempdir().unwrap();
    let dir=home.path().join(".agclio/session_runtime");
    let active=key("work",ProviderId::Agy,"interrupted");
    let mut running=snapshot(active.clone(),"unfinished".into());
    running.messages[0].streaming=true;
    running.run_state=RunState{phase:RunPhase::Running,active_turn_id:Some("native-turn".into()),..Default::default()};
    running.native_ext=json!({"agyHub":{"runtimeId":"agy-real","generation":42}});
    write_snapshot(&snapshot_file_path(&dir,&active),&running).unwrap();

    let queued=key("work",ProviderId::Dsh,"queued");
    let mut wait=snapshot(queued.clone(),"queued".into());
    wait.native_ext=json!({"dshOwner":{"runtimeId":"dsh-real","generation":8},
        "dshQueue":[{"id":"q","text":"later","placement":"queued"}]});
    write_json_atomic(&snapshot_file_path(&dir,&queued),&wait).unwrap();

    let terminal=key("work",ProviderId::Codex,"settled-team");
    let mut done=snapshot(terminal.clone(),"done".into());
    done.native_ext=json!({"codexOwner":{"runtimeId":"codex-real","generation":9},
        "teamTurnReceipt":{"turnId":"native-finished","status":"COMPLETED","runtimeId":"codex-real","generation":9}});
    write_snapshot(&snapshot_file_path(&dir,&terminal),&done).unwrap();

    let store=SessionStore::with_home_dir(home.path().to_owned());
    {
        let inner=store.inner.read().unwrap();
        assert!(inner.loaded.contains_key(&active));
        assert!(inner.loaded.contains_key(&queued));
        assert!(inner.cold.contains_key(&terminal));
    }
    let resumed=store.snapshot(&active).unwrap();
    assert_eq!(resumed.native_ext["agyHub"]["generation"],42);
    assert_eq!(resumed.native_ext["interruptedTurn"]["turnId"],"native-turn");
    assert_eq!(resumed.run_state.phase,RunPhase::Idle);
    assert_eq!(resumed.messages[0].meta["aborted"],true);
    assert!(!resumed.messages[0].streaming);
    assert!(store.runtime_has_active_work(ProviderId::Dsh,"dsh-real"));
    assert!(!store.runtime_has_active_work(ProviderId::Dsh,"foreign"));
    assert_eq!(store.snapshot(&queued).unwrap().canonical_meta.queued_count,1);
    let rows=store.run_directory("work",Some("codex-real"));
    assert_eq!(rows.len(),1);
    assert_eq!(rows[0].native_ext["teamTurnReceipt"]["turnId"],"native-finished");
    assert_eq!(rows[0].native_ext["teamTurnReceipt"]["status"],"COMPLETED");
    assert!(rows[0].messages.is_empty());
    let old_owner=store.apply_delta_if(&terminal,SessionDelta::RunStateChanged{run_state:RunState::default()},|s|
        s.is_some_and(|s| s.native_ext["codexOwner"]["generation"]==8));
    assert!(old_owner.is_none());
    assert!(store.inner.read().unwrap().cold.contains_key(&terminal));
    let exact=store.apply_delta_if(&terminal,SessionDelta::RunStateChanged{run_state:RunState::default()},|s|
        s.is_some_and(|s| s.native_ext["codexOwner"]["generation"]==9));
    assert!(exact.is_some());
    assert_eq!(store.snapshot(&terminal).unwrap().messages[0].text,"done");
    assert!(!store.inner.read().unwrap().cold.contains_key(&terminal));
}

#[test]
fn eviction_keeps_idle_queued_native_work_and_reclaims_subscription_placeholders() {
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(home.path().to_owned());
    let queued = key("work", ProviderId::Dsh, "native-queued-idle");
    let mut waiting = snapshot(queued.clone(), "queued".into());
    waiting.native_ext = json!({"dshOwner":{"runtimeId":"dsh-real","generation":8},
        "dshQueue":[{"id":"q","text":"later","placement":"queued"}]});
    let waiting = store.replace_snapshot(waiting);
    assert_eq!(waiting.run_state.phase, RunPhase::Idle);
    assert!(store.runtime_has_active_work(ProviderId::Dsh, "dsh-real"));
    std::thread::sleep(std::time::Duration::from_millis(5));
    for i in 0..(super::super::MAX_SESSIONS+2) {
        let scratch = key("scratch", ProviderId::Codex, &format!("placeholder-{i}"));
        let (_receiver, _) = store.subscribe(&scratch, None);
    }
    assert!(store.runtime_has_active_work(ProviderId::Dsh, "dsh-real"));
    assert!(store.list_keys_for("work", None).contains(&queued));
    let index = store.inner.read().unwrap();
    assert!(index.loaded.contains_key(&queued));
    assert!(index.cold.is_empty(), "ephemeral placeholders must not grow the cold index");
    assert_eq!(index.loaded.len(), super::super::MAX_SESSIONS);
}


#[test]
fn recovered_acp_child_receipts_are_not_confirmed_live_work() {
    let mut snap = SessionSnapshot::empty(key("work", ProviderId::Acp, "parent"));
    snap.native_ext = json!({"executionId":"dead"});
    snap.subagents = vec![
        serde_json::from_value(json!({"subagentId":"active","childSessionId":"active","status":"running","acpActivity":{"executionId":"dead","state":"running"},"canCancel":true})).unwrap(),
        serde_json::from_value(json!({"subagentId":"done","childSessionId":"done","status":"completed","acpActivity":{"executionId":"dead","state":"idle"}})).unwrap(),
    ];
    assert!(SessionStore::snapshot_has_active_work(&snap));
    crate::session_runtime::store::normalize_recovered_snapshot(&mut snap);
    assert!(!SessionStore::snapshot_has_active_work(&snap));
    assert_eq!(snap.subagents[0].status,"unknown");
    assert!(!snap.subagents[0].can_cancel);
    assert_eq!(snap.subagents[1].status,"completed");
    assert!(snap.subagents.iter().all(|child|child.acp_activity.is_none()));
}
