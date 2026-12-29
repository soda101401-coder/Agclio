use super::*;
use agclio_video_plan::{build_plan, Token, TokenKind};

pub(super) fn test_state(dir: &Path) -> VideoStudioState {
    VideoStudioState {
        home_dir: dir.to_path_buf(),
        store_dir: dir.join(".agclio").join("video-studio"),
        ws_hub: WsHub::new(),
        sessions: Arc::new(Mutex::new(HashMap::new())),
        mutations: Arc::new(Mutex::new(HashMap::new())),
        trends_lock: Arc::new(Mutex::new(())),
        bgm_lock: Arc::new(Mutex::new(())),
        host_requests: Some(HostRequests::new("a".repeat(64)).unwrap()),
        jobs: jobs::ExportJobs::default(),
        host_work: Arc::new(AtomicUsize::new(0)),
    }
}

pub(super) async fn seed(state: &VideoStudioState, plan_id: &str) {
    let probe = MediaProbe {
        duration_ms: 8000,
        width: 1080,
        height: 1920,
        fps: 30.0,
        has_audio: true,
        is_hdr: false,
        rotation_degrees: 0,
        file_name: "demo_clip.mp4".to_owned(),
        content_uri: Some("content://demo/1".to_owned()),
    };
    let transcript = Transcript {
        language: "zh".to_owned(),
        tokens: vec![
            Token { id: 1, text: "大家好".to_owned(), start_ms: 100, end_ms: 800, kind: TokenKind::Word, deleted: false, confidence: None, reason: None, timing_accuracy: None },
            Token { id: 2, text: "嗯".to_owned(), start_ms: 900, end_ms: 1200, kind: TokenKind::Filler, deleted: false, confidence: None, reason: None, timing_accuracy: None },
            Token { id: 3, text: "今天聊聊剪辑".to_owned(), start_ms: 2500, end_ms: 4200, kind: TokenKind::Word, deleted: false, confidence: None, reason: None, timing_accuracy: None },
        ],
    };
    let plan = build_plan(plan_id.to_owned(), 1, &probe, &transcript, &EditRequest::default());
    let record = SessionRecord {
        plan_id: plan_id.to_owned(),
        title: None,
        probe,
        assets: Vec::new(),
        transcript,
        asset_transcripts: std::collections::BTreeMap::new(),
        active_version: 1,
        requests: vec![EditRequest::default()],
        versions: vec![plan],
        parent_versions: vec![None],
        shot_cards: Vec::new(),
        shot_sheet: None,
        contact_sheets: Vec::new(),
        updated_at_ms: 1_700_000_000_000,
    };
    save_session(state,record).await.unwrap();
}

