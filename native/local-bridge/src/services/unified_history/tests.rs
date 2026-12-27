use super::*;

#[test]
fn cold_import_does_not_replace_a_native_mirror() {
    let tmp = tempfile::tempdir().unwrap();
    let mut headers = HeaderMap::new();
    headers.insert(ENV_HEADER, "shared:default".parse().unwrap());
    let root = resolve_conversations_root(tmp.path(), &headers).unwrap();
    let message = UnifiedMessage {
        id: "native".into(), role: "user".into(), content: "native truth".into(),
        agent: "codex".into(), model: "".into(), created_at: 1,
    };
    sync_thread_snapshot(tmp.path(), "default", ProviderId::Codex, "chat".into(), "native".into(), "codex".into(),
        "".into(), 10, vec![message], false).unwrap();
    let import: UpsertRequest = serde_json::from_value(json!({
        "id": "chat", "provider":"codex", "only_if_missing": true, "title": "stale UI",
        "updated_at": 100, "primary_agent": "claude",
        "messages": [{"id":"old", "role":"assistant", "content":"stale UI"}],
    })).unwrap();
    let summary = upsert_thread_in_root(&root, import, false).unwrap();
    assert_eq!(summary.title, "native");
    assert_eq!(summary.updated_at, 10);
    let stored=select_thread(&root,"chat",Some(ProviderId::Codex)).unwrap();
    assert_eq!(stored.messages[0].content, "native truth");
    assert_eq!(stored.primary_agent, "codex");
    let fresh: UpsertRequest = serde_json::from_value(json!({
        "id": "cold", "only_if_missing": true, "title": "old imported row",
        "messages": [{"id":"old", "role":"user", "content":"cold history"}],
    })).unwrap();
    assert_eq!(upsert_thread_in_root(&root, fresh, false).unwrap().message_count, 1);
}

#[test]
fn upserts_merges_engine_bindings_and_builds_cross_engine_handoff() {
    let tmp = tempfile::tempdir().unwrap();
    let mut headers = HeaderMap::new();
    headers.insert(ENV_HEADER, "shared:default".parse().unwrap());
    let root = resolve_conversations_root(tmp.path(), &headers).unwrap();

    let summary = upsert_thread_in_root(
        &root,
        UpsertRequest {
            id: "chat-1".into(),
            provider:None,
            only_if_missing: false,
            title: "Refactor memory layer".into(),
            primary_agent: "claude".into(),
            workspace_uri: "/projects/Agclio".into(),
            created_at: 100,
            updated_at: 200,
            engine_bindings: BTreeMap::from([("claude".into(), "claude-sess-1".into())]),
            messages: vec![
                UnifiedMessage {
                    id: "m1".into(),
                    role: "user".into(),
                    content: "Let's decouple memory storage from Linux rootfs.".into(),
                    agent: "claude".into(),
                    model: "claude-sonnet".into(),
                    created_at: 100,
                },
                UnifiedMessage {
                    id: "m2".into(),
                    role: "assistant".into(),
                    content: "Done: moved to agent-data/profiles/default/memory.".into(),
                    agent: "claude".into(),
                    model: "claude-sonnet".into(),
                    created_at: 200,
                },
            ],
        },
        false,
    )
    .unwrap();
    assert_eq!(summary.message_count, 2);
    assert_eq!(summary.engines, vec!["claude"]);

    // Second upsert from Codex preserves Claude's binding while adding Codex's binding
    let updated = upsert_thread_in_root(
        &root,
        UpsertRequest {
            id: "chat-1".into(),
            provider:None,
            only_if_missing: false,
            title: "".into(),
            primary_agent: "codex".into(),
            workspace_uri: "".into(),
            created_at: 0,
            updated_at: 300,
            engine_bindings: BTreeMap::from([("codex".into(), "codex-thread-9".into())]),
            messages: vec![],
        },
        false,
    )
    .unwrap();
    assert_eq!(updated.engines, vec!["claude", "codex"]);

    let loaded = read_thread_file(&root, "chat-1").unwrap().unwrap();
    assert_eq!(loaded.engine_bindings.get("claude").map(String::as_str), Some("claude-sess-1"));
    assert_eq!(loaded.engine_bindings.get("codex").map(String::as_str), Some("codex-thread-9"));

    let handoff = build_handoff_context(
        &loaded,
        &HandoffRequest {
            id: "chat-1".into(),
            provider:None,
            target_agent: "opencode".into(),
            mode: "continue".into(),
            max_messages: Some(10),
            max_chars: Some(4000),
        },
    );
    assert!(handoff.contains("cross-engine conversation handoff"));
    assert!(handoff.contains("Refactor memory layer"));
    assert!(handoff.contains("decouple memory storage"));

    let reference = build_handoff_context(
        &loaded,
        &HandoffRequest {
            id: "chat-1".into(),
            provider:None,
            target_agent: "".into(),
            mode: "reference".into(),
            max_messages: Some(10),
            max_chars: Some(4000),
        },
    );
    assert!(reference.contains("Referenced Agclio conversation"));
}

