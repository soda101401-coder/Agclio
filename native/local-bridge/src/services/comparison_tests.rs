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
