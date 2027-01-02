use super::*;

#[test]
fn transport_failure_distinguishes_undispatched_from_unknown() {
    assert_eq!(not_dispatched("deadline")["outcome"], "notDispatched");
    assert_eq!(unknown_outcome("timeout")["outcome"], "unknown");
    assert_eq!(failed("unavailable before write")["outcome"], "notDispatched");
    assert_eq!(native_rpc_error(&json!({"code":-32601,"message":"method not found"}))["outcome"], "notSupported");
    assert_eq!(native_rpc_error(&json!({"code":-32602,"message":"invalid params"}))["outcome"], "notDispatched");
    assert!(native_rpc_error(&json!({"code":-32000,"message":"internal error"})).get("outcome").is_none());
}

#[test]
fn replay_requires_a_cursor_in_the_retained_sequence_range() {
    let mut state = Session::default();
    assert!(state.can_replay(0));
    state.next_seq = 5;
    assert!(!state.can_replay(4));
    assert!(state.can_replay(5));
    state.events.push_back((3, ReplayFrame::Wire(Utf8Bytes::from_static("three"))));
    state.events.push_back((4, ReplayFrame::Wire(Utf8Bytes::from_static("four"))));
    assert!(!state.can_replay(2));
    assert!(state.can_replay(3));
    assert!(state.can_replay(5));
    assert!(!state.can_replay(6));
}

#[test]
fn pending_requests_follow_native_sequence_and_typed_thread_owner() {
    let mut state = Session::default();
    let a = json!({"method":"item/tool/requestUserInput","params":{"threadId":"a"}});
    let b = json!({"method":"item/fileChange/requestApproval","params":{"threadId":"b"}});
    assert_eq!(state.record_request(1, 10, &json!("2"), &b), "r1-10");
    assert_eq!(state.record_request(1, 2, &json!(2), &a), "r1-2");
    let pending = state.pending_snapshot();
    assert_eq!(pending[0]["seq"], 2);
    assert_eq!(pending[1]["seq"], 10);
    assert!(state.take_reply("r1-2", Some("b")).is_none());
    assert_eq!(state.take_reply("r1-2", Some("a")), Some(json!(2)));
    assert!(state.take_reply("r1-2", Some("a")).is_none());
    assert_eq!(state.record_request(1, 20, &json!(2), &a), "r1-2");
    assert_eq!(state.pending_snapshot().len(), 1);
    assert!(state.resolve_request(&json!({"threadId":"b","requestId":2})).is_none());
    assert!(state.resolve_request(&json!({"threadId":"a","requestId":"2"})).is_none());
    assert_eq!(state.resolve_request(&json!({"threadId":"a","requestId":2})).as_deref(), Some("r1-2"));
    assert_eq!(state.resolve_request(&json!({"threadId":"b","requestId":"2"})).as_deref(), Some("r1-10"));
    assert!(state.pending.is_empty());
}

#[test]
fn historical_reads_do_not_subscribe_but_execution_requires_resume() {
    let mut state = Session::default();
    let params = json!({"threadId": "stored"});
    let result = json!({"thread": {"id": "stored"}});
    assert!(!needs_subscription("thread/read"));
    assert!(needs_subscription("turn/start"));
    assert!(needs_subscription("thread/shellCommand"));
    track_subscription(&mut state, "thread/read", &params, &result);
    assert!(!state.subscribed.contains("stored"));
    track_subscription(&mut state, "thread/resume", &params, &result);
    assert!(state.subscribed.contains("stored"));
    track_subscription(&mut state, "thread/revert", &params, &Value::Null);
    assert!(!state.subscribed.contains("stored"));
}

