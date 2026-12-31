use super::*;

#[test]
fn short_form_feed_ad_preset_crop_mask_effects_keyframes_sticker_and_pip() {
    let mut pip_probe = sample_probe();
    pip_probe.duration_ms = 5_000;
    let pip_asset = MediaAsset {
        asset_id: "pip_cam".to_owned(),
        kind: AssetKind::Video,
        probe: pip_probe,
        label: Some("facecam.mp4".to_owned()),
        audio_profile: None,
    };
    let mut sticker_probe = sample_probe();
    sticker_probe.duration_ms = 0;
    sticker_probe.has_audio = false;
    let sticker_asset = MediaAsset {
        asset_id: "badge_png".to_owned(),
        kind: AssetKind::Image,
        probe: sticker_probe,
        label: Some("promo.png".to_owned()),
        audio_profile: None,
    };

    let mut req = EditRequest::default();
    req.apply_patch(EditPatch {
        short_form_preset: Some(ShortFormPreset::FeedAd),
        add_clip_ops: vec![
            ClipEditOp::SetClipCrop {
                segment_index: Some(0),
                crop_rect: Some(CropRect {
                    left: 0.0,
                    top: 0.25,
                    right: 1.0,
                    bottom: 0.75,
                }),
                crop_fit_mode: Some(CropFitMode::BlurBg),
            },
            ClipEditOp::SetClipMask {
                segment_index: Some(0),
                mask: Some(MaskSpec {
                    kind: MaskKind::RoundedRect,
                    corner_radius: 0.16,
                    feather: 0.03,
                    ..Default::default()
                }),
            },
            ClipEditOp::SetClipEffects {
                segment_index: Some(0),
                effects: vec![
                    VisualEffectSpec {
                        kind: VisualEffectKind::ZoomPunch,
                        intensity: 0.8,
                        duration_ms: Some(250),
                    },
                    VisualEffectSpec {
                        kind: VisualEffectKind::Vignette,
                        intensity: 0.4,
                        duration_ms: None,
                    },
                ],
            },
            ClipEditOp::SetClipKeyframes {
                segment_index: Some(0),
                keyframes: vec![
                    TransformKeyframe {
                        time_ms: 1_000,
                        scale: 1.18,
                        translate_x: 0.05,
                        translate_y: -0.04,
                        rotation_degrees: 3.0,
                        opacity: 1.0,
                        easing: EasingKind::EaseOut,
                    },
                    TransformKeyframe {
                        time_ms: 0,
                        scale: 1.0,
                        translate_x: 0.0,
                        translate_y: 0.0,
                        rotation_degrees: 0.0,
                        opacity: 1.0,
                        easing: EasingKind::Linear,
                    },
                ],
            },
            ClipEditOp::SetClipTransition {
                segment_index: Some(0),
                transition_in: Some(ClipTransition {
                    kind: TransitionKind::FlashWhite,
                    duration_ms: 220,
                }),
                transition_out: None,
            },
        ],
        add_overlays: vec![OverlayItem {
            overlay_id: "sticker_promo".to_owned(),
            kind: OverlayKind::Sticker,
            text: String::new(),
            subtitle: None,
            out_start_ms: 500,
            out_end_ms: 3_500,
            position: OverlayPosition::TopRight,
            style_preset: "clean".to_owned(),
            asset_id: Some("badge_png".to_owned()),
            x: Some(0.8),
            y: Some(0.18),
            scale: 0.45,
            rotation_degrees: -6.0,
            opacity: 0.95,
            entrance_anim: OverlayEntranceAnim::Pop,
            mask: Some(MaskSpec {
                kind: MaskKind::Circle,
                ..Default::default()
            }),
            keyframes: vec![],
            word_anchor: None,
        }],
        add_pip_tracks: vec![PipTrackItem {
            pip_id: "pip_1".to_owned(),
            asset_id: "pip_cam".to_owned(),
            src_start_ms: 0,
            src_end_ms: Some(4_000),
            out_start_ms: 1_000,
            out_end_ms: 5_000,
            x: 0.76,
            y: 0.22,
            scale: 0.34,
            rotation_degrees: 0.0,
            opacity: 1.0,
            volume: 0.0,
            muted: true,
            crop_rect: None,
            mask: Some(MaskSpec {
                kind: MaskKind::Circle,
                ..Default::default()
            }),
            keyframes: vec![],
            word_anchor: None,
        }],
        ..Default::default()
    });

    let plan = build_plan_with_assets(
        "p_short_form",
        1,
        &sample_probe(),
        &[pip_asset, sticker_asset],
        &Transcript::default(),
        &req,
    );

    assert_eq!(plan.short_form_preset, ShortFormPreset::FeedAd);
    assert_eq!(plan.style, EditStyle::Tight);
    assert_eq!(plan.caption_preset, CaptionPreset::BoldCard);
    assert_eq!(plan.aspect_ratio, AspectRatio::Portrait9x16);

    let seg = &plan.kept_segments[0];
    let crop = seg.crop_rect.expect("crop rect present");
    assert!((crop.top - 0.25).abs() < 1e-4 && (crop.bottom - 0.75).abs() < 1e-4);
    assert_eq!(seg.crop_fit_mode, CropFitMode::BlurBg);
    assert_eq!(seg.mask.expect("mask").kind, MaskKind::RoundedRect);
    assert_eq!(seg.effects.len(), 2);
    assert_eq!(seg.keyframes.len(), 2);
    assert_eq!(seg.keyframes[0].time_ms, 0);
    assert_eq!(seg.keyframes[1].time_ms, 1_000);
    assert_eq!(seg.transition_in.expect("flash").kind, TransitionKind::FlashWhite);

    assert_eq!(plan.overlays.len(), 1);
    assert_eq!(plan.overlays[0].kind, OverlayKind::Sticker);
    assert_eq!(plan.overlays[0].asset_id.as_deref(), Some("badge_png"));
    assert_eq!(plan.overlays[0].entrance_anim, OverlayEntranceAnim::Pop);

    assert_eq!(plan.pip_tracks.len(), 1);
    assert_eq!(plan.stats.pip_track_count, 1);
    assert_eq!(plan.pip_tracks[0].mask.expect("pip mask").kind, MaskKind::Circle);
}

