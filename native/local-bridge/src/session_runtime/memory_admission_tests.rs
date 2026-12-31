use super::*;

#[test]
fn memory_provenance_uses_canonical_native_provider_and_acp_selected_agent() {
    let config=|agent:&str|Config{runtime_id:"app:linux:debian".into(),namespace:"default".into(),
        agent:agent.into(),models:vec![],interval:1,explicit_write:true};
    let future=config("new-provider");
    assert!(future.valid());assert!(future.applies_to(ProviderId::Acp));
    assert!(!future.applies_to(ProviderId::Codex));
    assert!(config("codex").applies_to(ProviderId::Codex));
    assert!(!config("agy").applies_to(ProviderId::Codex));
    assert!(config("agy").applies_to(ProviderId::Acp));
    assert!(!config("abc\n").valid());
}

#[tokio::test]
async fn accepted_idle_memory_waits_for_the_real_reply_then_expires_if_still_unconfirmed() {
    let home=tempfile::tempdir().unwrap();
    let broker=super::super::host_requests::HostRequests::new_android("a".repeat(64),"owner".into()).unwrap();
    let rt=SessionRuntime::builder_with_home(home.path().to_owned()).with_host_requests(broker).build();
    let key=SessionKey::validated("work",ProviderId::Codex,"late-reply").unwrap();
    let config=Config{runtime_id:"app:linux:debian".into(),namespace:"default".into(),
        agent:"codex".into(),models:vec![],interval:1,explicit_write:true};
    let utterance="Remember this durable preference";
    let jobs=rt.memory_jobs.clone();
    // The already accepted turn can be queued while a native reply is not
    // yet visible (not enough evidence to call it finished or failed).
    let mut snap=SessionSnapshot::empty(key.clone());snap.canonical_meta.runtime_id=Some(config.runtime_id.clone());
    rt.store.replace_snapshot(snap.clone());
    let path=jobs.reserve(&rt,&key,"late",config.clone(),&json!(utterance)).await.unwrap();
    jobs.accept(Some(path.clone()),&json!({"turnId":"native-turn"}));
    let created=MemoryJobs::read(&path).unwrap().created;
    jobs.process_at(&rt,&path,created+60_000).await.unwrap();
    assert!(matches!(MemoryJobs::read(&path).unwrap().state,JobState::Waiting));
    assert!(!jobs.receipt_path(&key,"late").unwrap().exists());
    let message=|id:&str,role:&str,text:&str|serde_json::from_value(json!({"id":id,"role":role,"text":text,
        "turnId":"native-turn","streaming":false,"updatedAtMs":created+60_000})).unwrap();
    snap.messages=vec![message("user","user",utterance),message("reply","assistant",
        "Done.\n```agclio-memory\nfile: late.md\nscope: global\n---\nKeep the durable preference\n```")];
    rt.store.replace_snapshot(snap);
    jobs.process_at(&rt,&path,created+61_000).await.unwrap();
    assert!(matches!(MemoryJobs::read(&jobs.receipt_path(&key,"late").unwrap()).unwrap().state,JobState::Finished{saved:1,..}));
    assert_eq!(mcp_memory::extract_inventory(home.path(),"work","default").unwrap().1.len(),1);
    let pending=jobs.reserve(&rt,&key,"expires",config,&json!("Another unconfirmed turn")).await.unwrap();
    jobs.accept(Some(pending.clone()),&json!({"turnId":"next-native-turn"}));
    let created=MemoryJobs::read(&pending).unwrap().created;
    jobs.process_at(&rt,&pending,created+MAX_WAIT_MS+1).await.unwrap();
    assert!(matches!(MemoryJobs::read(&jobs.receipt_path(&key,"expires").unwrap()).unwrap().state,
        JobState::Finished{status,saved:0} if status=="expired"));
}
