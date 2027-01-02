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
    upsert_thread_in_root(&root,old,false).unwrap();
    for _ in 0..2{sync_thread_snapshot(home.path(),"default",ProviderId::Codex,"migration".into(),String::new(),"codex".into(),String::new(),20,vec![],false).unwrap();}
    assert_eq!(select_thread(&root,"migration",Some(ProviderId::Codex)).unwrap().title,"old native");
    let stale:UpsertRequest=serde_json::from_value(json!({"id":"migration","title":"stale ambiguous writer"})).unwrap();
    assert!(upsert_thread_in_root(&root,stale,false).is_err());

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

#[test]
fn legacy_sqlite_import_is_single_transaction_and_never_resurrects_deleted_history() {
    let home=tempfile::tempdir().unwrap();
    let root=conversations_root(home.path(),"default");
    fs::create_dir_all(root.join("threads")).unwrap();
    let thread:UnifiedThread=serde_json::from_value(json!({"id":"legacy","title":"legacy","primary_agent":"codex","messages":[{"id":"m","role":"user","content":"消息"}]})).unwrap();
    write_json_atomic(&root.join("threads").join(thread_file_key("legacy").unwrap()),&thread).unwrap();
    write_json_atomic(&root.join("index.json"),&ThreadIndex{threads:vec![summarize_thread(&thread)]}).unwrap();
    assert_eq!(read_index(&root).unwrap().threads.len(),1);
    assert_eq!(read_thread_file(&root,"legacy").unwrap(),Some(thread));
    delete_selected_thread(&root,"legacy",None).unwrap();
    assert!(root.join("index.json").exists());
    assert!(read_index(&root).unwrap().threads.is_empty());
    assert!(read_thread_file(&root,"legacy").unwrap().is_none());
}

