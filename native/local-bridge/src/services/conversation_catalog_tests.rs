use super::*;
use super::snapshot_store::sanitize_id;

fn row(id: &str, agent: &str, updated_at_ms: i64) -> ConversationCatalogRow {
    ConversationCatalogRow {
        id: id.to_owned(),
        provider:None,
        title: format!("Title {id}"),
        primary_agent: agent.to_owned(),
        acp_provider: None,
        workspace_uri: "file:///ws".to_owned(),
        organization_project_refs: Vec::new(),
        created_at_ms: updated_at_ms.saturating_sub(10),
        updated_at_ms,
        is_running: false,
        archived: false,
        pinned: false,
        preview: String::new(),
        engines: Vec::new(),
        local_optimistic: false,
        revision: 0,
        parent_conversation_id: None,
        subagent_role: None,
        hide_from_conversation_list: false,
    }
}

#[test]
fn native_list_seeds_metadata_without_pruning_other_rows_or_resurrecting_deleted() {
    let tmp = tempfile::tempdir().unwrap();
    let path = resolve_catalog_path(tmp.path(), "default").unwrap();
    let start = begin_session_list(tmp.path(), "default").unwrap();
    seed_session_rows(tmp.path(), "default", vec![row("a", "codex", 100), row("b", "claude", 200)], start, &Default::default()).unwrap();
    assert_eq!(read_snapshot(&path, "default").unwrap().rows.len(), 2);
    let start = begin_session_list(tmp.path(), "default").unwrap();
    let mut renamed = row("a", "codex", 300);
    renamed.title = "Native rename".into();
    seed_session_rows(tmp.path(), "default", vec![renamed], start, &Default::default()).unwrap();
    let snapshot = read_snapshot(&path, "default").unwrap();
    assert_eq!(snapshot.rows.len(), 2);
    assert_eq!(snapshot.rows[0].title, "Native rename");
    sync_mutate_row(tmp.path(), "default", ProviderId::Codex, "a".into(), ConversationMutation::Delete).unwrap();
    seed_session_rows(tmp.path(), "default", vec![row("a", "codex", 400)], start, &Default::default()).unwrap();
    let snapshot = read_snapshot(&path, "default").unwrap();
    assert_eq!(snapshot.rows.len(), 1);
    assert_eq!(snapshot.rows[0].id, "b");
    let separate = begin_session_list(tmp.path(), "other").unwrap();
    seed_session_rows(tmp.path(), "other", vec![row("a", "codex", 400)], separate, &Default::default()).unwrap();
    let other = resolve_catalog_path(tmp.path(), "other").unwrap();
    assert_eq!(read_snapshot(&other, "other").unwrap().rows[0].id, "a");
}

#[test]
fn manual_titles_are_not_cut_to_automatic_seed_limits() {
    let tmp = tempfile::tempdir().unwrap();
    let path = resolve_catalog_path(tmp.path(), "default").unwrap();
    let native = row("session", "codex", 100);
    sync_session_row(tmp.path(), "default", native).unwrap();
    let title = "Long manual title ".repeat(14);
    sync_mutate_row(tmp.path(), "default", ProviderId::Codex, "session".into(),
        ConversationMutation::Rename { title: title.clone() }).unwrap();
    assert_eq!(read_snapshot(&path, "default").unwrap().rows[0].title, title.trim());
}

#[test]
fn merges_and_deduplicates_rows_sorted_by_updated_at_and_running() {
    let tmp = tempfile::tempdir().unwrap();
    let path = resolve_catalog_path(tmp.path(), "default").unwrap();
    let mut r1 = row("c1", "codex", 100);
    r1.engines = vec!["codex".into()];
    let mut r1_dup = row("c1", "codex", 200);
    r1_dup.engines = vec!["claude".into()];
    let mut r2 = row("c2", "claude", 200);
    r2.is_running = true;

    let snap = upsert_in_path(
        &path,
        "default",
        UpsertCatalogRowsRequest {
            source: Some("native".into()),
            rows: vec![r1, r1_dup, r2],
            acknowledge_ids: vec![],
            updated_at_ms: Some(300),
        },
    )
    .unwrap();

    assert_eq!(snap.revision, 1);
    assert_eq!(snap.rows.len(), 2);
    assert_eq!(snap.rows[0].id, "c2");
    assert_eq!(snap.rows[1].id, "c1");
    assert!(snap.rows[1].engines.contains(&"codex".to_owned()));
    assert!(snap.rows[1].engines.contains(&"claude".to_owned()));
}