#[test]
fn word_anchor_retracks_overlays_and_sfx_when_earlier_speech_is_cut() {
    let transcript = Transcript {
        language: "zh".to_owned(),
        tokens: vec![
            tok(0, "嗯", 0, 1000),
            tok(1, "今天", 1000, 1800),
            tok(2, "看看", 1800, 2600),
            tok(3, "核心卖点", 2600, 3800),
            tok(4, "非常划算。", 3800, 5000),
        ],
    };
    let mut req = EditRequest::default();
    req.apply_patch(EditPatch {
        caption_preset: Some(CaptionPreset::Off),
        remove_fillers: Some(true),
        add_overlays: vec![
            OverlayItem {
                overlay_id: "ov_tok".to_owned(),
                kind: OverlayKind::Callout,
                text: "核心卖点！".to_owned(),
                subtitle: None,
                out_start_ms: 0,
                out_end_ms: 500,
                position: OverlayPosition::Top,
                style_preset: "bold_card".to_owned(),
                asset_id: None,
                x: None,
                y: None,
                scale: 1.0,
                rotation_degrees: 0.0,
                opacity: 1.0,
                entrance_anim: OverlayEntranceAnim::Pop,
                mask: None,
                keyframes: vec![],
                word_anchor: Some(WordAnchor {
                    start_token_id: Some(3),
                    end_token_id: Some(3),
                    phrase: None,
                    start_offset_ms: -100,
                    end_offset_ms: 150,
                }),
            },
            OverlayItem {
                overlay_id: "ov_phrase".to_owned(),
                kind: OverlayKind::Title,
                text: "超值".to_owned(),
                subtitle: None,
                out_start_ms: 0,
                out_end_ms: 500,
                position: OverlayPosition::Center,
                style_preset: "clean".to_owned(),
                asset_id: None,
                x: None,
                y: None,
                scale: 1.0,
                rotation_degrees: 0.0,
                opacity: 1.0,
                entrance_anim: OverlayEntranceAnim::None,
                mask: None,
                keyframes: vec![],
                word_anchor: Some(WordAnchor {
                    start_token_id: None,
                    end_token_id: None,
                    phrase: Some("非常划算".to_owned()),
                    start_offset_ms: 0,
                    end_offset_ms: 0,
                }),
            },
            OverlayItem {
                overlay_id: "ov_missing".to_owned(),
                kind: OverlayKind::Callout,
                text: "fallback".to_owned(),
                subtitle: None,
                out_start_ms: 200,
                out_end_ms: 700,
                position: OverlayPosition::Bottom,
                style_preset: "clean".to_owned(),
                asset_id: None,
                x: None,
                y: None,
                scale: 1.0,
                rotation_degrees: 0.0,
                opacity: 1.0,
                entrance_anim: OverlayEntranceAnim::None,
                mask: None,
                keyframes: vec![],
                word_anchor: Some(WordAnchor {
                    start_token_id: Some(0),
                    end_token_id: Some(0),
                    phrase: None,
                    start_offset_ms: 0,
                    end_offset_ms: 0,
                }),
            },
        ],
        ..Default::default()
    });

    let plan = build_plan("p_anchor", 1, &sample_probe(), &transcript, &req);
    assert!(plan.captions.is_empty());
    let ov_tok = plan.overlays.iter().find(|o| o.overlay_id == "ov_tok").unwrap();
    assert!(ov_tok.out_start_ms < 2000, "expected shifted start <2000ms, got {}", ov_tok.out_start_ms);
    assert!(ov_tok.out_end_ms > ov_tok.out_start_ms + 1000);

    let ov_phrase = plan.overlays.iter().find(|o| o.overlay_id == "ov_phrase").unwrap();
    assert!(ov_phrase.out_start_ms >= ov_tok.out_start_ms);
    assert!(ov_phrase.out_end_ms > ov_phrase.out_start_ms);

    let ov_missing = plan.overlays.iter().find(|o| o.overlay_id == "ov_missing").unwrap();
    assert_eq!((ov_missing.out_start_ms, ov_missing.out_end_ms), (200, 700));
    assert!(plan.stats.warnings.iter().any(|w| w.contains("ov_missing")));
}

