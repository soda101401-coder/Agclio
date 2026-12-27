//! Pure Rust, zero-I/O deterministic video editing plan engine for Agclio.
//!
//! Compiles `(MediaProbe, Transcript, EditRequest)` into immutable versioned `EditPlan`
//! snapshots with:
//! - True retake-pair deletion (cue + aborted preceding sentence)
//! - Neighbor-clamped breath padding (never bleeds into adjacent deleted tokens)
//! - Asymmetric 60/40 mid-sentence vs. end-of-sentence beat preservation on compressed pauses
//! - Cooldown-gated jump-cut punch-in anchored to natural eye line (`0.38`)
//! - Anti-flicker kept-island merging (`min_kept_island_ms`) & clamped audio declick fade
//! - BudouX `zh-hans` Chinese subtitle phrase wrapping, platform safe zones, and SRT retiming
//! - Incremental `EditPatch` merging so partial UI/Agent edits never clobber prior state

pub mod breaks;
pub mod captions;
pub mod model;
pub mod pack;
pub mod planner;
pub mod rules;

pub use breaks::{apart, split_phrases, visual_units};
pub use captions::{build_captions, map_src_to_out, render_srt, wrap_caption_lines};
pub use model::{
    AspectRatio, CaptionEvent, CaptionPreset, EditPatch, EditPlan, EditRequest, EditStyle,
    KeptSegment, MediaProbe, PlanStats, SafeZone, Token, TokenKind, Transcript,
};
pub use pack::{pack_transcript, PackedTranscript};
pub use planner::build_plan;
pub use rules::StyleRules;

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
                // 2000ms pause after sentence end -> Natural keeps 450ms beat (270ms tail / 180ms head).
                tok(1, "第二句。", 2800, 3600),
            ],
        };
        let plan = build_plan("p3", 1, &sample_probe(), &transcript, &EditRequest::default());
        assert_eq!(plan.stats.pause_cuts, 1);
        assert_eq!(plan.kept_segments.len(), 2);
        let kept_tail = plan.kept_segments[0].src_end_ms - 800;
        let kept_head = 2800 - plan.kept_segments[1].src_start_ms;
        assert_eq!(kept_tail, 270);
        assert_eq!(kept_head, 180);
        assert_eq!(plan.kept_segments[0].audio_fade_ms, 8);
        assert_eq!(plan.safe_zone, SafeZone::for_aspect(AspectRatio::Portrait9x16));
    }

    #[test]
    fn punch_in_respects_cooldown_and_large_cuts() {
        let transcript = Transcript {
            language: "zh".to_owned(),
            tokens: vec![
                tok(0, "第一段", 0, 600),
                tok(1, "嗯", 620, 900),       // small 280ms cut, elapsed 600ms < 4000ms -> no punch-in
                tok(2, "第二段", 920, 1500),
                tok(3, "重来", 1600, 2900),   // large cut >= 1000ms -> triggers punch-in!
                tok(4, "第三段", 3000, 4200),
            ],
        };
        let plan = build_plan("p_punch", 1, &sample_probe(), &transcript, &EditRequest::default());
        assert!(plan.kept_segments.len() >= 2);
        assert_eq!(plan.kept_segments[0].scale, 1.0);
        assert_eq!(plan.kept_segments[1].scale, 1.0, "short cut inside cooldown must not twitch zoom");
        assert!((plan.kept_segments.last().unwrap().focus_y - 0.38).abs() < 1e-4);
    }

    #[test]
    fn anti_flicker_bridges_tiny_kept_island() {
        let transcript = Transcript {
            language: "zh".to_owned(),
            tokens: vec![
                tok(0, "开场", 0, 200),
                tok(1, "正文很长一段内容。", 1400, 3000),
            ],
        };
        let plan = build_plan("p4", 1, &sample_probe(), &transcript, &EditRequest::default());
        assert_eq!(plan.kept_segments.len(), 1);
        assert!(plan.stats.merged_islands >= 1);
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
    fn budoux_wraps_chinese_without_orphaning_punctuation() {
        let text = "今天天气非常好，我们一起去公园散步吧！";
        let phrases = split_phrases(text);
        assert!(phrases.len() > 2, "expected multiple Chinese phrases: {phrases:?}");
        assert_eq!(phrases.concat(), text);

        let lines = wrap_caption_lines(text, 10);
        assert!(lines.len() >= 2, "expected wrapped lines: {lines:?}");
        for line in &lines {
            let first = line.chars().next().unwrap();
            assert!(!breaks::never_first(first), "line started with forbidden mark: {line}");
        }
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
}