#[tokio::test]
async fn mcp_auto_resolves_latest_returns_diff_and_supports_single_call_undo() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state,"vp_test_latest").await;

    let latest_resp = mcp::handle_mcp_tool(&state, json!(1), "video_session", json!({ "action": "latest" })).await;
    let latest_bytes = axum::body::to_bytes(latest_resp.into_body(), 1024 * 1024).await.unwrap();
    let latest_v: Value = serde_json::from_slice(&latest_bytes).unwrap();
    let latest_text = latest_v["result"]["content"][0]["text"].as_str().unwrap();
    assert!(latest_text.contains("vp_test_latest"));
    assert!(latest_text.contains("demo_clip.mp4"));

    let plan_resp = mcp::handle_mcp_tool(
        &state,
        json!(2),
        "video_plan",
        json!({ "style": "tight", "captionPreset": "bold_card", "addCutTokenIds": [1] }),
    )
    .await;
    let plan_bytes = axum::body::to_bytes(plan_resp.into_body(), 1024 * 1024).await.unwrap();
    let plan_v: Value = serde_json::from_slice(&plan_bytes).unwrap();
    let plan_payload: Value = serde_json::from_str(plan_v["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(plan_payload["version"].as_u64(), Some(2));
    assert_eq!(plan_payload["diff"]["fromVersion"].as_u64(), Some(1));
    assert_eq!(plan_payload["diff"]["toVersion"].as_u64(), Some(2));
    assert!(!plan_payload["diff"]["changes"].as_array().unwrap().is_empty());

    let undo_resp = mcp::handle_mcp_tool(&state, json!(3), "video_session", json!({ "action": "undo" })).await;
    let undo_bytes = axum::body::to_bytes(undo_resp.into_body(), 1024 * 1024).await.unwrap();
    let undo_v: Value = serde_json::from_slice(&undo_bytes).unwrap();
    let undo_payload: Value = serde_json::from_str(undo_v["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(undo_payload["revertedFrom"].as_u64(), Some(2));
    assert_eq!(undo_payload["activeVersion"].as_u64(), Some(1));
}

#[tokio::test]
async fn concurrent_incremental_edits_commit_both_and_undo_follows_actual_parent() {
    let dir=tempfile::tempdir().unwrap();
    let state=test_state(dir.path());
    seed(&state,"p").await;
    let p1=EditPatch{add_cut_token_ids:vec![1],..Default::default()};
    let p2=EditPatch{caption_preset:Some(agclio_video_plan::CaptionPreset::BoldCard),..Default::default()};
    let (r1,r2)=tokio::join!(apply_patch_core(&state,"p",p1),apply_patch_core(&state,"p",p2));
    let mut versions=vec![r1.unwrap().0.active_version,r2.unwrap().0.active_version];versions.sort();
    assert_eq!(versions,vec![2,3]);
    let durable=load_record_blocking(&state.store_dir,"p").unwrap().unwrap();
    assert_eq!(durable.active_version,3);
    assert!(durable.active_request().cut_token_ids.contains(&1));
    assert_eq!(durable.active_request().caption_preset,agclio_video_plan::CaptionPreset::BoldCard);
    let old=snapshot(&durable,1).unwrap();
    assert_eq!(old.active_version,1);
    activate_core(&state,"p",Some(1)).await.unwrap();
    let (branched,_)=apply_patch_core(&state,"p",EditPatch::default()).await.unwrap();
    assert_eq!(branched.active_version,4);
    assert_eq!(branched.parent_version,Some(1));
    assert_eq!(activate_core(&state,"p",None).await.unwrap().0.active_version,1);
}

#[tokio::test]
async fn failed_persistence_does_not_publish_uncommitted_version() {
    let dir=tempfile::tempdir().unwrap();
    let state=test_state(dir.path());
    seed(&state,"p").await;
    // Make the target a directory, which rejects atomic rename without damaging cached v1.
    let file=state.store_dir.join("p.json");
    let bytes=fs::read(&file).unwrap();
    fs::remove_file(&file).unwrap();
    fs::create_dir(&file).unwrap();
    assert!(apply_patch_core(&state,"p",EditPatch::default()).await.is_err());
    let loaded=required_record(&state,"p").await.unwrap();
    assert_eq!(loaded.active_version,1);
    fs::remove_dir(&file).unwrap();
    fs::write(&file,bytes).unwrap();
    assert_eq!(apply_patch_core(&state,"p",EditPatch::default()).await.unwrap().0.active_version,2);
}

#[tokio::test]
async fn ordered_batch_builds_only_one_version_and_applies_in_order(){
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
    let (snap,_)=apply_patches_core(&state,"p",vec![
        EditPatch{add_cut_token_ids:vec![1],..Default::default()},
        EditPatch{add_restore_token_ids:vec![1],caption_preset:Some(agclio_video_plan::CaptionPreset::BoldCard),..Default::default()},
    ]).await.unwrap();
    assert_eq!(snap.version_count,2);
    assert_eq!(snap.active_version,2);
    assert!(!snap.request.cut_token_ids.contains(&1));
    assert!(snap.request.restore_token_ids.contains(&1));
    assert_eq!(snap.request.caption_preset,agclio_video_plan::CaptionPreset::BoldCard);
}

#[tokio::test]
async fn output_time_edits_use_the_pinned_version_across_a_real_jump_cut() {
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"range").await;
    let old=required_record(&state,"range").await.unwrap().active_plan().unwrap().clone();
    assert!(old.kept_segments.len()>1);
    let join=old.kept_segments[0].out_end_ms;
    let before=old.stats.output_duration_ms;
    let args=json!({"expectedVersion":1,"rangeEdits":[{"action":"cut","timeline":"output","startMs":join-20,"endMs":join+20}]});
    let (snap,_)=apply_patch_core(&state,"range",serde_json::from_value(args.clone()).unwrap()).await.unwrap();
    assert_eq!(snap.plan.stats.output_duration_ms,before-40);
    assert_eq!(snap.request.range_edits.len(),2);
    assert!(apply_patch_core(&state,"range",serde_json::from_value(args).unwrap()).await.is_err());
    assert_eq!(required_record(&state,"range").await.unwrap().active_version,2);
    let (restored,_)=activate_core(&state,"range",None).await.unwrap();
    assert_eq!(restored.plan,old);
}

#[tokio::test]
async fn output_restore_across_join_restores_visible_source_gap_not_approximate_frames() {
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"r").await;
    let old=required_record(&state,"r").await.unwrap().active_plan().unwrap().clone();
    let a=&old.kept_segments[0];let b=&old.kept_segments[1];
    let gap=b.src_start_ms-a.src_end_ms;
    assert!(gap>0);
    let patch=json!({"expectedVersion":1,"rangeEdits":[{"action":"restore","timeline":"output","startMs":a.out_end_ms-1,"endMs":b.out_start_ms+1}]});
    let (snap,_)=apply_patch_core(&state,"r",serde_json::from_value(patch).unwrap()).await.unwrap();
    assert_eq!(snap.plan.stats.output_duration_ms,old.stats.output_duration_ms+gap);
    assert_eq!(snap.request.range_edits[0].start_ms,a.src_end_ms-1);
    assert_eq!(snap.request.range_edits[0].end_ms,b.src_start_ms+1);
}

#[tokio::test]
async fn mcp_add_asset_and_multitrack_broll_bgm_overlay_workflow() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "vp_multi").await;

    // 1. Register B-roll video asset and BGM audio asset via MCP video_session(action="add_asset")
    let add_broll = mcp::handle_mcp_tool(
        &state,
        json!(10),
        "video_session",
        json!({
            "action": "add_asset",
            "planId": "vp_multi",
            "asset": {
                "assetId": "broll_1",
                "kind": "video",
                "label": "产品特写",
                "probe": {
                    "durationMs": 5000,
                    "width": 1920,
                    "height": 1080,
                    "fps": 30.0,
                    "hasAudio": true,
                    "fileName": "broll.mp4",
                    "contentUri": "content://demo/broll_1"
                }
            }
        }),
    )
    .await;
    let broll_bytes = axum::body::to_bytes(add_broll.into_body(), 1024 * 1024).await.unwrap();
    let broll_v: Value = serde_json::from_slice(&broll_bytes).unwrap();
    assert_eq!(broll_v["result"]["isError"].as_bool(), Some(false));

    let add_bgm = mcp::handle_mcp_tool(
        &state,
        json!(11),
        "video_session",
        json!({
            "action": "add_asset",
            "planId": "vp_multi",
            "asset": {
                "assetId": "bgm_1",
                "kind": "audio",
                "label": "Lo-Fi BGM",
                "probe": {
                    "durationMs": 60000,
                    "width": 0,
                    "height": 0,
                    "fps": 0.0,
                    "hasAudio": true,
                    "fileName": "lofi.mp3",
                    "contentUri": "content://demo/bgm_1"
                }
            }
        }),
    )
    .await;
    let bgm_bytes = axum::body::to_bytes(add_bgm.into_body(), 1024 * 1024).await.unwrap();
    let bgm_v: Value = serde_json::from_slice(&bgm_bytes).unwrap();
    assert_eq!(bgm_v["result"]["isError"].as_bool(), Some(false));

    // 2. Apply multi-track EditPatch: insert B-roll (audio-decoupled), looping BGM with ducking, and title overlay
    let plan_resp = mcp::handle_mcp_tool(
        &state,
        json!(12),
        "video_plan",
        json!({
            "planId": "vp_multi",
            "addClipOps": [
                {
                    "op": "insert_broll",
                    "assetId": "broll_1",
                    "outStartMs": 400,
                    "outEndMs": 1400,
                    "srcStartMs": 0,
                    "keepPrimaryAudio": true,
                    "transitionIn": { "kind": "fade_black", "durationMs": 200 }
                }
            ],
            "addAudioTracks": [
                {
                    "clipId": "bgm_main",
                    "assetId": "bgm_1",
                    "role": "bgm",
                    "volume": 0.3,
                    "looping": true,
                    "duckUnderSpeech": true
                }
            ],
            "addOverlays": [
                {
                    "overlayId": "title_intro",
                    "kind": "title",
                    "text": "多轨实测",
                    "outStartMs": 0,
                    "outEndMs": 1200,
                    "position": "top"
                }
            ]
        }),
    )
    .await;
    let plan_bytes = axum::body::to_bytes(plan_resp.into_body(), 1024 * 1024).await.unwrap();
    let plan_v: Value = serde_json::from_slice(&plan_bytes).unwrap();
    assert_eq!(plan_v["result"]["isError"].as_bool(), Some(false));
    let payload: Value = serde_json::from_str(plan_v["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(payload["version"].as_u64(), Some(2));
    assert_eq!(payload["assetCount"].as_u64(), Some(3));
    assert!(payload["audioTrackCount"].as_u64().unwrap_or(0) >= 2);
    assert_eq!(payload["overlayCount"].as_u64(), Some(1));

    // 3. Inspect v2 and confirm assets, audioTracks, overlays are surfaced
    let inspect_resp = mcp::handle_mcp_tool(
        &state,
        json!(13),
        "video_inspect",
        json!({ "planId": "vp_multi", "version": 2 }),
    )
    .await;
    let inspect_bytes = axum::body::to_bytes(inspect_resp.into_body(), 1024 * 1024).await.unwrap();
    let inspect_v: Value = serde_json::from_slice(&inspect_bytes).unwrap();
    assert_eq!(inspect_v["result"]["isError"].as_bool(), Some(false));
    let inspect_payload: Value = serde_json::from_str(inspect_v["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(inspect_payload["assets"].as_array().unwrap().len(), 3);
    assert_eq!(inspect_payload["overlays"].as_array().unwrap().len(), 1);
}

#[tokio::test]
async fn mcp_video_storyboard_shot_cards_sheet_compile_and_reframe() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "vp_sb_1").await;

    let add_res = mcp::handle_mcp_tool(
        &state,
        json!(1),
        "video_session",
        json!({
            "action": "add_asset",
            "planId": "vp_sb_1",
            "asset": {
                "assetId": "broll_ad",
                "kind": "video",
                "probe": { "durationMs": 6000, "width": 1920, "height": 1080, "fps": 30.0, "hasAudio": false }
            }
        }),
    ).await;
    assert_eq!(add_res.status(), StatusCode::OK);

    let upsert = mcp::handle_mcp_tool(
        &state,
        json!(2),
        "video_storyboard",
        json!({
            "action": "upsert_shots",
            "planId": "vp_sb_1",
            "shots": [{
                "shotId": "s1",
                "assetId": "broll_ad",
                "startMs": 0,
                "endMs": 3000,
                "keyframeMs": 1200,
                "width": 1920,
                "height": 1080,
                "summary": "产品特写镜头",
                "tags": ["closeup", "product"]
            }]
        }),
    ).await;
    assert_eq!(upsert.status(), StatusCode::OK);

    let shots = storyboard::list_shots_core(&state, "vp_sb_1", None, Some("product"), false).await.unwrap();
    assert_eq!(shots.len(), 1);
    assert_eq!(shots[0].shot_id, "s1");

    let set_sheet = mcp::handle_mcp_tool(
        &state,
        json!(3),
        "video_storyboard",
        json!({
            "action": "set_sheet",
            "planId": "vp_sb_1",
            "sheet": {
                "title": "信息流首版分镜",
                "preset": "feed_ad",
                "entries": [{
                    "entryId": "row_1",
                    "sentenceIndex": 0,
                    "narrationText": "看这个产品细节",
                    "outStartMs": 500,
                    "outEndMs": 2000,
                    "assetId": "broll_ad",
                    "srcStartMs": 0,
                    "srcEndMs": 1500,
                    "shotId": "s1",
                    "keepPrimaryAudio": true,
                    "transitionIn": "flash_white",
                    "status": "approved"
                }]
            }
        }),
    ).await;
    assert_eq!(set_sheet.status(), StatusCode::OK);

    let (compiled, _) = storyboard::compile_sheet_core(&state, "vp_sb_1").await.unwrap();
    assert_eq!(compiled.plan.version, 2);
    assert_eq!(compiled.plan.short_form_preset, agclio_video_plan::ShortFormPreset::FeedAd);
    assert!(compiled.plan.kept_segments.iter().any(|s| s.asset_id == "broll_ad"));

    let (reframe, applied) = storyboard::compute_reframe_core(
        &state,
        "vp_sb_1",
        storyboard::ComputeReframeArgs {
            asset_id: Some("broll_ad".to_owned()),
            src_width: None,
            src_height: None,
            target_aspect_ratio: Some(agclio_video_plan::AspectRatio::Portrait9x16),
            samples: vec![
                agclio_video_plan::SubjectSample {
                    time_ms: 0,
                    subject: Some(agclio_video_plan::SubjectBox { left: 0.2, top: 0.2, right: 0.4, bottom: 0.6, confidence: 0.9 }),
                },
                agclio_video_plan::SubjectSample {
                    time_ms: 1500,
                    subject: Some(agclio_video_plan::SubjectBox { left: 0.65, top: 0.2, right: 0.85, bottom: 0.6, confidence: 0.9 }),
                },
            ],
            config: Default::default(),
            apply_to_segment_index: Some(0),
            apply_to_all_segments: false,
            crop_fit_mode: Some(agclio_video_plan::CropFitMode::Fill),
        },
    ).await.unwrap();
    assert!(reframe.keyframes.len() >= 2);
    assert_eq!(applied.unwrap().plan.version, 3);
}

#[tokio::test]
async fn contact_sheet_persistence_and_mcp_image_blocks_roundtrip() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "vp_cs_1").await;

    // 1. Upload initial local physical ShotCard + 3x3 contact sheet
    let (_, shot_count) = storyboard::upsert_shots_core(
        &state,
        "vp_cs_1",
        vec![agclio_video_plan::ShotCard {
            shot_id: "shot_01".to_owned(),
            asset_id: "primary".to_owned(),
            start_ms: 0,
            end_ms: 3200,
            keyframe_ms: 1500,
            width: 1080,
            height: 1920,
            has_audio: true,
            summary: None,
            tags: Vec::new(),
            subject_box: None,
            shot_scale: None,
            motion_score: Some(0.32),
            sharpness_score: Some(0.84),
            has_embedded_text: None,
            embedded_text_region: None,
            mood: None,
            contact_sheet_label: Some("S01".to_owned()),
            shot_kind: Some(agclio_video_plan::ShotKind::Action),
            peak_ms: Some(1500),
            discard_reason: None,
            cluster_id: None,
            static_span_ms: None,
            keep_for_export: Some(true),
            clip_name: None,
            transcript_snippet: None,
            has_speech: None,
        }],
        true,
    )
    .await
    .unwrap();
    assert_eq!(shot_count, 1);

    let (_, sheet_count) = storyboard::save_contact_sheets_core(
        &state,
        "vp_cs_1",
        vec![agclio_video_plan::ContactSheetArtifact {
            sheet_id: "sheet_01".to_owned(),
            asset_id: Some("primary".to_owned()),
            sampling_mode: agclio_video_plan::ShotSamplingMode::Auto,
            cols: 3,
            rows: 3,
            width: 960,
            height: 1706,
            mime_type: "image/jpeg".to_owned(),
            jpeg_base64: "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAA==".to_owned(),
            cells: vec![agclio_video_plan::ContactSheetCell {
                cell_index: 0,
                label: "S01".to_owned(),
                shot_id: "shot_01".to_owned(),
                asset_id: "primary".to_owned(),
                start_ms: 0,
                end_ms: 3200,
                keyframe_ms: 1500,
                sharpness_score: Some(0.84),
                motion_score: Some(0.32),
                phase: Some("peak".to_owned()),
            }],
            created_at_ms: 1_700_000_000_000,
        }],
        true,
    )
    .await
    .unwrap();
    assert_eq!(sheet_count, 1);

    // 2. MCP get_contact_sheets returns text manifest + image block
    let resp = mcp::handle_mcp_tool(
        &state,
        json!(11),
        "video_storyboard",
        json!({
            "action": "get_contact_sheets",
            "planId": "vp_cs_1",
            "maxSheets": 2
        }),
    )
    .await;
    assert_eq!(resp.status(), StatusCode::OK);
    let body = axum::body::to_bytes(resp.into_body(), 64 * 1024).await.unwrap();
    let payload: Value = serde_json::from_slice(&body).unwrap();
    let content = payload["result"]["content"].as_array().unwrap();
    assert_eq!(content.len(), 2);
    assert_eq!(content[0]["type"], "text");
    assert!(!content[0]["text"].as_str().unwrap().contains("/9j/4AAQ"));
    assert_eq!(content[1]["type"], "image");
    assert_eq!(content[1]["mimeType"], "image/jpeg");
    assert_eq!(content[1]["data"], "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAA==");

    // 3. Semantic upsert preserves local physical telemetry
    let upsert = mcp::handle_mcp_tool(
        &state,
        json!(12),
        "video_storyboard",
        json!({
            "action": "upsert_shots",
            "planId": "vp_cs_1",
            "shots": [{
                "shotId": "shot_01",
                "assetId": "primary",
                "startMs": 0,
                "endMs": 3200,
                "summary": "主播手持产品特写展示",
                "tags": ["产品", "特写"],
                "shotScale": "close_up",
                "mood": "高能"
            }]
        }),
    )
    .await;
    assert_eq!(upsert.status(), StatusCode::OK);
    let shots = storyboard::list_shots_core(&state, "vp_cs_1", None, None, false).await.unwrap();
    assert_eq!(shots.len(), 1);
    assert_eq!(shots[0].summary.as_deref(), Some("主播手持产品特写展示"));
    assert_eq!(shots[0].shot_scale, Some(agclio_video_plan::ShotScale::CloseUp));
    assert_eq!(shots[0].sharpness_score, Some(0.84));
    assert_eq!(shots[0].motion_score, Some(0.32));
    assert_eq!(shots[0].contact_sheet_label.as_deref(), Some("S01"));

}

