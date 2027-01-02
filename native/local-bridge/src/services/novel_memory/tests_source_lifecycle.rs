//! Synthetic project fixtures: a relationship can depend on a separate chapter.
use super::{compiler, model::*, store::{JsonlGraphStore, MemoryStore, sha256_hex}};
use tempfile::TempDir;

fn source(path:&str,text:&str)->SourceRef{
    SourceRef{file_path:path.into(),chapter:path.into(),section:"scene".into(),
        line_start:Some(1),line_end:Some(1),content_sha256:sha256_hex(text.as_bytes()),excerpt:text.into()}
}
fn node(id:&str,seq:u64,source:SourceRef)->MemoryNode{
    MemoryNode{id:id.into(),kind:NodeKind::Entity,open_thread_kind:None,title:id.into(),
        summary:format!("fact about {id}"),entity_ids:vec![],tags:vec![],revision:1,story_seq:seq,
        epistemic_layer:EpistemicLayer::ReaderKnown,visibility:vec![],validity:Validity::Active,
        supersedes:None,confidence:1.0,source_refs:vec![source],created_at:String::new(),updated_at:String::new()}
}
fn edge(id:&str,source:SourceRef)->MemoryEdge{
    MemoryEdge{id:id.into(),kind:EdgeKind::Causes,from_id:"alice".into(),to_id:"bob".into(),
        confirmation:EdgeConfirmation::CanonConfirmed,story_seq:3,epistemic_layer:EpistemicLayer::ReaderKnown,
        visibility:vec![],validity:Validity::Active,rationale:format!("relationship {id}"),source_refs:vec![source],created_at:String::new()}
}
fn fixture()->(TempDir,JsonlGraphStore){
    let dir=TempDir::new().unwrap();
    std::fs::create_dir(dir.path().join("chapters")).unwrap();
    let a="Alice exists.";let b="Bob exists.";let relationship="Alice introduced Bob.";
    for (path,text) in [("chapters/a.md",a),("chapters/b.md",b),("chapters/c.md",relationship)]{
        std::fs::write(dir.path().join(path),text).unwrap();
    }
    let store=JsonlGraphStore::open(dir.path()).unwrap();
    let candidate=store.propose_delta(StateDeltaProposal{
        title:"fiction fixture".into(),proposer_role:"continuity".into(),story_seq:3,
        write_origin:WriteOrigin::FinalizedProse,author_instruction_excerpt:None,
        nodes_to_add:vec![node("alice",1,source("chapters/a.md",a)),node("bob",2,source("chapters/b.md",b))],
        edges_to_add:vec![edge("changed_relation",source("chapters/c.md",relationship)),
                          edge("stable_relation",source("chapters/a.md",a))],
        node_ids_to_resolve:vec![],
    }).unwrap();
    store.commit_candidate(&candidate.id,None).unwrap();
    (dir,store)
}
fn cue()->CompileCue{
    CompileCue{role:"writer".into(),story_seq:3,focus_entities:vec!["alice".into(),"bob".into()],
        scene_goal:"alice and bob".into(),char_budget:4000,allowed_epistemic_layers:None,
        observer_character_id:None,story_package_id:None,manifest_id:None}
}
fn pool(store:&JsonlGraphStore)->CandidatePool{
    compiler::prepare_candidate_pool(store,cue(),None,None,String::new()).unwrap()
}
fn request(pool:&CandidatePool)->FinalizePacketRequest{
    FinalizePacketRequest{pool_id:pool.pool_id.clone(),curator_role:"novel-memory-keeper".into(),
        selections:["alice","bob"].into_iter().map(|id|CuratedSelection{
            node_id:id.into(),tier:AttentionTier::Primary,reason:"explicit review".into(),condensed_summary:None
        }).collect(),suppressions:vec![],author_memory_override:None,curator_note:None}
}
fn change_relation(dir:&TempDir,store:&JsonlGraphStore){
    std::fs::write(dir.path().join("chapters/c.md"),"Alice never met Bob.").unwrap();
    let report=store.sync_prose_file(dir.path(),"chapters/c.md",3,None,"novel-memory-keeper").unwrap();
    assert!(report.needs_extraction);
    assert!(report.stale_node_ids.is_empty());
    assert_eq!(report.stale_edge_ids,vec!["changed_relation"]);
}