#[test]
fn shot_sheet_compiles_approved_broll_and_skips_rejected_entries() {
    let sheet = ShotSheet {
        title: "Feed Ad v1".to_owned(),
        preset: ShortFormPreset::FeedAd,
        audio_driven: false,
        entries: vec![
            ShotSheetEntry {
                entry_id: "e1".to_owned(),
                sentence_index: 0,
                narration_text: "3秒看懂这款耳机".to_owned(),
                word_anchor: None,
                out_start_ms: 500,
                out_end_ms: 2500,
                asset_id: "broll_1".to_owned(),
                src_start_ms: 1000,
                src_end_ms: Some(3000),
                shot_id: Some("shot_01".to_owned()),
                keep_primary_audio: true,
                crop_rect: Some(CropRect { left: 0.2, top: 0.0, right: 0.8, bottom: 1.0 }),
                crop_fit_mode: CropFitMode::Fill,
                effect: Some(VisualEffectKind::ZoomPunch),
                transition_in: Some(TransitionKind::FlashWhite),
                status: ShotEntryStatus::Approved,
            },
            ShotSheetEntry {
                entry_id: "e2".to_owned(),
                sentence_index: 1,
                narration_text: "跳过这句".to_owned(),
                word_anchor: None,
                out_start_ms: 2500,
                out_end_ms: 4000,
                asset_id: "broll_2".to_owned(),
                src_start_ms: 0,
                src_end_ms: Some(1500),
                shot_id: None,
                keep_primary_audio: true,
                crop_rect: None,
                crop_fit_mode: CropFitMode::Fill,
                effect: None,
                transition_in: None,
                status: ShotEntryStatus::Skipped,
            },
        ],
    };
    let patch = compile_shot_sheet_to_patch(&sheet);
    assert_eq!(patch.short_form_preset, Some(ShortFormPreset::FeedAd));
    assert!(patch.add_clip_ops.iter().any(|op| matches!(
        op,
        ClipEditOp::InsertBroll { asset_id, keep_primary_audio: true, .. } if asset_id == "broll_1"
    )));
    assert!(!patch.add_clip_ops.iter().any(|op| matches!(
        op,
        ClipEditOp::InsertBroll { asset_id, .. } if asset_id == "broll_2"
    )));
}

