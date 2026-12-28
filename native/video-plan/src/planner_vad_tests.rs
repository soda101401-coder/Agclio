use super::*;
use crate::model::TokenKind;

fn token(id: usize, start: u64, end: u64, kind: TokenKind) -> Token {
    Token {
        id,
        text: String::new(),
        start_ms: start,
        end_ms: end,
        kind,
        deleted: false,
        confidence: None,
        reason: None,
        timing_accuracy: Some("vad".into()),
    }
}

fn probe(duration_ms: u64) -> MediaProbe {
    MediaProbe { duration_ms, width: 1080, height: 1920, fps: 30.0, has_audio: true,
        is_hdr: false, rotation_degrees: 0, file_name: "vad.mp4".into(), content_uri: None }
}

fn alternating() -> Transcript {
    Transcript { language: "zh".into(), tokens: vec![
        token(0, 0, 1000, TokenKind::Word),
        token(1, 1000, 4000, TokenKind::Silence),
        token(2, 4000, 5009, TokenKind::Word),
    ] }
}

#[test]
fn explicit_vad_pause_keeps_the_existing_60_40_beat_and_clamps_to_media() {
    let plan = build_plan("p", 1, &probe(5000), &alternating(), &EditRequest::default());
    assert_eq!(plan.stats.pause_cuts, 1);
    assert_eq!(plan.kept_segments.len(), 2);
    assert_eq!(plan.kept_segments[0].src_end_ms, 1132);
    assert_eq!(plan.kept_segments[1].src_start_ms, 3912);
    assert_eq!(plan.kept_segments[1].src_end_ms, 5000);
    assert_eq!(plan.stats.output_duration_ms, 2220);
    assert!(plan.tokens[1].deleted);
    assert_eq!(plan.tokens[1].reason.as_deref(), Some("pause"));
    assert_eq!(plan.tokens[2].end_ms, 5000);
    assert!(plan.captions.is_empty());
}

#[test]
fn disabled_or_manually_restored_vad_pause_keeps_full_media() {
    let mut req = EditRequest::default();
    req.remove_pauses = false;
    let plan = build_plan("p", 1, &probe(5000), &alternating(), &req);
    assert_eq!(plan.stats.output_duration_ms, 5000);
    assert!(!plan.tokens[1].deleted);
    req.remove_pauses = true;
    req.restore_token_ids = vec![1];
    let restored = build_plan("p", 2, &probe(5000), &alternating(), &req);
    assert_eq!(restored.stats.output_duration_ms, 5000);
    assert!(!restored.tokens[1].deleted);
}

#[test]
fn short_pause_and_all_silence_are_not_removed_automatically() {
    let short = Transcript { language: "zh".into(), tokens: vec![
        token(0, 0, 1000, TokenKind::Word),
        token(1, 1000, 1300, TokenKind::Silence),
        token(2, 1300, 2000, TokenKind::Word),
    ] };
    assert_eq!(build_plan("p", 1, &probe(2000), &short, &EditRequest::default()).stats.output_duration_ms, 2000);
    let silence = Transcript { language: "zh".into(), tokens: vec![token(0, 0, 5009, TokenKind::Silence)] };
    assert_eq!(build_plan("p", 1, &probe(5000), &silence, &EditRequest::default()).stats.output_duration_ms, 5000);
}