#[test]
fn promotes_local_optimistic_row_to_native_and_preserves_created_at() {
    let tmp = tempfile::tempdir().unwrap();
    let path = resolve_catalog_path(tmp.path(), "default").unwrap();

    let mut local = row("c1", "codex", 150);
    local.title = "Draft chat".into();
    local.created_at_ms = 100;
    local.local_optimistic = true;
    upsert_in_path(
        &path,
        "default",
        UpsertCatalogRowsRequest {
            source: Some("local".into()),
            rows: vec![local],
            acknowledge_ids: vec![],
            updated_at_ms: Some(150),
        },
    )
    .unwrap();

    let mut native = row("c1", "codex", 250);
    native.title = "New Chat".into();
    native.created_at_ms = 0;
    native.local_optimistic = false;
    let snap = upsert_in_path(
        &path,
        "default",
        UpsertCatalogRowsRequest {
            source: Some("native".into()),
            rows: vec![native],
            acknowledge_ids: vec!["c1".into()],
            updated_at_ms: Some(250),
        },
    )
    .unwrap();

    assert_eq!(snap.revision, 2);
    assert!(!snap.rows[0].local_optimistic);
    assert_eq!(snap.rows[0].created_at_ms, 100);
    assert_eq!(snap.rows[0].updated_at_ms, 250);
    assert_eq!(snap.rows[0].title, "Draft chat");
    assert_eq!(snap.rows[0].revision, 2);
}

#[test]
fn applies_rename_archive_set_running_and_delete_mutations() {
    let tmp = tempfile::tempdir().unwrap();
    let path = resolve_catalog_path(tmp.path(), "default").unwrap();
    upsert_in_path(
        &path,
        "default",
        UpsertCatalogRowsRequest {
            rows: vec![row("c1", "claude", 100)],
            ..Default::default()
        },
    )
    .unwrap();

    assert!(mutate_in_path(
        &path,
        "default",
        MutateConversationRowRequest {
            id: "c1".into(),
            provider:None,
            mutation: ConversationMutation::Rename { title: "   ".into() },
            updated_at_ms: Some(110),
        },
    )
    .is_err());

    let (s1, _, _) = mutate_in_path(
        &path,
        "default",
        MutateConversationRowRequest {
            id: "c1".into(),
            provider:None,
            mutation: ConversationMutation::Rename { title: "Renamed".into() },
            updated_at_ms: Some(120),
        },
    )
    .unwrap();
    assert_eq!(s1.rows[0].title, "Renamed");

    let (s2, _, _) = mutate_in_path(
        &path,
        "default",
        MutateConversationRowRequest {
            id: "c1".into(),
            provider:None,
            mutation: ConversationMutation::Archive { archived: true },
            updated_at_ms: Some(130),
        },
    )
    .unwrap();
    assert!(s2.rows[0].archived);
    assert_eq!(filter_snapshot(s2.clone(), None, None, false, None, 10).rows.len(), 0);
    assert_eq!(filter_snapshot(s2, None, None, true, None, 10).rows.len(), 1);

    let (s3, _, _) = mutate_in_path(
        &path,
        "default",
        MutateConversationRowRequest {
            id: "c1".into(),
            provider:None,
            mutation: ConversationMutation::SetRunning { is_running: true },
            updated_at_ms: Some(140),
        },
    )
    .unwrap();
    assert!(s3.rows[0].is_running);

    let (_, deleted1, _) = mutate_in_path(
        &path,
        "default",
        MutateConversationRowRequest {
            id: "c1".into(),
            provider:None,
            mutation: ConversationMutation::Delete,
            updated_at_ms: Some(150),
        },
    )
    .unwrap();
    let (_, deleted2, _) = mutate_in_path(
        &path,
        "default",
        MutateConversationRowRequest {
            id: "c1".into(),
            provider:None,
            mutation: ConversationMutation::Delete,
            updated_at_ms: Some(160),
        },
    )
    .unwrap();
    assert!(deleted1);
    assert!(!deleted2);
}