#[test]
fn auto_reframe_16x9_to_9x16_tracks_subject_with_deadband_smoothing() {
    let samples = vec![
        SubjectSample { time_ms: 0, subject: Some(SubjectBox { left: 0.15, top: 0.2, right: 0.35, bottom: 0.6, confidence: 0.95 }) },
        SubjectSample { time_ms: 500, subject: Some(SubjectBox { left: 0.16, top: 0.2, right: 0.36, bottom: 0.6, confidence: 0.94 }) },
        SubjectSample { time_ms: 1500, subject: Some(SubjectBox { left: 0.65, top: 0.2, right: 0.85, bottom: 0.6, confidence: 0.96 }) },
        SubjectSample { time_ms: 2500, subject: Some(SubjectBox { left: 0.68, top: 0.2, right: 0.88, bottom: 0.6, confidence: 0.96 }) },
        SubjectSample { time_ms: 3500, subject: None },
    ];
    let res = compute_auto_reframe(1920, 1080, AspectRatio::Portrait9x16, &samples, ReframeConfig::default());
    let crop_w = res.crop_rect.right - res.crop_rect.left;
    assert!((crop_w - 0.3164).abs() < 0.01, "expected ~0.3164 crop width for 16:9->9:16, got {crop_w}");
    assert_eq!(res.detected_sample_count, 4);
    assert!(res.keyframes.len() >= 2, "expected smoothed pan keyframes, got {:?}", res.keyframes);
    assert_eq!(res.keyframes[0].time_ms, 0);
    assert!(res.keyframes.iter().all(|k| k.time_ms != 500));
}

#[test]
fn caption_font_and_style_config_round_trip_and_clamp() {
    let mut req = EditRequest::default();
    req.apply_patch(EditPatch {
        caption_font_id: Some("  font_a1b2c3d4e5f6  ".to_owned()),
        apply_font_to_titles: Some(false),
        caption_style: Some(CaptionStyleConfig {
            layout: None,
            text_color: "#FFF8EC".to_owned(),
            outline: true,
            outline_color: "#2B1E16".to_owned(),
            outline_width: 1.8,
            soft_fade_ms: 999,
            background: Some(CaptionBackground {
                style: CaptionBackgroundStyle::GradientFade,
                color: "#1A1410".to_owned(),
                alpha: 1.5,
                round_radius: -0.2,
                padding: 2.0,
            }),
            word_highlight: false,
            highlight_color: "#FFD166".to_owned(),
            word_pop: false,
        }),
        ..Default::default()
    });

    let plan = build_plan("p_cap_style", 1, &sample_probe(), &Transcript::default(), &req);
    assert_eq!(plan.caption_font_id.as_deref(), Some("font_a1b2c3d4e5f6"));
    assert!(!plan.apply_font_to_titles);
    let style = plan.caption_style.as_ref().expect("caption_style propagated");
    assert_eq!(style.text_color, "#FFF8EC");
    assert_eq!(style.outline_color, "#2B1E16");
    assert!((style.outline_width - 1.0).abs() < 1e-4);
    assert_eq!(style.soft_fade_ms, 600);
    let bg = style.background.as_ref().expect("background present");
    assert_eq!(bg.style, CaptionBackgroundStyle::GradientFade);
    assert!((bg.alpha - 1.0).abs() < 1e-4);
    assert!(bg.round_radius.abs() < 1e-4);
    assert!((bg.padding - 1.0).abs() < 1e-4);

    req.apply_patch(EditPatch {
        clear_caption_font_id: true,
        clear_caption_style: true,
        ..Default::default()
    });
    assert!(req.caption_font_id.is_none());
    assert!(req.caption_style.is_none());
}

