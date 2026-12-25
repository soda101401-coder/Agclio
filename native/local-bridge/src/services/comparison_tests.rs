use super::*;
use crate::session_runtime::{
    driver::{BoxFuture, ProviderDriver},
    store::SessionStore,
    types::{SessionAttachment, SessionSummary},
};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Duration;

struct Fixture {
    store: SessionStore,
    sends: Arc<AtomicUsize>,
    barrier: Option<Arc<tokio::sync::Barrier>>,
}
impl ProviderDriver for Fixture {
    fn id(&self) -> ProviderId {
        ProviderId::Codex
    }
    fn list_sessions<'a>(
        &'a self,
        _: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async { Ok(vec![]) })
    }
    fn create_session<'a>(
        &'a self,
        _: &'a DriverContext,
        _: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async { Err(DriverError::not_implemented("Fixture create")) })
    }
    fn resume_session<'a>(
        &'a self,
        _: &'a DriverContext,
        key: &'a SessionKey,
        _: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            self.store
                .snapshot(key)
                .ok_or_else(|| DriverError::conflict("missing"))
        })
    }
    fn send_turn<'a>(
        &'a self,
        _: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        _: Vec<SessionAttachment>,
        _: Value,
        _: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.sends.fetch_add(1, Ordering::Relaxed);
            let mut snap = self.store.snapshot(key).unwrap();
            if let Some(barrier) = self.barrier.as_ref() {
                snap.messages=serde_json::from_value(json!([
                    {"id":"user","role":"user","text":input.as_str().unwrap(),"streaming":false,"turnId":"native-turn"}
                ])).unwrap();
                snap.run_state.phase = RunPhase::Running;
                snap.run_state.active_turn_id = Some("native-turn".into());
                self.store.replace_snapshot(snap);
                barrier.wait().await;
                snap = self.store.snapshot(key).unwrap();
                snap.run_state.phase = RunPhase::Idle;
                snap.run_state.active_turn_id = None;
            }
            snap.messages=serde_json::from_value(json!([
                {"id":"user","role":"user","text":input.as_str().unwrap(),"streaming":false,"turnId":"native-turn"},
                {"id":"answer","role":"assistant","text":"implemented","streaming":false,"turnId":"native-turn"}
            ])).unwrap();
            snap.usage.input_tokens = 10;
            snap.usage.output_tokens = 5;
            snap.usage.total_tokens = 15;
            self.store.replace_snapshot(snap);
            Ok(json!({"turnId":"native-turn"}))
        })
    }
    fn cancel_turn<'a>(
        &'a self,
        _: &'a DriverContext,
        _: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async { Ok(json!({})) })
    }
    fn respond_approval<'a>(
        &'a self,
        _: &'a DriverContext,
        _: &'a SessionKey,
        _: &'a str,
        _: Option<Value>,
        _: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async { panic!("comparison must not approve") })
    }
    fn set_config<'a>(
        &'a self,
        _: &'a DriverContext,
        _: &'a SessionKey,
        _: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async { Ok(json!({})) })
    }
}
fn git(p: &Path, args: &[&str]) -> String {
    let out = std::process::Command::new("git")
        .current_dir(p)
        .args(args)
        .output()
        .unwrap();
    assert!(
        out.status.success(),
        "{args:?}: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    String::from_utf8(out.stdout).unwrap().trim().to_owned()
}
async fn call(client: &reqwest::Client, url: &str, v: Value) -> (u16, Value) {
    let r = client.post(url).json(&v).send().await.unwrap();
    let c = r.status().as_u16();
    (c, r.json().await.unwrap())
}
fn intent(op: &str) -> Value {
    json!({"profile":"default","comparisonId":"fixture","operation":op})
}
#[tokio::test]
async fn real_git_two_alternatives_and_explicit_scoped_checks() {
    let tmp = tempfile::tempdir().unwrap();
    let projects = tmp.path().join("projects");
    let project = projects.join("repo");
    std::fs::create_dir_all(&project).unwrap();
    git(&project, &["init", "-q"]);
    git(&project, &["config", "user.name", "Comparison"]);
    git(
        &project,
        &["config", "user.email", "comparison@example.invalid"],
    );
    std::fs::write(project.join("tracked"), "base\n").unwrap();
    git(&project, &["add", "tracked"]);
    git(&project, &["commit", "-qm", "base"]);
    let head = git(&project, &["rev-parse", "HEAD"]);
    let home = tmp.path().join("home");
    let builder =
        SessionRuntime::builder_with_home(home.clone()).with_workspace_root(projects.clone());
    let sends = Arc::new(AtomicUsize::new(0));
    let driver = Fixture {
        store: builder.store(),
        sends: sends.clone(),
        barrier: None,
    };
    let runtime = builder.register_driver(Arc::new(driver)).build();
    let router: Router<()> = routes(runtime.clone(), Some(projects.clone()))
        .merge(worktrees::routes(runtime.clone(), Some(projects.clone())));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let url = format!("{base}/api/v2/workspaces/comparisons");
    let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
    let client = reqwest::Client::builder()
        .no_proxy()
        .timeout(Duration::from_secs(30))
        .build()
        .unwrap();
    let (code, cap) = call(&client, &url, intent("capabilities")).await;
    assert_eq!(code, 200, "{cap}");
    assert_eq!(cap["comparison"]["parallelDispatchSupported"], true);
    assert_eq!(cap["comparison"]["paseoFreshCreateSupported"], false);
    assert!(!home.join("workspace-comparisons-v1").exists());
    let (code, list) = call(
        &client,
        &format!("{base}/api/v2/workspaces/worktrees"),
        json!({"operation":"list","project":project}),
    )
    .await;
    assert_eq!(code, 200, "{list}");
    let mut prepare = intent("prepare");
    prepare["project"] = json!(project);
    prepare["repositoryId"] = list["repositoryId"].clone();
    prepare["baseSha"] = json!(head);
    prepare["task"] = json!("Implement task");
    prepare["checks"] = json!([{"label":"actual-check","argv":["/bin/sh","-c","test -f tracked && printf 'tested' && exit 7"],"timeoutSeconds":5}]);
    let (code, response) = call(&client, &url, prepare.clone()).await;
    assert_eq!(code, 200, "{response}");
    let record = &response["comparison"];
    let paths: Vec<String> = (0..2)
        .map(|i| {
            record["alternatives"][i]["path"]
                .as_str()
                .unwrap()
                .to_owned()
        })
        .collect();
    assert_ne!(paths[0], paths[1]);
    for p in &paths {
        assert_eq!(git(Path::new(p), &["rev-parse", "HEAD"]), head);
    }
    assert_eq!(
        call(&client, &url, prepare.clone()).await.1["comparison"]["alternatives"][0]["path"],
        paths[0]
    );
    let mut mismatched = prepare.clone();
    mismatched["task"] = json!("other");
    assert_eq!(call(&client, &url, mismatched).await.0, 409);
    for slot in 0..2 {
        let key =
            SessionKey::validated("default", ProviderId::Codex, format!("native-{slot}")).unwrap();
        let mut snap = SessionSnapshot::empty(key);
        snap.native_ext = json!({"cwd":paths[slot]});
        runtime.store().replace_snapshot(snap);
        let mut bind = intent("bind");
        bind["slot"] = json!(slot);
        bind["provider"] = json!("codex");
        bind["conversationId"] = json!(format!("native-{slot}"));
        let (code, result) = call(&client, &url, bind).await;
        assert_eq!(code, 200, "{result}");
    }
    let mut wrong = intent("get");
    wrong["profile"] = json!("other");
    assert_eq!(call(&client, &url, wrong).await.0, 409);
    for slot in 0..2 {
        let mut send = intent("dispatch");
        send["slot"] = json!(slot);
        let (code, result) = call(&client, &url, send.clone()).await;
        assert_eq!(code, 200, "{result}");
        assert_eq!(
            result["comparison"]["alternatives"][slot]["dispatch"],
            "accepted"
        );
        assert_eq!(call(&client, &url, send).await.0, 200);
        // Code changes stay in that solution's real worktree.
        std::fs::write(
            Path::new(&paths[slot]).join("tracked"),
            format!("solution {slot}"),
        )
        .unwrap();
    }
    assert_eq!(sends.load(Ordering::Relaxed), 2);
    for slot in 0..2 {
        let mut verify = intent("verify");
        verify["slot"] = json!(slot);
        verify["requestId"] = json!(format!("check-{slot}"));
        verify["confirm"] = json!(false);
        assert_eq!(call(&client, &url, verify.clone()).await.0, 400);
        verify["confirm"] = json!(true);
        let (code, result) = call(&client, &url, verify.clone()).await;
        assert_eq!(code, 200, "{result}");
        let mut receipt = Value::Null;
        for _ in 0..200 {
            let r = call(&client, &url, intent("get")).await.1;
            receipt = r["comparison"]["alternatives"][slot]["verification"].clone();
            if receipt["state"] != "running" {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert_eq!(receipt["state"], "complete", "{receipt}");
        assert_eq!(receipt["results"][0]["exitCode"], 7);
        assert_eq!(receipt["results"][0]["output"], "tested");
        assert_eq!(receipt["passCount"], 0);
        assert_eq!(receipt["checkCount"], 1);
        assert_eq!(receipt["usage"]["totalTokens"], 15);
        assert_eq!(call(&client, &url, verify).await.0, 200);
    }
    let mut select = intent("select");
    select["slot"] = json!(0);
    std::fs::write(Path::new(&paths[0]).join("tracked"), "changed after check").unwrap();
    assert_eq!(call(&client, &url, select.clone()).await.0, 409);
    std::fs::write(Path::new(&paths[0]).join("tracked"), "solution 0").unwrap();
    std::fs::write(Path::new(&paths[1]).join("tracked"), "changed other").unwrap();
    assert_eq!(call(&client, &url, select.clone()).await.0, 409);
    std::fs::write(Path::new(&paths[1]).join("tracked"), "solution 1").unwrap();
    let (code, selected) = call(&client, &url, select).await;
    assert_eq!(code, 200, "{selected}");
    assert_eq!(selected["comparison"]["selected"], 0);
    assert_eq!(git(&project, &["rev-parse", "HEAD"]), head);
    assert_eq!(
        std::fs::read_to_string(project.join("tracked")).unwrap(),
        "base\n"
    );
    server.abort();
    // Durable choice and native receipts are still readable on a reconstructed service.
    let service = Service {
        runtime: SessionRuntime::builder_with_home(home.clone()).build(),
        root: Some(projects),
        home: Some(home),
        gate: Arc::new(Mutex::new(())),
    };
    let ctx = transport_context(&HeaderMap::new(), Some("default".into()), None).unwrap();
    assert_eq!(service.load(&ctx, "fixture").unwrap().selected, Some(0));
}

#[test]
fn synthetic_idle_and_old_receipt_never_certify_completion() {
    let key = SessionKey::validated("default", ProviderId::Codex, "id").unwrap();
    let mut s = SessionSnapshot::empty(key.clone());
    s.revision = 3;
    s.messages = serde_json::from_value(json!([
        {"id":"u","role":"user","text":"task","turnId":"t","streaming":false},
        {"id":"a","role":"assistant","text":"answer","turnId":"t","streaming":false}
    ]))
    .unwrap();
    let mut a = Alternative {
        branch: "b".into(),
        path: None,
        worktree_id: None,
        key: Some(key),
        dispatch: Dispatch::Accepted,
        before_revision: Some(1),
        before_epoch: Some(1),
        native_turn_id: Some("t".into()),
        verification: None,
        prior_verification_ids: vec![],
    };
    assert!(completed_task(&a, &s, "task"));
    s.native_ext = json!({"interruptedTurn":{"turnId":"t"}});
    assert!(!completed_task(&a, &s, "task"));
    s.native_ext = Value::Null;
    a.native_turn_id = Some("other".into());
    assert!(!completed_task(&a, &s, "task"));
    a.native_turn_id = None;
    assert!(!completed_task(&a, &s, "task"));
}

// Parallel dispatch uses actual native Git worktrees and the existing dispatcher
// for two fixture providers. The barrier cannot open unless both provider
// send futures have entered; this is not simply two accepted-then-idle replies.
#[tokio::test]
async fn desktop_parallel_overlaps_native_turns_and_preserves_both_receipts() {
    use std::time::Duration;
    let tmp = tempfile::tempdir().unwrap();
    let projects = tmp.path().join("projects");
    let project = projects.join("repo");
    std::fs::create_dir_all(&project).unwrap();
    git(&project, &["init", "-q"]);
    git(&project, &["config", "user.name", "Comparison"]);
    git(
        &project,
        &["config", "user.email", "comparison@example.invalid"],
    );
    std::fs::write(project.join("tracked"), "base").unwrap();
    git(&project, &["add", "tracked"]);
    git(&project, &["commit", "-qm", "base"]);
    let head = git(&project, &["rev-parse", "HEAD"]);
    let home = tmp.path().join("home");
    let builder =
        SessionRuntime::builder_with_home(home.clone()).with_workspace_root(projects.clone());
    let sends = Arc::new(AtomicUsize::new(0));
    let barrier = Arc::new(tokio::sync::Barrier::new(3));
    let driver = Fixture {
        store: builder.store(),
        sends: sends.clone(),
        barrier: Some(barrier.clone()),
    };
    let runtime = builder.register_driver(Arc::new(driver)).build();
    let router: Router<()> = routes(runtime.clone(), Some(projects.clone()))
        .merge(worktrees::routes(runtime.clone(), Some(projects.clone())));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let url = format!("{base}/api/v2/workspaces/comparisons");
    let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
    let client = reqwest::Client::builder()
        .no_proxy()
        .timeout(Duration::from_secs(10))
        .build()
        .unwrap();
    let (_, listing) = call(
        &client,
        &format!("{base}/api/v2/workspaces/worktrees"),
        json!({"operation":"list","project":project}),
    )
    .await;
    let mut prepare = intent("prepare");
    prepare["dispatchMode"] = json!("parallel");
    prepare["project"] = json!(project);
    prepare["repositoryId"] = listing["repositoryId"].clone();
    prepare["baseSha"] = json!(head);
    prepare["task"] = json!("Fix source");
    prepare["checks"] = json!([{"label":"Check","argv":["true"],"timeoutSeconds":5}]);
    let (code, record) = call(&client, &url, prepare.clone()).await;
    assert_eq!(code, 200, "{record}");
    assert_eq!(record["comparison"]["parallelDispatchSupported"], true);
    assert_eq!(record["comparison"]["plan"]["dispatchMode"], "parallel");
    let mut conflicting = prepare.clone();
    conflicting["dispatchMode"] = json!("serial");
    assert_eq!(call(&client, &url, conflicting).await.0, 409);
    let key0 = SessionKey::validated("default", ProviderId::Codex, "parallel-a").unwrap();
    let key1 = (0..100)
        .map(|i| {
            SessionKey::validated("default", ProviderId::Codex, format!("parallel-b-{i}")).unwrap()
        })
        .find(|key| runtime.session_lock_shard(key) != runtime.session_lock_shard(&key0))
        .unwrap();
    let keys = [key0, key1];
    for (slot, key) in keys.iter().enumerate() {
        let mut snap = SessionSnapshot::empty(key.clone());
        snap.native_ext = json!({"cwd":record["comparison"]["alternatives"][slot]["path"]});
        runtime.store().replace_snapshot(snap);
        let mut bind = intent("bind");
        bind["slot"] = json!(slot);
        bind["provider"] = json!("codex");
        bind["conversationId"] = json!(key.conversation_id);
        let (code, r) = call(&client, &url, bind).await;
        assert_eq!(code, 200, "{r}");
    }
    let spawn_send = |slot: usize| {
        let client = client.clone();
        let url = url.clone();
        tokio::spawn(async move {
            let mut d = intent("dispatch");
            d["slot"] = json!(slot);
            call(&client, &url, d).await
        })
    };
    let a = spawn_send(0);
    let wait_running = |key: SessionKey| {
        let rt = runtime.clone();
        async move {
            tokio::time::timeout(Duration::from_secs(5), async move {
                loop {
                    if rt
                        .store()
                        .snapshot(&key)
                        .is_some_and(|s| s.run_state.phase == RunPhase::Running)
                    {
                        break;
                    }
                    tokio::time::sleep(Duration::from_millis(10)).await;
                }
            })
            .await
            .unwrap();
        }
    };
    wait_running(keys[0].clone()).await;
    let state = call(&client, &url, intent("get")).await.1;
    assert_eq!(
        state["comparison"]["alternatives"][0]["dispatch"],
        "reserved"
    );
    assert_eq!(
        state["comparison"]["alternatives"][0]["nativeTaskComplete"],
        false
    );
    assert_eq!(
        call(&client, &url, prepare.clone()).await.1["comparison"]["alternatives"][0]["dispatch"],
        "reserved"
    );
    let mut repeat = intent("dispatch");
    repeat["slot"] = json!(0);
    assert_eq!(call(&client, &url, repeat).await.0, 409);
    let mut verify = intent("verify");
    verify["slot"] = json!(0);
    verify["requestId"] = json!("early");
    verify["confirm"] = json!(true);
    assert_eq!(call(&client, &url, verify).await.0, 409);
    let mut select = intent("select");
    select["slot"] = json!(0);
    assert_eq!(call(&client, &url, select).await.0, 409);
    let b = spawn_send(1);
    wait_running(keys[1].clone()).await;
    assert_eq!(
        runtime.store().snapshot(&keys[0]).unwrap().run_state.phase,
        RunPhase::Running
    );
    assert_eq!(sends.load(Ordering::Relaxed), 2);
    // Neither fixture may complete until the test observes both genuinely in flight.
    tokio::time::timeout(Duration::from_secs(5), barrier.wait())
        .await
        .unwrap();
    let (ca, ra) = a.await.unwrap();
    let (cb, rb) = b.await.unwrap();
    assert_eq!(ca, 200, "{ra}");
    assert_eq!(cb, 200, "{rb}");
    let final_record = call(&client, &url, intent("get")).await.1;
    for slot in 0..2 {
        assert_eq!(
            final_record["comparison"]["alternatives"][slot]["dispatch"],
            "accepted"
        );
        assert_eq!(
            final_record["comparison"]["alternatives"][slot]["nativeTaskComplete"],
            true
        );
    }
    // Proof of persistence (not just each HTTP request's local projection).
    let service = Service {
        runtime: runtime.clone(),
        root: Some(projects),
        home: Some(home),
        gate: Arc::new(Mutex::new(())),
    };
    let ctx = transport_context(&HeaderMap::new(), Some("default".into()), None).unwrap();
    let stored = service.load(&ctx, "fixture").unwrap();
    assert!(
        stored
            .alternatives
            .iter()
            .all(|a| a.dispatch == Dispatch::Accepted)
    );
    server.abort();
}
#[tokio::test]
async fn old_plan_is_serial_and_android_or_unknown_owner_rejects_parallel() {
    let tmp = tempfile::tempdir().unwrap();
    let home = tmp.path().join("home");
    let plan:Plan=serde_json::from_value(json!({"project":"/fixture","repositoryId":"a".repeat(64),"baseSha":"b".repeat(40),"task":"fix","checks":[]})).unwrap();
    assert_eq!(plan.dispatch_mode, DispatchMode::Serial);
    let old:Request=serde_json::from_value(json!({"operation":"prepare","profile":"default","comparisonId":"old","project":"/fixture","repositoryId":"a".repeat(64),"baseSha":"b".repeat(40),"task":"fix","checks":[]})).unwrap();
    assert!(matches!(
        old.operation,
        Operation::Prepare {
            dispatch_mode: DispatchMode::Serial,
            ..
        }
    ));
    let broker = crate::session_runtime::host_requests::HostRequests::new_android(
        "a".repeat(64),
        "b".repeat(32),
    )
    .unwrap();
    let rt = SessionRuntime::builder_with_home(home.clone())
        .with_host_requests(broker)
        .build();
    let router: Router<()> = routes(rt, Some(tmp.path().to_owned()));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!(
        "http://{}/api/v2/workspaces/comparisons",
        listener.local_addr().unwrap()
    );
    let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
    let client = reqwest::Client::builder()
        .no_proxy()
        .timeout(Duration::from_secs(5))
        .build()
        .unwrap();
    let (cap_code, cap) = call(&client, &url, json!({"operation":"capabilities","profile":"default","runtimeId":"desktop-spoof","comparisonId":"not-a-record"})).await;
    assert_eq!(cap_code, 200, "{cap}");
    assert_eq!(cap["comparison"]["parallelDispatchSupported"], false);
    assert!(!home.join("workspace-comparisons-v1").exists());
    let p = json!({"operation":"prepare","profile":"default","runtimeId":"desktop-spoof","comparisonId":"blocked","project":"/fixture",
        "repositoryId":"a".repeat(64),"baseSha":"b".repeat(40),"task":"fix","checks":[{"label":"unit","argv":["true"],"timeoutSeconds":1}],"dispatchMode":"parallel"});
    let (c, r) = call(&client, &url, p).await;
    assert_eq!(c, 501, "{r}");
    assert!(!home.join("workspace-comparisons-v1").exists());
    let unknown = Service {
        runtime: SessionRuntime::builder_with_home(home.clone()).build(),
        root: None,
        home: Some(home),
        gate: Arc::new(Mutex::new(())),
    };
    assert!(!unknown.parallel_allowed());
    server.abort();
}
