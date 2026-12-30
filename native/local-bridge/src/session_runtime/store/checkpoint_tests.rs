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