#[test]
fn history_message_writes_are_incremental_and_legacy_import_is_atomic() {
    let home=tempfile::tempdir().unwrap();
    let root=conversations_root(home.path(),"default");
    fs::create_dir_all(root.join("threads")).unwrap();
    let first:UnifiedThread=serde_json::from_value(json!({"id":"one","title":"one","primary_agent":"codex","messages":[{"id":"m1","role":"user","content":"hello"},{"id":"m2","role":"assistant","content":"world"}]})).unwrap();
    write_json_atomic(&root.join("threads").join(thread_file_key("one").unwrap()),&first).unwrap();
    let mut second=first.clone(); second.id="two".into();
    let second_path=root.join("threads").join(thread_file_key("two").unwrap());
    fs::write(&second_path,b"broken").unwrap();
    write_json_atomic(&root.join("index.json"),&ThreadIndex{threads:vec![summarize_thread(&first),summarize_thread(&second)]}).unwrap();
    assert!(read_index(&root).is_err());
    let db=rusqlite::Connection::open(root.parent().unwrap().join("app.sqlite3")).unwrap();
    assert_eq!(db.query_row("SELECT COUNT(*) FROM sqlite_master WHERE name='history_threads'",[],|r|r.get::<_,i64>(0)).unwrap(),0);
    write_json_atomic(&second_path,&second).unwrap();
    assert_eq!(read_index(&root).unwrap().threads.len(),2);
    db.execute_batch("CREATE TABLE writes(n INTEGER); INSERT INTO writes VALUES(0);
        CREATE TRIGGER history_message_changed AFTER UPDATE ON history_messages BEGIN UPDATE writes SET n=n+1; END;").unwrap();
    let mut messages=first.messages.clone(); messages[1].content="changed".into();
    let req:UpsertRequest=serde_json::from_value(json!({"id":"one","messages":messages})).unwrap();
    upsert_thread_in_root(&root,req,false).unwrap();
    assert_eq!(db.query_row("SELECT n FROM writes",[],|r|r.get::<_,i64>(0)).unwrap(),1);
    assert_eq!(read_thread_file(&root,"one").unwrap().unwrap().messages[1].content,"changed");
}

#[test]
fn legacy_native_orphan_remains_provider_addressable_without_becoming_visible() {
    for with_index in [false,true] {
        let home=tempfile::tempdir().unwrap();
        let root=conversations_root(home.path(),"default");
        fs::create_dir_all(root.join("threads")).unwrap();
        let key=SessionKey::validated("default",ProviderId::Codex,"orphan").unwrap();
        let native:UnifiedThread=serde_json::from_value(json!({
            "id":native_product_id(&key),"native_key":key,"title":"orphan","primary_agent":"codex",
            "messages":[{"id":"m","role":"assistant","content":"preserve verified native orphan"}]})).unwrap();
        write_json_atomic(&root.join("threads").join(thread_file_key(&native.id).unwrap()),&native).unwrap();
        let wrong=SessionKey::validated("other",ProviderId::Codex,"wrong").unwrap();
        let mut foreign=native.clone();foreign.id=native_product_id(&wrong);foreign.native_key=Some(wrong);
        write_json_atomic(&root.join("threads").join(thread_file_key(&foreign.id).unwrap()),&foreign).unwrap();
        let mut misplaced=native.clone();misplaced.id=native_product_id(&SessionKey::validated("default",ProviderId::Codex,"misplaced").unwrap());
        write_json_atomic(&root.join("threads").join(thread_file_key(&misplaced.id).unwrap()),&misplaced).unwrap();
        if with_index {
            let row:UnifiedThread=serde_json::from_value(json!({"id":"row","title":"visible","primary_agent":"codex"})).unwrap();
            write_json_atomic(&root.join("threads").join(thread_file_key(&row.id).unwrap()),&row).unwrap();
            write_json_atomic(&root.join("index.json"),&ThreadIndex{threads:vec![summarize_thread(&row)]}).unwrap();
        }
        assert_eq!(select_thread(&root,"orphan",Some(ProviderId::Codex)).unwrap(),native);
        assert!(select_thread(&root,"orphan",None).is_err());
        assert!(select_thread(&root,&native.id,None).is_err());
        assert!(read_thread_file(&root,&foreign.id).unwrap().is_none());
        assert!(read_thread_file(&root,&misplaced.id).unwrap().is_none());
        assert_eq!(read_index(&root).unwrap().threads.len(),if with_index {1}else{0});
        delete_selected_thread(&root,"orphan",Some(ProviderId::Codex)).unwrap();
        assert!(select_thread(&root,"orphan",Some(ProviderId::Codex)).is_err());
        assert!(!root.join("threads").join(thread_file_key(&native.id).unwrap()).exists());
    }
}

#[test]
fn identity_lookup_preserves_order_and_ambiguity_without_listing_orphans() {
    let home=tempfile::tempdir().unwrap();
    let root=conversations_root(home.path(),"default");
    fs::create_dir_all(root.join("threads")).unwrap();
    let product:UpsertRequest=serde_json::from_value(json!({"id":"same","title":"independent product","primary_agent":"codex","engine_bindings":{"codex":"one","claude":"two"},"updated_at":10})).unwrap();
    upsert_thread_in_root(&root,product,false).unwrap();
    for provider in [ProviderId::Codex,ProviderId::Claude] {
        sync_thread_snapshot(home.path(),"default",provider,"same".into(),"native".into(),provider.as_str().into(),String::new(),20,vec![],false).unwrap();
    }
    let expected=read_index(&root).unwrap().threads;
    let actual=db::identity_index(&root,"same").unwrap().threads;
    assert_eq!(actual,expected);
    assert_eq!(actual.len(),3);
    assert_eq!(select_thread(&root,"same",None).unwrap().title,"independent product");
    for provider in [ProviderId::Codex,ProviderId::Claude] {
        assert_eq!(select_thread(&root,"same",Some(provider)).unwrap().native_key.unwrap().provider,provider);
    }
}

#[test]
fn cold_legacy_catalog_reads_binding_metadata_without_deserializing_body() {
    let home=tempfile::tempdir().unwrap();
    let root=conversations_root(home.path(),"default");
    let mut owned:UnifiedThread=serde_json::from_value(json!({
        "id":"bound-legacy","title":"visible metadata","primary_agent":"codex",
        "engine_bindings":{"codex":"bound-legacy"},"updated_at":20
    })).unwrap();
    owned.messages=(0..1000).map(|i|UnifiedMessage{id:format!("m{i}"),role:"user".into(),content:"正文".repeat(512),
        agent:"codex".into(),model:String::new(),created_at:i}).collect();
    db::upsert(&root,&summarize_thread(&owned),&owned,None).unwrap();
    let mut group=owned.clone();group.id="multi".into();
    group.engine_bindings.insert("claude".into(),"second".into());
    group.engine_bindings.insert("codex".into(),"multi".into());
    group.messages.clear();
    db::upsert(&root,&summarize_thread(&group),&group,None).unwrap();
    let full=read_thread_file(&root,&owned.id).unwrap().unwrap();
    assert_eq!(full,owned);
    let metadata=db::existing_thread_metadata(&root,&owned.id).unwrap().unwrap();
    assert!(metadata.messages.is_empty());
    assert_eq!(metadata.engine_bindings,owned.engine_bindings);

    let mut conn=rusqlite::Connection::open(root.parent().unwrap().join("app.sqlite3")).unwrap();
    let tx=conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate).unwrap();
    // A catalog read may happen inside its own write transaction. Metadata
    // still identifies the exact old owner; an unrelated damaged body must
    // not force a transcript read, or erase that metadata from the directory.
    tx.execute("UPDATE history_messages SET payload='invalid' WHERE thread_id=?1 AND ordinal=0",[&owned.id]).unwrap();
    tx.commit().unwrap();
    assert!(read_thread_file(&root,&owned.id).is_err());
    let tx=conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate).unwrap();
    let rows=cold_catalog_rows(&root,"default").unwrap();
    assert_eq!(rows.len(),1);
    assert_eq!(rows[0].id,owned.id);
    assert_eq!(rows[0].provider,Some(ProviderId::Codex));
    assert_eq!(rows[0].title,owned.title);
    tx.commit().unwrap();
}