#[tokio::test]
async fn list_shots_filters_discarded_by_default_and_preserves_clip_name_and_action_fields() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "vp_w3b").await;

    storyboard::upsert_shots_core(
        &state,
        "vp_w3b",
        vec![
            agclio_video_plan::ShotCard {
                shot_id: "a01".to_owned(),
                asset_id: "primary".to_owned(),
                start_ms: 1000,
                end_ms: 3600,
                keyframe_ms: 2200,
                width: 1080,
                height: 1920,
                has_audio: false,
                summary: None,
                tags: Vec::new(),
                subject_box: None,
                shot_scale: None,
                motion_score: Some(0.44),
                sharpness_score: Some(0.82),
                has_embedded_text: None,
                embedded_text_region: None,
                mood: None,
                contact_sheet_label: Some("A01".to_owned()),
                shot_kind: Some(agclio_video_plan::ShotKind::Action),
                peak_ms: Some(2200),
                discard_reason: None,
                cluster_id: None,
                static_span_ms: None,
                keep_for_export: Some(true),
                clip_name: None,
                transcript_snippet: None,
                has_speech: None,
            },
            agclio_video_plan::ShotCard {
                shot_id: "d01".to_owned(),
                asset_id: "primary".to_owned(),
                start_ms: 0,
                end_ms: 900,
                keyframe_ms: 400,
                width: 1080,
                height: 1920,
                has_audio: false,
                summary: None,
                tags: Vec::new(),
                subject_box: None,
                shot_scale: None,
                motion_score: Some(0.02),
                sharpness_score: Some(0.05),
                has_embedded_text: None,
                embedded_text_region: None,
                mood: None,
                contact_sheet_label: None,
                shot_kind: Some(agclio_video_plan::ShotKind::Discard),
                peak_ms: None,
                discard_reason: Some("black_frame".to_owned()),
                cluster_id: None,
                static_span_ms: None,
                keep_for_export: Some(false),
                clip_name: None,
                transcript_snippet: None,
                has_speech: None,
            },
        ],
        true,
    )
    .await
    .unwrap();

    // Default list hides discarded waste clips
    let active = storyboard::list_shots_core(&state, "vp_w3b", None, None, false).await.unwrap();
    assert_eq!(active.len(), 1);
    assert_eq!(active[0].shot_id, "a01");

    let all = storyboard::list_shots_core(&state, "vp_w3b", None, None, true).await.unwrap();
    assert_eq!(all.len(), 2);

    // Agent names clip & updates semantic summary without losing peak_ms or shot_kind
    let resp = mcp::handle_mcp_tool(
        &state,
        json!(99),
        "video_storyboard",
        json!({
            "action": "upsert_shots",
            "planId": "vp_w3b",
            "shots": [{
                "shotId": "a01",
                "assetId": "primary",
                "startMs": 1000,
                "endMs": 3600,
                "summary": "撕开封口膜并拿起瓶身",
                "clipName": "01_撕膜拿起",
                "keepForExport": true
            }]
        }),
    )
    .await;
    assert_eq!(resp.status(), StatusCode::OK);

    let matched = storyboard::list_shots_core(&state, "vp_w3b", None, Some("撕膜"), false).await.unwrap();
    assert_eq!(matched.len(), 1);
    assert_eq!(matched[0].shot_kind, Some(agclio_video_plan::ShotKind::Action));
    assert_eq!(matched[0].peak_ms, Some(2200));
    assert_eq!(matched[0].clip_name.as_deref(), Some("01_撕膜拿起"));
}