#[test]
fn native_catalog_same_id_stays_distinct_and_mutates_only_owner(){
    let tmp=tempfile::tempdir().unwrap();let path=resolve_catalog_path(tmp.path(),"default").unwrap();
    let mut a=row("same","codex",100);a.provider=Some(ProviderId::Codex);
    let mut b=row("same","claude",200);b.provider=Some(ProviderId::Claude);
    let snap=upsert_in_path(&path,"default",UpsertCatalogRowsRequest{rows:vec![a,b],..Default::default()}).unwrap();assert_eq!(snap.rows.len(),2);
    assert!(mutate_in_path(&path,"default",MutateConversationRowRequest{id:"same".into(),provider:None,mutation:ConversationMutation::Delete,updated_at_ms:None}).is_err());
    sync_mutate_row(tmp.path(),"default",ProviderId::Codex,"same".into(),ConversationMutation::Rename{title:"only Codex".into()}).unwrap();
    let snap=read_snapshot(&path,"default").unwrap();assert_eq!(snap.rows.iter().find(|r|r.provider==Some(ProviderId::Codex)).unwrap().title,"only Codex");assert_eq!(snap.rows.iter().find(|r|r.provider==Some(ProviderId::Claude)).unwrap().title,"Title same");
    sync_mutate_row(tmp.path(),"default",ProviderId::Codex,"same".into(),ConversationMutation::Delete).unwrap();assert_eq!(read_snapshot(&path,"default").unwrap().rows[0].provider,Some(ProviderId::Claude));
}

#[test]
fn filters_by_agent_workspace_archived_query_and_limit() {
    let mut r_claude = row("c1", "claude", 300);
    r_claude.title = "Rust migration".into();
    let mut r_acp = row("c2", "claude", 200);
    r_acp.acp_provider = Some("gemini".into());
    r_acp.subagent_role = Some("Code Auditor".into());
    let snap = ConversationCatalogSnapshot {
        profile: "default".into(),
        updated_at_ms: 300,
        revision: 1,
        rows: vec![r_claude, r_acp],
        tombstones:vec![],
    };

    let only_claude = filter_snapshot(snap.clone(), Some("claude"), None, false, None, 10);
    assert_eq!(only_claude.rows.len(), 1);
    assert_eq!(only_claude.rows[0].id, "c1");

    let only_gemini = filter_snapshot(snap.clone(), Some("gemini"), None, false, None, 10);
    assert_eq!(only_gemini.rows.len(), 1);
    assert_eq!(only_gemini.rows[0].id, "c2");

    let by_role = filter_snapshot(snap, None, None, false, Some("auditor"), 10);
    assert_eq!(by_role.rows.len(), 1);
    assert_eq!(by_role.rows[0].id, "c2");
}

#[test]
fn rejects_path_traversal_profiles_and_invalid_ids() {
    let mut headers = HeaderMap::new();
    headers.insert(super::super::storage::ENV_HEADER, "shared:../escape".parse().unwrap());
    assert!(resolve_profile(&headers).is_err());

    headers.insert(super::super::storage::ENV_HEADER, "../escape".parse().unwrap());
    assert!(resolve_profile(&headers).is_err());

    assert!(sanitize_id("   ").is_err());
    assert!(sanitize_id(&"a".repeat(257)).is_err());
}

