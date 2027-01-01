use super::*;
use crate::session_runtime::types::{ProviderId, SessionDelta};
use serde_json::json;

fn key(provider: ProviderId) -> SessionKey {
    SessionKey::validated("default", provider, "same-session").unwrap()
}
fn message(id: &str, text: &str) -> SessionMessage {
    serde_json::from_value(json!({"id":id,"role":"assistant","text":text,
        "streaming":false,"meta":{"unknownNative":{"v":7}},"blocks":[{"kind":"text","text":text}]})).unwrap()
}
fn snapshot(provider: ProviderId) -> SessionSnapshot {
    let mut snap=SessionSnapshot::empty(key(provider));
    snap.revision=7;
    snap.bridge_epoch=123;
    snap.native_ext=json!({"unrecognizedNativeField":{"arr":[1,2,3]}});
    snap.messages=vec![message("duplicate",&"a".repeat(1024*1024)),message("duplicate","second"),message("tail","hello")];
    snap
}
#[test]
fn exact_owner_and_ordinal_keep_duplicate_native_ids_without_rewriting_prefix() {
    let mut conn=Connection::open_in_memory().unwrap();
    let mut a=snapshot(ProviderId::Codex);
    let b=snapshot(ProviderId::Claude);
    commit(&mut conn,&a,None,&Dirty::all()).unwrap();
    commit(&mut conn,&b,None,&Dirty::all()).unwrap();
    let delta=SessionDelta::MessageAppend{message_id:"tail".into(),role:"assistant".into(),turn_id:None,delta:" world".into()};
    let mut dirty=Dirty::default();
    dirty.mark_delta(&a,&delta);
    super::super::apply_delta_to_snapshot(&mut a,&delta,8,8);
    let writes=commit(&mut conn,&a,Some(7),&dirty).unwrap();
    assert_eq!(writes.messages_written,1);
    assert!(writes.message_payload_bytes<1024,"long prefix was encoded again");
    assert_eq!(read(&conn,&a.key).unwrap(),Some(a));
    assert_eq!(read(&conn,&b.key).unwrap(),Some(b));
}
#[test]
fn failed_transaction_preserves_header_body_and_stale_revision_cannot_overwrite() {
    let mut conn=Connection::open_in_memory().unwrap();
    let old=snapshot(ProviderId::Codex);
    commit(&mut conn,&old,None,&Dirty::all()).unwrap();
    let mut next=old.clone();
    next.revision=8; next.messages[2].text="changed".into();
    let dirty=Dirty::replacement(&old,&next);
    conn.execute_batch("CREATE TRIGGER reject_header BEFORE UPDATE ON runtime_snapshot BEGIN SELECT RAISE(ABORT,'crash'); END;").unwrap();
    assert!(commit(&mut conn,&next,Some(7),&dirty).is_err());
    assert_eq!(read(&conn,&old.key).unwrap(),Some(old.clone()));
    conn.execute_batch("DROP TRIGGER reject_header;").unwrap();
    commit(&mut conn,&next,Some(7),&dirty).unwrap();
    assert!(commit(&mut conn,&old,Some(7),&Dirty::all()).is_err());
    assert_eq!(read(&conn,&next.key).unwrap(),Some(next));
}
#[test]
fn replace_reorders_duplicate_ids_and_shrinks_without_leaving_old_tail() {
    let mut conn=Connection::open_in_memory().unwrap();
    let old=snapshot(ProviderId::Codex);
    commit(&mut conn,&old,None,&Dirty::all()).unwrap();
    let mut next=old.clone();
    next.revision=8; next.messages.swap(0,1); next.messages.pop();
    let writes=commit(&mut conn,&next,Some(7),&Dirty::replacement(&old,&next)).unwrap();
    assert_eq!(writes.messages_written,2);
    assert_eq!(read(&conn,&next.key).unwrap(),Some(next.clone()));
    remove(&mut conn,&next.key,Some(8)).unwrap();
    assert_eq!(read(&conn,&next.key).unwrap(),None);
    assert!(commit(&mut conn,&next,Some(8),&Dirty::all()).is_err());
}
#[test]
fn terminal_seals_all_streaming_duplicates_atomically() {
    let mut conn=Connection::open_in_memory().unwrap();
    let mut snap=snapshot(ProviderId::Codex);
    snap.messages[0].streaming=true; snap.messages[1].streaming=true;
    commit(&mut conn,&snap,None,&Dirty::all()).unwrap();
    let delta=SessionDelta::RunStateChanged{run_state:Default::default()};
    let mut dirty=Dirty::default(); dirty.mark_delta(&snap,&delta);
    super::super::apply_delta_to_snapshot(&mut snap,&delta,8,8);
    let writes=commit(&mut conn,&snap,Some(7),&dirty).unwrap();
    assert_eq!(writes.messages_written,2);
    assert_eq!(read(&conn,&snap.key).unwrap(),Some(snap));
}

