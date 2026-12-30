use super::*;

#[tokio::test]
async fn native_supplements_keep_turn_identity_and_queue_while_waiting() {
    let calls = Arc::new(Mutex::new(Vec::<(String, Value)>::new()));
    let recorded = calls.clone();
    let handler: MockRpcFn = Arc::new(move |method, params| {
        recorded.lock().unwrap().push((method.to_owned(), params.clone()));
        match method {
            "turn/steer" => json!({"success":true,"result":{"turnId":"turn-1"}}),
            "thread/queue/add" => json!({"success":true,"result":{"queuedSubmission":{
                "id":"queue-1","clientUserMessageId":params["clientUserMessageId"],"input":params["input"]
            }}}),
            "turn/start" => json!({"success":true,"result":{"turn":{"id":"new-turn","items":[],"status":"inProgress"}}}),
            _ => panic!("Unexpected native operation: {method}"),
        }
    });
    let store = SessionStore::new();
    let driver = CodexDriver::new(CodexSource::Mock(handler, None), store.clone());
    let key = SessionKey::validated("default", ProviderId::Codex, "thread").unwrap();
    let ctx = DriverContext { profile: "default".into(), ..Default::default() };
    store.replace_snapshot(SessionSnapshot::empty(key.clone()));
    let state = |phase, turn: Option<&str>| {
        store.apply_delta(&key, SessionDelta::RunStateChanged { run_state: RunState {
            phase, active_turn_id: turn.map(str::to_owned), ..RunState::default()
        }});
    };
    state(RunPhase::Running, Some("turn-1"));
    let steer = json!({"deliveryMode":"steer","expectedTurnId":"turn-1","clientUserMessageId":"message-1"});
    driver.send_turn(&ctx, &key, json!("Supplement"), vec![], steer, None).await.unwrap();
    assert_eq!(calls.lock().unwrap()[0].0, "turn/steer");
    assert_eq!(calls.lock().unwrap()[0].1["clientUserMessageId"], "message-1");
    assert_eq!(calls.lock().unwrap()[0].1["expectedTurnId"], "turn-1");
    assert!(driver.send_turn(&ctx, &key, json!("Stale"), vec![],
        json!({"deliveryMode":"steer","expectedTurnId":"old-turn"}), None).await.is_err());
    assert_eq!(calls.lock().unwrap().len(), 1);
    let queue = json!({"deliveryMode":"followUp","clientTxnId":"message-2"});
    state(RunPhase::WaitingApproval, Some("turn-1"));
    let result = driver.send_turn(&ctx, &key, json!("Not a question answer"), vec![], queue.clone(), None).await.unwrap();
    assert_eq!(result["queuedSubmissionId"], "queue-1");
    assert_eq!(calls.lock().unwrap()[1].0, "thread/queue/add");
    assert_eq!(calls.lock().unwrap()[1].1["clientUserMessageId"], "message-2");
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase, RunPhase::WaitingApproval);
    state(RunPhase::Idle, None);
    assert!(driver.send_turn(&ctx, &key, json!("Stale"), vec![],
        json!({"deliveryMode":"steer","expectedTurnId":"turn-1"}), None).await.is_err());
    assert_eq!(calls.lock().unwrap().len(), 2);
    driver.send_turn(&ctx, &key, json!("Queued intent"), vec![], queue, None).await.unwrap();
    driver.send_turn(&ctx, &key, json!("Ordinary send"), vec![], json!({}), None).await.unwrap();
    let rows = calls.lock().unwrap();
    assert_eq!(rows.iter().map(|(method,_)|method.as_str()).collect::<Vec<_>>(),
        vec!["turn/steer","thread/queue/add","thread/queue/add","turn/start"]);
}