#[test]
fn pin_mutation_persists_and_isolates_by_provider_and_profile() {
    let tmp = tempfile::tempdir().unwrap();
    let path_a = resolve_catalog_path(tmp.path(), "profile_a").unwrap();
    let path_b = resolve_catalog_path(tmp.path(), "profile_b").unwrap();

    upsert_in_path(
        &path_a,
        "profile_a",
        UpsertCatalogRowsRequest {
            source: Some("native".into()),
            rows: vec![row("shared-id", "codex", 100), row("shared-id", "claude", 100)],
            acknowledge_ids: vec![],
            updated_at_ms: Some(100),
        },
    )
    .unwrap();
    upsert_in_path(
        &path_b,
        "profile_b",
        UpsertCatalogRowsRequest {
            source: Some("native".into()),
            rows: vec![row("shared-id", "codex", 100)],
            acknowledge_ids: vec![],
            updated_at_ms: Some(100),
        },
    )
    .unwrap();

    // Pin only codex in profile_a
    sync_mutate_row(
        tmp.path(),
        "profile_a",
        ProviderId::Codex,
        "shared-id".into(),
        ConversationMutation::Pin { pinned: true },
    )
    .unwrap();

    let snap_a = read_snapshot(&path_a, "profile_a").unwrap();
    let codex_a = snap_a.rows.iter().find(|r| r.provider == Some(ProviderId::Codex)).unwrap();
    let claude_a = snap_a.rows.iter().find(|r| r.provider == Some(ProviderId::Claude)).unwrap();
    assert!(codex_a.pinned);
    assert!(!claude_a.pinned);

    // profile_b must remain untouched
    let snap_b = read_snapshot(&path_b, "profile_b").unwrap();
    assert!(!snap_b.rows[0].pinned);

    // Native upsert without pin flag must preserve catalog pin
    sync_session_row(tmp.path(), "profile_a", row("shared-id", "codex", 200)).unwrap();
    let snap_a2 = read_snapshot(&path_a, "profile_a").unwrap();
    assert!(snap_a2.rows.iter().find(|r| r.provider == Some(ProviderId::Codex)).unwrap().pinned);

    // Explicit unpin clears it
    sync_mutate_row(
        tmp.path(),
        "profile_a",
        ProviderId::Codex,
        "shared-id".into(),
        ConversationMutation::Pin { pinned: false },
    )
    .unwrap();
    let snap_a3 = read_snapshot(&path_a, "profile_a").unwrap();
    assert!(!snap_a3.rows.iter().find(|r| r.provider == Some(ProviderId::Codex)).unwrap().pinned);
}

#[test]
fn native_catalog_time_repairs_legacy_receipt_clock_but_not_newer_publication() {
    let tmp=tempfile::tempdir().unwrap();
    let path=resolve_catalog_path(tmp.path(),"default").unwrap();
    let mut old=row("session","codex",99999);
    old.created_at_ms=99998;
    sync_session_row(tmp.path(),"default",old).unwrap();
    let mut times=std::collections::HashMap::new();
    times.insert((ProviderId::Codex,"session".to_owned()),NativeDirectoryEvidence{created_at_ms:Some(100),updated_at_ms:Some(200),archived:None,cold_at_rest:false});
    let start=begin_session_list(tmp.path(),"default").unwrap();
    seed_session_rows(tmp.path(),"default",vec![row("session","codex",200)],start,&times).unwrap();
    let fixed=read_snapshot(&path,"default").unwrap();
    assert_eq!(fixed.rows[0].created_at_ms,100);
    assert_eq!(fixed.rows[0].updated_at_ms,200);
    let old_start=begin_session_list(tmp.path(),"default").unwrap();
    let mut running=row("session","codex",300);
    running.is_running=true;
    sync_session_row(tmp.path(),"default",running).unwrap();
    seed_session_rows(tmp.path(),"default",vec![row("session","codex",200)],old_start,&times).unwrap();
    assert_eq!(read_snapshot(&path,"default").unwrap().rows[0].updated_at_ms,300);
    let mut terminal=row("session","codex",200);
    terminal.is_running=false;
    sync_session_row(tmp.path(),"default",terminal).unwrap();
    assert!(!read_snapshot(&path,"default").unwrap().rows[0].is_running);
}

#[test]
fn absent_catalog_reads_existing_native_mirror_without_waking_or_resurrecting() {
    let tmp = tempfile::tempdir().unwrap();
    for (profile, provider, title) in [
        ("default",ProviderId::Codex,"codex history"),
        ("default",ProviderId::Claude,"claude history"),
        ("other",ProviderId::Codex,"other account"),
    ] {
        crate::services::unified_history::sync_thread_snapshot(
            tmp.path(),profile,provider,"same".into(),title.into(),provider.as_str().into(),
            "/workspace".into(),1700000000000,vec![],false).unwrap();
    }
    let path=resolve_catalog_path(tmp.path(),"default").unwrap();
    assert!(!path.exists());
    let cold=read_snapshot(&path,"default").unwrap();
    assert_eq!(cold.rows.len(),2);
    assert_eq!(cold.rows.iter().map(|r|r.id.as_str()).collect::<Vec<_>>(),vec!["same","same"]);
    assert!(cold.rows.iter().all(|r|!r.is_running && r.updated_at_ms==1700000000000 && r.title!="other account"));
    assert!(!path.exists()); // fallback is read-only
    let epoch=begin_session_list(tmp.path(),"default").unwrap();
    seed_session_rows(tmp.path(),"default",vec![row("new","codex",1700000001000)],epoch,&Default::default()).unwrap();
    assert_eq!(read_snapshot(&path,"default").unwrap().rows.len(),3);
    sync_mutate_row(tmp.path(),"default",ProviderId::Codex,"same".into(),ConversationMutation::Delete).unwrap();
    assert_eq!(read_snapshot(&path,"default").unwrap().rows.len(),2);
    assert!(!read_snapshot(&path,"default").unwrap().rows.iter().any(|r|r.id=="same" && r.provider==Some(ProviderId::Codex)));
}