#[test]
fn native_history_identity_does_not_merge_same_ids_and_keeps_legacy_product_group() {
    let home=tempfile::tempdir().unwrap(); let remote=tempfile::tempdir().unwrap();
    let root=home.path().join("agent-data/profiles/default/conversations");fs::create_dir_all(root.join("threads")).unwrap();
    let old:UpsertRequest=serde_json::from_value(json!({"id":"same","title":"product","primary_agent":"claude","engine_bindings":{"claude":"c","codex":"x"},"messages":[{"id":"old","role":"user","content":"independent product context"}]})).unwrap();
    upsert_thread_in_root(&root,old,false).unwrap();
    for (path,profile,provider,text) in [(home.path(),"default",ProviderId::Codex,"codex"),(home.path(),"default",ProviderId::Claude,"claude"),(home.path(),"other",ProviderId::Codex,"other"),(remote.path(),"default",ProviderId::Codex,"remote")]{
        sync_thread_snapshot(path,profile,provider,"same".into(),text.into(),provider.as_str().into(),String::new(),10,vec![UnifiedMessage{id:"m".into(),role:"user".into(),content:text.into(),agent:provider.as_str().into(),model:String::new(),created_at:1}],false).unwrap();
    }
    let codex=select_thread(&root,"same",Some(ProviderId::Codex)).unwrap();
    let claude=select_thread(&root,"same",Some(ProviderId::Claude)).unwrap();
    assert_ne!(codex.id,claude.id);assert_eq!(codex.messages[0].content,"codex");assert_eq!(claude.messages[0].content,"claude");
    assert_eq!(select_thread(&root,"same",None).unwrap().messages[0].content,"independent product context");
    assert_eq!(select_thread(&home.path().join("agent-data/profiles/other/conversations"),"same",Some(ProviderId::Codex)).unwrap().messages[0].content,"other");
    assert_eq!(select_thread(&remote.path().join("agent-data/profiles/default/conversations"),"same",Some(ProviderId::Codex)).unwrap().messages[0].content,"remote");
    delete_thread_by_id(home.path(),"default",ProviderId::Codex,"same").unwrap();
    assert!(select_thread(&root,"same",Some(ProviderId::Codex)).is_err());
    assert_eq!(select_thread(&root,"same",Some(ProviderId::Claude)).unwrap().messages[0].content,"claude");
    let old:UpsertRequest=serde_json::from_value(json!({"id":"migration","primary_agent":"codex","engine_bindings":{"codex":"migration"},"title":"old native"})).unwrap();
    upsert_thread_in_root(&root,old,false).unwrap(); let path=root.join("threads").join(thread_file_key("migration").unwrap());let original=fs::read(&path).unwrap();
    for _ in 0..2{sync_thread_snapshot(home.path(),"default",ProviderId::Codex,"migration".into(),String::new(),"codex".into(),String::new(),20,vec![],false).unwrap();}
    assert_eq!(fs::read(&path).unwrap(),original);assert_eq!(select_thread(&root,"migration",Some(ProviderId::Codex)).unwrap().title,"old native");
    let stale:UpsertRequest=serde_json::from_value(json!({"id":"migration","title":"stale ambiguous writer"})).unwrap();
    assert!(upsert_thread_in_root(&root,stale,false).is_err());
    assert_eq!(fs::read(&path).unwrap(),original);
    assert_eq!(read_index(&root).unwrap().threads.iter().filter(|t|t.id=="migration").count(),0);
}

