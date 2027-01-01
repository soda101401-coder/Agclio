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

#[tokio::test]
async fn replay_native_codex_supplement_answer_and_stale_terminal() {
    use crate::session_runtime::drivers::codex_projection::project_codex_bridge_frame;
    let rows: Vec<Value> = include_str!("../../../fixtures/session_runtime_v2/native_transcripts/codex_supplement.ndjson")
        .lines().map(|line| serde_json::from_str(line).unwrap()).collect();
    let reply = rows.iter().find(|row| row["label"] == "steer_ack").unwrap()["reply"].clone();
    let handler: MockRpcFn = Arc::new(move |method, params| {
        assert_eq!(method, "turn/steer");
        assert_eq!(params["threadId"], "fixture-thread");
        assert_eq!(params["expectedTurnId"], "fixture-turn");
        assert_eq!(params["clientUserMessageId"], "fixture-client");
        reply.clone()
    });
    let store = SessionStore::new();
    let driver = CodexDriver::new(CodexSource::Mock(handler, None), store.clone());
    let key = SessionKey::validated("work", ProviderId::Codex, "fixture-thread").unwrap();
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };

    for row in rows {
        let label = row["label"].as_str().unwrap();
        if label == "steer_ack" {
            let ack = driver.send_turn(&ctx, &key, json!("Also check headings"), vec![],
                json!({"deliveryMode":"steer","expectedTurnId":"fixture-turn","clientUserMessageId":"fixture-client"}), None).await.unwrap();
            assert_eq!(ack["result"]["turnId"], "fixture-turn");
        } else {
            project_codex_bridge_frame(&store, "work", &row["frame"]);
        }
        let snap = store.snapshot(&key).unwrap();
        let expected = match label {
            "blocking_permission" | "old_completion" => RunPhase::WaitingApproval,
            "terminal" => RunPhase::Idle,
            _ => RunPhase::Running,
        };
        assert_eq!(snap.run_state.phase, expected, "{label}");
        assert_eq!(snap.run_state.active_turn_id.as_deref(),
            if label == "terminal" { None } else { Some("fixture-turn") }, "{label}");
        let exact_echo = snap.messages.iter().find(|m| m.id == "supplement");
        if matches!(label, "started" | "original_echo" | "steer_ack") {
            assert!(exact_echo.is_none(), "Transport ACK is not transcript echo: {label}");
        } else {
            let m = exact_echo.expect("native supplement echo must survive later events");
            assert_eq!(m.meta["clientMessageId"], "fixture-client");
            assert_eq!(m.turn_id.as_deref(), Some("fixture-turn"));
        }
        let pending: Vec<_> = snap.pending_approvals.iter().map(|a| a.request_id.as_str()).collect();
        match label {
            "nonblocking_question" | "permission_resolved" => assert_eq!(pending, vec!["question"]),
            "blocking_permission" | "old_completion" => assert_eq!(pending, vec!["question", "permission"]),
            _ => assert!(pending.is_empty(), "{label}"),
        }
    }
    assert!(store.snapshot(&SessionKey::validated("personal", ProviderId::Codex, "fixture-thread").unwrap()).is_none());
}