#[test]
fn partial_catalog_reconciles_existing_index_and_persists_only_explicit_deletion() {
    let tmp=tempfile::tempdir().unwrap();
    let mut archived=row("archive","codex",200);archived.archived=true;
    sync_session_row(tmp.path(),"default",archived).unwrap(); // pre-existing partial catalog
    for (profile,provider,id) in [
        ("default",ProviderId::Codex,"missing"),
        ("default",ProviderId::Codex,"removed"),
        ("default",ProviderId::Claude,"removed"),
        ("other",ProviderId::Codex,"other"),
    ] {
        crate::services::unified_history::sync_thread_snapshot(tmp.path(),profile,provider,id.into(),id.into(),provider.as_str().into(),"/native".into(),100,vec![],false).unwrap();
    }
    // This is an explicit native-confirmed deletion, not an inference from a
    // no-row native directory or from a native archive bit.
    sync_mutate_row(tmp.path(),"default",ProviderId::Codex,"removed".into(),ConversationMutation::Delete).unwrap();
    let first=read_reconciled_snapshot(tmp.path(),"default").unwrap();
    assert_eq!(first.rows.len(),3);
    assert!(first.rows.iter().any(|r|r.id=="archive"&&r.archived));
    assert!(first.rows.iter().any(|r|r.id=="missing"));
    assert!(first.rows.iter().any(|r|r.id=="removed"&&r.provider==Some(ProviderId::Claude)));
    assert!(first.is_deleted(ProviderId::Codex,"removed"));
    assert!(!first.is_deleted(ProviderId::Claude,"removed"));
    assert!(!first.is_deleted(ProviderId::Codex,"archive"));
    // A later native list may still return the archived original of a deleted
    // thread. Exact persisted tombstone wins across reload/startup.
    let epoch=begin_session_list(tmp.path(),"default").unwrap();
    let after=seed_session_rows(tmp.path(),"default",vec![row("removed","codex",300)],epoch,&Default::default()).unwrap();
    assert_eq!(after.rows.len(),3);
    let loaded=read_snapshot(&resolve_catalog_path(tmp.path(),"default").unwrap(),"default").unwrap();
    assert!(loaded.is_deleted(ProviderId::Codex,"removed"));
    assert_eq!(loaded.rows.len(),3);
    // An old late native publication cannot resurrect the deleted row.
    let late=sync_session_row(tmp.path(),"default",row("removed","codex",400)).unwrap();
    assert_eq!(late.rows.len(),3);
    assert!(late.is_deleted(ProviderId::Codex,"removed"));
}

#[test]
fn certified_at_rest_native_db_repairs_stale_running_projection_without_touching_live_owner(){
    let tmp=tempfile::tempdir().unwrap();
    for id in ["stale","live"]{
        let mut old=row(id,"codex",99999);old.is_running=true;sync_session_row(tmp.path(),"default",old).unwrap();
    }
    let mut evidence=std::collections::HashMap::new();
    evidence.insert((ProviderId::Codex,"stale".into()),NativeDirectoryEvidence{created_at_ms:Some(100),updated_at_ms:Some(200),archived:Some(false),cold_at_rest:true});
    evidence.insert((ProviderId::Codex,"live".into()),NativeDirectoryEvidence{created_at_ms:Some(100),updated_at_ms:Some(200),archived:Some(false),cold_at_rest:false});
    let epoch=begin_session_list(tmp.path(),"default").unwrap();
    let snapshot=seed_session_rows(tmp.path(),"default",vec![row("stale","codex",200),row("live","codex",200)],epoch,&evidence).unwrap();
    let stale=snapshot.rows.iter().find(|row|row.id=="stale").unwrap();
    assert!(!stale.is_running);assert_eq!(stale.created_at_ms,100);assert_eq!(stale.updated_at_ms,200);
    let live=snapshot.rows.iter().find(|row|row.id=="live").unwrap();
    assert!(live.is_running);assert_eq!(live.updated_at_ms,99999);
}