#[test]
fn filtered_recency_cursor_preserves_unicode_engine_workspace_ties_and_stops_at_limit() {
    let home=tempfile::tempdir().unwrap();
    let root=conversations_root(home.path(),"default");
    let initial:UnifiedThread=serde_json::from_value(json!({"id":"seed","title":"seed","primary_agent":"codex"})).unwrap();
    db::upsert(&root,&summarize_thread(&initial),&initial,None).unwrap();
    let mut conn=rusqlite::Connection::open(root.parent().unwrap().join("app.sqlite3")).unwrap();
    let tx=conn.transaction().unwrap();
    {
        let mut stmt=tx.prepare("INSERT INTO history_threads(id,native_id,updated_ms,modified_ms,summary,metadata,indexed)
            VALUES(?1,NULL,?2,?2,?3,NULL,1)").unwrap();
        for i in 0..10000i64 {
            let summary=UnifiedThreadSummary{
                id:format!("t{i:05}"),native_key:None,title:if i%5==0 {"İ中文".into()}else{"unrelated".into()},
                primary_agent:"Codex".into(),workspace_uri:if i%7==0 {"/Other".into()}else{"/工作区".into()},
                created_at:1,updated_at:i/2+1,message_count:10,preview:"prose".into(),engines:vec!["Claude".into()],
            };
            stmt.execute(rusqlite::params![summary.id,summary.updated_at,serde_json::to_string(&summary).unwrap()]).unwrap();
        }
    }
    tx.commit().unwrap();
    let query_plan=conn.query_row("EXPLAIN QUERY PLAN SELECT summary FROM history_threads WHERE indexed=1 ORDER BY updated_ms DESC,id",
        [],|r|r.get::<_,String>(3)).unwrap();
    assert!(query_plan.contains("history_recency"),"{query_plan}");
    let original=read_index(&root).unwrap().threads;
    let q="İ中文".to_lowercase();
    let expected:Vec<_>=original.iter().filter(|t|matches_thread_list(t,&q,"claude","/工作区")).take(100).cloned().collect();
    assert_eq!(expected.len(),100);
    let mut examined=0;
    let actual=db::recent_matching(&root,100,|t|{examined+=1;matches_thread_list(t,&q,"claude","/工作区")}).unwrap();
    assert_eq!(actual,expected);
    assert!(examined<1000,"only {examined} summaries needed, instead of {}",original.len());
    // A rare/absent search still scans the same metadata rather than losing
    // a late match or changing the Unicode comparison.
    let rare=db::recent_matching(&root,1,|t|matches_thread_list(t,"seed","","")).unwrap();
    assert_eq!(rare[0].id,"seed");
    let absent=db::recent_matching(&root,3,|t|matches_thread_list(t,"no such text","","")).unwrap();
    assert!(absent.is_empty());
    assert_eq!(db::recent_matching(&root,0,|_|panic!("zero limit must not read summary")).unwrap().len(),0);
    println!("filtered cursor examined {examined} / {} summaries for 100 Unicode+engine+workspace matches",original.len());
}


// Synthetic HTTP regression for the ordinary public reference picker only.
// The native provider reference API and intentional continue route must not
// acquire a new restriction merely because a conversation is archived.
async fn public_reference_fixture() -> (tempfile::TempDir, reqwest::Client, String, tokio::task::JoinHandle<()>) {
    use crate::session_runtime::{sync::SessionSync, types::{SessionKey, SessionSnapshot}};
    use crate::services::conversation_catalog::{self, ConversationMutation};
    let home = tempfile::tempdir().unwrap();
    let sync = SessionSync::new(home.path().to_owned());
    let store = SessionStore::new();
    for (id, ext) in [
        ("fixture-public", json!({})),
        ("fixture-archived", json!({"archived":true})),
        ("fixture-hidden", json!({"hideFromConversationList":true})),
        ("fixture-private", json!({})),
        ("fixture-deleted", json!({})),
    ] {
        let mut snapshot = SessionSnapshot::empty(SessionKey::validated("default", ProviderId::Codex, id).unwrap());
        snapshot.messages = serde_json::from_value(json!([
            {"id":"message","role":"user","text":format!("synthetic {id}"),"updatedAtMs":1}
        ])).unwrap();
        // Exercise the same catalog + SQLite mirror writer as native sessions.
        sync.sync_snapshot(&snapshot, false);
        snapshot.native_ext = ext;
        sync.sync_snapshot(&snapshot, false);
        store.replace_snapshot(snapshot);
    }
    // The existing ordinary search regression uses exactly this synthetic
    // native-owner index format; no actual room or user's transcript is read.
    let dir = home.path().join(".antigem_bridge/team-control/dot");
    fs::create_dir_all(&dir).unwrap();
    fs::write(dir.join("threads_index.json"),
        r#"{"threads":[{"id":"fixture-room","boundBackendConversationIds":["fixture-private"]}]}"#).unwrap();
    conversation_catalog::sync_mutate_row(home.path(), "default", ProviderId::Codex,
        "fixture-deleted".into(), ConversationMutation::Delete).unwrap();
    let root = conversations_root(home.path(), "default");
    // The case must genuinely contain a stale history mirror after deletion.
    assert!(select_thread(&root, "fixture-deleted", Some(ProviderId::Codex)).is_ok());
    let app: axum::Router = routes::<()>(SharedStoreState {
        home_dir: home.path().to_owned(), memory_namespace: None,
    }, store);
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap(); });
    (home, reqwest::Client::new(), base, server)
}