#[test]
fn local_default_changes_only_inherited_execution_scope() {
    for method in ["thread/start", "thread/resume", "thread/fork", "turn/start"] {
        let mut params = json!({"threadId":"id","approvalPolicy":"on-request"});
        let original = params.clone();
        local_permission_default(method, &mut params, false);
        assert_eq!(params, original);
        local_permission_default(method, &mut params, true);
        assert_eq!(params["approvalPolicy"], "on-request");
        if method == "thread/start" {
            assert_eq!(params["sandbox"], "danger-full-access");
            assert!(params.get("sandboxPolicy").is_none());
        } else {
            assert_eq!(params, original, "inherited native execution scope must remain unchanged");
        }
        let mut explicit = json!({"permissions":":read-only","approvalPolicy":"on-request"});
        let original = explicit.clone();
        local_permission_default(method, &mut explicit, true);
        assert_eq!(explicit, original);
    }
    let mut read = json!({"threadId":"id"});
    local_permission_default("thread/read", &mut read, true);
    assert_eq!(read, json!({"threadId":"id"}));
}

pub(super) fn test_codex() -> Codex {
    let (events, _) = broadcast::channel(128);
    let (stop_requested, _) = watch::channel(false);
    let (_, reaped) = watch::channel(false);
    Codex {
        inner: Arc::new(Mutex::new(Session { running: true, ..Session::default() })),
        running: Arc::new(AtomicBool::new(true)),
        writer: Arc::new(Mutex::new(None)),
        events,
        projector: NativeProjectionQueue::default(),
        binding: Arc::new(Binding {
            profile: "default".into(),
            label: "test-codex".into(), rollout: None, execution_id: None,
            shared_server_url: None, component_version: None,
            local_sandbox_enabled: false, cloud_launch: None,
        }),
        model_instructions_gate: Arc::new(Mutex::new(())),
        generation: next_generation(),
        subscription_gates: Arc::new(std::sync::Mutex::new(BTreeMap::new())),
        stop_requested,
        reaped,
        phone: Arc::default(),
        video: None,
        last_activity: Arc::new(std::sync::Mutex::new(std::time::Instant::now())),
    }
}

#[test]
fn shared_socket_is_materialized_from_the_admitted_execution() {
    let template = "/tmp/agc-__AGC_SOCKET_ID_/c.sock";
    let make_plan = |id: &str| LaunchPlan {
        profile: None,
        argv: vec!["/bin/sh".into(), "codex".into(), template.into()],
        cwd: "/tmp".into(), env: BTreeMap::new(), label: "codex".into(),
        rollout: None, execution_id: Some(id.into()), component_version: None,
        shared_server_url: Some(format!("unix://{template}")),
    };
    let first = make_plan("0123456789abcdef0123456789abcdef");
    let second = make_plan("abcdef0123456789abcdef0123456789");
    assert_eq!(first.shared_server_url().as_deref(), Some("unix:///tmp/agc-0123456789abcdef/c.sock"));
    assert_eq!(first.launch_argv()[2], "/tmp/agc-0123456789abcdef/c.sock");
    assert_ne!(first.launch_argv(), second.launch_argv());
    assert_eq!(first.argv[2], template, "replay retains the original template");
}

#[tokio::test]
async fn stop_requires_confirmed_native_cleanup() {
    let mut failed = test_codex();
    let (completion, reaped) = watch::channel(false);
    failed.reaped = reaped;
    drop(completion);
    assert!(failed.stop().await.is_err());

    let mut confirmed = test_codex();
    let (completion, reaped) = watch::channel(false);
    confirmed.reaped = reaped;
    completion.send_replace(true);
    drop(completion);
    assert!(confirmed.stop().await.is_ok());
}