#[test]
fn organization_project_refs_require_native_receipt_and_survive_cross_provider_catalog_updates() {
    let tmp = tempfile::tempdir().unwrap();
    let path = resolve_catalog_path(tmp.path(), "default").unwrap();
    let mut ordinary = row("receipt", "codex", 100);
    ordinary.provider = Some(ProviderId::Codex);
    ordinary.workspace_uri = "file:///opt/agclio/projects".into();
    ordinary.organization_project_refs = vec!["/fake/guess".into()];
    let first = upsert_in_path(&path, "default", UpsertCatalogRowsRequest {
        rows: vec![ordinary.clone()], ..Default::default()
    }).unwrap();
    assert!(first.rows[0].organization_project_refs.is_empty());
    let mut native = ordinary.clone();
    native.organization_project_refs = vec!["/opt/agclio/projects/Development/Alpha".into()];
    sync_session_row(tmp.path(), "default", native).unwrap();
    let mut other = row("other", "claude", 102);
    other.provider = Some(ProviderId::Claude);
    other.workspace_uri = ordinary.workspace_uri.clone();
    other.organization_project_refs = vec!["/opt/agclio/projects/Development/Alpha".into()];
    sync_session_row(tmp.path(), "default", other).unwrap();
    ordinary.organization_project_refs.clear();
    ordinary.title = "Updated title".into();
    upsert_in_path(&path, "default", UpsertCatalogRowsRequest {
        rows: vec![ordinary], ..Default::default()
    }).unwrap();
    let snapshot = read_snapshot(&path, "default").unwrap();
    let matched = filter_snapshot(snapshot, None, None, true, Some("Development/Alpha"), 10);
    assert_eq!(matched.rows.len(), 2);
    for row in matched.rows {
        assert_eq!(row.workspace_uri, "file:///opt/agclio/projects");
        assert_eq!(row.organization_project_refs, vec!["/opt/agclio/projects/Development/Alpha"]);
    }
}

#[test]
fn identical_native_receipt_does_not_rewrite_catalog_or_advance_visible_revision() {
    let tmp = tempfile::tempdir().unwrap();
    let path = resolve_catalog_path(tmp.path(), "default").unwrap();
    let mut native = row("same", "codex", 200);
    native.is_running = true;
    native.organization_project_refs = vec!["/projects/one".into()];
    let initial = sync_session_row(tmp.path(), "default", native.clone()).unwrap();
    let list_before = begin_session_list(tmp.path(), "default").unwrap();
    let observer=crate::services::app_db::open_read(path.parent().unwrap()).unwrap().unwrap();
    let data_version=||observer.query_row("PRAGMA data_version",[],|r|r.get::<_,i64>(0)).unwrap();
    let original_version=data_version();
    native.revision = 99; // raw session revision is not a visible catalog change
    let unchanged = sync_session_row(tmp.path(), "default", native.clone()).unwrap();
    assert_eq!(unchanged, initial, "identical native receipt must not publish a new catalog revision");
    assert_eq!(data_version(),original_version,"unchanged receipt must not write SQLite");
    let mut stale = row("same", "codex", 300);
    stale.title = "Stale list response".into();
    seed_session_rows(tmp.path(), "default", vec![stale], list_before, &Default::default()).unwrap();
    assert_eq!(read_snapshot(&path, "default").unwrap(), initial,
        "no-op receipt must still fence in-flight native inventory");
    native.updated_at_ms = 300;
    native.is_running = false;
    native.organization_project_refs.push("/projects/two".into());
    let changed = sync_session_row(tmp.path(), "default", native).unwrap();
    assert_eq!(changed.revision, initial.revision + 1);
    let current = &changed.rows[0];
    assert!(!current.is_running);
    assert_eq!(current.updated_at_ms, 300);
    assert_eq!(current.organization_project_refs, ["/projects/one", "/projects/two"]);
    sync_mutate_row(tmp.path(), "default", ProviderId::Codex, "same".into(), ConversationMutation::Delete).unwrap();
    let deleted = read_snapshot(&path, "default").unwrap();
    let late = sync_session_row(tmp.path(), "default", row("same", "codex", 400)).unwrap();
    assert_eq!(late, deleted);
    assert!(late.is_deleted(ProviderId::Codex, "same"));
}