#[test]
fn narration_beats_and_shot_card_audio_hydration_work_together() {
    let transcript = Transcript {
        language: "zh".to_owned(),
        tokens: vec![
            tok(0, "第一句开场。", 0, 1_500),
            tok(1, "第二句看咖啡倒液", 1_600, 3_800),
            tok(2, "结尾转化！", 4_400, 6_000),
        ],
    };
    let beats = extract_narration_beats(&transcript, &[], 450);
    assert_eq!(beats.len(), 3);
    assert_eq!(beats[0].text, "第一句开场。");
    assert_eq!(beats[1].start_ms, 1_600);
    assert_eq!(beats[1].end_ms, 3_800);
    assert_eq!(beats[2].word_anchor.start_token_id, Some(2));

    let mut cards = vec![
        ShotCard {
            shot_id: "shot_1".to_owned(),
            asset_id: PRIMARY_ASSET_ID.to_owned(),
            start_ms: 1_500,
            end_ms: 4_000,
            keyframe_ms: 2_600,
            width: 1080,
            height: 1920,
            has_audio: true,
            summary: Some("手冲咖啡".to_owned()),
            tags: vec!["咖啡".to_owned()],
            subject_box: None,
            face_box: None,
            avoid_rects: None,
            subject_samples: None,
            shot_scale: Some(ShotScale::CloseUp),
            motion_score: Some(0.55),
            sharpness_score: Some(0.9),
            has_embedded_text: None,
            embedded_text_region: None,
            mood: None,
            contact_sheet_label: Some("A01".to_owned()),
            shot_kind: Some(ShotKind::Action),
            peak_ms: Some(2_700),
            discard_reason: None,
            cluster_id: None,
            static_span_ms: None,
            keep_for_export: Some(true),
            clip_name: Some("01_倒咖啡".to_owned()),
            transcript_snippet: None,
            has_speech: None,
        },
    ];
    hydrate_shot_cards_from_transcripts(&mut cards, &transcript, &BTreeMap::new());
    assert_eq!(cards[0].has_speech, Some(true));
    assert!(cards[0].transcript_snippet.as_deref().unwrap_or("").contains("第二句看咖啡倒液"));
}

#[test]
fn audio_driven_shot_sheet_hydrates_action_peak_and_assembles_primary_and_broll_timeline() {
    let cards = vec![
        ShotCard {
            shot_id: "s_primary".to_owned(),
            asset_id: PRIMARY_ASSET_ID.to_owned(),
            start_ms: 2_000,
            end_ms: 8_000,
            keyframe_ms: 5_000,
            width: 1080,
            height: 1920,
            has_audio: true,
            summary: None,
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
            shot_kind: Some(ShotKind::Action),
            peak_ms: Some(5_000),
            discard_reason: None,
            cluster_id: None,
            static_span_ms: None,
            keep_for_export: Some(true),
            clip_name: None,
            transcript_snippet: None,
            has_speech: None,
        },
    ];
    let mut sheet = ShotSheet {
        title: "Voiceover Cut".to_owned(),
        preset: ShortFormPreset::CommentaryMontage,
        audio_driven: true,
        entries: vec![ShotSheetEntry {
            entry_id: "e1".to_owned(),
            sentence_index: 0,
            narration_text: "看动作高光".to_owned(),
            word_anchor: None,
            out_start_ms: 0,
            out_end_ms: 2_000,
            asset_id: String::new(),
            src_start_ms: 0,
            src_end_ms: None,
            shot_id: Some("s_primary".to_owned()),
            keep_primary_audio: false,
            crop_rect: Some(CropRect { left: 0.1, top: 0.0, right: 0.9, bottom: 1.0 }),
            crop_fit_mode: CropFitMode::Fill,
            effect: Some(VisualEffectKind::ZoomPunch),
            transition_in: Some(TransitionKind::FlashWhite),
            status: ShotEntryStatus::Approved,
        }],
    };
    hydrate_shot_sheet_from_cards(&mut sheet, &cards);
    // Peak is at 5000ms, target duration is 2000ms -> centered around peak: [4000, 6000]
    assert_eq!(sheet.entries[0].asset_id, PRIMARY_ASSET_ID);
    assert_eq!(sheet.entries[0].src_start_ms, 4_000);
    assert_eq!(sheet.entries[0].src_end_ms, Some(6_000));

    let patch = compile_shot_sheet_to_patch(&sheet);
    let mut req = EditRequest::default();
    req.apply_patch(patch);
    let plan = build_plan("p_audio_driven", 1, &sample_probe(), &Transcript::default(), &req);
    assert_eq!(plan.kept_segments.len(), 1);
    assert_eq!(plan.kept_segments[0].src_start_ms, 4_000);
    assert_eq!(plan.kept_segments[0].src_end_ms, 6_000);
    assert_eq!(plan.kept_segments[0].out_end_ms, 2_000);
    assert!(plan.kept_segments[0].muted);
    assert!(plan.kept_segments[0].crop_rect.is_some());
    assert_eq!(plan.kept_segments[0].effects.len(), 1);
}