#[tokio::test]
async fn edit_brief_unifies_narration_beats_bgm_profile_and_hydrated_shot_cards() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "vp_w3c_brief").await;

    // Register a BGM asset carrying on-device AudioProfile
    let bgm_body = AddAssetBody {
        asset_id: Some("bgm_1".to_owned()),
        kind: AssetKind::Audio,
        probe: MediaProbe {
            duration_ms: 15_000,
            width: 0,
            height: 0,
            fps: 0.0,
            has_audio: true,
            is_hdr: false,
            rotation_degrees: 0,
            file_name: "beat.mp3".to_owned(),
            content_uri: Some("content://media/external/audio/media/88".to_owned()),
        },
        label: Some("轻快鼓点".to_owned()),
        transcript: None,
        use_as_voiceover: false,
        audio_profile: Some(AudioProfile {
            bpm: Some(122.0),
            beat_times_ms: vec![500, 1000, 1500, 2000],
            peak_times_ms: vec![2000, 6000],
            speech_segments: vec![],
            peak_dbfs: Some(-3.2),
        }),
    };
    add_asset_core(&state, "vp_w3c_brief", bgm_body).await.unwrap();

    // Upsert a primary shot card overlapping seeded transcript tokens
    storyboard::upsert_shots_core(
        &state,
        "vp_w3c_brief",
        vec![ShotCard {
            shot_id: "s01".to_owned(),
            asset_id: PRIMARY_ASSET_ID.to_owned(),
            start_ms: 0,
            end_ms: 3_500,
            keyframe_ms: 1_500,
            width: 1080,
            height: 1920,
            has_audio: true,
            summary: Some("开场展示".to_owned()),
            tags: vec!["开场".to_owned()],
            subject_box: None,
            shot_scale: Some(agclio_video_plan::ShotScale::Medium),
            motion_score: Some(0.45),
            sharpness_score: Some(0.9),
            has_embedded_text: None,
            embedded_text_region: None,
            mood: None,
            contact_sheet_label: Some("A01".to_owned()),
            shot_kind: Some(agclio_video_plan::ShotKind::Action),
            peak_ms: Some(1_600),
            discard_reason: None,
            cluster_id: None,
            static_span_ms: None,
            keep_for_export: Some(true),
            clip_name: Some("01_开场".to_owned()),
            transcript_snippet: None,
            has_speech: None,
        }],
        true,
    )
    .await
    .unwrap();

    let brief = storyboard::get_edit_brief_core(&state, "vp_w3c_brief", 450, true, true)
        .await
        .unwrap();
    assert_eq!(brief["narrationSource"].as_str(), Some("primary_speech"));
    assert!(brief["narrationBeatCount"].as_u64().unwrap_or(0) >= 1);
    assert_eq!(brief["audioAssets"].as_array().unwrap().len(), 1);
    assert_eq!(brief["audioAssets"][0]["audioProfile"]["bpm"].as_f64(), Some(122.0));
    let shots = brief["shots"].as_array().unwrap();
    assert_eq!(shots.len(), 1);
    assert_eq!(shots[0]["hasSpeech"].as_bool(), Some(true));
    assert!(!shots[0]["transcriptSnippet"].as_str().unwrap_or("").is_empty());
}

