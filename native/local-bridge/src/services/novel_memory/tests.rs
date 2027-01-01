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

pub(super) fn make_node(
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

pub(super) fn make_edge(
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
            story_package_id: None,
            manifest_id: None,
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
            story_package_id: None,
            manifest_id: None,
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
        let anchor = store.create_stage_anchor("第一卷前12章锚点", 12, None).unwrap();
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
            story_package_id: None,
            manifest_id: None,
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

#[tokio::test]
async fn memory_keeper_hybrid_curation_acl_and_three_pillar_workspace_lineage() {
    use super::api::NOVEL_ROLE_HEADER;
    use axum::http::HeaderValue;

    let project = TempDir::new().unwrap();
    let store = JsonlGraphStore::open(project.path()).unwrap();

    // Seed canon: 1 past WorldFact, 1 past ReaderKnown, 1 AuthorPlan twist, 1 future WorldFact
    let past_fact = make_node(
        "evt_ch02_airlock",
        NodeKind::Event,
        "气闸门手动锁死",
        "林深在第2章手动锁死了B区气闸门，留下金属划痕。",
        2,
        EpistemicLayer::WorldFact,
        vec!["ent_linshen"],
    );
    let past_reader = make_node(
        "evt_ch03_signal",
        NodeKind::ReaderState,
        "异常脉冲信号",
        "读者已知L2-09观测站收到了来自背面的重复脉冲。",
        3,
        EpistemicLayer::ReaderKnown,
        vec!["ent_linshen"],
    );
    let mut twist = make_node(
        "plan_ch40_betrayal",
        NodeKind::OpenThread,
        "第40章背叛计划",
        "作者计划第40章让副舰长反水，写手绝不能提前获知。",
        3,
        EpistemicLayer::AuthorPlan,
        vec!["ent_linshen"],
    );
    twist.source_refs.clear();
    let future_fact = make_node(
        "evt_ch10_collapse",
        NodeKind::Event,
        "第10章轨道坠落",
        "第10章观测站失稳坠落。",
        10,
        EpistemicLayer::WorldFact,
        vec!["ent_linshen"],
    );

    let seed_cand = store
        .propose_delta(StateDeltaProposal {
            title: "初始化测试正史".to_owned(),
            proposer_role: "author".to_owned(),
            story_seq: 10,
            write_origin: WriteOrigin::AuthorExplicit,
            author_instruction_excerpt: Some("seed test canon".to_owned()),
            nodes_to_add: vec![past_fact, past_reader, twist, future_fact],
            edges_to_add: Vec::new(),
            node_ids_to_resolve: Vec::new(),
        })
        .unwrap();
    store.commit_candidate(&seed_cand.id, None).unwrap();

    let state = NovelMemoryState::new(project.path().to_path_buf());
    let proj_str = project.path().to_string_lossy().to_string();

    let call_mcp = |role: &str, name: &str, args: Value| {
        let state = state.clone();
        let role = role.to_owned();
        let name = name.to_owned();
        async move {
            let mut headers = HeaderMap::new();
            headers.insert(NOVEL_ROLE_HEADER, HeaderValue::from_str(&role).unwrap());
            let resp = novel_memory_mcp(
                State(state),
                headers,
                Json(json!({
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "tools/call",
                    "params": { "name": name, "arguments": args }
                })),
            )
            .await;
            let body = to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
            let v: Value = serde_json::from_slice(&body).unwrap();
            let is_err = v["result"]["isError"].as_bool().unwrap_or(false);
            let text = v["result"]["content"][0]["text"]
                .as_str()
                .unwrap_or("")
                .to_owned();
            (is_err, text)
        }
    };

    // 1. Upstream Lead records a StoryPackage Draft, but CANNOT self-approve it.
    let (is_err, text) = call_mcp(
        "novel-upstream-lead",
        "novel_memory_record_artifact",
        json!({
            "project_path": proj_str,
            "kind": "story_package",
            "title": "第5章故事包",
            "producer_role": "spoofed_role",
            "story_seq": 5,
            "content": "本章目标：林深检查气闸门划痕并发现异常信号源头。"
        }),
    )
    .await;
    assert!(!is_err, "upstream record_artifact failed: {text}");
    let pkg: Value = serde_json::from_str(&text).unwrap();
    let pkg_id = pkg["id"].as_str().unwrap().to_owned();
    assert_eq!(pkg["producer_role"], "novel-upstream-lead");
    assert_eq!(pkg["status"], "draft");

    let (is_err, err_msg) = call_mcp(
        "novel-upstream-lead",
        "novel_memory_approve_artifact",
        json!({ "project_path": proj_str, "artifact_id": pkg_id }),
    )
    .await;
    assert!(is_err, "upstream must not self-approve StoryPackage");
    assert!(err_msg.contains("not authorized"));

    // 1b. Memory Keeper CANNOT bind an unapproved Draft StoryPackage to prepare_candidates.
    let (is_err, err_msg) = call_mcp(
        "novel-memory-keeper",
        "novel_memory_prepare_candidates",
        json!({
            "project_path": proj_str,
            "role": "writer",
            "story_seq": 5,
            "focus_entities": ["ent_linshen"],
            "story_package_id": pkg_id
        }),
    )
    .await;
    assert!(is_err, "unapproved Draft StoryPackage must be rejected");
    assert!(err_msg.contains("AuthorApproved"));

    // 2. Author approves the StoryPackage.
    let (is_err, text) = call_mcp(
        "author",
        "novel_memory_approve_artifact",
        json!({
            "project_path": proj_str,
            "artifact_id": pkg_id,
            "approval_note": "批准开写第5章"
        }),
    )
    .await;
    assert!(!is_err, "author approve_artifact failed: {text}");
    let approved_pkg: Value = serde_json::from_str(&text).unwrap();
    assert_eq!(approved_pkg["status"], "author_approved");

    // 3. Memory Keeper runs Phase 1 (prepare_candidates) for target role `writer` at story_seq=5.
    let (is_err, text) = call_mcp(
        "novel-memory-keeper",
        "novel_memory_prepare_candidates",
        json!({
            "project_path": proj_str,
            "role": "writer",
            "story_seq": 5,
            "focus_entities": ["ent_linshen"],
            "scene_goal": "检查气闸门划痕",
            "char_budget": 3000,
            "story_package_id": pkg_id
        }),
    )
    .await;
    assert!(!is_err, "prepare_candidates failed: {text}");
    let pool: Value = serde_json::from_str(&text).unwrap();
    let pool_id = pool["pool_id"].as_str().unwrap().to_owned();
    let cand_ids: Vec<&str> = pool["candidates"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|c| c["node_id"].as_str())
        .collect();
    assert!(cand_ids.contains(&"evt_ch02_airlock"));
    assert!(cand_ids.contains(&"evt_ch03_signal"));
    assert!(!cand_ids.contains(&"plan_ch40_betrayal"), "AuthorPlan must be blocked from writer pool");
    assert!(!cand_ids.contains(&"evt_ch10_collapse"), "Future node must be blocked from writer pool");
    assert!(pool.get("forbidden_entries").is_none(), "forbidden metadata must be hidden from model view");
    assert_eq!(pool["forbidden_count"], 2);

    // 4. Security check: Memory Keeper CANNOT smuggle a forbidden/future node into finalize_packet.
    let (is_err, err_msg) = call_mcp(
        "novel-memory-keeper",
        "novel_memory_finalize_packet",
        json!({
            "project_path": proj_str,
            "pool_id": pool_id,
            "curator_role": "novel-memory-keeper",
            "selections": [
                { "node_id": "plan_ch40_betrayal", "tier": "PRIMARY", "reason": "smuggle attempt" }
            ]
        }),
    )
    .await;
    assert!(is_err, "smuggling forbidden node must fail");
    assert!(err_msg.contains("not in legal candidate pool"));

    // 5. Memory Keeper finalizes a clean curated packet for Writer.
    let (is_err, text) = call_mcp(
        "novel-memory-keeper",
        "novel_memory_finalize_packet",
        json!({
            "project_path": proj_str,
            "pool_id": pool_id,
            "curator_role": "spoofed",
            "selections": [
                {
                    "node_id": "evt_ch02_airlock",
                    "tier": "PRIMARY",
                    "reason": "直接关联本章气闸门检查",
                    "condensed_summary": "林深第2章手锁B区气闸门并留划痕。"
                }
            ],
            "suppressions": [
                { "node_id": "evt_ch03_signal", "reason": "本章暂不展开脉冲信号细节" }
            ]
        }),
    )
    .await;
    assert!(!is_err, "finalize_packet failed: {text}");
    let finalized: Value = serde_json::from_str(&text).unwrap();
    let manifest_id = finalized["packet"]["manifest_id"].as_str().unwrap().to_owned();
    assert_eq!(finalized["packet"]["curator_role"], "novel-memory-keeper");
    assert_eq!(finalized["packet"]["story_package_id"], pkg_id);
    assert_eq!(finalized["packet"]["items"].as_array().unwrap().len(), 1);
    assert_eq!(
        finalized["packet"]["items"][0]["summary"],
        "林深第2章手锁B区气闸门并留划痕。"
    );
    assert_eq!(finalized["manifest"]["suppressed_count"], 1);
    assert_eq!(finalized["manifest"]["forbidden_count"], 2);

    // 6. Downstream Lead records finalized ChapterDraft linked to manifest_id and StoryPackage.
    let (is_err, text) = call_mcp(
        "novel-downstream-lead",
        "novel_memory_record_artifact",
        json!({
            "project_path": proj_str,
            "kind": "chapter_draft",
            "title": "第5章定稿",
            "producer_role": "novel-downstream-lead",
            "story_seq": 5,
            "content": "林深蹲在B区气闸门前，指腹摩挲着那道新鲜的划痕。",
            "derived_from": [pkg_id],
            "manifest_id": manifest_id
        }),
    )
    .await;
    assert!(!is_err, "downstream record_artifact failed: {text}");

    // 7. Writer is strictly read-only and blocked from proposing deltas or artifacts.
    let (is_err, err_msg) = call_mcp(
        "writer",
        "novel_memory_propose_delta",
        json!({
            "project_path": proj_str,
            "title": "写手越权写记忆",
            "proposer_role": "writer",
            "story_seq": 5
        }),
    )
    .await;
    assert!(is_err, "writer must be blocked from propose_delta");
    assert!(err_msg.contains("not authorized"));

    // 7b. Writer & blind_reader are also blocked from raw trace & workspace artifact listing (anti-spoiler).
    let (is_err, err_msg) = call_mcp(
        "writer",
        "novel_memory_list_artifacts",
        json!({ "project_path": proj_str }),
    )
    .await;
    assert!(is_err, "writer must be blocked from listing upstream StoryPackages");
    assert!(err_msg.contains("not authorized"));

    let (is_err, err_msg) = call_mcp(
        "blind_reader",
        "novel_memory_trace",
        json!({ "project_path": proj_str, "node_id": "plan_ch40_betrayal" }),
    )
    .await;
    assert!(is_err, "blind_reader must be blocked from raw node trace");
    assert!(err_msg.contains("not authorized"));

    // 8. Memory Keeper proposes finalized-prose delta, CANNOT self-commit; Author commits cleanly.
    let new_node = make_node(
        "evt_ch05_scratch_clue",
        NodeKind::Event,
        "发现二次撬动痕迹",
        "林深确认气闸门划痕旁出现了新的二次撬动痕迹。",
        5,
        EpistemicLayer::WorldFact,
        vec!["ent_linshen"],
    );
    let (is_err, text) = call_mcp(
        "novel-memory-keeper",
        "novel_memory_propose_delta",
        json!({
            "project_path": proj_str,
            "title": "第5章定稿增量拆解",
            "proposer_role": "novel-memory-keeper",
            "story_seq": 5,
            "write_origin": "finalized_prose",
            "nodes_to_add": [new_node]
        }),
    )
    .await;
    assert!(!is_err, "memory keeper propose_delta failed: {text}");
    let cand: Value = serde_json::from_str(&text).unwrap();
    let cand_id = cand["id"].as_str().unwrap().to_owned();

    let (is_err, err_msg) = call_mcp(
        "novel-memory-keeper",
        "novel_memory_commit",
        json!({ "project_path": proj_str, "candidate_id": cand_id }),
    )
    .await;
    assert!(is_err, "memory keeper must NOT self-commit canon");
    assert!(err_msg.contains("not authorized"));

    let (is_err, text) = call_mcp(
        "author",
        "novel_memory_commit",
        json!({
            "project_path": proj_str,
            "candidate_id": cand_id,
            "review_note": "作者确认入库"
        }),
    )
    .await;
    assert!(!is_err, "author commit failed: {text}");
    let committed: Value = serde_json::from_str(&text).unwrap();
    assert_eq!(committed["status"], "committed");

    // 9. Memory Keeper creates a narrative StageAnchor summarizing up to chapter 5.
    let (is_err, text) = call_mcp(
        "novel-memory-keeper",
        "novel_memory_stage_anchor",
        json!({
            "project_path": proj_str,
            "label": "第一卷前5章锚点",
            "up_to_story_seq": 5,
            "narrative_summary": "林深发现气闸门二次撬动痕迹，观测站内鬼悬念正式建立。"
        }),
    )
    .await;
    assert!(!is_err, "stage_anchor failed: {text}");
    let anchor: Value = serde_json::from_str(&text).unwrap();
    assert_eq!(
        anchor["narrative_summary"],
        "林深发现气闸门二次撬动痕迹，观测站内鬼悬念正式建立。"
    );
}

#[tokio::test]
async fn full_memory_chain_curated_handoff_prose_sync_inbox_evidence_and_isolation() {
    let dir = TempDir::new().unwrap();
    let project_root = dir.path().join("book_chain");
    std::fs::create_dir_all(project_root.join("chapters")).unwrap();
    let ch1_path = project_root.join("chapters").join("ch01.md");
    std::fs::write(&ch1_path, "Chapter 1: Lin signed the black-box pact in the rain.").unwrap();

    let state = NovelMemoryState::new(dir.path().to_path_buf());
    let proj_str = project_root.to_string_lossy().to_string();

    let call = |role: Option<&str>, name: &str, mut args: Value| {
        let state = state.clone();
        let proj = proj_str.clone();
        let role = role.map(str::to_owned);
        let name = name.to_owned();
        async move {
            args.as_object_mut()
                .unwrap()
                .insert("project_path".to_owned(), json!(proj));
            let mut headers = HeaderMap::new();
            if let Some(r) = role {
                headers.insert("x-agclio-novel-role", r.parse().unwrap());
            }
            let resp = novel_memory_mcp(
                State(state),
                headers,
                Json(json!({
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "tools/call",
                    "params": { "name": name, "arguments": args }
                })),
            )
            .await;
            let body = axum::body::to_bytes(resp.into_body(), 2 * 1024 * 1024)
                .await
                .unwrap();
            let v: Value = serde_json::from_slice(&body).unwrap();
            let is_err = v
                .pointer("/result/isError")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let text = v
                .pointer("/result/content/0/text")
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_owned();
            (is_err, text)
        }
    };

    // 1. Sync finalized ch01.md via novel-memory-keeper -> needs_extraction = true
    let (err, sync1_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_sync_prose_file",
        json!({ "file_path": "chapters/ch01.md", "story_seq": 1, "chapter_label": "Ch1" }),
    )
    .await;
    assert!(!err, "sync1 failed: {sync1_raw}");
    let sync1: ProseSyncReport = serde_json::from_str(&sync1_raw).unwrap();
    assert!(sync1.needs_extraction);
    assert!(sync1.stale_node_ids.is_empty());

    // 2. Propose + commit Ch1 decision, Ch12 consequence, Ch12 author_exemption, and a future Ch20 canary
    let (err, prop_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_propose_delta",
        json!({
            "title": "Ch1 pact + Ch12 consequence + Ch20 future secret",
            "proposer_role": "novel-memory-keeper",
            "story_seq": 12,
            "write_origin": "finalized_prose",
            "nodes_to_add": [
                {
                    "id": "n_ch1_pact",
                    "kind": "event",
                    "title": "Lin signed black-box pact",
                    "summary": "Lin agreed to the black-box pact in the rain.",
                    "story_seq": 1,
                    "epistemic_layer": "world_fact",
                    "source_refs": [{
                        "file_path": "chapters/ch01.md",
                        "chapter": "Ch1",
                        "content_sha256": sync1.content_sha256,
                        "excerpt": "Lin signed the black-box pact"
                    }]
                },
                {
                    "id": "n_ch12_fallout",
                    "kind": "belief",
                    "title": "Lin believes pact was a trap",
                    "summary": "Lin now suspects the black-box pact was rigged by HQ.",
                    "story_seq": 12,
                    "epistemic_layer": "char_belief:lin",
                    "source_refs": [{ "file_path": "chapters/ch12.md", "chapter": "Ch12", "excerpt": "rigged" }]
                },
                {
                    "id": "n_ch12_exemption",
                    "kind": "author_exemption",
                    "title": "Intentional timeline ellipsis",
                    "summary": "Author intentionally skipped the 3-day transit.",
                    "story_seq": 12,
                    "epistemic_layer": "world_fact",
                    "source_refs": [{ "file_path": "chapters/ch12.md", "chapter": "Ch12", "excerpt": "three days later" }]
                },
                {
                    "id": "n_ch20_canary",
                    "kind": "event",
                    "title": "CANARY_SECRET_BETRAYAL",
                    "summary": "Future twist: CANARY_SECRET_BETRAYAL in Ch20.",
                    "story_seq": 20,
                    "epistemic_layer": "author_plan",
                    "source_refs": [{ "file_path": "outline.md", "chapter": "Ch20", "excerpt": "canary" }]
                }
            ],
            "edges_to_add": [
                {
                    "id": "e_pact_fallout",
                    "kind": "causes",
                    "from_id": "n_ch1_pact",
                    "to_id": "n_ch12_fallout",
                    "story_seq": 12,
                    "epistemic_layer": "world_fact",
                    "confirmation": "canon_confirmed",
                    "rationale": "Ch1 pact triggered Ch12 suspicion"
                }
            ]
        }),
    )
    .await;
    assert!(!err, "propose failed: {prop_raw}");
    let cand: StateDeltaCandidate = serde_json::from_str(&prop_raw).unwrap();
    let (err, commit_raw) = call(
        Some("author"),
        "novel_memory_commit",
        json!({ "candidate_id": cand.id }),
    )
    .await;
    assert!(!err, "commit failed: {commit_raw}");

    // 3. Approve StoryPackage, prepare pool, finalize curated packet for writer (POV=lin)
    let (err, pkg_raw) = call(
        Some("novel-upstream-lead"),
        "novel_memory_record_artifact",
        json!({
            "kind": "story_package",
            "title": "Ch12 Story Package",
            "producer_role": "novel-upstream-lead",
            "story_seq": 12,
            "content": "Lin confronts HQ over the pact."
        }),
    )
    .await;
    assert!(!err, "record pkg failed: {pkg_raw}");
    let pkg: WorkspaceArtifact = serde_json::from_str(&pkg_raw).unwrap();

    let (err, _) = call(
        Some("author"),
        "novel_memory_approve_artifact",
        json!({ "artifact_id": pkg.id }),
    )
    .await;
    assert!(!err);

    let (err, pool_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_prepare_candidates",
        json!({
            "role": "writer",
            "story_seq": 12,
            "focus_entities": ["Lin"],
            "scene_goal": "Lin confronts HQ over the black-box pact",
            "observer_character_id": "lin",
            "story_package_id": pkg.id
        }),
    )
    .await;
    assert!(!err, "prepare pool failed: {pool_raw}");
    let pool: CandidatePool = serde_json::from_str(&pool_raw).unwrap();

    let (err, fin_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_finalize_packet",
        json!({
            "pool_id": pool.pool_id,
            "curator_role": "novel-memory-keeper",
            "selections": [
                {
                    "node_id": "n_ch1_pact",
                    "tier": "PRIMARY",
                    "reason": "core causal origin",
                    "condensed_summary": "CURATED: Lin signed the black-box pact in Ch1."
                },
                {
                    "node_id": "n_ch12_fallout",
                    "tier": "PRIMARY",
                    "reason": "active POV belief"
                }
            ]
        }),
    )
    .await;
    assert!(!err, "finalize failed: {fin_raw}");
    let finalized: CompileResult = serde_json::from_str(&fin_raw).unwrap();
    assert_eq!(finalized.packet.delivery_mode, PacketDeliveryMode::CuratedHandoff);

    // 4. novel-downstream-lead calls novel_memory_compile -> automatically receives curated handoff!
    let (err, delivered_raw) = call(
        Some("novel-downstream-lead"),
        "novel_memory_compile",
        json!({
            "role": "novel-downstream-lead",
            "story_seq": 12,
            "observer_character_id": "lin",
            "story_package_id": pkg.id
        }),
    )
    .await;
    assert!(!err, "compile handoff failed: {delivered_raw}");
    let delivered: CompileResult = serde_json::from_str(&delivered_raw).unwrap();
    assert_eq!(delivered.packet.delivery_mode, PacketDeliveryMode::CuratedHandoff);
    assert_eq!(delivered.packet.manifest_id, finalized.packet.manifest_id);
    assert!(delivered
        .packet
        .items
        .iter()
        .any(|i| i.summary.starts_with("CURATED:")));

    // Cross-role ACL: blind_reader trying to fetch writer's curated manifest_id must be rejected!
    let (cross_err, cross_msg) = call(
        Some("blind_reader"),
        "novel_memory_compile",
        json!({
            "role": "blind_reader",
            "story_seq": 12,
            "manifest_id": finalized.packet.manifest_id
        }),
    )
    .await;
    assert!(cross_err, "blind_reader must not load writer curated packet: {cross_msg}");

    // Cross-POV & Cross-Time isolation on curated packets (both auto-lookup and explicit manifest_id)
    let (pov_err, _) = call(
        Some("novel-downstream-lead"),
        "novel_memory_compile",
        json!({
            "role": "novel-downstream-lead",
            "story_seq": 12,
            "observer_character_id": "chen",
            "manifest_id": finalized.packet.manifest_id
        }),
    )
    .await;
    assert!(pov_err, "different POV must not load Lin's curated manifest_id");

    let (time_err, _) = call(
        Some("novel-downstream-lead"),
        "novel_memory_compile",
        json!({
            "role": "novel-downstream-lead",
            "story_seq": 5,
            "observer_character_id": "lin",
            "manifest_id": finalized.packet.manifest_id
        }),
    )
    .await;
    assert!(time_err, "earlier story_seq must not load Ch12 curated manifest_id");

    let (err, no_pov_raw) = call(
        Some("novel-downstream-lead"),
        "novel_memory_compile",
        json!({
            "role": "novel-downstream-lead",
            "story_seq": 12,
            "story_package_id": pkg.id
        }),
    )
    .await;
    assert!(!err, "no-POV compile failed: {no_pov_raw}");
    let no_pov: CompileResult = serde_json::from_str(&no_pov_raw).unwrap();
    assert_eq!(
        no_pov.packet.delivery_mode,
        PacketDeliveryMode::DeterministicFallback,
        "no-POV compile must not silently receive Lin's POV curated packet"
    );

    // 5. Future-leak & canary isolation verification passes on clean curated packet
    let (err, audit_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_verify_isolation",
        json!({
            "manifest_id": finalized.packet.manifest_id,
            "canary_substrings": ["CANARY_SECRET_BETRAYAL"]
        }),
    )
    .await;
    assert!(!err, "verify isolation failed: {audit_raw}");
    let audit: IsolationAuditReport = serde_json::from_str(&audit_raw).unwrap();
    assert!(audit.passed, "expected clean isolation audit, got {:?}", audit.violations);
    assert_eq!(audit.checked_items, 2);

    // 6. Cross-chapter multi-hop evidence query (Ch1 -> Ch12 + exemption)
    let (err, ev_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_query_evidence",
        json!({
            "entities": ["n_ch1_pact"],
            "query_text": "ellipsis",
            "up_to_story_seq": 12,
            "max_hops": 2
        }),
    )
    .await;
    assert!(!err, "query_evidence failed: {ev_raw}");
    let ev: EvidenceQueryReport = serde_json::from_str(&ev_raw).unwrap();
    assert!(ev.nodes.iter().any(|n| n.id == "n_ch1_pact"));
    assert!(ev.nodes.iter().any(|n| n.id == "n_ch12_fallout"));
    assert!(ev.exemption_ids.contains(&"n_ch12_exemption".to_owned()));
    assert!(!ev.nodes.iter().any(|n| n.id == "n_ch20_canary"));

    // Restricted roles cannot call query_evidence
    let (down_ev_err, _) = call(
        Some("novel-downstream-lead"),
        "novel_memory_query_evidence",
        json!({ "entities": ["Lin"] }),
    )
    .await;
    assert!(down_ev_err, "novel-downstream-lead must be blocked from query_evidence");

    // 7. Edit ch01.md on disk -> sync_prose_file auto-marks drifted node stale -> inbox surfaces it + anchor_recommended
    std::fs::write(&ch1_path, "Chapter 1 REVISED: Lin tore up the black-box pact.").unwrap();
    let (err, sync2_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_sync_prose_file",
        json!({ "file_path": "chapters/ch01.md", "story_seq": 1 }),
    )
    .await;
    assert!(!err, "sync2 failed: {sync2_raw}");
    let sync2: ProseSyncReport = serde_json::from_str(&sync2_raw).unwrap();
    assert!(sync2.needs_extraction);
    assert_eq!(sync2.stale_node_ids, vec!["n_ch1_pact".to_owned()]);

    let (err, inbox_raw) = call(Some("novel-memory-keeper"), "novel_memory_inbox", json!({})).await;
    assert!(!err, "inbox failed: {inbox_raw}");
    let inbox: MemoryInbox = serde_json::from_str(&inbox_raw).unwrap();
    assert!(inbox.stale_nodes.iter().any(|n| n.node_id == "n_ch1_pact"));
    assert!(inbox.anchor_recommended, "latest_story_seq=20 >= last_anchor(0)+10 should recommend anchor");

    // 8. Close completed StoryPackage artifact
    let (err, closed_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_close_artifact",
        json!({ "artifact_id": pkg.id, "status": "archived", "note": "Ch12 completed" }),
    )
    .await;
    assert!(!err, "close artifact failed: {closed_raw}");
    let closed: WorkspaceArtifact = serde_json::from_str(&closed_raw).unwrap();
    assert_eq!(closed.status, WorkspaceArtifactStatus::Archived);

    // 9. Post-drift guard: stale curated packet is neither auto-delivered nor accepted by manifest_id,
    //    and verify_isolation detects live-store drift; downstream-lead cannot close artifacts or probe manifests.
    let (stale_mid_err, _) = call(
        Some("novel-downstream-lead"),
        "novel_memory_compile",
        json!({
            "role": "novel-downstream-lead",
            "story_seq": 12,
            "observer_character_id": "lin",
            "manifest_id": finalized.packet.manifest_id
        }),
    )
    .await;
    assert!(stale_mid_err, "stale curated packet must be rejected when loaded by manifest_id");

    let (err, post_drift_raw) = call(
        Some("novel-downstream-lead"),
        "novel_memory_compile",
        json!({
            "role": "novel-downstream-lead",
            "story_seq": 12,
            "observer_character_id": "lin",
            "story_package_id": pkg.id
        }),
    )
    .await;
    assert!(!err, "post-drift compile failed: {post_drift_raw}");
    let post_drift: CompileResult = serde_json::from_str(&post_drift_raw).unwrap();
    assert_eq!(
        post_drift.packet.delivery_mode,
        PacketDeliveryMode::DeterministicFallback,
        "stale curated packet must be skipped in favor of fresh fallback"
    );
    assert!(!post_drift.packet.items.iter().any(|i| i.node_id == "n_ch1_pact"));

    let (err, drift_audit_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_verify_isolation",
        json!({ "manifest_id": finalized.packet.manifest_id }),
    )
    .await;
    assert!(!err, "post-drift verify failed: {drift_audit_raw}");
    let drift_audit: IsolationAuditReport = serde_json::from_str(&drift_audit_raw).unwrap();
    assert!(!drift_audit.passed, "verify_isolation must flag live-store stale drift");

    let (down_close_err, _) = call(
        Some("novel-downstream-lead"),
        "novel_memory_close_artifact",
        json!({ "artifact_id": pkg.id, "status": "archived" }),
    )
    .await;
    assert!(down_close_err, "novel-downstream-lead must not close workspace artifacts");

    let (down_verify_err, _) = call(
        Some("novel-downstream-lead"),
        "novel_memory_verify_isolation",
        json!({ "manifest_id": finalized.packet.manifest_id }),
    )
    .await;
    assert!(down_verify_err, "novel-downstream-lead must not probe arbitrary manifests via verify_isolation");
}

#[tokio::test]
async fn test_lean_post_prose_ledgers_anti_bloat_time_travel_and_pov_isolation() {
    let dir = tempfile::tempdir().unwrap();
    let proj = dir.path().join("second_answer");
    std::fs::create_dir_all(&proj).unwrap();
    let state = NovelMemoryState::new(dir.path().to_path_buf());

    let call = |role: Option<&'static str>, tool: &'static str, mut args: serde_json::Value| {
        let st = state.clone();
        let proj_path = proj.to_string_lossy().to_string();
        async move {
            args.as_object_mut()
                .unwrap()
                .insert("project_path".to_owned(), serde_json::json!(proj_path));
            let mut headers = axum::http::HeaderMap::new();
            if let Some(r) = role {
                headers.insert("x-agclio-novel-role", r.parse().unwrap());
            }
            let resp = novel_memory_mcp(
                axum::extract::State(st),
                headers,
                axum::Json(serde_json::json!({
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "tools/call",
                    "params": { "name": tool, "arguments": args }
                })),
            )
            .await;
            let bytes = axum::body::to_bytes(resp.into_body(), usize::MAX).await.unwrap();
            let v: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
            let is_err = v["result"]["isError"].as_bool().unwrap_or(false);
            let text = v["result"]["content"][0]["text"].as_str().unwrap_or("").to_owned();
            (is_err, text)
        }
    };

    // 1. Anti-bloat guard: reject >200 char setting-doc dump into foreshadowing cue
    let huge_text = "设定".repeat(120); // 240 chars > MAX_COMPACT_FIELD_CHARS (200)
    let (err, msg) = call(
        Some("novel-memory-keeper"),
        "novel_memory_record_foreshadowing",
        serde_json::json!({
            "kind": "explicit_promise",
            "cue": huge_text,
            "entity_ids": ["zhang_yudu"],
            "story_seq": 1
        }),
    )
    .await;
    assert!(err, "must reject bloated >200 char foreshadowing cue");
    assert!(msg.contains("anti-bloat guard"), "unexpected error: {msg}");

    // 2. Plant foreshadowing at seq 1, echo at seq 4, pay off at seq 10
    let (err, f1_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_record_foreshadowing",
        serde_json::json!({
            "id": "fsh_jixin",
            "kind": "explicit_promise",
            "cue": "父亲留下的机心缺了一枚原始编号铭牌",
            "entity_ids": ["zhang_yudu", "jixin"],
            "story_seq": 1
        }),
    )
    .await;
    assert!(!err, "plant failed: {f1_raw}");
    let f1: ForeshadowingThread = serde_json::from_str(&f1_raw).unwrap();
    assert_eq!(f1.status, ForeshadowingStatus::Open);

    let (err, f1_echo_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_record_foreshadowing",
        serde_json::json!({
            "id": "fsh_jixin",
            "story_seq": 4,
            "record_echo": true
        }),
    )
    .await;
    assert!(!err, "echo failed: {f1_echo_raw}");
    let f1_echo: ForeshadowingThread = serde_json::from_str(&f1_echo_raw).unwrap();
    assert_eq!(f1_echo.status, ForeshadowingStatus::Advanced);
    assert_eq!(f1_echo.echo_count, 1);
    assert_eq!(f1_echo.last_echo_seq, 4);

    let (err, f1_paid_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_record_foreshadowing",
        serde_json::json!({
            "id": "fsh_jixin",
            "story_seq": 10,
            "status": "paid_off",
            "payoff_note": "确认为父亲私造赠礼，并非天枢后门钥匙"
        }),
    )
    .await;
    assert!(!err, "pay_off failed: {f1_paid_raw}");
    let f1_paid: ForeshadowingThread = serde_json::from_str(&f1_paid_raw).unwrap();
    assert_eq!(f1_paid.status, ForeshadowingStatus::PaidOff);
    assert_eq!(f1_paid.payoff_seq, Some(10));

    // Time-travel query at seq 5 must still see fsh_jixin as Advanced (NOT PaidOff!)
    let (err, hist_raw) = call(
        Some("novel-upstream-lead"),
        "novel_memory_list_foreshadowing",
        serde_json::json!({
            "up_to_story_seq": 5,
            "only_open": true
        }),
    )
    .await;
    assert!(!err, "historical list failed: {hist_raw}");
    let hist_list: Vec<ForeshadowingThread> = serde_json::from_str(&hist_raw).unwrap();
    assert_eq!(hist_list.len(), 1);
    assert_eq!(hist_list[0].status, ForeshadowingStatus::Advanced);
    assert_eq!(hist_list[0].payoff_seq, None);

    // 3. Rolling CharacterActiveState + 4 spiral cognitive steps (verify bounded window of 3 in packet)
    let (err, s1_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_update_character_state",
        serde_json::json!({
            "character_id": "zhang_yudu",
            "story_seq": 2,
            "arc_stage": "第一卷阶段1：以为父亲只是临时外派",
            "active_goal": "核对父亲最后一次通讯记录",
            "current_condition": "核心区公寓，精神稳定",
            "cognitive_step": {
                "id": "cog_zy_1",
                "trigger": "父亲失联超过48小时但账户仍有自动扣费",
                "local_conclusion": "大概率是保密项目临时封网",
                "psych_shift": "轻度不安但仍信任制度",
                "transition": "initial"
            }
        }),
    )
    .await;
    assert!(!err, "char state 1 failed: {s1_raw}");

    for (seq, step_id, trans, target, trig, conc, shift) in [
        (3u64, "cog_zy_2", "shakes", "cog_zy_1", "妹妹章绮年早于自己察觉异常", "父亲可能不是普通外派", "侥幸心理开始松动"),
        (4u64, "cog_zy_3", "reframes", "cog_zy_1", "医院记录显示再生血清存在分支失稳", "短期修复有效不等于长期安全", "警惕上升，开始隐瞒手头线索"),
        (5u64, "cog_zy_4", "confirms", "cog_zy_3", "天枢外围人员试图回收病历", "有人在系统性压住致死证据", "决定转入暗线调查"),
    ] {
        let (err, r) = call(
            Some("novel-memory-keeper"),
            "novel_memory_update_character_state",
            serde_json::json!({
                "character_id": "zhang_yudu",
                "story_seq": seq,
                "arc_stage": format!("第一卷阶段{seq}：暗线追查"),
                "last_irreversible_action": format!("第{seq}章关键行动"),
                "cognitive_step": {
                    "id": step_id,
                    "trigger": trig,
                    "local_conclusion": conc,
                    "psych_shift": shift,
                    "transition": trans,
                    "target_step_id": target
                }
            }),
        )
        .await;
        assert!(!err, "char state seq {seq} failed: {r}");
    }

    // Add another character (xu_chengjun) with a secret canary to verify cross-POV isolation
    let (err, xu_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_update_character_state",
        serde_json::json!({
            "character_id": "xu_chengjun",
            "story_seq": 3,
            "arc_stage": "幕后稳控天枢临床数据",
            "active_goal": "CANARY_XU_SECRET_PURGE_ORDER",
            "cognitive_step": {
                "id": "cog_xc_1",
                "trigger": "外圈样本失稳率突破阈值",
                "local_conclusion": "CANARY_XU_PRIVATE_THOUGHT",
                "psych_shift": "冷峻决断",
                "transition": "initial"
            }
        }),
    )
    .await;
    assert!(!err, "xu state failed: {xu_raw}");

    // Verify rolling snapshot has exactly 2 tracked characters (never duplicates)
    let (err, traj_early_raw) = call(
        Some("novel-downstream-lead"),
        "novel_memory_character_trajectory",
        serde_json::json!({
            "character_id": "zhang_yudu",
            "up_to_story_seq": 2
        }),
    )
    .await;
    assert!(!err, "trajectory early failed: {traj_early_raw}");
    let traj_early: CharacterTrajectoryReport = serde_json::from_str(&traj_early_raw).unwrap();
    assert_eq!(traj_early.active_state.unwrap().arc_stage, "第一卷阶段1：以为父亲只是临时外派");
    assert_eq!(traj_early.cognitive_steps.len(), 1);

    // 4. Writer compile at seq 5 for observer=zhang_yudu:
    // - gets ONLY zhang_yudu's state & latest 3 cognitive steps (cog_zy_2, cog_zy_3, cog_zy_4)
    // - NEVER leaks xu_chengjun's secret state/thoughts
    // - gets open foreshadowing fsh_jixin (Advanced at seq 5, NOT PaidOff!)
    let (err, w_comp_raw) = call(
        Some("writer"),
        "novel_memory_compile",
        serde_json::json!({
            "role": "writer",
            "story_seq": 5,
            "focus_entities": ["zhang_yudu", "xu_chengjun"],
            "observer_character_id": "zhang_yudu",
            "scene_goal": "核对病历与机心线索"
        }),
    )
    .await;
    assert!(!err, "writer compile failed: {w_comp_raw}");
    let w_comp: CompileResult = serde_json::from_str(&w_comp_raw).unwrap();
    assert_eq!(w_comp.packet.post_prose_brief.character_states.len(), 1);
    assert_eq!(w_comp.packet.post_prose_brief.character_states[0].character_id, "zhang_yudu");
    assert_eq!(
        w_comp.packet.post_prose_brief.recent_cognitive_steps.len(),
        MAX_BRIEF_COGNITIVE_STEPS,
        "must cap cognitive steps to latest 3 to prevent bloat"
    );
    assert_eq!(w_comp.packet.post_prose_brief.recent_cognitive_steps[0].id, "cog_zy_2");
    assert_eq!(w_comp.packet.post_prose_brief.recent_cognitive_steps[2].id, "cog_zy_4");
    assert_eq!(w_comp.packet.post_prose_brief.open_foreshadowing.len(), 1);
    assert_eq!(w_comp.packet.post_prose_brief.open_foreshadowing[0].status, ForeshadowingStatus::Advanced);

    // Isolation audit with xu_chengjun canaries must PASS
    let (err, audit_raw) = call(
        Some("novel-memory-keeper"),
        "novel_memory_verify_isolation",
        serde_json::json!({
            "manifest_id": w_comp.manifest.manifest_id,
            "canary_substrings": ["CANARY_XU_SECRET_PURGE_ORDER", "CANARY_XU_PRIVATE_THOUGHT"]
        }),
    )
    .await;
    assert!(!err, "isolation audit failed: {audit_raw}");
    let audit: IsolationAuditReport = serde_json::from_str(&audit_raw).unwrap();
    assert!(audit.passed, "expected zero violations, got {:?}", audit.violations);

    // 5. Blind reader at seq 5 must receive ZERO foreshadowing debt & ZERO cross-POV states
    let (err, br_raw) = call(
        Some("blind_reader"),
        "novel_memory_compile",
        serde_json::json!({
            "role": "blind_reader",
            "story_seq": 5,
            "focus_entities": ["zhang_yudu", "xu_chengjun"],
            "scene_goal": "盲读第一卷前五章"
        }),
    )
    .await;
    assert!(!err, "blind_reader compile failed: {br_raw}");
    let br_comp: CompileResult = serde_json::from_str(&br_raw).unwrap();
    assert!(br_comp.packet.post_prose_brief.open_foreshadowing.is_empty());
    assert!(br_comp.packet.post_prose_brief.character_states.is_empty());
    assert!(br_comp.packet.post_prose_brief.recent_cognitive_steps.is_empty());

    // 6. ACL check: writer & downstream-lead cannot mutate post-prose ledgers
    let (err, _) = call(
        Some("writer"),
        "novel_memory_list_foreshadowing",
        serde_json::json!({ "only_open": true }),
    )
    .await;
    assert!(err, "writer must be blocked from novel_memory_list_foreshadowing");

    let (err, _) = call(
        Some("novel-downstream-lead"),
        "novel_memory_update_character_state",
        serde_json::json!({
            "character_id": "zhang_yudu",
            "story_seq": 6,
            "arc_stage": "unauthorized"
        }),
    )
    .await;
    assert!(err, "novel-downstream-lead must be blocked from mutating character_state");
}