#[test]
fn word_anchored_overlay_without_fallback_times_resolves_and_preserves_keyframes() {
    let overlay: OverlayItem = serde_json::from_value(serde_json::json!({
        "overlayId": "ov_anchor",
        "kind": "callout",
        "text": "重点来了",
        "wordAnchor": { "phrase": "核心卖点" },
        "keyframes": [
            { "timeMs": 0, "scale": 0.9 },
            { "timeMs": 800, "scale": 1.1 }
        ]
    }))
    .expect("anchored overlay without outStartMs/outEndMs should deserialize");
    let transcript = Transcript {
        language: "zh".to_owned(),
        tokens: vec![
            Token { id: 0, text: "大家好".to_owned(), start_ms: 0, end_ms: 1_000, kind: TokenKind::Word, deleted: false, confidence: None, reason: None, timing_accuracy: None },
            Token { id: 1, text: "核心卖点".to_owned(), start_ms: 2_000, end_ms: 3_500, kind: TokenKind::Word, deleted: false, confidence: None, reason: None, timing_accuracy: None },
        ],
    };
    let mut req = EditRequest {
        remove_pauses: false,
        remove_fillers: false,
        remove_retakes: false,
        ..Default::default()
    };
    req.overlays.push(overlay);
    let plan = build_plan("p_anchor_zero", 1, &sample_probe(), &transcript, &req);
    assert_eq!(plan.overlays.len(), 1);
    assert_eq!(plan.overlays[0].out_start_ms, 2_000);
    assert_eq!(plan.overlays[0].out_end_ms, 3_500);
    assert_eq!(plan.overlays[0].keyframes.last().unwrap().time_ms, 800);
}

#[test]
fn deleted_segment_does_not_emit_ghost_captions_and_invalid_bg_hex_clamps() {
    let transcript = Transcript {
        language: "zh".to_owned(),
        tokens: vec![
            Token { id: 0, text: "保留第一句。".to_owned(), start_ms: 0, end_ms: 1_500, kind: TokenKind::Word, deleted: false, confidence: None, reason: None, timing_accuracy: None },
            Token { id: 1, text: "这句所在片段会被删掉。".to_owned(), start_ms: 4_000, end_ms: 6_000, kind: TokenKind::Word, deleted: false, confidence: None, reason: None, timing_accuracy: None },
        ],
    };
    let mut req = EditRequest {
        remove_pauses: false,
        remove_fillers: false,
        remove_retakes: false,
        ..Default::default()
    };
    req.clip_ops.push(ClipEditOp::SplitSegment { segment_index: 0, offset_ms: 3_000 });
    req.clip_ops.push(ClipEditOp::DeleteSegment { segment_index: 1 });
    let plan = build_plan("p_no_ghost", 1, &sample_probe(), &transcript, &req);
    assert!(plan.captions.iter().all(|c| !c.text.contains("会被删掉")));

    let bg = CaptionBackground {
        style: CaptionBackgroundStyle::PerLine,
        color: "#ZZZZZZ".to_owned(),
        alpha: 1.5,
        round_radius: 0.2,
        padding: 0.3,
    }
    .clamped();
    assert_eq!(bg.color, "#000000");
    assert_eq!(bg.alpha, 1.0);
}