#[tokio::test]
async fn voiceover_synthesis_job_registers_primary_voiceover_and_compiles_audio_driven_sheet() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "vp_w3c_vo").await;

    // Seed two action shots on primary
    storyboard::upsert_shots_core(
        &state,
        "vp_w3c_vo",
        vec![
            ShotCard {
                shot_id: "shot_a".to_owned(),
                asset_id: PRIMARY_ASSET_ID.to_owned(),
                start_ms: 1_000,
                end_ms: 4_000,
                keyframe_ms: 2_500,
                width: 1080,
                height: 1920,
                has_audio: true,
                summary: Some("动作A".to_owned()),
                tags: vec![],
                subject_box: None,
                shot_scale: None,
                motion_score: Some(0.6),
                sharpness_score: Some(0.9),
                has_embedded_text: None,
                embedded_text_region: None,
                mood: None,
                contact_sheet_label: None,
                shot_kind: Some(agclio_video_plan::ShotKind::Action),
                peak_ms: Some(2_500),
                discard_reason: None,
                cluster_id: None,
                static_span_ms: None,
                keep_for_export: Some(true),
                clip_name: None,
                transcript_snippet: None,
                has_speech: None,
            },
            ShotCard {
                shot_id: "shot_b".to_owned(),
                asset_id: PRIMARY_ASSET_ID.to_owned(),
                start_ms: 4_500,
                end_ms: 7_500,
                keyframe_ms: 6_000,
                width: 1080,
                height: 1920,
                has_audio: true,
                summary: Some("动作B".to_owned()),
                tags: vec![],
                subject_box: None,
                shot_scale: None,
                motion_score: Some(0.55),
                sharpness_score: Some(0.85),
                has_embedded_text: None,
                embedded_text_region: None,
                mood: None,
                contact_sheet_label: None,
                shot_kind: Some(agclio_video_plan::ShotKind::Action),
                peak_ms: Some(6_000),
                discard_reason: None,
                cluster_id: None,
                static_span_ms: None,
                keep_for_export: Some(true),
                clip_name: None,
                transcript_snippet: None,
                has_speech: None,
            },
        ],
        true,
    )
    .await
    .unwrap();

    // Simulate user importing/synthesizing a voiceover with 2 timed sentences
    let vo_transcript = Transcript {
        language: "zh".to_owned(),
        tokens: vec![
            agclio_video_plan::Token {
                id: 0,
                text: "先看第一个细节。".to_owned(),
                start_ms: 0,
                end_ms: 2_000,
                kind: agclio_video_plan::TokenKind::Word,
                deleted: false,
                confidence: Some(1.0),
                reason: None,
                timing_accuracy: None,
            },
            agclio_video_plan::Token {
                id: 1,
                text: "再看第二个亮点！".to_owned(),
                start_ms: 2_100,
                end_ms: 4_100,
                kind: agclio_video_plan::TokenKind::Word,
                deleted: false,
                confidence: Some(1.0),
                reason: None,
                timing_accuracy: None,
            },
        ],
    };
    add_asset_core(
        &state,
        "vp_w3c_vo",
        AddAssetBody {
            asset_id: Some("vo_1".to_owned()),
            kind: AssetKind::Audio,
            probe: MediaProbe {
                duration_ms: 4_100,
                width: 0,
                height: 0,
                fps: 0.0,
                has_audio: true,
                is_hdr: false,
                rotation_degrees: 0,
                file_name: "vo.wav".to_owned(),
                content_uri: Some("file:///tmp/vo.wav".to_owned()),
            },
            label: Some("AI 配音".to_owned()),
            transcript: Some(vo_transcript),
            use_as_voiceover: true,
            audio_profile: None,
        },
    )
    .await
    .unwrap();

    // Build an audio-driven ShotSheet referencing shot_a and shot_b by shotId + wordAnchor
    let resp = mcp::handle_mcp_tool(
        &state,
        json!(101),
        "video_storyboard",
        json!({
            "action": "set_sheet",
            "planId": "vp_w3c_vo",
            "sheet": {
                "title": "配音驱动混剪",
                "preset": "commentary_montage",
                "audioDriven": true,
                "entries": [
                    {
                        "entryId": "e1",
                        "sentenceIndex": 0,
                        "narrationText": "先看第一个细节。",
                        "wordAnchor": { "startTokenId": 0, "endTokenId": 0 },
                        "outStartMs": 0,
                        "outEndMs": 2000,
                        "shotId": "shot_a",
                        "keepPrimaryAudio": false,
                        "status": "approved"
                    },
                    {
                        "entryId": "e2",
                        "sentenceIndex": 1,
                        "narrationText": "再看第二个亮点！",
                        "wordAnchor": { "startTokenId": 1, "endTokenId": 1 },
                        "outStartMs": 2100,
                        "outEndMs": 4100,
                        "shotId": "shot_b",
                        "keepPrimaryAudio": false,
                        "status": "approved"
                    }
                ]
            }
        }),
    )
    .await;
    assert_eq!(resp.status(), StatusCode::OK);

    let (snap, _) = storyboard::compile_sheet_core(&state, "vp_w3c_vo").await.unwrap();
    assert_eq!(snap.plan.kept_segments.len(), 2);
    // shot_a peak=2500ms, target=2000ms -> [1500, 3500]
    assert_eq!(snap.plan.kept_segments[0].src_start_ms, 1_500);
    assert_eq!(snap.plan.kept_segments[0].src_end_ms, 3_500);
    // shot_b peak=6000ms, target=2000ms -> [5000, 7000]
    assert_eq!(snap.plan.kept_segments[1].src_start_ms, 5_000);
    assert_eq!(snap.plan.kept_segments[1].src_end_ms, 7_000);
    assert!(snap.plan.kept_segments[0].muted && snap.plan.kept_segments[1].muted);
}