#[test]
fn sqlite_catalog_import_and_tombstones_prevent_legacy_resurrection(){
    let tmp=tempfile::tempdir().unwrap();
    let path=resolve_catalog_path(tmp.path(),"default").unwrap();
    let mut legacy=ConversationCatalogSnapshot::empty("default".into());
    legacy.rows=vec![row("same","codex",200),row("same","claude",300)];
    legacy.tombstones.push(CatalogTombstone{provider:ProviderId::Codex,id:"same".into()});
    crate::services::storage::write_json_atomic(&path,&legacy).unwrap();
    sync_mutate_row(tmp.path(),"default",ProviderId::Claude,"same".into(),ConversationMutation::Delete).unwrap();
    let saved=read_existing_snapshot(tmp.path(),"default").unwrap().unwrap();
    assert!(saved.rows.is_empty());
    assert!(saved.is_deleted(ProviderId::Codex,"same")&&saved.is_deleted(ProviderId::Claude,"same"));
    crate::services::storage::write_json_atomic(&path,&legacy).unwrap();
    let epoch=begin_session_list(tmp.path(),"default").unwrap();
    let loaded=seed_session_rows(tmp.path(),"default",vec![row("same","codex",500),row("same","claude",500)],epoch,&Default::default()).unwrap();
    assert!(loaded.rows.is_empty());
    assert!(read_existing_snapshot(tmp.path(),"default").unwrap().unwrap().rows.is_empty());
}
#[test]
fn sqlite_catalog_bad_legacy_is_not_initialized_as_empty(){
    let tmp=tempfile::tempdir().unwrap();
    let path=resolve_catalog_path(tmp.path(),"default").unwrap();
    std::fs::write(&path,b"invalid").unwrap();
    assert!(sync_session_row(tmp.path(),"default",row("first","codex",100)).is_err());
    assert!(read_existing_snapshot(tmp.path(),"default").is_err());
    let mut saved=ConversationCatalogSnapshot::empty("default".into());
    saved.rows.push(row("restored","codex",100));
    crate::services::storage::write_json_atomic(&path,&saved).unwrap();
    assert_eq!(sync_session_row(tmp.path(),"default",row("first","codex",200)).unwrap().rows.len(),2);
}
#[test]
fn sqlite_catalog_missing_differs_from_persisted_empty(){
    let tmp=tempfile::tempdir().unwrap();
    assert!(read_existing_snapshot(tmp.path(),"default").unwrap().is_none());
    sync_mutate_row(tmp.path(),"default",ProviderId::Codex,"absent".into(),ConversationMutation::Delete).unwrap();
    let saved=read_existing_snapshot(tmp.path(),"default").unwrap().unwrap();
    assert!(saved.rows.is_empty());
    assert!(saved.is_deleted(ProviderId::Codex,"absent"));
}