#[tokio::test]
async fn native_login_completion_survives_event_eviction_and_stays_in_its_generation() {
    let first = test_codex();
    let second = test_codex();
    assert_ne!(first.generation(), second.generation());

    let completion = json!({"loginId": "first-login", "success": true});
    first.receive(json!({
        "method": "account/login/completed", "params": completion.clone()
    })).await;
    for _ in 0..(MAX_EVENTS + 1) {
        first.receive(json!({"method": "account/updated", "params": {}})).await;
    }

    let first_state = first.inner.lock().await;
    assert!(!first_state.can_replay(0));
    let attached: Value = serde_json::from_str(
        first.state_frame(&first_state, "attached", None).as_str()
    ).unwrap();
    assert_eq!(attached["state"]["login_completion"], completion);
    assert_eq!(attached["state"]["generation"], first.generation());
    assert!(attached["state"]["running"].as_bool().unwrap());

    let second_state = second.inner.lock().await;
    let attached: Value = serde_json::from_str(
        second.state_frame(&second_state, "attached", None).as_str()
    ).unwrap();
    assert!(attached["state"]["login_completion"].is_null());
    assert_eq!(attached["state"]["next_seq"], 0);
}

#[tokio::test]
async fn native_login_start_and_cancel_are_owned_by_the_instance() {
    let first = test_codex();
    let second = test_codex();
    let start = json!({"loginId": "first-login", "authUrl": "https://example.com"});
    let (tx, rx) = oneshot::channel();
    first.inner.lock().await.calls.insert(1, ("account/login/start".into(), None, tx));
    first.receive(json!({"id": 1, "result": start.clone()})).await;
    let _ = rx.await.unwrap();
    assert_eq!(first.inner.lock().await.login_start.as_ref(), Some(&start));
    assert!(second.inner.lock().await.login_start.is_none());
    // Another login command is left to Codex, not rejected or answered from a host cache.
    assert!(first.inner.lock().await.calls.is_empty());
    // A stale cancellation must not clear the current attempt.
    let (tx, rx) = oneshot::channel();
    first.inner.lock().await.calls.insert(2, ("account/login/cancel".into(), Some("old".into()), tx));
    first.receive(json!({"id": 2, "result": {"status": "notFound"}})).await;
    let _ = rx.await.unwrap();
    assert_eq!(first.inner.lock().await.login_start.as_ref(), Some(&start));
    let (tx, rx) = oneshot::channel();
    first.inner.lock().await.calls.insert(3, ("account/login/cancel".into(), Some("first-login".into()), tx));
    first.receive(json!({"id": 3, "result": {"status": "canceled"}})).await;
    let _ = rx.await.unwrap();
    assert!(first.inner.lock().await.login_start.is_none());
    // Completion arriving before the native start reply must not resurrect it.
    first.receive(json!({"method": "account/login/completed",
        "params": {"loginId": "second-login", "success": true}})).await;
    let (tx, rx) = oneshot::channel();
    first.inner.lock().await.calls.insert(4, ("account/login/start".into(), None, tx));
    first.receive(json!({"id": 4, "result": {"loginId": "second-login", "authUrl": "https://example.com"}})).await;
    let _ = rx.await.unwrap();
    assert!(first.inner.lock().await.login_start.is_none());
}

#[tokio::test]
async fn account_results_are_relayed_without_a_host_snapshot() {
    let codex = test_codex();
    let (tx, rx) = oneshot::channel();
    let result = json!({"account":{"id":"native"}});
    codex.inner.lock().await.calls.insert(1, ("account/read".into(), None, tx));
    codex.receive(json!({"id":1,"result":result.clone()})).await;
    assert_eq!(rx.await.unwrap()["result"], result);
    let state = codex.inner.lock().await;
    let frame: Value = serde_json::from_str(codex.state_frame(&state, "attached", None).as_str()).unwrap();
    assert!(frame["state"].get("account").is_none());
    assert!(frame["state"].get("rate_limits").is_none());
}

