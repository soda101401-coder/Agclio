use super::api::{NovelMemoryState, novel_memory_http, novel_memory_mcp};
use super::compiler::compile_working_memory;
use super::model::*;
use super::store::{JsonlGraphStore, MemoryStore};
use super::tests::{make_edge, make_node};
use axum::Json;
use axum::body::to_bytes;
use axum::extract::{Path as AxumPath, Query, State};
use axum::http::{HeaderMap, Method, StatusCode};
use serde_json::json;
use tempfile::TempDir;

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

    for (chapter, visible, hidden) in [
        (15, "belief_ch07_signal", "belief_ch50_signal"),
        (50, "belief_ch50_signal", "belief_ch07_signal"),
    ] {
        let result = compile_working_memory(
            &store,
            CompileCue {
                role: "writer".into(),
                story_seq: chapter,
                focus_entities: vec!["ent_linshen".into()],
                scene_goal: "信号判定".into(),
                char_budget: 4000,
                allowed_epistemic_layers: None,
                observer_character_id: None,
                story_package_id: None,
                manifest_id: None,
            },
        )
        .unwrap();
        assert!(
            result.packet.items.iter().any(|n| n.node_id == visible),
            "chapter {chapter} lost {visible}"
        );
        assert!(!result.packet.items.iter().any(|n| n.node_id == hidden));
        let anchor = store.create_stage_anchor("historical", chapter, None).unwrap();
        assert!(anchor.active_node_ids.iter().any(|id| id == visible));
        assert!(!anchor.active_node_ids.iter().any(|id| id == hidden));
    }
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
            story_package_id: None,
            manifest_id: None,
        },
    )
    .unwrap();

    let writer_serialized = serde_json::to_string(&writer_res).unwrap();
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
            story_package_id: None,
            manifest_id: None,
        },
    )
    .unwrap();
    let reader_serialized = serde_json::to_string(&reader_res).unwrap();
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
            allowed_epistemic_layers: Some(vec![
                EpistemicLayer::AuthorPlan,
                EpistemicLayer::ReaderKnown,
            ]),
            observer_character_id: Some("ent_linshen".to_owned()),
            story_package_id: None,
            manifest_id: None,
        },
    )
    .unwrap();
    let esc_serialized = serde_json::to_string(&escalation_res).unwrap();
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
        axum::extract::State(state.clone()),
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

    let body = axum::body::to_bytes(resp.into_body(), 1024 * 1024)
        .await
        .unwrap();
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
    assert!(!text.contains("plan_locked_twist") && !text.contains("绝密后期大纲"));
    let manifest_id = payload["packet"]["manifest_id"].as_str().unwrap();
    let persisted = store.load_manifest(manifest_id).unwrap();
    assert!(
        persisted
            .entries
            .iter()
            .any(|e| e.node_id == "plan_locked_twist")
    );
    let inspect = novel_memory_mcp(
        State(state.clone()),
        HeaderMap::new(),
        Json(json!({
            "jsonrpc":"2.0","id":100,"method":"tools/call",
            "params":{"name":"novel_memory_inspect_manifest","arguments":{
                "project_path":tmp.path().to_string_lossy(),"manifest_id":manifest_id}}
        })),
    )
    .await;
    let inspected = to_bytes(inspect.into_body(), 1024 * 1024).await.unwrap();
    assert!(!String::from_utf8_lossy(&inspected).contains("plan_locked_twist"));
    for (method, route, args) in [
        (
            Method::POST,
            "compile",
            json!({"role":"writer","story_seq":5,"scene_goal":"空间站"}),
        ),
        (Method::GET, "manifest", json!({})),
    ] {
        let resp = novel_memory_http(
            State(state.clone()),
            AxumPath(route.into()),
            method,
            Query(
                serde_json::from_value(
                    json!({"project_path":tmp.path().to_string_lossy(),"manifest_id":manifest_id}),
                )
                .unwrap(),
            ),
            serde_json::to_vec(&args).unwrap().into(),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);
        let bytes = to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
        assert!(!String::from_utf8_lossy(&bytes).contains("plan_locked_twist"));
    }
}