#[test]
fn assemble_timeline_pads_short_clip_to_stay_synced_with_narration_beat() {
    let mut req = EditRequest::default();
    req.clip_ops.push(ClipEditOp::AssembleTimeline {
        clips: vec![TimelineClipSpec {
            asset_id: PRIMARY_ASSET_ID.to_owned(),
            src_start_ms: 0,
            src_end_ms: Some(1_000),
            target_duration_ms: Some(5_000),
            keep_audio: false,
            crop_rect: None,
            crop_fit_mode: CropFitMode::Fill,
            effects: vec![],
            transition_in: None,
        }],
        mute_video_audio: true,
    });
    let plan = build_plan("p_short_pad", 1, &sample_probe(), &Transcript::default(), &req);
    assert!(plan.stats.output_duration_ms >= 4_920);
    assert!(plan.kept_segments.len() >= 2);
}

#[test]
fn reference_bed_and_cell_crop_follow_the_versioned_layout() {
    let mut request = EditRequest::default();
    let patch: EditPatch = serde_json::from_value(serde_json::json!({
        "referenceAudio": true, "canvasLayout": "repeat_vertical",
        "framing": [{"assetId":"primary", "startMs":0, "endMs":10000,
            "subjectBox":{"left":0.25,"right":0.75,"top":0.5,"bottom":0.91},
            "avoidRects":[{"bottom":0.16}]}]
    })).unwrap();
    request.apply_patch(patch);
    let plan = build_plan("cell", 1, &sample_probe(), &Transcript::default(), &request);
    assert_eq!(plan.stats.output_duration_ms, 10_000);
    assert_eq!(plan.audio_tracks.len(), 1);
    assert_eq!(plan.audio_tracks[0].src_end_ms, Some(10_000));
    assert_eq!(plan.audio_tracks[0].fade_in_ms, 0);
    assert!(plan.kept_segments.iter().all(|s| s.muted));
    let crop = plan.kept_segments[0].crop_rect.unwrap();
    assert!((crop.bottom - crop.top - 0.5).abs() < 0.001 && crop.bottom >= 0.91);
    request.canvas_layout = crate::framing::CanvasLayout::Single;
    let single = build_plan("cell", 2, &sample_probe(), &Transcript::default(), &request);
    assert!(single.kept_segments[0].crop_rect.unwrap().top >= 0.16);
    assert_eq!(plan.canvas_layout, crate::framing::CanvasLayout::RepeatVertical);
}

#[test]
fn framing_patch_preserves_other_shots_and_tracks_motion_only_when_needed() {
    let mut request = EditRequest::default();
    request.apply_patch(serde_json::from_value(serde_json::json!({
        "canvasLayout":"repeat_vertical",
        "framing":[{"assetId":"other","startMs":0,"endMs":1000},
                   {"assetId":"primary","startMs":0,"endMs":10000}]
    })).unwrap());
    request.apply_patch(serde_json::from_value(serde_json::json!({
        "mergeFraming":[{"assetId":"primary","startMs":0,"endMs":10000,
            "subjectSamples":[
                {"timeMs":0,"subject":{"left":0.3,"right":0.6,"top":0.05,"bottom":0.25}},
                {"timeMs":2000,"subject":{"left":0.3,"right":0.6,"top":0.7,"bottom":0.9}}
            ]}]
    })).unwrap());
    assert_eq!(request.framing.len(),2);
    assert_eq!(request.framing[0].asset_id,"other");
    let plan = build_plan("pan", 1, &sample_probe(), &Transcript::default(), &request);
    assert!(!plan.kept_segments[0].keyframes.is_empty());
    request.framing[1].avoid_rects.push(CropRect{bottom:0.16,..Default::default()});
    let safe = build_plan("pan", 2, &sample_probe(), &Transcript::default(), &request);
    assert!(safe.kept_segments[0].keyframes.is_empty());
    assert!(safe.kept_segments[0].crop_rect.unwrap().top >= 0.16);
}