#[test]
fn independent_edge_source_change_invalidates_existing_working_set() {
    let (dir,store)=fixture();
    let prepared=pool(&store);
    assert!(prepared.edges.iter().any(|e|e.edge_id=="changed_relation"));
    let prior=compiler::finalize_curated_packet(&store,request(&prepared)).unwrap();
    assert!(prior.packet.edges.iter().any(|e|e.edge_id=="changed_relation"));
    let before=store.snapshot().unwrap().event_count;
    let same_hash=sha256_hex(b"Alice introduced Bob.");
    let unchanged=store.mark_stale("chapters/c.md",Some(&same_hash),"same source").unwrap();
    assert!(unchanged.affected_edge_ids.is_empty());
    assert_eq!(store.snapshot().unwrap().event_count,before,"same hash must not mark evidence stale");

    change_relation(&dir,&store);
    let live=store.snapshot_at(3).unwrap();
    assert_eq!(live.nodes["alice"].validity,Validity::Active);
    assert_eq!(live.nodes["bob"].validity,Validity::Active);
    assert_eq!(live.edges["stable_relation"].validity,Validity::Active);
    // Assert the actual product output before checking internal validity.
    let fallback=compiler::deliver_working_memory(&store,cue(),String::new()).unwrap();
    assert!(!fallback.packet.edges.iter().any(|e|e.edge_id=="changed_relation"),"stale relationship must not be reissued");
    assert_eq!(fallback.packet.delivery_mode,PacketDeliveryMode::DeterministicFallback);
    assert!(fallback.packet.edges.iter().any(|e|e.edge_id=="stable_relation"));
    let mut exact=cue();exact.manifest_id=Some(prior.packet.manifest_id.clone());
    assert!(compiler::deliver_working_memory(&store,exact,String::new()).is_err());
    assert_eq!(live.edges["changed_relation"].validity,Validity::Stale);
    assert_eq!(store.load_packet(&prior.packet.manifest_id).unwrap(),prior.packet,"historical packet remains available");
    let audit=compiler::verify_packet_isolation(&store,&prior.packet.manifest_id,&[]).unwrap();
    assert!(audit.violations.iter().any(|v|v.contains("changed_relation") && v.contains("Stale")));
    let after=store.snapshot().unwrap().event_count;
    let repeated=store.mark_stale("chapters/c.md",Some(&sha256_hex(b"Alice never met Bob.")),"repeated sync").unwrap();
    assert!(repeated.affected_node_ids.is_empty() && repeated.affected_edge_ids.is_empty());
    assert_eq!(store.snapshot().unwrap().event_count,after);
    drop(store);
    std::fs::remove_file(dir.path().join(".agclio/novel_memory/accepted/snapshot.json")).unwrap();
    let rebuilt=JsonlGraphStore::open(dir.path()).unwrap().snapshot().unwrap();
    assert_eq!(rebuilt.edges["changed_relation"].validity,Validity::Stale);
    assert_eq!(rebuilt.edges["stable_relation"].validity,Validity::Active);
}

#[test]
fn pending_pool_cannot_finalize_changed_edge_evidence(){
    let (dir,store)=fixture();
    let prepared=pool(&store);
    let req=request(&prepared);
    change_relation(&dir,&store);
    assert!(compiler::finalize_curated_packet(&store,req).is_err(),"old pool still carries an invalidated relationship");
}

#[test]
fn pending_pool_cannot_finalize_changed_selected_node(){
    let (dir,store)=fixture();
    let prepared=pool(&store);
    std::fs::write(dir.path().join("chapters/a.md"),"Alice moved.").unwrap();
    let report=store.sync_prose_file(dir.path(),"chapters/a.md",3,None,"novel-memory-keeper").unwrap();
    assert_eq!(report.stale_node_ids,vec!["alice"]);
    assert!(compiler::finalize_curated_packet(&store,request(&prepared)).is_err(),"old pool still carries an invalidated selected node");
}

#[test]
fn legacy_node_only_stale_ledger_remains_readable_and_unchanged(){
    let (_dir,store)=fixture();
    let raw=serde_json::json!({"event_type":"mark_stale","event_id":"legacy","timestamp":"old",
        "file_path":"chapters/a.md","affected_node_ids":["alice"],"reason":"legacy"});
    let event:LedgerEvent=serde_json::from_value(raw.clone()).unwrap();
    assert_eq!(serde_json::to_value(&event).unwrap(),raw);
    let mut snapshot=store.snapshot().unwrap();
    super::store::apply_event(&mut snapshot,&event);
    assert_eq!(snapshot.nodes["alice"].validity,Validity::Stale);
    assert_eq!(snapshot.edges["stable_relation"].validity,Validity::Active);
}