#[tokio::test]
async fn public_reference_picker_preserves_public_archived_and_explicit_continue() {
    let (_home, client, base, server) = public_reference_fixture().await;
    let receipt: Value = client.get(format!("{base}/api/conversations/references"))
        .header(ENV_HEADER, "default").send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
    let rows = receipt["threads"].as_array().unwrap();
    for id in ["fixture-public", "fixture-archived"] {
        assert!(rows.iter().any(|row| row["native_key"]["conversationId"] == id
            || row["native_key"]["conversation_id"] == id),
            "ordinary picker lost an eligible source: {id}");
        for mode in ["reference", "continue"] {
            let result: Value = client.post(format!("{base}/api/conversations/handoff"))
                .header(ENV_HEADER, "default")
                .json(&json!({"id":id,"provider":"codex","mode":mode}))
                .send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
            assert_eq!(result["native_id"], id);
            assert_eq!(result["native_provider"], "codex");
            assert!(result["context"].as_str().unwrap().contains(&format!("synthetic {id}")));
        }
    }
    server.abort();
}

#[tokio::test]
async fn public_reference_picker_and_reference_response_match_existing_search_visibility() {
    let (_home, client, base, server) = public_reference_fixture().await;
    let excluded = ["fixture-hidden", "fixture-private", "fixture-deleted"];
    let candidates = excluded.iter().map(|id| json!({
        "profile":"default","provider":"codex","conversationId":id
    })).collect::<Vec<_>>();
    let search: Value = client.post(format!("{base}/api/conversations/search"))
        .header(ENV_HEADER, "default").json(&json!({"query":"synthetic","candidates":candidates}))
        .send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
    let results = search["results"].as_array().unwrap();
    assert_eq!(results.len(), excluded.len());
    assert!(results.iter().all(|row| row["available"] == false && row["hit"].is_null()),
        "fixture must first satisfy the EXISTING ordinary-search privacy contract");
    let picker: Value = client.get(format!("{base}/api/conversations/references"))
        .header(ENV_HEADER, "default").send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
    let rows = picker["threads"].as_array().unwrap();
    // Collect independent violations before asserting so CI can distinguish
    // overview exposure from a direct reference returning an excluded body.
    let mut violations = Vec::new();
    for id in excluded {
        if rows.iter().any(|row| row["native_key"]["conversationId"] == id
            || row["native_key"]["conversation_id"] == id) {
            violations.push(format!("ordinary picker included excluded synthetic row {id}"));
        }
        let response = client.post(format!("{base}/api/conversations/handoff"))
            .header(ENV_HEADER, "default")
            .json(&json!({"id":id,"provider":"codex","mode":"reference"}))
            .send().await.unwrap();
        if response.status().is_success() {
            violations.push(format!("ordinary reference accepted excluded synthetic row {id}"));
        }
    }
    server.abort();
    assert!(violations.is_empty(), "{violations:?}");
}