#[tokio::test]
async fn idle_eviction_keeps_other_threads_approvals_and_questions_until_settled() {
    let mut pending = test_codex();
    let mut idle = test_codex();
    pending.reaped = watch::channel(true).1;
    idle.reaped = watch::channel(true).1;
    pending.receive(json!({"id":7,"method":"item/fileChange/requestApproval","params":{"threadId":"bg"}})).await;
    pending.receive(json!({"id":8,"method":"item/tool/requestUserInput","params":{"threadId":"other"}})).await;
    assert!(!pending.stop_if_idle().await.unwrap());
    assert!(idle.stop_if_idle().await.unwrap());
    assert!(!*pending.stop_requested.borrow());
    pending.receive(json!({"method":"serverRequest/resolved","params":{"threadId":"bg","requestId":7}})).await;
    assert!(!pending.stop_if_idle().await.unwrap());
    pending.receive(json!({"method":"serverRequest/resolved","params":{"threadId":"other","requestId":8}})).await;
    assert!(pending.stop_if_idle().await.unwrap());
    assert!(*pending.stop_requested.borrow());
}

#[tokio::test]
async fn idle_eviction_waits_for_native_resolution_after_reply() {
    for decision in ["accept", "decline", "broken-pipe"] {
        let mut codex = test_codex();
        codex.reaped = watch::channel(true).1;
        codex.receive(json!({"id":7,"method":"item/commandExecution/requestApproval","params":{"threadId":"bg"}})).await;
        let key = format!("r{}-0", codex.generation);
        let mut pipe = codex.writer.lock().await;
        let mut child = if decision != "broken-pipe" {
            let mut child = tokio::process::Command::new("cat")
                .stdin(std::process::Stdio::piped()).stdout(std::process::Stdio::null())
                .kill_on_drop(true).spawn().unwrap();
            *pipe = child.stdin.take();
            Some(child)
        } else {
            None
        };
        let answer = tokio::spawn(super::http::reply(Extension(codex.clone()), Path(key), Json(json!({"result":{"decision":decision}}))));
        tokio::time::timeout(Duration::from_secs(2), async {
            while !codex.inner.lock().await.pending_snapshot().is_empty() {
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        assert!(!codex.stop_if_idle().await.unwrap());
        drop(pipe);
        assert_eq!(answer.await.unwrap().0["success"], child.is_some());
        // Release the in-flight guard on success, rejection and failed stdio.
        if let Some(process) = child.as_mut() {
            codex.writer.lock().await.take();
            assert!(process.wait().await.unwrap().success());
        }
        assert!(!codex.stop_if_idle().await.unwrap());
        assert!(codex.inner.lock().await.pending_snapshot().is_empty());
        codex.receive(json!({"method":"serverRequest/resolved","params":{"threadId":"bg","requestId":7}})).await;
        assert!(codex.stop_if_idle().await.unwrap());
    }
}

#[tokio::test]
async fn idle_retirement_preserves_turn_after_rpc_acknowledgement() {
    let mut server = test_codex();
    server.reaped = watch::channel(true).1;
    server.inner.lock().await.turns.admit(17, &json!({"threadId": "history"}));
    server.receive(json!({"id": 17, "result": {"turn": {"id": "current"}}})).await;
    server.receive(json!({"method": "turn/completed",
        "params": {"threadId": "history", "turn": {"id": "previous","status":"completed"}}})).await;
    assert!(!server.stop_if_idle().await.unwrap());
    assert!(!*server.stop_requested.borrow());
    server.receive(json!({"method": "turn/completed",
        "params": {"threadId": "history", "turn": {"id": "current","status":"completed"}}})).await;
    assert!(server.stop_if_idle().await.unwrap());
}


#[tokio::test]
async fn pending_restore_and_lagged_events_share_one_native_order() {
    use crate::session_runtime::{
        drivers::codex_projection::{build_codex_snapshot, project_owned_codex_frame, publish_codex_resume},
        store::SessionStore,
        types::{ProviderId, SessionKey},
    };
    let codex = test_codex();
    let requests = codex.native_requests();
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "thread").unwrap();
    let mut events = codex.subscribe_events();
    let add = |id| json!({"id":id,"method":"item/tool/requestUserInput","params":{"threadId":"thread"}});
    let resolve = |id| json!({"method":"serverRequest/resolved","params":{"threadId":"thread","requestId":id}});
    let parse = |raw: Utf8Bytes| serde_json::from_str::<Value>(raw.as_str()).unwrap();

    codex.receive(add(11)).await;
    let old_add = parse(events.recv().await.unwrap());
    project_owned_codex_frame(&store, "default", &requests, &old_add, None).await;
    assert_eq!(store.snapshot(&key).unwrap().pending_approvals.len(), 1);
    // History was materialized while the old request was still pending.
    let history = build_codex_snapshot(&key, &json!({"thread":{"id":"thread"}}));
    codex.receive(resolve(11)).await;
    let old_end = parse(events.recv().await.unwrap());
    codex.receive(add(12)).await;
    let new_add = parse(events.recv().await.unwrap());
    // This stale pair can be received after a snapshot has already captured
    // the new request; neither replay may alter ownership or publish a duplicate.
    let resumed = publish_codex_resume(&store, &requests, history, None).await.unwrap();
    for stale in [&old_add, &old_end, &new_add] {
        project_owned_codex_frame(&store, "default", &requests, stale, None).await;
    }
    let projected = store.snapshot(&key).unwrap();
    assert_eq!(resumed.revision, projected.revision);
    assert_eq!(projected.pending_approvals.len(), 1);
    assert_eq!(Some(projected.pending_approvals[0].request_id.as_str()), new_add["key"].as_str());
    codex.receive(resolve(12)).await;
    let new_end = parse(events.recv().await.unwrap());
    project_owned_codex_frame(&store, "default", &requests, &new_end, None).await;
    assert!(store.snapshot(&key).unwrap().pending_approvals.is_empty());
}

#[tokio::test]
async fn authoritative_projection_backpressures_without_holding_native_mutex_or_losing_frames() {
    let codex = test_codex();
    let mut receiver = codex.subscribe_projector().unwrap();
    assert!(codex.subscribe_projector().is_none());
    for index in 0..EVENT_BROADCAST_CAPACITY {
        codex.receive(json!({"method":"item/agentMessage/delta","params":{"threadId":"thread","delta":index.to_string()}})).await;
    }
    let other = codex.clone();
    let writer = tokio::spawn(async move {
        other.receive(json!({"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"turn","status":"completed"}}})).await;
    });
    tokio::task::yield_now().await;
    assert!(!writer.is_finished(), "bounded authoritative queue must backpressure instead of dropping");
    // Projector's native pending-approval/account access must never wait behind a full queue's sender.
    assert!(tokio::time::timeout(Duration::from_secs(1), codex.inner.lock()).await.is_ok());
    for expected in 0..EVENT_BROADCAST_CAPACITY {
        let NativeProjectionEvent::Frame(frame) = receiver.recv().await.unwrap() else {panic!("unexpected EOF")};
        assert_eq!(frame["seq"], expected as u64);
    }
    writer.await.unwrap();
    let NativeProjectionEvent::Frame(frame)=receiver.recv().await.unwrap() else {panic!("unexpected EOF")};
    assert_eq!(frame["data"]["method"],"turn/completed");
    codex.finish_projector("native exit".into());
    let NativeProjectionEvent::Exited(reason)=receiver.recv().await.unwrap() else {panic!("missing EOF")};
    assert_eq!(reason,"native exit");
    assert!(receiver.recv().await.is_none());
}


#[tokio::test]
async fn same_read_text_batch_preserves_native_projection_and_legacy_observers() {
    use crate::session_runtime::{drivers::codex_projection::project_owned_codex_frame,
        store::SessionStore, types::{ProviderId,RunPhase,SessionKey}};
    use tokio::io::BufReader;
    let notify = |method: &str, params: Value| {
        let mut params=params;params["threadId"]=json!("batch-thread");
        json!({"method":method,"params":params})
    };
    let delta = |text: &str| notify("item/agentMessage/delta",json!({"turnId":"t","itemId":"answer","delta":text}));
    let mut approval=notify("item/commandExecution/requestApproval",json!({"turnId":"t","itemId":"tool","command":"true"}));
    approval["id"]=json!(7);
    let mut input=Vec::new();
    for event in [notify("turn/started",json!({"turn":{"id":"t"}})),
        notify("item/started",json!({"turnId":"t","item":{"id":"answer","type":"agentMessage","text":"","phase":"final_answer"}})),
        delta("first"),delta(" 你"),delta("好"),approval,
        notify("serverRequest/resolved",json!({"requestId":7})),
        notify("item/mcpToolCall/progress",json!({"turnId":"t","itemId":"tool","message":"progress"})),
        delta(" tail"),
        notify("item/completed",json!({"turnId":"t","item":{"id":"answer","type":"agentMessage","text":"first 你好 tail","phase":"final_answer"}})),
        notify("turn/completed",json!({"turn":{"id":"t","status":"completed"}}))] {
        input.extend(serde_json::to_vec(&event).unwrap());input.push(b'\n');
    }
    async fn run(input:&[u8], batch:bool, legacy:bool) -> (usize,Vec<String>,Vec<String>,String) {
        let codex=test_codex();let _legacy=legacy.then(||codex.events.subscribe());
        let mut projector=codex.subscribe_projector().unwrap();let stopping=codex.stop_requested.subscribe();
        let requests=codex.native_requests();let store=SessionStore::new();
        let key=SessionKey::validated("default",ProviderId::Codex,"batch-thread").unwrap();
        let mut reader=BufReader::new(input);let mut line=Vec::new();let mut seq=0;
        let mut barriers=Vec::new();let mut text_frames=Vec::new();
        loop {
            line.clear();let n=reader.read_until(b'\n',&mut line).await.unwrap();if n==0 {break;}
            let value:Value=serde_json::from_slice(&line).unwrap();
            if batch {codex.receive_read_line(value,n,&mut reader,MAX_LINE,&stopping).await;}
            else {codex.receive_with_len(value,n).await;}
            while let Ok(NativeProjectionEvent::Frame(frame))=projector.try_recv() {
                assert_eq!(frame["seq"],seq as u64);seq+=1;
                project_owned_codex_frame(&store,"default",&requests,&frame,None).await;
                let method=frame["data"]["method"].as_str().unwrap();
                if method=="item/agentMessage/delta" {text_frames.push(frame["data"]["params"]["delta"].as_str().unwrap().to_owned());}
                else {
                    barriers.push(method.to_owned());
                    if method=="item/commandExecution/requestApproval" {
                        let s=store.snapshot(&key).unwrap();assert_eq!(s.pending_approvals.len(),1);
                        assert_eq!(s.messages.iter().find(|m|m.id=="answer").unwrap().text,"first 你好");
                    }
                    if method=="serverRequest/resolved" {assert!(store.snapshot(&key).unwrap().pending_approvals.is_empty());}
                    if method=="item/mcpToolCall/progress" {assert_eq!(store.snapshot(&key).unwrap().native_ext["mcpToolProgress"]["tool"]["message"],"progress");}
                }
            }
        }
        codex.finish_projector("native EOF".into());
        assert!(matches!(projector.recv().await,Some(NativeProjectionEvent::Exited(reason)) if reason=="native EOF"));
        let snapshot=store.snapshot(&key).unwrap();assert_eq!(snapshot.run_state.phase,RunPhase::Idle);
        assert!(snapshot.pending_approvals.is_empty());
        let answer=snapshot.messages.iter().find(|m|m.id=="answer").unwrap().text.clone();
        assert_eq!(answer,"first 你好 tail");
        (seq,barriers,text_frames,answer)
    }
    let old=run(&input,false,false).await;
    let new=run(&input,true,false).await;
    let legacy=run(&input,true,true).await;
    assert_eq!(new.0+1,old.0);assert_eq!(new.1,old.1);
    assert_eq!(new.2.first().map(String::as_str),Some("first"));
    assert_eq!(new.2.concat(),old.2.concat());assert_eq!(new.3,old.3);
    assert_eq!(legacy,old);
}
