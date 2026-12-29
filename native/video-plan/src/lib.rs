//! Pure Rust, zero-I/O deterministic video editing plan engine for Agclio.
//!
//! Compiles `(MediaProbe, MediaAsset[], Transcript, EditRequest)` into immutable versioned `EditPlan`
//! snapshots with:
//! - True retake-pair deletion (single & multi-token cues + aborted preceding sentence)
//! - Neighbor-clamped breath padding (never bleeds into adjacent deleted tokens)
//! - Asymmetric 60/40 mid-sentence vs. end-of-sentence beat preservation on compressed pauses
//! - Cooldown-gated jump-cut punch-in anchored to natural eye line (`0.38`)
//! - Anti-flicker kept-island merging (`min_kept_island_ms` capped by `max_bridge_gap_ms`)
//! - Multi-asset timeline compilation (concat, split, delete, reorder, speed, color, dip-to-black)
//! - Audio-decoupled B-roll insertion (Track 0 sequential video swap + `DetachedVoice` audio sequence)
//! - Independent BGM / voiceover / SFX audio tracks with sidechain ducking config & timed overlays
//! - BudouX `zh-hans` balanced 2-line Chinese subtitle wrapping, 2026 platform safe zones,
//!   word-level output timings, CPS QC warnings, and SRT retiming
//! - Incremental `EditPatch` merging so partial UI/Agent edits never clobber prior state

pub mod anchors;
pub mod breaks;
pub mod captions;
pub mod model;
pub mod pack;
pub mod planner;
pub mod rules;
pub mod shots;
pub mod speed;
pub mod timeline_ranges;