#[tokio::test]
async fn add_session_asset_http_returns_plan_and_voiceover_preserves_primary_transcript() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "vp_asset_contract").await;
    let orig_transcript = required_record(&state, "vp_asset_contract").await.unwrap().transcript;

    let vo_transcript = Transcript {
        language: "zh".to_owned(),
        tokens: vec![
            agclio_video_plan::Token { id: 0, text: "外挂配音第一句。".to_owned(), start_ms: 0, end_ms: 1_500, kind: agclio_video_plan::TokenKind::Word, deleted: false, confidence: None, reason: None, timing_accuracy: None },
            agclio_video_plan::Token { id: 1, text: "外挂配音第二句。".to_owned(), start_ms: 3_000, end_ms: 4_500, kind: agclio_video_plan::TokenKind::Word, deleted: false, confidence: None, reason: None, timing_accuracy: None },
        ],
    };
    let resp = add_session_asset(
        State(state.clone()),
        AxumPath("vp_asset_contract".to_owned()),
        Json(AddAssetBody {
            asset_id: Some("vo_1".to_owned()),
            kind: AssetKind::Audio,
            probe: MediaProbe {
                duration_ms: 5_000,
                width: 0,
                height: 0,
                fps: 0.0,
                has_audio: true,
                is_hdr: false,
                rotation_degrees: 0,
                file_name: "vo.wav".to_owned(),
                content_uri: Some("file:///tmp/vo.wav".to_owned()),
            },
            label: Some("配音".to_owned()),
            transcript: Some(vo_transcript),
            use_as_voiceover: true,
            audio_profile: None,
        }),
    )
    .await;
    assert_eq!(resp.status(), StatusCode::OK);
    let body_bytes = axum::body::to_bytes(resp.into_body(), usize::MAX).await.unwrap();
    let payload: Value = serde_json::from_slice(&body_bytes).unwrap();
    assert_eq!(payload["success"], true);
    assert!(payload.get("plan").is_some(), "POST /assets must return plan for Android client");
    assert!(payload.get("request").is_some(), "POST /assets must return request for Android client");
    assert_eq!(payload["activeVersion"], 2);
    assert_eq!(payload["versionCount"], 2);
    assert_eq!(payload["parentVersion"], 1);

    // Primary transcript must remain intact so Undo to v1 works cleanly without corruption.
    let rec = required_record(&state, "vp_asset_contract").await.unwrap();
    assert_eq!(rec.transcript, orig_transcript);
    assert!(rec.asset_transcripts.contains_key("vo_1"));
    // Voiceover plan captions align to voiceover timeline without cutting primary video pauses.
    let v2 = rec.active_plan().unwrap();
    assert!(v2.captions.iter().any(|c| c.text.contains("外挂配音")));
    assert_eq!(v2.kept_segments.len(), 1);
    assert_eq!(v2.kept_segments[0].src_start_ms, 0);
    assert_eq!(v2.kept_segments[0].src_end_ms, v2.probe.duration_ms);
    assert!(v2.kept_segments[0].muted);
    assert_eq!(v2.stats.pause_cuts, 0);
    assert_eq!(v2.stats.output_duration_ms, 8_000);
    let voice = v2.audio_tracks.iter().find(|t| t.asset_id == "vo_1").unwrap();
    assert_eq!(voice.role, AudioTrackRole::Voiceover);
    assert_eq!(voice.src_end_ms, Some(5_000));

    // Explicit time cuts still edit the primary footage, including its silent tail.
    let patch: EditPatch = serde_json::from_value(json!({
        "expectedVersion": 2,
        "rangeEdits": [{ "action": "cut", "startMs": 5500, "endMs": 6500 }]
    }))
    .unwrap();
    let (next, _) = apply_patch_core(&state, "vp_asset_contract", patch).await.unwrap();
    let spans: Vec<_> = next
        .plan
        .kept_segments
        .iter()
        .map(|s| (s.src_start_ms, s.src_end_ms))
        .collect();
    assert_eq!(spans, vec![(0, 5_500), (6_500, 8_000)]);
    assert_eq!(next.plan.stats.output_duration_ms, 7_000);
}