#[test]
fn rejects_invalid_profile_and_empty_id() {
    let tmp = tempfile::tempdir().unwrap();
    let mut headers = HeaderMap::new();
    headers.insert(ENV_HEADER, "shared:../escape".parse().unwrap());
    assert!(resolve_conversations_root(tmp.path(), &headers).is_err());
    assert!(thread_file_key("   ").is_err());
}

#[test]
fn native_authoritative_empty_clears_only_exact_acp_history() {
    let home=tempfile::tempdir().unwrap();
    let root=home.path().join("agent-data/profiles/default/conversations");
    let message=UnifiedMessage{id:"m".into(),role:"assistant".into(),content:"old turn".into(),agent:"gemini".into(),model:String::new(),created_at:1};
    sync_thread_snapshot(home.path(),"default",ProviderId::Acp,"same".into(),"ACP".into(),"acp:gemini".into(),String::new(),10,vec![message.clone()],false).unwrap();
    sync_thread_snapshot(home.path(),"default",ProviderId::Codex,"same".into(),"Codex".into(),"codex".into(),String::new(),10,vec![message],false).unwrap();
    sync_thread_snapshot(home.path(),"default",ProviderId::Acp,"same".into(),String::new(),"acp:gemini".into(),String::new(),20,vec![],true).unwrap();
    assert!(select_thread(&root,"same",Some(ProviderId::Acp)).unwrap().messages.is_empty());
    assert_eq!(select_thread(&root,"same",Some(ProviderId::Codex)).unwrap().messages.len(),1);
}

#[tokio::test]
async fn runtime_history_http_never_crosses_provider_or_profile() {
    use crate::session_runtime::{sync::SessionSync, types::{ProviderId, SessionKey, SessionSnapshot}};
    let home=tempfile::tempdir().unwrap();
    let sync=SessionSync::new(home.path().to_owned());
    for (profile, provider, text, tokens) in [("default",ProviderId::Codex,"codex only",11), ("default",ProviderId::Claude,"claude only",22), ("other",ProviderId::Codex,"other only",33)] {
        let mut snap=SessionSnapshot::empty(SessionKey::validated(profile,provider,"same-id").unwrap());
        snap.messages=serde_json::from_value(json!([{"id":"msg","role":"user","text":text,"updatedAtMs":1}])).unwrap();
        snap.updated_at_ms=1; snap.usage.input_tokens=tokens; snap.usage.total_tokens=tokens;
        sync.sync_snapshot(&snap,false);
    }
    let ws=super::super::ws_hub::WsHub::new();
    let app:axum::Router=routes::<()>(SharedStoreState {home_dir:home.path().to_owned(),memory_namespace:None},
        crate::session_runtime::store::SessionStore::new())
        .merge(super::super::conversation_catalog::routes(home.path().to_owned(),ws.clone()))
        .merge(super::super::usage_ledger::routes(home.path().to_owned(),ws));
    let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base=format!("http://{}",listener.local_addr().unwrap());
    let server=tokio::spawn(async move {axum::serve(listener,app).await.unwrap();});
    let client=reqwest::Client::new();
    for (profile,provider,expected,tokens) in [("default","codex","codex only",11u64), ("default","claude","claude only",22u64), ("other","codex","other only",33u64)] {
        let history:Value=client.get(format!("{base}/api/conversations/get?id=same-id&provider={provider}")).header(ENV_HEADER,profile).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
        assert_eq!(history["thread"]["messages"][0]["content"],expected);
        let receipt:Value=client.post(format!("{base}/api/conversations/handoff")).header(ENV_HEADER,profile).json(&json!({"id":"same-id","provider":provider,"mode":"continue"})).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
        assert!(receipt["context"].as_str().unwrap().contains(expected));
        let usage:Value=client.get(format!("{base}/api/usage/get?conversationId=same-id&provider={provider}")).header(ENV_HEADER,profile).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
        assert_eq!(usage["summary"]["totalInputTokens"],tokens);
    }
    let ambiguous=client.get(format!("{base}/api/conversations/get?id=same-id")).send().await.unwrap();
    assert!(!ambiguous.status().is_success());
    let catalog:Value=client.get(format!("{base}/api/catalog/conversations")).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
    assert_eq!(catalog["snapshot"]["rows"].as_array().unwrap().len(),2);
    server.abort();
}
