use super::*;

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
    assert_eq!(payload["version"].as_u64(), Some(4));
    assert_eq!(payload["assetCount"].as_u64(), Some(3));
    assert!(payload["audioTrackCount"].as_u64().unwrap_or(0) >= 2);
    assert_eq!(payload["overlayCount"].as_u64(), Some(1));

    // 3. Inspect v4 and confirm assets, audioTracks, overlays are surfaced
    let inspect_resp = mcp::handle_mcp_tool(
        &state,
        json!(13),
        "video_inspect",
        json!({ "planId": "vp_multi", "version": 4 }),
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
    assert_eq!(compiled.plan.version, 3);
    assert_eq!(compiled.plan.short_form_preset, agclio_video_plan::ShortFormPreset::FeedAd);
    assert!(compiled.plan.kept_segments.iter().any(|s| s.asset_id == "broll_ad"));

    let (reframe, applied) = storyboard::compute_reframe_core(
        &state,
        "vp_sb_1",
        storyboard::ComputeReframeArgs {
            asset_id: Some("broll_ad".to_owned()),
            target_window_ratio: None,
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
    assert_eq!(applied.unwrap().plan.version, 4);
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
            face_box: None,
            avoid_rects: None,
            subject_samples: None,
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
                face_box: None,
                avoid_rects: None,
                subject_samples: None,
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
                face_box: None,
                avoid_rects: None,
                subject_samples: None,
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
        dub_version: None,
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
            file_size_bytes: None,
            content_hash: None,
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
            face_box: None,
            avoid_rects: None,
            subject_samples: None,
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
                face_box: None,
                avoid_rects: None,
                subject_samples: None,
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
                face_box: None,
                avoid_rects: None,
                subject_samples: None,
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
            dub_version: None,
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
                file_size_bytes: None,
                content_hash: None,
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