#[tokio::test]
async fn contact_sheets_externalize_jpeg_blobs_out_of_session_json_and_rehydrate_on_read() {
    use base64::Engine as _;
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "vp_ext_sheets").await;

    let sample_b64 = base64::engine::general_purpose::STANDARD.encode(b"\xff\xd8\xff\xe0fakejpeg");
    let sheet = agclio_video_plan::ContactSheetArtifact {
        sheet_id: "sheet_01".to_owned(),
        asset_id: Some("primary".to_owned()),
        sampling_mode: agclio_video_plan::ShotSamplingMode::Auto,
        cols: 3,
        rows: 3,
        width: 960,
        height: 1704,
        mime_type: "image/jpeg".to_owned(),
        jpeg_base64: sample_b64.clone(),
        cells: vec![],
        created_at_ms: 1_700_000_000_000,
    };
    let (_, count) = storyboard::save_contact_sheets_core(&state, "vp_ext_sheets", vec![sheet], true)
        .await
        .unwrap();
    assert_eq!(count, 1);

    // SessionRecord on disk & in memory must NOT keep inline base64 JPEG bloat.
    let rec = required_record(&state, "vp_ext_sheets").await.unwrap();
    assert_eq!(rec.contact_sheets.len(), 1);
    assert!(rec.contact_sheets[0].jpeg_base64.is_empty());
    let jpg_path = state.store_dir.join("vp_ext_sheets_sheets").join("sheet_01.jpg");
    assert!(jpg_path.is_file());

    // Reading via list_contact_sheets_core must transparently re-hydrate exact Base64.
    let (loaded, total, _) = storyboard::list_contact_sheets_core(&state, "vp_ext_sheets", None, Some(4))
        .await
        .unwrap();
    assert_eq!(total, 1);
    assert_eq!(loaded.len(), 1);
    assert_eq!(loaded[0].jpeg_base64, sample_b64);
}