#[tokio::test]
async fn send_queued_now_promotes_active_turn_and_rolls_back_definite_rejection() {
    let calls = Arc::new(Mutex::new(Vec::<(String, Value)>::new()));
    let mode = Arc::new(Mutex::new("ok"));
    let recorded = calls.clone();
    let mode_ref = mode.clone();
    let handler: MockRpcFn = Arc::new(move |method, params| {
        recorded.lock().unwrap().push((method.to_owned(), params.clone()));
        match method {
            "thread/queue/list" => json!({"success":true,"result":{"data":[{
                "id":"q-1",
                "clientUserMessageId":"client-1",
                "responsesapiClientMetadata":{"trace":"abc"},
                "input":[{"type":"text","text":"Promote me"}]
            }]}}),
            "thread/queue/delete" => json!({"success":true,"result":{"deleted":true}}),
            "turn/steer" => match *mode_ref.lock().unwrap() {
                "ok" => json!({"success":true,"result":{"turnId":"turn-1"}}),
                "reject" => json!({"success":false,"error":"Turn rejected steer","outcome":"notDispatched"}),
                "unknown" => json!({"success":false,"error":"Transport timed out","outcome":"unknown"}),
                _ => unreachable!(),
            },
            "thread/queue/add" => json!({"success":true,"result":{"queuedSubmission":{"id":"q-2"}}}),
            "thread/queue/start" => json!({"success":true,"result":{"started":true}}),
            _ => panic!("Unexpected native operation: {method}"),
        }
    });
    let store = SessionStore::new();
    let driver = CodexDriver::new(CodexSource::Mock(handler, None), store.clone());
    let key = SessionKey::validated("default", ProviderId::Codex, "thread-q").unwrap();
    let ctx = DriverContext { profile: "default".into(), ..Default::default() };
    store.replace_snapshot(SessionSnapshot::empty(key.clone()));
    store.apply_delta(&key, SessionDelta::RunStateChanged { run_state: RunState {
        phase: RunPhase::Running, active_turn_id: Some("turn-1".into()), ..RunState::default()
    }});
    store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({
        "codexQueue":[{"id":"q-1","text":"Promote me","attachmentCount":0}],
        "codexQueueComplete":true
    })});
    assert!(store.snapshot(&key).unwrap().canonical_meta.queued_items[0].can_send_now);

    // 1. Happy path: list -> delete -> steer (preserving clientUserMessageId & metadata)
    driver.native_action(&ctx, &key, "send_queued_now", json!({"id":"q-1"})).await.unwrap();
    {
        let log = calls.lock().unwrap();
        assert_eq!(log.iter().map(|(m, _)| m.as_str()).collect::<Vec<_>>(),
            vec!["thread/queue/list", "thread/queue/delete", "turn/steer"]);
        assert_eq!(log[2].1["expectedTurnId"], "turn-1");
        assert_eq!(log[2].1["clientUserMessageId"], "client-1");
        assert_eq!(log[2].1["responsesapiClientMetadata"]["trace"], "abc");
    }

    // 2. Definite rejection rolls back via thread/queue/add
    calls.lock().unwrap().clear();
    *mode.lock().unwrap() = "reject";
    assert!(driver.native_action(&ctx, &key, "send_queued_now", json!({"id":"q-1"})).await.is_err());
    {
        let log = calls.lock().unwrap();
        assert_eq!(log.iter().map(|(m, _)| m.as_str()).collect::<Vec<_>>(),
            vec!["thread/queue/list", "thread/queue/delete", "turn/steer", "thread/queue/add"]);
        assert_eq!(log[3].1["clientUserMessageId"], "client-1");
        assert_eq!(log[3].1["responsesapiClientMetadata"]["trace"], "abc");
    }

    // 3. Unknown outcome does NOT duplicate via thread/queue/add
    calls.lock().unwrap().clear();
    *mode.lock().unwrap() = "unknown";
    assert!(driver.native_action(&ctx, &key, "send_queued_now", json!({"id":"q-1"})).await.is_err());
    {
        let log = calls.lock().unwrap();
        assert_eq!(log.iter().map(|(m, _)| m.as_str()).collect::<Vec<_>>(),
            vec!["thread/queue/list", "thread/queue/delete", "turn/steer"]);
    }

    // 4. Idle falls back to thread/queue/start
    calls.lock().unwrap().clear();
    store.apply_delta(&key, SessionDelta::RunStateChanged { run_state: RunState {
        phase: RunPhase::Idle, active_turn_id: None, ..RunState::default()
    }});
    driver.native_action(&ctx, &key, "send_queued_now", json!({"id":"q-1"})).await.unwrap();
    assert_eq!(calls.lock().unwrap().iter().map(|(m, _)| m.as_str()).collect::<Vec<_>>(),
        vec!["thread/queue/start"]);
}