pub use anchors::{resolve_anchor_span, resolve_word_anchors, WordAnchor};
pub use breaks::{apart, split_phrases, visual_units};
pub use captions::{
    build_captions, build_captions_with_audio, build_transcript_captions, map_src_to_out,
    map_src_to_out_with_audio, render_srt, render_transcript_srt, wrap_caption_lines,
};
pub use model::{
    AspectRatio, AssetKind, AudioDuckingConfig, AudioProfile, AudioTrackClip, AudioTrackRole,
    CaptionBackground, CaptionBackgroundStyle, CaptionEvent, CaptionPreset, CaptionStyleConfig, CaptionWordTiming, ClipEditOp, ClipTransition, ColorGrade, CropFitMode,
    CropRect, EasingKind, EditPatch, EditPlan, EditRequest, EditStyle, KeptSegment, MaskKind,
    MaskSpec, MediaAsset, MediaProbe, OverlayEntranceAnim, OverlayItem, OverlayKind,
    OverlayPosition, PipTrackItem, PlanStats, SafeZone, ShortFormPreset, TimelineClipSpec, Token, TokenKind,
    Transcript, TransformKeyframe, TransitionKind, VisualEffectKind, VisualEffectSpec,
    PRIMARY_ASSET_ID,
};
pub use pack::{pack_transcript, PackedTranscript};
pub use planner::{build_plan, build_plan_with_assets};
pub use rules::StyleRules;
pub use shots::{
    compile_shot_sheet_to_patch, compute_auto_reframe, compute_scan_interval_ms,
    extract_narration_beats, hydrate_shot_cards_from_transcripts, hydrate_shot_sheet_from_cards,
    ContactSheetArtifact, ContactSheetCell, NarrationBeat, ReframeConfig, ReframeResult, ShotCard,
    ShotEntryStatus, ShotKind, ShotSamplingMode, ShotScale, ShotSheet, ShotSheetEntry, SubjectBox,
    SubjectSample,
};
pub use timeline_ranges::{RangeAction, RangeTimeline, TimelineRangeEdit};

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;

    fn sample_probe() -> MediaProbe {
        MediaProbe {
            duration_ms: 10_000,
            width: 1080,
            height: 1920,
            fps: 30.0,
            has_audio: true,
            is_hdr: false,
            rotation_degrees: 0,
            file_name: "demo.mp4".to_owned(),
            content_uri: Some("content://media/external/video/media/42".to_owned()),
        }
    }

    fn tok(id: usize, text: &str, start_ms: u64, end_ms: u64) -> Token {
        Token {
            id,
            text: text.to_owned(),
            start_ms,
            end_ms,
            kind: TokenKind::Word,
            deleted: false,
            confidence: Some(0.96),
            reason: None,
            timing_accuracy: None,
        }
    }

    #[test]
    fn retake_cue_deletes_aborted_preceding_sentence_only() {
        let transcript = Transcript {
            language: "zh".to_owned(),
            tokens: vec![
                tok(0, "大家好。", 0, 500),
                tok(1, "这款手机", 700, 1200),
                tok(2, "芯片是", 1250, 1700),
                tok(3, "重来", 1800, 2200),
                tok(4, "这款手机搭载了最新芯片。", 2600, 4200),
            ],
        };
        let plan = build_plan("p1", 1, &sample_probe(), &transcript, &EditRequest::default());

        assert!(!plan.tokens[0].deleted, "completed previous sentence must stay");
        assert!(plan.tokens[1].deleted && plan.tokens[1].kind == TokenKind::Retake);
        assert!(plan.tokens[2].deleted && plan.tokens[2].kind == TokenKind::Retake);
        assert!(plan.tokens[3].deleted && plan.tokens[3].kind == TokenKind::Retake);
        assert!(!plan.tokens[4].deleted, "final good take must stay");
        assert_eq!(plan.stats.retake_cuts, 3);
    }

    #[test]
    fn multi_word_retake_cue_deletes_aborted_take() {
        let transcript = Transcript {
            language: "en".to_owned(),
            tokens: vec![
                tok(0, "Hello.", 0, 400),
                tok(1, "Today", 600, 900),
                tok(2, "we", 920, 1100),
                tok(3, "start", 1200, 1450),
                tok(4, "over", 1460, 1750),
                tok(5, "Today", 2200, 2600),
            ],
        };
        let plan = build_plan("p_multi", 1, &sample_probe(), &transcript, &EditRequest::default());
        assert!(!plan.tokens[0].deleted);
        assert!(plan.tokens[1].deleted && plan.tokens[2].deleted);
        assert!(plan.tokens[3].deleted && plan.tokens[4].deleted);
        assert!(!plan.tokens[5].deleted);
    }

    #[test]
    fn breath_padding_never_bleeds_into_adjacent_deleted_filler() {
        let transcript = Transcript {
            language: "zh".to_owned(),
            tokens: vec![
                tok(0, "今天", 100, 500),
                tok(1, "嗯", 510, 750),
                tok(2, "讲剪辑。", 760, 1400),
            ],
        };
        let plan = build_plan("p2", 1, &sample_probe(), &transcript, &EditRequest::default());
        assert_eq!(plan.kept_segments.len(), 2);
        assert!(plan.kept_segments[0].src_end_ms <= 510);
        assert!(plan.kept_segments[1].src_start_ms >= 750);
    }

    #[test]
    fn long_pause_keeps_asymmetric_60_40_beat() {
        let transcript = Transcript {
            language: "zh".to_owned(),
            tokens: vec![
                tok(0, "第一句。", 0, 800),
                // 2000ms pause after sentence end -> Natural keeps 350ms beat (210ms tail / 140ms head).
                tok(1, "第二句。", 2800, 3600),
            ],
        };
        let plan = build_plan("p3", 1, &sample_probe(), &transcript, &EditRequest::default());
        assert_eq!(plan.stats.pause_cuts, 1);
        assert_eq!(plan.kept_segments.len(), 2);
        let kept_tail = plan.kept_segments[0].src_end_ms - 800;
        let kept_head = 2800 - plan.kept_segments[1].src_start_ms;
        assert_eq!(kept_tail, 210);
        assert_eq!(kept_head, 140);
        assert_eq!(plan.kept_segments[0].audio_fade_ms, 24);
        assert_eq!(plan.safe_zone, SafeZone::for_aspect(AspectRatio::Portrait9x16));
    }

    #[test]
    fn pause_thresholds_fire_at_documented_style_floors() {
        for (style, gap_ms) in [
            (EditStyle::Tight, 320u64),
            (EditStyle::Natural, 520u64),
            (EditStyle::Podcast, 820u64),
        ] {
            let transcript = Transcript {
                language: "zh".to_owned(),
                tokens: vec![
                    tok(0, "前半句", 0, 600),
                    tok(1, "后半句", 600 + gap_ms, 1200 + gap_ms),
                ],
            };
            let req = EditRequest {
                style,
                ..Default::default()
            };
            let plan = build_plan("p_thresh", 1, &sample_probe(), &transcript, &req);
            assert_eq!(plan.stats.pause_cuts, 1, "style {style:?} should cut {gap_ms}ms pause");
        }
    }

    #[test]
    fn punch_in_respects_cooldown_and_large_cuts() {
        let transcript = Transcript {
            language: "zh".to_owned(),
            tokens: vec![
                tok(0, "第一段", 0, 600),
                tok(1, "嗯", 620, 900),       // small 280ms cut, elapsed 600ms < 4000ms -> no punch-in
                tok(2, "第二段。", 920, 1500), // completed sentence: retake must stop here
                tok(3, "重来", 1600, 2900),   // large cut >= 1000ms -> triggers punch-in!
                tok(4, "第三段", 3000, 4200),
            ],
        };
        let plan = build_plan("p_punch", 1, &sample_probe(), &transcript, &EditRequest::default());
        assert_eq!(plan.kept_segments.len(), 3);
        assert!(!plan.tokens[0].deleted && !plan.tokens[2].deleted && !plan.tokens[4].deleted);
        assert!(plan.tokens[1].deleted && plan.tokens[3].deleted);
        assert_eq!(plan.kept_segments[0].scale, 1.0);
        assert_eq!(plan.kept_segments[1].scale, 1.0, "short cut inside cooldown must not twitch zoom");
        let last = plan.kept_segments.last().unwrap();
        let rules = StyleRules::for_style(EditStyle::Natural);
        assert!(last.out_start_ms < rules.punch_in_hold_ms);
        assert!(last.src_start_ms - plan.kept_segments[1].src_end_ms >= 1_000);
        assert!(
            (last.scale - rules.punch_in_scale).abs() < 1e-4,
            "large cut must toggle zoom despite cooldown"
        );
        assert!((last.focus_y - 0.38).abs() < 1e-4);
    }

    #[test]
    fn anti_flicker_bridges_short_gap_only_and_never_reinserts_long_dead_air() {
        let short_gap = Transcript {
            language: "zh".to_owned(),
            tokens: vec![
                tok(0, "开场", 0, 200),
                tok(1, "正文很长一段内容。", 720, 2200),
            ],
        };
        let bridged = build_plan("p4a", 1, &sample_probe(), &short_gap, &EditRequest::default());
        assert_eq!(bridged.kept_segments.len(), 1);
        assert!(bridged.stats.merged_islands >= 1);

        let long_gap = Transcript {
            language: "zh".to_owned(),
            tokens: vec![
                tok(0, "开场", 0, 200),
                tok(1, "正文很长一段内容。", 2000, 3600),
            ],
        };
        let unbridged = build_plan("p4b", 1, &sample_probe(), &long_gap, &EditRequest::default());
        assert_eq!(unbridged.kept_segments.len(), 2);
    }

    #[test]
    fn incremental_edit_patch_preserves_prior_cuts_and_settings() {
        let mut req = EditRequest::default();
        req.apply_patch(EditPatch {
            style: Some(EditStyle::Tight),
            aspect_ratio: Some(AspectRatio::Landscape16x9),
            add_cut_token_ids: vec![2, 5],
            merge_replace_terms: BTreeMap::from([("阿克里奥".to_owned(), "Agclio".to_owned())]),
            ..Default::default()
        });
        req.apply_patch(EditPatch {
            caption_preset: Some(CaptionPreset::BoldCard),
            add_restore_token_ids: vec![5],
            ..Default::default()
        });

        assert_eq!(req.style, EditStyle::Tight);
        assert_eq!(req.aspect_ratio, AspectRatio::Landscape16x9);
        assert_eq!(req.caption_preset, CaptionPreset::BoldCard);
        assert_eq!(req.cut_token_ids, vec![2]);
        assert_eq!(req.restore_token_ids, vec![5]);
        assert_eq!(req.replace_terms.get("阿克里奥").map(String::as_str), Some("Agclio"));
    }

    #[test]
    fn budoux_wraps_into_at_most_two_balanced_lines_without_orphaning_punctuation() {
        let text = "今天天气非常好，我们一起去公园散步吧！";
        let phrases = split_phrases(text);
        assert!(phrases.len() > 2, "expected multiple Chinese phrases: {phrases:?}");
        assert_eq!(phrases.concat(), text);

        let lines = wrap_caption_lines(text, 10);
        assert_eq!(lines.len(), 2, "expected balanced 2-line wrap: {lines:?}");
        for line in &lines {
            let first = line.chars().next().unwrap();
            assert!(!breaks::never_first(first), "line started with forbidden mark: {line}");
        }
    }

    #[test]
    fn captions_strip_trailing_cjk_period_and_emit_word_timings() {
        let transcript = Transcript {
            language: "zh".to_owned(),
            tokens: vec![
                tok(0, "今天", 0, 400),
                tok(1, "讲剪辑。", 420, 1000),
            ],
        };
        let plan = build_plan("p_cap", 1, &sample_probe(), &transcript, &EditRequest::default());
        assert_eq!(plan.captions.len(), 1);
        assert_eq!(plan.captions[0].text, "今天讲剪辑");
        assert_eq!(plan.captions[0].words.len(), 2);
    }

    #[test]
    fn packed_transcript_avoids_bogus_space_after_strikethrough_cjk() {
        let mut deleted = tok(0, "嗯", 0, 200);
        deleted.deleted = true;
        let kept = tok(1, "好的", 210, 500);
        let packed = pack_transcript(
            &Transcript {
                language: "zh".to_owned(),
                tokens: vec![deleted, kept],
            },
            500,
        );
        assert!(packed.markdown.contains("~~嗯~~好的"));
        assert!(!packed.markdown.contains("~~嗯~~ 好的"));
    }

    #[test]
    fn silent_clip_without_tokens_keeps_full_source_segment() {
        let mut probe = sample_probe();
        probe.has_audio = false;
        let plan = build_plan("p_silent", 1, &probe, &Transcript::default(), &EditRequest::default());
        assert_eq!(plan.kept_segments.len(), 1);
        assert_eq!(plan.kept_segments[0].src_start_ms, 0);
        assert_eq!(plan.kept_segments[0].src_end_ms, probe.duration_ms);
        assert_eq!(plan.kept_segments[0].audio_fade_ms, 0);
    }

    #[test]
    fn audio_decoupled_broll_swaps_track0_video_and_preserves_detached_voice_and_captions() {
        let transcript = Transcript {
            language: "zh".to_owned(),
            tokens: vec![
                tok(0, "开场介绍", 0, 2_000),
                tok(1, "看这个产品细节", 2_000, 5_000),
                tok(2, "最后总结。", 5_000, 7_000),
            ],
        };
        let broll = MediaAsset {
            asset_id: "broll_1".to_owned(),
            kind: AssetKind::Video,
            probe: MediaProbe {
                duration_ms: 6_000,
                width: 1920,
                height: 1080,
                fps: 30.0,
                has_audio: true,
                is_hdr: false,
                rotation_degrees: 0,
                file_name: "broll.mp4".to_owned(),
                content_uri: Some("content://media/external/video/media/99".to_owned()),
            },
            label: Some("产品特写".to_owned()),
            audio_profile: None,
        };
        let mut req = EditRequest::default();
        req.clip_ops.push(ClipEditOp::InsertBroll {
            asset_id: "broll_1".to_owned(),
            out_start_ms: 2_000,
            out_end_ms: 5_000,
            src_start_ms: 500,
            src_end_ms: Some(3_500),
            keep_primary_audio: true,
            transition_in: Some(ClipTransition {
                kind: TransitionKind::FadeBlack,
                duration_ms: 250,
            }),
            transition_out: None,
        });

        let plan = build_plan_with_assets("p_broll", 1, &sample_probe(), &[broll], &transcript, &req);
        assert_eq!(plan.kept_segments.len(), 3);
        assert_eq!(plan.kept_segments[0].asset_id, PRIMARY_ASSET_ID);
        assert_eq!(plan.kept_segments[1].asset_id, "broll_1");
        assert!(plan.kept_segments[1].muted);
        assert!(plan.kept_segments[1].audio_detached);
        assert_eq!(plan.kept_segments[1].out_start_ms, 2_000);
        assert_eq!(plan.kept_segments[1].out_end_ms, 5_000);
        assert_eq!(plan.kept_segments[2].asset_id, PRIMARY_ASSET_ID);

        // Detached voice track covers the exact B-roll window so primary audio never cuts out.
        assert_eq!(plan.audio_tracks.len(), 1);
        assert_eq!(plan.audio_tracks[0].role, AudioTrackRole::DetachedVoice);
        assert_eq!(plan.audio_tracks[0].asset_id, PRIMARY_ASSET_ID);
        assert_eq!(plan.audio_tracks[0].out_start_ms, 2_000);
        assert_eq!(plan.audio_tracks[0].out_end_ms, Some(5_000));

        // Captions during the B-roll window remain mapped onto the output timeline.
        assert!(!plan.captions.is_empty());
        assert!(plan.captions.iter().any(|c| c.text.contains("看这个产品细节")));
    }

    #[test]
    fn multi_clip_append_speed_color_bgm_and_overlay_compile_cleanly() {
        let clip2 = MediaAsset {
            asset_id: "clip_2".to_owned(),
            kind: AssetKind::Video,
            probe: MediaProbe {
                duration_ms: 4_000,
                width: 1080,
                height: 1920,
                fps: 30.0,
                has_audio: true,
                is_hdr: false,
                rotation_degrees: 0,
                file_name: "outro.mp4".to_owned(),
                content_uri: Some("content://media/external/video/media/43".to_owned()),
            },
            label: Some("片尾".to_owned()),
            audio_profile: None,
        };
        let bgm = MediaAsset {
            asset_id: "bgm_1".to_owned(),
            kind: AssetKind::Audio,
            probe: MediaProbe {
                duration_ms: 30_000,
                width: 0,
                height: 0,
                fps: 0.0,
                has_audio: true,
                is_hdr: false,
                rotation_degrees: 0,
                file_name: "lofi.mp3".to_owned(),
                content_uri: Some("content://media/external/audio/media/7".to_owned()),
            },
            label: Some("BGM".to_owned()),
            audio_profile: None,
        };

        let mut req = EditRequest::default();
        req.apply_patch(EditPatch {
            add_clip_ops: vec![
                ClipEditOp::AppendClip {
                    asset_id: "clip_2".to_owned(),
                    src_start_ms: 0,
                    src_end_ms: Some(4_000),
                    speed: 2.0,
                    volume: 0.8,
                    muted: false,
                    color_grade: Some(ColorGrade {
                        preset: Some("cinematic".to_owned()),
                        ..Default::default()
                    }),
                    transition_in: Some(ClipTransition {
                        kind: TransitionKind::FadeBlack,
                        duration_ms: 300,
                    }),
                    transition_out: None,
                },
                ClipEditOp::SetClipSpeed {
                    segment_index: Some(0),
                    speed: 2.0,
                },
            ],
            add_audio_tracks: vec![AudioTrackClip {
                clip_id: "bgm_main".to_owned(),
                asset_id: "bgm_1".to_owned(),
                role: AudioTrackRole::Bgm,
                src_start_ms: 0,
                src_end_ms: None,
                out_start_ms: 0,
                out_end_ms: None,
                volume: 0.35,
                looping: true,
                fade_in_ms: 400,
                fade_out_ms: 600,
                duck_under_speech: true,
                word_anchor: None,
            }],
            add_overlays: vec![OverlayItem {
                overlay_id: "title_1".to_owned(),
                kind: OverlayKind::Title,
                text: "三分钟上手多轨剪辑".to_owned(),
                subtitle: Some("Agclio Studio".to_owned()),
                out_start_ms: 0,
                out_end_ms: 2_500,
                position: OverlayPosition::Top,
                style_preset: "bold".to_owned(),
                asset_id: None,
                x: None,
                y: None,
                scale: 1.0,
                rotation_degrees: 0.0,
                opacity: 1.0,
                entrance_anim: OverlayEntranceAnim::None,
                mask: None,
                keyframes: Vec::new(),
                word_anchor: None,
            }],
            ..Default::default()
        });

        let plan = build_plan_with_assets(
            "p_multi_track",
            1,
            &sample_probe(),
            &[clip2, bgm],
            &Transcript::default(),
            &req,
        );
        // Primary 10s @ 2x = 5s; clip_2 4s @ 2x = 2s => total 7s
        assert_eq!(plan.kept_segments.len(), 2);
        assert_eq!(plan.kept_segments[0].out_end_ms, 5_000);
        assert_eq!(plan.kept_segments[1].out_start_ms, 5_000);
        assert_eq!(plan.kept_segments[1].out_end_ms, 7_000);
        assert_eq!(plan.stats.output_duration_ms, 7_000);
        assert_eq!(plan.stats.asset_count, 3);
        assert_eq!(plan.stats.audio_track_count, 1);
        assert_eq!(plan.stats.overlay_count, 1);
        assert_eq!(plan.audio_tracks[0].clip_id, "bgm_main");
        assert_eq!(plan.overlays[0].text, "三分钟上手多轨剪辑");
    }

    #[test]
    fn legacy_json_deserializes_with_safe_defaults() {
        let legacy_segment = r#"{
            "index": 0,
            "srcStartMs": 0,
            "srcEndMs": 2000,
            "outStartMs": 0,
            "outEndMs": 2000,
            "scale": 1.0,
            "focusX": 0.5,
            "focusY": 0.38,
            "audioFadeMs": 24
        }"#;
        let seg: KeptSegment = serde_json::from_str(legacy_segment).expect("legacy segment parses");
        assert_eq!(seg.asset_id, PRIMARY_ASSET_ID);
        assert!((seg.speed - 1.0).abs() < 1e-4);
        assert!((seg.volume - 1.0).abs() < 1e-4);
        assert!(!seg.muted);
        assert!(!seg.audio_detached);
        assert!(seg.crop_rect.is_none());
        assert_eq!(seg.crop_fit_mode, CropFitMode::Fill);
        assert!(seg.mask.is_none());
        assert!(seg.effects.is_empty());
        assert!(seg.keyframes.is_empty());
    }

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
}
