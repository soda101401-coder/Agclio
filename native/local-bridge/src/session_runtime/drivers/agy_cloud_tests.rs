// Native cloud inventory and session routing fixtures, included by agy_tests.rs.
#[tokio::test]
async fn cloud_history_is_a_separate_native_feed_and_preserves_project_and_plan_model() {
    let state = MockHubState {
        cloud_summaries: Some(json!({"updates":{
            "cloud-known":{"summary":"Cloud work","stepCount":1,"trajectoryMetadata":{"projectId":"project-1","environmentId":"environment-1","workspaceUris":["file:///remote/repo"]}},
            "cloud-unknown":{"summary":"Unassigned cloud","stepCount":1}
        }})),
        recovery_steps: Some(vec![json!({
            "type":"CORTEX_STEP_TYPE_USER_INPUT","status":"CORTEX_STEP_STATUS_DONE",
            "userInput":{"items":[{"text":"Cloud earlier"}],"userConfig":{"plannerConfig":{"planModel":"MODEL_CLOUD_FIXTURE"}}}
        })]),
        ..Default::default()
    };
    let (target, server) = spawn_mock_hub(state.clone()).await;
    let store = SessionStore::new();
    let driver = AgyDriver::with_resolver(store.clone(), Arc::new(StaticResolver { target: target.clone() }));
    let ctx = DriverContext { profile:"work".to_owned(), ..Default::default() };
    let rows = driver.list_sessions(&ctx).await.unwrap();
    let local = rows.iter().find(|row|row.key.conversation_id=="cas-1").unwrap();
    assert_eq!(local.cwd.as_deref(), Some("/opt/repo"));
    assert_eq!(local.native_ext["cloud"], false);
    let cloud = rows.iter().find(|row|row.key.conversation_id=="cloud-known").unwrap();
    assert!(cloud.cwd.is_none());
    assert_eq!(cloud.native_ext["cloud"],true);
    assert_eq!(cloud.native_ext["cloudProjectId"],"project-1");
    assert_eq!(cloud.native_ext["cloudEnvironmentId"],"environment-1");
    assert_eq!(cloud.native_ext["cloudAccount"].as_str().unwrap().len(),64);
    let unknown = rows.iter().find(|row|row.key.conversation_id=="cloud-unknown").unwrap();
    assert_eq!(unknown.native_ext["cloud"],true);
    assert!(unknown.native_ext["cloudProjectId"].is_null());
    let resumed = driver.resume_session(&ctx,&cloud.key,json!({"attachStream":false})).await.unwrap();
    assert_eq!(resumed.native_ext["cloudProjectId"],"project-1");
    assert_eq!(resumed.native_ext["planModel"],"MODEL_CLOUD_FIXTURE");
    assert!(resumed.canonical_meta.cwd.is_none());
    // A new adapter instance must recover the accepted cloud identity and model from the snapshot.
    let restarted = AgyDriver::with_resolver(store, Arc::new(StaticResolver { target:target.clone() }));
    restarted.send_turn(&ctx,&cloud.key,json!("Continue"),Vec::new(),json!({"cloud":false,"attachStream":false}),None).await.unwrap();
    // A prior release could persist cloud=true without a native account identity.
    let legacy_store=SessionStore::new();
    let mut legacy=resumed.clone();
    legacy.native_ext.as_object_mut().unwrap().remove("cloudAccount");
    legacy_store.replace_snapshot(legacy);
    let legacy_driver=AgyDriver::with_resolver(legacy_store.clone(),Arc::new(StaticResolver { target }));
    legacy_driver.send_turn(&ctx,&cloud.key,json!("Legacy cloud"),Vec::new(),json!({"attachStream":false}),None).await.unwrap();
    assert_eq!(legacy_store.snapshot(&cloud.key).unwrap().native_ext["cloudAccount"].as_str().unwrap().len(),64);
    let calls = state.calls.lock().unwrap();
    assert!(calls.iter().any(|(method, body)| method=="JetboxSubscribeToSummaries" && body==&json!({})));
    assert!(calls.iter().any(|(method, body)| method=="JetboxSubscribeToSummaries" && body["backend"]=="BACKEND_TYPE_REMOTE_AICODE"));
    let sent = calls.iter().find(|(method,_)| method=="SendUserCascadeMessage").unwrap();
    assert_eq!(sent.1["cascadeConfig"]["plannerConfig"]["planModel"],"MODEL_CLOUD_FIXTURE");
    assert_eq!(sent.1["cascadeId"],"cloud-known");
    server.abort();
}

#[tokio::test]
async fn cloud_history_failure_retains_local_rows_and_missing_project_never_starts_local() {
    let state = MockHubState { cloud_summaries: Some(Value::Null), ..Default::default() };
    let (target, server) = spawn_mock_hub(state.clone()).await;
    let driver = AgyDriver::with_resolver(SessionStore::new(), Arc::new(StaticResolver { target }));
    let ctx = DriverContext { profile:"work".to_owned(), ..Default::default() };
    let rows = driver.list_sessions(&ctx).await.unwrap();
    assert_eq!(rows.len(),1);
    assert_eq!(rows[0].key.conversation_id,"cas-1");
    let err = driver.create_session(&ctx,json!({"cloud":true,"cwd":"/must-not-run-local"})).await.unwrap_err();
    assert_eq!(err.status,StatusCode::BAD_REQUEST);
    assert!(!state.calls.lock().unwrap().iter().any(|(method,_)|method=="StartCascade"));
    server.abort();
}

#[test]
fn native_cloud_start_never_sends_local_workspace() {
    let (_, body) = build_start_cascade_request(&json!({"cloudProjectId":"project","environmentId":"environment","cwd":"/local","workspaceUris":["file:///other"],"model":"MODEL_FIXTURE"}));
    assert_eq!(body["backend"],"BACKEND_TYPE_REMOTE_AICODE");
    assert_eq!(body["projectEnvConfig"],json!({"projectId":"project","environmentId":"environment"}));
    assert!(body["workspaceUris"].is_null() && body["overrideWorkspaceUris"].is_null());
}

#[tokio::test]
async fn failed_local_history_does_not_hide_native_cloud_and_double_failure_reports_error() {
    let ctx=DriverContext { profile:"work".to_owned(), ..Default::default() };
    for cloud_success in [true,false] {
        let rows = if cloud_success { json!({"updates":{"cloud-only":{"summary":"Cloud","stepCount":1}}}) } else { Value::Null };
        let state=MockHubState {local_summary_error:true,cloud_summaries:Some(rows),..Default::default()};
        let (target,server)=spawn_mock_hub(state).await;
        let driver=AgyDriver::with_resolver(SessionStore::new(),Arc::new(StaticResolver {target}));
        let listed=driver.list_sessions(&ctx).await;
        if cloud_success {
            let listed=listed.unwrap();
            assert_eq!(listed.len(),1);
            assert_eq!(listed[0].key.conversation_id,"cloud-only");
            assert_eq!(listed[0].native_ext["cloud"],true);
        } else { assert!(listed.is_err()); }
        server.abort();
    }
}
