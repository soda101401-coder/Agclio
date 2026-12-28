use super::api::{novel_memory_http, novel_memory_mcp, NovelMemoryState};
use super::compiler::compile_working_memory;
use super::model::*;
use super::store::{JsonlGraphStore, MemoryStore};
use axum::body::to_bytes;
use axum::extract::{Path as AxumPath, Query, State};
use axum::http::{HeaderMap, Method, StatusCode};
use axum::Json;
use serde_json::{json, Value};
use tempfile::TempDir;

fn make_node(
    id: &str,
    kind: NodeKind,
    title: &str,
    summary: &str,
    story_seq: u64,
    epistemic_layer: EpistemicLayer,
    entity_ids: Vec<&str>,
) -> MemoryNode {
    MemoryNode {
        id: id.to_owned(),
        kind,
        open_thread_kind: None,
        title: title.to_owned(),
        summary: summary.to_owned(),
        entity_ids: entity_ids.into_iter().map(str::to_owned).collect(),
        tags: Vec::new(),
        revision: 1,
        story_seq,
        epistemic_layer,
        visibility: Vec::new(),
        validity: Validity::Active,
        supersedes: None,
        confidence: 1.0,
        source_refs: vec![SourceRef {
            file_path: format!("chapters/ch_{story_seq:03}.md"),
            chapter: format!("第{story_seq}章"),
            section: "scene-1".to_owned(),
            line_start: Some(10),
            line_end: Some(25),
            content_sha256: format!("sha256_ch_{story_seq:03}"),
            excerpt: summary.chars().take(40).collect(),
        }],
        created_at: String::new(),
        updated_at: String::new(),
    }
}

fn make_edge(
    id: &str,
    kind: EdgeKind,
    from_id: &str,
    to_id: &str,
    story_seq: u64,
    epistemic_layer: EpistemicLayer,
) -> MemoryEdge {
    MemoryEdge {
        id: id.to_owned(),
        kind,
        from_id: from_id.to_owned(),
        to_id: to_id.to_owned(),
        confirmation: EdgeConfirmation::CanonConfirmed,
        story_seq,
        epistemic_layer,
        visibility: Vec::new(),
        validity: Validity::Active,
        rationale: format!("{from_id} -> {to_id}"),
        source_refs: Vec::new(),
        created_at: String::new(),
    }
}