#[test]
fn interrupted_migration_retires_legacy_only_after_sql_commit_and_never_reimports() {
    let home=tempfile::tempdir().unwrap();
    let old=snapshot(ProviderId::Codex);
    let dir=home.path().join(".agclio/session_runtime");
    fs::create_dir_all(&dir).unwrap();
    let path=super::super::snapshot_file_path(&dir,&old.key);
    let backup=path.with_extension("json.sqlite-migrated-v1");
    fs::write(&path,serde_json::to_vec(&old).unwrap()).unwrap();
    // Simulate interruption after COMMIT but before retirement.
    let root=profile_root(home.path(),&old.key).unwrap();
    let mut conn=crate::services::app_db::open_write(&root).unwrap();
    commit(&mut conn,&old,None,&Dirty::all()).unwrap();
    drop(conn);
    assert_eq!(migrate_legacy(home.path(),&old.key).unwrap(),Some(old.clone()));
    assert!(!path.exists()); assert!(backup.is_file());
    let mut conn=crate::services::app_db::open_write(&root).unwrap();
    remove(&mut conn,&old.key,Some(7)).unwrap(); drop(conn);
    assert!(migrate_legacy(home.path(),&old.key).is_err());
    assert!(backup.is_file());
    fs::remove_file(crate::services::app_db::path(&root)).unwrap();
    assert!(migrate_legacy(home.path(),&old.key).is_err());
    // After explicit deletion cleans its owner-matched backup, no old source
    // can be resurrected; until then, incomplete cleanup is surfaced.
    fs::remove_file(&backup).unwrap();
    assert_eq!(migrate_legacy(home.path(),&old.key).unwrap(),None);
}
#[test]
fn corrupt_or_wrong_owner_legacy_is_not_retired_or_imported() {
    let home=tempfile::tempdir().unwrap();
    let key=key(ProviderId::Codex);
    let dir=home.path().join(".agclio/session_runtime"); fs::create_dir_all(&dir).unwrap();
    let path=super::super::snapshot_file_path(&dir,&key);
    fs::write(&path,b"not JSON").unwrap();
    assert!(migrate_legacy(home.path(),&key).is_err());
    assert_eq!(fs::read(&path).unwrap(),b"not JSON");
    let wrong=snapshot(ProviderId::Claude);
    fs::write(&path,serde_json::to_vec(&wrong).unwrap()).unwrap();
    assert!(migrate_legacy(home.path(),&key).is_err());
    assert!(path.is_file());
    let root=profile_root(home.path(),&key).unwrap();
    assert!(crate::services::app_db::open_read(&root).unwrap().is_none());
}
#[test]
fn special_path_segments_cannot_become_sql_profiles(){
    let root=Path::new("/tmp/home");
    for name in [".",".."] {
        let key=SessionKey{profile:name.into(),provider:ProviderId::Codex,conversation_id:"same-session".into()};
        assert!(profile_root(root,&key).is_err());
    }
}
#[test]
fn delayed_row_capture_does_not_erase_newer_stream_changes_or_clone_full_history(){
    let mut conn=Connection::open_in_memory().unwrap();
    let old=snapshot(ProviderId::Codex);
    commit(&mut conn,&old,None,&Dirty::all()).unwrap();
    let mut first=old.clone(); first.revision=8; first.messages[2].text="a".into();
    let dirty=Dirty::replacement(&old,&first);
    let batch=Checkpoint::capture(&first,Some(7),&dirty).unwrap();
    let mut second=first.clone(); second.revision=9; second.messages[2].text="ab".into();
    let next_dirty=Dirty::replacement(&first,&second);
    assert_eq!(commit_batch(&mut conn,&batch).unwrap().messages_written,1);
    assert_eq!(read(&conn,&first.key).unwrap(),Some(first));
    assert_eq!(commit(&mut conn,&second,Some(8),&next_dirty).unwrap().messages_written,1);
    assert_eq!(read(&conn,&second.key).unwrap(),Some(second));
}