#[test]
fn native_point_receipts_match_snapshot_merge_and_fence_inventory() {
    let home=tempfile::tempdir().unwrap();
    let profile="point"; let compare="old";
    let path=resolve_catalog_path(home.path(),profile).unwrap();
    let old_path=resolve_catalog_path(home.path(),compare).unwrap();
    let compare_state=||{
        let point=read_snapshot(&path,profile).unwrap();
        let full=read_snapshot(&old_path,compare).unwrap();
        assert_eq!(point.rows,full.rows);
        assert_eq!(point.revision,full.revision);
        assert_eq!(point.tombstones,full.tombstones);
    };
    let mut first=row("same","codex",200);
    first.is_running=true;
    first.organization_project_refs=vec!["/one".into()];
    assert!(!sync_native_receipt(home.path(),profile,first.clone()).unwrap());
    sync_session_row(home.path(),compare,first.clone()).unwrap();
    compare_state();
    // Same-ID other provider must not be affected by point mutation.
    let second=row("same","claude",150);
    assert!(!sync_native_receipt(home.path(),profile,second.clone()).unwrap());
    sync_session_row(home.path(),compare,second).unwrap();
    compare_state();
    let list_epoch=begin_session_list(home.path(),profile).unwrap();
    let before=read_snapshot(&path,profile).unwrap();
    let observer=crate::services::app_db::open_read(path.parent().unwrap()).unwrap().unwrap();
    let version=||observer.query_row("PRAGMA data_version",[],|r|r.get::<_,i64>(0)).unwrap();
    let initial_version=version();
    first.revision=999;
    assert!(!sync_native_receipt(home.path(),profile,first.clone()).unwrap());
    sync_session_row(home.path(),compare,first.clone()).unwrap();
    assert_eq!(version(),initial_version);
    let mut stale=row("same","codex",400); stale.title="stale list".into();
    seed_session_rows(home.path(),profile,vec![stale],list_epoch,&Default::default()).unwrap();
    assert_eq!(read_snapshot(&path,profile).unwrap(),before);
    compare_state();
    first.updated_at_ms=300; first.is_running=false; first.organization_project_refs.push("/two".into());
    assert!(!sync_native_receipt(home.path(),profile,first.clone()).unwrap());
    sync_session_row(home.path(),compare,first.clone()).unwrap();
    compare_state();
    sync_mutate_row(home.path(),profile,ProviderId::Codex,"same".into(),ConversationMutation::Delete).unwrap();
    sync_mutate_row(home.path(),compare,ProviderId::Codex,"same".into(),ConversationMutation::Delete).unwrap();
    assert!(sync_native_receipt(home.path(),profile,first.clone()).unwrap());
    sync_session_row(home.path(),compare,first).unwrap();
    compare_state();
}

#[test]
fn native_point_receipt_is_atomic_when_catalog_meta_fails() {
    let home=tempfile::tempdir().unwrap();
    let path=resolve_catalog_path(home.path(),"default").unwrap();
    assert!(!sync_native_receipt(home.path(),"default",row("one","codex",100)).unwrap());
    let initial=read_snapshot(&path,"default").unwrap();
    let conn=crate::services::app_db::open_write(path.parent().unwrap()).unwrap();
    conn.execute_batch("CREATE TRIGGER fixture_catalog_point_failure BEFORE UPDATE ON catalog_meta BEGIN SELECT RAISE(ABORT,'fixture'); END").unwrap();
    assert!(sync_native_receipt(home.path(),"default",row("one","codex",200)).is_err());
    assert_eq!(read_snapshot(&path,"default").unwrap(),initial);
    conn.execute_batch("DROP TRIGGER fixture_catalog_point_failure").unwrap();
    assert!(!sync_native_receipt(home.path(),"default",row("one","codex",200)).unwrap());
    assert_eq!(read_snapshot(&path,"default").unwrap().rows[0].updated_at_ms,200);
}

#[test]
fn native_point_insert_keeps_exact_catalog_cap_order() {
    let home=tempfile::tempdir().unwrap();
    let path=resolve_catalog_path(home.path(),"default").unwrap();
    let rows=(0..2_000).map(|i|row(&format!("session-{i:04}"),"codex",100)).collect();
    upsert_in_path(&path,"default",UpsertCatalogRowsRequest{
        source:Some("native".into()), rows, acknowledge_ids:vec![],updated_at_ms:None
    }).unwrap();
    let mut incoming=row("zzz","claude",100);
    incoming.is_running=true;
    assert!(!sync_native_receipt(home.path(),"default",incoming).unwrap());
    let state=read_snapshot(&path,"default").unwrap();
    assert_eq!(state.rows.len(),2_000);
    assert_eq!(state.rows[0].id,"zzz");
    assert!(!state.rows.iter().any(|r|r.id=="session-1999"));
    assert!(!sync_native_receipt(home.path(),"default",row("old","codex",10)).unwrap());
    let next=read_snapshot(&path,"default").unwrap();
    assert_eq!(next.rows,state.rows);
    assert_eq!(next.revision,state.revision+1);
}