#[test]
fn dual_exit_isolation_and_hard_conflict_gate() {
    let dir = TempDir::new().unwrap();
    let store = JsonlGraphStore::open(dir.path()).unwrap();

    // Exit B: EmergentOpportunity must NEVER enter accepted canon.
    let opp = store
        .propose_opportunity(EmergentOpportunityProposal {
            title: "轨道电梯停电伏笔".to_owned(),
            description: "可以在第40章把第8章的备用电池损耗回收成停电危机".to_owned(),
            proposer_role: "planner".to_owned(),
            story_seq: 8,
            related_node_ids: vec!["evt_ch08".to_owned()],
            source_refs: Vec::new(),
        })
        .unwrap();
    assert!(opp.id.starts_with("opp_"));
    assert_eq!(store.snapshot().unwrap().nodes.len(), 0);
    assert_eq!(store.list_opportunities().unwrap().len(), 1);

    // Exit A: Valid candidate enters candidates/, NOT accepted/ until commit.
    let n1 = make_node(
        "ent_linshen",
        NodeKind::Entity,
        "林深",
        "深空观测站首席算法工程师",
        1,
        EpistemicLayer::ReaderKnown,
        vec!["ent_linshen"],
    );
    let cand1 = store
        .propose_delta(StateDeltaProposal {
            title: "初始化角色林深".to_owned(),
            proposer_role: "continuity".to_owned(),
            story_seq: 1,
            write_origin: WriteOrigin::FinalizedProse,
            author_instruction_excerpt: None,
            nodes_to_add: vec![n1],
            edges_to_add: Vec::new(),
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    assert_eq!(cand1.status, CandidateStatus::Pending);
    assert!(cand1.precheck_conflicts.is_empty());
    assert_eq!(store.snapshot().unwrap().nodes.len(), 0);

    // Commit candidate 1 -> now enters accepted/.
    let committed = store
        .commit_candidate(&cand1.id, Some("approved".to_owned()))
        .unwrap();
    assert_eq!(committed.status, CandidateStatus::Committed);
    assert_eq!(store.snapshot().unwrap().nodes.len(), 1);

    // Propose conflicting active fact with same title/kind/layer WITHOUT supersedes -> blocked!
    let dup = make_node(
        "ent_linshen_dup",
        NodeKind::Entity,
        "林深",
        "重复写入的林深",
        2,
        EpistemicLayer::ReaderKnown,
        vec!["ent_linshen"],
    );
    let bad_cand = store
        .propose_delta(StateDeltaProposal {
            title: "冲突写入测试".to_owned(),
            proposer_role: "writer".to_owned(),
            story_seq: 2,
            write_origin: WriteOrigin::FinalizedProse,
            author_instruction_excerpt: None,
            nodes_to_add: vec![dup],
            edges_to_add: Vec::new(),
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    assert!(bad_cand
        .precheck_conflicts
        .iter()
        .any(|c| c.code == "ACTIVE_FACT_COLLISION" && c.severity == ConflictSeverity::Hard));

    let commit_err = store.commit_candidate(&bad_cand.id, None).unwrap_err();
    assert!(commit_err.contains("hard continuity conflict"));

    // Reject the bad candidate cleanly.
    let rejected = store
        .reject_candidate(&bad_cand.id, Some("use supersedes instead".to_owned()))
        .unwrap();
    assert_eq!(rejected.status, CandidateStatus::Rejected);
    assert_eq!(store.snapshot().unwrap().nodes.len(), 1);

    // Empty edge id must also be blocked as a hard conflict.
    let empty_edge = make_edge(
        "   ",
        EdgeKind::Causes,
        "ent_linshen",
        "ent_linshen",
        2,
        EpistemicLayer::ReaderKnown,
    );
    let edge_cand = store
        .propose_delta(StateDeltaProposal {
            title: "空边ID测试".to_owned(),
            proposer_role: "continuity".to_owned(),
            story_seq: 2,
            write_origin: WriteOrigin::FinalizedProse,
            author_instruction_excerpt: None,
            nodes_to_add: Vec::new(),
            edges_to_add: vec![empty_edge],
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    assert!(edge_cand
        .precheck_conflicts
        .iter()
        .any(|c| c.code == "EMPTY_EDGE_ID" && c.severity == ConflictSeverity::Hard));
    assert!(store.commit_candidate(&edge_cand.id, None).is_err());
}

#[test]
fn immutable_history_supersedes_and_trace_lineage() {
    let dir = TempDir::new().unwrap();
    let store = JsonlGraphStore::open(dir.path()).unwrap();

    // Chapter 7 event: 林深 believed the signal was solar noise.
    let ch7 = make_node(
        "belief_ch07_signal",
        NodeKind::Belief,
        "深空异常信号判定",
        "第7章林深认为异常信号只是太阳风暴引起的算法噪声",
        7,
        EpistemicLayer::ReaderKnown,
        vec!["ent_linshen"],
    );
    let c1 = store
        .propose_delta(StateDeltaProposal {
            title: "第7章信号判定".to_owned(),
            proposer_role: "continuity".to_owned(),
            story_seq: 7,
            write_origin: WriteOrigin::FinalizedProse,
            author_instruction_excerpt: None,
            nodes_to_add: vec![ch7],
            edges_to_add: Vec::new(),
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    store.commit_candidate(&c1.id, None).unwrap();

    // Chapter 50 reinterprets Chapter 7 via supersedes + Reinterprets edge.
    let mut ch50 = make_node(
        "belief_ch50_signal",
        NodeKind::Belief,
        "深空异常信号判定",
        "第50章证实该信号其实是第二答案母体的握手协议",
        50,
        EpistemicLayer::ReaderKnown,
        vec!["ent_linshen"],
    );
    ch50.supersedes = Some("belief_ch07_signal".to_owned());
    ch50.revision = 2;

    let edge = make_edge(
        "edge_ch50_reinterprets_ch07",
        EdgeKind::Reinterprets,
        "belief_ch50_signal",
        "belief_ch07_signal",
        50,
        EpistemicLayer::ReaderKnown,
    );

    let c2 = store
        .propose_delta(StateDeltaProposal {
            title: "第50章重释信号".to_owned(),
            proposer_role: "continuity".to_owned(),
            story_seq: 50,
            write_origin: WriteOrigin::FinalizedProse,
            author_instruction_excerpt: None,
            nodes_to_add: vec![ch50],
            edges_to_add: vec![edge],
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    assert!(c2.precheck_conflicts.is_empty());
    store.commit_candidate(&c2.id, None).unwrap();

    // Verify Chapter 7 node was NOT rewritten—only marked Superseded.
    let trace_old = store.trace_node("belief_ch07_signal").unwrap();
    assert_eq!(trace_old.node.validity, Validity::Superseded);
    assert!(trace_old.node.summary.contains("太阳风暴"));
    assert_eq!(trace_old.superseded_by.len(), 1);
    assert_eq!(trace_old.superseded_by[0].id, "belief_ch50_signal");

    // Verify Chapter 50 node traces back to Chapter 7.
    let trace_new = store.trace_node("belief_ch50_signal").unwrap();
    assert_eq!(trace_new.node.validity, Validity::Active);
    assert_eq!(trace_new.supersedes_chain.len(), 1);
    assert_eq!(trace_new.supersedes_chain[0].id, "belief_ch07_signal");
    assert_eq!(trace_new.outgoing_edges.len(), 1);
}

#[test]
fn future_leak_canary_and_epistemic_isolation() {
    let dir = TempDir::new().unwrap();
    let store = JsonlGraphStore::open(dir.path()).unwrap();

    let n_ch10_reader = make_node(
        "evt_ch10_docking",
        NodeKind::Event,
        "第10章空间站对接",
        "林深顺利登上穹顶空间站，发现气闸门有轻微划痕",
        10,
        EpistemicLayer::ReaderKnown,
        vec!["ent_linshen"],
    );
    let n_ch10_author_secret = make_node(
        "plan_secret_betrayal",
        NodeKind::WorldChange,
        "CANARY_AUTHOR_PLAN_BETRAYAL",
        "作者大纲秘密：指挥官陈默将在第80章引爆空间站核心",
        10,
        EpistemicLayer::AuthorPlan,
        vec!["ent_linshen"],
    );
    let n_ch10_other_char_belief = make_node(
        "belief_chenmo_private",
        NodeKind::Belief,
        "CANARY_CHENMO_PRIVATE_BELIEF",
        "陈默内心深知气闸门划痕是他昨晚亲手留下的",
        10,
        EpistemicLayer::CharBelief("ent_chenmo".to_owned()),
        vec!["ent_linshen"],
    );
    let n_ch10_linshen_belief = make_node(
        "belief_linshen_private",
        NodeKind::Belief,
        "林深对划痕的怀疑",
        "林深怀疑气闸门最近有人未经授权开启过",
        10,
        EpistemicLayer::CharBelief("ent_linshen".to_owned()),
        vec!["ent_linshen"],
    );
    let n_ch45_future = make_node(
        "evt_ch45_explosion",
        NodeKind::Event,
        "CANARY_FUTURE_CH45_EXPLOSION",
        "第45章穹顶空间站发生剧烈爆炸",
        45,
        EpistemicLayer::ReaderKnown,
        vec!["ent_linshen"],
    );
    let n_ch10_world_unrevealed = make_node(
        "fact_ch10_hidden_world",
        NodeKind::WorldChange,
        "CANARY_UNREVEALED_WORLD_FACT",
        "客观世界事实：空间站底层其实藏着一台第二答案原型机",
        10,
        EpistemicLayer::WorldFact,
        vec!["ent_linshen"],
    );

    let c = store
        .propose_delta(StateDeltaProposal {
            title: "装载金丝雀测试集".to_owned(),
            proposer_role: "continuity".to_owned(),
            story_seq: 45,
            write_origin: WriteOrigin::FinalizedProse,
            author_instruction_excerpt: None,
            nodes_to_add: vec![
                n_ch10_reader,
                n_ch10_author_secret,
                n_ch10_other_char_belief,
                n_ch10_linshen_belief,
                n_ch45_future,
                n_ch10_world_unrevealed,
            ],
            edges_to_add: Vec::new(),
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    store.commit_candidate(&c.id, None).unwrap();

    // 1. Writer at Chapter 15 observing as 林深:
    // MUST receive ch10 reader_known, ch10 world_fact, ch10 linshen belief.
    // MUST NOT receive future ch45, author_plan, or chenmo private belief!
    let writer_res = compile_working_memory(
        &store,
        CompileCue {
            role: "writer".to_owned(),
            story_seq: 15,
            focus_entities: vec!["ent_linshen".to_owned()],
            scene_goal: "林深调查气闸门划痕".to_owned(),
            char_budget: 4000,
            allowed_epistemic_layers: None,
            observer_character_id: Some("ent_linshen".to_owned()),
        },
    )
    .unwrap();

    let writer_serialized = serde_json::to_string(&writer_res.packet).unwrap();
    assert!(!writer_serialized.contains("CANARY_FUTURE_CH45_EXPLOSION"));
    assert!(!writer_serialized.contains("CANARY_AUTHOR_PLAN_BETRAYAL"));
    assert!(!writer_serialized.contains("CANARY_CHENMO_PRIVATE_BELIEF"));
    assert!(writer_serialized.contains("第10章空间站对接"));
    assert!(writer_serialized.contains("林深对划痕的怀疑"));
    assert_eq!(writer_res.manifest.forbidden_count, 3);

    // 2. Blind Reader at Chapter 15:
    // MUST ONLY receive ReaderKnown (blocks WorldFact, AuthorPlan, CharBelief, Future).
    let reader_res = compile_working_memory(
        &store,
        CompileCue {
            role: "blind_reader".to_owned(),
            story_seq: 15,
            focus_entities: vec!["ent_linshen".to_owned()],
            scene_goal: "审读第15章读者视角信息量".to_owned(),
            char_budget: 4000,
            allowed_epistemic_layers: None,
            observer_character_id: None,
        },
    )
    .unwrap();
    let reader_serialized = serde_json::to_string(&reader_res.packet).unwrap();
    assert!(reader_serialized.contains("第10章空间站对接"));
    assert!(!reader_serialized.contains("CANARY_UNREVEALED_WORLD_FACT"));
    assert!(!reader_serialized.contains("CANARY_AUTHOR_PLAN_BETRAYAL"));
    assert!(!reader_serialized.contains("CANARY_FUTURE_CH45_EXPLOSION"));
    assert_eq!(reader_res.packet.items.len(), 1);
    assert_eq!(reader_res.manifest.forbidden_count, 5);

    // 3. Privilege escalation guard: even if writer explicitly asks for AuthorPlan,
    // allowed_epistemic_layers can only narrow, NEVER escalate above role ceiling.
    let escalation_res = compile_working_memory(
        &store,
        CompileCue {
            role: "writer".to_owned(),
            story_seq: 15,
            focus_entities: vec!["ent_linshen".to_owned()],
            scene_goal: "试图越权读取作者大纲".to_owned(),
            char_budget: 4000,
            allowed_epistemic_layers: Some(vec![EpistemicLayer::AuthorPlan, EpistemicLayer::ReaderKnown]),
            observer_character_id: Some("ent_linshen".to_owned()),
        },
    )
    .unwrap();
    let esc_serialized = serde_json::to_string(&escalation_res.packet).unwrap();
    assert!(!esc_serialized.contains("CANARY_AUTHOR_PLAN_BETRAYAL"));
    assert!(esc_serialized.contains("第10章空间站对接"));

    // Persisted ContextManifest must be inspectable by manifest_id.
    let loaded_manifest = store
        .load_manifest(&writer_res.manifest.manifest_id)
        .unwrap();
    assert_eq!(
        loaded_manifest.payload_sha256,
        writer_res.packet.payload_sha256
    );
}

#[test]
fn multi_hop_cross_chapter_recall_and_budget_suppression() {
    let dir = TempDir::new().unwrap();
    let store = JsonlGraphStore::open(dir.path()).unwrap();

    // Ch8 -> Ch24 -> Ch51 causal chain
    let ch8 = make_node(
        "evt_ch08_key",
        NodeKind::Event,
        "第8章丢失加密密钥",
        "林深在观测站B区丢失了旧版加密硬件密钥",
        8,
        EpistemicLayer::ReaderKnown,
        vec!["ent_key"],
    );
    let ch24 = make_node(
        "evt_ch24_intrusion",
        NodeKind::Event,
        "第24章B区匿名登录",
        "有人使用旧版密钥在深夜绕过了B区监控",
        24,
        EpistemicLayer::ReaderKnown,
        vec!["ent_b_zone"],
    );
    let ch51 = make_node(
        "evt_ch51_lockdown",
        NodeKind::Event,
        "第51章反应堆紧急锁死",
        "林深发现反应堆控制系统遭到B区旧指令锁死",
        51,
        EpistemicLayer::ReaderKnown,
        vec!["ent_linshen"],
    );
    let bg_node = make_node(
        "lesson_style",
        NodeKind::ProceduralLesson,
        "反应堆故障描写规范",
        "描写反应堆警报与控制室应急流程时保持硬科幻克制感",
        5,
        EpistemicLayer::ReaderKnown,
        Vec::new(),
    );

    let e1 = make_edge(
        "e_8_to_24",
        EdgeKind::Causes,
        "evt_ch08_key",
        "evt_ch24_intrusion",
        24,
        EpistemicLayer::ReaderKnown,
    );
    let e2 = make_edge(
        "e_24_to_51",
        EdgeKind::Causes,
        "evt_ch24_intrusion",
        "evt_ch51_lockdown",
        51,
        EpistemicLayer::ReaderKnown,
    );

    let c = store
        .propose_delta(StateDeltaProposal {
            title: "跨章三跳因果链".to_owned(),
            proposer_role: "continuity".to_owned(),
            story_seq: 51,
            write_origin: WriteOrigin::FinalizedProse,
            author_instruction_excerpt: None,
            nodes_to_add: vec![ch8, ch24, ch51, bg_node],
            edges_to_add: vec![e1, e2],
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    store.commit_candidate(&c.id, None).unwrap();

    // Focus on ent_linshen at Ch51 -> evt_ch51_lockdown (PRIMARY), evt_ch24_intrusion (1-hop SECONDARY),
    // evt_ch08_key (2-hop SECONDARY), and lesson_style (BACKGROUND via Chinese bigram "反应堆").
    let res = compile_working_memory(
        &store,
        CompileCue {
            role: "writer".to_owned(),
            story_seq: 51,
            focus_entities: vec!["ent_linshen".to_owned()],
            scene_goal: "描写反应堆锁死后的控制室排查".to_owned(),
            char_budget: 2000,
            allowed_epistemic_layers: None,
            observer_character_id: Some("ent_linshen".to_owned()),
        },
    )
    .unwrap();

    let ids: Vec<&str> = res.packet.items.iter().map(|i| i.node_id.as_str()).collect();
    assert!(ids.contains(&"evt_ch51_lockdown"));
    assert!(ids.contains(&"evt_ch24_intrusion"));
    assert!(ids.contains(&"evt_ch08_key"));
    assert!(ids.contains(&"lesson_style"));
    assert_eq!(res.packet.edges.len(), 2);

    // Tight budget forces lower-priority items into SUPPRESSED.
    let tight = compile_working_memory(
        &store,
        CompileCue {
            role: "writer".to_owned(),
            story_seq: 51,
            focus_entities: vec!["ent_linshen".to_owned()],
            scene_goal: "描写反应堆锁死后的控制室排查".to_owned(),
            char_budget: 75,
            allowed_epistemic_layers: None,
            observer_character_id: Some("ent_linshen".to_owned()),
        },
    )
    .unwrap();
    assert!(tight.manifest.suppressed_count >= 2);
}

#[test]
fn stale_propagation_stage_anchor_and_ledger_rebuild() {
    let dir = TempDir::new().unwrap();
    {
        let store = JsonlGraphStore::open(dir.path()).unwrap();
        let mut hook = make_node(
            "thread_ch03_promise",
            NodeKind::OpenThread,
            "第三章神秘芯片伏笔",
            "林深承诺三天内破译芯片",
            3,
            EpistemicLayer::ReaderKnown,
            vec!["ent_linshen"],
        );
        hook.open_thread_kind = Some(OpenThreadKind::ExplicitPromise);

        let fact = make_node(
            "evt_ch04_lab",
            NodeKind::Event,
            "第四章实验室停电",
            "实验室备用电源耗尽",
            4,
            EpistemicLayer::ReaderKnown,
            vec!["ent_linshen"],
        );

        let c1 = store
            .propose_delta(StateDeltaProposal {
                title: "写入第3-4章".to_owned(),
                proposer_role: "continuity".to_owned(),
                story_seq: 4,
            write_origin: WriteOrigin::FinalizedProse,
            author_instruction_excerpt: None,
                nodes_to_add: vec![hook, fact],
                edges_to_add: Vec::new(),
                node_ids_to_resolve: Vec::new(),
            })
            .unwrap();
        store.commit_candidate(&c1.id, None).unwrap();

        // Resolve the open thread at Chapter 12 -> archived.
        let c2 = store
            .propose_delta(StateDeltaProposal {
                title: "第12章回收芯片伏笔".to_owned(),
                proposer_role: "continuity".to_owned(),
                story_seq: 12,
            write_origin: WriteOrigin::FinalizedProse,
            author_instruction_excerpt: None,
                nodes_to_add: Vec::new(),
                edges_to_add: Vec::new(),
                node_ids_to_resolve: vec!["thread_ch03_promise".to_owned()],
            })
            .unwrap();
        store.commit_candidate(&c2.id, None).unwrap();

        // Source file chapters/ch_004.md changed -> mark evt_ch04_lab STALE.
        let stale_res = store
            .mark_stale("chapters/ch_004.md", Some("new_sha256_v2"), "chapter_rewritten")
            .unwrap();
        assert_eq!(stale_res.affected_node_ids, vec!["evt_ch04_lab"]);

        // Create stage anchor up to Chapter 12.
        let anchor = store.create_stage_anchor("第一卷前12章锚点", 12).unwrap();
        assert_eq!(anchor.archived_threads_count, 1);
        assert_eq!(anchor.stale_nodes_count, 1);
        assert_eq!(anchor.active_open_threads_count, 0);
    }

    // Delete snapshot.json to prove full deterministic rebuild from append-only events.jsonl.
    let snap_path = dir
        .path()
        .join(".agclio")
        .join("novel_memory")
        .join("accepted")
        .join("snapshot.json");
    assert!(snap_path.is_file());
    std::fs::remove_file(&snap_path).unwrap();

    let reopened = JsonlGraphStore::open(dir.path()).unwrap();
    let stats = reopened.stats().unwrap();
    assert_eq!(stats.archived_nodes, 1);
    assert_eq!(stats.stale_nodes, 1);
    assert_eq!(stats.stage_anchors, 1);
}

#[tokio::test]
async fn mcp_jsonrpc_and_http_endpoints_end_to_end() {
    let dir = TempDir::new().unwrap();
    let project_dir = dir.path().join("second_answer");
    std::fs::create_dir_all(&project_dir).unwrap();
    let state = NovelMemoryState::new(dir.path().to_path_buf());

    // 1. MCP tools/list
    let resp = novel_memory_mcp(
        State(state.clone()),
        HeaderMap::new(),
        Json(json!({
            "jsonrpc": "2.0",
            "id": 1,
            "method": "tools/list"
        })),
    )
    .await;
    assert_eq!(resp.status(), StatusCode::OK);
    let body = to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
    let parsed: Value = serde_json::from_slice(&body).unwrap();
    let tools = parsed["result"]["tools"].as_array().unwrap();
    assert!(tools.len() >= 9);

    // 2. MCP propose_delta + commit
    let prop_resp = novel_memory_mcp(
        State(state.clone()),
        HeaderMap::new(),
        Json(json!({
            "jsonrpc": "2.0",
            "id": 2,
            "method": "tools/call",
            "params": {
                "name": "novel_memory_propose_delta",
                "arguments": {
                    "project": "second_answer",
                    "title": "MCP测试提案",
                    "proposer_role": "continuity",
                    "story_seq": 1,
                    "nodes_to_add": [
                        {
                            "id": "ent_alpha",
                            "kind": "entity",
                            "title": "第二答案母体",
                            "summary": "高维观测节点",
                            "entity_ids": ["ent_alpha"],
                            "story_seq": 1,
                            "epistemic_layer": "reader_known",
                            "source_refs": [{
                                "file_path": "chapters/ch_001.md",
                                "chapter": "第1章",
                                "content_sha256": "abc123"
                            }]
                        }
                    ]
                }
            }
        })),
    )
    .await;
    let prop_body: Value =
        serde_json::from_slice(&to_bytes(prop_resp.into_body(), 1024 * 1024).await.unwrap())
            .unwrap();
    assert_eq!(prop_body["result"]["isError"], false);
    let cand_json: Value =
        serde_json::from_str(prop_body["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    let cand_id = cand_json["id"].as_str().unwrap().to_owned();

    let commit_resp = novel_memory_mcp(
        State(state.clone()),
        HeaderMap::new(),
        Json(json!({
            "jsonrpc": "2.0",
            "id": 3,
            "method": "tools/call",
            "params": {
                "name": "novel_memory_commit",
                "arguments": {
                    "project": "second_answer",
                    "candidate_id": cand_id
                }
            }
        })),
    )
    .await;
    let commit_body: Value =
        serde_json::from_slice(&to_bytes(commit_resp.into_body(), 1024 * 1024).await.unwrap())
            .unwrap();
    assert_eq!(commit_body["result"]["isError"], false);

    // 3. HTTP GET /api/novel-memory/stats
    let http_resp = novel_memory_http(
        State(state),
        AxumPath("stats".to_owned()),
        Method::GET,
        Query(serde_json::from_value(json!({ "project": "second_answer" })).unwrap()),
        axum::body::Bytes::new(),
    )
    .await;
    assert_eq!(http_resp.status(), StatusCode::OK);
    let http_body: Value =
        serde_json::from_slice(&to_bytes(http_resp.into_body(), 1024 * 1024).await.unwrap())
            .unwrap();
    assert_eq!(http_body["ok"], true);
    assert_eq!(http_body["data"]["active_nodes"], 1);
}

#[test]
fn write_origin_gate_blocks_drafts_requires_prose_and_allows_author_explicit() {
    let tmp = tempfile::tempdir().unwrap();
    let store = JsonlGraphStore::open(tmp.path()).unwrap();

    // 1. Draft write to canon (WorldFact) is hard-blocked on commit
    let draft_node = make_node(
        "fact_draft_1",
        NodeKind::WorldChange,
        "未定稿草稿事实",
        "主角在草稿里临时断了一条手臂",
        1,
        EpistemicLayer::WorldFact,
        vec![],
    );
    let draft_cand = store
        .propose_delta(StateDeltaProposal {
            title: "草稿误写测试".to_owned(),
            proposer_role: "continuity".to_owned(),
            story_seq: 1,
            write_origin: WriteOrigin::Draft,
            author_instruction_excerpt: None,
            nodes_to_add: vec![draft_node],
            edges_to_add: Vec::new(),
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    assert!(draft_cand
        .precheck_conflicts
        .iter()
        .any(|c| c.code == "DRAFT_CANON_WRITE_FORBIDDEN" && c.severity == ConflictSeverity::Hard));
    assert!(store.commit_candidate(&draft_cand.id, None).is_err());

    // 2. FinalizedProse write pointing to an outline file is hard-blocked
    let mut outline_node = make_node(
        "fact_outline_1",
        NodeKind::WorldChange,
        "大纲未写进正文",
        "大纲里计划第三卷炸毁基地",
        2,
        EpistemicLayer::WorldFact,
        vec![],
    );
    outline_node.source_refs = vec![SourceRef {
        file_path: "outlines/vol3_plan.md".to_owned(),
        chapter: "第3卷大纲".to_owned(),
        section: "s1".to_owned(),
        line_start: Some(1),
        line_end: Some(5),
        content_sha256: "abc".to_owned(),
        excerpt: "计划炸毁基地".to_owned(),
    }];
    let outline_cand = store
        .propose_delta(StateDeltaProposal {
            title: "大纲冒充正文测试".to_owned(),
            proposer_role: "continuity".to_owned(),
            story_seq: 2,
            write_origin: WriteOrigin::FinalizedProse,
            author_instruction_excerpt: None,
            nodes_to_add: vec![outline_node],
            edges_to_add: Vec::new(),
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    assert!(outline_cand
        .precheck_conflicts
        .iter()
        .any(|c| c.code == "FINALIZED_PROSE_SOURCE_REQUIRED" && c.severity == ConflictSeverity::Hard));
    assert!(store.commit_candidate(&outline_cand.id, None).is_err());

    // 3. Upstream role cannot commit finalized_prose canon directly
    let prose_node = make_node(
        "fact_upstream_blocked",
        NodeKind::Event,
        "上游越权写正文正史",
        "林深签署协议",
        3,
        EpistemicLayer::WorldFact,
        vec![],
    );
    let upstream_cand = store
        .propose_delta(StateDeltaProposal {
            title: "上游越权测试".to_owned(),
            proposer_role: "novel-upstream-lead".to_owned(),
            story_seq: 3,
            write_origin: WriteOrigin::FinalizedProse,
            author_instruction_excerpt: None,
            nodes_to_add: vec![prose_node],
            edges_to_add: Vec::new(),
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    assert!(upstream_cand
        .precheck_conflicts
        .iter()
        .any(|c| c.code == "UPSTREAM_CANON_PROSE_WRITE_FORBIDDEN" && c.severity == ConflictSeverity::Hard));
    assert!(store.commit_candidate(&upstream_cand.id, None).is_err());

    // 4. AuthorExplicit bypasses prose source_refs for both WorldFact and AuthorPlan
    let mut explicit_rule = make_node(
        "fact_author_rule",
        NodeKind::WorldChange,
        "作者拍板硬规则",
        "曲率引擎启动后必须冷却72小时",
        1,
        EpistemicLayer::WorldFact,
        vec![],
    );
    explicit_rule.source_refs.clear();
    let mut explicit_plan = make_node(
        "plan_author_twist",
        NodeKind::OpenThread,
        "后期隐藏反转",
        "第80章揭露副舰长是双面卧底",
        1,
        EpistemicLayer::AuthorPlan,
        vec![],
    );
    explicit_plan.source_refs.clear();

    let explicit_cand = store
        .propose_delta(StateDeltaProposal {
            title: "作者主动要求记住".to_owned(),
            proposer_role: "novel-upstream-lead".to_owned(),
            story_seq: 1,
            write_origin: WriteOrigin::AuthorExplicit,
            author_instruction_excerpt: Some("帮我记一下：曲率引擎冷却72小时，另外第80章反转别让写手提前知道".to_owned()),
            nodes_to_add: vec![explicit_rule, explicit_plan],
            edges_to_add: Vec::new(),
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    assert!(explicit_cand.precheck_conflicts.is_empty());
    store.commit_candidate(&explicit_cand.id, Some("author explicit".to_owned())).unwrap();

    // Writer sees the author-explicit WorldFact, but NOT the AuthorPlan twist
    let compiled = compile_working_memory(
        &store,
        CompileCue {
            role: "writer".to_owned(),
            story_seq: 5,
            focus_entities: Vec::new(),
            scene_goal: "曲率引擎冷却与副舰长".to_owned(),
            char_budget: 8000,
            observer_character_id: None,
            allowed_epistemic_layers: None,
        },
    )
    .unwrap();
    let ids: Vec<&str> = compiled
        .packet
        .items
        .iter()
        .map(|i| i.node_id.as_str())
        .collect();
    assert!(ids.contains(&"fact_author_rule"));
    assert!(!ids.contains(&"plan_author_twist"));
}

#[tokio::test]
async fn mcp_role_header_locks_epistemic_view_against_spoofed_role() {
    let tmp = tempfile::tempdir().unwrap();
    let store = JsonlGraphStore::open(tmp.path()).unwrap();

    let mut twist = make_node(
        "plan_locked_twist",
        NodeKind::OpenThread,
        "绝密后期大纲",
        "最终Boss是主角自己",
        1,
        EpistemicLayer::AuthorPlan,
        vec![],
    );
    twist.source_refs.clear();
    let mut fact = make_node(
        "fact_locked_visible",
        NodeKind::WorldChange,
        "公开世界事实",
        "空间站位于L2点",
        1,
        EpistemicLayer::WorldFact,
        vec![],
    );
    fact.source_refs.clear();
    let cand = store
        .propose_delta(StateDeltaProposal {
            title: "初始化隔离数据".to_owned(),
            proposer_role: "novel-upstream-lead".to_owned(),
            story_seq: 1,
            write_origin: WriteOrigin::AuthorExplicit,
            author_instruction_excerpt: Some("记一下设定和后期大纲".to_owned()),
            nodes_to_add: vec![twist, fact],
            edges_to_add: Vec::new(),
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    store.commit_candidate(&cand.id, None).unwrap();

    let state = NovelMemoryState::new(tmp.path().to_path_buf());
    let mut headers = axum::http::HeaderMap::new();
    headers.insert(
        super::api::NOVEL_ROLE_HEADER,
        axum::http::HeaderValue::from_static("writer"),
    );

    // Caller tries to spoof role="architect", but x-agclio-novel-role="writer" overrides it.
    let resp = novel_memory_mcp(
        axum::extract::State(state),
        headers,
        axum::Json(serde_json::json!({
            "jsonrpc": "2.0",
            "id": 99,
            "method": "tools/call",
            "params": {
                "name": "novel_memory_compile",
                "arguments": {
                    "project_path": tmp.path().to_string_lossy(),
                    "role": "architect",
                    "story_seq": 5,
                    "scene_goal": "空间站和最终Boss",
                    "char_budget": 8000
                }
            }
        })),
    )
    .await;

    let body = axum::body::to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
    let v: serde_json::Value = serde_json::from_slice(&body).unwrap();
    let text = v["result"]["content"][0]["text"].as_str().unwrap();
    let payload: serde_json::Value = serde_json::from_str(text).unwrap();
    let packet_ids: Vec<&str> = payload["packet"]["items"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|item| item["node_id"].as_str())
        .collect();
    assert!(packet_ids.contains(&"fact_locked_visible"));
    assert!(!packet_ids.contains(&"plan_locked_twist"));
    assert_eq!(payload["manifest"]["cue"]["role"].as_str(), Some("writer"));
}

#[tokio::test]
async fn author_memory_is_merged_into_leads_and_writers_but_hidden_from_blind_reader() {
    let home = tempfile::tempdir().unwrap();
    let project = tempfile::tempdir().unwrap();

    // Seed cross-book author writing preferences in both default and dot namespaces of Agclio's unified memory store
    let global_mem_dir = home.path().join(".antigem").join("memory").join("global");
    std::fs::create_dir_all(&global_mem_dir).unwrap();
    std::fs::write(
        global_mem_dir.join("author-style.md"),
        "---\ndescription: 作者跨书文风偏好与红线\nmode: always\n---\n拒绝翻译腔与说教，保持冷静克制的硬科幻叙事节奏。\n",
    )
    .unwrap();
    let dot_mem_dir = home.path().join(".antigem").join("memory-dot").join("global");
    std::fs::create_dir_all(&dot_mem_dir).unwrap();
    std::fs::write(
        dot_mem_dir.join("dot-author-habit.md"),
        "---\ndescription: 作者在 dot 中沉淀的协作习惯\nmode: always\n---\n每章结尾留一个可验证的物理或信息钩子。\n",
    )
    .unwrap();

    let store = JsonlGraphStore::open(project.path()).unwrap();
    let mut fact = make_node(
        "fact_author_bridge",
        NodeKind::WorldChange,
        "轨道站编号",
        "前哨站编号为L2-09",
        1,
        EpistemicLayer::WorldFact,
        vec![],
    );
    fact.source_refs.clear();
    let mut twist = make_node(
        "plan_author_bridge",
        NodeKind::OpenThread,
        "隐藏反转",
        "站长是克隆体",
        1,
        EpistemicLayer::AuthorPlan,
        vec![],
    );
    twist.source_refs.clear();
    let cand = store
        .propose_delta(StateDeltaProposal {
            title: "作者与作品双层记忆测试".to_owned(),
            proposer_role: "novel-upstream-lead".to_owned(),
            story_seq: 1,
            write_origin: WriteOrigin::AuthorExplicit,
            author_instruction_excerpt: Some("记一下轨道站编号和后期反转".to_owned()),
            nodes_to_add: vec![fact, twist],
            edges_to_add: Vec::new(),
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    store.commit_candidate(&cand.id, None).unwrap();

    let state = NovelMemoryState::with_home(project.path().to_path_buf(), home.path().to_path_buf());

    // 1. Writer gets cross-book author_memory_context AND WorldFact, but NOT AuthorPlan
    let writer_resp = novel_memory_mcp(
        axum::extract::State(state.clone()),
        axum::http::HeaderMap::new(),
        axum::Json(serde_json::json!({
            "jsonrpc": "2.0",
            "id": 101,
            "method": "tools/call",
            "params": {
                "name": "novel_memory_compile",
                "arguments": {
                    "project_path": project.path().to_string_lossy(),
                    "role": "writer",
                    "story_seq": 5,
                    "scene_goal": "轨道站与叙事节奏",
                    "char_budget": 8000
                }
            }
        })),
    )
    .await;
    let writer_body = axum::body::to_bytes(writer_resp.into_body(), 1024 * 1024).await.unwrap();
    let writer_v: serde_json::Value = serde_json::from_slice(&writer_body).unwrap();
    let writer_payload: serde_json::Value =
        serde_json::from_str(writer_v["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    let author_ctx = writer_payload["packet"]["author_memory_context"].as_str().unwrap_or("");
    assert!(author_ctx.contains("拒绝翻译腔与说教"), "expected default author memory in writer packet, got: {author_ctx}");
    assert!(author_ctx.contains("物理或信息钩子"), "expected dot author memory in writer packet, got: {author_ctx}");
    let writer_ids: Vec<&str> = writer_payload["packet"]["items"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|i| i["node_id"].as_str())
        .collect();
    assert!(writer_ids.contains(&"fact_author_bridge"));
    assert!(!writer_ids.contains(&"plan_author_bridge"));

    // 2. Blind reader gets NO author_memory_context (pure blind reading)
    let reader_resp = novel_memory_mcp(
        axum::extract::State(state),
        axum::http::HeaderMap::new(),
        axum::Json(serde_json::json!({
            "jsonrpc": "2.0",
            "id": 102,
            "method": "tools/call",
            "params": {
                "name": "novel_memory_compile",
                "arguments": {
                    "project_path": project.path().to_string_lossy(),
                    "role": "blind_reader",
                    "story_seq": 5,
                    "scene_goal": "轨道站",
                    "char_budget": 8000
                }
            }
        })),
    )
    .await;
    let reader_body = axum::body::to_bytes(reader_resp.into_body(), 1024 * 1024).await.unwrap();
    let reader_v: serde_json::Value = serde_json::from_slice(&reader_body).unwrap();
    let reader_payload: serde_json::Value =
        serde_json::from_str(reader_v["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert!(reader_payload["packet"].get("author_memory_context").is_none());
}