#[tokio::test]
async fn mcp_fast_path_brief_with_sheets_and_batched_upsert_sheet_compile() {
    use base64::Engine as _;
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "vp_fast_path").await;

    // 1. Save one 3x3 contact sheet on disk
    let sample_b64 = base64::engine::general_purpose::STANDARD.encode(b"\xff\xd8\xff\xe0fastjpeg");
    let sheet = agclio_video_plan::ContactSheetArtifact {
        sheet_id: "sheet_fast".to_owned(),
        asset_id: Some("primary".to_owned()),
        sampling_mode: agclio_video_plan::ShotSamplingMode::Auto,
        cols: 3,
        rows: 3,
        width: 960,
        height: 1704,
        mime_type: "image/jpeg".to_owned(),
        jpeg_base64: sample_b64.clone(),
        cells: vec![],
        created_at_ms: 1_700_000_000_000,
    };
    storyboard::save_contact_sheets_core(&state, "vp_fast_path", vec![sheet], true)
        .await
        .unwrap();

    // 2. One-call get_edit_brief(includeContactSheets=true) returns compact JSON + image block
    let brief_resp = mcp::handle_mcp_tool(
        &state,
        json!(100),
        "video_storyboard",
        json!({ "action": "get_edit_brief", "planId": "vp_fast_path", "includeContactSheets": true }),
    )
    .await;
    let brief_bytes = axum::body::to_bytes(brief_resp.into_body(), 1024 * 1024).await.unwrap();
    let brief_v: Value = serde_json::from_slice(&brief_bytes).unwrap();
    let content = brief_v["result"]["content"].as_array().unwrap();
    assert_eq!(content.len(), 2, "must include compact text brief + 1 contact sheet image");
    assert_eq!(content[1]["type"], "image");
    assert_eq!(content[1]["data"], sample_b64);
    let brief_text = content[0]["text"].as_str().unwrap();
    assert!(!brief_text.contains("\n  "), "MCP brief must use compact JSON without pretty indentation");
    let brief_json: Value = serde_json::from_str(brief_text).unwrap();
    assert_eq!(brief_json["planId"], "vp_fast_path");
    assert_eq!(brief_json["activeVersion"], 1);
    assert!(brief_json["packedTranscript"].as_str().unwrap().contains("大家好"));
    assert!(!brief_json["timelineSegments"].as_array().unwrap().is_empty());

    // 3. One-call upsert_shots + sheet + compile=true creates v2 atomically
    let combo_resp = mcp::handle_mcp_tool(
        &state,
        json!(101),
        "video_storyboard",
        json!({
            "action": "upsert_shots",
            "planId": "vp_fast_path",
            "shots": [{
                "shotId": "s1",
                "assetId": "primary",
                "startMs": 0,
                "endMs": 4000,
                "keyframeMs": 1000,
                "summary": "开场口播"
            }],
            "sheet": {
                "title": "快剪方案",
                "preset": "talking_head",
                "entries": [{
                    "entryId": "e1",
                    "shotId": "s1",
                    "assetId": "primary",
                    "srcStartMs": 0,
                    "srcEndMs": 3000,
                    "outStartMs": 0,
                    "outEndMs": 3000
                }]
            },
            "compile": true
        }),
    )
    .await;
    let combo_bytes = axum::body::to_bytes(combo_resp.into_body(), 1024 * 1024).await.unwrap();
    let combo_v: Value = serde_json::from_slice(&combo_bytes).unwrap();
    assert_eq!(combo_v["result"]["isError"], false);
    let combo_json: Value = serde_json::from_str(combo_v["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(combo_json["shotCount"], 1);
    assert_eq!(combo_json["entryCount"], 1);
    assert_eq!(combo_json["version"], 2);
    assert_eq!(combo_json["activeVersion"], 2);
    assert!(combo_json.get("diff").is_some());
}

#[tokio::test]
async fn rename_and_delete_session_cleans_up_json_and_contact_sheet_blobs() {
    use base64::Engine as _;
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "vp_draft_mgmt").await;

    // Attach an externalized contact sheet so we can verify recursive cleanup on delete.
    let sample_b64 = base64::engine::general_purpose::STANDARD.encode(b"\xff\xd8\xff\xe0draftjpg");
    let sheet = agclio_video_plan::ContactSheetArtifact {
        sheet_id: "sheet_01".to_owned(),
        asset_id: Some("primary".to_owned()),
        sampling_mode: agclio_video_plan::ShotSamplingMode::Auto,
        cols: 3,
        rows: 3,
        width: 960,
        height: 1704,
        mime_type: "image/jpeg".to_owned(),
        jpeg_base64: sample_b64,
        cells: vec![],
        created_at_ms: 1_700_000_000_000,
    };
    storyboard::save_contact_sheets_core(&state, "vp_draft_mgmt", vec![sheet], true)
        .await
        .unwrap();

    let json_path = state.store_dir.join("vp_draft_mgmt.json");
    let sheets_dir = state.store_dir.join("vp_draft_mgmt_sheets");
    assert!(json_path.is_file());
    assert!(sheets_dir.join("sheet_01.jpg").is_file());

    // Rename via MCP tool
    let rename_resp = mcp::handle_mcp_tool(
        &state,
        json!(11),
        "video_session",
        json!({ "action": "rename", "planId": "vp_draft_mgmt", "title": "  夏季新品混剪  " }),
    )
    .await;
    let rename_bytes = axum::body::to_bytes(rename_resp.into_body(), 1024 * 1024).await.unwrap();
    let rename_v: Value = serde_json::from_slice(&rename_bytes).unwrap();
    assert_eq!(rename_v["result"]["isError"], Value::Bool(false));
    let summary_text = rename_v["result"]["content"][0]["text"].as_str().unwrap();
    let summary_v: Value = serde_json::from_str(summary_text).unwrap();
    assert_eq!(summary_v["title"], Value::String("夏季新品混剪".to_owned()));

    let summaries = list_session_summaries(&state).await;
    assert_eq!(summaries.len(), 1);
    assert_eq!(summaries[0].title.as_deref(), Some("夏季新品混剪"));

    // Blank title clears custom title back to None
    let cleared = rename_session_core(&state, "vp_draft_mgmt", Some("   ".to_owned()))
        .await
        .unwrap();
    assert!(cleared.title.is_none());

    // Delete without explicit planId must be rejected
    let bad_del_resp = mcp::handle_mcp_tool(
        &state,
        json!(12),
        "video_session",
        json!({ "action": "delete" }),
    )
    .await;
    let bad_del_bytes = axum::body::to_bytes(bad_del_resp.into_body(), 1024 * 1024).await.unwrap();
    let bad_del_v: Value = serde_json::from_slice(&bad_del_bytes).unwrap();
    assert_eq!(bad_del_v["result"]["isError"], Value::Bool(true));

    // Delete with explicit planId removes session JSON + externalized _sheets directory
    let del_resp = mcp::handle_mcp_tool(
        &state,
        json!(13),
        "video_session",
        json!({ "action": "delete", "planId": "vp_draft_mgmt" }),
    )
    .await;
    let del_bytes = axum::body::to_bytes(del_resp.into_body(), 1024 * 1024).await.unwrap();
    let del_v: Value = serde_json::from_slice(&del_bytes).unwrap();
    assert_eq!(del_v["result"]["isError"], Value::Bool(false));
    assert!(!json_path.exists());
    assert!(!sheets_dir.exists());
    assert!(list_session_summaries(&state).await.is_empty());

    // Second delete returns 404 Not Found
    let err = delete_session_core(&state, "vp_draft_mgmt").await.unwrap_err();
    assert_eq!(err.0, StatusCode::NOT_FOUND);
}


#[tokio::test]
async fn voiceover_job_forwards_pitch_style_and_instructions_to_host_claim() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "vp_vo_controls").await;

    let state_bg = state.clone();
    let handle = tokio::spawn(async move {
        mcp::handle_mcp_tool(
            &state_bg,
            json!(99),
            "video_session",
            json!({
                "action": "synthesize_voiceover",
                "planId": "vp_vo_controls",
                "script": "这是一条带音色与情绪控制的配音测试。",
                "speaker": "Vivian",
                "speed": 1.15,
                "pitch": 2.0,
                "style": "excited",
                "instructions": "轻快自然的年轻女声，重点词稍微上扬"
            }),
        )
        .await
    });

    // Wait briefly for the voiceover job to enqueue, then claim it as the Android host.
    let mut claimed = None;
    for _ in 0..40 {
        if let Some(job) = jobs::claim_for_test(&state, "worker_vo_ctrl", jobs::JobKind::Voiceover).await {
            claimed = Some(job);
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(10)).await;
    }
    let job_json = claimed.expect("expected voiceover job");
    assert_eq!(job_json["voiceoverSpeaker"], "Vivian");
    assert_eq!(job_json["voiceoverStyle"], "excited");
    assert_eq!(job_json["voiceoverInstructions"], "轻快自然的年轻女声，重点词稍微上扬");
    let pitch = job_json["voiceoverPitch"].as_f64().unwrap();
    assert!((pitch - 2.0).abs() < 0.01);

    handle.abort();
}
